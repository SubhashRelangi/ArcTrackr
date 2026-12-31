package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportItem
import com.subhashrelangi.arctrackr.data.HistoricalImportItemOutcome
import com.subhashrelangi.arctrackr.data.HistoricalImportSession
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 1.6.2 regression tests for:
 * - DEF-161-01: Recovery job self-cancellation, durable finalization ordering, and stale RECOVERING reconciliation.
 * - DEF-161-02: Consistent single-session ownership across async+async, sync+sync, mixed sync+async,
 *   and foreground+recovery callers, with clean ownership release on failure/cancellation.
 */
class Phase162ImportFinalizationTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var reader: InMemorySmsReader
    private lateinit var clockValue: AtomicLong
    private lateinit var processScope: CoroutineScope

    private val rangeStart = istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0)
    private val rangeEnd = istMillis(2026, Calendar.DECEMBER, 30, 23, 59)

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        importDao = FakeHistoricalImportDao(expenseDao)
        accountDao = FakeKnownFinancialAccountDao()
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(
            KnownFinancialAccountRepository(accountDao),
            expenseDao
        )
        reader = InMemorySmsReader(hasPermission = true, records = emptyList())
        clockValue = AtomicLong(istMillis(2026, Calendar.DECEMBER, 30, 22, 10))
        processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private fun istMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            set(year, month, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun buildBatch(count: Int = 57): List<SmsRecord> {
        val list = mutableListOf<SmsRecord>()
        var id = 2001L
        val oct = minOf(13, count)
        for (i in 0 until oct) {
            val day = 21 + (i % 7)
            val dateStr = String.format("%02d/10/2026 %02d:%02d", day, 9 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AD-IPPB",
                    body = "A/C X2959 Debit Rs.${100 + i}.00 for UPI to OctShop$i on $dateStr Ref 62458179${1000 + i}. Avl Bal Rs.5000.00. -IPPB",
                    dateMillis = istMillis(2026, Calendar.OCTOBER, day, 9 + (i % 10), i)
                )
            )
        }
        val nov = minOf(22, (count - oct).coerceAtLeast(0))
        for (i in 0 until nov) {
            val day = 1 + (i % 28)
            val dateStr = String.format("%02d/11/2026 %02d:%02d", day, 10 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "VK-HDFCBK",
                    body = "Rs.${200 + i}.00 debited from A/c XX4821 to NovShop$i on $dateStr Ref 72458179${1000 + i}. Avl Bal Rs.8000.00",
                    dateMillis = istMillis(2026, Calendar.NOVEMBER, day, 10 + (i % 10), i)
                )
            )
        }
        val dec = (count - oct - nov).coerceAtLeast(0)
        for (i in 0 until dec) {
            val day = 1 + (i % 28)
            val dateStr = String.format("%02d/12/2026 %02d:%02d", day, 11 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AX-ICICIB",
                    body = "Acct XX1092 debited with Rs.${300 + i}.00 on $dateStr for DecShop$i Ref 82458179${1000 + i}. Avl Bal Rs.12000.00",
                    dateMillis = istMillis(2026, Calendar.DECEMBER, day, 11 + (i % 10), i)
                )
            )
        }
        return list
    }

    private suspend fun scanBatch(records: List<SmsRecord>): SmsScanResult.Success {
        reader.records = records
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager)
        val result = manager.scan(rangeStart, rangeEnd)
        assertTrue("Expected scan success, got $result", result is SmsScanResult.Success)
        return result as SmsScanResult.Success
    }

    private fun newEngine(
        dao: FakeExpenseDao = expenseDao,
        impDao: FakeHistoricalImportDao = importDao,
        smsReader: InMemorySmsReader = reader,
        onScheduleRecovery: () -> Unit = {},
        onCancelRecovery: () -> Unit = {}
    ): HistoricalImportEngine = HistoricalImportEngine(
        expenseDao = dao,
        importDao = impDao,
        smsReader = smsReader,
        permissionChecker = { true },
        persistenceManager = TransactionPersistenceManager,
        synchronizer = synchronizer,
        clock = { clockValue.get() },
        scheduleRecovery = onScheduleRecovery,
        cancelRecovery = onCancelRecovery,
        scope = processScope
    )

    private suspend fun seedSessionWithItems(
        sessionId: String,
        state: HistoricalImportState,
        items: List<HistoricalImportItem>
    ) {
        val session = HistoricalImportSession(
            sessionId = sessionId,
            createdAt = clockValue.get(),
            updatedAt = clockValue.get(),
            startTimeMillis = rangeStart,
            endTimeMillis = rangeEnd,
            origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
            state = state.name,
            totalSelected = items.size,
            insertedCount = items.count { it.outcome == HistoricalImportItemOutcome.INSERTED.name },
            rejectedCount = items.count { it.outcome == HistoricalImportItemOutcome.REJECTED.name },
            failedCount = items.count { it.outcome == HistoricalImportItemOutcome.FAILED.name },
            unprocessedCount = items.count { it.outcome == HistoricalImportItemOutcome.UNPROCESSED.name }
        )
        importDao.createSessionWithItems(session, items)
    }

    // -------------------------------------------------------------------------
    // DEF-161-01 tests
    // -------------------------------------------------------------------------

    @Test
    fun def161_01_recoveryRun_doesNotCallCancelRecovery_andPersistsCompleted() = runBlocking {
        val batch = buildBatch(57)
        val scan = scanBatch(batch)
        val cancelCalls = AtomicInteger(0)
        val scheduleCalls = AtomicInteger(0)

        // Seed 13 already inserted, 44 unprocessed in RECOVERING state (simulates post-reboot state).
        val first13 = scan.scannedItems.take(13)
        for (item in first13) {
            TransactionPersistenceManager.processValidatedCandidate(item.candidate, expenseDao)
        }
        val persistedByKey = expenseDao.getAllExpensesList().associateBy { it.notificationKey }
        val items = scan.scannedItems.mapIndexed { idx, item ->
            val key = HistoricalImportEngine.candidateKeyFor(item)
            val exp = if (idx < 13) persistedByKey[key] else null
            HistoricalImportItem(
                sessionId = "sess_rec_57",
                candidateKey = key,
                ordinal = idx,
                smsId = item.sourceEvent.sourceId,
                smsDateMillis = item.sourceEvent.eventTimestamp,
                groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                isReturn = false,
                outcome = if (exp != null) HistoricalImportItemOutcome.INSERTED.name else HistoricalImportItemOutcome.UNPROCESSED.name,
                expenseId = exp?.id,
                errorCategory = null,
                updatedAt = clockValue.get()
            )
        }
        seedSessionWithItems("sess_rec_57", HistoricalImportState.RECOVERING, items)

        val recoveryEngine = newEngine(
            onScheduleRecovery = { scheduleCalls.incrementAndGet() },
            onCancelRecovery = { cancelCalls.incrementAndGet() }
        )
        val result = recoveryEngine.resumeSession("sess_rec_57", launchAsync = false)
        assertNotNull(result)
        assertEquals(HistoricalImportState.COMPLETED, result!!.state)
        assertEquals(57, result.insertedCount)
        assertEquals(0, result.failedCount)
        assertEquals(0, result.unprocessedCount)
        assertEquals(57, expenseDao.getAllExpensesList().size)
        assertEquals("Recovery run must NOT cancel its own JobScheduler job", 0, cancelCalls.get())
        assertEquals(0, scheduleCalls.get())
        assertTrue(result.isReconciled)
    }

    @Test
    fun def161_01_foregroundRun_persistsCompletedBeforeCallingCancelRecovery() = runBlocking {
        val scan = scanBatch(buildBatch(10))
        val observedStateAtCancel = AtomicReference<HistoricalImportState?>(null)
        val cancelCalls = AtomicInteger(0)

        val engine = newEngine(
            onCancelRecovery = {
                cancelCalls.incrementAndGet()
                observedStateAtCancel.set(
                    runBlocking { importDao.getLatestSession()?.stateEnum }
                )
            }
        )

        val outcome = engine.startImport(scan, null, null, launchAsync = false)
        assertTrue(outcome is StartImportOutcome.Started)
        assertEquals(1, cancelCalls.get())
        assertEquals(
            "Terminal COMPLETED must already be durably persisted when cancelRecovery() fires",
            HistoricalImportState.COMPLETED,
            observedStateAtCancel.get()
        )
    }

    @Test
    fun def161_01_staleRecoveringSessionWithZeroUnprocessed_reconcilesToCompleted() = runBlocking {
        val items = (0 until 5).map { idx ->
            HistoricalImportItem(
                sessionId = "sess_stale_ok",
                candidateKey = "k_$idx",
                ordinal = idx,
                smsId = "$idx",
                smsDateMillis = clockValue.get(),
                groupId = "g",
                isReturn = false,
                outcome = HistoricalImportItemOutcome.INSERTED.name,
                expenseId = null,
                errorCategory = null,
                updatedAt = clockValue.get()
            )
        }
        seedSessionWithItems("sess_stale_ok", HistoricalImportState.RECOVERING, items)

        val engine = newEngine()
        val reconciled = engine.reconcileStaleActiveSession()
        assertNotNull(reconciled)
        assertEquals(HistoricalImportState.COMPLETED, reconciled!!.state)
        assertEquals(0, reconciled.unprocessedCount)
        assertEquals(5, reconciled.insertedCount)
        assertNull(importDao.getActiveSession())
    }

    @Test
    fun def161_01_staleRecoveringWithFailures_reconcilesToPartialOrFailed_notCompleted() = runBlocking {
        val partialItems = listOf(
            HistoricalImportItem("sess_stale_part", "k_0", 0, "0", clockValue.get(), "g", false, HistoricalImportItemOutcome.INSERTED.name, null, null, clockValue.get()),
            HistoricalImportItem("sess_stale_part", "k_1", 1, "1", clockValue.get(), "g", false, HistoricalImportItemOutcome.FAILED.name, null, "DB_ERROR", clockValue.get())
        )
        seedSessionWithItems("sess_stale_part", HistoricalImportState.RECOVERING, partialItems)
        val engine = newEngine()
        val partialRes = engine.reconcileStaleActiveSession()!!
        assertEquals(HistoricalImportState.PARTIAL, partialRes.state)
        assertEquals(1, partialRes.failedCount)

        importDao.deleteSession("sess_stale_part")

        val failedItems = listOf(
            HistoricalImportItem("sess_stale_fail", "k_0", 0, "0", clockValue.get(), "g", false, HistoricalImportItemOutcome.FAILED.name, null, "DB_ERROR", clockValue.get()),
            HistoricalImportItem("sess_stale_fail", "k_1", 1, "1", clockValue.get(), "g", false, HistoricalImportItemOutcome.FAILED.name, null, "DB_ERROR", clockValue.get())
        )
        seedSessionWithItems("sess_stale_fail", HistoricalImportState.RECOVERING, failedItems)
        val failedRes = engine.reconcileStaleActiveSession()!!
        assertEquals(HistoricalImportState.FAILED, failedRes.state)
        assertEquals(2, failedRes.failedCount)
    }

    @Test
    fun def161_01_explicitlyCancelledSession_remainsCancelledOnReconcileAndResume() = runBlocking {
        val items = listOf(
            HistoricalImportItem("sess_cancelled", "k_0", 0, "0", clockValue.get(), "g", false, HistoricalImportItemOutcome.UNPROCESSED.name, null, null, clockValue.get())
        )
        seedSessionWithItems("sess_cancelled", HistoricalImportState.CANCELLED, items)

        val engine = newEngine()
        assertNull(engine.reconcileStaleActiveSession())
        val resumed = engine.resumeSession("sess_cancelled", launchAsync = false)!!
        assertEquals(HistoricalImportState.CANCELLED, resumed.state)
        assertEquals(1, resumed.unprocessedCount)
        assertEquals(HistoricalImportState.CANCELLED, importDao.getSession("sess_cancelled")!!.stateEnum)
    }

    @Test
    fun def161_01_midRunCancellationException_persistsRecoveringUnderNonCancellable() = runBlocking {
        val scan = scanBatch(buildBatch(10))
        val scheduleCalls = AtomicInteger(0)
        val cancelDao = object : FakeExpenseDao() {
            private val count = AtomicInteger(0)
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (count.incrementAndGet() == 4) {
                    throw CancellationException("Simulated JobScheduler stop")
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val cImpDao = FakeHistoricalImportDao(cancelDao)
        val engine = newEngine(
            dao = cancelDao,
            impDao = cImpDao,
            onScheduleRecovery = { scheduleCalls.incrementAndGet() }
        )

        var threwCancel = false
        try {
            engine.startImport(scan, null, null, launchAsync = false)
        } catch (_: CancellationException) {
            threwCancel = true
        }
        assertTrue("CancellationException must propagate", threwCancel)
        val saved = cImpDao.getLatestSession()!!
        assertEquals(HistoricalImportState.RECOVERING, saved.stateEnum)
        assertEquals(3, saved.insertedCount)
        assertEquals(7, saved.unprocessedCount)
        assertEquals(1, scheduleCalls.get())
    }

    @Test
    fun def161_01_staleForegroundRun_doesNotCancelRecoveryWhenAnotherActiveSessionExists() = runBlocking {
        val scan = scanBatch(buildBatch(5))
        val cancelCalls = AtomicInteger(0)
        // Seed a separate active session that was already in RECOVERING.
        seedSessionWithItems(
            "sess_other_active",
            HistoricalImportState.RECOVERING,
            listOf(
                HistoricalImportItem("sess_other_active", "other_k", 0, "9999", clockValue.get(), "g", false, HistoricalImportItemOutcome.UNPROCESSED.name, null, null, clockValue.get())
            )
        )
        val engine = newEngine(onCancelRecovery = { cancelCalls.incrementAndGet() })
        val outcome = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, outcome.snapshot.state)
        assertEquals(
            "Must NOT cancel recovery while another active session exists",
            0,
            cancelCalls.get()
        )
    }

    // -------------------------------------------------------------------------
    // DEF-161-02 tests
    // -------------------------------------------------------------------------

    @Test
    fun def161_02_concurrentSyncSyncStartImport_createsOnlyOneSession() = runBlocking {
        val scan = scanBatch(buildBatch(10))
        val enteredFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val gatedDao = object : FakeExpenseDao() {
            private val count = AtomicInteger(0)
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (count.incrementAndGet() == 1) {
                    enteredFirst.complete(Unit)
                    releaseFirst.await()
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val gImpDao = FakeHistoricalImportDao(gatedDao)
        val engine = newEngine(dao = gatedDao, impDao = gImpDao)

        val firstJob = async(Dispatchers.IO) {
            engine.startImport(scan, null, null, launchAsync = false)
        }
        enteredFirst.await()
        val secondOutcome = engine.startImport(scan, null, null, launchAsync = false)
        assertTrue("Second concurrent sync call must return AlreadyRunning, got $secondOutcome", secondOutcome is StartImportOutcome.AlreadyRunning)

        releaseFirst.complete(Unit)
        val firstOutcome = firstJob.await()
        assertTrue(firstOutcome is StartImportOutcome.Started)
        assertEquals(
            (firstOutcome as StartImportOutcome.Started).sessionId,
            (secondOutcome as StartImportOutcome.AlreadyRunning).sessionId
        )
        assertEquals(10, gatedDao.getAllExpensesList().size)
    }

    @Test
    fun def161_02_concurrentSyncAndAsyncStartImport_createsOnlyOneSession() = runBlocking {
        val scan = scanBatch(buildBatch(10))
        val enteredFirst = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val gatedDao = object : FakeExpenseDao() {
            private val count = AtomicInteger(0)
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (count.incrementAndGet() == 1) {
                    enteredFirst.complete(Unit)
                    releaseFirst.await()
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val gImpDao = FakeHistoricalImportDao(gatedDao)
        val engine = newEngine(dao = gatedDao, impDao = gImpDao)

        val syncJob = async(Dispatchers.IO) {
            engine.startImport(scan, null, null, launchAsync = false)
        }
        enteredFirst.await()
        val asyncOutcome = engine.startImport(scan, null, null, launchAsync = true)
        assertTrue("Async call during sync import must return AlreadyRunning, got $asyncOutcome", asyncOutcome is StartImportOutcome.AlreadyRunning)

        releaseFirst.complete(Unit)
        val syncOutcome = syncJob.await()
        assertTrue(syncOutcome is StartImportOutcome.Started)
        assertEquals(10, gatedDao.getAllExpensesList().size)

        // Ownership must be released after completion so a new session can start.
        val nextOutcome = engine.startImport(scan, null, null, launchAsync = false)
        assertTrue("New session must be allowed after previous completed", nextOutcome is StartImportOutcome.Started)
    }

    @Test
    fun def161_02_foregroundAndRecoveryCannotDoubleProcessSameSession() = runBlocking {
        val scan = scanBatch(buildBatch(12))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val insertAttempts = AtomicInteger(0)
        val gatedDao = object : FakeExpenseDao() {
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (insertAttempts.incrementAndGet() == 1) {
                    entered.complete(Unit)
                    release.await()
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val gImpDao = FakeHistoricalImportDao(gatedDao)
        val items = scan.scannedItems.mapIndexed { idx, item ->
            HistoricalImportItem(
                sessionId = "sess_shared",
                candidateKey = HistoricalImportEngine.candidateKeyFor(item),
                ordinal = idx,
                smsId = item.sourceEvent.sourceId,
                smsDateMillis = item.sourceEvent.eventTimestamp,
                groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                isReturn = false,
                outcome = HistoricalImportItemOutcome.UNPROCESSED.name,
                expenseId = null,
                errorCategory = null,
                updatedAt = clockValue.get()
            )
        }
        gImpDao.createSessionWithItems(
            HistoricalImportSession(
                sessionId = "sess_shared",
                createdAt = clockValue.get(),
                updatedAt = clockValue.get(),
                startTimeMillis = rangeStart,
                endTimeMillis = rangeEnd,
                origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
                state = HistoricalImportState.RECOVERING.name,
                totalSelected = 12,
                unprocessedCount = 12
            ),
            items
        )

        val engine = newEngine(dao = gatedDao, impDao = gImpDao)
        val fgJob = async(Dispatchers.IO) {
            engine.resumeSession("sess_shared", launchAsync = false)
        }
        entered.await()
        // Recovery tries to resume the same session while foreground owns it.
        val recSnap = engine.resumeSession("sess_shared", launchAsync = false)
        assertNotNull(recSnap)
        assertEquals("sess_shared", recSnap!!.sessionId)
        assertTrue("Expected owner session still active", recSnap.isActive)

        release.complete(Unit)
        val fgSnap = fgJob.await()!!
        assertEquals(HistoricalImportState.COMPLETED, fgSnap.state)
        assertEquals(12, fgSnap.insertedCount)
        assertEquals(12, insertAttempts.get())
    }

    @Test
    fun def161_02_ownershipReleasedAfterCancellation_allowsSubsequentSession() = runBlocking {
        val scan = scanBatch(buildBatch(5))
        val cancelDao = object : FakeExpenseDao() {
            private val count = AtomicInteger(0)
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (count.incrementAndGet() == 1) {
                    throw CancellationException("abort")
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val cImpDao = FakeHistoricalImportDao(cancelDao)
        val engine = newEngine(dao = cancelDao, impDao = cImpDao)
        var threw = false
        try {
            engine.startImport(scan, null, null, launchAsync = false)
        } catch (_: CancellationException) {
            threw = true
        }
        assertTrue(threw)

        // Subsequent session on the same engine must NOT get stuck with AlreadyRunning.
        val healthyEngine = newEngine(dao = expenseDao, impDao = cImpDao)
        val next = healthyEngine.startImport(scan, null, null, launchAsync = false)
        assertTrue("Ownership must release after cancellation", next is StartImportOutcome.Started)
    }

    @Test
    fun def161_01_cancelImport_doesNotOverwriteAlreadyCompletedSession() = runBlocking {
        val scan = scanBatch(buildBatch(3))
        val engine = newEngine()
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)

        val cancelResult = engine.cancelImport(started.sessionId)
        assertNotNull(cancelResult)
        assertEquals(
            "cancelImport must not overwrite COMPLETED state",
            HistoricalImportState.COMPLETED,
            cancelResult!!.state
        )
    }
}
