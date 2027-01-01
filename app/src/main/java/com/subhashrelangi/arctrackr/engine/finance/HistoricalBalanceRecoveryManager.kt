package com.subhashrelangi.arctrackr.engine.finance

import android.content.Context
import androidx.core.content.edit
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

/**
 * Privacy-safe aggregate metrics for a historical balance recovery run (Phase 1.10.2 Batch 3 & 3.1).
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
    val staleSkipped: Int = 0,
    val databaseFailure: Int = 0,
    val interrupted: Boolean = false,
    val lastExaminedExpenseId: Int = 0,
    val lastSafeCursorId: Int = 0,
    val hasMore: Boolean = false,
    val durationMs: Long = 0L
)

/**
 * Version-aware, generation-invalidated, resumable checkpoint (Phase 1.10.2 Batch 3.1 / BR-001, BR-003).
 *
 * Uses a monotonic `dirtyGeneration` counter rather than fragile row-count comparisons:
 * - Any relevant mutation (reassignment, unlink, edit, rejection, restoration, merge, backup restore)
 *   calls [markDirty] / [markDirtyGlobal], bumping `dirtyGeneration` and resetting the cursor to 0.
 * - While a pass is active, it records `startGen`. When committing cursor progress or completion,
 *   it verifies `currentGeneration == startGen` so concurrent mutations are NEVER lost!
 * - Transient failures stop cursor advancement at `lastSafeCursorId` so failed records are retried.
 */
object StartupBalanceRecoveryCheckpoint {
    private const val PREFS_NAME = "arctrackr_balance_recovery_checkpoint"
    private const val KEY_VERSION = "version"
    private const val KEY_DIRTY_GENERATION = "dirty_generation"
    private const val KEY_COMPLETED_GENERATION = "completed_generation"
    private const val KEY_CURSOR_GENERATION = "cursor_generation"
    private const val KEY_LAST_SAFE_CURSOR_ID = "last_safe_cursor_id"
    private const val KEY_COMPLETED_AT = "completed_at"

    const val CURRENT_RECOVERY_VERSION = 2

    private val lock = Any()
    private val attachedAppContext = AtomicReference<Context?>(null)
    private val inMemoryGeneration = AtomicLong(0L)

    data class State(
        val version: Int,
        val dirtyGeneration: Long,
        val completedGeneration: Long,
        val cursorGeneration: Long,
        val lastSafeCursorId: Int
    ) {
        val isCompletedForCurrentGeneration: Boolean
            get() = version == CURRENT_RECOVERY_VERSION && completedGeneration == dirtyGeneration

        fun resumeCursorId(): Int =
            if (version == CURRENT_RECOVERY_VERSION && cursorGeneration == dirtyGeneration) {
                lastSafeCursorId.coerceAtLeast(0)
            } else {
                0
            }
    }

    fun attachContext(context: Context) {
        attachedAppContext.set(context.applicationContext)
    }

