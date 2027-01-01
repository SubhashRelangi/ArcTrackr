package com.subhashrelangi.arctrackr.engine.account

import androidx.room.withTransaction
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountIdentityConflictException
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.AccountRejectedException
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReconciliationState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.engine.finance.BalanceRecoveryOutcome
import com.subhashrelangi.arctrackr.engine.finance.DateBounds
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/**
 * Centralized, Room-v14-preserving backend contract for account ownership management,
 * conflict detection, transaction reconciliation, and account-level financial summaries
 * (Phase 1.10.3 Batch 1 — feeds Phase 1.10.3 Batch 2 UI without introducing UI screens here).
 *
 * Guarantees:
 * - Zero Room schema changes (uses existing `known_financial_accounts`, `rejected_financial_accounts`,
 *   `account_metadata`, `account_balance_observations`, and `expenses`).
 * - Strictly institution-independent: never hardcodes any bank/wallet as owned or rejected.
 * - Reuses [AccountReconciliationManager], [KnownFinancialAccountRepository],
 *   [FinancialSummaryEngine], and [HybridAccountBalanceEngine] (no duplicated accounting math).
 * - Atomic database transactions with exception-based rollback and [CancellationException] propagation.
 * - O(N) grouped in-memory indexing for summaries, conflicts, and reconciliation classification.
 */
