package com.subhashrelangi.arctrackr.engine.persistence

import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticEventManager
import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticCategory
import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticReasonCode
import com.subhashrelangi.arctrackr.engine.pipeline.*

import android.content.Context
import androidx.room.withTransaction
import com.subhashrelangi.arctrackr.utils.IgnoreRule
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.isPaymentReturn
import com.subhashrelangi.arctrackr.engine.account.*
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.category.*
import com.subhashrelangi.arctrackr.engine.notification.BudgetAlertTrigger
import com.subhashrelangi.arctrackr.security.SecureLogger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Result of attempting to persist or correlate a transaction candidate in the Room database (Step 8).
 */
sealed class ExpensePersistenceResult {
    open val matchResult: KnownFinancialAccountMatchResult? get() = null
    open val accountEnrichment: AccountEnrichment? get() = matchResult?.accountEnrichment

    data class Inserted(val expense: Expense, val isPending: Boolean, val reason: String, override val matchResult: KnownFinancialAccountMatchResult? = null) : ExpensePersistenceResult()
    data class Updated(val updatedExpense: Expense, val previousExpense: Expense, val changeDescription: String, override val matchResult: KnownFinancialAccountMatchResult? = null) : ExpensePersistenceResult()
    data class SkippedDuplicate(val existingExpense: Expense, val reason: String, override val matchResult: KnownFinancialAccountMatchResult? = null) : ExpensePersistenceResult()
    data class Enriched(val enrichedExpense: Expense, val correlationInfo: String, override val matchResult: KnownFinancialAccountMatchResult? = null) : ExpensePersistenceResult()
    data class ReviewPending(val expense: Expense, val reason: String, override val matchResult: KnownFinancialAccountMatchResult? = null) : ExpensePersistenceResult()
    data class IgnoredNonFinancial(val reason: String) : ExpensePersistenceResult()
    data class Rejected(val reason: String) : ExpensePersistenceResult()
    data class Error(val throwable: Throwable, val message: String) : ExpensePersistenceResult()
}

/**
 * Step 8: Transaction Persistence Manager.
 *
 * Connects the in-memory Steps 1-7 transaction processing pipeline with ArcTrackr's
 * Room database and Pending Expenses workflow.
 *
 * Responsibilities:
 * 1. Safe end-to-end execution: Capture -> Normalization -> Classification -> Extraction -> Validation -> Dedup -> Persistence.
 * 2. Strict idempotency: Never inserts duplicate records on repeated processing.
 * 3. Pending integration: Candidates requiring review or in pending status are routed to Pending Expenses (isPending = true).
 * 4. Cross-source correlation: Enriches existing rows (e.g. notification + bank SMS) without creating duplicate entries.
 * 5. Manual expense safety: Protects user-created manual expenses from being overwritten by notifications.
 * 6. Concurrency and exception safety: Guaranteed non-crashing operation with linear execution mutex.
 */
object TransactionPersistenceManager {

    private const val TAG = "TxnPersistenceManager"

    // Mutex ensuring concurrent incoming notifications/SMS do not race to insert duplicate rows
    private val pipelineMutex = Mutex()

    // Optional listener for debugging and testing verification
    var persistenceListener: ((ExpensePersistenceResult) -> Unit)? = null

    // Milestone 4: Optional account matcher for live notification account enrichment
    var matcher: KnownFinancialAccountMatcher? = null

    // Milestone 11: Optional rule and alias managers for user-defined categorization
    var ruleManager: CategoryRuleManager? = null
    var aliasManager: MerchantAliasManager? = null
    var categoryDao: com.subhashrelangi.arctrackr.data.TransactionCategoryDao? = null
    @Volatile
    var accountBalanceDao: com.subhashrelangi.arctrackr.data.AccountBalanceDao? = null
    private var activeCategoryIdsCache: Set<String>? = null
    private var activeCategoryIdsVersion: Long = -1L

    // Track the bound database so closing/reopening a DB never leaves stale managers behind.
    @Volatile
    private var boundDatabase: AppDatabase? = null

    /**
     * Clears cached rules, aliases, and active categories across all manager instances.
     */
    fun invalidateCategoryCaches() {
        activeCategoryIdsCache = null
        activeCategoryIdsVersion = -1L
        ruleManager?.invalidateCache() ?: CategoryKnowledgeCache.invalidateRules()
        aliasManager?.invalidateCache() ?: CategoryKnowledgeCache.invalidateAliases()
        CategoryKnowledgeCache.invalidateCategories()
    }

    /**
     * Clears bound database and all singleton manager references (used when databases are replaced/closed).
     */
    fun reset() {
        boundDatabase = null
        matcher = null
        categoryDao = null
        accountBalanceDao = null
        ruleManager = null
        aliasManager = null
        invalidateCategoryCaches()
    }

    /**
     * Initializes managers safely from [AppDatabase] and rebinds if the database instance changed
     * or the previously bound database was closed.
     */
    fun ensureInitialized(database: AppDatabase) {
        val prev = boundDatabase
        val stale = prev !== database || !prev.isOpen
        if (stale) {
            boundDatabase = database
            val accountRepo = com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository(
                database.knownFinancialAccountDao(),
                database.rejectedFinancialAccountDao()
            )
            matcher = KnownFinancialAccountMatcher(accountRepo)
            categoryDao = database.transactionCategoryDao()
            accountBalanceDao = database.accountBalanceDao()
            ruleManager = CategoryRuleManager(database.userCategoryRuleDao(), database.transactionCategoryDao())
            aliasManager = MerchantAliasManager(database.merchantAliasDao())
            invalidateCategoryCaches()
            return
        }
        if (matcher == null) {
            val accountRepo = com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository(
                database.knownFinancialAccountDao(),
                database.rejectedFinancialAccountDao()
            )
            matcher = KnownFinancialAccountMatcher(accountRepo)
        }
        if (categoryDao == null) {
            categoryDao = database.transactionCategoryDao()
        }
        if (accountBalanceDao == null) {
            accountBalanceDao = database.accountBalanceDao()
        }
        if (ruleManager == null) {
            ruleManager = CategoryRuleManager(database.userCategoryRuleDao(), database.transactionCategoryDao())
        }
        if (aliasManager == null) {
            aliasManager = MerchantAliasManager(database.merchantAliasDao())
        }
    }

    /**
     * Resolves active (non-archived) category IDs using version-guarded caching.
     */
    suspend fun resolveActiveCategoryIds(explicit: Set<String>? = null): Set<String>? {
        if (explicit != null) return explicit
        val dao = categoryDao ?: return null
        return try {
            val observedVersion = CategoryKnowledgeCache.categoriesVersion()
            val cached = activeCategoryIdsCache
            if (cached != null && activeCategoryIdsVersion == observedVersion) {
                return cached
            }
            val ids = dao.getActive().mapTo(HashSet()) { it.id }
            if (CategoryKnowledgeCache.categoriesVersion() == observedVersion) {
                activeCategoryIdsCache = ids
                activeCategoryIdsVersion = observedVersion
            }
            ids
        } catch (e: Exception) {
            SecureLogger.e(TAG, "Failed to resolve active category IDs", e)
            null
        }
    }

    /**
     * Resolves active user category rules safely without blocking.
     */
    suspend fun resolveActiveRules(userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>? = null): List<com.subhashrelangi.arctrackr.data.UserCategoryRule>? {
        if (userRules != null) return userRules
        return try {
            ruleManager?.getActiveRules()
        } catch (e: Exception) {
            SecureLogger.e(TAG, "Failed to resolve active category rules", e)
            null
        }
    }

    /**
     * Resolves active merchant aliases safely without blocking.
     */
    suspend fun resolveActiveAliases(merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>? = null): List<com.subhashrelangi.arctrackr.data.MerchantAlias>? {
        if (merchantAliases != null) return merchantAliases
        return try {
            aliasManager?.getActiveAliases()
        } catch (e: Exception) {
            SecureLogger.e(TAG, "Failed to resolve active merchant aliases", e)
            null
        }
    }

    /**
     * Complete pipeline entry point for a captured notification using ExpenseDao.
     * Supports one notification containing 0, 1, or N independent transaction candidates.
     */
    suspend fun processCapturedNotification(
        captured: CapturedNotificationInfo,
        dao: ExpenseDao,
        accountMatcher: KnownFinancialAccountMatcher? = matcher,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>? = null,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>? = null
    ): ExpensePersistenceResult {
        val results = processCapturedNotificationAll(captured, dao, accountMatcher, userRules, merchantAliases)
        return primaryResult(results)
    }

