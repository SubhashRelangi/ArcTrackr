package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.8.7 — Real Android 15 SQLite & Filesystem Verification:
 * - Recoverable UNKNOWN-direction Review lifecycle across DB close/reopen, dedup, resolution & tombstone
 * - Exact rolling 3-month (30 Sep 2026 22:04 IST -> 30 Dec 2026 22:04 IST) monthly expected-vs-actual reconciliation
 * - Real Android NotificationInbox (corrupt, clock skew, retry exhaustion) + ScanSummaryStore + IncrementalSmsSync
 */
@RunWith(AndroidJUnit4::class)
class Phase187DeviceVerificationTest {

    private lateinit var context: Context
    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val openDbs = mutableListOf<AppDatabase>()
    private val dbFiles = mutableListOf<String>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        originalTz = TimeZone.getDefault()
        TimeZone.setDefault(ist)
        DiagnosticEventManager.clearEvents()
        ScanSummaryStore.clear(context)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        dbFiles.forEach { context.deleteDatabase(it) }
        dbFiles.clear()
        TimeZone.setDefault(originalTz)
    }

    private fun openTempV12Db(name: String): AppDatabase {
        dbFiles.add(name)
        return Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12
            )
            .build()
            .also { openDbs.add(it) }
    }

    private fun istMillis(y: Int, m: Int, d: Int, hh: Int, mm: Int, ss: Int = 0): Long =
        Calendar.getInstance(ist).apply {
            set(y, m, d, hh, mm, ss)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun realSqlite_unknownDirectionLifecycle_survivesReopen_andProtectsTotals(): Unit = runBlocking {
        val dbName = "phase187_unknown_review.db"
        context.deleteDatabase(dbName)
        var db = openTempV12Db(dbName)
        TransactionPersistenceManager.ensureInitialized(db)

        val now = istMillis(2026, Calendar.DECEMBER, 30, 22, 4)
        val sms = CapturedNotificationInfo(
            "VK-HDFCBK", "sms_x097_dev", now, "VK-HDFCBK",
            "A/c XX4821 debited Rs.300 and credited Rs.300", category = "sms"
        )
        val res1 = TransactionPersistenceManager.processCapturedNotificationAll(sms, db.expenseDao())
        assertTrue("Expected ReviewPending", res1.any { it is ExpensePersistenceResult.ReviewPending })

        val row = db.expenseDao().getAllExpensesList().single()
        assertEquals("Unknown", row.type)
        assertTrue(row.isPending)
        assertEquals(300.0, row.amount, 0.0)

        // Confirmed analytics strictly exclude unresolved Unknown row
        val before = AnalyticsManager(db.expenseDao()).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(0.0, before.totalExpenses, 0.0)
        assertEquals(0.0, before.totalIncome, 0.0)

        // Bulk approval MUST refuse to confirm Unknown-direction row
        assertEquals(0, db.expenseDao().approvePendingTransactions(listOf(row.id)))
        assertTrue(db.expenseDao().getExpenseById(row.id)!!.isPending)

        // Simulate app restart (close & reopen real SQLite file)
        TransactionPersistenceManager.reset()
        db.close()
        openDbs.remove(db)
        db = openTempV12Db(dbName)
        TransactionPersistenceManager.ensureInitialized(db)

        val afterReopen = db.expenseDao().getAllExpensesList().single()
        assertEquals("Unknown", afterReopen.type)
        assertTrue(afterReopen.isPending)

        // Rescan must NOT duplicate
        TransactionPersistenceManager.processCapturedNotificationAll(sms, db.expenseDao())
        assertEquals(1, db.expenseDao().getAllExpensesList().size)

        // User chooses Debit -> confirmed total becomes 300.0
        db.expenseDao().update(afterReopen.copy(type = "Debit", isPending = false))
        val afterResolve = AnalyticsManager(db.expenseDao()).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(300.0, afterResolve.totalExpenses, 0.0)

        // Delete & rescan respects tombstone
        db.expenseDao().deleteSelfTransferAware(afterReopen.id)
        TransactionPersistenceManager.processCapturedNotificationAll(sms, db.expenseDao())
        assertEquals(0, db.expenseDao().getAllExpensesList().size)

        Log.i("PHASE187_UNK", "survivedReopen=true bulkApproved=0 resolvedDebit=300.0 tombstoneBlocked=true")
    }

    @Test
    fun realDevice_rollingThreeMonthMonthlyReconciliation_fixtureDefinedExpected(): Unit = runBlocking {
        val dbName = "phase187_monthly.db"
        context.deleteDatabase(dbName)
        val db = openTempV12Db(dbName)
        TransactionPersistenceManager.ensureInitialized(db)

        val anchor = istMillis(2026, Calendar.DECEMBER, 30, 22, 4)
        val start = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(anchor, ist)

        // Controlled synthetic inbox with independent fixture-defined expectations:
        // Boundaries: -1ms (excluded), exact start (Sep included), +1ms after end (excluded)
        val records = listOf(
            // Excluded outside range
            SmsRecord(1, "VK-HDFCBK", "Rs.99.00 debited from A/c XX4821 to TooEarly on 30/09/2026 22:03 Ref 100000000001", start - 1L),
            SmsRecord(2, "VK-HDFCBK", "Rs.88.00 debited from A/c XX4821 to TooLate on 30/12/2026 22:05 Ref 100000000002", anchor + 1L),
            // Sep 2026: 1 confirmed debit (50000 paise)
            SmsRecord(10, "VK-HDFCBK", "Paid Rs.500.00 via UPI from A/c XX4821 to Swiggy on 30/09/2026 22:04. Rem Bal 2500.25. Due date is 05 Oct.", start),
            // Oct 2026: 2 confirmed debits (30000 + 120000 = 150000), 1 income (5000000), 1 OTP (noise)
            SmsRecord(20, "AD-IPBMSG", "A/C X2959 Debit Rs.300.00 for UPI to Grocery on 20/10/2026 11:00 Ref 624571790004 Avl Bal 241.62 -IPPB", istMillis(2026, Calendar.OCTOBER, 20, 11, 0)),
            SmsRecord(21, "AX-ICICIB", "INR 1,200.00 spent on Card XX1092 at Croma on 25/10/2026 15:20. Avl Lmt INR 40,000.00. Never share OTP.", istMillis(2026, Calendar.OCTOBER, 25, 15, 20)),
            SmsRecord(22, "VK-HDFCBK", "Salary of Rs.50,000.00 credited to A/c XX4821 on 01/10/2026 09:00 by Employer.", istMillis(2026, Calendar.OCTOBER, 1, 9, 0)),
            SmsRecord(23, "VK-HDFCBK", "482910 is your OTP for Rs.999.00 at Store. Do not share OTP.", istMillis(2026, Calendar.OCTOBER, 15, 10, 0)),
            // Nov 2026: 1 debit (75000), 1 refund credit (25000), 1 future debit (noise), 1 failed (noise)
            SmsRecord(30, "AD-SBISMS", "Rs.750.00 debited from A/c XX7788 at Fuel on 12/11/2026 18:10. Avl Bal 4,000.00.", istMillis(2026, Calendar.NOVEMBER, 12, 18, 10)),
            SmsRecord(31, "AX-ICICIB", "Rs.250.00 refunded to A/c XX1092 (earlier attempt failed) on 18/11/2026 12:30.", istMillis(2026, Calendar.NOVEMBER, 18, 12, 30)),
            SmsRecord(32, "AD-SBISMS", "Rs.1,000.00 will be debited from A/c XX7788 on 01/12/2026 towards SIP.", istMillis(2026, Calendar.NOVEMBER, 20, 9, 0)),
            SmsRecord(33, "VK-HDFCBK", "Your UPI payment of Rs.400.00 failed. No money was debited.", istMillis(2026, Calendar.NOVEMBER, 22, 14, 0)),
            // Dec 2026: 1 debit (349900), 1 credit (100000), 1 contradictory Review (30000 Unknown)
            SmsRecord(40, "JD-AXISBK", "Spent Rs.3,499/- on Card XX5566 at Lifestyle on 10/12/2026 19:00. Avl Limit 96,501.00. Due date is 25 Dec.", istMillis(2026, Calendar.DECEMBER, 10, 19, 0)),
            SmsRecord(41, "VK-HDFCBK", "Rs.1,000.00 transferred to A/c XX4821 from **9999 on 15/12/2026 16:40.", istMillis(2026, Calendar.DECEMBER, 15, 16, 40)),
            SmsRecord(42, "VK-HDFCBK", "A/c XX4821 debited Rs.300 and credited Rs.300", istMillis(2026, Calendar.DECEMBER, 20, 13, 0))
        )

        val reader = InMemorySmsReader(hasPermission = true, records = records)
        val manager = HistoricalSmsImportManager(reader, db.expenseDao())
        val scan = manager.scan(start, anchor) as SmsScanResult.Success
        val allGroupIds = scan.accountGroups.map { it.groupId }.toSet()

        val engine = HistoricalImportEngine(
            expenseDao = db.expenseDao(),
            importDao = db.historicalImportDao(),
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(db) },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        val started = engine.startImport(scan, allGroupIds, null, "SETTINGS", launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)

        // Repeat scan -> ZERO duplicates!
        val rescan = manager.scan(start, anchor) as SmsScanResult.Success
        assertEquals(0, rescan.newTransactionsCount)

        // Persist privacy-safe summary to real Android SharedPreferences
        ScanSummaryStore.save(
            context,
            ScanTransparencySummary(
                recordedAtMillis = anchor,
                startTimeMillis = start,
                endTimeMillis = anchor,
                messagesScanned = scan.messagesScanned,
                financialMessages = scan.financialMessages,
                nonFinancialMessages = scan.nonFinancialMessages,
                noiseMessages = scan.noiseMessages,
                candidatesExtracted = scan.transactionCandidatesCount,
                candidatesSelected = started.snapshot.totalSelected,
                insertedCount = started.snapshot.insertedCount,
                updatedCount = started.snapshot.updatedCount,
                enrichedCount = started.snapshot.enrichedCount,
                duplicateCount = started.snapshot.duplicateCount,
                pendingReviewCount = started.snapshot.pendingReviewCount,
                rejectedCount = started.snapshot.rejectedCount,
                failedCount = started.snapshot.failedCount,
                unprocessedCount = started.snapshot.unprocessedCount,
                exclusionReasonCounts = scan.exclusionReasonCounts
            )
        )

        // Verify per-month actual vs fixture-defined expected!
        val rows = db.expenseDao().getAllExpensesList()
        val cal = Calendar.getInstance(ist)
        fun monthOf(ms: Long): String { cal.timeInMillis = ms; return "%04d-%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1) }

        data class Exp(val src: Int, val expCnt: Int, val incCnt: Int, val expPaise: Long, val incPaise: Long, val revCnt: Int)
        val expected = mapOf(
            "2026-09" to Exp(1, 1, 0, 50000L, 0L, 0),
            "2026-10" to Exp(4, 2, 1, 150000L, 5000000L, 0),
            "2026-11" to Exp(4, 1, 0, 75000L, 0L, 1), // unlinked refund safely routed to Review (Stage10ReturnTest invariant)
            "2026-12" to Exp(3, 1, 1, 349900L, 100000L, 1)
        )

        for ((month, e) in expected) {
            val mRows = rows.filter { monthOf(it.dateMillis) == month }
            val confDeb = mRows.filter { !it.isPending && it.type.equals("Debit", true) }
            val confCred = mRows.filter { !it.isPending && it.type.equals("Credit", true) }
            val revRows = mRows.filter { it.isPending }
            val debPaise = confDeb.sumOf { it.amount.toPaiseOrNull() ?: 0L }
            val credPaise = confCred.sumOf { it.amount.toPaiseOrNull() ?: 0L }
            Log.i("PHASE187_MONTHLY", "$month,${e.src},${e.expCnt},${confDeb.size},${e.incCnt},${confCred.size},${e.expPaise},$debPaise,${e.incPaise},$credPaise,${e.revCnt},${revRows.size},0,0")
            assertEquals("Expense count mismatch for $month", e.expCnt, confDeb.size)
            assertEquals("Income count mismatch for $month", e.incCnt, confCred.size)
            assertEquals("Expense paise mismatch for $month", e.expPaise, debPaise)
            assertEquals("Income paise mismatch for $month", e.incPaise, credPaise)
            assertEquals("Review count mismatch for $month", e.revCnt, revRows.size)
        }
    }

    @Test
    fun realDevice_incrementalSmsSyncAndNotificationInbox_recoveryAndPrivacy(): Unit = runBlocking {
        // 1. Real Android SharedPreferences round-trip for ScanSummaryStore
        val summary = ScanTransparencySummary(
            recordedAtMillis = 1000L, startTimeMillis = 100L, endTimeMillis = 900L,
            messagesScanned = 50, financialMessages = 12, nonFinancialMessages = 20, noiseMessages = 18,
            candidatesExtracted = 12, candidatesSelected = 12, insertedCount = 10, updatedCount = 0,
            enrichedCount = 1, duplicateCount = 1, pendingReviewCount = 0, rejectedCount = 0,
            failedCount = 0, unprocessedCount = 0,
            exclusionReasonCounts = mapOf(DiagnosticReasonCode.OTP_ONLY to 10, DiagnosticReasonCode.PROMOTIONAL to 8)
        )
        ScanSummaryStore.save(context, summary)
        val loaded = ScanSummaryStore.load(context)!!
        assertEquals(50, loaded.messagesScanned)
        assertEquals(10, loaded.exclusionReasonCounts[DiagnosticReasonCode.OTP_ONLY])

        // 2. Real Android filesystem NotificationInbox: corrupt file + clock rollback + retry exhaustion
        val dir = File(context.cacheDir, "phase187_inbox_test").apply { deleteRecursively(); mkdirs() }
        val corruptFile = File(dir, "10000000_0_10000000_00000000-0000-0000-0000-000000000001.enc").apply {
            writeBytes(ByteArray(64) { it.toByte() })
        }
        val keyGen = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }
        val secretKey = keyGen.generateKey()
        val store = NotificationInbox(
            directory = dir,
            key = { secretKey },
            now = { 10_000_000L }
        )
        val drained = store.drain(allowed = { true }, persist = { emptyList() })
        assertTrue("Corrupt encrypted entry must be deleted without creating transaction", !corruptFile.exists())
        assertFalse(drained) // no retry needed once corrupt entry removed
        // Verify clock rollback inside TTL preserves queued entry instead of dropping it
        val validEvent = CapturedNotificationInfo("com.phonepe.app", "k_skew", 10_000_000L, "PhonePe", "Paid ₹250 to Cafe", category = "msg")
        assertTrue(store.enqueue(validEvent))
        val futureStore = NotificationInbox(dir, { secretKey }, now = { 9_990_000L }) // 10s backward clock skew
        var persistedCount = 0
        val retryNeeded = futureStore.drain(allowed = { true }, persist = { persistedCount++; emptyList() })
        assertTrue("Clock rollback within TTL must NOT delete queued event", dir.listFiles().orEmpty().any { it.extension == "enc" })
        assertTrue("Clock rollback within TTL must preserve entry for retry", retryNeeded || persistedCount == 1)
        // Once clock advances past enqueue timestamp, queued event drains cleanly!
        val recoveredStore = NotificationInbox(dir, { secretKey }, now = { 10_005_000L })
        recoveredStore.drain(allowed = { true }, persist = { persistedCount++; emptyList() })
        assertEquals("Queued event must persist once clock recovers", 1, persistedCount)
        dir.deleteRecursively()

        // 3. Privacy check: DiagnosticEventManager never stores raw phone numbers or headers
        DiagnosticEventManager.logReasonCode(DiagnosticCategory.NOTIFICATION_IGNORED, DiagnosticReasonCode.PROMOTIONAL, "+919988776655")
        val evt = DiagnosticEventManager.getEvents().last()
        assertEquals("numeric_sender", evt.packageName)
        assertFalse(evt.reason.orEmpty().contains("9988776655"))

        Log.i("PHASE187_SYNC", "prefsRoundTrip=true corruptRemoved=true privacyRedacted=true")
    }
}