class AccountOwnershipService(
    private val expenseDao: ExpenseDao,
    private val accountRepository: KnownFinancialAccountRepository,
    private val reconciliationManager: AccountReconciliationManager,
    private val accountBalanceDao: AccountBalanceDao? = null,
    private val database: AppDatabase? = null
) {

    private val effectiveBalanceDao: AccountBalanceDao?
        get() = accountBalanceDao ?: database?.accountBalanceDao()

    private suspend fun <T> runResultTransaction(block: suspend () -> T): Result<T> {
        return try {
            val db = database
            val value = if (db != null) db.withTransaction { block() } else block()
            Result.success(value)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: AccountManagementException) {
            Result.failure(e)
        } catch (e: AccountRejectedException) {
            Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_REJECTED, e.message ?: "Account is rejected", e))
        } catch (e: AccountIdentityConflictException) {
            Result.failure(AccountManagementException(AccountManagementErrorCode.IDENTITY_CONFLICT, e.message ?: "Identity conflict detected", e))
        } catch (e: Exception) {
            Result.failure(AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, e.message ?: "Database failure", e))
        }
    }

    // --- Observable Flows for Batch 2 UI ---

    fun observeActiveAccounts(): Flow<List<KnownFinancialAccount>> = accountRepository.getAllFlow()

    fun observeRejectedAccounts(): Flow<List<RejectedFinancialAccount>> = accountRepository.getAllRejectedFlow()

    fun observeConflicts(): Flow<List<AccountConflictItem>> = combine(
        accountRepository.getAllFlow(),
        accountRepository.getAllRejectedFlow(),
        expenseDao.getAllExpenses()
    ) { accounts, rejected, expenses ->
        detectConflicts(accounts, rejected, expenses)
    }

    fun observeUnresolvedTransactions(): Flow<List<TransactionReconciliationItem>> = combine(
        expenseDao.getAllExpenses(),
        accountRepository.getAllFlow(),
        accountRepository.getAllRejectedFlow()
    ) { expenses, accounts, rejected ->
        classifyReconciliationItems(expenses, accounts, rejected)
    }

    fun observeAccountSummaries(
        periodBounds: DateBounds? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Flow<List<AccountOwnershipSummary>> {
        val balDao = effectiveBalanceDao
        val obsFlow = balDao?.getAllObservationsFlow()
            ?: kotlinx.coroutines.flow.flowOf(emptyList())
        val metaFlow = balDao?.getAllMetadataFlow()
            ?: kotlinx.coroutines.flow.flowOf(emptyList())
        return combine(
            accountRepository.getAllFlow(),
            accountRepository.getAllRejectedFlow(),
            metaFlow,
            expenseDao.getAllExpenses(),
            obsFlow
        ) { accounts, rejected, metadata, expenses, observations ->
            buildAccountSummaries(
                accounts = accounts,
                rejected = rejected,
                metadataByAccountId = metadata.associateBy { it.accountId },
                expenses = expenses,
                observations = observations,
                periodBounds = periodBounds,
                nowMillis = nowMillis
            )
        }
    }

    fun observeAccountSummary(
        accountId: String,
        periodBounds: DateBounds? = null,
        nowMillis: Long = System.currentTimeMillis()
    ): Flow<AccountOwnershipSummary?> =
        observeAccountSummaries(periodBounds, nowMillis).map { list ->
            list.firstOrNull { it.account.id == accountId }
        }

    // --- A. Confirm Ownership (Idempotent) ---

    suspend fun confirmAccountOwnership(accountId: String): Result<KnownFinancialAccount> {
        val txResult = runResultTransaction {
            val existing = accountRepository.getById(accountId)
                ?: throw AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Account not found")
            if (accountRepository.isRejected(existing.id) || accountRepository.findMatchingRejection(existing) != null) {
                throw AccountManagementException(
                    AccountManagementErrorCode.ACCOUNT_REJECTED,
                    "Account identity is rejected; explicit restoration is required"
                )
            }
            // Idempotent: if already USER_CONFIRMED + HIGH, preserve timestamps & metadata untouched.
            if (existing.source == AccountSource.USER_CONFIRMED && existing.confidence == IdentityConfidence.HIGH) {
                return@runResultTransaction existing
            }
            val confirmed = existing.copy(
                source = AccountSource.USER_CONFIRMED,
                confidence = IdentityConfidence.HIGH,
                updatedAt = System.currentTimeMillis()
            )
            if (database != null) {
                accountRepository.upsertInTransaction(confirmed)
            } else {
                accountRepository.upsert(confirmed)
            }
        }
        return txResult
    }

    // --- B. Reject Account Impact Preview & Safe Rejection ---

    suspend fun previewRejectionImpact(accountId: String): Result<AccountRejectionImpactPreview> = try {
        val account = accountRepository.getById(accountId)
            ?: return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Account not found"))
        val metadata = effectiveBalanceDao?.getMetadata(accountId)
        val linkedExpenses = expenseDao.getExpensesByAccountId(accountId)
        val observations = effectiveBalanceDao?.getObservationsForAccount(accountId).orEmpty()
        val manualObsCount = observations.count {
            BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual == true
        }
        val relCount = linkedExpenses.count { !it.relationshipId.isNullOrBlank() }
        val pendingCount = linkedExpenses.count { it.isPending }
        val linkedIds = linkedExpenses.map { it.id }.sorted()
        val hasMetadata = metadata != null
        val requiresConfirm = manualObsCount > 0 || hasMetadata
        val fp = computeRejectionFingerprint(accountId, linkedIds, observations.size, manualObsCount, hasMetadata, pendingCount)
        Result.success(
            AccountRejectionImpactPreview(
                accountId = accountId,
                displayName = metadata?.displayName?.takeIf { it.isNotBlank() }
                    ?: account.institutionName?.takeIf { it.isNotBlank() }
                    ?: account.id,
                linkedTransactionCount = linkedExpenses.size,
                pendingTransactionCount = pendingCount,
                affectedBalanceObservationCount = observations.size,
                affectedManualBalanceCount = manualObsCount,
                hasAccountMetadata = hasMetadata,
                affectedRelationshipCount = relCount,
                linkedExpenseIds = linkedIds,
                requiresManualDataConfirmation = requiresConfirm,
                previewFingerprint = fp
            )
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, e.message ?: "Preview failed", e))
    }

    suspend fun rejectAccountWithPreview(
        accountId: String,
        expectedPreview: AccountRejectionImpactPreview? = null,
        confirmManualDataRemoval: Boolean = false,
        reason: String = RejectedFinancialAccount.REASON_USER_REJECTED
    ): Result<Int> {
        val currentPreview = previewRejectionImpact(accountId).getOrElse { return Result.failure(it) }
        if (expectedPreview != null && currentPreview.previewFingerprint != expectedPreview.previewFingerprint) {
            return Result.failure(
                AccountManagementException(
                    AccountManagementErrorCode.STALE_PREVIEW,
                    "Account state changed since preview was generated; please review updated impact"
                )
            )
        }
        if (currentPreview.requiresManualDataConfirmation && !confirmManualDataRemoval) {
            return Result.failure(
                AccountManagementException(
                    AccountManagementErrorCode.MANUAL_DATA_REQUIRES_CONFIRMATION,
                    "Account has manual balance entries or custom metadata that will be removed; explicit confirmation required"
                )
            )
        }
        // Validate rejection identity specificity up front for typed error mapping.
        val account = accountRepository.getById(accountId)
            ?: return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Account not found"))
        try {
            RejectedFinancialAccount.fromAccount(account, reason = reason)
        } catch (e: IllegalArgumentException) {
            return Result.failure(AccountManagementException(AccountManagementErrorCode.INVALID_ACCOUNT, e.message ?: "Invalid account identity", e))
        }
        val res = reconciliationManager.rejectAccount(accountId, reason = reason)
        return res.recoverCatching { throw mapReconciliationError(it) }
    }

    // --- C. Restore Rejected Account ---

    suspend fun restoreRejectedAccount(
        rejectionId: String,
        customInstitutionName: String? = null
    ): Result<KnownFinancialAccount> {
        val res = reconciliationManager.restoreRejectedAccount(rejectionId, customInstitutionName)
        return res.recoverCatching { throw mapReconciliationError(it) }
    }

    // --- D. Rename Account (via existing Room v13 account_metadata.displayName) ---

    suspend fun renameAccount(accountId: String, newDisplayName: String?): Result<AccountMetadata> {
        val balDao = effectiveBalanceDao
            ?: return Result.failure(
                AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, "Account metadata DAO unavailable")
            )
        val trimmed = newDisplayName?.trim()
        if (newDisplayName != null && trimmed.isNullOrEmpty()) {
            return Result.failure(
                AccountManagementException(AccountManagementErrorCode.INVALID_ACCOUNT, "Display name cannot be blank")
            )
        }
        if (trimmed != null && trimmed.length > MAX_DISPLAY_NAME_LENGTH) {
            return Result.failure(
                AccountManagementException(
                    AccountManagementErrorCode.INVALID_ACCOUNT,
                    "Display name exceeds $MAX_DISPLAY_NAME_LENGTH characters"
                )
            )
        }
        return runResultTransaction {
            val existingAcct = accountRepository.getById(accountId)
                ?: throw AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Account not found")
            if (accountRepository.isRejected(existingAcct.id)) {
                throw AccountManagementException(AccountManagementErrorCode.ACCOUNT_REJECTED, "Cannot rename rejected account")
            }
            val currentMeta = balDao.getMetadata(accountId)
            val updated = (currentMeta ?: AccountMetadata(accountId = accountId)).copy(
                displayName = trimmed,
                updatedAt = System.currentTimeMillis()
            )
            balDao.upsertMetadata(updated)
            updated
        }
    }

    // --- E. Account Identity Correction Preview & Safe Guarded Execution ---

    suspend fun previewIdentityCorrection(
        sourceAccountId: String,
        newInstitutionId: String?,
        newInstitutionName: String?,
        newInstrumentType: InstrumentType,
        newAccountSuffix: String
    ): Result<AccountIdentityCorrectionPreview> = try {
        val source = accountRepository.getById(sourceAccountId)
            ?: return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Account not found"))
        val safeSuffix = when (newInstrumentType) {
            InstrumentType.CASH, InstrumentType.WALLET -> ""
            else -> AccountIdentityExtractor.safeSuffix(newAccountSuffix) ?: newAccountSuffix.filter { it.isDigit() }
        }
        val proposedId = KnownFinancialAccount.generateId(newInstitutionId, newInstrumentType, safeSuffix)
        val linkedExpenses = expenseDao.getExpensesByAccountId(sourceAccountId)
        val observations = effectiveBalanceDao?.getObservationsForAccount(sourceAccountId).orEmpty()
        val manualCount = observations.count { BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual == true }

        val collision = proposedId != source.id && accountRepository.getById(proposedId) != null
        val rejCollision = accountRepository.isIdentityRejected(newInstitutionId, newInstrumentType, safeSuffix)

        val (blocked, reason, code) = when {
            rejCollision -> Triple(true, "Proposed identity matches an explicitly rejected account", AccountManagementErrorCode.ACCOUNT_REJECTED)
            collision -> Triple(true, "Proposed identity collides with an existing account; explicit merge required", AccountManagementErrorCode.IDENTITY_CONFLICT)
            newInstrumentType == InstrumentType.UNKNOWN -> Triple(true, "Cannot correct identity to UNKNOWN instrument type", AccountManagementErrorCode.INVALID_ACCOUNT)
            (newInstrumentType == InstrumentType.BANK_ACCOUNT || newInstrumentType == InstrumentType.CARD) && safeSuffix.length !in 3..4 ->
                Triple(true, "Bank accounts and cards require a valid 3-4 digit suffix", AccountManagementErrorCode.INVALID_ACCOUNT)
            else -> Triple(false, null, null)
        }
        Result.success(
            AccountIdentityCorrectionPreview(
                sourceAccountId = sourceAccountId,
                proposedAccountId = proposedId,
                affectedExpenseCount = linkedExpenses.size,
                affectedBalanceObservationCount = observations.size,
                affectedManualBalanceCount = manualCount,
                hasCollisionWithExisting = collision,
                collidesWithRejection = rejCollision,
                isBlocked = blocked,
                blockReason = reason,
                errorCode = code
            )
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, e.message ?: "Correction preview failed", e))
    }

    suspend fun correctAccountIdentity(
        sourceAccountId: String,
        newInstitutionId: String?,
        newInstitutionName: String?,
        newInstrumentType: InstrumentType,
        newAccountSuffix: String,
        confirmManualDataImpact: Boolean = false
    ): Result<KnownFinancialAccount> {
        val preview = previewIdentityCorrection(
            sourceAccountId, newInstitutionId, newInstitutionName, newInstrumentType, newAccountSuffix
        ).getOrElse { return Result.failure(it) }
        if (preview.isBlocked) {
            return Result.failure(
                AccountManagementException(
                    preview.errorCode ?: AccountManagementErrorCode.IDENTITY_CONFLICT,
                    preview.blockReason ?: "Identity correction blocked"
                )
            )
        }
        if (preview.affectedManualBalanceCount > 0 && !confirmManualDataImpact && preview.proposedAccountId != sourceAccountId) {
            return Result.failure(
                AccountManagementException(
                    AccountManagementErrorCode.MANUAL_DATA_REQUIRES_CONFIRMATION,
                    "Changing account identity affects manual balance entries; explicit confirmation required"
                )
            )
        }
        val txResult = runResultTransaction {
            val source = accountRepository.getById(sourceAccountId)
                ?: throw AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Account not found")
            val corrected = KnownFinancialAccount.create(
                institutionId = newInstitutionId,
                institutionName = newInstitutionName,
                accountSuffix = newAccountSuffix,
                instrumentType = newInstrumentType,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.USER_CONFIRMED
            )
            if (corrected.id == source.id) {
                val updated = source.copy(
                    institutionName = corrected.institutionName ?: source.institutionName,
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
                return@runResultTransaction if (database != null) accountRepository.upsertInTransaction(updated) else accountRepository.upsert(updated)
            }
            val balDao = effectiveBalanceDao
            val oldMeta = balDao?.getMetadata(source.id)
            val saved = if (database != null) accountRepository.upsertInTransaction(corrected) else accountRepository.upsert(corrected)
            expenseDao.reassignAccountId(source.id, saved.id)
            if (balDao != null) {
                if (oldMeta != null) {
                    balDao.upsertMetadata(oldMeta.copy(accountId = saved.id, updatedAt = System.currentTimeMillis()))
                }
                val oldManuals = balDao.getObservationsForAccount(source.id)
                    .filter { BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual == true }
                for (m in oldManuals) {
                    balDao.insertObservationIgnore(m.copy(accountId = saved.id))
                }
            }
            if (!accountRepository.deleteById(source.id)) {
                throw AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, "Failed to remove previous account identity")
            }
            saved
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    // --- F. Transaction Reassignment (Single & Bulk) + Unlink ---

    suspend fun previewBulkReassignment(
        expenseIds: List<Int>,
        destinationAccountId: String
    ): Result<BulkReassignmentPreview> = try {
        val uniqueIds = expenseIds.distinct().sorted()
        val dest = accountRepository.getById(destinationAccountId)
        val destRejected = dest != null && (accountRepository.isRejected(dest.id) || accountRepository.findMatchingRejection(dest) != null)

        val expenses = if (uniqueIds.isEmpty()) emptyList() else expenseDao.getExpensesByIds(uniqueIds)
        val byId = expenses.associateBy { it.id }
        val obsByTx = effectiveBalanceDao?.let { dao ->
            uniqueIds.chunked(900).flatMap { dao.getObservationsForTransactions(it) }.groupBy { it.transactionId }
        }.orEmpty()

        var eligible = 0
        var blocked = 0
        var conflict = 0
        var obsChanges = 0
        var relChanges = 0
        val sources = linkedSetOf<String>()
        val blockedReasons = linkedMapOf<Int, AccountManagementErrorCode>()

        for (id in uniqueIds) {
            val exp = byId[id]
            when {
                dest == null -> {
                    blocked++
                    blockedReasons[id] = AccountManagementErrorCode.ACCOUNT_NOT_FOUND
                }
                destRejected -> {
                    blocked++
                    blockedReasons[id] = AccountManagementErrorCode.ACCOUNT_REJECTED
                }
                exp == null -> {
                    blocked++
                    blockedReasons[id] = AccountManagementErrorCode.REASSIGNMENT_BLOCKED
                }
                else -> {
                    exp.accountId?.let { sources.add(it) }
                    val direction = directionOf(exp)
                    val evidenceConflict = !exp.rawText.isNullOrBlank() &&
                        AccountBalanceObservationRecorder.hasConflictingAccountEvidence(exp.rawText!!, dest, direction)
                    if (evidenceConflict) conflict++
                    if (exp.accountId != dest.id) {
                        eligible++
                        obsChanges += obsByTx[id].orEmpty().count {
                            BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
                        }
                        if (TransactionRelationshipType.isInternal(exp.relationshipType)) {
                            relChanges++
                        }
                    } else {
                        blocked++
                        blockedReasons[id] = AccountManagementErrorCode.REASSIGNMENT_BLOCKED
                    }
                }
            }
        }
        val fp = computeBulkFingerprint(uniqueIds, destinationAccountId, byId, obsChanges)
        Result.success(
            BulkReassignmentPreview(
                selectedExpenseIds = uniqueIds,
                destinationAccountId = destinationAccountId,
                selectedCount = uniqueIds.size,
                eligibleCount = eligible,
                blockedCount = blocked,
                conflictCount = conflict,
                sourceAccountIds = sources,
                expectedObservationChanges = obsChanges,
                expectedRelationshipChanges = relChanges,
                blockedReasons = blockedReasons,
                previewFingerprint = fp
            )
        )
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, e.message ?: "Bulk preview failed", e))
    }

    suspend fun reassignTransaction(expenseId: Int, destinationAccountId: String): Result<Expense> {
        val dest = accountRepository.getById(destinationAccountId)
            ?: return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Destination account not found"))
        if (accountRepository.isRejected(dest.id) || accountRepository.findMatchingRejection(dest) != null) {
            return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_REJECTED, "Cannot reassign to rejected account"))
        }
        return reconciliationManager.reassignAccount(expenseId, dest.id)
            .recoverCatching { throw mapReconciliationError(it) }
    }

    suspend fun bulkReassignTransactions(
        expenseIds: List<Int>,
        destinationAccountId: String,
        expectedPreview: BulkReassignmentPreview? = null
    ): Result<Int> {
        val uniqueIds = expenseIds.distinct().sorted()
        if (uniqueIds.isEmpty()) return Result.success(0)

        val currentPreview = previewBulkReassignment(uniqueIds, destinationAccountId).getOrElse { return Result.failure(it) }
        if (expectedPreview != null && currentPreview.previewFingerprint != expectedPreview.previewFingerprint) {
            return Result.failure(
                AccountManagementException(
                    AccountManagementErrorCode.STALE_PREVIEW,
                    "Selected transactions changed since preview was generated"
                )
            )
        }
        val dest = accountRepository.getById(destinationAccountId)
            ?: return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, "Destination account not found"))
        if (accountRepository.isRejected(dest.id) || accountRepository.findMatchingRejection(dest) != null) {
            return Result.failure(AccountManagementException(AccountManagementErrorCode.ACCOUNT_REJECTED, "Cannot reassign to rejected account"))
        }
        return reconciliationManager.bulkReassign(uniqueIds, dest.id)
            .recoverCatching { throw mapReconciliationError(it) }
    }

    suspend fun unlinkTransaction(expenseId: Int): Result<Expense> {
        return reconciliationManager.unlinkAccount(expenseId)
            .recoverCatching { throw mapReconciliationError(it) }
    }

    // --- Pure Deterministic Conflict Detection, Reconciliation Classification, and Summary Contract ---

    companion object {
        const val MAX_DISPLAY_NAME_LENGTH = 60

        private fun directionOf(expense: Expense): TransactionDirection = when {
            expense.type.equals("Credit", ignoreCase = true) -> TransactionDirection.CREDIT
            expense.type.equals("Debit", ignoreCase = true) -> TransactionDirection.DEBIT
            else -> TransactionDirection.UNKNOWN
        }

        private fun computeRejectionFingerprint(
            accountId: String,
            linkedIds: List<Int>,
            obsCount: Int,
            manualObsCount: Int,
            hasMetadata: Boolean,
            pendingCount: Int
        ): Int {
            var h = accountId.hashCode()
            h = 31 * h + linkedIds.hashCode()
            h = 31 * h + obsCount
            h = 31 * h + manualObsCount
            h = 31 * h + if (hasMetadata) 1 else 0
            h = 31 * h + pendingCount
            return h
        }

        private fun computeBulkFingerprint(
            uniqueIds: List<Int>,
            destId: String,
            byId: Map<Int, Expense>,
            obsChanges: Int
        ): Int {
            var h = destId.hashCode()
            h = 31 * h + obsChanges
            for (id in uniqueIds) {
                val e = byId[id]
                h = 31 * h + id
                h = 31 * h + (e?.accountId?.hashCode() ?: 0)
                h = 31 * h + (e?.accountSuffix?.hashCode() ?: 0)
                h = 31 * h + (e?.dateMillis?.hashCode() ?: 0)
            }
            return h
        }

        private fun mapReconciliationError(throwable: Throwable): AccountManagementException = when (throwable) {
            is AccountManagementException -> throwable
            is AccountRejectedException -> AccountManagementException(AccountManagementErrorCode.ACCOUNT_REJECTED, throwable.message ?: "Account is rejected", throwable)
            is AccountIdentityConflictException -> AccountManagementException(AccountManagementErrorCode.IDENTITY_CONFLICT, throwable.message ?: "Identity conflict", throwable)
            is IllegalArgumentException -> {
                val msg = throwable.message.orEmpty()
                val code = if (msg.contains("not found", ignoreCase = true)) {
                    AccountManagementErrorCode.ACCOUNT_NOT_FOUND
                } else {
                    AccountManagementErrorCode.INVALID_ACCOUNT
                }
                AccountManagementException(code, msg.ifBlank { "Invalid request" }, throwable)
            }
            else -> AccountManagementException(AccountManagementErrorCode.DATABASE_FAILURE, throwable.message ?: "Database operation failed", throwable)
        }

        /**
         * Derives the ownership state for an active [KnownFinancialAccount] without duplicating DB state.
         */
        fun deriveOwnershipState(
            account: KnownFinancialAccount,
            conflictsForAccount: List<AccountConflictItem>
        ): AccountOwnershipState {
            val hasBlockingConflict = conflictsForAccount.any {
                it.kind == AccountConflictKind.ACTIVE_VS_REJECTED_EQUIVALENT ||
                    it.kind == AccountConflictKind.LEGACY_CANONICAL_EQUIVALENTS ||
                    it.kind == AccountConflictKind.CONFIRMED_VS_INFERRED_CONFLICT
            }
            if (hasBlockingConflict) return AccountOwnershipState.CONFLICTED
            if (account.instrumentType == InstrumentType.UNKNOWN) return AccountOwnershipState.UNRESOLVED
            if (account.source == AccountSource.USER_CONFIRMED) return AccountOwnershipState.USER_CONFIRMED
            return AccountOwnershipState.DETECTED_UNCONFIRMED
        }

        /**
         * Pure O(N) deterministic account conflict detector covering shared suffixes, instrument
         * collisions, legacy/canonical aliases, active vs rejected equivalents, and unconfirmed wallets.
         */
        fun detectConflicts(
            accounts: List<KnownFinancialAccount>,
            rejected: List<RejectedFinancialAccount>,
            expenses: List<Expense> = emptyList()
        ): List<AccountConflictItem> {
            val conflicts = mutableListOf<AccountConflictItem>()
            val rejectedKeys = rejected.groupBy {
                KnownFinancialAccountRepository.canonicalIdentityKey(it.institutionId, it.instrumentType, it.accountSuffix)
            }
            val rejectedById = rejected.associateBy { it.id }

            // 1. Active vs rejected canonical equivalent
            for (acct in accounts) {
                val key = KnownFinancialAccountRepository.canonicalIdentityKey(acct.institutionId, acct.instrumentType, acct.accountSuffix)
                val matchingRej = rejectedById[acct.id] ?: rejectedKeys[key]?.firstOrNull()
                if (matchingRej != null) {
                    conflicts.add(
                        AccountConflictItem(
                            kind = AccountConflictKind.ACTIVE_VS_REJECTED_EQUIVALENT,
                            primaryAccountId = acct.id,
                            relatedAccountIds = listOf(matchingRej.id),
                            sharedSuffix = acct.accountSuffix.takeIf { it.isNotBlank() },
                            requiresUserDecision = true,
                            explanation = "Active account matches an explicitly rejected identity"
                        )
                    )
                }
                if (acct.instrumentType == InstrumentType.WALLET && acct.source != AccountSource.USER_CONFIRMED) {
                    conflicts.add(
                        AccountConflictItem(
                            kind = AccountConflictKind.PAYMENT_APP_UNCONFIRMED_WALLET,
                            primaryAccountId = acct.id,
                            relatedAccountIds = emptyList(),
                            sharedSuffix = null,
                            requiresUserDecision = true,
                            explanation = "Detected wallet requires explicit user confirmation (payment apps are not assumed to be wallets)"
                        )
                    )
                } else if (acct.source != AccountSource.USER_CONFIRMED && acct.confidence == IdentityConfidence.LOW) {
                    conflicts.add(
                        AccountConflictItem(
                            kind = AccountConflictKind.LOW_CONFIDENCE_INSTITUTION,
                            primaryAccountId = acct.id,
                            relatedAccountIds = emptyList(),
                            sharedSuffix = acct.accountSuffix.takeIf { it.isNotBlank() },
                            requiresUserDecision = true,
                            explanation = "Low-confidence inferred institution requires user confirmation"
                        )
                    )
                }
            }

            // 2. Legacy / canonical duplicate equivalents
            val byCanonical = accounts.groupBy {
                KnownFinancialAccountRepository.canonicalIdentityKey(it.institutionId, it.instrumentType, it.accountSuffix)
            }
            for ((key, group) in byCanonical) {
                if (key.first.isBlank() || group.size <= 1) continue
                val hasConfirmed = group.any { it.source == AccountSource.USER_CONFIRMED }
                val hasInferred = group.any { it.source != AccountSource.USER_CONFIRMED }
                val kind = if (hasConfirmed && hasInferred) {
                    AccountConflictKind.CONFIRMED_VS_INFERRED_CONFLICT
                } else {
                    AccountConflictKind.LEGACY_CANONICAL_EQUIVALENTS
                }
                conflicts.add(
                    AccountConflictItem(
                        kind = kind,
                        primaryAccountId = group.first().id,
                        relatedAccountIds = group.drop(1).map { it.id },
                        sharedSuffix = key.third.takeIf { it.isNotBlank() },
                        requiresUserDecision = true,
                        explanation = "Multiple records share the same canonical financial identity"
                    )
                )
            }

            // 3. Shared suffix across different banks or different instruments
            val bySuffix = accounts.filter { it.accountSuffix.isNotBlank() }.groupBy { it.accountSuffix }
            for ((suffix, group) in bySuffix) {
                if (group.size <= 1) continue
                val distinctInsts = group.mapNotNull {
                    CanonicalInstitutionRegistry.canonicalStorageId(it.institutionId, it.instrumentType)
                }.toSet()
                val distinctInstruments = group.map { it.instrumentType }.toSet()
                if (distinctInsts.size > 1) {
                    conflicts.add(
                        AccountConflictItem(
                            kind = AccountConflictKind.SHARED_SUFFIX_DIFFERENT_BANKS,
                            primaryAccountId = group.first().id,
                            relatedAccountIds = group.drop(1).map { it.id },
                            sharedSuffix = suffix,
                            requiresUserDecision = false,
                            explanation = "Multiple institutions share the same account suffix; suffix alone cannot establish ownership"
                        )
                    )
                }
                if (distinctInstruments.size > 1) {
                    conflicts.add(
                        AccountConflictItem(
                            kind = AccountConflictKind.SHARED_SUFFIX_DIFFERENT_INSTRUMENTS,
                            primaryAccountId = group.first().id,
                            relatedAccountIds = group.drop(1).map { it.id },
                            sharedSuffix = suffix,
                            requiresUserDecision = false,
                            explanation = "Multiple instrument types share the same suffix and must remain separate"
                        )
                    )
                }
            }

            @Suppress("UNUSED_PARAMETER")
            val ignored = expenses.size
            return conflicts
        }

        /**
         * Pure O(N) classifier identifying transactions requiring account reconciliation.
         * Never converts a completed transaction into pending review (`isPending` untouched).
         */
        fun classifyReconciliationItems(
            expenses: List<Expense>,
            accounts: List<KnownFinancialAccount>,
            rejected: List<RejectedFinancialAccount>
        ): List<TransactionReconciliationItem> {
            val activeById = accounts.associateBy { it.id }
            val bySuffix = accounts.filter { it.accountSuffix.isNotBlank() }.groupBy { it.accountSuffix }
            val rejectedById = rejected.associateBy { it.id }
            val rejectedBySuffix = rejected.filter { it.accountSuffix.isNotBlank() }.groupBy { it.accountSuffix }
            val items = mutableListOf<TransactionReconciliationItem>()

            for (exp in expenses) {
                val reasons = mutableListOf<ReconciliationReason>()
                val currentAcct = exp.accountId?.let { activeById[it] }
                val suffix = exp.accountSuffix?.takeIf { it.isNotBlank() }

                if (exp.accountId.isNullOrBlank()) {
                    reasons.add(ReconciliationReason.MISSING_ACCOUNT_ID)
                    if (suffix == null) {
                        reasons.add(ReconciliationReason.MISSING_ACCOUNT_SUFFIX)
                    } else {
                        val suffixMatches = bySuffix[suffix].orEmpty()
                        if (suffixMatches.size > 1) {
                            reasons.add(ReconciliationReason.AMBIGUOUS_ACCOUNT_SUFFIX)
                            reasons.add(ReconciliationReason.MULTIPLE_CANDIDATE_ACCOUNTS)
                        }
                        if (!rejectedBySuffix[suffix].isNullOrEmpty()) {
                            reasons.add(ReconciliationReason.REJECTED_IDENTITY)
                        }
                        if (suffixMatches.isEmpty()) {
                            reasons.add(ReconciliationReason.INSUFFICIENT_OWNERSHIP_EVIDENCE)
                        }
                    }
                } else {
                    if (rejectedById.containsKey(exp.accountId)) {
                        reasons.add(ReconciliationReason.REJECTED_IDENTITY)
                    } else if (currentAcct == null) {
                        reasons.add(ReconciliationReason.ORPHAN_ACCOUNT_ID)
                    } else {
                        if (currentAcct.instrumentType == InstrumentType.WALLET && currentAcct.source != AccountSource.USER_CONFIRMED) {
                            reasons.add(ReconciliationReason.INCORRECTLY_INFERRED_WALLET)
                        }
                        if (!exp.rawText.isNullOrBlank() &&
                            AccountBalanceObservationRecorder.hasConflictingAccountEvidence(exp.rawText!!, currentAcct, directionOf(exp))
                        ) {
                            reasons.add(ReconciliationReason.ACCOUNT_EVIDENCE_MISMATCH)
                            reasons.add(ReconciliationReason.ACCOUNT_IDENTITY_CONFLICT)
                        }
                    }
                }

                if (reasons.isEmpty()) continue

                val candidates = if (suffix != null) {
                    bySuffix[suffix].orEmpty().map { acct ->
                        val cert = when {
                            bySuffix[suffix].orEmpty().size == 1 && acct.source == AccountSource.USER_CONFIRMED -> ReconciliationCertainty.HIGH
                            bySuffix[suffix].orEmpty().size == 1 -> ReconciliationCertainty.MEDIUM
                            else -> ReconciliationCertainty.AMBIGUOUS
                        }
                        val support = buildList {
                            add("Matching account suffix")
                            if (acct.source == AccountSource.USER_CONFIRMED) add("User-confirmed account")
                        }
                        ReconciliationCandidate(acct, support, cert)
                    }
                } else emptyList()

                val hasConflict = ReconciliationReason.ACCOUNT_IDENTITY_CONFLICT in reasons ||
                    ReconciliationReason.AMBIGUOUS_ACCOUNT_SUFFIX in reasons ||
                    ReconciliationReason.ACCOUNT_EVIDENCE_MISMATCH in reasons
                val overallCertainty = when {
                    hasConflict -> ReconciliationCertainty.AMBIGUOUS
                    candidates.size == 1 -> candidates.single().certainty
                    else -> ReconciliationCertainty.LOW
                }

                items.add(
                    TransactionReconciliationItem(
                        expenseId = exp.id,
                        currentAccountId = exp.accountId,
                        accountSuffix = suffix,
                        isPendingTransaction = exp.isPending,
                        reasons = reasons.distinct(),
                        candidates = candidates,
                        certainty = overallCertainty,
                        requiresManualConfirmation = true,
                        reassignmentPermitted = accounts.isNotEmpty(),
                        hasConflictingEvidence = hasConflict
                    )
                )
            }
            return items
        }

        /**
         * Pure O(N) account summary builder reusing [FinancialSummaryEngine] and
         * [HybridAccountBalanceEngine] (exact `Long` paise arithmetic, zero N+1 queries).
         */
        fun buildAccountSummaries(
            accounts: List<KnownFinancialAccount>,
            rejected: List<RejectedFinancialAccount>,
            metadataByAccountId: Map<String, AccountMetadata>,
            expenses: List<Expense>,
            observations: List<AccountBalanceObservation>,
            periodBounds: DateBounds? = null,
            nowMillis: Long = System.currentTimeMillis()
        ): List<AccountOwnershipSummary> {
            val conflicts = detectConflicts(accounts, rejected, expenses)
            val conflictsByAccount = mutableMapOf<String, MutableList<AccountConflictItem>>()
            for (c in conflicts) {
                conflictsByAccount.getOrPut(c.primaryAccountId) { mutableListOf() }.add(c)
                for (rel in c.relatedAccountIds) {
                    conflictsByAccount.getOrPut(rel) { mutableListOf() }.add(c)
                }
            }

            val reconciliationItems = classifyReconciliationItems(expenses, accounts, rejected)
            val unresolvedCountByAccount = mutableMapOf<String, Int>()
            for (item in reconciliationItems) {
                item.currentAccountId?.let { id ->
                    unresolvedCountByAccount[id] = (unresolvedCountByAccount[id] ?: 0) + 1
                }
            }

            val expensesByAccount = expenses.filter { !it.accountId.isNullOrBlank() }.groupBy { it.accountId!! }
            val obsByAccount = observations.groupBy { it.accountId }

            return accounts.map { acct ->
                val acctExpenses = expensesByAccount[acct.id].orEmpty()
                val scopedExpenses = if (periodBounds != null) {
                    acctExpenses.filter { periodBounds.contains(it.dateMillis) }
                } else acctExpenses
                val acctObs = obsByAccount[acct.id].orEmpty()
                val meta = metadataByAccountId[acct.id]
                val acctConflicts = conflictsByAccount[acct.id].orEmpty()

                val finSummary = FinancialSummaryEngine.summarize(
                    expenses = scopedExpenses,
                    bounds = periodBounds,
                    accountScope = acct.id
                )
                val bal = HybridAccountBalanceEngine.computeAccountBalance(
                    account = acct,
                    allObservations = acctObs,
                    allExpenses = acctExpenses,
                    metadata = meta
                )

                val totalInflow = finSummary.grossIncomePaise + finSummary.refundsPaise + finSummary.internalInPaise
                val totalOutflow = finSummary.grossExpensesPaise + finSummary.internalOutPaise
                val netMovement = totalInflow - totalOutflow
                val unresolvedCount = unresolvedCountByAccount[acct.id] ?: 0
                val ownershipState = deriveOwnershipState(acct, acctConflicts)

                AccountOwnershipSummary(
                    account = acct,
                    metadata = meta,
                    displayName = meta?.displayName?.takeIf { it.isNotBlank() }
                        ?: acct.institutionName?.takeIf { it.isNotBlank() }
                        ?: acct.id,
                    ownershipState = ownershipState,
                    conflicts = acctConflicts,
                    linkedTransactionCount = scopedExpenses.size,
                    completedTransactionCount = scopedExpenses.count { !it.isPending },
                    pendingTransactionCount = finSummary.pendingCount,
                    creditCount = finSummary.confirmedCreditCount + finSummary.refundCount,
                    debitCount = finSummary.confirmedDebitCount,
                    totalInflowPaise = totalInflow,
                    totalOutflowPaise = totalOutflow,
                    netMovementPaise = netMovement,
                    latestTransactionMillis = scopedExpenses.maxOfOrNull { it.dateMillis },
                    latestBalancePaise = bal.balancePaise,
                    balanceAsOfMillis = bal.asOfMillis,
                    balanceSource = bal.anchorObservation?.source,
                    balanceReliability = bal.reliability,
                    isBalanceKnown = bal.isKnown,
                    isBalanceStale = bal.isStale(nowMillis),
                    hasConflictingBalance = bal.reconciliationState == BalanceReconciliationState.DISCREPANCY ||
                        bal.reconciliationState == BalanceReconciliationState.AMBIGUOUS_ORDER,
                    unresolvedTransactionCount = unresolvedCount,
                    requiresReconciliation = unresolvedCount > 0 || ownershipState == AccountOwnershipState.CONFLICTED ||
                        ownershipState == AccountOwnershipState.DETECTED_UNCONFIRMED,
                    periodBounds = periodBounds
                )
            }
        }
    }
}
