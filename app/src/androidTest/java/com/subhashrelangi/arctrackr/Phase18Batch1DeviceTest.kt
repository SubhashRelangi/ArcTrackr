package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.8 Batch 1 — Android 15 SQLite Runtime Verification:
 * - FND-006 + inline balance/limit/fee/tax + lakh multiplier end-to-end
 * - Zero confirmed writes on future/OTP/payment-request/declined negative corpus
 * - Confirmed transactions with informational footers preserved cleanly
 * - Multi-event sibling tombstone isolation (EXT-017) & cross-path parity
 */
@RunWith(AndroidJUnit4::class)
class Phase18Batch1DeviceTest {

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
        context.deleteDatabase(name)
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

    private fun istMillis(y: Int, m: Int, d: Int, hh: Int, mm: Int): Long =
        Calendar.getInstance(ist).apply {
            set(y, m, d, hh, mm, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun realSqlite_fnd006AndInlineBalanceVariants_persistExactPaise(): Unit = runBlocking {
        val db = openTempV12Db("phase18b1_fnd006.db")
        TransactionPersistenceManager.ensureInitialized(db)
        val base = istMillis(2026, Calendar.NOVEMBER, 20, 12, 0)
        val records = listOf(
            SmsRecord(101L, "AD-IPPB", "A/C X2959 Debit Rs.300.00 for UPI to Grocery on 20-11-26 Ref 624571790004 Avl Bal 241.62 -IPPB", base),
            SmsRecord(102L, "AD-IPPB", "Avl Bal Rs.241.62 A/C X2959 Debit Rs.310.00 to Dairy on 20-11-26 Ref 624571790005", base + 60_000L),
            SmsRecord(103L, "VK-HDFCBK", "Rs.1200 debited from A/c XX4821 on 20-11-26 Closing Bal 5400.20 Ref 624571790006", base + 120_000L),
            SmsRecord(104L, "AX-ICICIB", "Card XX1092 spent Rs 2,500 Avl Lmt 47,500.00 Ref 624571790007", base + 180_000L),
            SmsRecord(105L, "VK-HDFCBK", "Paid Rs.500 including Rs.10 fee to StoreA on 20-11-26 Ref 624571790008", base + 240_000L),
            SmsRecord(106L, "VK-HDFCBK", "Paid Rs.600 + Rs.90 GST to StoreB on 20-11-26 Ref 624571790009", base + 300_000L),
            SmsRecord(107L, "VK-HDFCBK", "Rs 10 lakh debited from A/c XX4821 for property Ref 624571790010", base + 360_000L)
        )
        val reader = InMemorySmsReader(true, records)
        val scan = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(base - 86400_000L, base + 86400_000L) as SmsScanResult.Success
        assertEquals(7, scan.newTransactionsCount)

        val engine = HistoricalImportEngine(db.expenseDao(), db.historicalImportDao(), reader, { true }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val out = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, out.snapshot.state)
        assertEquals(7, db.expenseDao().getCount())

        val byKey = db.expenseDao().getAllExpensesList().associateBy { it.notificationKey }
        val fnd = byKey["sms_101"]!!
        assertEquals(30000L, fnd.amount.toPaiseOrNull())
        assertEquals("Debit", fnd.type)
        assertEquals("Grocery", fnd.merchant)
        assertEquals(31000L, byKey["sms_102"]!!.amount.toPaiseOrNull())
        assertEquals(120000L, byKey["sms_103"]!!.amount.toPaiseOrNull())
        assertEquals(250000L, byKey["sms_104"]!!.amount.toPaiseOrNull())
        assertEquals(50000L, byKey["sms_105"]!!.amount.toPaiseOrNull())
        assertEquals(60000L, byKey["sms_106"]!!.amount.toPaiseOrNull())
        assertEquals(100000000L, byKey["sms_107"]!!.amount.toPaiseOrNull())
        Log.i("PHASE18B1_DEV", "fnd006=30000 lakh=100000000 count=${db.expenseDao().getCount()}")
    }

    @Test
    fun realSqlite_negativeCorpus_zeroConfirmedWrites(): Unit = runBlocking {
        val db = openTempV12Db("phase18b1_neg.db")
        TransactionPersistenceManager.ensureInitialized(db)
        val t = istMillis(2026, Calendar.NOVEMBER, 20, 14, 0)
        val negatives = listOf(
            "Your account will be debited Rs.1500 tomorrow.",
            "Rs.500 will be refunded within five days.",
            "Payment request received for Rs.500.",
            "An amount of Rs.250 is scheduled for payment.",
            "Your EMI will be deducted on 5 January for Rs.4500.",
            "Pay Rs.500 and receive Rs.50 cashback.",
            "Your UPI mandate has been registered for Rs.999.",
            "482910 is your OTP for Rs.500 transaction. Do not share.",
            "Transaction of Rs.500 declined due to insufficient balance.",
            "Payment of Rs.500 from A/c XX4821 failed.",
            "Your HDFC card minimum due Rs.500, total due Rs.12000."
        )
        negatives.forEachIndexed { idx, body ->
            TransactionPersistenceManager.processCapturedNotificationAll(
                CapturedNotificationInfo("VK-HDFCBK", "sms_neg_$idx", t + idx * 1000L, "VK-HDFCBK", body, category = "sms"),
                db.expenseDao()
            )
        }
        val confirmed = db.expenseDao().getAllExpensesList().filter { !it.isPending }
        assertEquals("Expected zero confirmed writes for negative corpus, got: $confirmed", 0, confirmed.size)
        assertEquals("Expected zero total rows for negative corpus", 0, db.expenseDao().getCount())
        Log.i("PHASE18B1_NEG", "tested=${negatives.size} confirmed=0 total=0")
    }

    @Test
    fun realSqlite_informationalFootersAndTombstoneSiblingIsolation(): Unit = runBlocking {
        val db = openTempV12Db("phase18b1_footers.db")
        TransactionPersistenceManager.ensureInitialized(db)
        val t = istMillis(2026, Calendar.NOVEMBER, 20, 15, 0)
        val positives = listOf(
            "Rs.500 debited from A/c XX4821. Never share OTP with anyone.",
            "Rs.600 spent on your card. Available credit limit Rs 20,000. Payment due date is 15 Jan.",
            "Rs.700 debited from A/c XX4821. Eligible for pre-approved personal loan.",
            "Security alert: Rs.800 debited from A/c XX4821 to PosShop.",
            "Rs.900 debited successfully. Cashback will be credited within 5 days."
        )
        positives.forEachIndexed { idx, body ->
            TransactionPersistenceManager.processCapturedNotificationAll(
                CapturedNotificationInfo("VK-HDFCBK", "sms_pos_$idx", t + idx * 60_000L, "VK-HDFCBK", body, category = "sms"),
                db.expenseDao()
            )
        }
        val rows = db.expenseDao().getAllExpensesList()
        assertEquals(5, rows.size)
        assertTrue(rows.all { !it.isPending && it.type == "Debit" })

        // EXT-017: Delete sibling #0 of a 2-event SMS; rescanning must keep sibling #1 alive!
        val multiBody = "1. Paid Rs.500 to Amazon\n2. Paid Rs.250 to Flipkart"
        val reader = InMemorySmsReader(true, listOf(SmsRecord(500L, "com.google.android.apps.nbu.paisa.user", multiBody, t + 600_000L)))
        val scan1 = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(t, t + 86400_000L) as SmsScanResult.Success
        assertEquals(2, scan1.newTransactionsCount)
        val engine = HistoricalImportEngine(db.expenseDao(), db.historicalImportDao(), reader, { true }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        engine.startImport(scan1, null, null, launchAsync = false)

        val sibling0 = db.expenseDao().getExpenseByNotificationKey("sms_500#0")!!
        db.expenseDao().deleteSelfTransferAware(sibling0.id)
        assertTrue(db.expenseDao().isSourceKeyTombstoned("sms_500#0"))
        assertFalse(db.expenseDao().isSourceKeyTombstoned("sms_500#1"))

        val scan2 = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(t, t + 86400_000L) as SmsScanResult.Success
        val item1 = scan2.scannedItems.single { it.candidate.candidate.sourceNotificationKey == "sms_500#1" }
        assertTrue("Surviving sibling #1 must not be marked tombstoned", !item1.reason.contains("deleted by user", true))
        Log.i("PHASE18B1_FOOT", "footersSaved=5 sibling1Survives=true")
    }
}