    fun read(context: Context): State? = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.contains(KEY_VERSION)) return@synchronized null
        val version = prefs.getInt(KEY_VERSION, 0)
        val dirtyGen = prefs.getLong(KEY_DIRTY_GENERATION, 0L)
        inMemoryGeneration.updateAndGet { maxOf(it, dirtyGen) }
        State(
            version = version,
            dirtyGeneration = dirtyGen,
            completedGeneration = prefs.getLong(KEY_COMPLETED_GENERATION, -1L),
            cursorGeneration = prefs.getLong(KEY_CURSOR_GENERATION, -1L),
            lastSafeCursorId = prefs.getInt(KEY_LAST_SAFE_CURSOR_ID, 0)
        )
    }

    fun currentGeneration(context: Context): Long = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val persisted = prefs.getLong(KEY_DIRTY_GENERATION, 0L)
        inMemoryGeneration.updateAndGet { maxOf(it, persisted) }
    }

    /**
     * Marks historical balance recovery dirty so the next bounded pass restarts from cursor 0.
     * Race-safe: monotonically increments `dirtyGeneration`.
     */
    fun markDirty(context: Context): Long = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = maxOf(prefs.getLong(KEY_DIRTY_GENERATION, 0L), inMemoryGeneration.get())
        val next = current + 1L
        inMemoryGeneration.set(next)
        prefs.edit {
            putInt(KEY_VERSION, CURRENT_RECOVERY_VERSION)
            putLong(KEY_DIRTY_GENERATION, next)
            putLong(KEY_COMPLETED_GENERATION, -1L)
            putLong(KEY_CURSOR_GENERATION, next)
            putInt(KEY_LAST_SAFE_CURSOR_ID, 0)
        }
        next
    }

    /**
     * Invalidates recovery globally when an attached application context is available.
     * Safe no-op in pure JVM tests where no Android Context exists.
     */
    fun markDirtyGlobal() {
        val ctx = attachedAppContext.get()
        if (ctx != null) {
            markDirty(ctx)
        } else {
            inMemoryGeneration.incrementAndGet()
        }
    }

    /**
     * Persists cursor advancement ONLY if `dirtyGeneration` has not changed since [startGeneration].
     * Returns `true` if persisted, `false` if a concurrent mutation invalidated this pass.
     */
    fun saveProgressIfCurrent(
        context: Context,
        startGeneration: Long,
        lastSafeCursorId: Int,
        completed: Boolean
    ): Boolean = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activeGen = maxOf(prefs.getLong(KEY_DIRTY_GENERATION, 0L), inMemoryGeneration.get())
        if (activeGen != startGeneration) {
            return@synchronized false
        }
        prefs.edit {
            putInt(KEY_VERSION, CURRENT_RECOVERY_VERSION)
            putLong(KEY_DIRTY_GENERATION, startGeneration)
            putLong(KEY_CURSOR_GENERATION, startGeneration)
            putInt(KEY_LAST_SAFE_CURSOR_ID, lastSafeCursorId.coerceAtLeast(0))
            if (completed) {
                putLong(KEY_COMPLETED_GENERATION, startGeneration)
                putLong(KEY_COMPLETED_AT, System.currentTimeMillis())
            } else {
                putLong(KEY_COMPLETED_GENERATION, -1L)
            }
        }
        true
    }

    fun clear(context: Context) = synchronized(lock) {
        inMemoryGeneration.set(0L)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit { clear() }
    }
}

