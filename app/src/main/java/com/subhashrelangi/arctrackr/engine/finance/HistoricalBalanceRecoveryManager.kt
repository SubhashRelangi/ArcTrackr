package com.subhashrelangi.arctrackr.engine.finance

import android.content.Context
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.security.SecureLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Privacy-safe aggregate metrics for a historical balance recovery run (Phase 1.10.2 Batch 3 / AID-008).
 * Never contains raw SMS, notifications, account numbers, suffixes, account IDs, merchants, or amounts.
 */
data class HistoricalBalanceRecoveryReport(
    val expensesExamined: Int = 0,
    val eligibleExpenses: Int = 0,
    val existingObservationsSkipped: Int = 0,
    val newObservationsRecovered: Int = 0,
    val missingEvidence: Int = 0,
    val ambiguousBalance: Int = 0,
    val ownershipConflict: Int = 0,
    val unknownAccount: Int = 0,
    val rejectedAccount: Int = 0,
    val unsupportedInstrument: Int = 0,
    val failedExtraction: Int = 0,
    val duplicateSkipped: Int = 0,
    val databaseFailure: Int = 0,
    val interrupted: Boolean = false,
    val lastExaminedExpenseId: Int = 0,
    val hasMore: Boolean = false,
    val durationMs: Long = 0L
)

/**
 * Version-aware, restart-safe checkpoint persisted in SharedPreferences so bounded startup recovery
 * avoids redundant scans when no ledger/account/rejection state has changed.
 */
object StartupBalanceRecoveryCheckpoint {
    private const val PREFS_NAME = "arctrackr_balance_recovery_checkpoint"
    private const val KEY_VERSION = "version"
    private const val KEY_MAX_EXPENSE_ID = "max_expense_id"
    private const val KEY_EXPENSE_COUNT = "expense_count"
    private const val KEY_ACCOUNT_COUNT = "account_count"
    private const val KEY_REJECTED_COUNT = "rejected_count"
    private const val KEY_COMPLETED_AT = "completed_at"

    const val CURRENT_RECOVERY_VERSION = 1

    data class Snapshot(
        val version: Int,
        val maxExpenseId: Int,
        val expenseCount: Int,
        val accountCount: Int,
        val rejectedCount: Int
    ) {
        fun matches(other: Snapshot): Boolean =
            version == CURRENT_RECOVERY_VERSION &&
                version == other.version &&
                maxExpenseId == other.maxExpenseId &&
                expenseCount == other.expenseCount &&
                accountCount == other.accountCount &&
                rejectedCount == other.rejectedCount
    }

    fun read(context: Context): Snapshot? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_VERSION)) return null
        return Snapshot(
            version = prefs.getInt(KEY_VERSION, 0),
            maxExpenseId = prefs.getInt(KEY_MAX_EXPENSE_ID, -1),
            expenseCount = prefs.getInt(KEY_EXPENSE_COUNT, -1),
            accountCount = prefs.getInt(KEY_ACCOUNT_COUNT, -1),
            rejectedCount = prefs.getInt(KEY_REJECTED_COUNT, -1)
        )
    }

    fun write(context: Context, snapshot: Snapshot) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putInt(KEY_VERSION, snapshot.version)
            .putInt(KEY_MAX_EXPENSE_ID, snapshot.maxExpenseId)
            .putInt(KEY_EXPENSE_COUNT, snapshot.expenseCount)
            .putInt(KEY_ACCOUNT_COUNT, snapshot.accountCount)
            .putInt(KEY_REJECTED_COUNT, snapshot.rejectedCount)
            .putLong(KEY_COMPLETED_AT, System.currentTimeMillis())
            .apply()
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

/**
 * Deterministic, bounded, idempotent historical account balance recovery engine (Phase 1.10.2 Batch 3).
 *
 * Guarantees:
 * - Zero Room schema changes (Room v14 strictly preserved).
 * - Zero SMS inbox rescanning and zero new permissions or dependencies.
 * - Never fabricates balances or treats unknown as zero.
 * - Never modifies expenses, amounts, directions, merchants, categories, dates, or ownership.
 * - Protects manual reconciliations (`MANUAL_OPENING`, `MANUAL_CORRECTION`) strictly.
 * - Respects persistent account rejections (exact and canonical alias).
 * - Uses primary-key cursor pagination (`id > :afterId`) for bounded memory & query overhead.
 * - Serialized across the process via [PROCESS_RECOVERY_MUTEX] to prevent duplicate concurrent jobs.
 */