    private fun primaryResult(results: List<ExpensePersistenceResult>): ExpensePersistenceResult {
        return results.firstOrNull { it is ExpensePersistenceResult.Inserted || it is ExpensePersistenceResult.ReviewPending || it is ExpensePersistenceResult.Updated || it is ExpensePersistenceResult.Enriched }
            ?: results.firstOrNull()
            ?: ExpensePersistenceResult.IgnoredNonFinancial("No transactions processed")
    }

    /**
     * Processes all transaction candidates found within a captured notification.
     */
    suspend fun processCapturedNotificationAll(
        captured: CapturedNotificationInfo,
        dao: ExpenseDao,
        accountMatcher: KnownFinancialAccountMatcher? = matcher,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>? = null,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>? = null,
        ignoreRules: List<IgnoreRule> = emptyList(),
        mayPersist: () -> Boolean = { true }
    ): List<ExpensePersistenceResult> {
        return try {
            val candidates = when (val analysis = TransactionAnalysis.analyze(captured, TransactionAnalysis.Mode.DIRECT, ignoreRules)) {
                is TransactionAnalysis.Candidates -> analysis.items
                is TransactionAnalysis.Ignored -> {
                    SecureLogger.d(TAG, "Notification ${captured.notificationKey} ignored: ${analysis.reason}")
                    val res = ExpensePersistenceResult.IgnoredNonFinancial(analysis.reason)
                    persistenceListener?.invoke(res)
                    return listOf(res)
                }
            }

            val effectiveMatcher = accountMatcher ?: matcher
            val activeRules = resolveActiveRules(userRules)
            val activeAliases = resolveActiveAliases(merchantAliases)
            val activeCategoryIds = resolveActiveCategoryIds()

            val results = mutableListOf<ExpensePersistenceResult>()
            val claimedRecordIds = mutableSetOf<String>()
            for (validated in candidates) {
                val candidate = validated.candidate
                if (validated.isRejected) {
                    val reason = validated.rejectionReasons.joinToString("; ").ifBlank { "Validation rejected" }
                    DiagnosticEventManager.logEvent(
                        DiagnosticCategory.VALIDATION_REJECTED,
                        packageName = candidate.packageName,
                        reason = reason
                    )
                    SecureLogger.d(TAG, "Notification candidate ${candidate.sourceNotificationKey} rejected by validator: $reason")
                    val res = ExpensePersistenceResult.Rejected("Transaction candidate rejected: $reason")
                    persistenceListener?.invoke(res)
                    results.add(res)
                    continue
                }

                // Invariant Guard: Strictly reject absent or non-positive amount
                val amount = candidate.amount
                if (amount == null || amount <= 0.0 || amount.isNaN() || amount.isInfinite()) {
                    DiagnosticEventManager.logEvent(
                        DiagnosticCategory.AMOUNT_UNAVAILABLE,
                        packageName = candidate.packageName,
                        reason = "invalid_or_missing_amount"
                    )
                    SecureLogger.d(TAG, "Notification candidate ${candidate.sourceNotificationKey} rejected: invalid amount")
                    val res = ExpensePersistenceResult.Rejected("Transaction amount is absent, non-positive, or non-finite: $amount")
                    persistenceListener?.invoke(res)
                    results.add(res)
                    continue
                }

                // Direction Invariant Gate: Never coerce UNKNOWN direction into Debit or Credit.
                // Persist genuine positive-amount non-failed events as recoverable pending Review rows (type = "Unknown").
                if (candidate.direction == TransactionDirection.UNKNOWN) {
                    DiagnosticEventManager.logReasonCode(
                        DiagnosticCategory.DIRECTION_AMBIGUOUS,
                        DiagnosticReasonCode.DIRECTION_UNKNOWN,
                        candidate.packageName
                    )
                    if (candidate.status == TransactionStatus.FAILED || candidate.status == TransactionStatus.DECLINED) {
                        val res = ExpensePersistenceResult.Rejected("Failed or declined event without confirmed direction")
                        persistenceListener?.invoke(res)
                        results.add(res)
                        continue
                    }
                    val res = persistPendingUnknownDirection(validated, dao, effectiveMatcher, userRules, merchantAliases, null)
                    persistenceListener?.invoke(res)
                    results.add(res)
                    continue
                }

                // Step 6.5: Known Financial Account Matching & Enrichment (Milestone 4)
                val matchResult = effectiveMatcher?.match(candidate) ?: KnownFinancialAccountMatchResult.NoAccountData
                val enrichedCandidate = if (matchResult is KnownFinancialAccountMatchResult.Matched) {
                    candidate.copy(
                        accountEnrichment = matchResult.enrichment,
                        accountMatchResult = matchResult
                    )
                } else {
                    candidate.copy(
                        accountMatchResult = matchResult
                    )
                }
                val enrichedValidated = validated.copy(candidate = enrichedCandidate)

                val res = processValidatedCandidate(
                    validated = enrichedValidated,
                    dao = dao,
                    claimedRecordIds = claimedRecordIds,
                    userRules = activeRules,
                    merchantAliases = activeAliases,
                    availableCategoryIds = activeCategoryIds,
                    mayPersist = mayPersist,
                    accountRepositoryOverride = effectiveMatcher?.repository
                )
                results.add(res)
            }

            results
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            SecureLogger.e(TAG, "Unhandled error in processCapturedNotificationAll", e)
            val res = ExpensePersistenceResult.Error(e, e.message ?: "Pipeline processing error")
            persistenceListener?.invoke(res)
            listOf(res)
        }
    }

    /**
     * Complete pipeline entry point for a captured notification using Context/Database.
     */
    suspend fun processCapturedNotification(
        context: Context,
        captured: CapturedNotificationInfo,
        database: AppDatabase = AppDatabase.getDatabase(context)
    ): ExpensePersistenceResult {
        return primaryResult(processCapturedNotificationAll(context, captured, database))
    }

    internal suspend fun dispatchCommitted(
        results: List<ExpensePersistenceResult>,
        notify: suspend (List<Expense>) -> Unit
    ) {
        val committed = results.filterIsInstance<ExpensePersistenceResult.Inserted>()
            .filterNot { it.isPending }.map { it.expense }
        if (committed.isNotEmpty()) notify(committed)
    }

    suspend fun processCapturedNotificationAll(
        context: Context,
        captured: CapturedNotificationInfo,
        database: AppDatabase = AppDatabase.getDatabase(context),
        ignoreRules: List<IgnoreRule> = emptyList(),
        mayPersist: () -> Boolean = { true }
    ): List<ExpensePersistenceResult> {
        ensureInitialized(database)
        val results = processCapturedNotificationAll(
            captured, database.expenseDao(), matcher,
            ignoreRules = ignoreRules, mayPersist = mayPersist
        )
        dispatchCommitted(results) { BudgetAlertTrigger.onTransactionsCommitted(context, it) }
        return results
    }

    /**
     * Unified pipeline entry point for any [TransactionSourceEvent] (Notification or SMS_HISTORY)
     * using [ExpenseDao] (Milestone 1).
     */
    suspend fun processSourceEvent(
        event: TransactionSourceEvent,
        dao: ExpenseDao
    ): List<ExpensePersistenceResult> {
        val captured = event.toCapturedNotificationInfo()
        return processCapturedNotificationAll(captured, dao)
    }

    suspend fun processSourceEvent(
        context: Context,
        event: TransactionSourceEvent,
        database: AppDatabase = AppDatabase.getDatabase(context),
        ignoreRules: List<IgnoreRule> = emptyList(),
        mayPersist: () -> Boolean = { true }
    ): List<ExpensePersistenceResult> {
        ensureInitialized(database)
        val results = processCapturedNotificationAll(
            event.toCapturedNotificationInfo(), database.expenseDao(),
            ignoreRules = ignoreRules, mayPersist = mayPersist
        )
        dispatchCommitted(results) { BudgetAlertTrigger.onTransactionsCommitted(context, it) }
        return results
    }

    /**
     * Pipeline entry point for historical SMS messages using ExpenseDao.
     */
    suspend fun processSms(
        smsId: String,
        sender: String,
        body: String,
        timestamp: Long,
        dao: ExpenseDao
    ): ExpensePersistenceResult {
        return primaryResult(processSourceEvent(smsEvent(smsId, sender, body, timestamp), dao))
    }

