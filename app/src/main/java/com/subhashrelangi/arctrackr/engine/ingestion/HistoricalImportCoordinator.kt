package com.subhashrelangi.arctrackr.engine.ingestion

import android.content.Context
import android.database.sqlite.SQLiteCantOpenDatabaseException
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteDiskIOException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.HistoricalImportDao
import com.subhashrelangi.arctrackr.data.HistoricalImportItem
import com.subhashrelangi.arctrackr.data.HistoricalImportItemOutcome
import com.subhashrelangi.arctrackr.data.HistoricalImportSession
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountEnrichment
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.ScannedTransactionItem
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionAnalysis
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.returnType
import com.subhashrelangi.arctrackr.security.SecureLogger
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import com.subhashrelangi.arctrackr.utils.IgnoreRule
import com.subhashrelangi.arctrackr.utils.IgnoreRulesManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Snapshot emitted to UI screens observing a historical SMS import session (Phase 1.6).
 * Strictly derived from committed Room state.
 */
data class HistoricalImportSnapshot(
    val session: HistoricalImportSession
) {
    val sessionId: String get() = session.sessionId
    val state: HistoricalImportState get() = session.stateEnum
    val totalSelected: Int get() = session.totalSelected
    val processedCount: Int get() = session.processedCount
    val insertedCount: Int get() = session.insertedCount
    val updatedCount: Int get() = session.updatedCount
    val enrichedCount: Int get() = session.enrichedCount
    val duplicateCount: Int get() = session.duplicateCount
    val pendingReviewCount: Int get() = session.pendingReviewCount
    val rejectedCount: Int get() = session.rejectedCount
    val failedCount: Int get() = session.failedCount
    val unprocessedCount: Int get() = session.unprocessedCount
    val totalAmountImported: Double get() = session.totalAmountImported
    val totalIncomeImported: Double get() = session.totalIncomeImported
    val isActive: Boolean get() = state.isActive
    val isReconciled: Boolean get() = session.isReconciled()
    val progressFraction: Float
        get() = if (totalSelected <= 0) 0f else (processedCount.toFloat() / totalSelected.toFloat()).coerceIn(0f, 1f)
}

/**
 * Converts a committed [HistoricalImportSession] to the legacy [SmsImportResult.Success] shape
 * only when all candidates have settled with zero failures and zero unprocessed items.
 */
fun HistoricalImportSession.toSmsImportResult(): SmsImportResult {
    return when (stateEnum) {
        HistoricalImportState.CANCELLED -> SmsImportResult.Cancelled
        HistoricalImportState.FAILED -> SmsImportResult.Failure(
            IllegalStateException(lastErrorCategory ?: "IMPORT_FAILED"),
            "Import failed (${lastErrorCategory ?: "error"})"
        )
        HistoricalImportState.COMPLETED,
        HistoricalImportState.PARTIAL -> SmsImportResult.Success(
            totalProcessed = processedCount,
            insertedCount = insertedCount,
            updatedCount = updatedCount,
            enrichedCount = enrichedCount,
            duplicatesSkippedCount = duplicateCount,
            reviewPendingCount = pendingReviewCount,
            rejectedCount = rejectedCount,
            errorCount = failedCount,
            totalAmountImported = totalAmountImported,
            totalIncomeImported = totalIncomeImported,
            persistenceResults = emptyList()
        )
        HistoricalImportState.QUEUED,
        HistoricalImportState.IMPORTING,
        HistoricalImportState.RECOVERING -> SmsImportResult.Failure(
            IllegalStateException("IMPORT_STILL_ACTIVE"),
            "Import is still in progress"
        )
    }
}

/**
 * Result returned when attempting to enqueue a new historical import session.
 */
sealed class StartImportOutcome {
    data class Started(val sessionId: String, val snapshot: HistoricalImportSnapshot) : StartImportOutcome()
    data class AlreadyRunning(val sessionId: String, val snapshot: HistoricalImportSnapshot?) : StartImportOutcome()
    data class Rejected(val reason: String) : StartImportOutcome()
}

private sealed class StartReservation {
    data class Claimed(val sessionId: String, val snapshot: HistoricalImportSnapshot) : StartReservation()
    data class Busy(val outcome: StartImportOutcome.AlreadyRunning) : StartReservation()
}

private sealed class ResumeReservation {
    data class Claimed(val sessionId: String) : ResumeReservation()
    data class Done(val snapshot: HistoricalImportSnapshot?) : ResumeReservation()
}

/**
 * Testable, process-independent historical SMS import engine (Phase 1.6).
 *
 * Architectural guarantees:
 * 1. Owns execution on a caller-supplied process-lifetime scope (never Compose rememberCoroutineScope).
 * 2. Persists session and per-candidate checkpoints in Room BEFORE processing starts.
 * 3. Couples financial write (Expense + TransactionEvidence + Bank note) and candidate outcome
 *    checkpoint atomically inside a single SQLite transaction via TransactionPersistenceManager.
 * 4. Recovery re-reads ONLY approved smsIds inside the original [startTimeMillis..endTimeMillis] window.
 * 5. Serializes execution via [sessionMutex] so two workers can never run the same session concurrently.
 * 6. Distinguishes systemic DB failures (pause session) from single malformed candidates (record & continue).
 * 7. Rethrows CancellationException after preserving recoverable session state.
 * 8. Logs strictly privacy-safe counts and codes under tag ArcTrackr:SmsImport.
 */