class HistoricalBalanceRecoveryManager(
    private val expenseDao: ExpenseDao,
    private val accountBalanceDao: AccountBalanceDao,
    private val accountRepository: KnownFinancialAccountRepository
) {

    suspend fun recoverAll(
        batchSize: Int = DEFAULT_BATCH_SIZE,
        maxExpenses: Int = DEFAULT_MAX_EXPENSES_PER_RUN,
        startAfterId: Int = 0
    ): HistoricalBalanceRecoveryReport = PROCESS_RECOVERY_MUTEX.withLock {
        val startNs = System.nanoTime()
        var afterId = startAfterId
        var examined = 0
        var eligible = 0
        var existingSkipped = 0
        var newRecovered = 0
        var missingEvidence = 0
        var ambiguousBalance = 0
        var ownershipConflict = 0
        var unknownAccount = 0
        var rejectedAccount = 0
        var unsupportedInstrument = 0
        var failedExtraction = 0
        var duplicateSkipped = 0
        var dbFailure = 0
        var interrupted = false
        var hasMore = false

        val safeBatch = batchSize.coerceIn(1, 500)
        val safeMax = maxExpenses.coerceAtLeast(1)

        // Preload active accounts & rejected IDs once per recovery run (avoids per-row table scans).
        val accountsById = try {
            accountRepository.getAll().associateBy { it.id }
        } catch (_: Exception) {
            return@withLock HistoricalBalanceRecoveryReport(databaseFailure = 1)
        }
        val rejectedIds = try {
            accountRepository.getRejectedIds()
        } catch (_: Exception) {
            emptySet()
        }
        // Cache existing observation keys `(accountId, sourceKey, balanceType)` once per run.
        val existingObsKeys = try {
            accountBalanceDao.getAllObservations()
                .mapNotNull { obs ->
                    val sk = obs.sourceKey?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Triple(obs.accountId, sk, obs.balanceType)
                }
                .toMutableSet()
        } catch (_: Exception) {
            mutableSetOf()
        }

        try {
            while (examined < safeMax) {
                coroutineContext.ensureActive()
                val remaining = safeMax - examined
                val limit = minOf(safeBatch, remaining)
                val batch = expenseDao.getBalanceRecoveryBatch(afterId, limit)
                if (batch.isEmpty()) {
                    hasMore = false
                    break
                }
                for (expense in batch) {
                    coroutineContext.ensureActive()
                    examined++
                    afterId = expense.id

                    val outcome = recoverSingleInternal(
                        expense = expense,
                        accountsById = accountsById,
                        rejectedIds = rejectedIds,
                        existingObsKeys = existingObsKeys
                    )
                    eligible += outcome.eligible
                    existingSkipped += outcome.existingSkipped
                    newRecovered += outcome.newRecovered
                    missingEvidence += outcome.missingEvidence
                    ambiguousBalance += outcome.ambiguousBalance
                    ownershipConflict += outcome.ownershipConflict
                    unknownAccount += outcome.unknownAccount
                    rejectedAccount += outcome.rejectedAccount
                    unsupportedInstrument += outcome.unsupportedInstrument
                    failedExtraction += outcome.failedExtraction
                    duplicateSkipped += outcome.duplicateSkipped
                    dbFailure += outcome.databaseFailure
                }
                if (batch.size < limit) {
                    hasMore = false
                    break
                }
                if (examined >= safeMax) {
                    hasMore = expenseDao.getBalanceRecoveryBatch(afterId, 1).isNotEmpty()
                }
            }
        } catch (ce: CancellationException) {
            interrupted = true
            throw ce
        } catch (e: Exception) {
            dbFailure++
            SecureLogger.w(TAG, "Historical balance recovery encountered failure: ${e.javaClass.simpleName}")
        }

        val durationMs = (System.nanoTime() - startNs) / 1_000_000L
        val report = HistoricalBalanceRecoveryReport(
            expensesExamined = examined,
            eligibleExpenses = eligible,
            existingObservationsSkipped = existingSkipped,
            newObservationsRecovered = newRecovered,
            missingEvidence = missingEvidence,
            ambiguousBalance = ambiguousBalance,
            ownershipConflict = ownershipConflict,
            unknownAccount = unknownAccount,
            rejectedAccount = rejectedAccount,
            unsupportedInstrument = unsupportedInstrument,
            failedExtraction = failedExtraction,
            duplicateSkipped = duplicateSkipped,
            databaseFailure = dbFailure,
            interrupted = interrupted,
            lastExaminedExpenseId = afterId,
            hasMore = hasMore,
            durationMs = durationMs
        )
        SecureLogger.i(
            TAG,
            "Recovery done: examined=$examined eligible=$eligible recovered=$newRecovered skipped=$existingSkipped conflict=$ownershipConflict rejected=$rejectedAccount missing=$missingEvidence failed=$failedExtraction dbFail=$dbFailure durationMs=$durationMs"
        )
        return@withLock report
    }

    /**
     * Recovers missing eligible balance/limit observations for a single already-linked [expense].
     */
    suspend fun recoverForExpense(
        expense: Expense,
        account: KnownFinancialAccount
    ): Int {
        return try {
            AccountBalanceObservationRecorder.recoverFromExpense(
                dao = accountBalanceDao,
                account = account,
                expense = expense,
                accountRepository = accountRepository
            )
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Removes ONLY non-manual transaction-derived observations linked to [expenseId],
     * preserving all manual reconciliations and unrelated observations.
     */
    suspend fun invalidateTransactionObservations(expenseId: Int): Int {
        return try {
            accountBalanceDao.deleteNonManualObservationsForTransaction(expenseId)
        } catch (_: Exception) {
            0
        }
    }

    suspend fun invalidateTransactionObservationsBulk(expenseIds: List<Int>): Int {
        if (expenseIds.isEmpty()) return 0
        return try {
            accountBalanceDao.deleteNonManualObservationsForTransactions(expenseIds)
        } catch (_: Exception) {
            0
        }
    }

    private suspend fun recoverSingleInternal(
        expense: Expense,
        accountsById: Map<String, KnownFinancialAccount>,
        rejectedIds: Set<String>,
        existingObsKeys: MutableSet<Triple<String, String, String>>
    ): SingleOutcome {
        if (expense.isPending || expense.type.equals("Unknown", ignoreCase = true)) {
            return SingleOutcome(missingEvidence = 1)
        }
        val acctId = expense.accountId?.takeIf { it.isNotBlank() }
            ?: return SingleOutcome(unknownAccount = 1)
        if (acctId in rejectedIds || accountRepository.isRejected(acctId)) {
            return SingleOutcome(rejectedAccount = 1)
        }
        val account = accountsById[acctId]
            ?: return SingleOutcome(unknownAccount = 1)
        if (accountRepository.findMatchingRejection(account) != null) {
            return SingleOutcome(rejectedAccount = 1)
        }
        if (account.instrumentType == InstrumentType.UNKNOWN) {
            return SingleOutcome(unsupportedInstrument = 1)
        }
        val raw = expense.rawText?.takeIf { it.isNotBlank() }
            ?: return SingleOutcome(missingEvidence = 1)

        val direction = when {
            expense.type.equals("Credit", ignoreCase = true) -> TransactionDirection.CREDIT
            expense.type.equals("Debit", ignoreCase = true) -> TransactionDirection.DEBIT
            else -> TransactionDirection.UNKNOWN
        }
        if (AccountBalanceObservationRecorder.hasConflictingAccountEvidence(raw, account, direction)) {
            return SingleOutcome(ownershipConflict = 1)
        }

        val sourceKey = expense.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${expense.id}"
        val candidate = try {
            val captured = CapturedNotificationInfo(
                packageName = expense.source,
                notificationKey = sourceKey,
                postTime = expense.dateMillis,
                text = raw
            )
            val normalized = NotificationNormalizer.normalize(captured)
                ?: return SingleOutcome(failedExtraction = 1)
            StructuredTransactionExtractor.extractDirect(normalized)
        } catch (_: Exception) {
            return SingleOutcome(failedExtraction = 1)
        }

        if (candidate.status == TransactionStatus.FAILED ||
            candidate.status == TransactionStatus.DECLINED ||
            Regex("""(?i)\b(?:cancelled|canceled)\b""").containsMatchIn(raw)
        ) {
            return SingleOutcome(missingEvidence = 1)
        }

        if (candidate.secondaryAmounts.isEmpty()) {
            return SingleOutcome(missingEvidence = 1)
        }

        val aligned = candidate.copy(
            transactionTimestamp = expense.dateMillis,
            timestampPrecision = TimestampPrecision.fromName(expense.timestampPrecision)
        )
        val observations = AccountBalanceObservationRecorder.extractObservations(
            candidate = aligned,
            accountId = account.id,
            transactionId = expense.id,
            source = expense.source.ifBlank { "SMS_HISTORY" },
            isCreditCard = account.instrumentType == InstrumentType.CARD
        )
        if (observations.isEmpty()) {
            return SingleOutcome(missingEvidence = 1)
        }

        var inserted = 0
        var existing = 0
        var dupes = 0
        var dbFail = 0
        for (obs in observations) {
            val sig = obs.sourceKey?.let { Triple(obs.accountId, it, obs.balanceType) }
            if (sig != null && sig in existingObsKeys) {
                existing++
                continue
            }
            try {
                if (accountBalanceDao.insertObservationIgnore(obs) > 0L) {
                    inserted++
                    if (sig != null) existingObsKeys.add(sig)
                } else {
                    dupes++
                    if (sig != null) existingObsKeys.add(sig)
                }
            } catch (_: Exception) {
                dbFail++
            }
        }
        return SingleOutcome(
            eligible = 1,
            existingSkipped = existing,
            newRecovered = inserted,
            duplicateSkipped = dupes,
            databaseFailure = dbFail
        )
    }

    private data class SingleOutcome(
        val eligible: Int = 0,
        val existingSkipped: Int = 0,
        val newRecovered: Int = 0,
        val missingEvidence: Int = 0,
        val ambiguousBalance: Int = 0,
        val ownershipConflict: Int = 0,
        val unknownAccount: Int = 0,
        val rejectedAccount: Int = 0,
        val unsupportedInstrument: Int = 0,
        val failedExtraction: Int = 0,
        val duplicateSkipped: Int = 0,
        val databaseFailure: Int = 0
    )

    companion object {
        private const val TAG = "HistoricalBalanceRecovery"
        const val DEFAULT_BATCH_SIZE = 50
        const val DEFAULT_MAX_EXPENSES_PER_RUN = 500
        private val PROCESS_RECOVERY_MUTEX = Mutex()

        /**
         * Bounded, off-main-thread startup recovery entry point.
         * Never rescans SMS inbox, never runs on the UI thread, and only advances the
         * versioned checkpoint when a full bounded pass succeeds without failures or remaining pages.
         */
        suspend fun runStartupRecoveryIfNeeded(
            context: Context,
            database: AppDatabase,
            batchSize: Int = DEFAULT_BATCH_SIZE,
            maxExpenses: Int = DEFAULT_MAX_EXPENSES_PER_RUN
        ): HistoricalBalanceRecoveryReport? = withContext(Dispatchers.IO) {
            val expenseDao = database.expenseDao()
            val accountRepo = KnownFinancialAccountRepository(
                database.knownFinancialAccountDao(),
                database.rejectedFinancialAccountDao()
            )
            val currentSnapshot = StartupBalanceRecoveryCheckpoint.Snapshot(
                version = StartupBalanceRecoveryCheckpoint.CURRENT_RECOVERY_VERSION,
                maxExpenseId = expenseDao.getMaxExpenseId() ?: 0,
                expenseCount = expenseDao.getRecoverableExpenseCount(),
                accountCount = accountRepo.getCount(),
                rejectedCount = accountRepo.getRejectedCount()
            )
            val prevSnapshot = StartupBalanceRecoveryCheckpoint.read(context)
            if (prevSnapshot != null && prevSnapshot.matches(currentSnapshot)) {
                return@withContext null
            }

            val manager = HistoricalBalanceRecoveryManager(
                expenseDao = expenseDao,
                accountBalanceDao = database.accountBalanceDao(),
                accountRepository = accountRepo
            )
            val report = manager.recoverAll(batchSize = batchSize, maxExpenses = maxExpenses)
            if (report.databaseFailure == 0 && !report.interrupted && !report.hasMore) {
                StartupBalanceRecoveryCheckpoint.write(context, currentSnapshot)
            }
            report
        }
    }
}
