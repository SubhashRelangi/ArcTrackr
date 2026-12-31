package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AppDatabase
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Phase 1.6.2 — Real Android 15 SQLite verification for DEF-161-01 and DEF-161-02.
 * Uses strictly synthetic data and isolated temporary Room databases.
 */
@RunWith(AndroidJUnit4::class)
class Phase162RecoveryAndConcurrencyDeviceTest {

    private lateinit var context: Context
    private val openDbs = mutableListOf<AppDatabase>()
    private val dbFiles = mutableListOf<String>()
    private val rangeStart = istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0)
    private val rangeEnd = istMillis(2026, Calendar.DECEMBER, 30, 23, 59)

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        dbFiles.forEach { context.deleteDatabase(it) }
        dbFiles.clear()
    }

    private fun openTempDb(name: String): AppDatabase {
        dbFiles.add(name)
        context.deleteDatabase(name)
        return Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12
            )
            .build()
            .also { openDbs.add(it) }
    }

    private fun istMillis(y: Int, m: Int, d: Int, hh: Int, mm: Int): Long =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            set(y, m, d, hh, mm, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun build57Batch(): List<SmsRecord> {
        val list = ArrayList<SmsRecord>(57)
        var id = 3001L
        for (i in 0 until 13) {
            val day = 21 + (i % 7)
            val dateStr = String.format("%02d/10/2026 %02d:%02d", day, 9 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AD-IPPB",
                    body = "A/C X2959 Debit Rs.${100 + i}.00 for UPI to OctP162_$i on $dateStr Ref 62459179${1000 + i}. Avl Bal Rs.5000.00. -IPPB",
                    dateMillis = istMillis(2026, Calendar.OCTOBER, day, 9 + (i % 10), i)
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
                    body = "Rs.${200 + i}.00 debited from A/c XX4821 to NovP162_$i on $dateStr Ref 72459179${1000 + i}. Avl Bal Rs.8000.00",
                    dateMillis = istMillis(2026, Calendar.NOVEMBER, day, 10 + (i % 10), i)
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
                    body = "Acct XX1092 debited with Rs.${300 + i}.00 on $dateStr for DecP162_$i Ref 82459179${1000 + i}. Avl Bal Rs.12000.00",
                    dateMillis = istMillis(2026, Calendar.DECEMBER, day, 11 + (i % 10), i)
                )
            )
        }
        return list
    }

    private fun buildEngine(
        db: AppDatabase,
        reader: InMemorySmsReader,
        onSchedule: () -> Unit = {},
        onCancel: () -> Unit = {}
    ): HistoricalImportEngine {
        TransactionPersistenceManager.ensureInitialized(db)
        return HistoricalImportEngine(
            expenseDao = db.expenseDao(),
            importDao = db.historicalImportDao(),
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            synchronizer = HistoricalSmsAccountRegistrySynchronizer(
                KnownFinancialAccountRepository(db.knownFinancialAccountDao()),
                db.expenseDao()
            ),
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(db) },
            scheduleRecovery = onSchedule,
            cancelRecovery = onCancel,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }

    private fun countMonth(expenses: List<Expense>, month: Int): Int =
        expenses.count {
            Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
                timeInMillis = it.dateMillis
            }.get(Calendar.MONTH) == month
        }

    @Test
    fun def161_01_recoveryWith57AvailableSyntheticSms_insertsAll44RemainingAndCompletes() = runBlocking {
        val db = openTempDb("phase162_rec_57.db")
        val batch = build57Batch()
        val reader = InMemorySmsReader(hasPermission = true, records = batch)
        val mgr = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
        val scan = mgr.scan(rangeStart, rangeEnd) as SmsScanResult.Success
        assertEquals(57, scan.scannedItems.size)

        // Commit first 13 (October) before interruption.
        val first13 = scan.scannedItems.take(13)
        for (item in first13) {
            TransactionPersistenceManager.processValidatedCandidate(item.candidate, db.expenseDao())
        }
        val persistedByKey = db.expenseDao().getAllExpensesList().associateBy { it.notificationKey }
        val now = System.currentTimeMillis()
        val items = scan.scannedItems.mapIndexed { idx, item ->
            val key = HistoricalImportEngine.candidateKeyFor(item)
            val exp = if (idx < 13) persistedByKey[key] else null
            HistoricalImportItem(
                sessionId = "sess_p162_rec57",
                candidateKey = key,
                ordinal = idx,
                smsId = item.sourceEvent.sourceId,
                smsDateMillis = item.sourceEvent.eventTimestamp,
                groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                isReturn = false,
                outcome = if (exp != null) HistoricalImportItemOutcome.INSERTED.name else HistoricalImportItemOutcome.UNPROCESSED.name,
                expenseId = exp?.id,
                errorCategory = null,
                updatedAt = now
            )
        }
        db.historicalImportDao().createSessionWithItems(
            HistoricalImportSession(
                sessionId = "sess_p162_rec57",
                createdAt = now,
                updatedAt = now,
                startTimeMillis = rangeStart,
                endTimeMillis = rangeEnd,
                origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
                state = HistoricalImportState.RECOVERING.name,
                totalSelected = 57,
                insertedCount = 13,
                unprocessedCount = 44
            ),
            items
        )

        val cancelCalls = AtomicInteger(0)
        val recoveryEngine = buildEngine(db, reader, onCancel = { cancelCalls.incrementAndGet() })
        val snap = recoveryEngine.resumeSession("sess_p162_rec57", launchAsync = false)!!
        val allExpenses = db.expenseDao().getAllExpensesList()

        Log.i(
            "PHASE162_REC57",
            "state=${snap.state} sel=${snap.totalSelected} proc=${snap.processedCount} " +
                "ins=${snap.insertedCount} fail=${snap.failedCount} unproc=${snap.unprocessedCount} " +
                "expenses=${allExpenses.size} oct=${countMonth(allExpenses, Calendar.OCTOBER)} " +
                "nov=${countMonth(allExpenses, Calendar.NOVEMBER)} dec=${countMonth(allExpenses, Calendar.DECEMBER)} " +
                "cancelCalls=${cancelCalls.get()}"
        )

        assertEquals(HistoricalImportState.COMPLETED, snap.state)
        assertEquals(57, snap.totalSelected)
        assertEquals(57, snap.processedCount)
        assertEquals(57, snap.insertedCount)
        assertEquals(0, snap.failedCount)
        assertEquals(0, snap.unprocessedCount)
        assertEquals(57, allExpenses.size)
        assertEquals(13, countMonth(allExpenses, Calendar.OCTOBER))
        assertEquals(22, countMonth(allExpenses, Calendar.NOVEMBER))
        assertEquals(22, countMonth(allExpenses, Calendar.DECEMBER))
        assertEquals("Recovery run must not cancel its own job", 0, cancelCalls.get())
        assertTrue(snap.isReconciled)
        assertNull(db.historicalImportDao().getActiveSession())
    }

    @Test
    fun def161_01_staleRecoveringReconciliationAndCancelledPreservation_realSqlite() = runBlocking {
        val db = openTempDb("phase162_stale.db")
        val now = System.currentTimeMillis()
        val impDao = db.historicalImportDao()

        // 1. Stale RECOVERING with 0 unprocessed & 0 failures -> COMPLETED
        impDao.createSessionWithItems(
            HistoricalImportSession(
                sessionId = "stale_ok", createdAt = now, updatedAt = now,
                startTimeMillis = rangeStart, endTimeMillis = rangeEnd,
                origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
                state = HistoricalImportState.RECOVERING.name,
                totalSelected = 2, insertedCount = 2, unprocessedCount = 0
            ),
            listOf(
                HistoricalImportItem("stale_ok", "k1", 0, "1", now, "g", false, HistoricalImportItemOutcome.INSERTED.name, null, null, now),
                HistoricalImportItem("stale_ok", "k2", 1, "2", now, "g", false, HistoricalImportItemOutcome.INSERTED.name, null, null, now)
            )
        )
        val engine = buildEngine(db, InMemorySmsReader(true, emptyList()))
        val recOk = engine.reconcileStaleActiveSession()!!
        assertEquals(HistoricalImportState.COMPLETED, recOk.state)
        assertNull(impDao.getActiveSession())

        // 2. Stale RECOVERING with 0 unprocessed & 1 failure -> PARTIAL (not COMPLETED!)
        impDao.createSessionWithItems(
            HistoricalImportSession(
                sessionId = "stale_part", createdAt = now + 1, updatedAt = now + 1,
                startTimeMillis = rangeStart, endTimeMillis = rangeEnd,
                origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
                state = HistoricalImportState.RECOVERING.name,
                totalSelected = 2, insertedCount = 1, failedCount = 1, unprocessedCount = 0
            ),
            listOf(
                HistoricalImportItem("stale_part", "k3", 0, "3", now, "g", false, HistoricalImportItemOutcome.INSERTED.name, null, null, now),
                HistoricalImportItem("stale_part", "k4", 1, "4", now, "g", false, HistoricalImportItemOutcome.FAILED.name, null, "DB_ERROR", now)
            )
        )
        val recPart = engine.reconcileStaleActiveSession()!!
        assertEquals(HistoricalImportState.PARTIAL, recPart.state)
        assertEquals(1, recPart.failedCount)

        // 3. CANCELLED stays CANCELLED
        impDao.createSessionWithItems(
            HistoricalImportSession(
                sessionId = "stay_cancelled", createdAt = now + 2, updatedAt = now + 2,
                startTimeMillis = rangeStart, endTimeMillis = rangeEnd,
                origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
                state = HistoricalImportState.CANCELLED.name,
                totalSelected = 1, unprocessedCount = 1
            ),
            listOf(
                HistoricalImportItem("stay_cancelled", "k5", 0, "5", now, "g", false, HistoricalImportItemOutcome.UNPROCESSED.name, null, null, now)
            )
        )
        val resumed = engine.resumeSession("stay_cancelled", launchAsync = false)!!
        assertEquals(HistoricalImportState.CANCELLED, resumed.state)
    }

    @Test
    fun def161_01_foregroundCancelOrdering_realSqlite() = runBlocking {
        val db = openTempDb("phase162_fg_cancel_order.db")
        val batch = build57Batch().take(5)
        val reader = InMemorySmsReader(hasPermission = true, records = batch)
        val scan = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(rangeStart, rangeEnd) as SmsScanResult.Success
        val observedState = AtomicReference<HistoricalImportState?>(null)
        val cancelCalls = AtomicInteger(0)
        val engine = buildEngine(
            db,
            reader,
            onCancel = {
                cancelCalls.incrementAndGet()
                observedState.set(runBlocking { db.historicalImportDao().getLatestSession()?.stateEnum })
            }
        )
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)
        assertEquals(1, cancelCalls.get())
        assertEquals(HistoricalImportState.COMPLETED, observedState.get())
    }

    @Test
    fun def161_02_concurrentSyncAndMixedStartImport_createsExactlyOneSessionRow_realSqlite() = runBlocking {
        val db = openTempDb("phase162_conc_sqlite.db")
        val batch = build57Batch().take(15)
        val reader = InMemorySmsReader(hasPermission = true, records = batch)
        val scan = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(rangeStart, rangeEnd) as SmsScanResult.Success
        val engine = buildEngine(db, reader)

        // sync + sync
        val a = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val b = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val resA = a.await()
        val resB = b.await()
        val syncOutcomes = listOf(resA, resB)
        assertEquals("Expected 1 Started and 1 AlreadyRunning, got $syncOutcomes", 1, syncOutcomes.count { it is StartImportOutcome.Started })
        assertEquals(1, syncOutcomes.count { it is StartImportOutcome.AlreadyRunning })

        val sessionCount = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM historical_import_sessions").use {
            it.moveToFirst(); it.getInt(0)
        }
        Log.i("PHASE162_CONC", "syncOutcomes=${syncOutcomes.map { it::class.simpleName }} sessionRows=$sessionCount expenses=${db.expenseDao().getAllExpensesList().size}")
        assertEquals(1, sessionCount)
        assertEquals(15, db.expenseDao().getAllExpensesList().size)

        // Verify ownership released: mixed sync + async can start next session
        val c = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val d = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = true) }
        val mixedOutcomes = listOf(c.await(), d.await())
        engine.awaitIdle()
        assertEquals("Expected 1 Started and 1 AlreadyRunning for mixed race, got $mixedOutcomes", 1, mixedOutcomes.count { it is StartImportOutcome.Started })
        assertEquals(1, mixedOutcomes.count { it is StartImportOutcome.AlreadyRunning })
        assertEquals(15, db.expenseDao().getAllExpensesList().size)
    }

    @Test
    fun def161_01_cancelledMidRun_doesNotOverwriteIfAlreadyFinalized_andKeepsNonCancellableState() = runBlocking {
        val db = openTempDb("phase162_noncancellable.db")
        val batch = build57Batch().take(10)
        val reader = InMemorySmsReader(hasPermission = true, records = batch)
        val scan = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(rangeStart, rangeEnd) as SmsScanResult.Success
        val engine = buildEngine(db, reader)
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)

        // Calling cancelImport on COMPLETED must preserve COMPLETED.
        val cancelAfterDone = engine.cancelImport(started.sessionId)!!
        assertEquals(HistoricalImportState.COMPLETED, cancelAfterDone.state)
        assertEquals(HistoricalImportState.COMPLETED, db.historicalImportDao().getSession(started.sessionId)!!.stateEnum)
    }
}
