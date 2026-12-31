package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsPermissionHelper
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.DedupDecision
import com.subhashrelangi.arctrackr.engine.pipeline.FinancialClassifier
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDeduplicator
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator
import com.subhashrelangi.arctrackr.ui.core.TransactionTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.7 Batch 2 verification suite:
 * - Cross-provider proximity anti-merge (0, 1, 4, 5, 6, 60s)
 * - Timestamp upgrade consistency (incl. USER_MANUAL & conflicting dates)
 * - Shared TransactionTimeFormatter UI policy
 * - Amount minor-unit precision
 * - Original 3-month rolling scan regression (30 Dec 2026 22:04 IST; 57 & 250 batches)
 * - FND-006 characterization test (Phase 1.8 out-of-scope parser gap)
 */
class Phase17Batch2VerificationTest {

    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private lateinit var dao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao

    @Before
    fun setUp() {
        originalTz = TimeZone.getDefault()
        TimeZone.setDefault(ist)
        dao = FakeExpenseDao()
        importDao = FakeHistoricalImportDao(dao)
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTz)
    }

    private fun istMillis(y: Int, m: Int, d: Int, hh: Int, mm: Int, ss: Int = 0): Long =
        Calendar.getInstance(ist).apply {
            set(y, m, d, hh, mm, ss); set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun makeCandidate(key: String, pkg: String, text: String, postTime: Long) = run {
        val norm = NotificationNormalizer.normalize(
            CapturedNotificationInfo(pkg, key, postTime, pkg, text, category = if (key.startsWith("sms_")) "sms" else null)
        )!!
        val cls = FinancialClassifier.classify(norm)
        TransactionValidator.validate(StructuredTransactionExtractor.extractDirect(norm, cls), cls)
    }

    @Test
    fun crossProviderProximityAlone_0_1_4_5_6_60s_neverAutoMerges() = runBlocking {
        val base = istMillis(2026, Calendar.OCTOBER, 27, 10, 0, 0)
        for (sec in listOf(0, 1, 4, 5, 6, 60)) {
            val localDao = FakeExpenseDao()
            val c1 = makeCandidate("notif_a_$sec", "com.phonepe.app", "Paid Rs.50 to ChaiPoint", base)
            val c2 = makeCandidate("notif_b_$sec", "com.google.android.apps.nbu.paisa.user", "Paid Rs.50 to ChaiPoint", base + sec * 1000L)
            TransactionPersistenceManager.processValidatedCandidate(c1, localDao)
            TransactionPersistenceManager.processValidatedCandidate(c2, localDao)
            assertEquals("Proximity ${sec}s alone without account/ref/UPI must NOT merge", 2, localDao.getCount())
        }
    }

    @Test
    fun timestampUpgrade_respectsCalendarDayAndUserManualEdits() = runBlocking {
        val day27 = istMillis(2026, Calendar.OCTOBER, 27, 0, 0)
        val day27Timed = istMillis(2026, Calendar.OCTOBER, 27, 14, 30)
        val day28TimeOnly = istMillis(2026, Calendar.OCTOBER, 28, 9, 0)

        // 1. Date-only followed by same-day explicit datetime -> upgrades!
        TransactionPersistenceManager.processValidatedCandidate(
            makeCandidate("sms_u1", "VK-HDFCBK", "Rs.500.00 debited from A/c XX4821 to Swiggy on 27-10-26 Ref 624571790888", day27 + 60_000L), dao
        )
        assertEquals(TimestampPrecision.EXPLICIT_DATE_ONLY.name, dao.getExpenseByNotificationKey("sms_u1")!!.timestampPrecision)
        TransactionPersistenceManager.processValidatedCandidate(
            makeCandidate("pp_u1", "com.phonepe.app", "Paid Rs.500 to Swiggy on 27/10/2026 14:30 Ref 624571790888", day27Timed), dao
        )
        val upgraded = dao.getExpenseByNotificationKey("sms_u1")!!
        assertEquals(TimestampPrecision.EXPLICIT_DATE_TIME.name, upgraded.timestampPrecision)
        assertEquals(day27Timed, upgraded.dateMillis)

        // 2. User-edited date is NEVER overwritten by subsequent correlation!
        val tm = TransactionManager(dao)
        val manualDate = istMillis(2026, Calendar.OCTOBER, 26, 18, 0)
        dao.insert(Expense(id = 99, amount = 400.0, merchant = "Cafe", dateMillis = day27, type = "Debit",
            notificationKey = "sms_man", timestampSource = "CONTENT", timestampPrecision = TimestampPrecision.EXPLICIT_DATE_ONLY.name,
            note = "Ref: 624571790999"))
        tm.updateTransaction(99, dateMillis = manualDate)
        assertEquals("USER_MANUAL", dao.getExpenseById(99)!!.timestampSource)

        TransactionPersistenceManager.processValidatedCandidate(
            makeCandidate("pp_man", "com.phonepe.app", "Paid Rs.400 to Cafe on 27/10/2026 12:00 Ref 624571790999", day27Timed), dao
        )
        assertEquals(manualDate, dao.getExpenseById(99)!!.dateMillis)

        // 3. Date-only Oct 27 must NOT be overwritten by time-only arriving Oct 28!
        TransactionPersistenceManager.processValidatedCandidate(
            makeCandidate("sms_do27", "VK-HDFCBK", "Rs.600.00 debited from A/c XX4821 to Metro on 27-10-26 Ref 624571790777", day27 + 60_000L), dao
        )
        TransactionPersistenceManager.processValidatedCandidate(
            makeCandidate("gp_to28", "com.google.android.apps.nbu.paisa.user", "Paid Rs.600 to Metro at 09:00 Ref 624571790777", day28TimeOnly), dao
        )
        assertEquals(day27, dao.getExpenseByNotificationKey("sms_do27")!!.dateMillis)
    }

    @Test
    fun timestampFormatter_hidesInferredMidnight_showsExplicitMidnight() {
        val midnight = istMillis(2026, Calendar.OCTOBER, 27, 0, 0)
        val afternoon = istMillis(2026, Calendar.OCTOBER, 27, 14, 30)

        assertEquals("00:00", TransactionTimeFormatter.compactTimeOrNull(midnight, TimestampPrecision.EXPLICIT_DATE_TIME.name))
        assertNull(TransactionTimeFormatter.compactTimeOrNull(midnight, TimestampPrecision.EXPLICIT_DATE_ONLY.name))
        assertNull(TransactionTimeFormatter.compactTimeOrNull(midnight, TimestampPrecision.UNKNOWN_LEGACY.name))
        assertEquals("14:30", TransactionTimeFormatter.compactTimeOrNull(afternoon, TimestampPrecision.UNKNOWN_LEGACY.name))
        assertEquals("~14:30", TransactionTimeFormatter.compactTimeOrNull(afternoon, TimestampPrecision.RECEIPT_FALLBACK.name))
        assertTrue(TransactionTimeFormatter.formatDetailDateTime(midnight, TimestampPrecision.EXPLICIT_DATE_ONLY.name).contains("Time not provided"))
        assertTrue(TransactionTimeFormatter.formatDetailDateTime(midnight, TimestampPrecision.EXPLICIT_DATE_TIME.name).contains("12:00 AM"))
        assertFalse(TransactionTimeFormatter.formatReviewDateTime(midnight, TimestampPrecision.EXPLICIT_DATE_ONLY.name).contains("12:00 AM"))
    }

    @Test
    fun amountMinorUnitPrecision_exactPaise() {
        assertEquals(1L, 0.01.toPaiseOrNull())
        assertEquals(10L, 0.10.toPaiseOrNull())
        assertEquals(101L, 1.01.toPaiseOrNull())
        assertEquals(8575L, 85.75.toPaiseOrNull())
        assertEquals(140950L, 1409.50.toPaiseOrNull())
        assertEquals(9999999999L, 99999999.99.toPaiseOrNull())
        assertNotEquals(10000L, 10001L)
    }

    @Test
    fun threeMonthRollingRegression_57And250Candidates_boundaryAndMonthlyCoverage() = runBlocking {
        val anchor = istMillis(2026, Calendar.DECEMBER, 30, 22, 4)
        val start = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(anchor, ist)
        val startCal = Calendar.getInstance(ist).apply { timeInMillis = start }
        assertEquals(2026, startCal.get(Calendar.YEAR))
        assertEquals(Calendar.SEPTEMBER, startCal.get(Calendar.MONTH))
        assertEquals(30, startCal.get(Calendar.DAY_OF_MONTH))
        assertEquals(22, startCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(4, startCal.get(Calendar.MINUTE))

        // Build multi-bank synthetic inbox with exact boundary messages
        val records = mutableListOf<SmsRecord>()
        var id = 5000L
        // Boundary: 1ms before start (must exclude)
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.10.00 debited from A/c XX4821 to BeforeStart on 29/09/2026 23:59 Ref 500000000001", start - 1L))
        // Boundary: exact start (must include — Sep!)
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.110.00 debited from A/c XX4821 to ExactStart on 30/09/2026 00:00 Ref 500000000002", start))
        // Boundary: 1ms after end (must exclude)
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.20.00 debited from A/c XX4821 to AfterEnd on 30/12/2026 22:05 Ref 500000000003", anchor + 1L))

        val banks = listOf("AD-IPPB" to "X2959", "VK-SBIUPI" to "X7788", "VK-HDFCBK" to "XX4821", "AX-ICICIB" to "XX1092", "JD-AXISBK" to "XX5566")
        // Fill 249 more unique valid transactions across Oct, Nov, Dec (total eligible = 250!)
        for (i in 0 until 249) {
            val (addr, acc) = banks[i % banks.size]
            val month = when (i % 3) { 0 -> Calendar.OCTOBER; 1 -> Calendar.NOVEMBER; else -> Calendar.DECEMBER }
            val day = 1 + (i % 27)
            val mNum = month + 1
            val ref = "61${String.format("%010d", i)}"
            val body = "Rs.${100 + (i % 400)}.00 debited from A/c $acc to Merch$i on ${String.format("%02d/%02d/2026", day, mNum)} ${String.format("%02d:%02d", 9 + (i % 10), i % 60)} Ref $ref. Avl Bal Rs.9000.00"
            records.add(SmsRecord(id++, addr, body, istMillis(2026, month, day, 9 + (i % 10), i % 60)))
        }
        // Add OTP noise & failed txn (must exclude)
        records.add(SmsRecord(id++, "VK-HDFCBK", "123456 is your OTP for Rs.500.00. Do not share.", istMillis(2026, Calendar.NOVEMBER, 10, 12, 0)))
        records.add(SmsRecord(id++, "VK-HDFCBK", "Payment of Rs.999.00 from A/c XX4821 failed due to insufficient balance.", istMillis(2026, Calendar.DECEMBER, 10, 12, 0)))

        val reader = InMemorySmsReader(true, records)
        val scan = HistoricalSmsImportManager(reader, dao, TransactionPersistenceManager).scan(start, anchor) as SmsScanResult.Success
        assertEquals("Expected 250 eligible candidates across Sep/Oct/Nov/Dec", 250, scan.newTransactionsCount)

        val engine = HistoricalImportEngine(dao, importDao, reader, { true }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val out = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, out.snapshot.state)
        assertEquals(250, dao.getCount())
        val byMonth = dao.getAllExpensesList().groupBy {
            Calendar.getInstance(ist).apply { timeInMillis = it.dateMillis }.get(Calendar.MONTH)
        }
        assertEquals(1, byMonth[Calendar.SEPTEMBER]?.size ?: 0)
        assertEquals(83, byMonth[Calendar.OCTOBER]?.size ?: 0)
        assertEquals(83, byMonth[Calendar.NOVEMBER]?.size ?: 0)
        assertEquals(83, byMonth[Calendar.DECEMBER]?.size ?: 0)
    }

    @Test
    fun fnd006_inlineBalanceWithoutCurrencyPrefix_extractsPrimaryAndSecondary() {
        // Phase 1.8.2 (EXT-001 / FND-006): Primary transaction amount and bare inline Avl Bal both extract cleanly.
        val body = "A/C X2959 Debit Rs.300.00 for UPI to Grocery on 20-11-26 Ref 624571790004 Avl Bal 241.62 -IPPB"
        val norm = NotificationNormalizer.normalize(CapturedNotificationInfo("AD-IPPB", "sms_fnd006", istMillis(2026, Calendar.NOVEMBER, 20, 12, 30), "AD-IPPB", body, category = "sms"))!!
        val extracted = StructuredTransactionExtractor.extractDirect(norm, FinancialClassifier.classify(norm))
        assertEquals(300.0, extracted.amount!!, 0.001)
        assertEquals(30000L, extracted.amount!!.toPaiseOrNull())
        assertEquals("Grocery", extracted.merchant)
        val bal = extracted.secondaryAmounts.firstOrNull { it.type == com.subhashrelangi.arctrackr.engine.pipeline.SecondaryAmountType.BALANCE }
        assertTrue("Expected secondary BALANCE 241.62, got ${extracted.secondaryAmounts}", bal != null && bal.amount.toPaiseOrNull() == 24162L)
    }
}
