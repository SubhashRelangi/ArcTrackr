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

    data class Snapshot(
        val state: State?,
        val activeGeneration: Long
    )

    fun attachContext(context: Context) {
        attachedAppContext.set(context.applicationContext)
    }

    /**
     * Returns a single atomic snapshot of checkpoint state and monotonic generation (B32-004).
     * Also persists any pre-attach [markDirtyGlobal] increments so early invalidations are never lost.
     */
    fun readSnapshot(context: Context): Snapshot = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasVersion = prefs.contains(KEY_VERSION)
        val persistedDirtyGen = if (hasVersion) prefs.getLong(KEY_DIRTY_GENERATION, 0L) else 0L
        val memGen = inMemoryGeneration.get()
        val effectiveGen = maxOf(persistedDirtyGen, memGen)

        if (memGen > persistedDirtyGen) {
            // Preserve pre-attach / in-memory invalidations across restart and prevent stale completion.
            prefs.edit {
                putInt(KEY_VERSION, CURRENT_RECOVERY_VERSION)
                putLong(KEY_DIRTY_GENERATION, effectiveGen)
                putLong(KEY_COMPLETED_GENERATION, -1L)
                putLong(KEY_CURSOR_GENERATION, effectiveGen)
                putInt(KEY_LAST_SAFE_CURSOR_ID, 0)
            }
            return@synchronized Snapshot(
                state = State(
                    version = CURRENT_RECOVERY_VERSION,
                    dirtyGeneration = effectiveGen,
                    completedGeneration = -1L,
                    cursorGeneration = effectiveGen,
                    lastSafeCursorId = 0
                ),
                activeGeneration = effectiveGen
            )
        }

        inMemoryGeneration.updateAndGet { maxOf(it, effectiveGen) }
        val state = if (!hasVersion) {
            null
        } else {
            State(
                version = prefs.getInt(KEY_VERSION, 0),
                dirtyGeneration = persistedDirtyGen,
                completedGeneration = prefs.getLong(KEY_COMPLETED_GENERATION, -1L),
                cursorGeneration = prefs.getLong(KEY_CURSOR_GENERATION, -1L),
                lastSafeCursorId = prefs.getInt(KEY_LAST_SAFE_CURSOR_ID, 0)
            )
        }
        Snapshot(state = state, activeGeneration = effectiveGen)
    }

    fun read(context: Context): State? = readSnapshot(context).state

    fun currentGeneration(context: Context): Long = readSnapshot(context).activeGeneration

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
        recoverAllUnlocked(batchSize = batchSize, maxExpenses = maxExpenses, startAfterId = startAfterId)
    }

    internal suspend fun recoverAllUnlocked(
        batchSize: Int = DEFAULT_BATCH_SIZE,
        maxExpenses: Int = DEFAULT_MAX_EXPENSES_PER_RUN,
        startAfterId: Int = 0
    ): HistoricalBalanceRecoveryReport {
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
            // B33-005: When starting from cursor 0, clean up any orphaned/ineligible non-manual
            // observations whose source expense became null-rawText, pending, Unknown, unlinked,
            // reassigned, key-changed, deleted, or whose account became rejected.
            if (startAfterId == 0) {
                try {
                    accountBalanceDao.deleteOrphanedNonManualObservations()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    dbFailure++
                    hitFailureCursorLock = true
                    SecureLogger.w(TAG, "Orphaned observation cleanup failed: ${e.javaClass.simpleName}")
                }
            }
            while (!hitFailureCursorLock && examined < safeMax) {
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
        return report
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
     * Recovers missing or stale balance observations for a single expense, keeping
     * explicit manual reconciliations untouched.
     */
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
        val raw = expense.rawText?.takeIf { it.isNotBlank() } ?: run {
            val fallbackKey = expense.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${expense.id}"
            val staleObs = existingForTx.filter { obs ->
                obs.accountId == account.id &&
                    obs.sourceKey == fallbackKey &&
                    BalanceObservationType.fromNameOrNull(obs.balanceType)?.isManual != true
            }
            if (staleObs.isNotEmpty() && expense.rawText != null) {
                try {
                    accountBalanceDao.deleteNonManualObservationsForTxIfMatches(
                        transactionId = expense.id,
                        accountId = account.id,
                        sourceKey = fallbackKey,
                        expectedRawText = expense.rawText!!,
                        expectedType = expense.type,
                        expectedDateMillis = expense.dateMillis,
                        expectedNotificationKey = expense.notificationKey,
                        expectedExpenseAccountSuffix = expense.accountSuffix
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return SingleOutcome(missingEvidence = 1, databaseFailure = 1)
                }
            }
            return SingleOutcome(missingEvidence = 1)
        }

        val sourceKey = expense.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${expense.id}"
        val isCreditCard = account.instrumentType == InstrumentType.CARD
        val canonicalInst = com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
            .canonicalStorageId(account.institutionId, account.instrumentType)

        // B32-001: Separate non-manual observations scoped to (account.id, sourceKey).
        // Explicit manual reconciliations (MANUAL_OPENING, MANUAL_CORRECTION) are NEVER deleted or overwritten.
        val existingNonManualForTx = existingForTx.filter { obs ->
            obs.accountId == account.id &&
                obs.sourceKey == sourceKey &&
                BalanceObservationType.fromNameOrNull(obs.balanceType)?.isManual != true
        }

        val direction = when {
            expense.type.equals("Credit", ignoreCase = true) -> TransactionDirection.CREDIT
            expense.type.equals("Debit", ignoreCase = true) -> TransactionDirection.DEBIT
            else -> TransactionDirection.UNKNOWN
        }
        if (AccountBalanceObservationRecorder.hasConflictingAccountEvidence(raw, account, direction)) {
            if (existingNonManualForTx.isNotEmpty()) {
                try {
                    accountBalanceDao.deleteNonManualObservationsForTxIfMatches(
                        transactionId = expense.id,
                        accountId = account.id,
                        sourceKey = sourceKey,
                        expectedRawText = raw,
                        expectedType = expense.type,
                        expectedDateMillis = expense.dateMillis,
                        expectedNotificationKey = expense.notificationKey,
                        expectedExpenseAccountSuffix = expense.accountSuffix
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return SingleOutcome(ownershipConflict = 1, databaseFailure = 1)
                }
            }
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
            // Transient or parser failure: NEVER delete valid existing observations!
            return SingleOutcome(failedExtraction = 1)
        }

        if (candidate.status == TransactionStatus.FAILED ||
            candidate.status == TransactionStatus.DECLINED ||
            CANCELLED_TX_REGEX.containsMatchIn(raw)
        ) {
            if (existingNonManualForTx.isNotEmpty()) {
                try {
                    accountBalanceDao.deleteNonManualObservationsForTxIfMatches(
                        transactionId = expense.id,
                        accountId = account.id,
                        sourceKey = sourceKey,
                        expectedRawText = raw,
                        expectedType = expense.type,
                        expectedDateMillis = expense.dateMillis,
                        expectedNotificationKey = expense.notificationKey,
                        expectedExpenseAccountSuffix = expense.accountSuffix
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return SingleOutcome(missingEvidence = 1, databaseFailure = 1)
                }
            }
            return SingleOutcome(missingEvidence = 1)
        }

        if (candidate.secondaryAmounts.isEmpty()) {
            if (existingNonManualForTx.isNotEmpty()) {
                try {
                    accountBalanceDao.deleteNonManualObservationsForTxIfMatches(
                        transactionId = expense.id,
                        accountId = account.id,
                        sourceKey = sourceKey,
                        expectedRawText = raw,
                        expectedType = expense.type,
                        expectedDateMillis = expense.dateMillis,
                        expectedNotificationKey = expense.notificationKey,
                        expectedExpenseAccountSuffix = expense.accountSuffix
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    return SingleOutcome(missingEvidence = 1, databaseFailure = 1)
                }
            }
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
        val extractedTypeNames = extraction.observations.map { it.balanceType }.toSet()
        val ambiguousTypeNames = extraction.ambiguousTypes.map { it.name }.toSet()

        var inserted = 0
        var existing = 0
        var dupSkipped = 0
        var stale = 0
        var dbFail = 0

        // B32-001: Remove stale non-manual observations whose balanceType is now absent or ambiguous.
        for (oldObs in existingNonManualForTx) {
            if (oldObs.balanceType in ambiguousTypeNames || oldObs.balanceType !in extractedTypeNames) {
                try {
                    accountBalanceDao.deleteNonManualObservationByKeyIfMatches(
                        transactionId = expense.id,
                        accountId = account.id,
                        sourceKey = oldObs.sourceKey,
                        balanceType = oldObs.balanceType,
                        expectedRawText = raw,
                        expectedType = expense.type,
                        expectedDateMillis = expense.dateMillis,
                        expectedNotificationKey = expense.notificationKey,
                        expectedExpenseAccountSuffix = expense.accountSuffix
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    dbFail++
                }
            }
        }

        if (extraction.observations.isEmpty()) {
            return SingleOutcome(
                ambiguousBalance = ambiguousCount,
                missingEvidence = if (ambiguousCount == 0) 1 else 0,
                databaseFailure = dbFail
            )
        }

        val existingNonManualByType = existingNonManualForTx.associateBy { it.balanceType }
        val existingManualTypes = existingForTx
            .filter { obs ->
                obs.accountId == account.id &&
                    obs.sourceKey == sourceKey &&
                    BalanceObservationType.fromNameOrNull(obs.balanceType)?.isManual == true
            }
            .map { it.balanceType }
            .toSet()

        for (obs in extraction.observations) {
            if (obs.balanceType in existingManualTypes) {
                existing++
                continue
            }
            val prev = existingNonManualByType[obs.balanceType]
            if (prev != null) {
                val matchesExactly = prev.amountMinor == obs.amountMinor &&
                    prev.effectiveAtMillis == obs.effectiveAtMillis &&
                    prev.timestampPrecision == obs.timestampPrecision &&
                    prev.reliability == obs.reliability
                if (matchesExactly) {
                    existing++
                    continue
                }
                // B32-001: Stale non-manual observation differs from current evidence -> replace atomically!
                try {
                    val rowId = accountBalanceDao.replaceNonManualObservationIfEligible(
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
                        expectedInstrumentType = account.instrumentType.name,
                        expectedType = expense.type,
                        expectedDateMillis = expense.dateMillis,
                        expectedNotificationKey = expense.notificationKey,
                        expectedInstitutionId = account.institutionId,
                        expectedAccountSuffix = account.accountSuffix,
                        expectedCanonicalInstitutionId = canonicalInst,
                        expectedExpenseAccountSuffix = expense.accountSuffix,
                        expectedTimestampPrecision = expense.timestampPrecision,
                        expectedSource = expense.source
                    )
                    if (rowId > 0L) {
                        inserted++
                    } else {
                        stale++
                    }
                } catch (_: com.subhashrelangi.arctrackr.data.ObservationReplaceAbortedException) {
                    stale++
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    dbFail++
                }
                continue
            }
            try {
                // BR-002 / B32-005: Atomic write-boundary ownership check inside SQLite!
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
                    expectedInstrumentType = account.instrumentType.name,
                    expectedType = expense.type,
                    expectedDateMillis = expense.dateMillis,
                    expectedNotificationKey = expense.notificationKey,
                    expectedInstitutionId = account.institutionId,
                    expectedAccountSuffix = account.accountSuffix,
                    expectedCanonicalInstitutionId = canonicalInst,
                    expectedExpenseAccountSuffix = expense.accountSuffix,
                    expectedTimestampPrecision = expense.timestampPrecision,
                    expectedSource = expense.source
                )
                if (rowId > 0L) {
                    inserted++
                } else {
                    val alreadyExists = try {
                        accountBalanceDao.countObservationForKey(obs.accountId, obs.sourceKey, obs.balanceType) > 0
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        false
                    }
                    if (alreadyExists) dupSkipped++ else stale++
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
            duplicateSkipped = dupSkipped,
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
            // B32-004: Serialize checkpoint snapshot read, recovery pass, and progress save
            // under PROCESS_RECOVERY_MUTEX (never holding a SQLite write lock during parsing).
            PROCESS_RECOVERY_MUTEX.withLock {
                val snapshot = StartupBalanceRecoveryCheckpoint.readSnapshot(context)
                val prevState = snapshot.state
                val startGen = snapshot.activeGeneration
                if (prevState != null && prevState.isCompletedForCurrentGeneration) {
                    return@withLock null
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
                val report = manager.recoverAllUnlocked(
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
}