    private fun smsEvent(smsId: String, sender: String, body: String, timestamp: Long) =
        TransactionSourceEvent(
            sourceType = TransactionSourceType.SMS_HISTORY,
            sourceId = "sms_$smsId",
            sender = sender,
            rawText = body,
            eventTimestamp = timestamp,
            title = sender,
            category = "sms"
        )

    /**
     * Pipeline entry point for historical SMS messages using Context/Database.
     */
    suspend fun processSms(
        context: Context,
        smsId: String,
        sender: String,
        body: String,
        timestamp: Long,
        database: AppDatabase = AppDatabase.getDatabase(context)
    ): ExpensePersistenceResult {
        return primaryResult(processSourceEvent(context, smsEvent(smsId, sender, body, timestamp), database))
    }

    /**
     * Processes a validated candidate through deduplication and persists the result.
     */
    suspend fun processValidatedCandidate(
        validated: ValidatedTransactionCandidate,
        dao: ExpenseDao,
        claimedRecordIds: MutableSet<String>? = null,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>? = null,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>? = null,
        availableCategoryIds: Set<String>? = null,
        mayPersist: () -> Boolean = { true },
        bankNoteName: String? = null,
        accountSynchronizer: com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer? = null,
        candidateAccountIdentity: FinancialAccountIdentity? = null,
        accountRepositoryOverride: com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository? = null,
        onCommitted: (suspend (ExpensePersistenceResult) -> Unit)? = null
    ): ExpensePersistenceResult {
        if (validated.isRejected) {
            val reason = validated.rejectionReasons.joinToString("; ").ifBlank { "Validation rejected" }
            val res = ExpensePersistenceResult.Rejected("Transaction candidate rejected: $reason")
            persistenceListener?.invoke(res)
            return res
        }

        // Never silently coerce UNKNOWN direction into Debit or Credit (EXT-010).
        // Genuine positive-amount non-failed events are persisted as recoverable pending Review rows (type = "Unknown"),
        // excluded from all confirmed analytics/totals until the user explicitly chooses Debit or Credit.
        if (validated.candidate.direction == TransactionDirection.UNKNOWN) {
            DiagnosticEventManager.logReasonCode(
                DiagnosticCategory.DIRECTION_AMBIGUOUS,
                DiagnosticReasonCode.DIRECTION_UNKNOWN,
                validated.candidate.packageName
            )
            val c = validated.candidate
            val amt = c.amount
            val isRecoverable = amt != null && amt > 0.0 && !amt.isNaN() && !amt.isInfinite() &&
                c.status != TransactionStatus.FAILED && c.status != TransactionStatus.DECLINED
            val outcome = if (isRecoverable) {
                persistPendingUnknownDirection(validated, dao, null, userRules, merchantAliases, availableCategoryIds, bankNoteName, onCommitted)
            } else {
                val reason = if (c.status == TransactionStatus.REVERSED) {
                    "Reversal lacks a confirmed direction"
                } else {
                    "Transaction direction is unknown or conflicting"
                }
                ExpensePersistenceResult.Rejected(reason)
            }
            persistenceListener?.invoke(outcome)
            return outcome
        }

        val amount = validated.candidate.amount
        if (amount == null || amount <= 0.0 || amount.isNaN() || amount.isInfinite()) {
            DiagnosticEventManager.logReasonCode(
                DiagnosticCategory.AMOUNT_UNAVAILABLE,
                DiagnosticReasonCode.AMOUNT_MISSING,
                validated.candidate.packageName
            )
            val res = ExpensePersistenceResult.Rejected("Transaction amount is absent, non-positive, or non-finite")
            persistenceListener?.invoke(res)
            return res
        }

        val result = try {
            val rules = resolveActiveRules(userRules)
            val aliases = resolveActiveAliases(merchantAliases)
            val activeCategoryIds = resolveActiveCategoryIds(availableCategoryIds)
            val candidate = validated.candidate
            val key = candidate.sourceNotificationKey
            pipelineMutex.withLock {
                var matchedId: String? = null
                val saved = dao.withLedgerTransaction {
                    // EXT-017: For multi-transaction sub-events (sms_X#0, sms_X#1), check exact sub-event key
                    // only so deleting one transaction never suppresses its surviving sibling transactions!
                    if (key.isNotBlank() && dao.isSourceKeyTombstoned(key)) {
                        val skipped = ExpensePersistenceResult.SkippedDuplicate(
                            mapToExpense(candidate, false, userRules = rules, merchantAliases = aliases, availableCategoryIds = activeCategoryIds),
                            "Transaction source was previously deleted by user", candidate.accountMatchResult
                        )
                        onCommitted?.invoke(skipped)
                        return@withLedgerTransaction skipped
                    }
                    val expenses = findTargetedCandidates(validated, dao)
                    val records = recordsForMatching(expenses, dao)
                    val decision = TransactionDeduplicator.evaluate(validated, records, claimedRecordIds.orEmpty())
                    if (!mayPersist()) {
                        val blocked = ExpensePersistenceResult.Rejected("Source tracking was disabled")
                        onCommitted?.invoke(blocked)
                        return@withLedgerTransaction blocked
                    }
                    matchedId = decision.matchedRecordId
                    val original = if (candidate.returnType != null && !decision.needsReview)
                        PaymentReturnLinker.original(candidate, expenses, records) else null
                    val rawOutcome = applyDecision(
                        decision, dao, expenses, rules, aliases, activeCategoryIds, original,
                        accountRepository = accountRepositoryOverride ?: accountSynchronizer?.repository ?: matcher?.repository
                    )
                    val noteOutcome = if (!bankNoteName.isNullOrBlank()) {
                        attachBankNoteIfMissing(rawOutcome, bankNoteName, dao)
                    } else rawOutcome
                    val outcome = synchronizeAndLinkIfEligible(
                        result = noteOutcome,
                        candidate = candidate,
                        dao = dao,
                        accountSynchronizer = accountSynchronizer,
                        candidateAccountIdentity = candidateAccountIdentity
                    )
                    onCommitted?.invoke(outcome)
                    outcome
                }
                matchedId?.let { claimedRecordIds?.add(it) }
                saved
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            DiagnosticEventManager.logEvent(
                DiagnosticCategory.PERSISTENCE_FAILED,
                packageName = validated.candidate.packageName,
                reason = "db_write_error"
            )
            SecureLogger.e(TAG, "Error persisting validated transaction candidate", e)
            ExpensePersistenceResult.Error(e, e.message ?: "Database persistence error")
        }
        persistenceListener?.invoke(result)
        return result
    }

    private suspend fun synchronizeAndLinkIfEligible(
        result: ExpensePersistenceResult,
        candidate: StructuredTransactionCandidate,
        dao: ExpenseDao,
        accountSynchronizer: com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer?,
        candidateAccountIdentity: FinancialAccountIdentity?
    ): ExpensePersistenceResult {
        if (accountSynchronizer == null || candidateAccountIdentity == null) return result
        val lifecycle = AccountRegistrationLifecycleOutcome.fromPersistenceResult(result)
        val syncedAccount = try {
            val (_, account) = accountSynchronizer.evaluateAndSynchronize(
                identity = candidateAccountIdentity,
                lifecycleOutcome = lifecycle
            )
            account
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Preserve committed expense safely; never leave a dangling accountId.
            DiagnosticEventManager.logReasonCode(
                DiagnosticCategory.PERSISTENCE_FAILED,
                DiagnosticReasonCode.ACCOUNT_SYNC_DEFERRED,
                candidate.packageName
            )
            SecureLogger.w(TAG, "Account registry sync deferred; valid expense preserved without dangling account link")
            null
        } ?: return result

        // Verify persisted account actually exists and is not rejected before linking Expense.accountId.
        val repo = accountSynchronizer.repository ?: return result
        if (repo.isRejected(syncedAccount.id) || repo.getById(syncedAccount.id) == null) return result

        return when (result) {
            is ExpensePersistenceResult.Inserted -> {
                val exp = result.expense
                val suffixCompat = exp.accountSuffix.isNullOrBlank() ||
                    syncedAccount.accountSuffix.isBlank() ||
                    exp.accountSuffix == syncedAccount.accountSuffix
                if (exp.id > 0 && exp.accountId == null && suffixCompat) {
                    val newSuffix = exp.accountSuffix ?: syncedAccount.accountSuffix.ifBlank { null }
                    dao.updateAccountMetadata(exp.id, syncedAccount.id, newSuffix)
                    val linked = exp.copy(accountId = syncedAccount.id, accountSuffix = newSuffix)
                    if (!linked.isPending) {
                        recordBalanceObservationsIfEligible(candidate, linked)
                    }
                    result.copy(expense = linked)
                } else result
            }
            is ExpensePersistenceResult.Updated -> {
                val exp = result.updatedExpense
                val suffixCompat = exp.accountSuffix.isNullOrBlank() ||
                    syncedAccount.accountSuffix.isBlank() ||
                    exp.accountSuffix == syncedAccount.accountSuffix
                if (exp.id > 0 && exp.accountId == null && suffixCompat) {
                    val newSuffix = exp.accountSuffix ?: syncedAccount.accountSuffix.ifBlank { null }
                    dao.updateAccountMetadata(exp.id, syncedAccount.id, newSuffix)
                    val linked = exp.copy(accountId = syncedAccount.id, accountSuffix = newSuffix)
                    if (!linked.isPending) {
                        recordBalanceObservationsIfEligible(candidate, linked)
                    }
                    result.copy(updatedExpense = linked)
                } else result
            }
            is ExpensePersistenceResult.Enriched -> {
                val exp = result.enrichedExpense
                val suffixCompat = exp.accountSuffix.isNullOrBlank() ||
                    syncedAccount.accountSuffix.isBlank() ||
                    exp.accountSuffix == syncedAccount.accountSuffix
                if (exp.id > 0 && exp.accountId == null && suffixCompat) {
                    val newSuffix = exp.accountSuffix ?: syncedAccount.accountSuffix.ifBlank { null }
                    dao.updateAccountMetadata(exp.id, syncedAccount.id, newSuffix)
                    val linked = exp.copy(accountId = syncedAccount.id, accountSuffix = newSuffix)
                    if (!linked.isPending) {
                        recordBalanceObservationsIfEligible(candidate, linked)
                    }
                    result.copy(enrichedExpense = linked)
                } else result
            }
            is ExpensePersistenceResult.ReviewPending -> {
                // Only link to an ALREADY existing account (policy returns MATCH_EXISTING_ONLY).
                val exp = result.expense
                val suffixCompat = exp.accountSuffix.isNullOrBlank() ||
                    syncedAccount.accountSuffix.isBlank() ||
                    exp.accountSuffix == syncedAccount.accountSuffix
                if (exp.id > 0 && exp.accountId == null && suffixCompat) {
                    val newSuffix = exp.accountSuffix ?: syncedAccount.accountSuffix.ifBlank { null }
                    dao.updateAccountMetadata(exp.id, syncedAccount.id, newSuffix)
                    result.copy(expense = exp.copy(accountId = syncedAccount.id, accountSuffix = newSuffix))
                } else result
            }
            else -> result
        }
    }

    private suspend fun attachBankNoteIfMissing(
        result: ExpensePersistenceResult,
        institutionName: String,
        dao: ExpenseDao
    ): ExpensePersistenceResult {
        val bankToken = "Bank: $institutionName"
        return when (result) {
            is ExpensePersistenceResult.Inserted -> {
                val currentNote = result.expense.note
                if (currentNote == null || !currentNote.contains(bankToken)) {
                    val enrichedNote = if (currentNote.isNullOrBlank()) bankToken else "$bankToken | $currentNote"
                    val enriched = result.expense.copy(note = enrichedNote)
                    dao.update(enriched)
                    result.copy(expense = enriched)
                } else result
            }
            is ExpensePersistenceResult.ReviewPending -> {
                val currentNote = result.expense.note
                if (currentNote == null || !currentNote.contains(bankToken)) {
                    val enrichedNote = if (currentNote.isNullOrBlank()) bankToken else "$bankToken | $currentNote"
                    val enriched = result.expense.copy(note = enrichedNote)
                    dao.update(enriched)
                    result.copy(expense = enriched)
                } else result
            }
            else -> result
        }
    }

    internal suspend fun recordsForMatching(
        expenses: List<Expense>, dao: ExpenseDao
    ): List<TransactionRecord> {
        val evidence = dao.evidenceByExpense(expenses.map { it.id })
        return expenses.map { TransactionRecord.fromExpense(it, evidence[it.id].orEmpty()) }
    }

    /**
     * Performs targeted lookup of relevant past candidates rather than loading the entire table.
     * Order of lookup:
     * 1. Exact notificationKey / source identity
     * 2. Time-window candidates within 48 hours (max window for reference or fingerprint correlation)
     * 3. Any active pending expenses
     * 4. For returns, structured references outside the normal 48-hour window
     */
    suspend fun findTargetedCandidates(
        validated: ValidatedTransactionCandidate,
        dao: ExpenseDao
    ): List<Expense> {
        val key = validated.candidate.sourceNotificationKey
        val sourcePayments = if (key.isBlank()) emptyList() else dao.findSourcePayments(key)
        if (key.startsWith("sms_") && sourcePayments.isNotEmpty()) return sourcePayments

        val candTime = if (validated.candidate.transactionTimestamp > 0) {
            validated.candidate.transactionTimestamp
        } else if (validated.candidate.postTime > 0) {
            validated.candidate.postTime
        } else {
            System.currentTimeMillis()
        }
        val windowMs = TransactionDeduplicator.REFERENCE_ID_CORRELATION_WINDOW_MS
        val windowStart = candTime - windowMs
        val windowEnd = candTime + windowMs

        val windowExpenses = dao.getExpensesBetween(windowStart, windowEnd)
        val pendingExpenses = dao.getPendingExpensesList()

        val candidateMap = LinkedHashMap<Int, Expense>()
        for (expense in sourcePayments) candidateMap[expense.id] = expense
        // Look up reliable references globally (indexed in v12) so ultra-delayed SMS >48h still match (TSD-012).
        val reliableRefs = PaymentReturnLinker.references(validated.candidate)
        if (reliableRefs.isNotEmpty()) {
            for (expense in dao.paymentsByReference(reliableRefs)) candidateMap[expense.id] = expense
        }
        for (expense in windowExpenses) {
            candidateMap[expense.id] = expense
        }
        val postTime = validated.candidate.postTime
        if (postTime > 0 && Math.abs(postTime - candTime) > windowMs) {
            for (expense in dao.getExpensesBetween(postTime - windowMs, postTime + windowMs)) {
                candidateMap[expense.id] = expense
            }
        }
        for (expense in pendingExpenses) {
            candidateMap[expense.id] = expense
        }
        return candidateMap.values.toList()
    }

    suspend fun processValidatedCandidate(
        validated: ValidatedTransactionCandidate,
        database: AppDatabase
    ): ExpensePersistenceResult {
        return processValidatedCandidate(validated, database.expenseDao())
    }

    /**
     * Fail-closed account existence verification (RCS-003).
     * Never permits persisting an accountId when the repository is unavailable or the account
     * no longer exists in the registry.
     */
    private fun verifyExistingAccountId(
        rawAccountId: String?,
        accountRepository: com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository?
    ): String? {
        if (rawAccountId.isNullOrBlank() || accountRepository == null) return null
        if (accountRepository.isRejected(rawAccountId)) return null
        return if (accountRepository.getById(rawAccountId) != null) rawAccountId else null
    }

    private suspend fun applyDecision(
        result: TransactionDeduplicationResult,
        dao: ExpenseDao,
        existingExpenses: List<Expense>,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>?,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>?,
        availableCategoryIds: Set<String>?,
        originalPurchase: Expense?,
        accountRepository: com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository? = null
    ): ExpensePersistenceResult {
        val candidate = result.candidate.candidate
        val key = candidate.sourceNotificationKey
        val matched = result.matchedRecordId?.let { id ->
            existingExpenses.find { it.notificationKey == id }
                ?: existingExpenses.find { it.notificationKey.isBlank() && it.id.toString() == id }
        }
        // The original Android key stays in transaction_evidence. Only the ledger
        // identifier is disambiguated, so backups and transfer links stay unique.
        val storageKey = if ((result.isNew || result.needsReview) && key.isNotBlank() &&
            existingExpenses.any { it.notificationKey == key }) {
            val occupied = existingExpenses.mapTo(hashSetOf()) { it.notificationKey }
            val base = "$key#arc:${candidate.postTime}"
            if (base !in occupied) base else generateSequence(1) { it + 1 }
                .map { "$base:$it" }.first { it !in occupied }
        } else key
        val rawCandidateAccountId = candidate.accountEnrichment?.accountId
            ?: (candidate.accountMatchResult as? KnownFinancialAccountMatchResult.Matched)?.account?.id
        // RCS-003: Fail-closed dangling-account guard — strip BOTH accountEnrichment and stale
        // accountMatchResult whenever repository is unavailable or referenced account does not exist.
        val candidateAccountId = verifyExistingAccountId(rawCandidateAccountId, accountRepository)
        val safeCandidate = if (rawCandidateAccountId != null && candidateAccountId == null) {
            candidate.copy(
                accountEnrichment = null,
                accountMatchResult = KnownFinancialAccountMatchResult.Unmatched
            )
        } else {
            candidate
        }
        val rawSuffix = CardRepayment.ledgerSuffix(safeCandidate)
        val candidateAccountSuffix = rawSuffix?.let { AccountIdentityExtractor.safeSuffix(it) }
            ?: (safeCandidate.accountMatchResult as? KnownFinancialAccountMatchResult.Matched)?.account?.accountSuffix

        // A bank may send a plain credit before the app supplies the original payment reference.
        // Reuse the credit row and preserve user edits, including its merchant and category.
        if (candidate.returnType != null && matched != null && !result.needsReview &&
            matched.source != "MANUAL" && matched.type.equals("Credit", true) &&
            (matched.isPending || !matched.isPaymentReturn) && matched.relationshipId == null &&
            matched.amount == candidate.amount && result.candidate.isAcceptable) {
            val credit = matched.copy(
                isPending = false,
                relationshipType = candidate.returnType,
                accountId = matched.accountId ?: candidateAccountId,
                accountSuffix = matched.accountSuffix ?: candidateAccountSuffix
            )
            val linked = PaymentReturnLinker.link(credit, originalPurchase, candidate, dao)
            val updated = if (CategorySource.isUserAssigned(matched.categorySource)) linked.copy(
                merchant = matched.merchant, categoryId = matched.categoryId,
                categorySource = matched.categorySource, tag = matched.tag
            ) else linked.copy(merchant = if (isPlaceholderMerchant(matched.merchant)) linked.merchant else matched.merchant)
            if (!updated.isPending && updated != matched) {
                dao.updateCaptured(updated, TransactionEvidence.from(candidate))
                return ExpensePersistenceResult.Enriched(updated, "Return evidence matched a credit", candidate.accountMatchResult)
            }
        }

        return when (result.decision) {
            DedupDecision.DUPLICATE -> {
                // Exact duplicate detected!
                val existing = matched
                    ?: mapToExpense(candidate, false, userRules = userRules, merchantAliases = merchantAliases, availableCategoryIds = availableCategoryIds)

                val compatibleSuffix = existing.accountSuffix == null || existing.accountSuffix == candidateAccountSuffix
                val resolvedExisting = if (existing.id > 0 && existing.accountId == null &&
                    candidateAccountId != null && compatibleSuffix) {
                    val newSuffix = existing.accountSuffix ?: candidateAccountSuffix
                    // RCS-006: Conditional atomic update protects against intervening manual assignment
                    // or stale suffix changes on duplicate enrichment.
                    val rows = dao.linkAccountIfUnassignedAndEligible(
                        id = existing.id,
                        accountId = candidateAccountId,
                        accountSuffix = newSuffix,
                        expectedPreviousSuffix = existing.accountSuffix
                    )
                    if (rows > 0) {
                        existing.copy(
                            accountId = candidateAccountId,
                            accountSuffix = newSuffix
                        )
                    } else {
                        existing
                    }
                } else {
                    existing
                }

                SecureLogger.d(TAG, "Candidate duplicate skipped for key=$key, reason=${result.reason}")
                DiagnosticEventManager.logEvent(
                    DiagnosticCategory.DUPLICATE_SKIPPED,
                    packageName = candidate.packageName,
                    reason = result.reason
                )
                ExpensePersistenceResult.SkippedDuplicate(resolvedExisting, result.reason, matchResult = candidate.accountMatchResult)
            }

            DedupDecision.UPDATE_EXISTING -> {
                // An update to an existing transaction (e.g. status changed from PENDING to SUCCESS)
                val existing = matched

                if (existing == null) {
                    // Fallback: insert as new if previous record not located
                    insertNewCandidate(safeCandidate, result, dao, storageKey, userRules, merchantAliases, availableCategoryIds, originalPurchase)
                } else if (existing.source == "MANUAL") {
                    // Protect user's manual expense: never overwrite manual expense
                    SecureLogger.i(TAG, "Protecting manual expense id=${existing.id}; skipping overwrite by notification")
                    ExpensePersistenceResult.SkippedDuplicate(existing, "Protected manual expense cannot be overwritten", matchResult = candidate.accountMatchResult)
                } else {
                    val isNowSuccess = candidate.status == TransactionStatus.SUCCESS && !existing.isPaymentReturn
                    val newAmount = if (existing.amount <= 0.0 && (candidate.amount ?: 0.0) > 0.0) {
                        candidate.amount!!
                    } else {
                        existing.amount
                    }
                    val newMerchant = if (isPlaceholderMerchant(existing.merchant) && !isPlaceholderMerchant(candidate.merchant)) {
                        candidate.merchant!!
                    } else {
                        existing.merchant
                    }
                    val newNote = enrichNote(existing.note, candidate, "Status: ${candidate.status ?: "SUCCESS"}")

                    val newAccountId = existing.accountId ?: candidateAccountId
                    val newAccountSuffix = existing.accountSuffix ?: candidateAccountSuffix

                    val updated = existing.copy(
                        amount = newAmount,
                        merchant = newMerchant,
                        isPending = if (isNowSuccess) false else existing.isPending,
                        note = newNote,
                        rawText = candidate.rawContent ?: existing.rawText,
                        accountId = newAccountId,
                        accountSuffix = newAccountSuffix,
                        dateMillis = resolvedDateMillis(existing, candidate),
                        timestampSource = resolvedTimestampSource(existing, candidate),
                        timestampPrecision = resolvedTimestampPrecision(existing, candidate)
                    )
                    val balanceEvidenceChanged = updated.rawText != existing.rawText ||
                        updated.dateMillis != existing.dateMillis ||
                        updated.type != existing.type ||
                        updated.isPending != existing.isPending ||
                        updated.accountId != existing.accountId ||
                        updated.accountSuffix != existing.accountSuffix
                    val evidence = TransactionEvidence.from(safeCandidate)
                    val openDb = boundDatabase?.takeIf { it.isOpen }
                    val balDao = accountBalanceDao ?: openDb?.accountBalanceDao()
                    if (openDb != null && balanceEvidenceChanged && balDao != null) {
                        openDb.withTransaction {
                            dao.updateCaptured(updated, evidence)
                            balDao.deleteNonManualObservationsForTransaction(updated.id)
                        }
                        com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                    } else {
                        dao.updateCaptured(updated, evidence)
                        if (balanceEvidenceChanged) {
                            balDao?.deleteNonManualObservationsForTransaction(updated.id)
                            com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                        }
                    }
                    recordBalanceObservationsIfEligible(safeCandidate, updated)
                    SecureLogger.d(TAG, "Updated existing transaction id=${updated.id} to isPending=${updated.isPending}")
                    ExpensePersistenceResult.Updated(updated, existing, result.reason, matchResult = safeCandidate.accountMatchResult)
                }
            }

            DedupDecision.CORRELATED -> {
                // Cross-source correlation! (e.g. Bank SMS confirms earlier notification)
                // Exactly ONE logical Expense is maintained. No duplicate row inserted!
                val existing = matched

                if (existing == null) {
                    insertNewCandidate(safeCandidate, result, dao, storageKey, userRules, merchantAliases, availableCategoryIds, originalPurchase)
                } else if (existing.source == "MANUAL") {
                    // Protect user's manual expense: never overwrite or modify manual expense fields
                    SecureLogger.i(TAG, "Protecting manual expense id=${existing.id}; preserving all user manual fields")
                    ExpensePersistenceResult.SkippedDuplicate(existing, "Protected manual expense preserved without modification", matchResult = candidate.accountMatchResult)
                } else {
                    val isNowSuccess = candidate.status == TransactionStatus.SUCCESS && !existing.isPaymentReturn
                    val correlationDesc = "Correlated (${result.strategy}): ${result.correlationEvidence ?: result.reason}"
                    val newNote = enrichNote(existing.note, candidate, correlationDesc)

                    // If correlated record confirms a pending transaction, mark it successful
                    val newIsPending = if (isNowSuccess && existing.isPending) false else existing.isPending

                    val newAccountId = existing.accountId ?: candidateAccountId
                    val newAccountSuffix = existing.accountSuffix ?: candidateAccountSuffix

                    val newMerchant = if (isPlaceholderMerchant(existing.merchant) && !isPlaceholderMerchant(candidate.merchant)) {
                        candidate.merchant!!
                    } else {
                        existing.merchant
                    }

                    val enriched = existing.copy(
                        merchant = newMerchant,
                        isPending = newIsPending,
                        note = newNote,
                        accountId = newAccountId,
                        accountSuffix = newAccountSuffix,
                        dateMillis = resolvedDateMillis(existing, candidate),
                        timestampSource = resolvedTimestampSource(existing, candidate),
                        timestampPrecision = resolvedTimestampPrecision(existing, candidate)
                    )
                    val balanceEvidenceChanged = enriched.rawText != existing.rawText ||
                        enriched.dateMillis != existing.dateMillis ||
                        enriched.type != existing.type ||
                        enriched.isPending != existing.isPending ||
                        enriched.accountId != existing.accountId ||
                        enriched.accountSuffix != existing.accountSuffix
                    val evidence = TransactionEvidence.from(safeCandidate)
                    val openDb = boundDatabase?.takeIf { it.isOpen }
                    val balDao = accountBalanceDao ?: openDb?.accountBalanceDao()
                    if (openDb != null && balanceEvidenceChanged && balDao != null) {
                        openDb.withTransaction {
                            dao.updateCaptured(enriched, evidence)
                            balDao.deleteNonManualObservationsForTransaction(enriched.id)
                        }
                        com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                    } else {
                        dao.updateCaptured(enriched, evidence)
                        if (balanceEvidenceChanged) {
                            balDao?.deleteNonManualObservationsForTransaction(enriched.id)
                            com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                        }
                    }
                    recordBalanceObservationsIfEligible(safeCandidate, enriched)
                    SecureLogger.d(TAG, "Correlated transaction id=${enriched.id}, enriched note. Row count preserved.")
                    ExpensePersistenceResult.Enriched(enriched, correlationDesc, matchResult = safeCandidate.accountMatchResult)
                }
            }

            DedupDecision.NEEDS_REVIEW -> {
                // Conflicting signals or ambiguous candidate -> Routes to Pending Expenses!
                val amount = candidate.amount
                if (amount == null || amount <= 0.0 || amount.isNaN() || amount.isInfinite()) {
                    return ExpensePersistenceResult.Rejected("Cannot insert review transaction with invalid amount: $amount")
                }

                val reviewExpense = mapToExpense(
                    candidate = safeCandidate,
                    isPending = true,
                    extraNote = "Needs Review: ${result.reason}",
                    relationshipType = result.relationshipType,
                    relationshipId = result.relationshipId,
                    userRules = userRules,
                    merchantAliases = merchantAliases,
                    availableCategoryIds = availableCategoryIds
                )
                val saved = dao.insertCaptured(reviewExpense.copy(notificationKey = storageKey), TransactionEvidence.from(safeCandidate))
                SecureLogger.d(TAG, "Inserted pending review expense id=${saved.id}, reason=${result.reason}")
                ExpensePersistenceResult.ReviewPending(saved, result.reason, matchResult = safeCandidate.accountMatchResult)
            }

            DedupDecision.NEW_TRANSACTION -> {

                insertNewCandidate(safeCandidate, result, dao, storageKey, userRules, merchantAliases, availableCategoryIds, originalPurchase)
            }
        }
    }

    private suspend fun insertNewCandidate(
        candidate: StructuredTransactionCandidate,
        result: TransactionDeduplicationResult,
        dao: ExpenseDao,
        storageKey: String,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>?,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>?,
        availableCategoryIds: Set<String>?,
        originalPurchase: Expense?
    ): ExpensePersistenceResult {
        val amount = candidate.amount
        if (amount == null || amount <= 0.0 || amount.isNaN() || amount.isInfinite()) {
            return ExpensePersistenceResult.Rejected("Cannot insert transaction with invalid amount: $amount")
        }

        val isPending = result.candidate.needsReview ||
            candidate.status == TransactionStatus.PENDING

        val expense = mapToExpense(
            candidate = candidate,
            isPending = isPending,
            relationshipType = result.relationshipType,
            relationshipId = result.relationshipId,
            userRules = userRules,
            merchantAliases = merchantAliases,
            availableCategoryIds = availableCategoryIds
        )

        val linked = if (candidate.returnType != null) PaymentReturnLinker.link(expense, originalPurchase, candidate, dao) else expense
        val saved = dao.insertCaptured(linked.copy(notificationKey = storageKey), TransactionEvidence.from(candidate), result.matchedRecordId)
        recordBalanceObservationsIfEligible(candidate, saved)

        DiagnosticEventManager.logEvent(
            DiagnosticCategory.TRANSACTION_PERSISTED,
            packageName = candidate.packageName,
            reason = "id=${saved.id}"
        )

        SecureLogger.d(TAG, "Inserted transaction id=${saved.id}, isPending=${saved.isPending}, relationshipType=${saved.relationshipType}")
        return ExpensePersistenceResult.Inserted(saved, saved.isPending, result.reason, matchResult = candidate.accountMatchResult)
    }

    /**
     * Persists a genuine positive-amount transaction with UNKNOWN/conflicting direction as a
     * recoverable Review item (`type = "Unknown"`, `isPending = true`).
     * Never coerces to Debit or Credit, never affects confirmed balances/analytics,
     * respects deletion tombstones, and deduplicates on repeated scans.
     */
    private suspend fun persistPendingUnknownDirection(
        validated: ValidatedTransactionCandidate,
        dao: ExpenseDao,
        matcher: KnownFinancialAccountMatcher?,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>?,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>?,
        availableCategoryIds: Set<String>?,
        bankNoteName: String? = null,
        onCommitted: (suspend (ExpensePersistenceResult) -> Unit)? = null
    ): ExpensePersistenceResult = try {
        val candidate = validated.candidate
        val key = candidate.sourceNotificationKey
        pipelineMutex.withLock {
            dao.withLedgerTransaction {
                if (key.isNotBlank() && dao.isSourceKeyTombstoned(key)) {
                    val skipped = ExpensePersistenceResult.SkippedDuplicate(
                        mapPendingUnknownDirectionToExpense(candidate),
                        "Transaction source was previously deleted by user",
                        candidate.accountMatchResult
                    )
                    onCommitted?.invoke(skipped)
                    return@withLedgerTransaction skipped
                }
                if (key.isNotBlank()) {
                    val existing = dao.findSourcePayments(key).firstOrNull()
                    if (existing != null) {
                        val skipped = ExpensePersistenceResult.SkippedDuplicate(
                            existing,
                            "Ambiguous event already queued for review",
                            candidate.accountMatchResult
                        )
                        onCommitted?.invoke(skipped)
                        return@withLedgerTransaction skipped
                    }
                }
                val matchResult = matcher?.match(candidate) ?: candidate.accountMatchResult
                val rawMatchedId = (matchResult as? KnownFinancialAccountMatchResult.Matched)?.account?.id
                    ?: candidate.accountEnrichment?.accountId
                val verifiedId = verifyExistingAccountId(rawMatchedId, matcher?.repository ?: this@TransactionPersistenceManager.matcher?.repository)
                val enriched = if (matchResult is KnownFinancialAccountMatchResult.Matched && verifiedId != null) {
                    candidate.copy(accountEnrichment = matchResult.enrichment, accountMatchResult = matchResult)
                } else {
                    candidate.copy(
                        accountEnrichment = null,
                        accountMatchResult = KnownFinancialAccountMatchResult.Unmatched
                    )
                }
                val reason = if (enriched.status == TransactionStatus.REVERSED) {
                    "Reversal lacks a confirmed direction — choose Debit or Credit"
                } else {
                    "Direction is unknown or conflicting — choose Debit or Credit"
                }
                val baseExpense = mapPendingUnknownDirectionToExpense(enriched, extraNote = "Needs Review: $reason")
                val finalExpense = if (!bankNoteName.isNullOrBlank()) {
                    val token = "Bank: $bankNoteName"
                    baseExpense.copy(note = if (baseExpense.note.isNullOrBlank()) token else "$token | ${baseExpense.note}")
                } else baseExpense
                val saved = dao.insertCaptured(finalExpense, com.subhashrelangi.arctrackr.data.TransactionEvidence.from(enriched))
                val res = ExpensePersistenceResult.ReviewPending(saved, reason, matchResult = enriched.accountMatchResult)
                onCommitted?.invoke(res)
                res
            }
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        SecureLogger.e(TAG, "Error persisting recoverable unknown-direction review item", e)
        ExpensePersistenceResult.Error(e, e.message ?: "Database persistence error")
    }

    /**
     * Persists verified balance/limit observations extracted from [candidate] into Room v13
     * `account_balance_observations` atomically inside the active ledger transaction (Phase 1.9 Batch 2.1).
     * Never records observations for pending, failed, declined, or unassigned/unregistered accounts.
     */
    private suspend fun recordBalanceObservationsIfEligible(
        candidate: StructuredTransactionCandidate,
        saved: Expense,
        explicitDao: com.subhashrelangi.arctrackr.data.AccountBalanceDao? = null
    ) {
        val acctId = saved.accountId?.takeIf { it.isNotBlank() } ?: return
        if (saved.isPending || candidate.secondaryAmounts.isEmpty()) return
        val db = boundDatabase?.takeIf { it.isOpen }
        val balDao = explicitDao
            ?: accountBalanceDao
            ?: db?.accountBalanceDao()
            ?: return
        // `account_balance_observations.accountId` enforces FK -> `known_financial_accounts(id)`.
        // Historical/provisional imports may carry an inferred accountId before registration; skip
        // balance observation attachment rather than rolling back a legitimate transaction.
        if (db != null) {
            if (db.rejectedFinancialAccountDao().isRejected(acctId)) return
            if (db.knownFinancialAccountDao().getById(acctId) == null) return
        }
        val isCreditCard = candidate.accountEnrichment?.instrumentType == InstrumentType.CARD ||
            (!candidate.cardSuffix.isNullOrBlank() && candidate.accountSuffix.isNullOrBlank())
        val source = if (candidate.sourceNotificationKey.startsWith("sms_")) "SMS_HISTORY" else "LIVE_NOTIFICATION"
        com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder.recordFromCandidate(
            dao = balDao,
            candidate = candidate,
            accountId = acctId,
            transactionId = saved.id,
            source = source,
            isCreditCard = isCreditCard
        )
    }

    internal fun mapPendingUnknownDirectionToExpense(
        candidate: StructuredTransactionCandidate,
        extraNote: String? = null
    ): Expense {
        val amount = candidate.amount
            ?: throw IllegalArgumentException("Candidate amount cannot be null when mapping pending review item")
        require(amount > 0.0 && !amount.isNaN() && !amount.isInfinite()) {
            "Pending review amount must be strictly positive and finite, was $amount"
        }
        val merchant = candidate.merchant?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) }
            ?: candidate.counterparty?.takeIf { it.isNotBlank() }
            ?: deriveFallbackMerchant(candidate)
        val dateMillis = when {
            candidate.transactionTimestamp > 0 -> candidate.transactionTimestamp
            candidate.postTime > 0 -> candidate.postTime
            else -> System.currentTimeMillis()
        }
        val noteParts = mutableListOf<String>()
        candidate.accountEnrichment?.institutionName?.takeIf { it.isNotBlank() }?.let { noteParts.add("Bank: $it") }
        extraNote?.takeIf { it.isNotBlank() }?.let { noteParts.add(it) }
        return Expense(
            amount = amount,
            merchant = merchant,
            type = "Unknown",
            dateMillis = dateMillis,
            note = noteParts.joinToString(" | ").ifBlank { null },
            source = if (candidate.sourceNotificationKey.startsWith("sms_")) "SMS_HISTORY" else "NOTIFICATION",
            notificationKey = candidate.sourceNotificationKey,
            isPending = true,
            rawText = candidate.rawContent,
            accountId = candidate.accountEnrichment?.accountId,
            accountSuffix = candidate.accountSuffix ?: candidate.cardSuffix,
            timestampSource = candidate.transactionTimestampSource.name,
            timestampPrecision = (candidate.temporalEvidence?.timestampPrecision ?: candidate.timestampPrecision).name
        )
    }

