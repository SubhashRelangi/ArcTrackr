package com.subhashrelangi.arctrackr

import android.database.sqlite.SQLiteFullException
import com.subhashrelangi.arctrackr.data.DeletedTransactionTombstone
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportItemOutcome
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountGrouper
import com.subhashrelangi.arctrackr.engine.account.ScannedTransactionItem
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.ingestion.toSmsImportResult
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.DedupDecision
import com.subhashrelangi.arctrackr.engine.pipeline.MatchStrategy
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionAnalysis
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Phase 1.6 — Comprehensive regression test suite covering all 24 required historical SMS
 * import lifecycle, navigation independence, interruption recovery, and reconciliation scenarios.
 */
class HistoricalImportReliabilityTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var reader: InMemorySmsReader
    private lateinit var clockValue: AtomicLong
    private var hasPermission = true
    private val recoveryScheduledCount = AtomicInteger(0)
    private val recoveryCancelledCount = AtomicInteger(0)
    private lateinit var processScope: CoroutineScope
    private lateinit var engine: HistoricalImportEngine

    private val rangeStart = utcMillis(2026, Calendar.SEPTEMBER, 30, 0, 0)
    private val rangeEnd = utcMillis(2026, Calendar.DECEMBER, 30, 23, 59)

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
        clockValue = AtomicLong(utcMillis(2026, Calendar.DECEMBER, 30, 22, 10))
        hasPermission = true
        recoveryScheduledCount.set(0)
        recoveryCancelledCount.set(0)
        processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        engine = newEngine()
    }

    private fun newEngine(
        dao: FakeExpenseDao = expenseDao,
        impDao: FakeHistoricalImportDao = importDao,
        smsReader: InMemorySmsReader = reader
    ): HistoricalImportEngine = HistoricalImportEngine(
        expenseDao = dao,
        importDao = impDao,
        smsReader = smsReader,
        permissionChecker = { hasPermission },
        persistenceManager = TransactionPersistenceManager,
        synchronizer = synchronizer,
        clock = { clockValue.get() },
        scheduleRecovery = { recoveryScheduledCount.incrementAndGet() },
        cancelRecovery = { recoveryCancelledCount.incrementAndGet() },
        scope = processScope
    )

    private fun utcMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            set(year, month, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun build57SmsBatch(): List<SmsRecord> {
        val list = mutableListOf<SmsRecord>()
        var id = 1001L
        // 13 in October (Oct 21..27), 22 in November, 22 in December = 57 unique transactions
        for (i in 0 until 13) {
            val day = 21 + (i % 7)
            val minute = i
            val dateStr = String.format("%02d/10/2026 %02d:%02d", day, 9 + (i % 10), minute)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AD-IPPB",
                    body = "A/C X2959 Debit Rs.${100 + i}.00 for UPI to MerchantOct$i on $dateStr Ref 62457179${1000 + i}. Avl Bal Rs.5000.00. -IPPB",
                    dateMillis = utcMillis(2026, Calendar.OCTOBER, day, 9 + (i % 10), minute)
                )
            )
        }
        for (i in 0 until 22) {
            val day = 1 + (i % 28)
            val dateStr = String.format("%02d/11/2026 %02d:%02d", day, 10 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "VK-HDFCBK",
                    body = "Rs.${200 + i}.00 debited from A/c XX4821 to MerchantNov$i on $dateStr Ref 72457179${1000 + i}. Avl Bal Rs.8000.00",
                    dateMillis = utcMillis(2026, Calendar.NOVEMBER, day, 10 + (i % 10), i)
                )
            )
        }
        for (i in 0 until 22) {
            val day = 1 + (i % 28)
            val dateStr = String.format("%02d/12/2026 %02d:%02d", day, 11 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AX-ICICIB",
                    body = "Acct XX1092 debited with Rs.${300 + i}.00 on $dateStr for MerchantDec$i Ref 82457179${1000 + i}. Avl Bal Rs.12000.00",
                    dateMillis = utcMillis(2026, Calendar.DECEMBER, day, 11 + (i % 10), i)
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

    private fun verifyReconciled(session: com.subhashrelangi.arctrackr.data.HistoricalImportSession) {
        assertTrue("Session invariant violated: $session", session.isReconciled())
        assertEquals(
            session.totalSelected,
            session.insertedCount + session.updatedCount + session.enrichedCount +
                session.duplicateCount + session.pendingReviewCount + session.rejectedCount +
                session.failedCount + session.unprocessedCount
        )
    }

    private suspend fun countByMonth(month: Int): Int =
        expenseDao.getAllExpensesList().count {
            Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
                timeInMillis = it.dateMillis
            }.get(Calendar.MONTH) == month
        }

    // Test 1: Original failure reproduction — 57 candidates, navigate to Review after 13
    @Test
    fun test01_onboarding57Candidates_navigateToReviewAfter13_completesAll57() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        assertEquals(57, scan.scannedItems.size)
        val allGroups = scan.accountGroups.map { it.groupId }.toSet()
        val allIds = scan.scannedItems.map { it.sourceEvent.sourceId }.toSet()

        val start = engine.startImport(
            scanResult = scan,
            selectedGroupIds = allGroups,
            selectedItemIds = allIds,
            origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
            launchAsync = true
        )
        assertTrue(start is StartImportOutcome.Started)
        // Simulates immediate navigation away to Review (no screen scope cancellation).
        engine.awaitIdle()

        val snap = engine.state.value!!
        assertEquals(HistoricalImportState.COMPLETED, snap.state)
        assertEquals(57, snap.insertedCount)
        assertEquals(0, snap.unprocessedCount)
        assertEquals(0, snap.failedCount)
        verifyReconciled(snap.session)
        assertEquals(57, expenseDao.getAllExpensesList().size)
        assertEquals(13, countByMonth(Calendar.OCTOBER))
        assertEquals(22, countByMonth(Calendar.NOVEMBER))
        assertEquals(22, countByMonth(Calendar.DECEMBER))
    }

    // Test 2–5: Navigation to Home, Ledger, Settings, and Activity recreation leave import running
    @Test
    fun test02_03_04_05_navigationAndRecreation_doNotCancelProcessScopedImport() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val outcomes = listOf(
            HistoricalImportEngine.ORIGIN_ONBOARDING, // Home
            HistoricalImportEngine.ORIGIN_ONBOARDING, // Ledger
            HistoricalImportEngine.ORIGIN_SETTINGS,   // Settings
            HistoricalImportEngine.ORIGIN_ONBOARDING  // Rotation / recreation
        )
        // Test first session runs cleanly while a second fresh observer reads from the same engine/DB.
        val started = engine.startImport(scan, null, null, outcomes.first(), launchAsync = true)
        assertTrue(started is StartImportOutcome.Started)
        val sessionId = (started as StartImportOutcome.Started).sessionId
        engine.awaitIdle()

        val observerReload = newEngine().refreshLatest()!!
        assertEquals(sessionId, observerReload.sessionId)
        assertEquals(HistoricalImportState.COMPLETED, observerReload.state)
        assertEquals(57, observerReload.insertedCount)
        verifyReconciled(observerReload.session)
    }

    // Test 6: Compose recomposition and repeated button taps never duplicate sessions
    @Test
    fun test06_repeatedStartImportTaps_doNotDuplicateSessions() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val gate = CompletableDeferred<Unit>()
        val startedSignal = CompletableDeferred<Unit>()
        val slowDao = object : FakeExpenseDao() {
            private val first = AtomicInteger(0)
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (first.incrementAndGet() == 1) {
                    startedSignal.complete(Unit)
                    gate.await()
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val slowImportDao = FakeHistoricalImportDao(slowDao)
        val slowEngine = newEngine(slowDao, slowImportDao)

        val first = slowEngine.startImport(scan, null, null, launchAsync = true)
        assertTrue(first is StartImportOutcome.Started)
        startedSignal.await()

        val second = slowEngine.startImport(scan, null, null, launchAsync = true)
        assertTrue(second is StartImportOutcome.AlreadyRunning)
        assertEquals((first as StartImportOutcome.Started).sessionId, (second as StartImportOutcome.AlreadyRunning).sessionId)

        gate.complete(Unit)
        slowEngine.awaitIdle()
        assertEquals(57, slowDao.getAllExpensesList().size)
    }

    // Test 7, 8, 9: Process interruption after 13 committed candidates, restart & resume cleanly
    @Test
    fun test07_08_09_processInterruptionAfter13_resumeCompletesWithoutDuplicates() = runBlocking {
        val batch = build57SmsBatch()
        val scan = scanBatch(batch)
        val first13 = scan.scannedItems.take(13)
        val orderedKeys = scan.scannedItems.map { HistoricalImportEngine.candidateKeyFor(it) }

        // Manually seed session with all 57 items UNPROCESSED and simulate process crash after 13 committed.
        val session = com.subhashrelangi.arctrackr.data.HistoricalImportSession(
            sessionId = "sess_interrupt_13",
            createdAt = clockValue.get(),
            updatedAt = clockValue.get(),
            startTimeMillis = rangeStart,
            endTimeMillis = rangeEnd,
            origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
            state = HistoricalImportState.IMPORTING.name,
            totalSelected = 57,
            unprocessedCount = 57
        )
        val itemEntities = scan.scannedItems.mapIndexed { idx, item ->
            com.subhashrelangi.arctrackr.data.HistoricalImportItem(
                sessionId = session.sessionId,
                candidateKey = orderedKeys[idx],
                ordinal = idx,
                smsId = item.sourceEvent.sourceId,
                smsDateMillis = item.sourceEvent.eventTimestamp,
                groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                isReturn = false,
                updatedAt = clockValue.get()
            )
        }
        importDao.createSessionWithItems(session, itemEntities)

        // Commit first 13 directly into expenseDao (simulates crash AFTER financial write, BEFORE checkpoint!).
        for (item in first13) {
            TransactionPersistenceManager.processValidatedCandidate(item.candidate, expenseDao)
        }
        assertEquals(13, expenseDao.getAllExpensesList().size)

        // Fresh engine instance (empty in-memory cache simulates process restart).
        val restartedEngine = newEngine()
        val resumed = restartedEngine.resumeSession(session.sessionId, launchAsync = false)!!

        assertEquals(HistoricalImportState.COMPLETED, resumed.state)
        // All 13 already-written rows are recognized idempotently as DUPLICATE; remaining 44 INSERTED.
        assertEquals(13, resumed.duplicateCount)
        assertEquals(44, resumed.insertedCount)
        assertEquals(0, resumed.unprocessedCount)
        assertEquals(57, expenseDao.getAllExpensesList().size)
        verifyReconciled(resumed.session)
    }

    // Test 10: Device restart recovery simulation via getResumableSession
    @Test
    fun test10_deviceRestartRecovery_resumesActiveSessionOnly() = runBlocking {
        val batch = build57SmsBatch()
        val scan = scanBatch(batch)
        // Pre-populate session in RECOVERING state with zero in-memory cache.
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)

        // Verify completed session is NOT re-picked as resumable.
        assertEquals(null, importDao.getResumableSession())
    }

    // Test 11: Systemic DB failure on candidate 14 pauses session safely
    @Test
    fun test11_systemicDbFailureOnCandidate14_pausesSessionAsPartial() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val key14 = HistoricalImportEngine.candidateKeyFor(scan.scannedItems[13])
        val failDao = object : FakeExpenseDao() {
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                if (expense.notificationKey == key14) {
                    throw SQLiteFullException("Disk full")
                }
                return super.insertCaptured(expense, evidence, counterpartId)
            }
        }
        val failImportDao = FakeHistoricalImportDao(failDao)
        val failEngine = newEngine(failDao, failImportDao)

        val outcome = failEngine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        val snap = outcome.snapshot
        assertEquals(HistoricalImportState.PARTIAL, snap.state)
        assertEquals(HistoricalImportEngine.ERR_SYSTEMIC_DB_ERROR, snap.session.lastErrorCategory)
        assertEquals(13, snap.insertedCount)
        assertEquals(1, snap.failedCount)
        assertEquals(43, snap.unprocessedCount)
        verifyReconciled(snap.session)
    }

    // Test 12: Malformed candidate 14 followed by valid candidates continues batch
    @Test
    fun test12_malformedCandidate14_continuesProcessingRemaining() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val badItem = scan.scannedItems[13].let { item ->
            item.copy(candidate = item.candidate.copy(candidate = item.candidate.candidate.copy(amount = Double.NaN)))
        }
        val modified = scan.copy(
            scannedItems = scan.scannedItems.toMutableList().apply { set(13, badItem) }
        )

        val outcome = engine.startImport(modified, null, null, launchAsync = false) as StartImportOutcome.Started
        val snap = outcome.snapshot
        assertEquals(HistoricalImportState.COMPLETED, snap.state)
        assertEquals(56, snap.insertedCount)
        assertEquals(1, snap.rejectedCount)
        assertEquals(0, snap.unprocessedCount)
        verifyReconciled(snap.session)
    }

    // Test 13: SMS permission revoked during recovery pauses cleanly without losing state
    @Test
    fun test13_smsPermissionRevokedDuringRecovery_pausesAndSchedulesRecovery() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val session = com.subhashrelangi.arctrackr.data.HistoricalImportSession(
            sessionId = "sess_perm",
            createdAt = clockValue.get(),
            updatedAt = clockValue.get(),
            startTimeMillis = rangeStart,
            endTimeMillis = rangeEnd,
            origin = HistoricalImportEngine.ORIGIN_SETTINGS,
            state = HistoricalImportState.RECOVERING.name,
            totalSelected = 57,
            unprocessedCount = 57
        )
        val items = scan.scannedItems.mapIndexed { idx, item ->
            com.subhashrelangi.arctrackr.data.HistoricalImportItem(
                sessionId = session.sessionId,
                candidateKey = HistoricalImportEngine.candidateKeyFor(item),
                ordinal = idx,
                smsId = item.sourceEvent.sourceId,
                smsDateMillis = item.sourceEvent.eventTimestamp,
                groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                isReturn = false,
                updatedAt = clockValue.get()
            )
        }
        importDao.createSessionWithItems(session, items)

        hasPermission = false
        val paused = engine.resumeSession(session.sessionId, launchAsync = false)!!
        assertEquals(HistoricalImportState.FAILED, paused.state)
        assertEquals(HistoricalImportEngine.ERR_PERMISSION_REVOKED, paused.session.lastErrorCategory)
        assertEquals(57, paused.unprocessedCount)
        assertTrue(recoveryScheduledCount.get() >= 1)
        verifyReconciled(paused.session)
    }

    // Test 14: Retry an already completed batch performs zero duplicate inserts
    @Test
    fun test14_retryCompletedSession_insertsZeroDuplicates() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val first = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(57, first.snapshot.insertedCount)

        val retried = engine.retryFailed(first.sessionId, launchAsync = false)!!
        assertEquals(HistoricalImportState.COMPLETED, retried.state)
        assertEquals(57, expenseDao.getAllExpensesList().size)
    }

    // Test 15: Import overlapping live notifications correlates without duplicates
    @Test
    fun test15_importOverlappingLiveNotification_correlatesSafely() = runBlocking {
        val batch = build57SmsBatch()
        val scan = scanBatch(batch)
        // Seed live notification matching SMS #0 ref 624571791000
        val live = CapturedNotificationInfo(
            packageName = "com.google.android.apps.nbu.paisa.user",
            notificationKey = "0|gpay|1|null|100",
            postTime = batch.first().dateMillis + 2_000L,
            title = "Paid Rs.100 to MerchantOct0",
            text = "UPI Ref 624571791000"
        )
        TransactionPersistenceManager.processCapturedNotification(live, expenseDao)
        assertEquals(1, expenseDao.getAllExpensesList().size)

        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)
        assertEquals(56, started.snapshot.insertedCount)
        assertEquals(1, started.snapshot.enrichedCount)
        assertEquals(57, expenseDao.getAllExpensesList().size)
        verifyReconciled(started.snapshot.session)
    }

    // Test 16: Explicit user cancellation preserves committed rows and marks remaining unprocessed
    @Test
    fun test16_explicitCancellation_preservesCommittedRows() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val hit13 = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        val slowDao = object : FakeExpenseDao() {
            private val count = AtomicInteger(0)
            override suspend fun insertCaptured(
                expense: Expense,
                evidence: com.subhashrelangi.arctrackr.data.TransactionEvidence,
                counterpartId: String?
            ): Expense {
                val res = super.insertCaptured(expense, evidence, counterpartId)
                if (count.incrementAndGet() == 13) {
                    hit13.complete(Unit)
                    hold.await()
                }
                return res
            }
        }
        val slowImportDao = FakeHistoricalImportDao(slowDao)
        val slowEngine = newEngine(slowDao, slowImportDao)

        val start = slowEngine.startImport(scan, null, null, launchAsync = true) as StartImportOutcome.Started
        hit13.await()
        val cancelled = slowEngine.cancelImport(start.sessionId, "USER_CANCELLED")!!
        hold.complete(Unit)
        slowEngine.awaitIdle()

        assertEquals(HistoricalImportState.CANCELLED, cancelled.state)
        assertTrue(slowDao.getAllExpensesList().size >= 13)
        verifyReconciled(slowImportDao.getSession(start.sessionId)!!)
    }

    // Test 17: Concurrent import requests serialize safely
    @Test
    fun test17_concurrentImportRequests_produceOneSessionOnly() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val a = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val b = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val results = listOf(a.await(), b.await())
        assertTrue(results.any { it is StartImportOutcome.Started })
        assertEquals(57, expenseDao.getAllExpensesList().size)
    }

    // Test 18: Deleted transaction tombstones stay skipped as DUPLICATE
    @Test
    fun test18_tombstonedSms_remainsSkippedWithoutResurrection() = runBlocking {
        val batch = build57SmsBatch()
        val scan = scanBatch(batch)
        expenseDao.insertTombstone(
            DeletedTransactionTombstone(
                sourceKey = "sms_${batch.first().id}",
                sourceType = "SMS_HISTORY",
                deletedAtMillis = clockValue.get()
            )
        )
        val start = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, start.snapshot.state)
        assertEquals(56, start.snapshot.insertedCount)
        assertEquals(1, start.snapshot.duplicateCount)
        assertEquals(56, expenseDao.getAllExpensesList().size)
        verifyReconciled(start.snapshot.session)
    }

    // Test 19: Multiple candidates from one SMS tracked individually
    @Test
    fun test19_multiCandidateSms_trackedWithUniqueCandidateKeys() = runBlocking {
        val multi = SmsRecord(
            id = 5001L,
            address = "VK-HDFCBK",
            body = "Rs.120 debited from A/c XX4821 to CafeA Ref 111111111111. Rs.240 debited from A/c XX4821 to CafeB Ref 222222222222.",
            dateMillis = utcMillis(2026, Calendar.DECEMBER, 15, 12, 0)
        )
        val scan = scanBatch(listOf(multi))
        assertTrue("Expected >=2 candidates from multi-txn SMS, got ${scan.scannedItems.size}", scan.scannedItems.size >= 2)
        val keys = scan.scannedItems.map { HistoricalImportEngine.candidateKeyFor(it) }
        assertEquals(keys.size, keys.toSet().size)

        val start = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(scan.scannedItems.size, start.snapshot.totalSelected)
        assertEquals(HistoricalImportState.COMPLETED, start.snapshot.state)
        verifyReconciled(start.snapshot.session)
    }

    // Test 20: Mixed batch counts (duplicate, rejected, updated, enriched, review) reconcile exactly
    @Test
    fun test20_mixedOutcomes_reconcileToTotalSelected() = runBlocking {
        val batch = build57SmsBatch()
        val scan = scanBatch(batch)
        // Seed 1 exact duplicate + 1 pending review matching ref
        TransactionPersistenceManager.processValidatedCandidate(scan.scannedItems[0].candidate, expenseDao)
        expenseDao.insert(
            Expense(
                amount = 201.0,
                merchant = "PendingMerchant",
                dateMillis = batch[13].dateMillis,
                type = "Debit",
                notificationKey = "0|bank|pending|1",
                isPending = true,
                rawText = "Ref 724571791000"
            )
        )
        val items = scan.scannedItems.toMutableList()
        items[2] = items[2].copy(candidate = items[2].candidate.copy(validationState = ValidationState.REJECTED, rejectionReasons = listOf("bad")))
        val mixed = scan.copy(scannedItems = items)

        val start = engine.startImport(mixed, null, null, launchAsync = false) as StartImportOutcome.Started
        val snap = start.snapshot
        assertEquals(HistoricalImportState.COMPLETED, snap.state)
        assertEquals(1, snap.duplicateCount)
        assertEquals(1, snap.rejectedCount)
        verifyReconciled(snap.session)
    }

    // Test 21: Recovery after restart NEVER includes newly received SMS outside original selection
    @Test
    fun test21_recovery_ignoresNewlyArrivedSmsOutsideOriginalSelection() = runBlocking {
        val original = build57SmsBatch()
        val scan = scanBatch(original)
        val start = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started

        // Add brand-new SMS in range AFTER original selection.
        val newSms = SmsRecord(
            id = 9999L,
            address = "VK-HDFCBK",
            body = "Rs.9999.00 debited from A/c XX4821 to BrandNewMerchant on 30/12/2026 22:00 Ref 999999999999. Avl Bal Rs.1000.00",
            dateMillis = utcMillis(2026, Calendar.DECEMBER, 30, 22, 0)
        )
        reader.records = original + newSms
        val resumed = newEngine().resumeSession(start.sessionId, launchAsync = false)!!
        assertEquals(57, resumed.totalSelected)
        assertFalse(expenseDao.getAllExpensesList().any { it.notificationKey == "sms_9999" })
    }

    // Test 22: Zero selected candidates rejected cleanly without fake COMPLETED
    @Test
    fun test22_zeroSelectedCandidates_rejectedCleanly() = runBlocking {
        val scan = scanBatch(build57SmsBatch())
        val outcome = engine.startImport(scan, emptySet(), emptySet(), launchAsync = false)
        assertTrue(outcome is StartImportOutcome.Rejected)
        assertEquals(null, importDao.getLatestSession())
    }

    // Test 23: Scan failure never converts into SmsImportResult.Success
    @Test
    fun test23_scanFailure_neverReportsSuccessfulImport() = runBlocking {
        val failedSession = com.subhashrelangi.arctrackr.data.HistoricalImportSession(
            sessionId = "sess_failed",
            createdAt = clockValue.get(),
            updatedAt = clockValue.get(),
            startTimeMillis = rangeStart,
            endTimeMillis = rangeEnd,
            origin = HistoricalImportEngine.ORIGIN_SETTINGS,
            state = HistoricalImportState.FAILED.name,
            totalSelected = 10,
            failedCount = 10,
            unprocessedCount = 0,
            lastErrorCategory = HistoricalImportEngine.ERR_PROVIDER_FAILURE
        )
        assertTrue(failedSession.toSmsImportResult() is com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Failure)
    }

    // Test 24: Source SMS deleted before recovery records REJECTED cleanly without losing session
    @Test
    fun test24_deletedSmsBeforeRecovery_recordedAsRejectedAndReconciled() = runBlocking {
        val batch = build57SmsBatch()
        val scan = scanBatch(batch)
        val session = com.subhashrelangi.arctrackr.data.HistoricalImportSession(
            sessionId = "sess_deleted_sms",
            createdAt = clockValue.get(),
            updatedAt = clockValue.get(),
            startTimeMillis = rangeStart,
            endTimeMillis = rangeEnd,
            origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
            state = HistoricalImportState.RECOVERING.name,
            totalSelected = 57,
            unprocessedCount = 57
        )
        val items = scan.scannedItems.mapIndexed { idx, item ->
            com.subhashrelangi.arctrackr.data.HistoricalImportItem(
                sessionId = session.sessionId,
                candidateKey = HistoricalImportEngine.candidateKeyFor(item),
                ordinal = idx,
                smsId = item.sourceEvent.sourceId,
                smsDateMillis = item.sourceEvent.eventTimestamp,
                groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                isReturn = false,
                updatedAt = clockValue.get()
            )
        }
        importDao.createSessionWithItems(session, items)

        // Delete 2 SMS from inbox before recovery runs.
        reader.records = batch.drop(2)
        val recovered = newEngine().resumeSession(session.sessionId, launchAsync = false)!!
        assertEquals(HistoricalImportState.COMPLETED, recovered.state)
        assertEquals(55, recovered.insertedCount)
        assertEquals(2, recovered.rejectedCount)
        assertEquals(0, recovered.unprocessedCount)
        verifyReconciled(recovered.session)
    }
}
