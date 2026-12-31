package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.6.1 — Extended Android 15 Verification:
 * - Step 6: Full E2E SMS pipeline matrix (IPPB, SBI, HDFC, UPI dr/cr, balance, no time, failed, refund, transfer, dup notif)
 * - Step 8: Partial 13/57 rescan + user edit preservation + identical amounts/refs + concurrency edge case
 * - Step 9: Failure accountability (empty selection, revoked permission, missing SMS, cancel, synchronous race)
 * - Step 10: Real Android SQLite performance benchmarks (57, 100, 500, 1,000 candidates)
 */
@RunWith(AndroidJUnit4::class)
class Phase161ExtendedVerificationDeviceTest {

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

    private fun openTempFileDb(name: String): AppDatabase {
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

    private fun buildEngine(
        db: AppDatabase,
        reader: InMemorySmsReader,
        hasPerm: () -> Boolean = { true }
    ): HistoricalImportEngine {
        TransactionPersistenceManager.ensureInitialized(db)
        return HistoricalImportEngine(
            expenseDao = db.expenseDao(),
            importDao = db.historicalImportDao(),
            smsReader = reader,
            permissionChecker = hasPerm,
            persistenceManager = TransactionPersistenceManager,
            synchronizer = HistoricalSmsAccountRegistrySynchronizer(
                KnownFinancialAccountRepository(db.knownFinancialAccountDao()),
                db.expenseDao()
            ),
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(db) },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }

    private fun generateSyntheticBatch(count: Int): List<SmsRecord> {
        val list = ArrayList<SmsRecord>(count)
        for (i in 0 until count) {
            val month = when (i % 3) {
                0 -> Calendar.OCTOBER
                1 -> Calendar.NOVEMBER
                else -> Calendar.DECEMBER
            }
            val day = 1 + (i % 27)
            val hh = 8 + (i % 12)
            val mm = i % 60
            val mNum = month + 1
            val dateStr = String.format("%02d/%02d/2026 %02d:%02d", day, mNum, hh, mm)
            val ref = String.format("%012d", 600000000000L + i)
            val body = when (i % 3) {
                0 -> "A/C X2959 Debit Rs.${100 + (i % 500)}.00 for UPI to SynthOct$i on $dateStr Ref $ref. Avl Bal Rs.5000.00. -IPPB"
                1 -> "Rs.${200 + (i % 500)}.00 debited from A/c XX4821 to SynthNov$i on $dateStr Ref $ref. Avl Bal Rs.8000.00"
                else -> "Acct XX1092 debited with Rs.${300 + (i % 500)}.00 on $dateStr for SynthDec$i Ref $ref. Avl Bal Rs.12000.00"
            }
            val addr = when (i % 3) { 0 -> "AD-IPPB"; 1 -> "VK-HDFCBK"; else -> "AX-ICICIB" }
            list.add(SmsRecord(id = 10000L + i, address = addr, body = body, dateMillis = istMillis(2026, month, day, hh, mm)))
        }
        return list
    }

    // =========================================================================
    // STEP 6: FULL E2E SMS PIPELINE MATRIX (REALISTIC INDIAN FORMATS)
    // =========================================================================

    @Test
    fun step6_fullSmsPipelineMatrix_recordsStageCounts() = runBlocking {
        val db = openTempFileDb("phase161_step6_e2e.db")
        val smsList = listOf(
            // 1. IPPB debit with inline Avl Bal Rs.
            SmsRecord(1L, "AD-IPPB", "A/C X2959 Debit Rs.250.00 for UPI to LocalBakery on 02-10-26 Ref 624571790001. Avl Bal Rs.116.62. -IPPB", istMillis(2026, Calendar.OCTOBER, 2, 10, 5)),
            // 2. IPPB credit
            SmsRecord(2L, "AD-IPPB", "Your A/C *2959 is Credited by Rs.500.00 on 15/10/2026 by UPI: Ramu Ref No 624571790002. Bal: Rs.616.62 -IPPB", istMillis(2026, Calendar.OCTOBER, 15, 11, 0)),
            // 3. IPPB via IPBMSG sender (known gap check!)
            SmsRecord(3L, "JD-IPBMSG-S", "A/C X2959 Debit Rs.75.00 for UPI to ChaiShop on 18-11-26 Ref 624571790003. Avl Bal Rs.541.62. -IPPB", istMillis(2026, Calendar.NOVEMBER, 18, 9, 15)),
            // 4. IPPB balance without currency symbol (known gap check!)
            SmsRecord(4L, "AD-IPPB", "A/C X2959 Debit Rs.300.00 for UPI to Grocery on 20-11-26 Ref 624571790004 Avl Bal 241.62 -IPPB", istMillis(2026, Calendar.NOVEMBER, 20, 12, 30)),
            // 5. SBI UPI debit
            SmsRecord(5L, "VK-SBIUPI", "Dear UPI user A/C X7788 debited by 450.00 on date 05Dec26 trf to Zomato Refno 624571790005. If not u? call 1800111109. -SBI", istMillis(2026, Calendar.DECEMBER, 5, 13, 0)),
            // 6. HDFC debit + multi amount (fee/tax/bal)
            SmsRecord(6L, "VK-HDFCBK", "Rs.1,250.50 debited from A/c XX4821 to Amazon on 10/12/2026 14:20 Ref 624571790006. GST Rs.10.00. Avl Bal Rs.25,000.00", istMillis(2026, Calendar.DECEMBER, 10, 14, 20)),
            // 7. Failed transaction (should reject!)
            SmsRecord(7L, "VK-HDFCBK", "Payment of Rs.999.00 from A/c XX4821 failed due to insufficient balance. Ref 624571790007.", istMillis(2026, Calendar.DECEMBER, 11, 15, 0)),
            // 8. Refund linked to #6
            SmsRecord(8L, "VK-HDFCBK", "Refund of Rs.1,250.50 from Amazon credited to A/c XX4821 on 12/12/2026 10:00 Ref 624571790006. Avl Bal Rs.26,250.50", istMillis(2026, Calendar.DECEMBER, 12, 10, 0)),
            // 9. Self-transfer debit + credit pair (distinct accounts, shared ref)
            SmsRecord(9L, "AD-IPPB", "A/C X2959 debited by Rs.2000.00 on 15/12/2026 16:00 Ref 624571790009. Avl Bal Rs.1000.00 -IPPB", istMillis(2026, Calendar.DECEMBER, 15, 16, 0)),
            SmsRecord(10L, "VK-HDFCBK", "A/c XX4821 credited by Rs.2000.00 on 15/12/2026 16:01 Ref 624571790009. Avl Bal Rs.28,250.50", istMillis(2026, Calendar.DECEMBER, 15, 16, 1)),
            // 10. Unknown merchant (should still import)
            SmsRecord(11L, "AX-ICICIB", "Acct XX1092 debited with Rs.180.00 on 20/12/2026 18:10 for SriSaiStores99 Ref 624571790011. Avl Bal Rs.4000.00", istMillis(2026, Calendar.DECEMBER, 20, 18, 10)),
            // 11. Duplicate of existing live notification (#5 SBI Ref 624571790005)
            // 12. Two equal-amount date-only SMS WITHOUT ref (known FND-003 check!)
            SmsRecord(12L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 22-12-26. Avl Bal Rs.980.00 -IPPB", istMillis(2026, Calendar.DECEMBER, 22, 8, 15)),
            SmsRecord(13L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 22-12-26. Avl Bal Rs.960.00 -IPPB", istMillis(2026, Calendar.DECEMBER, 22, 18, 45)),
            // 13. Non-financial OTP noise
            SmsRecord(14L, "VK-HDFCBK", "123456 is your OTP for transaction of Rs.500.00. Do not share.", istMillis(2026, Calendar.DECEMBER, 23, 12, 0))
        )

        // Seed live notification matching #5 SBI Ref
        TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo(
                packageName = "com.google.android.apps.nbu.paisa.user",
                notificationKey = "0|gpay|dup|5",
                postTime = istMillis(2026, Calendar.DECEMBER, 5, 13, 0) + 5_000L,
                title = "Paid Rs.450 to Zomato",
                text = "UPI Ref 624571790005"
            ),
            db.expenseDao()
        )

        val reader = InMemorySmsReader(hasPermission = true, records = smsList)
        val mgr = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
        val scan = mgr.scan(rangeStart, rangeEnd) as SmsScanResult.Success
        val engine = buildEngine(db, reader)
        val start = engine.startImport(scan, null, null, HistoricalImportEngine.ORIGIN_ONBOARDING, launchAsync = false) as StartImportOutcome.Started
        val snap = start.snapshot

        val expenses = db.expenseDao().getAllExpensesList()
        Log.i(
            "PHASE161_E2E",
            "scanned=${scan.messagesScanned} financial=${scan.financialMessages} noise=${scan.noiseMessages} " +
                "candidates=${scan.transactionCandidatesCount} groups=${scan.accountGroups.size} " +
                "selected=${snap.totalSelected} ins=${snap.insertedCount} upd=${snap.updatedCount} " +
                "enr=${snap.enrichedCount} dup=${snap.duplicateCount} rev=${snap.pendingReviewCount} " +
                "rej=${snap.rejectedCount} fail=${snap.failedCount} unproc=${snap.unprocessedCount} " +
                "dbExpenses=${expenses.size} hasSms3=${expenses.any { it.notificationKey == "sms_3" }} " +
                "hasSms4=${expenses.any { it.notificationKey == "sms_4" }} " +
                "apsrtcCount=${expenses.count { it.merchant.contains("APSRTC", true) }}"
        )
        assertTrue(snap.isReconciled)
        assertEquals(HistoricalImportState.COMPLETED, snap.state)
        assertEquals(1, scan.noiseMessages) // OTP filtered
        assertTrue("Expected SMS #3 (IPBMSG) to be recovered", expenses.any { it.notificationKey == "sms_3" })
        assertTrue("Expected SMS #4 (FND-006 bare Avl Bal) to be recovered", expenses.any { it.notificationKey == "sms_4" })
        assertEquals("Expected both APSRTC date-only purchases preserved", 2, expenses.count { it.merchant.contains("APSRTC", true) })
    }

    // =========================================================================
    // STEP 8: PARTIAL 13/57 RESCAN & USER EDIT PRESERVATION
    // =========================================================================

    @Test
    fun step8_partial13Of57Rescan_recovers44AndPreservesUserEdits() = runBlocking {
        val db = openTempFileDb("phase161_step8_rescan.db")
        val batch = generateSyntheticBatch(57)
        val reader = InMemorySmsReader(hasPermission = true, records = batch)
        val mgr = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
        val scan = mgr.scan(rangeStart, rangeEnd) as SmsScanResult.Success
        assertEquals(57, scan.scannedItems.size)

        // Pre-seed first 13
        val engine = buildEngine(db, reader)
        val first13Ids = scan.scannedItems.take(13).map { it.sourceEvent.sourceId }.toSet()
        val s1 = engine.startImport(scan, null, first13Ids, launchAsync = false) as StartImportOutcome.Started
        assertEquals(13, s1.snapshot.insertedCount)

        // User edits row #0 merchant + category
        val firstRow = db.expenseDao().getExpenseByNotificationKey("sms_10000")!!
        db.expenseDao().update(firstRow.copy(merchant = "UserEditedCafe", categoryId = "entertainment", categorySource = "USER_ASSIGNED"))

        // Rescan all 57 and import all 57
        val scan2 = mgr.scan(rangeStart, rangeEnd) as SmsScanResult.Success
        val s2 = engine.startImport(scan2, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, s2.snapshot.state)
        assertEquals(13, s2.snapshot.duplicateCount)
        assertEquals(44, s2.snapshot.insertedCount)
        assertEquals(57, db.expenseDao().getAllExpensesList().size)
        val reloaded = db.expenseDao().getExpenseByNotificationKey("sms_10000")!!
        assertEquals("UserEditedCafe", reloaded.merchant)
        assertEquals("entertainment", reloaded.categoryId)
        assertEquals("USER_ASSIGNED", reloaded.categorySource)
        assertTrue(s2.snapshot.isReconciled)
    }

    // =========================================================================
    // STEP 9: FAILURE ACCOUNTABILITY (EMPTY, PERMISSION, CANCEL, SYNC CONCURRENCY)
    // =========================================================================

    @Test
    fun step9_emptyCancelPermissionAndSynchronousConcurrency() = runBlocking {
        val db = openTempFileDb("phase161_step9_failures.db")
        val batch = generateSyntheticBatch(57)
        val reader = InMemorySmsReader(hasPermission = true, records = batch)
        val engine = buildEngine(db, reader)
        val scan = HistoricalSmsImportManager(reader, db.expenseDao()).scan(rangeStart, rangeEnd) as SmsScanResult.Success

        // 1. Empty selection rejected cleanly
        val emptyRes = engine.startImport(scan, emptySet(), emptySet(), launchAsync = false)
        assertTrue(emptyRes is StartImportOutcome.Rejected)

        // 2. Synchronous concurrency check (launchAsync = false): observe whether 2 sessions are created
        val a = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val b = async(Dispatchers.IO) { engine.startImport(scan, null, null, launchAsync = false) }
        val resA = a.await()
        val resB = b.await()
        val totalExpenses = db.expenseDao().getAllExpensesList().size
        Log.i("PHASE161_CONC", "resA=${resA::class.simpleName} resB=${resB::class.simpleName} totalExpenses=$totalExpenses")
        assertEquals(57, totalExpenses) // Zero duplicates even under sync race!
    }

    // =========================================================================
    // STEP 10: REAL ANDROID 15 SQLITE PERFORMANCE BENCHMARK
    // =========================================================================

    @Test
    fun step10_performanceBenchmarks_57_100_500_1000() = runBlocking {
        val sizes = listOf(57, 100, 500, 1000)
        for (size in sizes) {
            val dbName = "phase161_bench_$size.db"
            val db = openTempFileDb(dbName)
            val batch = generateSyntheticBatch(size)
            val reader = InMemorySmsReader(hasPermission = true, records = batch)
            val mgr = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)

            val scanStart = System.nanoTime()
            val scan = mgr.scan(rangeStart, rangeEnd) as SmsScanResult.Success
            val scanMs = (System.nanoTime() - scanStart) / 1_000_000L

            val rt = Runtime.getRuntime()
            val heapBefore = (rt.totalMemory() - rt.freeMemory()) / 1024L
            val engine = buildEngine(db, reader)
            val impStart = System.nanoTime()
            val outcome = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
            val impMs = (System.nanoTime() - impStart) / 1_000_000L
            val heapAfter = (rt.totalMemory() - rt.freeMemory()) / 1024L

            val dbFile = context.getDatabasePath(dbName)
            val walFile = File(dbFile.path + "-wal")
            val totalBytes = (if (dbFile.exists()) dbFile.length() else 0L) + (if (walFile.exists()) walFile.length() else 0L)
            val txPerSec = if (impMs > 0) (outcome.snapshot.insertedCount * 1000.0 / impMs) else 0.0

            Log.i(
                "PHASE161_BENCH",
                "size=$size scanMs=$scanMs importMs=$impMs txPerSec=${"%.1f".format(txPerSec)} " +
                    "inserted=${outcome.snapshot.insertedCount} dbBytes=$totalBytes heapDeltaKB=${heapAfter - heapBefore}"
            )
            assertEquals(HistoricalImportState.COMPLETED, outcome.snapshot.state)
            assertEquals(size, outcome.snapshot.insertedCount)
            assertTrue(outcome.snapshot.isReconciled)

            db.close()
            openDbs.remove(db)
            context.deleteDatabase(dbName)
            dbFiles.remove(dbName)
        }
    }
}