    /**
     * Maps [StructuredTransactionCandidate] to [Expense] entity.
     */
    fun mapToExpense(
        candidate: StructuredTransactionCandidate,
        isPending: Boolean,
        extraNote: String? = null,
        relationshipType: String? = null,
        relationshipId: String? = null,
        userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>? = null,
        merchantAliases: List<com.subhashrelangi.arctrackr.data.MerchantAlias>? = null,
        availableCategoryIds: Set<String>? = null
    ): Expense {
        val amount = candidate.amount
            ?: throw IllegalArgumentException("Candidate amount cannot be null when mapping to Expense")
        require(amount > 0.0 && !amount.isNaN() && !amount.isInfinite()) {
            "Expense amount must be strictly positive and finite, was $amount"
        }

        val merchant = candidate.merchant?.takeIf { it.isNotBlank() && !it.equals("Unknown", ignoreCase = true) && !it.equals("Unknown Merchant", ignoreCase = true) }
            ?: candidate.counterparty?.takeIf { it.isNotBlank() }
            ?: deriveFallbackMerchant(candidate)

        require(merchant.isNotBlank()) {
            "Expense merchant cannot be blank, must have a valid name or deterministic fallback"
        }

        val dateMillis = if (candidate.transactionTimestamp > 0) {
            candidate.transactionTimestamp
        } else if (candidate.postTime > 0) {
            candidate.postTime
        } else {
            System.currentTimeMillis()
        }
        val type = when (candidate.direction) {
            TransactionDirection.CREDIT -> "Credit"
            TransactionDirection.DEBIT -> "Debit"
            TransactionDirection.UNKNOWN ->
                throw IllegalArgumentException("Cannot map UNKNOWN direction transaction to Expense")
        }

        // Milestone 10 & 11: Category Inference with User Rules & Aliases (pure operation, no runBlocking)
        val effectiveRules = userRules
        val effectiveAliases = merchantAliases

        val inferenceResult = try {
            CategoryInferenceEngine().inferCategory(
                CategoryInferenceInput(
                    merchant = merchant,
                    counterparty = candidate.counterparty,
                    rawText = candidate.rawContent,
                    transactionType = type,
                    amount = amount,
                    availableCategoryIds = availableCategoryIds,
                    userRules = effectiveRules,
                    merchantAliases = effectiveAliases
                )
            )
        } catch (e: Exception) {
            SecureLogger.e(TAG, "Category inference failure safely handled", e)
            CategoryInferenceResult.noMatch("Inference failure safely handled: ${e.message}")
        }

        val categoryId = if (inferenceResult.isAutoAssignable) inferenceResult.suggestedCategoryId else null
        val isBlockedByConflictOrArchive = inferenceResult.status == CategoryInferenceStatus.CONFLICT ||
            inferenceResult.evidence.any { it.type == EvidenceType.NEGATIVE_KEYWORD_EXCLUSION }
        val fallbackTag = if (!inferenceResult.isAutoAssignable && !isBlockedByConflictOrArchive) {
            inferTag(candidate)?.takeIf { tagName ->
                if (availableCategoryIds == null) true
                else {
                    val mapped = com.subhashrelangi.arctrackr.data.BuiltInCategories.findLegacyMapping(tagName)
                    mapped == null || availableCategoryIds.contains(mapped.id)
                }
            }
        } else null
        val tag = if (inferenceResult.isAutoAssignable) inferenceResult.suggestedCategoryName else fallbackTag
        val categorySource = if (inferenceResult.isAutoAssignable) CategorySource.INFERRED else CategorySource.NONE

        val note = buildNote(candidate, extraNote)
        val source = if (candidate.sourceNotificationKey.startsWith("sms_")) "SMS_HISTORY" else "NOTIFICATION"

        val accountId = candidate.accountEnrichment?.accountId
            ?: (candidate.accountMatchResult as? KnownFinancialAccountMatchResult.Matched)?.account?.id
        val rawSuffix = CardRepayment.ledgerSuffix(candidate)
        val accountSuffix = rawSuffix?.let { AccountIdentityExtractor.safeSuffix(it) }
            ?: (candidate.accountMatchResult as? KnownFinancialAccountMatchResult.Matched)?.account?.accountSuffix

        val candidatePrecision = candidate.temporalEvidence?.timestampPrecision ?: candidate.timestampPrecision
        val candidateSource = if (source == "SMS_HISTORY" && candidate.transactionTimestampSource == TimestampSource.NOTIFICATION_POST_TIME) {
            TimestampSource.SMS_RECEIVE_TIME.name
        } else {
            candidate.transactionTimestampSource.name
        }

        return Expense(
            id = 0,
            amount = amount,
            merchant = merchant,
            dateMillis = dateMillis,
            type = type,
            notificationKey = candidate.sourceNotificationKey,
            isPending = isPending,
            rawText = candidate.rawContent,
            tag = tag,
            note = note,
            source = source,
            relationshipType = candidate.returnType ?: relationshipType ?: if (!isPending && CardRepayment.identifies(candidate))
                TransactionRelationshipType.CARD_REPAYMENT else null,
            relationshipId = relationshipId,
            accountId = accountId,
            accountSuffix = accountSuffix,
            categoryId = categoryId,
            categorySource = categorySource,
            timestampSource = candidateSource,
            timestampPrecision = candidatePrecision.name
        )
    }