class HistoricalImportEngine(
    private val expenseDao: ExpenseDao,
    private val importDao: HistoricalImportDao,
    private val smsReader: SmsReader,
    private val permissionChecker: () -> Boolean,
    private val ignoreRulesProvider: () -> List<IgnoreRule> = { emptyList() },
    private val persistenceManager: TransactionPersistenceManager = TransactionPersistenceManager,
    private val synchronizer: HistoricalSmsAccountRegistrySynchronizer? = null,
    private val initializePersistence: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val scheduleRecovery: () -> Unit = {},
    private val cancelRecovery: () -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatcher)
) {
    private val startMutex = Mutex()
    private val sessionMutex = Mutex()
    private val _state = MutableStateFlow<HistoricalImportSnapshot?>(null)
    val state: StateFlow<HistoricalImportSnapshot?> = _state.asStateFlow()

    @Volatile
    private var activeSessionId: String? = null

    @Volatile
    private var activeJob: Job? = null

    private val cancelRequestedSessions = ConcurrentHashMap.newKeySet<String>()
    private val inMemoryCandidates = ConcurrentHashMap<String, Map<String, ScannedTransactionItem>>()

    /**
     * Reconciles any active/RECOVERING session whose candidates are already all processed
     * (unprocessedCount == 0) without reprocessing committed financial records.
     */
    suspend fun reconcileStaleActiveSession(): HistoricalImportSnapshot? {
        // If a session is actively executing in this process, never interfere.
        if (!sessionMutex.tryLock()) return _state.value
        return try {
            val active = startMutex.withLock {
                val row = importDao.getActiveSession() ?: return@withLock null
                if (activeSessionId == row.sessionId) return@withLock null
                row
            } ?: return null
            val unprocessed = importDao.getUnprocessedItems(active.sessionId)
            if (unprocessed.isNotEmpty()) return null
            finalizeStaleSession(active.sessionId)
        } finally {
            sessionMutex.unlock()
        }
    }

    private suspend fun finalizeStaleSession(sessionId: String): HistoricalImportSnapshot? {
        val current = importDao.getSession(sessionId) ?: return null
        if (current.stateEnum == HistoricalImportState.CANCELLED ||
            current.stateEnum == HistoricalImportState.COMPLETED
        ) {
            return HistoricalImportSnapshot(current)
        }
        val recomputed = importDao.recomputeSession(
            sessionId = sessionId,
            nowMillis = clock(),
            explicitState = null
        ) ?: return null
        if (recomputed.unprocessedCount > 0) {
            return HistoricalImportSnapshot(recomputed)
        }
        val terminal = deriveTerminalState(recomputed)
        val finalized = importDao.recomputeSession(
            sessionId = sessionId,
            nowMillis = clock(),
            explicitState = terminal
        ) ?: return null
        logState(finalized, reason = "STALE_SESSION_RECONCILED")
        val snap = HistoricalImportSnapshot(finalized)
        _state.value = snap
        return snap
    }

    /**
     * Loads the latest persisted session from Room into [state] without mutating anything.
     * Reconciles stale RECOVERING/IMPORTING sessions that already have zero unprocessed items.
     */
    suspend fun refreshLatest(): HistoricalImportSnapshot? {
        reconcileStaleActiveSession()
        val latest = importDao.getLatestSession()?.let { HistoricalImportSnapshot(it) }
        _state.value = latest
        return latest
    }

    /**
     * Creates a durable import session for the approved selection and launches execution
     * independently of the caller's UI lifecycle.
     *
     * DEF-161-02: Both launchAsync=true and launchAsync=false claim [activeSessionId] under
     * [startMutex] so concurrent async, sync, and mixed callers cannot create duplicate sessions.
     * Lock ordering: [startMutex] is released before [runSession] acquires [sessionMutex].
     */
    suspend fun startImport(
        scanResult: SmsScanResult.Success,
        selectedGroupIds: Set<String>?,
        selectedItemIds: Set<String>?,
        origin: String = ORIGIN_SETTINGS,
        launchAsync: Boolean = true
    ): StartImportOutcome {
        val selectedItems = filterApprovedItems(scanResult, selectedGroupIds, selectedItemIds)
        if (selectedItems.isEmpty()) {
            SecureLogger.i(TAG, "session=none state=REJECTED reason=ZERO_SELECTED_CANDIDATES origin=$origin")
            return StartImportOutcome.Rejected("No transactions selected for import")
        }

        val reservation = startMutex.withLock<StartReservation> {
            val existingActive = activeSessionId
            if (existingActive != null) {
                return@withLock StartReservation.Busy(
                    StartImportOutcome.AlreadyRunning(existingActive, _state.value)
                )
            }
            val now = clock()
            val newSessionId = UUID.randomUUID().toString().replace("-", "").take(16)
            // Stable sort matches HistoricalSmsImportManager: non-returns in ascending date order, then returns.
            val ordered = selectedItems.sortedBy { it.candidate.candidate.returnType != null }
            val itemsByKey = LinkedHashMap<String, ScannedTransactionItem>(ordered.size)
            val itemEntities = ordered.mapIndexed { index, item ->
                val key = candidateKeyFor(item)
                itemsByKey[key] = item
                HistoricalImportItem(
                    sessionId = newSessionId,
                    candidateKey = key,
                    ordinal = index,
                    smsId = item.sourceEvent.sourceId,
                    smsDateMillis = item.sourceEvent.eventTimestamp,
                    groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                    isReturn = item.candidate.candidate.returnType != null,
                    outcome = HistoricalImportItemOutcome.UNPROCESSED.name,
                    expenseId = null,
                    errorCategory = null,
                    updatedAt = now
                )
            }

            val session = HistoricalImportSession(
                sessionId = newSessionId,
                createdAt = now,
                updatedAt = now,
                startTimeMillis = scanResult.startTimeMillis,
                endTimeMillis = scanResult.endTimeMillis,
                origin = origin,
                state = HistoricalImportState.QUEUED.name,
                totalSelected = itemEntities.size,
                unprocessedCount = itemEntities.size,
                discoveryMessagesScanned = scanResult.messagesScanned,
                discoveryFinancialMessages = scanResult.financialMessages
            )

            importDao.createSessionWithItems(session, itemEntities)
            inMemoryCandidates[newSessionId] = itemsByKey
            // Claim ownership synchronously before releasing startMutex (covers both async and sync modes).
            activeSessionId = newSessionId
            val createdSnapshot = HistoricalImportSnapshot(session)
            _state.value = createdSnapshot
            logState(session, "START", durationMs = 0L)

            if (launchAsync) {
                launchSession(newSessionId, isRecovery = false)
            }
            StartReservation.Claimed(newSessionId, createdSnapshot)
        }

        val (sessionId, snapshot) = when (reservation) {
            is StartReservation.Busy -> return reservation.outcome
            is StartReservation.Claimed -> reservation.sessionId to reservation.snapshot
        }

        if (!launchAsync) {
            runSession(sessionId, isRecovery = false)
        }
        val latestSnapshot = _state.value?.takeIf { it.sessionId == sessionId }
            ?: importDao.getSession(sessionId)?.let { HistoricalImportSnapshot(it) }
            ?: snapshot
        return StartImportOutcome.Started(sessionId, latestSnapshot)
    }

    /**
     * Resumes an interrupted or partially processed session strictly for its previously approved
     * UNPROCESSED items within the original [startTimeMillis..endTimeMillis] window.
     */
    suspend fun resumeSession(
        sessionId: String? = null,
        launchAsync: Boolean = true
    ): HistoricalImportSnapshot? {
        val reservation = startMutex.withLock<ResumeReservation> {
            val target = if (sessionId != null) {
                importDao.getSession(sessionId)
            } else {
                importDao.getResumableSession()
            } ?: return@withLock ResumeReservation.Done(null)

            // Never revive an explicitly cancelled session.
            if (target.stateEnum == HistoricalImportState.CANCELLED) {
                val snap = HistoricalImportSnapshot(target)
                _state.value = snap
                return@withLock ResumeReservation.Done(snap)
            }

            // If already claimed in this process (foreground or recovery), do not double-execute.
            val currentOwner = activeSessionId
            if (currentOwner != null) {
                val ownerSnap = _state.value?.takeIf { it.sessionId == currentOwner }
                    ?: importDao.getSession(currentOwner)?.let { HistoricalImportSnapshot(it) }
                return@withLock ResumeReservation.Done(ownerSnap)
            }

            val unprocessed = importDao.getUnprocessedItems(target.sessionId)
            if (unprocessed.isEmpty()) {
                val finalized = finalizeStaleSession(target.sessionId)
                return@withLock ResumeReservation.Done(finalized)
            }

            cancelRequestedSessions.remove(target.sessionId)
            activeSessionId = target.sessionId
            _state.value = HistoricalImportSnapshot(target)
            if (launchAsync) {
                launchSession(target.sessionId, isRecovery = true)
            }
            ResumeReservation.Claimed(target.sessionId)
        }

        val claimedId = when (reservation) {
            is ResumeReservation.Done -> return reservation.snapshot
            is ResumeReservation.Claimed -> reservation.sessionId
        }
        if (!launchAsync) {
            return runSession(claimedId, isRecovery = true)
        }
        return _state.value
    }

    /**
     * Resets FAILED candidates of a session back to UNPROCESSED and re-runs only those approved items.
     */
    suspend fun retryFailed(
        sessionId: String,
        launchAsync: Boolean = true
    ): HistoricalImportSnapshot? {
        val target = importDao.getSession(sessionId) ?: return null
        val failedCount = importDao.resetFailedItemsForRetry(sessionId, clock())
        if (failedCount == 0 && importDao.getUnprocessedItems(sessionId).isEmpty()) {
            return refreshLatest()
        }
        importDao.recomputeSession(
            sessionId = sessionId,
            nowMillis = clock(),
            explicitState = HistoricalImportState.QUEUED
        )
        return resumeSession(sessionId, launchAsync = launchAsync)
    }

    /**
     * Explicitly cancels an active import session while preserving all previously committed transactions.
     */
    suspend fun cancelImport(
        sessionId: String,
        reason: String = "USER_CANCELLED"
    ): HistoricalImportSnapshot? {
        val target = importDao.getSession(sessionId) ?: return null
        if (target.stateEnum.isTerminal) {
            cancelRequestedSessions.remove(sessionId)
            return HistoricalImportSnapshot(target)
        }
        cancelRequestedSessions.add(sessionId)
        if (activeSessionId == sessionId) {
            activeJob?.cancel(CancellationException("User cancelled import session"))
        }
        val updated = importDao.recomputeSession(
            sessionId = sessionId,
            nowMillis = clock(),
            explicitState = HistoricalImportState.CANCELLED,
            cancellationReason = reason
        )
        if (importDao.getActiveSession() == null) {
            cancelRecovery()
        }
        inMemoryCandidates.remove(sessionId)
        if (updated != null) {
            logState(updated, reason = reason)
            val snap = HistoricalImportSnapshot(updated)
            _state.value = snap
            return snap
        }
        return null
    }

    /**
     * Waits for any currently running session job to finish (useful for deterministic tests).
     */
    suspend fun awaitIdle() {
        activeJob?.join()
    }

    /**
     * Clears in-memory candidate cache (used in tests to simulate process death before calling resumeSession).
     */
    internal fun dropInMemoryCacheForTesting(sessionId: String? = null) {
        if (sessionId != null) {
            inMemoryCandidates.remove(sessionId)
        } else {
            inMemoryCandidates.clear()
        }
    }

    private fun launchSession(sessionId: String, isRecovery: Boolean) {
        val job = scope.launch {
            runSession(sessionId, isRecovery)
        }
        if (activeSessionId == sessionId && job.isActive) {
            activeJob = job
        }
        job.invokeOnCompletion {
            if (activeSessionId == sessionId) {
                activeSessionId = null
                activeJob = null
            }
        }
    }

    internal suspend fun runSession(
        sessionId: String,
        isRecovery: Boolean
    ): HistoricalImportSnapshot? = sessionMutex.withLock {
        val startedAt = clock()
        activeSessionId = sessionId
        try {
            initializePersistence()
            val initialSession = importDao.getSession(sessionId) ?: return@withLock null
            if (initialSession.stateEnum == HistoricalImportState.CANCELLED ||
                initialSession.stateEnum == HistoricalImportState.COMPLETED
            ) {
                val snap = HistoricalImportSnapshot(initialSession)
                _state.value = snap
                return@withLock snap
            }

            if (cancelRequestedSessions.contains(sessionId)) {
                val cancelled = importDao.recomputeSession(
                    sessionId = sessionId,
                    nowMillis = clock(),
                    explicitState = HistoricalImportState.CANCELLED,
                    cancellationReason = "USER_CANCELLED"
                )
                return@withLock cancelled?.let { HistoricalImportSnapshot(it).also { s -> _state.value = s } }
            }

            val runState = if (isRecovery) HistoricalImportState.RECOVERING else HistoricalImportState.IMPORTING
            importDao.recomputeSession(
                sessionId = sessionId,
                nowMillis = clock(),
                explicitState = runState
            )?.let {
                _state.value = HistoricalImportSnapshot(it)
                logState(it, reason = if (isRecovery) "RECOVERY_STARTED" else "PROCESSING_STARTED")
            }

            val unprocessed = importDao.getUnprocessedItems(sessionId)
            if (unprocessed.isEmpty()) {
                return@withLock finalizeSession(sessionId, startedAt, lastErrorCategory = null)
            }

            val cachedMap = inMemoryCandidates[sessionId]
            val recoveredMap: Map<String, ScannedTransactionItem> = if (cachedMap == null || unprocessed.any { !cachedMap.containsKey(it.candidateKey) }) {
                if (!permissionChecker()) {
                    return@withLock finalizePausedSession(sessionId, startedAt, ERR_PERMISSION_REVOKED)
                }
                val recovered = recoverApprovedCandidates(initialSession, unprocessed)
                if (recovered == null) {
                    val reason = if (!permissionChecker()) ERR_PERMISSION_REVOKED else ERR_PROVIDER_FAILURE
                    return@withLock finalizePausedSession(sessionId, startedAt, reason)
                }
                recovered
            } else {
                emptyMap()
            }

            val claimedRecordIds = mutableSetOf<String>()
            val syncedIdentities = mutableSetOf<String>()
            var consecutiveDbErrors = 0
            var systemicErrorCategory: String? = null

            for (itemRow in unprocessed) {
                currentCoroutineContext().ensureActive()
                if (cancelRequestedSessions.contains(sessionId)) {
                    throw CancellationException("User cancelled import session")
                }

                // If permission was revoked mid-import and we need to re-read from inbox, pause safely.
                val scannedItem = cachedMap?.get(itemRow.candidateKey) ?: recoveredMap[itemRow.candidateKey]
                if (scannedItem == null) {
                    val outcome = if (recoveredMap.isEmpty() && !permissionChecker()) {
                        systemicErrorCategory = ERR_PERMISSION_REVOKED
                        break
                    } else {
                        HistoricalImportItemOutcome.REJECTED
                    }
                    val updated = importDao.recordItemAndRecompute(
                        sessionId = sessionId,
                        candidateKey = itemRow.candidateKey,
                        outcome = outcome,
                        expenseId = null,
                        errorCategory = ERR_SOURCE_MESSAGE_DELETED,
                        nowMillis = clock(),
                        nextState = runState
                    )
                    updated?.let { _state.value = HistoricalImportSnapshot(it) }
                    continue
                }

                val candidateToProcess = enrichCandidateWithAccount(scannedItem)
                val bankNameForNote = scannedItem.accountIdentity.institutionName?.takeIf { it.isNotBlank() }

                val result: ExpensePersistenceResult = try {
                    persistenceManager.processValidatedCandidate(
                        validated = candidateToProcess,
                        dao = expenseDao,
                        claimedRecordIds = claimedRecordIds,
                        bankNoteName = bankNameForNote,
                        onCommitted = { outcome ->
                            val (mappedOutcome, expenseId, errCat) = mapPersistenceOutcome(outcome)
                            val updatedSession = importDao.recordItemAndRecompute(
                                sessionId = sessionId,
                                candidateKey = itemRow.candidateKey,
                                outcome = mappedOutcome,
                                expenseId = expenseId,
                                errorCategory = errCat,
                                nowMillis = clock(),
                                nextState = runState,
                                lastErrorCategory = errCat
                            )
                            updatedSession?.let { _state.value = HistoricalImportSnapshot(it) }
                        }
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (t: Throwable) {
                    val errorCat = if (isSystemicDbError(t)) ERR_SYSTEMIC_DB_ERROR else ERR_MALFORMED_CANDIDATE
                    val updatedSession = importDao.recordItemAndRecompute(
                        sessionId = sessionId,
                        candidateKey = itemRow.candidateKey,
                        outcome = HistoricalImportItemOutcome.FAILED,
                        expenseId = null,
                        errorCategory = errorCat,
                        nowMillis = clock(),
                        nextState = runState,
                        lastErrorCategory = errorCat
                    )
                    updatedSession?.let { _state.value = HistoricalImportSnapshot(it) }
                    if (isSystemicDbError(t)) {
                        systemicErrorCategory = ERR_SYSTEMIC_DB_ERROR
                        break
                    }
                    continue
                }

                // processValidatedCandidate returns Rejected/Error before opening withLedgerTransaction in some cases,
                // so ensure the candidate row is always recorded exactly once.
                if (result is ExpensePersistenceResult.Rejected ||
                    result is ExpensePersistenceResult.Error ||
                    result is ExpensePersistenceResult.IgnoredNonFinancial
                ) {
                    val (mappedOutcome, expenseId, errCat) = mapPersistenceOutcome(result)
                    val updatedSession = importDao.recordItemAndRecompute(
                        sessionId = sessionId,
                        candidateKey = itemRow.candidateKey,
                        outcome = mappedOutcome,
                        expenseId = expenseId,
                        errorCategory = errCat,
                        nowMillis = clock(),
                        nextState = runState,
                        lastErrorCategory = errCat
                    )
                    updatedSession?.let { _state.value = HistoricalImportSnapshot(it) }
                }

                // Track systemic vs isolated errors.
                if (result is ExpensePersistenceResult.Error) {
                    if (isSystemicDbError(result.throwable)) {
                        systemicErrorCategory = ERR_SYSTEMIC_DB_ERROR
                        break
                    }
                    consecutiveDbErrors++
                    if (consecutiveDbErrors >= MAX_CONSECUTIVE_DB_ERRORS) {
                        systemicErrorCategory = ERR_SYSTEMIC_DB_ERROR
                        break
                    }
                } else {
                    consecutiveDbErrors = 0
                    // Synchronize account identity safely ONLY after an expense commits/matches.
                    if (synchronizer != null &&
                        (result is ExpensePersistenceResult.Inserted ||
                            result is ExpensePersistenceResult.ReviewPending ||
                            result is ExpensePersistenceResult.Enriched ||
                            result is ExpensePersistenceResult.Updated)
                    ) {
                        val identity = scannedItem.accountIdentity
                        val identityKey = AccountIdentityExtractor.generateGroupId(identity)
                        if (syncedIdentities.add(identityKey)) {
                            try {
                                synchronizer.synchronize(identity)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                // Account registry sync must not abort committed ledger rows.
                                SecureLogger.w(TAG, "session=${shortId(sessionId)} account_sync_deferred")
                            }
                        }
                    }
                }

                // Emit concise periodic progress diagnostics (never sensitive data).
                _state.value?.session?.let { snap ->
                    if (snap.processedCount == 1 || snap.processedCount % 10 == 0 || snap.unprocessedCount == 0) {
                        logState(snap, durationMs = clock() - startedAt)
                    }
                }
            }

            if (systemicErrorCategory != null) {
                return@withLock finalizePausedSession(sessionId, startedAt, systemicErrorCategory)
            }

            inMemoryCandidates.remove(sessionId)
            // DEF-161-01: Durably persist terminal state FIRST before canceling future recovery jobs.
            // Never invoke JobScheduler.cancel() from inside the executing recovery job itself;
            // HistoricalImportRecoveryJob finishes cleanly via jobFinished(params, needsReschedule=false).
            val finalized = finalizeSession(sessionId, startedAt, lastErrorCategory = null)
            if (!isRecovery && finalized?.isActive == false && importDao.getActiveSession() == null) {
                cancelRecovery()
            }
            return@withLock finalized
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                val isUserCancel = cancelRequestedSessions.remove(sessionId)
                val currentDb = importDao.getSession(sessionId)
                // Never overwrite an already-terminal session (e.g., if cancelled after durable finalize).
                if (currentDb != null && !currentDb.stateEnum.isTerminal) {
                    val targetState = if (isUserCancel) {
                        HistoricalImportState.CANCELLED
                    } else if (importDao.getUnprocessedItems(sessionId).isEmpty()) {
                        deriveTerminalState(currentDb.copy(unprocessedCount = 0))
                    } else {
                        HistoricalImportState.RECOVERING
                    }
                    val updated = importDao.recomputeSession(
                        sessionId = sessionId,
                        nowMillis = clock(),
                        explicitState = targetState,
                        cancellationReason = if (isUserCancel) "USER_CANCELLED" else if (targetState.isActive) "INTERRUPTED" else null
                    )
                    if (isUserCancel) {
                        inMemoryCandidates.remove(sessionId)
                        if (importDao.getActiveSession() == null) {
                            cancelRecovery()
                        }
                    } else if (targetState.isActive) {
                        scheduleRecovery()
                    }
                    updated?.let {
                        _state.value = HistoricalImportSnapshot(it)
                        logState(it, reason = if (isUserCancel) "USER_CANCELLED" else if (targetState.isActive) "INTERRUPTED" else "RECONCILED_ON_CANCEL", durationMs = clock() - startedAt)
                    }
                }
            }
            throw cancelled
        } finally {
            if (activeSessionId == sessionId) {
                activeSessionId = null
                activeJob = null
            }
        }
    }

    /**
     * Re-reads ONLY the exact approved SMS IDs within the session's original [startTimeMillis..endTimeMillis]
     * window and re-parses candidates without introducing newly arrived messages.
     */
    private fun recoverApprovedCandidates(
        session: HistoricalImportSession,
        unprocessed: List<HistoricalImportItem>
    ): Map<String, ScannedTransactionItem>? {
        val approvedSmsIds = unprocessed.mapTo(mutableSetOf()) { it.smsId }
        val rules = ignoreRulesProvider()
        val matched = LinkedHashMap<String, ScannedTransactionItem>()

        val readResult = smsReader.readSms(session.startTimeMillis, session.endTimeMillis) { smsRecord ->
            val event = smsRecord.toSourceEvent()
            if (event.sourceId !in approvedSmsIds) return@readSms true
            val captured = event.toCapturedNotificationInfo()
            val analysis = TransactionAnalysis.analyze(captured, TransactionAnalysis.Mode.SMS_PREVIEW, rules)
            if (analysis is TransactionAnalysis.Candidates) {
                for (validated in analysis.items) {
                    val key = validated.candidate.sourceNotificationKey
                    val identity = AccountIdentityExtractor.extractIdentity(validated, smsRecord.body, smsRecord.address)
                    matched[key] = ScannedTransactionItem(
                        candidate = validated,
                        sourceEvent = event,
                        plannedDecision = com.subhashrelangi.arctrackr.engine.pipeline.DedupDecision.NEW_TRANSACTION,
                        matchStrategy = com.subhashrelangi.arctrackr.engine.pipeline.MatchStrategy.NONE,
                        reason = "Recovered approved historical candidate",
                        accountIdentity = identity
                    )
                }
            }
            true
        }

        if (readResult is SmsReadResult.PermissionRequired || readResult is SmsReadResult.Failure) {
            return null
        }
        return matched
    }

    private suspend fun finalizePausedSession(
        sessionId: String,
        startedAt: Long,
        errorCategory: String
    ): HistoricalImportSnapshot? {
        val current = importDao.getSession(sessionId) ?: return null
        val targetState = if (current.insertedCount + current.updatedCount + current.enrichedCount +
            current.duplicateCount + current.pendingReviewCount + current.rejectedCount > 0
        ) {
            HistoricalImportState.PARTIAL
        } else {
            HistoricalImportState.FAILED
        }
        val finalized = importDao.recomputeSession(
            sessionId = sessionId,
            nowMillis = clock(),
            explicitState = targetState,
            lastErrorCategory = errorCategory
        )
        if (errorCategory == ERR_PERMISSION_REVOKED) {
            scheduleRecovery()
        }
        return finalized?.let {
            logState(it, reason = errorCategory, durationMs = clock() - startedAt)
            val snap = HistoricalImportSnapshot(it)
            val prev = ScanSummaryStore.getCached()
            ScanSummaryStore.save(
                context = null,
                summary = ScanTransparencySummary(
                    recordedAtMillis = clock(),
                    startTimeMillis = it.startTimeMillis,
                    endTimeMillis = it.endTimeMillis,
                    messagesScanned = prev?.messagesScanned?.takeIf { c -> c > 0 } ?: it.discoveryMessagesScanned,
                    financialMessages = prev?.financialMessages?.takeIf { c -> c > 0 } ?: it.discoveryFinancialMessages,
                    nonFinancialMessages = prev?.nonFinancialMessages ?: 0,
                    noiseMessages = prev?.noiseMessages ?: 0,
                    candidatesExtracted = prev?.candidatesExtracted?.takeIf { c -> c > 0 } ?: it.totalSelected,
                    candidatesSelected = it.totalSelected,
                    insertedCount = it.insertedCount,
                    updatedCount = it.updatedCount,
                    enrichedCount = it.enrichedCount,
                    duplicateCount = it.duplicateCount,
                    pendingReviewCount = it.pendingReviewCount,
                    rejectedCount = it.rejectedCount,
                    failedCount = it.failedCount,
                    unprocessedCount = it.unprocessedCount,
                    exclusionReasonCounts = prev?.exclusionReasonCounts.orEmpty()
                )
            )
            _state.value = snap
            snap
        }
    }

    private suspend fun finalizeSession(
        sessionId: String,
        startedAt: Long,
        lastErrorCategory: String?
    ): HistoricalImportSnapshot? {
        val current = importDao.getSession(sessionId) ?: return null
        val terminal = deriveTerminalState(current)
        val finalized = importDao.recomputeSession(
            sessionId = sessionId,
            nowMillis = clock(),
            explicitState = terminal,
            lastErrorCategory = lastErrorCategory
        )
        return finalized?.let {
            logState(it, reason = "RECONCILED_${it.isReconciled()}", durationMs = clock() - startedAt)
            val snap = HistoricalImportSnapshot(it)
            val prev = ScanSummaryStore.getCached()
            ScanSummaryStore.save(
                context = null,
                summary = ScanTransparencySummary(
                    recordedAtMillis = clock(),
                    startTimeMillis = it.startTimeMillis,
                    endTimeMillis = it.endTimeMillis,
                    messagesScanned = prev?.messagesScanned?.takeIf { c -> c > 0 } ?: it.discoveryMessagesScanned,
                    financialMessages = prev?.financialMessages?.takeIf { c -> c > 0 } ?: it.discoveryFinancialMessages,
                    nonFinancialMessages = prev?.nonFinancialMessages ?: 0,
                    noiseMessages = prev?.noiseMessages ?: 0,
                    candidatesExtracted = prev?.candidatesExtracted?.takeIf { c -> c > 0 } ?: it.totalSelected,
                    candidatesSelected = it.totalSelected,
                    insertedCount = it.insertedCount,
                    updatedCount = it.updatedCount,
                    enrichedCount = it.enrichedCount,
                    duplicateCount = it.duplicateCount,
                    pendingReviewCount = it.pendingReviewCount,
                    rejectedCount = it.rejectedCount,
                    failedCount = it.failedCount,
                    unprocessedCount = it.unprocessedCount,
                    exclusionReasonCounts = prev?.exclusionReasonCounts.orEmpty()
                )
            )
            _state.value = snap
            snap
        }
    }

    private fun deriveTerminalState(session: HistoricalImportSession): HistoricalImportState {
        return when {
            session.unprocessedCount == 0 && session.failedCount == 0 -> HistoricalImportState.COMPLETED
            session.failedCount == session.totalSelected && session.totalSelected > 0 -> HistoricalImportState.FAILED
            else -> HistoricalImportState.PARTIAL
        }
    }

    private fun mapPersistenceOutcome(
        result: ExpensePersistenceResult
    ): Triple<HistoricalImportItemOutcome, Int?, String?> = when (result) {
        is ExpensePersistenceResult.Inserted -> Triple(HistoricalImportItemOutcome.INSERTED, result.expense.id, null)
        is ExpensePersistenceResult.Updated -> Triple(HistoricalImportItemOutcome.UPDATED, result.updatedExpense.id, null)
        is ExpensePersistenceResult.Enriched -> Triple(HistoricalImportItemOutcome.ENRICHED, result.enrichedExpense.id, null)
        is ExpensePersistenceResult.SkippedDuplicate -> Triple(
            HistoricalImportItemOutcome.DUPLICATE,
            result.existingExpense.id.takeIf { it > 0 },
            null
        )
        is ExpensePersistenceResult.ReviewPending -> Triple(HistoricalImportItemOutcome.PENDING_REVIEW, result.expense.id, null)
        is ExpensePersistenceResult.Rejected -> Triple(HistoricalImportItemOutcome.REJECTED, null, ERR_VALIDATION_REJECTED)
        is ExpensePersistenceResult.IgnoredNonFinancial -> Triple(HistoricalImportItemOutcome.REJECTED, null, ERR_IGNORED_NON_FINANCIAL)
        is ExpensePersistenceResult.Error -> Triple(
            HistoricalImportItemOutcome.FAILED,
            null,
            if (isSystemicDbError(result.throwable)) ERR_SYSTEMIC_DB_ERROR else ERR_DB_ERROR
        )
    }

    private fun enrichCandidateWithAccount(item: ScannedTransactionItem): ValidatedTransactionCandidate {
        if (!item.accountIdentity.isPartiallyIdentified) return item.candidate
        val rawSuffix = item.accountIdentity.accountSuffix ?: item.accountIdentity.cardSuffix
        val safeSuffix = rawSuffix?.let { AccountIdentityExtractor.safeSuffix(it) }
        val instrumentType = when {
            item.accountIdentity.instrumentType != InstrumentType.UNKNOWN -> item.accountIdentity.instrumentType
            !item.accountIdentity.cardSuffix.isNullOrBlank() -> InstrumentType.CARD
            else -> InstrumentType.BANK_ACCOUNT
        }
        val accountId = when (instrumentType) {
            InstrumentType.WALLET -> item.accountIdentity.institutionId?.let { "${it}_wallet" } ?: "unknown_wallet"
            InstrumentType.CASH -> "cash_liquid"
            else -> if (safeSuffix != null) {
                KnownFinancialAccount.generateId(
                    item.accountIdentity.institutionId,
                    instrumentType,
                    safeSuffix
                )
            } else null
        }
        val enrichment = if (accountId != null) {
            AccountEnrichment(
                accountId = accountId,
                institutionId = item.accountIdentity.institutionId,
                institutionName = item.accountIdentity.institutionName,
                instrumentType = instrumentType
            )
        } else null
        val updatedCand = item.candidate.candidate.copy(
            bank = item.accountIdentity.institutionName ?: item.candidate.candidate.bank,
            accountSuffix = item.accountIdentity.accountSuffix ?: item.candidate.candidate.accountSuffix,
            cardSuffix = item.accountIdentity.cardSuffix ?: item.candidate.candidate.cardSuffix,
            accountEnrichment = enrichment
        )
        return item.candidate.copy(candidate = updatedCand)
    }

    private fun isSystemicDbError(t: Throwable): Boolean =
        t is SQLiteFullException ||
            t is SQLiteDiskIOException ||
            t is SQLiteDatabaseCorruptException ||
            t is SQLiteCantOpenDatabaseException ||
            t is SQLiteReadOnlyDatabaseException

    private fun shortId(sessionId: String): String = sessionId.take(6)

    private fun logState(
        session: HistoricalImportSession,
        reason: String? = null,
        durationMs: Long? = null
    ) {
        val parts = buildString {
            append("session=").append(shortId(session.sessionId))
            append(" state=").append(session.state)
            append(" processed=").append(session.processedCount)
            append(" total=").append(session.totalSelected)
            append(" ins=").append(session.insertedCount)
            append(" upd=").append(session.updatedCount)
            append(" enr=").append(session.enrichedCount)
            append(" dup=").append(session.duplicateCount)
            append(" rev=").append(session.pendingReviewCount)
            append(" rej=").append(session.rejectedCount)
            append(" fail=").append(session.failedCount)
            append(" unproc=").append(session.unprocessedCount)
            if (durationMs != null) append(" durationMs=").append(durationMs)
            if (reason != null) append(" reason=").append(reason)
        }
        try {
            SecureLogger.i(TAG, parts)
        } catch (_: Throwable) {
            // Diagnostics must never interrupt financial processing.
        }
    }

    companion object {
        const val TAG = "ArcTrackr:SmsImport"
        const val ORIGIN_ONBOARDING = "ONBOARDING"
        const val ORIGIN_SETTINGS = "SETTINGS"

        const val ERR_PERMISSION_REVOKED = "PERMISSION_REVOKED"
        const val ERR_PROVIDER_FAILURE = "PROVIDER_FAILURE"
        const val ERR_SOURCE_MESSAGE_DELETED = "SOURCE_MESSAGE_DELETED"
        const val ERR_VALIDATION_REJECTED = "VALIDATION_REJECTED"
        const val ERR_IGNORED_NON_FINANCIAL = "IGNORED_NON_FINANCIAL"
        const val ERR_MALFORMED_CANDIDATE = "MALFORMED_CANDIDATE"
        const val ERR_DB_ERROR = "DB_ERROR"
        const val ERR_SYSTEMIC_DB_ERROR = "SYSTEMIC_DB_ERROR"

        private const val MAX_CONSECUTIVE_DB_ERRORS = 3

        fun candidateKeyFor(item: ScannedTransactionItem): String {
            return item.candidate.candidate.sourceNotificationKey.ifBlank { item.sourceEvent.sourceId }
        }

        fun filterApprovedItems(
            scanResult: SmsScanResult.Success,
            selectedGroupIds: Set<String>?,
            selectedItemIds: Set<String>?
        ): List<ScannedTransactionItem> {
            return scanResult.scannedItems.filter { item ->
                val groupMatch = if (selectedGroupIds != null) {
                    val groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity)
                    selectedGroupIds.contains(groupId)
                } else true
                val itemMatch = if (selectedItemIds != null) {
                    selectedItemIds.contains(item.sourceEvent.sourceId) ||
                        selectedItemIds.contains(candidateKeyFor(item))
                } else true
                groupMatch && itemMatch
            }
        }
    }
}

