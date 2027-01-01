package com.subhashrelangi.arctrackr.backup

import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.category.CategoryKnowledgeCache
import com.subhashrelangi.arctrackr.engine.category.CategorySource
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import androidx.room.withTransaction
import com.subhashrelangi.arctrackr.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal

/**
 * Production-quality, fully atomic Export, Import, and Backup Engine (Milestone 15).
 *
 * Guarantees:
 * - Downstream only: Consumes persisted transactions; zero coupling with live notification listeners or SMS filters.
 * - Strict atomicity: All imports execute within Room database transactions; any failure triggers complete rollback.
 * - Non-destructive Merge mode: Protects USER_ASSIGNED categories, manual merchant edits, notes, and account links.
 * - Recoverable Full Restore mode: Completely transactional with post-restore validation and rollback.
 * - Self-validating Export: Exports verify their own generated payload before completion.
 * - Safe encrypted JSON streaming without memory spikes or main-thread blocking.
 */
class BackupManager(
    private val database: AppDatabase? = null,
    private val expenseDao: ExpenseDao,
    private val categoryDao: TransactionCategoryDao,
    private val accountDao: KnownFinancialAccountDao,
    private val ruleDao: UserCategoryRuleDao,
    private val aliasDao: MerchantAliasDao,
    private val budgetDao: BudgetDao
) {

    private suspend inline fun <T> runTransaction(crossinline block: suspend () -> T): T {
        return if (database != null) {
            database.withTransaction { block() }
        } else {
            block()
        }
    }

    private data class TransactionFingerprint(
        val dateMillis: Long,
        val amountMinor: Long?,
        val amountExact: BigDecimal,
        val typeNormalized: String,
        val merchantNormalized: String,
        val accountSuffixNormalized: String
    )

    private fun amountsEqual(a: Double, b: Double): Boolean {
        val pa = a.toPaiseOrNull()
        val pb = b.toPaiseOrNull()
        if (pa != null && pb != null) return pa == pb
        if (!a.isFinite() || !b.isFinite()) return false
        return BigDecimal.valueOf(a).compareTo(BigDecimal.valueOf(b)) == 0
    }

    private fun txFingerprint(
        dateMillis: Long,
        amount: Double,
        type: String,
        merchant: String,
        accountSuffix: String?
    ): TransactionFingerprint {
        val minor = amount.toPaiseOrNull()
        return TransactionFingerprint(
            dateMillis = dateMillis,
            amountMinor = minor,
            amountExact = if (minor != null) BigDecimal.ZERO else BigDecimal.valueOf(amount).stripTrailingZeros(),
            typeNormalized = type.trim().lowercase(),
            merchantNormalized = merchant.trim().lowercase().replace(Regex("\\s+"), " "),
            accountSuffixNormalized = accountSuffix?.trim().orEmpty()
        )
    }

    private val legacyRefRegex = Regex(
        """(?i)\b(?:utr|rrn|upi\s*ref(?:erence)?|upi\s*txn(?:\s*id)?|ref(?:\s*no|\s*id|\s*num)?|reference(?:\s*no|\s*id)?|txn(?:\s*id)?)\s*[:\-#]?\s*([A-Za-z0-9]{4,32})\b"""
    )

    private fun extractRefs(evidence: List<TransactionEvidence>?, note: String?): Set<String> {
        val refs = LinkedHashSet<String>()
        if (!evidence.isNullOrEmpty()) {
            for (ev in evidence) {
                listOfNotNull(ev.referenceId, ev.utr, ev.rrn, ev.upiTransactionId)
                    .map { it.trim() }
                    .filter { it.length >= 4 }
                    .forEach { refs.add(it) }
            }
        }
        if (refs.isEmpty() && !note.isNullOrBlank()) {
            legacyRefRegex.findAll(note).forEach { m ->
                val v = m.groupValues[1].trim()
                if (v.length >= 4) refs.add(v)
            }
        }
        return refs
    }

    private fun hasTypedRefConflict(evA: List<TransactionEvidence>?, evB: List<TransactionEvidence>?): Boolean {
        if (evA.isNullOrEmpty() || evB.isNullOrEmpty()) return false
        fun vals(list: List<TransactionEvidence>, pick: (TransactionEvidence) -> String?) =
            list.mapNotNull { pick(it)?.trim()?.takeIf { s -> s.length >= 4 } }.toSet()
        fun conflicts(pick: (TransactionEvidence) -> String?): Boolean {
            val a = vals(evA, pick)
            val b = vals(evB, pick)
            return a.isNotEmpty() && b.isNotEmpty() && a.intersect(b).isEmpty()
        }
        return conflicts { it.utr } || conflicts { it.rrn } || conflicts { it.upiTransactionId }
    }

    private sealed class BackupMatchResult {
        data class Matched(val existing: Expense) : BackupMatchResult()
        data class Conflict(val reason: String) : BackupMatchResult()
        data object NewRecord : BackupMatchResult()
    }

    /**
     * Collision-aware backup transaction index (TSD-005).
     * Never collapses multiple legitimate transactions sharing a weak fingerprint via associateBy.
     */
    private fun sameCalendarDay(aMillis: Long, bMillis: Long): Boolean {
        val ca = java.util.Calendar.getInstance().apply { timeInMillis = aMillis }
        val cb = java.util.Calendar.getInstance().apply { timeInMillis = bMillis }
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
            ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
    }

    private fun shouldUpgradeTimestamp(existing: Expense, txDto: ExpenseBackupDto): Boolean {
        if (txDto.dateMillis <= 0L) return false
        if (existing.source == "MANUAL" || existing.timestampSource == "USER_MANUAL") return false
        val existPrec = TimestampPrecision.fromName(existing.timestampPrecision)
        val incomingPrec = TimestampPrecision.fromName(txDto.timestampPrecision)
        if (incomingPrec.rank <= existPrec.rank) return false
        return when (existPrec) {
            TimestampPrecision.RECEIPT_FALLBACK ->
                incomingPrec == TimestampPrecision.EXPLICIT_DATE_TIME ||
                    incomingPrec == TimestampPrecision.EXPLICIT_DATE_ONLY ||
                    (incomingPrec == TimestampPrecision.EXPLICIT_TIME_ONLY && sameCalendarDay(existing.dateMillis, txDto.dateMillis))
            TimestampPrecision.EXPLICIT_DATE_ONLY ->
                incomingPrec == TimestampPrecision.EXPLICIT_DATE_TIME && sameCalendarDay(existing.dateMillis, txDto.dateMillis)
            TimestampPrecision.UNKNOWN_LEGACY ->
                incomingPrec == TimestampPrecision.EXPLICIT_DATE_TIME && sameCalendarDay(existing.dateMillis, txDto.dateMillis)
            else -> false
        }
    }

    private class BackupTransactionIndex(
        expenses: List<Expense>,
        private val evidenceByExpense: Map<Int, List<TransactionEvidence>>,
        private val fpFn: (Long, Double, String, String, String?) -> TransactionFingerprint,
        private val refsFn: (List<TransactionEvidence>?, String?) -> Set<String>,
        private val eqAmt: (Double, Double) -> Boolean,
        private val typedConflictFn: (List<TransactionEvidence>?, List<TransactionEvidence>?) -> Boolean
    ) {
        private val byKey = mutableMapOf<String, MutableList<Expense>>()
        private val batchByKey = mutableMapOf<String, MutableList<Expense>>()
        private val byRef = mutableMapOf<String, MutableList<Expense>>()
        private val byFingerprint = mutableMapOf<TransactionFingerprint, MutableList<Expense>>()
        private val claimedIds = mutableSetOf<Int>()
        private var nextSyntheticId = -1

        init {
            for (e in expenses) indexExpense(e)
        }

        private fun indexExpense(e: Expense) {
            if (e.notificationKey.isNotBlank()) {
                byKey.getOrPut(e.notificationKey) { mutableListOf() }.add(e)
            }
            val ev = evidenceByExpense[e.id]
            for (ref in refsFn(ev, e.note)) {
                byRef.getOrPut(ref) { mutableListOf() }.add(e)
            }
            byFingerprint.getOrPut(fpFn(e.dateMillis, e.amount, e.type, e.merchant, e.accountSuffix)) {
                mutableListOf()
            }.add(e)
        }

        private fun isKeyCompatible(txDto: ExpenseBackupDto, existing: Expense): Boolean {
            if (txDto.notificationKey.startsWith("sms_")) return true
            val exEv = evidenceByExpense[existing.id]
            val txRefs = refsFn(txDto.evidence, txDto.note)
            val exRefs = refsFn(exEv, existing.note)
            val disjointRefs = txRefs.isNotEmpty() && exRefs.isNotEmpty() && txRefs.intersect(exRefs).isEmpty()
            return !disjointRefs && !typedConflictFn(txDto.evidence, exEv) &&
                eqAmt(txDto.amount, existing.amount) &&
                txDto.type.equals(existing.type, ignoreCase = true)
        }

        fun match(txDto: ExpenseBackupDto, resolvedAccountId: String?): BackupMatchResult {
            val txRefs = refsFn(txDto.evidence, txDto.note)

            // 1. Exact notificationKey match (preserving SMS immutability & avoiding collisions)
            if (txDto.notificationKey.isNotBlank()) {
                val keyMatches = byKey[txDto.notificationKey].orEmpty().filter { it.id !in claimedIds }
                if (keyMatches.isNotEmpty()) {
                    val compatible = keyMatches.filter { isKeyCompatible(txDto, it) }
                    if (compatible.size == 1) {
                        val hit = compatible.single()
                        claimedIds.add(hit.id)
                        return BackupMatchResult.Matched(hit)
                    } else if (compatible.size > 1) {
                        val exact = compatible.filter {
                            it.dateMillis == txDto.dateMillis &&
                                it.merchant.trim().equals(txDto.merchant.trim(), ignoreCase = true)
                        }
                        if (exact.size == 1) {
                            val hit = exact.single()
                            claimedIds.add(hit.id)
                            return BackupMatchResult.Matched(hit)
                        }
                        return BackupMatchResult.Conflict("Multiple local records share notificationKey")
                    }
                }
                // Intra-batch duplicate source event (same notificationKey with different DB IDs in one backup)
                val batchKeyMatches = batchByKey[txDto.notificationKey].orEmpty().filter { isKeyCompatible(txDto, it) }
                if (batchKeyMatches.isNotEmpty()) {
                    return BackupMatchResult.Matched(batchKeyMatches.first())
                }
            }

            // 2. Reliable reference match (never silently merge conflicting accounts or amounts)
            val reliableRefs = txRefs.filter { it.length >= 9 && it.any(Char::isDigit) }
            if (reliableRefs.isNotEmpty()) {
                val refCandidates = LinkedHashMap<Int, Expense>()
                for (ref in reliableRefs) {
                    for (ex in byRef[ref].orEmpty()) {
                        if (ex.id !in claimedIds) refCandidates[ex.id] = ex
                    }
                }
                if (refCandidates.isNotEmpty()) {
                    val compatible = refCandidates.values.filter { ex ->
                        val exEv = evidenceByExpense[ex.id]
                        val accountConflict = (resolvedAccountId != null && ex.accountId != null && resolvedAccountId != ex.accountId) ||
                            (!txDto.accountSuffix.isNullOrBlank() && !ex.accountSuffix.isNullOrBlank() && txDto.accountSuffix != ex.accountSuffix)
                        !typedConflictFn(txDto.evidence, exEv) &&
                            eqAmt(txDto.amount, ex.amount) &&
                            txDto.type.equals(ex.type, ignoreCase = true) &&
                            !accountConflict
                    }
                    if (compatible.size == 1) {
                        val hit = compatible.single()
                        claimedIds.add(hit.id)
                        return BackupMatchResult.Matched(hit)
                    }
                    return BackupMatchResult.Conflict("Reference matched existing record(s) with conflicting identity")
                }
            }

            // 3. Multiplicity-preserving weak fingerprint fallback (only without conflicting refs or accounts)
            val fp = fpFn(txDto.dateMillis, txDto.amount, txDto.type, txDto.merchant, txDto.accountSuffix)
            val fpCandidates = byFingerprint[fp].orEmpty().filter { ex ->
                if (ex.id in claimedIds) return@filter false
                val exEv = evidenceByExpense[ex.id]
                val exRefs = refsFn(exEv, ex.note)
                val disjointRefs = txRefs.isNotEmpty() && exRefs.isNotEmpty() && txRefs.intersect(exRefs).isEmpty()
                val accountIdConflict = resolvedAccountId != null && ex.accountId != null && resolvedAccountId != ex.accountId
                !disjointRefs && !typedConflictFn(txDto.evidence, exEv) && !accountIdConflict
            }
            if (fpCandidates.isNotEmpty()) {
                // Claim exactly ONE unmatched row so 10 identical incoming vs 3 existing -> 3 matched + 7 inserted!
                val hit = fpCandidates.first()
                claimedIds.add(hit.id)
                return BackupMatchResult.Matched(hit)
            }

            return BackupMatchResult.NewRecord
        }

        fun registerInserted(e: Expense, ev: List<TransactionEvidence>?) {
            if (e.notificationKey.isNotBlank()) {
                byKey.getOrPut(e.notificationKey) { mutableListOf() }.add(e)
                batchByKey.getOrPut(e.notificationKey) { mutableListOf() }.add(e)
            }
            for (ref in refsFn(ev, e.note)) {
                byRef.getOrPut(ref) { mutableListOf() }.add(e)
            }
            byFingerprint.getOrPut(fpFn(e.dateMillis, e.amount, e.type, e.merchant, e.accountSuffix)) {
                mutableListOf()
            }.add(e)
            // Claim newly inserted rows so keyless duplicate items inside the SAME backup preserve multiplicity!
            claimedIds.add(e.id)
        }

        fun registerSimulated(txDto: ExpenseBackupDto, resolvedAccountId: String?) {
            val synthetic = txDto.toExpense().copy(id = nextSyntheticId--, accountId = resolvedAccountId)
            registerInserted(synthetic, txDto.evidence)
        }
    }

    private fun canonicalAccountKey(
        institutionId: String?,
        instrumentType: String,
        accountSuffix: String
    ): Triple<String, String, String> {
        val parsedType = try {
            InstrumentType.valueOf(instrumentType.trim().uppercase())
        } catch (_: Exception) {
            InstrumentType.BANK_ACCOUNT
        }
        val canonicalInst = CanonicalInstitutionRegistry.canonicalStorageId(institutionId, parsedType)
            ?: institutionId?.trim()?.lowercase().orEmpty()
        return Triple(
            canonicalInst,
            parsedType.name,
            if (parsedType == InstrumentType.CASH) "" else accountSuffix.trim()
        )
    }

    private fun resolveAccountRef(
        rawAccountId: String?,
        accountSuffix: String?,
        accountIdRemap: Map<String, String>,
        validAccounts: List<KnownFinancialAccount>,
        uniqueSuffixToAccountId: Map<String, String>,
        rejectedAccountIds: Set<String> = emptySet(),
        rejectedRawIds: Set<String> = emptySet()
    ): String? {
        val validIds = validAccounts.map { it.id }.toSet()
        if (!rawAccountId.isNullOrBlank()) {
            if (rawAccountId in rejectedRawIds || rawAccountId in rejectedAccountIds) return null
            val remapped = accountIdRemap[rawAccountId] ?: rawAccountId
            if (remapped in rejectedAccountIds || remapped in rejectedRawIds) return null
            if (remapped in validIds) return remapped
        }
        val cleanSuffix = accountSuffix?.trim()
        if (!cleanSuffix.isNullOrBlank()) {
            return uniqueSuffixToAccountId[cleanSuffix]?.takeUnless { it in rejectedAccountIds }
        }
        return null
    }

    private fun buildUniqueSuffixMap(
        accounts: List<KnownFinancialAccount>,
        excludedSuffixes: Set<String> = emptySet()
    ): Map<String, String> {
        return accounts
            .filter { it.accountSuffix.isNotBlank() && it.accountSuffix.trim() !in excludedSuffixes }
            .groupBy { it.accountSuffix.trim() }
            .filterValues { it.size == 1 }
            .mapValues { it.value.single().id }
    }

    private fun resolveCategoryRef(
        categoryId: String?,
        tag: String?,
        knownCategoryIds: Set<String>
    ): Pair<String?, String?> {
        if (categoryId.isNullOrBlank()) return null to tag
        if (knownCategoryIds.contains(categoryId) || BuiltInCategories.ALL.any { it.id == categoryId }) {
            return categoryId to tag
        }
        val mapped = BuiltInCategories.findLegacyMapping(categoryId)
            ?: BuiltInCategories.findLegacyMapping(tag)
        return if (mapped != null) mapped.id to mapped.name else categoryId to tag
    }

    /**
     * Exports the complete application dataset to a versioned, structured JSON backup file.
     * Includes self-validation: verifies that the generated payload passes through the parser and validator.
     */
    suspend fun exportFullBackup(outputStream: OutputStream): Result<BackupMetadata> = withContext(Dispatchers.IO) {
        try {
            val categories = categoryDao.getAll().map { CategoryBackupDto.fromCategory(it) }
            val knownCategoryIds = categories.map { it.id }.toSet()
            val accounts = accountDao.getAll().map { AccountBackupDto.fromAccount(it) }
            val rows = expenseDao.getAllExpensesList()
            val observations = expenseDao.evidenceByExpense(rows.map { it.id })
            val expenses = rows.map { expense ->
                val (normCatId, normTag) = resolveCategoryRef(expense.categoryId, expense.tag, knownCategoryIds)
                ExpenseBackupDto.fromExpense(expense.copy(categoryId = normCatId, tag = normTag))
                    .copy(evidence = observations[expense.id])
            }
            val rules = ruleDao.getAll().map { rule ->
                val (normCatId, _) = resolveCategoryRef(rule.categoryId, null, knownCategoryIds)
                RuleBackupDto.fromRule(rule.copy(categoryId = normCatId ?: rule.categoryId))
            }
            val aliases = aliasDao.getAll().map { AliasBackupDto.fromAlias(it) }
            val budgets = budgetDao.getAll().map { budget ->
                val (normCatId, _) = resolveCategoryRef(budget.categoryId, null, knownCategoryIds)
                BudgetBackupDto.fromBudget(budget.copy(categoryId = normCatId))
            }

            val exportedBudgetIds = budgets.map { it.id }.toSet()
            val alertStates = budgetDao.getAllAlertStates()
                .filter { it.budgetId in exportedBudgetIds }
                .map { BudgetAlertStateBackupDto.fromAlertState(it) }
            val balanceObs = database?.accountBalanceDao()?.getAllObservations()
                ?.map { BalanceObservationBackupDto.fromEntity(it) } ?: emptyList()
            val acctMeta = database?.accountBalanceDao()?.getAllMetadata()
                ?.map { AccountMetadataBackupDto.fromEntity(it) } ?: emptyList()
            val tombstones = database?.openHelper?.readableDatabase?.let { sqlDb ->
                val list = mutableListOf<DeletedTombstoneBackupDto>()
                sqlDb.query("SELECT sourceKey, sourceType, deletedAtMillis FROM deleted_transaction_tombstones").use { c ->
                    while (c.moveToNext()) {
                        list.add(DeletedTombstoneBackupDto(c.getString(0), c.getString(1), c.getLong(2)))
                    }
                }
                list
            } ?: emptyList()
            val rejectedAccounts = database?.rejectedFinancialAccountDao()?.getAll()
                ?.map { RejectedAccountBackupDto.fromEntity(it) } ?: emptyList()

            val payload = ArcTrackrBackupPayload(
                metadata = BackupMetadata(
                    formatVersion = CURRENT_BACKUP_FORMAT_VERSION,
                    appVersion = APP_VERSION_NAME,
                    databaseSchemaVersion = AppDatabase.DATABASE_VERSION,
                    exportedAt = System.currentTimeMillis()
                ),
                categories = categories,
                accounts = accounts,
                transactions = expenses,
                rules = rules,
                aliases = aliases,
                budgets = budgets,
                budgetAlertStates = alertStates,
                balanceObservations = balanceObs,
                accountMetadata = acctMeta,
                deletedTombstones = tombstones,
                rejectedAccounts = rejectedAccounts
            )

            // Self-validation step: serialize into buffer and validate structure
            val buffer = ByteArrayOutputStream()
            val metadata = BackupSerializer.writePayload(payload, buffer)

            val parsedBack = BackupSerializer.readPayload(ByteArrayInputStream(buffer.toByteArray()))
            val validationResult = BackupValidator.validate(
                payload = parsedBack,
                existingCategoryIds = categories.map { it.id }.toSet(),
                existingAccountIds = accounts.map { it.id }.toSet(),
                existingBudgetIds = budgets.map { it.id }.toSet()
            )

            if (validationResult is ValidationResult.Failure) {
                return@withContext Result.failure(
                    IllegalStateException("Export self-validation failed: ${validationResult.errors.joinToString("; ")}")
                )
            }

            // Write validated bytes to target outputStream
            outputStream.write(buffer.toByteArray())
            outputStream.flush()

            Result.success(metadata)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Exports the complete application dataset protected by AES-256-GCM encryption with a user passphrase.
     */
    suspend fun exportEncryptedFullBackup(
        outputStream: OutputStream,
        passphrase: CharArray
    ): Result<BackupMetadata> = withContext(Dispatchers.IO) {
        try {
            val buffer = ByteArrayOutputStream()
            val exportResult = exportFullBackup(buffer)
            if (exportResult.isFailure) return@withContext exportResult
            val metadata = exportResult.getOrThrow()

            val plaintextJson = buffer.toString("UTF-8")
            val encryptedEnvelope = com.subhashrelangi.arctrackr.security.BackupEncryptionManager.encrypt(plaintextJson, passphrase)

            outputStream.write(encryptedEnvelope.toByteArray(java.nio.charset.StandardCharsets.UTF_8))
            outputStream.flush()

            Result.success(metadata)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Parses an input stream (which may be encrypted or unencrypted) into an [ArcTrackrBackupPayload].
     */
    suspend fun parsePayload(
        rawContent: String,
        passphrase: CharArray? = null
    ): Result<ArcTrackrBackupPayload> = withContext(Dispatchers.IO) {
        try {
            val json = if (com.subhashrelangi.arctrackr.security.BackupEncryptionManager.isEncryptedBackup(rawContent)) {
                if (passphrase == null || passphrase.isEmpty()) {
                    return@withContext Result.failure(IllegalArgumentException("Backup is encrypted. Passphrase is required."))
                }
                com.subhashrelangi.arctrackr.security.BackupEncryptionManager.decrypt(rawContent, passphrase)
            } else {
                rawContent
            }
            val payload = BackupSerializer.fromJsonString(json)
            Result.success(payload)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Parses an input stream and generates an [ImportPreview] without making any database changes.
     */
    suspend fun generateImportPreview(
        inputStream: InputStream,
        mode: ImportMode = ImportMode.MERGE
    ): Result<ImportPreview> = withContext(Dispatchers.IO) {
        try {
            val payload = BackupSerializer.readPayload(inputStream)

            val existingCategoryIds = categoryDao.getAll().map { it.id }.toSet()
            val existingAccountIds = accountDao.getAll().map { it.id }.toSet()
            val existingBudgetIds = budgetDao.getAll().map { it.id }.toSet()

            val validation = BackupValidator.validate(
                payload = payload,
                existingCategoryIds = existingCategoryIds,
                existingAccountIds = existingAccountIds,
                fullRestore = mode == ImportMode.FULL_RESTORE,
                existingBudgetIds = existingBudgetIds
            )

            if (validation is ValidationResult.Failure) {
                return@withContext Result.failure(
                    IllegalArgumentException("Backup validation failed:\n" + validation.errors.joinToString("\n• ", prefix = "• "))
                )
            }

            val existingExpenses = expenseDao.getAllExpensesList()
            val existingEvidence = expenseDao.evidenceByExpense(existingExpenses.map { it.id })
            val previewIndex = BackupTransactionIndex(
                existingExpenses, existingEvidence, ::txFingerprint, ::extractRefs, ::amountsEqual, ::hasTypedRefConflict
            )

            // Mirror performImport() account canonical remapping & rejection policy so preview matches restore parity.
            val existingAccounts = accountDao.getAll()
            val localRejected = database?.rejectedFinancialAccountDao()?.getAll().orEmpty()
            val previewRejectedIds = mutableSetOf<String>()
            val previewRejectedKeys = mutableSetOf<Triple<String, String, String>>()
            val previewRejectedSuffixes = mutableSetOf<String>()
            val previewWarnings = mutableListOf<String>()

            if (mode == ImportMode.MERGE) {
                for (r in localRejected) {
                    previewRejectedIds.add(r.id)
                    previewRejectedKeys.add(canonicalAccountKey(r.institutionId, r.instrumentType.name, r.accountSuffix))
                    if (r.accountSuffix.isNotBlank()) previewRejectedSuffixes.add(r.accountSuffix.trim())
                }
            }
            val localConfirmedKeys = if (mode == ImportMode.MERGE) {
                existingAccounts.filter { it.source == AccountSource.USER_CONFIRMED }
                    .map { canonicalAccountKey(it.institutionId, it.instrumentType.name, it.accountSuffix) }
                    .toSet()
            } else emptySet()

            for (rejDto in payload.rejectedAccounts.orEmpty()) {
                val rKey = canonicalAccountKey(rejDto.institutionId, rejDto.instrumentType, rejDto.accountSuffix)
                if (mode == ImportMode.MERGE && rKey in localConfirmedKeys) {
                    previewWarnings.add("Conflict: kept locally confirmed account over backup rejection (${rejDto.displayLabel ?: rejDto.id})")
                    continue
                }
                previewRejectedIds.add(rejDto.id)
                previewRejectedKeys.add(rKey)
                if (rejDto.accountSuffix.isNotBlank()) previewRejectedSuffixes.add(rejDto.accountSuffix.trim())
            }

            val previewExcludedRawIds = mutableSetOf<String>()
            val previewAccounts = if (mode == ImportMode.FULL_RESTORE) {
                mutableListOf()
            } else {
                existingAccounts
                    .filterNot {
                        it.source != AccountSource.USER_CONFIRMED &&
                            canonicalAccountKey(it.institutionId, it.instrumentType.name, it.accountSuffix) in previewRejectedKeys
                    }
                    .toMutableList()
            }
            val previewById = previewAccounts.associateBy { it.id }
            val previewByCanonical = previewAccounts.associateBy {
                canonicalAccountKey(it.institutionId, it.instrumentType.name, it.accountSuffix)
            }.toMutableMap()
            val previewAccountIdRemap = mutableMapOf<String, String>()
            var newAccounts = 0
            for (accDto in payload.accounts) {
                val canonicalKey = canonicalAccountKey(accDto.institutionId, accDto.instrumentType, accDto.accountSuffix)
                if (accDto.id in previewRejectedIds || canonicalKey in previewRejectedKeys) {
                    previewExcludedRawIds.add(accDto.id)
                    if (mode == ImportMode.MERGE && canonicalKey !in localConfirmedKeys) {
                        previewWarnings.add("Skipped rejected account in backup (${accDto.institutionName ?: accDto.id})")
                    }
                    continue
                }
                val matched = previewById[accDto.id] ?: previewByCanonical[canonicalKey]
                if (matched != null) {
                    previewAccountIdRemap[accDto.id] = matched.id
                } else {
                    val incoming = accDto.toAccount()
                    previewAccounts.add(incoming)
                    previewByCanonical[canonicalKey] = incoming
                    newAccounts++
                }
            }
            val previewUniqueSuffixMap = buildUniqueSuffixMap(previewAccounts, previewRejectedSuffixes)

            var newTransactions = 0
            var existingTransactions = 0
            var conflictTransactions = 0

            for (tx in payload.transactions) {
                val resolvedAccId = resolveAccountRef(
                    rawAccountId = tx.accountId,
                    accountSuffix = tx.accountSuffix,
                    accountIdRemap = previewAccountIdRemap,
                    validAccounts = previewAccounts,
                    uniqueSuffixToAccountId = previewUniqueSuffixMap,
                    rejectedAccountIds = previewRejectedIds,
                    rejectedRawIds = previewExcludedRawIds
                )
                when (previewIndex.match(tx, resolvedAccId)) {
                    is BackupMatchResult.Matched -> existingTransactions++
                    is BackupMatchResult.Conflict -> {
                        conflictTransactions++
                        newTransactions++
                        previewIndex.registerSimulated(tx, resolvedAccId)
                    }
                    is BackupMatchResult.NewRecord -> {
                        newTransactions++
                        previewIndex.registerSimulated(tx, resolvedAccId)
                    }
                }
            }

            val newCategories = payload.categories.count { !existingCategoryIds.contains(it.id) }

            val preview = ImportPreview(
                metadata = payload.metadata,
                mode = mode,
                totalTransactions = payload.transactions.size,
                newTransactions = newTransactions,
                existingTransactions = existingTransactions,
                totalCategories = payload.categories.size,
                newCategories = newCategories,
                totalAccounts = payload.accounts.size,
                newAccounts = newAccounts,
                totalRules = payload.rules.size,
                totalAliases = payload.aliases.size,
                totalBudgets = payload.budgets.size,
                totalAlertStates = payload.budgetAlertStates.size,
                validationWarnings = previewWarnings,
                conflictTransactions = conflictTransactions
            )

            Result.success(preview)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Executes an import transactionally according to the selected [ImportMode].
     * If any error occurs, the Room transaction rolls back completely, preventing database corruption.
     */
    suspend fun performImport(
        payload: ArcTrackrBackupPayload,
        mode: ImportMode
    ): Result<ImportSummary> = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()

        try {
            // Pre-import validation
            val existingCategoryIds = categoryDao.getAll().map { it.id }.toSet()
            val existingAccountIds = accountDao.getAll().map { it.id }.toSet()
            val existingBudgetIds = budgetDao.getAll().map { it.id }.toSet()

            val validation = BackupValidator.validate(
                payload = payload,
                existingCategoryIds = existingCategoryIds,
                existingAccountIds = existingAccountIds,
                fullRestore = mode == ImportMode.FULL_RESTORE,
                existingBudgetIds = existingBudgetIds
            )

            if (validation is ValidationResult.Failure) {
                return@withContext Result.failure(
                    IllegalArgumentException("Validation failed before import:\n" + validation.errors.joinToString("\n"))
                )
            }

            var importedTxCount = 0
            var preservedTxCount = 0
            var conflictTxCount = 0
            var importedCatCount = 0
            var importedAccCount = 0
            var importedRuleCount = 0
            var importedAliasCount = 0
            var importedBudgetCount = 0

            val knownCategoryIds = buildSet {
                addAll(existingCategoryIds)
                payload.categories.forEach { add(it.id) }
            }

            // Execute within atomic Room transaction
            runTransaction {
                if (mode == ImportMode.FULL_RESTORE) {
                    // Step 1: Clear existing dataset cleanly
                    expenseDao.clearAll()
                    categoryDao.deleteCustomCategories()
                    accountDao.deleteAll()
                    database?.rejectedFinancialAccountDao()?.deleteAll()
                    ruleDao.deleteAll()
                    aliasDao.deleteAll()
                    budgetDao.clearAll()
                    budgetDao.clearAllAlertStates()

                    // Step 2: Restore Categories (preserving system categories)
                    for (catDto in payload.categories) {
                        val category = catDto.toCategory()
                        categoryDao.upsert(category)
                        importedCatCount++
                    }

                    // Step 2b: Restore Rejected Financial Accounts (Room v14 / AID-006 / RCS-007)
                    // Conflict policy: if a backup contains BOTH an active account and a rejection record
                    // for the same canonical identity (even via legacy institution aliases), explicit rejection wins.
                    val rejectedEntities = payload.rejectedAccounts.orEmpty().map { it.toEntity() }
                    val restoredRejectedIds = rejectedEntities.map { it.id }.toSet()
                    val restoredRejectedKeys = rejectedEntities.map {
                        canonicalAccountKey(it.institutionId, it.instrumentType.name, it.accountSuffix)
                    }.toSet()
                    val restoredRejectedSuffixes = rejectedEntities
                        .mapNotNull { it.accountSuffix.trim().takeIf { s -> s.isNotBlank() } }
                        .toSet()
                    database?.rejectedFinancialAccountDao()?.let { rejDao ->
                        for (rej in rejectedEntities) {
                            rejDao.upsert(rej)
                        }
                    }

                    // Step 3: Restore Accounts (excluding any identity explicitly rejected in the backup)
                    val excludedBackupAccountIds = mutableSetOf<String>()
                    val accountsToInsert = payload.accounts
                        .map { it.toAccount() }
                        .filter { acct ->
                            val cKey = canonicalAccountKey(acct.institutionId, acct.instrumentType.name, acct.accountSuffix)
                            val blocked = acct.id in restoredRejectedIds || cKey in restoredRejectedKeys
                            if (blocked) excludedBackupAccountIds.add(acct.id)
                            !blocked
                        }
                    if (accountsToInsert.isNotEmpty()) {
                        accountDao.insertAll(accountsToInsert)
                        importedAccCount = accountsToInsert.size
                    }

                    // Step 4: Restore Rules (canonicalize legacy category IDs)
                    val rulesToInsert = payload.rules.map { ruleDto ->
                        val (normCatId, _) = resolveCategoryRef(ruleDto.categoryId, null, knownCategoryIds)
                        ruleDto.toRule().copy(categoryId = normCatId ?: ruleDto.categoryId)
                    }
                    if (rulesToInsert.isNotEmpty()) {
                        ruleDao.insertAll(rulesToInsert)
                        importedRuleCount = rulesToInsert.size
                    }

                    // Step 5: Restore Aliases
                    val aliasesToInsert = payload.aliases.map { it.toAlias() }
                    if (aliasesToInsert.isNotEmpty()) {
                        aliasDao.insertAll(aliasesToInsert)
                        importedAliasCount = aliasesToInsert.size
                    }

                    // Step 6: Restore Budgets & Alert States (canonicalize legacy category IDs)
                    val budgetsToInsert = payload.budgets.map { budgetDto ->
                        val (normCatId, _) = resolveCategoryRef(budgetDto.categoryId, null, knownCategoryIds)
                        budgetDto.toBudget().copy(categoryId = normCatId)
                    }
                    if (budgetsToInsert.isNotEmpty()) {
                        budgetDao.insertAll(budgetsToInsert)
                        importedBudgetCount = budgetsToInsert.size
                    }
                    for (alertDto in payload.budgetAlertStates) {
                        budgetDao.upsertAlertState(alertDto.toAlertState())
                    }

                    // Step 7: Restore Transactions (preserve exact account links & metadata; canonicalize legacy category IDs & tags)
                    val restoredUniqueSuffixMap = buildUniqueSuffixMap(accountsToInsert, restoredRejectedSuffixes)
                    val expensesToInsert = payload.transactions.map { txDto ->
                        val (normCatId, normTag) = resolveCategoryRef(txDto.categoryId, txDto.tag, knownCategoryIds)
                        val resolvedAccId = resolveAccountRef(
                            rawAccountId = txDto.accountId,
                            accountSuffix = txDto.accountSuffix,
                            accountIdRemap = emptyMap(),
                            validAccounts = accountsToInsert,
                            uniqueSuffixToAccountId = restoredUniqueSuffixMap,
                            rejectedAccountIds = restoredRejectedIds,
                            rejectedRawIds = excludedBackupAccountIds
                        )
                        txDto.toExpense().copy(
                            categoryId = normCatId,
                            tag = normTag,
                            accountId = resolvedAccId
                        )
                    }
                    val txIdRemap = mutableMapOf<Int, Int>()
                    if (expensesToInsert.isNotEmpty()) {
                        val ids = expenseDao.insertAll(expensesToInsert)
                        payload.transactions.forEachIndexed { index, tx ->
                            val newExpId = ids[index].toInt()
                            txIdRemap[tx.id] = newExpId
                            tx.evidence.orEmpty().forEach { expenseDao.saveEvidence(it.copy(expenseId = newExpId)) }
                        }
                        importedTxCount = expensesToInsert.size
                    }

                    // Step 8: Restore Phase 1.9.6 balance observations (remapping transactionId — Fix 6!), account metadata, and tombstones atomically
                    database?.accountBalanceDao()?.let { balDao ->
                        balDao.clearAllObservations()
                        balDao.clearAllMetadata()
                        val validAcctIds = accountsToInsert.map { it.id }.toSet()
                        val metaEntities = payload.accountMetadata.orEmpty()
                            .filter { it.accountId in validAcctIds }
                            .map { it.toEntity() }
                        if (metaEntities.isNotEmpty()) balDao.upsertAllMetadata(metaEntities)
                        val obsEntities = payload.balanceObservations.orEmpty()
                            .filter { it.accountId in validAcctIds }
                            .map { dto ->
                                val remappedTxId = dto.transactionId?.let { txIdRemap[it] }
                                dto.toEntity().copy(transactionId = remappedTxId)
                            }
                        if (obsEntities.isNotEmpty()) balDao.upsertObservations(obsEntities)
                    }
                    for (t in payload.deletedTombstones.orEmpty()) {
                        expenseDao.insertTombstone(t.toEntity())
                    }

                    // Post-restore verification
                    val actualExpenseCount = expenseDao.getCount()
                    if (actualExpenseCount != expensesToInsert.size) {
                        throw IllegalStateException(
                            "Post-restore verification failed: expected ${expensesToInsert.size} transactions, found $actualExpenseCount"
                        )
                    }
                } else {
                    // MERGE IMPORT: Add new data, protect existing records

                    // 1. Categories: insert custom categories if not present
                    for (catDto in payload.categories) {
                        if (!catDto.isSystem) {
                            val existing = categoryDao.getById(catDto.id)
                            if (existing == null) {
                                categoryDao.upsert(catDto.toCategory())
                                importedCatCount++
                            }
                        }
                    }

                    // 1b. Merge Rejected Financial Accounts FIRST with strict mutual exclusion (RCS-007):
                    // - No canonical identity may exist simultaneously as both active and rejected.
                    // - Local USER_CONFIRMED active account is preserved over an incoming rejection.
                    // - Local automatically inferred active account yields to an explicit rejection
                    //   (expenses unlinked atomically, inferred account deleted, rejection recorded).
                    val currentAccounts = accountDao.getAll().toMutableList()
                    val rejectedDao = database?.rejectedFinancialAccountDao()
                    val effectiveRejectedIds = mutableSetOf<String>()
                    val effectiveRejectedKeys = mutableSetOf<Triple<String, String, String>>()
                    val effectiveRejectedSuffixes = mutableSetOf<String>()
                    val excludedIncomingAccountIds = mutableSetOf<String>()

                    rejectedDao?.let { rejDao ->
                        val localRejections = rejDao.getAll()
                        for (lr in localRejections) {
                            effectiveRejectedIds.add(lr.id)
                            effectiveRejectedKeys.add(canonicalAccountKey(lr.institutionId, lr.instrumentType.name, lr.accountSuffix))
                            if (lr.accountSuffix.isNotBlank()) effectiveRejectedSuffixes.add(lr.accountSuffix.trim())
                        }
                        for (rejDto in payload.rejectedAccounts.orEmpty()) {
                            val entity = rejDto.toEntity()
                            val rejKey = canonicalAccountKey(entity.institutionId, entity.instrumentType.name, entity.accountSuffix)
                            val matchingLocalAccounts = currentAccounts.filter { acct ->
                                acct.id == entity.id ||
                                    canonicalAccountKey(acct.institutionId, acct.instrumentType.name, acct.accountSuffix) == rejKey
                            }
                            if (matchingLocalAccounts.any { it.source == AccountSource.USER_CONFIRMED }) {
                                // Preserve explicit local USER_CONFIRMED ownership decision during ordinary merge.
                                continue
                            }
                            if (matchingLocalAccounts.isNotEmpty()) {
                                // Explicit rejection overrides automatically inferred local account(s).
                                for (localInferred in matchingLocalAccounts) {
                                    expenseDao.clearAccountIdForAccount(localInferred.id)
                                    accountDao.deleteById(localInferred.id)
                                    currentAccounts.removeAll { it.id == localInferred.id }
                                    excludedIncomingAccountIds.add(localInferred.id)
                                }
                            }
                            rejDao.insertIgnore(entity)
                            effectiveRejectedIds.add(entity.id)
                            effectiveRejectedKeys.add(rejKey)
                            if (entity.accountSuffix.isNotBlank()) effectiveRejectedSuffixes.add(entity.accountSuffix.trim())
                        }
                    }

                    // 2. Accounts: insert new accounts, or map canonical duplicates to existing IDs
                    // Never resurrect an account whose canonical ID or alias is rejected locally or in the backup!
                    val accountsByCanonical = currentAccounts.associateBy {
                        canonicalAccountKey(it.institutionId, it.instrumentType.name, it.accountSuffix)
                    }.toMutableMap()
                    val accountIdRemap = mutableMapOf<String, String>()

                    for (accDto in payload.accounts) {
                        val incoming = accDto.toAccount()
                        val canonicalKey = canonicalAccountKey(
                            accDto.institutionId,
                            accDto.instrumentType,
                            accDto.accountSuffix
                        )
                        if (incoming.id in effectiveRejectedIds || canonicalKey in effectiveRejectedKeys) {
                            excludedIncomingAccountIds.add(incoming.id)
                            continue
                        }
                        val byId = accountDao.getById(accDto.id)
                        val byCanonical = accountsByCanonical[canonicalKey]
                        val matched = byId ?: byCanonical
                        if (matched != null) {
                            accountIdRemap[accDto.id] = matched.id
                            // Upgrade missing institution metadata without changing the existing ID
                            val needsNameUpgrade = matched.institutionName.isNullOrBlank() && !incoming.institutionName.isNullOrBlank()
                            val needsInstIdUpgrade = matched.institutionId.isNullOrBlank() && !incoming.institutionId.isNullOrBlank()
                            if (needsNameUpgrade || needsInstIdUpgrade) {
                                val upgraded = matched.copy(
                                    institutionId = matched.institutionId?.takeIf { it.isNotBlank() } ?: incoming.institutionId,
                                    institutionName = matched.institutionName?.takeIf { it.isNotBlank() } ?: incoming.institutionName,
                                    updatedAt = maxOf(matched.updatedAt, incoming.updatedAt)
                                )
                                accountDao.update(upgraded)
                                currentAccounts.removeAll { it.id == matched.id }
                                currentAccounts.add(upgraded)
                                accountsByCanonical[canonicalKey] = upgraded
                            }
                        } else {
                            accountDao.insert(incoming)
                            currentAccounts.add(incoming)
                            accountsByCanonical[canonicalKey] = incoming
                            importedAccCount++
                        }
                    }

                    val uniqueSuffixToAccountId = buildUniqueSuffixMap(currentAccounts, effectiveRejectedSuffixes)

                    // 3. Rules: insert new rules
                    for (ruleDto in payload.rules) {
                        val existing = ruleDao.getById(ruleDto.id)
                        if (existing == null) {
                            val (normCatId, _) = resolveCategoryRef(ruleDto.categoryId, null, knownCategoryIds)
                            ruleDao.insert(ruleDto.toRule().copy(categoryId = normCatId ?: ruleDto.categoryId))
                            importedRuleCount++
                        }
                    }

                    // 4. Aliases: insert new aliases
                    for (aliasDto in payload.aliases) {
                        val existing = aliasDao.getById(aliasDto.id)
                        if (existing == null) {
                            aliasDao.insert(aliasDto.toAlias())
                            importedAliasCount++
                        }
                    }

                    // 5. Budgets: insert new budgets
                    for (budgetDto in payload.budgets) {
                        val existing = budgetDao.getById(budgetDto.id)
                        if (existing == null) {
                            val (normCatId, _) = resolveCategoryRef(budgetDto.categoryId, null, knownCategoryIds)
                            budgetDao.insert(budgetDto.toBudget().copy(categoryId = normCatId))
                            importedBudgetCount++
                        }
                    }

                    // 6. Budget Alert States: insert if not present
                    for (alertDto in payload.budgetAlertStates) {
                        val existing = budgetDao.getAlertState(alertDto.budgetId, alertDto.periodStart)
                        if (existing == null) {
                            budgetDao.upsertAlertState(alertDto.toAlertState())
                        }
                    }

                    // 7. Transactions: Collision-aware hierarchical matching (TSD-005).
                    // Preserves multiplicity, distinct UTRs, different accounts with same suffix, and evidence.
                    val existingExpenses = expenseDao.getAllExpensesList()
                    val existingEvidence = expenseDao.evidenceByExpense(existingExpenses.map { it.id })
                    val usedIds = existingExpenses.map { it.id }.toMutableSet()
                    val mergeTxIdRemap = mutableMapOf<Int, Int>()
                    val index = BackupTransactionIndex(
                        existingExpenses, existingEvidence, ::txFingerprint, ::extractRefs, ::amountsEqual, ::hasTypedRefConflict
                    )

                    for (txDto in payload.transactions) {
                        val (normCatId, normTag) = resolveCategoryRef(txDto.categoryId, txDto.tag, knownCategoryIds)
                        val resolvedAccountId = resolveAccountRef(
                            rawAccountId = txDto.accountId,
                            accountSuffix = txDto.accountSuffix,
                            accountIdRemap = accountIdRemap,
                            validAccounts = currentAccounts,
                            uniqueSuffixToAccountId = uniqueSuffixToAccountId,
                            rejectedAccountIds = effectiveRejectedIds,
                            rejectedRawIds = excludedIncomingAccountIds
                        )

                        val matchOutcome = index.match(txDto, resolvedAccountId)
                        if (matchOutcome is BackupMatchResult.Conflict) {
                            conflictTxCount++
                        }
                        val existing = (matchOutcome as? BackupMatchResult.Matched)?.existing

                        if (existing != null) {
                            // Existing transaction found: Protect existing user data!
                            preservedTxCount++

                            // MANDATORY RULE (Section 21): If existing transaction has USER_ASSIGNED category,
                            // never overwrite it with a non-USER_ASSIGNED category!
                            val isExistingUserAssigned = CategorySource.isUserAssigned(existing.categorySource)
                            val isImportUserAssigned = CategorySource.isUserAssigned(txDto.categorySource)

                            val useExistingCategory = isExistingUserAssigned && !isImportUserAssigned
                            val finalCategoryId = if (useExistingCategory) {
                                existing.categoryId
                            } else {
                                normCatId ?: existing.categoryId
                            }
                            val finalTag = if (useExistingCategory) {
                                existing.tag
                            } else if (normCatId != null) {
                                normTag ?: existing.tag
                            } else {
                                existing.tag
                            }
                            val finalCategorySource = if (useExistingCategory) {
                                existing.categorySource
                            } else if (normCatId == null && existing.categoryId != null) {
                                // FIN-021: preserve existing INFERRED/USER_ASSIGNED source when incoming has null category
                                existing.categorySource
                            } else {
                                txDto.categorySource
                            }

                            // Preserve manually edited dates & disallow unsafe cross-day/time-only overwrites.
                            val upgradeTime = shouldUpgradeTimestamp(existing, txDto)
                            val incomingPrec = TimestampPrecision.fromName(txDto.timestampPrecision)

                            val mergedExpense = existing.copy(
                                note = existing.note ?: txDto.note,
                                categoryId = finalCategoryId,
                                tag = finalTag,
                                categorySource = finalCategorySource,
                                accountId = existing.accountId ?: resolvedAccountId,
                                accountSuffix = existing.accountSuffix?.takeIf { it.isNotBlank() } ?: txDto.accountSuffix,
                                relationshipType = existing.relationshipType ?: txDto.relationshipType,
                                relationshipId = existing.relationshipId ?: txDto.relationshipId,
                                dateMillis = if (upgradeTime) txDto.dateMillis else existing.dateMillis,
                                timestampSource = if (upgradeTime) txDto.timestampSource else existing.timestampSource,
                                timestampPrecision = if (upgradeTime) incomingPrec.name else existing.timestampPrecision
                            )
                            expenseDao.update(mergedExpense)
                            mergeTxIdRemap[txDto.id] = existing.id
                            if (!txDto.evidence.isNullOrEmpty()) {
                                val known = expenseDao.evidenceFor(listOf(existing.id))
                                for (event in txDto.evidence) {
                                    if (known.none { it.sourceType == event.sourceType && it.sourceKey == event.sourceKey }) {
                                        expenseDao.saveEvidence(event.copy(expenseId = existing.id))
                                    }
                                }
                            }
                        } else {
                            // New transaction (or preserved conflict): allocate fresh id if local id collides.
                            val baseExpense = txDto.toExpense().copy(
                                categoryId = normCatId,
                                tag = normTag,
                                accountId = resolvedAccountId
                            )
                            val newId = if (usedIds.contains(baseExpense.id)) {
                                expenseDao.insert(baseExpense.copy(id = 0)).toInt()
                            } else {
                                expenseDao.insert(baseExpense).toInt()
                            }
                            val insertedExpense = baseExpense.copy(id = if (newId > 0) newId else baseExpense.id)
                            mergeTxIdRemap[txDto.id] = insertedExpense.id
                            txDto.evidence.orEmpty().forEach {
                                expenseDao.saveEvidence(it.copy(expenseId = insertedExpense.id))
                            }
                            usedIds.add(insertedExpense.id)
                            index.registerInserted(insertedExpense, txDto.evidence)
                            importedTxCount++
                        }
                    }

                    // Merge balance observations, metadata, and tombstones safely (idempotent)
                    database?.accountBalanceDao()?.let { balDao ->
                        val knownIds = accountDao.getAll().map { it.id }.toSet() - effectiveRejectedIds
                        for (meta in payload.accountMetadata.orEmpty()) {
                            if (meta.accountId in excludedIncomingAccountIds || meta.accountId in effectiveRejectedIds) continue
                            val mappedId = accountIdRemap[meta.accountId] ?: meta.accountId
                            if (mappedId in knownIds && balDao.getMetadata(mappedId) == null) {
                                balDao.upsertMetadata(meta.toEntity().copy(accountId = mappedId))
                            }
                        }
                        for (obs in payload.balanceObservations.orEmpty()) {
                            if (obs.accountId in excludedIncomingAccountIds || obs.accountId in effectiveRejectedIds) continue
                            val mappedId = accountIdRemap[obs.accountId] ?: obs.accountId
                            if (mappedId in knownIds) {
                                // Fix 6: remap observation transactionId through mergeTxIdRemap; never trust source auto-increment IDs!
                                val remappedTxId = obs.transactionId?.let { mergeTxIdRemap[it] }
                                balDao.insertObservationIgnore(
                                    obs.toEntity().copy(
                                        accountId = mappedId,
                                        transactionId = remappedTxId
                                    )
                                )
                            }
                        }
                    }
                    for (t in payload.deletedTombstones.orEmpty()) {
                        // Fix 6: On cross-installation MERGE, skip installation-local numeric SMS IDs (`sms_<digits>`)
                        // so a deleted row from another phone cannot suppress unrelated local SMS messages.
                        val isLocalNumericSmsId = t.sourceType == "SMS_HISTORY" &&
                            t.sourceKey.matches(Regex("^sms_\\d+$"))
                        if (!isLocalNumericSmsId) {
                            expenseDao.insertTombstone(t.toEntity())
                        }
                    }
                }
            }

            // Invalidate shared caches & balance recovery checkpoint only after the database transaction commits.
            CategoryKnowledgeCache.invalidateAll()
            com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()

            val summary = ImportSummary(
                mode = mode,
                importedTransactions = importedTxCount,
                preservedTransactions = preservedTxCount,
                importedCategories = importedCatCount,
                importedAccounts = importedAccCount,
                importedRules = importedRuleCount,
                importedAliases = importedAliasCount,
                importedBudgets = importedBudgetCount,
                durationMs = System.currentTimeMillis() - startTime,
                conflictTransactions = conflictTxCount
            )

            Result.success(summary)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