    private fun sameCalendarDay(a: Long, b: Long): Boolean {
        val ca = java.util.Calendar.getInstance().apply { timeInMillis = a }
        val cb = java.util.Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR) &&
            ca.get(java.util.Calendar.DAY_OF_YEAR) == cb.get(java.util.Calendar.DAY_OF_YEAR)
    }

    private fun shouldUpgradeTimestamp(existing: Expense, candidate: StructuredTransactionCandidate): Boolean {
        if (candidate.transactionTimestamp <= 0L) return false
        // Never overwrite a manually entered or user-edited transaction date.
        if (existing.source == "MANUAL" || existing.timestampSource == "USER_MANUAL") return false
        val existPrec = TimestampPrecision.fromName(existing.timestampPrecision)
        val candPrec = candidate.temporalEvidence?.timestampPrecision ?: candidate.timestampPrecision
        if (candPrec.rank <= existPrec.rank) return false
        return when (existPrec) {
            TimestampPrecision.RECEIPT_FALLBACK -> candPrec == TimestampPrecision.EXPLICIT_DATE_TIME ||
                candPrec == TimestampPrecision.EXPLICIT_DATE_ONLY ||
                (candPrec == TimestampPrecision.EXPLICIT_TIME_ONLY && sameCalendarDay(existing.dateMillis, candidate.transactionTimestamp))
            TimestampPrecision.EXPLICIT_DATE_ONLY ->
                candPrec == TimestampPrecision.EXPLICIT_DATE_TIME &&
                    sameCalendarDay(existing.dateMillis, candidate.transactionTimestamp)
            TimestampPrecision.UNKNOWN_LEGACY ->
                candPrec == TimestampPrecision.EXPLICIT_DATE_TIME &&
                    sameCalendarDay(existing.dateMillis, candidate.transactionTimestamp)
            else -> false
        }
    }

    private fun resolvedDateMillis(existing: Expense, candidate: StructuredTransactionCandidate): Long =
        if (shouldUpgradeTimestamp(existing, candidate)) candidate.transactionTimestamp else existing.dateMillis

    private fun resolvedTimestampSource(existing: Expense, candidate: StructuredTransactionCandidate): String? {
        if (!shouldUpgradeTimestamp(existing, candidate)) return existing.timestampSource
        val sms = candidate.sourceNotificationKey.startsWith("sms_")
        return if (sms && candidate.transactionTimestampSource == TimestampSource.NOTIFICATION_POST_TIME) {
            TimestampSource.SMS_RECEIVE_TIME.name
        } else {
            candidate.transactionTimestampSource.name
        }
    }

    private fun resolvedTimestampPrecision(existing: Expense, candidate: StructuredTransactionCandidate): String {
        if (!shouldUpgradeTimestamp(existing, candidate)) return existing.timestampPrecision
        return (candidate.temporalEvidence?.timestampPrecision ?: candidate.timestampPrecision).name
    }

    /**
     * Incurs reasonable expense category tag based on merchant name.
     */
    fun inferTag(candidate: StructuredTransactionCandidate): String? {
        val name = "${candidate.merchant ?: ""} ${candidate.counterparty ?: ""} ${candidate.rawContent ?: ""}".lowercase()
        return when {
            name.contains("zomato") || name.contains("swiggy") || name.contains("starbucks") ||
                name.contains("cafe") || name.contains("restaurant") || name.contains("food") -> "Food"
            name.contains("amazon") || name.contains("flipkart") || name.contains("myntra") ||
                name.contains("store") || name.contains("mart") -> "Shopping"
            name.contains("uber") || name.contains("ola") || name.contains("metro") ||
                name.contains("travel") || name.contains("rail") || name.contains("flight") -> "Travel"
            name.contains("bill") || name.contains("electricity") || name.contains("recharge") ||
                name.contains("bescom") || name.contains("airtel") || name.contains("jio") -> "Bills"
            name.contains("salary") || name.contains("payroll") || name.contains("corp") -> "Salary"
            else -> null
        }
    }

    /**
     * Builds structured note containing references, account suffixes, and UTR.
     */
    fun buildNote(candidate: StructuredTransactionCandidate, extraNote: String? = null): String {
        val parts = mutableListOf<String>()
        candidate.utr?.let { parts.add("UTR: $it") }
        candidate.rrn?.let { if (it != candidate.utr) parts.add("RRN: $it") }
        candidate.referenceId?.let { if (it != candidate.utr && it != candidate.rrn) parts.add("Ref: $it") }
        candidate.accountSuffix?.let { parts.add("A/c: XX$it") }
        candidate.cardSuffix?.let { parts.add("Card: XX$it") }
        candidate.upiId?.let { parts.add("UPI: $it") }
        candidate.bank?.let { parts.add("Bank: $it") }
        extraNote?.let { parts.add(it) }
        return parts.joinToString(" | ")
    }

    /**
     * Enriches an existing note without duplicating tokens.
     */
    fun enrichNote(currentNote: String?, candidate: StructuredTransactionCandidate, enrichment: String): String {
        val base = currentNote ?: ""
        val addition = buildNote(candidate, enrichment)
        return when {
            base.isBlank() -> addition
            addition.isBlank() -> base
            base.contains(addition) -> base
            else -> "$base | $addition"
        }
    }

    /**
     * Constructs a deterministic, non-blank fallback merchant name based on instrument,
     * direction, and available identifier signals (Phase 6).
     */
    fun deriveFallbackMerchant(candidate: StructuredTransactionCandidate): String {
        // 1. If UPI ID is present, use it
        if (!candidate.upiId.isNullOrBlank()) {
            return candidate.upiId!!
        }

        // 2. Derive based on instrument and direction
        val isCredit = candidate.direction == TransactionDirection.CREDIT
        val hasCard = !candidate.cardSuffix.isNullOrBlank() || candidate.paymentRail?.contains("card", ignoreCase = true) == true
        val hasUpi = !candidate.upiTransactionId.isNullOrBlank() || candidate.paymentRail?.contains("upi", ignoreCase = true) == true
        val hasAccount = !candidate.accountSuffix.isNullOrBlank() || candidate.paymentRail?.contains("account", ignoreCase = true) == true || candidate.paymentRail?.contains("bank", ignoreCase = true) == true

        return when {
            hasCard && isCredit -> "Card Refund"
            hasCard -> "Card Purchase"
            hasUpi && isCredit -> "UPI Credit"
            hasUpi -> "UPI Debit"
            hasAccount && isCredit -> "Bank Credit"
            hasAccount -> "Bank Debit"
            isCredit -> "Bank Credit"
            else -> "Bank Debit"
        }
    }

    /**
     * Determines whether a merchant name is null, blank, or a synthetic/placeholder fallback
     * that should be replaced if an authentic merchant name is later discovered.
     */
    fun isPlaceholderMerchant(name: String?): Boolean {
        if (name.isNullOrBlank()) return true
        val trimmed = name.trim()
        if (trimmed.equals("Unknown", ignoreCase = true) || trimmed.equals("Unknown Merchant", ignoreCase = true)) return true
        val fallbackPatterns = setOf(
            "Bank Debit", "Bank Credit", "Bank Transaction",
            "UPI Debit", "UPI Credit", "UPI Transaction",
            "Card Debit", "Card Credit", "Card Transaction", "Card Purchase", "Card Refund",
            "Wallet Debit", "Wallet Credit", "Wallet Transaction"
        )
        return trimmed in fallbackPatterns
    }
}