/**
 * Process-lifetime singleton coordinator owning historical SMS imports independently of Compose / Activity lifecycles.
 */
object HistoricalImportCoordinator {
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var engineInstance: HistoricalImportEngine? = null

    fun getEngine(context: Context): HistoricalImportEngine {
        val app = context.applicationContext
        return engineInstance ?: synchronized(this) {
            engineInstance ?: createEngine(app).also { engineInstance = it }
        }
    }

    private fun createEngine(app: Context): HistoricalImportEngine {
        val db = AppDatabase.getDatabase(app)
        val accountRepo = KnownFinancialAccountRepository(db.knownFinancialAccountDao())
        val synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, db.expenseDao())
        return HistoricalImportEngine(
            expenseDao = db.expenseDao(),
            importDao = db.historicalImportDao(),
            smsReader = SmsReader.create(app),
            permissionChecker = { SmsPermissionHelper.isSmsPermissionGranted(app) },
            ignoreRulesProvider = {
                if (app.getSharedPreferences(MonitoringSettingsRepository.PREFS_NAME, Context.MODE_PRIVATE)
                        .getBoolean("ignore_rules_enabled", true)
                ) {
                    IgnoreRulesManager.getRules(app).filterNot { it.id.startsWith("sys_") }
                } else emptyList()
            },
            persistenceManager = TransactionPersistenceManager,
            synchronizer = synchronizer,
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(db) },
            scheduleRecovery = { HistoricalImportRecoveryJob.schedule(app) },
            cancelRecovery = { HistoricalImportRecoveryJob.cancel(app) },
            scope = processScope
        )
    }

    fun observeState(context: Context): StateFlow<HistoricalImportSnapshot?> = getEngine(context).state

    fun scheduleRecoveryIfNeeded(context: Context) {
        val app = context.applicationContext
        processScope.launch {
            try {
                val engine = getEngine(app)
                // Reconcile stale RECOVERING/IMPORTING sessions with zero unprocessed items first.
                engine.reconcileStaleActiveSession()
                val db = AppDatabase.getDatabase(app)
                val active = db.historicalImportDao().getActiveSession()
                if (active != null && SmsPermissionHelper.isSmsPermissionGranted(app)) {
                    HistoricalImportRecoveryJob.schedule(app)
                } else if (active == null) {
                    engine.refreshLatest()
                }
            } catch (_: Exception) {
                SecureLogger.w(HistoricalImportEngine.TAG, "recovery_check_deferred")
            }
        }
    }
}