/**
 * Deterministic, bounded, resumable, idempotent historical account balance recovery engine
 * (Phase 1.10.2 Batch 3 & Batch 3.1 / AID-008, BR-001..BR-006).
 *
 * Guarantees:
 * - Zero Room schema changes (Room v14 strictly preserved).
 * - Resumable cursor pagination (`id > :afterId`) with monotonic generation invalidation.
 * - Bounded per-batch memory: NEVER calls `getAll()` on accounts or observations.
 * - Fast-skips already-recovered rows without unnecessary regex parsing.
 * - Atomic write-boundary ownership check via `insertObservationIfEligible`.
 * - Ambiguous same-type balance conflicts withheld and reported in `ambiguousBalance`.
 * - Fail-closed on account/rejection/observation lookup errors; propagates `CancellationException`.
 * - Serialized across the process via [PROCESS_RECOVERY_MUTEX].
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
        var lastSafeCursorId = startAfterId
        var hitFailureCursorLock = false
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
        var staleSkipped = 0
        var dbFailure = 0
        var interrupted = false
        var hasMore = false

        val safeBatch = batchSize.coerceIn(1, 500)
        val safeMax = maxExpenses.coerceAtLeast(1)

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

                // BR-005: Bounded per-batch account, rejection, and observation lookups (PK/indexed, chunked).
                val batchAccountIds = batch.mapNotNull { it.accountId?.takeIf { id -> id.isNotBlank() } }.distinct()
                val accountsById = try {
                    accountRepository.getByIds(batchAccountIds).associateBy { it.id }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    dbFailure++
                    hitFailureCursorLock = true
                    SecureLogger.w(TAG, "Batch account lookup failed: ${e.javaClass.simpleName}")
                    break
                }
                val rejectedIds = try {
                    accountRepository.getRejectedIdsFor(batchAccountIds)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    // BR-004: Fail closed — NEVER treat a rejection lookup failure as emptySet()!
                    dbFailure++
                    hitFailureCursorLock = true
                    SecureLogger.w(TAG, "Batch rejection lookup failed: ${e.javaClass.simpleName}")
                    break
                }
                val batchTxIds = batch.map { it.id }
                val existingObsByTxId = try {
                    batchTxIds.chunked(SQLITE_MAX_PARAMS)
                        .flatMap { chunk -> accountBalanceDao.getObservationsForTransactions(chunk) }
                        .groupBy { it.transactionId }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    dbFailure++
                    hitFailureCursorLock = true
                    SecureLogger.w(TAG, "Batch observation lookup failed: ${e.javaClass.simpleName}")
                    break
                }

                for (expense in batch) {
                    coroutineContext.ensureActive()
                    val previousId = afterId
                    examined++
                    afterId = expense.id

                    val outcome = recoverSingleInternal(
                        expense = expense,
                        accountsById = accountsById,
                        rejectedIds = rejectedIds,
                        existingForTx = existingObsByTxId[expense.id].orEmpty()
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
                    staleSkipped += outcome.staleSkipped
                    dbFailure += outcome.databaseFailure

                    if (outcome.databaseFailure > 0) {
                        // BR-001 / BR-004: Stop advancing safe cursor before the first failed row so it is retried!
                        if (!hitFailureCursorLock) {
                            lastSafeCursorId = previousId
                            hitFailureCursorLock = true
                        }
                    } else if (!hitFailureCursorLock) {
                        lastSafeCursorId = expense.id
                    }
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
            hitFailureCursorLock = true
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
            staleSkipped = staleSkipped,
            databaseFailure = dbFailure,
            interrupted = interrupted,
            lastExaminedExpenseId = afterId,
            lastSafeCursorId = lastSafeCursorId,
            hasMore = hasMore,
            durationMs = durationMs
        )
        SecureLogger.i(
            TAG,
            "Recovery done: examined=$examined eligible=$eligible recovered=$newRecovered skipped=$existingSkipped ambiguous=$ambiguousBalance stale=$staleSkipped conflict=$ownershipConflict rejected=$rejectedAccount missing=$missingEvidence failed=$failedExtraction dbFail=$dbFailure hasMore=$hasMore durationMs=$durationMs"
        )
        return@withLock report
    }

    suspend fun recoverForExpense(
        expense: Expense,
        account: KnownFinancialAccount
    ): Int {
        return AccountBalanceObservationRecorder.recoverFromExpense(
            dao = accountBalanceDao,
            account = account,
            expense = expense,
            accountRepository = accountRepository
        )
    }

    suspend fun invalidateTransactionObservations(expenseId: Int): Int {
        return accountBalanceDao.deleteNonManualObservationsForTransaction(expenseId)
    }

    suspend fun invalidateTransactionObservationsBulk(expenseIds: List<Int>): Int {
        if (expenseIds.isEmpty()) return 0
        return accountBalanceDao.deleteNonManualObservationsForTransactions(expenseIds)
    }

    /**
     * Fast-path heuristic (BR-005): when an expense already has observations matching [sourceKey]
     * and [accountId], skip expensive regex parsing unless [raw] contains keywords for additional
     * observation types that aren't stored yet.
     */
    private fun alreadyHasAllLikelyObservations(
        raw: String,
        accountId: String,
        sourceKey: String,
        isCreditCard: Boolean,
        existingForTx: List<AccountBalanceObservation>
    ): Boolean {
        val matchingTypes = existingForTx
            .filter { it.accountId == accountId && it.sourceKey == sourceKey }
            .map { it.balanceType }
            .toSet()
        if (matchingTypes.isEmpty()) return false

        val lower = raw.lowercase()
        if (isCreditCard) {
            if (lower.contains("limit") && BalanceObservationType.CREDIT_LIMIT.name !in matchingTypes &&
                BalanceObservationType.AVAILABLE_CREDIT.name !in matchingTypes) return false
            if (lower.contains("outstanding") && BalanceObservationType.CARD_OUTSTANDING.name !in matchingTypes) return false
            if (lower.contains("min") && lower.contains("due") && BalanceObservationType.MINIMUM_DUE.name !in matchingTypes) return false
            if (lower.contains("total") && lower.contains("due") && BalanceObservationType.TOTAL_DUE.name !in matchingTypes) return false
            if (lower.contains("statement") && BalanceObservationType.STATEMENT_AMOUNT.name !in matchingTypes) return false
            return true
        }
        if (lower.contains("ledger") && BalanceObservationType.LEDGER_BALANCE.name !in matchingTypes) return false
        if (lower.contains("closing") && BalanceObservationType.CLOSING_BALANCE.name !in matchingTypes) return false
        if ((lower.contains("opening") || lower.contains("previous") || lower.contains("prev ")) &&
            BalanceObservationType.OPENING_BALANCE.name !in matchingTypes) return false
        return true
    }

    private suspend fun recoverSingleInternal(
        expense: Expense,
        accountsById: Map<String, KnownFinancialAccount>,
        rejectedIds: Set<String>,
        existingForTx: List<AccountBalanceObservation>
    ): SingleOutcome {
        if (expense.isPending || expense.type.equals("Unknown", ignoreCase = true)) {
            return SingleOutcome(missingEvidence = 1)
        }
        val acctId = expense.accountId?.takeIf { it.isNotBlank() }
            ?: return SingleOutcome(unknownAccount = 1)
        if (acctId in rejectedIds) {
            return SingleOutcome(rejectedAccount = 1)
        }
        val account = accountsById[acctId]
            ?: return SingleOutcome(unknownAccount = 1)
        val hasCanonicalRejection = try {
            accountRepository.findMatchingRejection(account) != null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return SingleOutcome(databaseFailure = 1)
        }
        if (hasCanonicalRejection) {
            return SingleOutcome(rejectedAccount = 1)
        }
        if (account.instrumentType == InstrumentType.UNKNOWN) {
            return SingleOutcome(unsupportedInstrument = 1)
        }
        val raw = expense.rawText?.takeIf { it.isNotBlank() }
            ?: return SingleOutcome(missingEvidence = 1)

        val sourceKey = expense.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${expense.id}"
        val isCreditCard = account.instrumentType == InstrumentType.CARD

        // BR-005: Skip full regex extraction when existing observations already cover this row.
        if (existingForTx.isNotEmpty() &&
            alreadyHasAllLikelyObservations(raw, account.id, sourceKey, isCreditCard, existingForTx)
        ) {
            return SingleOutcome(
                eligible = 1,
                existingSkipped = existingForTx.count { it.accountId == account.id && it.sourceKey == sourceKey }
            )
        }

        val direction = when {
            expense.type.equals("Credit", ignoreCase = true) -> TransactionDirection.CREDIT
            expense.type.equals("Debit", ignoreCase = true) -> TransactionDirection.DEBIT
            else -> TransactionDirection.UNKNOWN
        }
        if (AccountBalanceObservationRecorder.hasConflictingAccountEvidence(raw, account, direction)) {
            return SingleOutcome(ownershipConflict = 1)
        }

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
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return SingleOutcome(failedExtraction = 1)
        }

        if (candidate.status == TransactionStatus.FAILED ||
            candidate.status == TransactionStatus.DECLINED ||
            CANCELLED_TX_REGEX.containsMatchIn(raw)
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
        val extraction = AccountBalanceObservationRecorder.extractObservationsWithAmbiguity(
            candidate = aligned,
            accountId = account.id,
            transactionId = expense.id,
            source = expense.source.ifBlank { "SMS_HISTORY" },
            isCreditCard = isCreditCard
        )
        val ambiguousCount = if (extraction.ambiguousTypes.isNotEmpty()) 1 else 0
        if (extraction.observations.isEmpty()) {
            return SingleOutcome(
                ambiguousBalance = ambiguousCount,
                missingEvidence = if (ambiguousCount == 0) 1 else 0
            )
        }

        val existingKeys = existingForTx
            .mapNotNull { o -> o.sourceKey?.let { Triple(o.accountId, it, o.balanceType) } }
            .toSet()

        var inserted = 0
        var existing = 0
        var stale = 0
        var dbFail = 0
        for (obs in extraction.observations) {
            val sig = obs.sourceKey?.let { Triple(obs.accountId, it, obs.balanceType) }
            if (sig != null && sig in existingKeys) {
                existing++
                continue
            }
            try {
                // BR-002: Atomic write-boundary ownership check inside SQLite!
                val rowId = accountBalanceDao.insertObservationIfEligible(
                    id = obs.id,
                    accountId = obs.accountId,
                    amountMinor = obs.amountMinor,
                    balanceType = obs.balanceType,
                    reliability = obs.reliability,
                    source = obs.source,
                    sourceKey = obs.sourceKey,
                    transactionId = expense.id,
                    effectiveAtMillis = obs.effectiveAtMillis,
                    observedAtMillis = obs.observedAtMillis,
                    timestampPrecision = obs.timestampPrecision,
                    reconciliationState = obs.reconciliationState,
                    discrepancyMinor = obs.discrepancyMinor,
                    note = obs.note,
                    expectedRawText = raw,
                    expectedInstrumentType = account.instrumentType.name
                )
                if (rowId > 0L) {
                    inserted++
                } else {
                    stale++
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                dbFail++
            }
        }
        return SingleOutcome(
            eligible = 1,
            existingSkipped = existing,
            newRecovered = inserted,
            ambiguousBalance = ambiguousCount,
            staleSkipped = stale,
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
        val staleSkipped: Int = 0,
        val databaseFailure: Int = 0
    )

    companion object {
        private const val TAG = "HistoricalBalanceRecovery"
        private const val SQLITE_MAX_PARAMS = 900
        private val CANCELLED_TX_REGEX = Regex("""(?i)\b(?:cancelled|canceled)\b""")
        const val DEFAULT_BATCH_SIZE = 50
        const val DEFAULT_MAX_EXPENSES_PER_RUN = 500
        private val PROCESS_RECOVERY_MUTEX = Mutex()

        /**
         * Resumable, generation-invalidated, off-main-thread startup recovery entry point (BR-001, BR-003).
         *
         * - Skips immediately when `completedGeneration == currentGeneration`.
         * - Resumes from persisted `lastSafeCursorId` across bounded passes until `hasMore == false`.
         * - Stops advancing cursor on transient DB failures so failed rows are retried.
         * - Never overwrites a concurrent mutation that bumped `dirtyGeneration` during recovery.
         */
        suspend fun runStartupRecoveryIfNeeded(
            context: Context,
            database: AppDatabase,
            batchSize: Int = DEFAULT_BATCH_SIZE,
            maxExpenses: Int = DEFAULT_MAX_EXPENSES_PER_RUN
        ): HistoricalBalanceRecoveryReport? = withContext(Dispatchers.IO) {
            StartupBalanceRecoveryCheckpoint.attachContext(context)
            val prevState = StartupBalanceRecoveryCheckpoint.read(context)
            val startGen = StartupBalanceRecoveryCheckpoint.currentGeneration(context)
            if (prevState != null && prevState.isCompletedForCurrentGeneration) {
                return@withContext null
            }
            val startAfterId = prevState?.resumeCursorId() ?: 0

            val expenseDao = database.expenseDao()
            val accountRepo = KnownFinancialAccountRepository(
                database.knownFinancialAccountDao(),
                database.rejectedFinancialAccountDao()
            )
            val manager = HistoricalBalanceRecoveryManager(
                expenseDao = expenseDao,
                accountBalanceDao = database.accountBalanceDao(),
                accountRepository = accountRepo
            )
            val report = manager.recoverAll(
                batchSize = batchSize,
                maxExpenses = maxExpenses,
                startAfterId = startAfterId
            )

            // Persist safe cursor progress (or completion) ONLY if no concurrent invalidation occurred.
            val completed = report.databaseFailure == 0 && !report.interrupted && !report.hasMore
            if (!report.interrupted) {
                StartupBalanceRecoveryCheckpoint.saveProgressIfCurrent(
                    context = context,
                    startGeneration = startGen,
                    lastSafeCursorId = report.lastSafeCursorId,
                    completed = completed
                )
            }
            report
        }
    }
}
