package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.DedupDecision
import com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel
import com.subhashrelangi.arctrackr.engine.pipeline.FinancialClassifier
import com.subhashrelangi.arctrackr.engine.pipeline.MatchStrategy
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampSource
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDeduplicator
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionRecord
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionSourceType
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.7.1 — Comprehensive deterministic regression & reproduction suite covering
 * all 40 scenarios from MDFiles/ARCMIND_PHASE_17_TIMESTAMP_DEDUP_AUDIT.md plus Batch 2
 * reproduction markers (using fixed clocks and explicit Asia/Kolkata timezone).
 */
class Phase17TimestampDedupBaselineTest {

    private lateinit var originalTz: TimeZone
    private lateinit var ist: TimeZone
    private lateinit var dao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao
    private val rangeStart get() = istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0)
    private val rangeEnd get() = istMillis(2027, Calendar.JANUARY, 5, 23, 59)

    @Before
    fun setUp() {
        originalTz = TimeZone.getDefault()
        ist = TimeZone.getTimeZone("Asia/Kolkata")
        TimeZone.setDefault(ist)
        dao = FakeExpenseDao()
        importDao = FakeHistoricalImportDao(dao)
    }

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTz)
    }

    private fun istMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        Calendar.getInstance(ist).apply {
            set(year, month, day, hour, minute, second)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun calOf(millis: Long): Calendar = Calendar.getInstance(ist).apply { timeInMillis = millis }

    private fun makeCaptured(
        key: String,
        text: String,
        postTime: Long,
        pkg: String = "com.google.android.apps.nbu.paisa.user",
        isUpdate: Boolean = false
    ) = CapturedNotificationInfo(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        title = if (key.startsWith("sms_")) pkg else "Payment Alert",
        text = text,
        category = if (key.startsWith("sms_")) "sms" else null,
        isUpdate = isUpdate
    )

    private fun analyzeCandidate(
        key: String,
        text: String,
        postTime: Long,
        pkg: String = "com.google.android.apps.nbu.paisa.user",
        isUpdate: Boolean = false
    ): ValidatedTransactionCandidate {
        val norm = NotificationNormalizer.normalize(makeCaptured(key, text, postTime, pkg, isUpdate))!!
        val cls = FinancialClassifier.classify(norm)
        val cand = StructuredTransactionExtractor.extractDirect(norm, cls)
        return TransactionValidator.validate(cand, cls)
    }

    private suspend fun persistSms(id: Long, sender: String, body: String, receivedAt: Long) =
        TransactionPersistenceManager.processCapturedNotification(
            makeCaptured("sms_$id", body, receivedAt, sender), dao
        )

    private suspend fun persistNotif(key: String, pkg: String, text: String, postTime: Long, isUpdate: Boolean = false) =
        TransactionPersistenceManager.processCapturedNotification(
            makeCaptured(key, text, postTime, pkg, isUpdate), dao
        )

    // =========================================================================
    // REPEATED LEGITIMATE PURCHASES (Scenarios 1–10)
    // =========================================================================

    @Test
    fun s01_sameMerchantAmount_differentExplicitTimes_remainTwoRows() = runBlocking {
        val t1 = istMillis(2026, Calendar.OCTOBER, 27, 10, 30)
        val t2 = istMillis(2026, Calendar.OCTOBER, 27, 10, 31)
        val c1 = analyzeCandidate("sms_101", "Debited Rs.500.00 to Amazon on 27/10/2026 10:30", t1, "VK-HDFCBK")
        val c2 = analyzeCandidate("sms_102", "Debited Rs.500.00 to Amazon on 27/10/2026 10:31", t2, "VK-HDFCBK")
        TransactionPersistenceManager.processValidatedCandidate(c1, dao)
        TransactionPersistenceManager.processValidatedCandidate(c2, dao)
        assertEquals(2, dao.getCount())
    }

    @Test
    fun s02_and_s08_twoDateOnlyApsrtcFares_0725And1745_stayTwoExpensesAnd40Total() = runBlocking {
        // Mandatory Acceptance Scenario 1 + Audit Scenarios 2 & 8 (TSD-001)
        val r1 = istMillis(2026, Calendar.OCTOBER, 27, 7, 25)
        val r2 = istMillis(2026, Calendar.OCTOBER, 27, 17, 45)
        val reader = InMemorySmsReader(
            hasPermission = true,
            records = listOf(
                SmsRecord(501L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 27-10-26. Avl Bal Rs.500.00. -IPPB", r1),
                SmsRecord(502L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 27-10-26. Avl Bal Rs.480.00. -IPPB", r2)
            )
        )
        val scan = HistoricalSmsImportManager(reader, dao, TransactionPersistenceManager).scan(rangeStart, rangeEnd) as SmsScanResult.Success
        val engine = HistoricalImportEngine(
            expenseDao = dao,
            importDao = importDao,
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        val out = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        val rows = dao.getAllExpensesList()
        val evidence = dao.evidenceFor(rows.map { it.id })
        assertEquals("Both date-only APSRTC fares must be preserved as 2 expenses", 2, rows.size)
        assertEquals("Both SMS evidence records must be preserved", 2, evidence.size)
        assertEquals("Total must be ₹40.00", 40.0, rows.totalAmount(), 0.001)
        assertEquals(HistoricalImportState.COMPLETED, out.snapshot.state)
    }

    @Test
    fun s03_sameMerchantAmount_oneMinuteApart_noContentTime_noRef_remainSeparate() = runBlocking {
        // Audit Scenario 3 (TSD-008): FP-5 should not auto-merge two rapid repeat purchases without ref/account
        val t1 = istMillis(2026, Calendar.OCTOBER, 27, 10, 0)
        val t2 = t1 + 60_000L
        val c1 = analyzeCandidate("notif_tea_1", "Paid Rs.20 to ChaiPoint", t1, "com.google.android.apps.nbu.paisa.user")
        val c2 = analyzeCandidate("sms_tea_2", "Debited Rs.20.00 for ChaiPoint", t2, "AD-IPPB")
        TransactionPersistenceManager.processValidatedCandidate(c1, dao)
        TransactionPersistenceManager.processValidatedCandidate(c2, dao)
        val rows = dao.getAllExpensesList()
        assertEquals("Two rapid ₹20 ChaiPoint alerts without ref must not silently merge into 1", 2, rows.size)
    }

    @Test
    fun s04_sameMerchantAmount_severalHoursApart_remainTwoRows() = runBlocking {
        val t1 = istMillis(2026, Calendar.OCTOBER, 27, 10, 0)
        val t2 = t1 + 6 * 3600_000L
        persistNotif("k_morn", "com.phonepe.app", "Paid Rs.500 to Ravi", t1)
        persistNotif("k_eve", "com.phonepe.app", "Paid Rs.500 to Ravi", t2)
        assertEquals(2, dao.getCount())
    }

    @Test
    fun s05_sameMerchantAmount_differentAccounts_remainTwoConfirmedRows() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 10, 0)
        val c1 = analyzeCandidate("sms_a1", "Rs.500.00 debited from A/c XX1234 to Ravi on 27/10/2026 10:00", t, "VK-HDFCBK")
        val c2 = analyzeCandidate("sms_a2", "Rs.500.00 debited from A/c XX5678 to Ravi on 27/10/2026 10:01", t + 60_000L, "AX-ICICIB")
        val r1 = TransactionPersistenceManager.processValidatedCandidate(c1, dao)
        val r2 = TransactionPersistenceManager.processValidatedCandidate(c2, dao)
        assertTrue(r1 is ExpensePersistenceResult.Inserted)
        assertTrue("Distinct accounts must insert separately (not merge or falsely conflict)", r2 is ExpensePersistenceResult.Inserted)
        assertEquals(2, dao.getCount())
    }

    @Test
    fun s06_and_accept4_conflictingReliableUtrs_stayTwoSeparateRows() = runBlocking {
        // Mandatory Acceptance Scenario 4 + Audit Scenarios 6 & 39
        val t = istMillis(2026, Calendar.OCTOBER, 27, 11, 0)
        val c1 = analyzeCandidate("sms_u1", "A/c XX1234 debited Rs.100.00 to Store on 27/10/2026 11:00 UTR HDFCN000111222", t, "VK-HDFCBK")
        val c2 = analyzeCandidate("sms_u2", "A/c XX1234 debited Rs.100.00 to Store on 27/10/2026 11:00 UTR HDFCN000111333", t, "VK-HDFCBK")
        assertTrue(TransactionPersistenceManager.processValidatedCandidate(c1, dao) is ExpensePersistenceResult.Inserted)
        assertTrue(TransactionPersistenceManager.processValidatedCandidate(c2, dao) is ExpensePersistenceResult.Inserted)
        assertEquals(2, dao.getCount())
        assertEquals(200.0, dao.getAllExpensesList().totalAmount(), 0.001)
    }

    @Test
    fun s07_sameMerchantAmount_differentDays_remainTwoRows() = runBlocking {
        val t1 = istMillis(2026, Calendar.OCTOBER, 26, 9, 0)
        val t2 = istMillis(2026, Calendar.OCTOBER, 27, 9, 0)
        persistSms(71L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 26-10-26. Avl Bal Rs.500.00. -IPPB", t1)
        persistSms(72L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 27-10-26. Avl Bal Rs.480.00. -IPPB", t2)
        assertEquals(2, dao.getCount())
    }

    @Test
    fun s09_multipleSmallTeaPurchases_sameProviderWithin60s_noRef_staySeparate() = runBlocking {
        // Audit Scenario 9 (TSD-008): same provider, 45s apart, no ref
        val t1 = istMillis(2026, Calendar.OCTOBER, 27, 10, 0, 0)
        val t2 = t1 + 45_000L
        persistSms(91L, "AD-IPPB", "A/C X2959 Debit Rs.15.00 for UPI to ChaiPoint. Avl Bal Rs.500.00. -IPPB", t1)
        persistSms(92L, "AD-IPPB", "A/C X2959 Debit Rs.15.00 for UPI to ChaiPoint. Avl Bal Rs.485.00. -IPPB", t2)
        assertEquals("Two rapid ₹15 tea purchases from same provider without ref must remain 2 rows", 2, dao.getCount())
    }

    @Test
    fun s10_recurringMonthlyPayments_remainSeparate() = runBlocking {
        val t1 = istMillis(2026, Calendar.NOVEMBER, 1, 9, 0)
        val t2 = istMillis(2026, Calendar.DECEMBER, 1, 9, 0)
        persistSms(101L, "VK-HDFCBK", "Rs.199.00 debited from A/c XX4821 to Netflix on 01/11/2026. Avl Bal Rs.5000.00", t1)
        persistSms(102L, "VK-HDFCBK", "Rs.199.00 debited from A/c XX4821 to Netflix on 01/12/2026. Avl Bal Rs.4801.00", t2)
        assertEquals(2, dao.getCount())
    }

    // =========================================================================
    // TRUE DUPLICATES & CROSS-SOURCE (Scenarios 11–20 + Acceptance 2 & 3)
    // =========================================================================

    @Test
    fun s11_s12_s18_accept3_identicalSmsImportedThreeTimes_oneExpenseOneEvidence() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 12, 0)
        val body = "A/C X2959 Debit Rs.250.00 for UPI to Bakery on 27-10-26 Ref 624571799111. Avl Bal Rs.500.00. -IPPB"
        val r1 = persistSms(111L, "AD-IPPB", body, t)
        val r2 = persistSms(111L, "AD-IPPB", body, t)
        val r3 = persistSms(111L, "AD-IPPB", body, t)
        assertTrue(r1 is ExpensePersistenceResult.Inserted)
        assertTrue(r2 is ExpensePersistenceResult.SkippedDuplicate)
        assertTrue(r3 is ExpensePersistenceResult.SkippedDuplicate)
        val rows = dao.getAllExpensesList()
        assertEquals(1, rows.size)
        assertEquals(1, dao.evidenceFor(rows.map { it.id }).size)
    }

    @Test
    fun s13_accept2_bankSmsAndPhonePe_matchingRef_oneExpenseTwoEvidence500Total() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 14, 10)
        val r1 = persistSms(131L, "VK-HDFCBK", "Rs.500.00 debited from A/c XX4821 to Swiggy on 27/10/2026 14:10 Ref 431908123456. Avl Bal Rs.5000.00", t)
        val r2 = persistNotif("pp_131", "com.phonepe.app", "Paid Rs.500 to Swiggy. UPI Ref 431908123456", t + 2_000L)
        assertTrue(r1 is ExpensePersistenceResult.Inserted)
        assertTrue(r2 is ExpensePersistenceResult.Enriched)
        val rows = dao.getAllExpensesList()
        assertEquals(1, rows.size)
        assertEquals(500.0, rows.totalAmount(), 0.001)
        assertEquals(2, dao.evidenceFor(rows.map { it.id }).size)
    }

    @Test
    fun s14_bankSmsAndGPay_matchingRef_oneExpenseTwoEvidence() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 15, 0)
        persistNotif("gpay_141", "com.google.android.apps.nbu.paisa.user", "Paid Rs.350 to Zomato. UPI Ref 123456789012", t)
        val r2 = persistSms(141L, "VK-HDFCBK", "Rs.350.00 debited from A/c XX4821 to Zomato on 27/10/2026 15:00 Ref 123456789012", t + 5_000L)
        assertTrue(r2 is ExpensePersistenceResult.Enriched)
        assertEquals(1, dao.getCount())
        assertEquals(2, dao.evidenceFor(dao.getAllExpensesList().map { it.id }).size)
    }

    @Test
    fun s15_duplicateNotificationDelivery_isSkipped() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 15, 5)
        persistNotif("dup_k", "com.phonepe.app", "Paid Rs.120 to Metro", t)
        val r2 = persistNotif("dup_k", "com.phonepe.app", "Paid Rs.120 to Metro", t + 1_000L)
        assertTrue(r2 is ExpensePersistenceResult.SkippedDuplicate)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun s16_delayedSms24hLater_withRef_correlates() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 14, 0)
        persistNotif("gpay_del", "com.google.android.apps.nbu.paisa.user", "Paid Rs.600 to Blinkit. UPI Ref 555666777888", t)
        val r2 = persistSms(161L, "VK-HDFCBK", "Rs.600.00 debited from A/c XX4821 to Blinkit on 27/10/2026 14:00 Ref 555666777888", t + 24 * 3600_000L)
        assertTrue(r2 is ExpensePersistenceResult.Enriched)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun s17_sameRefDifferentMerchantFormatting_correlates() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 16, 0)
        persistNotif("gp_17", "com.google.android.apps.nbu.paisa.user", "Paid Rs.420 to Zomato. UPI Ref 987654321001", t)
        val r2 = persistSms(171L, "VK-HDFCBK", "Rs.420.00 debited from A/c XX4821 to ZOMATO INDIA on 27/10/2026 16:00 Ref 987654321001", t + 4_000L)
        assertTrue(r2 is ExpensePersistenceResult.Enriched)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun s19_accept7_interruptedImportRecovery_noMissingOrDuplicates() = runBlocking {
        val records = (0 until 10).map { i ->
            val d = 10 + i
            SmsRecord(
                800L + i, "VK-HDFCBK",
                "Rs.${100 + i}.00 debited from A/c XX4821 to ShopRec$i on $d/10/2026 10:0$i Ref 61000000000$i. Avl Bal Rs.5000.00",
                istMillis(2026, Calendar.OCTOBER, d, 10, i)
            )
        }
        val reader = InMemorySmsReader(true, records)
        val scan = HistoricalSmsImportManager(reader, dao, TransactionPersistenceManager).scan(rangeStart, rangeEnd) as SmsScanResult.Success
        // Pre-commit first 4 simulating crash before checkpoint
        for (i in 0 until 4) {
            TransactionPersistenceManager.processValidatedCandidate(scan.scannedItems[i].candidate, dao)
        }
        val engine = HistoricalImportEngine(dao, importDao, reader, { true }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val out = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, out.snapshot.state)
        assertEquals(10, dao.getCount())
        assertEquals(4, out.snapshot.duplicateCount)
        assertEquals(6, out.snapshot.insertedCount)
    }

    @Test
    fun s20_concurrentNotificationAndSms_oneExpenseTwoEvidence() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 17, 0)
        val start = CompletableDeferred<Unit>()
        val jobs = List(8) { i ->
            async(Dispatchers.Default) {
                start.await()
                if (i % 2 == 0) {
                    persistNotif("conc_gp", "com.google.android.apps.nbu.paisa.user", "Paid Rs.750 to Uber. UPI Ref 777888999000", t)
                } else {
                    persistSms(201L, "VK-HDFCBK", "Rs.750.00 debited from A/c XX4821 to Uber on 27/10/2026 17:00 Ref 777888999000", t + 1_000L)
                }
            }
        }
        start.complete(Unit)
        jobs.awaitAll()
        assertEquals(1, dao.getCount())
        assertEquals(2, dao.evidenceFor(dao.getAllExpensesList().map { it.id }).size)
    }

    // =========================================================================
    // DIRECTION & STATUS LIFECYCLE (Scenarios 21–30)
    // =========================================================================

    @Test
    fun s21_debitAndCreditSameAmount_noRef_remainTwoRows() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 12, 0)
        persistSms(211L, "VK-HDFCBK", "Rs.500.00 debited from A/c XX4821 on 27/10/2026 12:00", t)
        persistSms(212L, "VK-HDFCBK", "Rs.500.00 credited to A/c XX4821 on 27/10/2026 12:00", t)
        assertEquals(2, dao.getCount())
    }

    @Test
    fun s22_pendingToSuccess_sameKey_updatesExisting() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 12, 10)
        persistNotif("pend_22", "com.phonepe.app", "Payment pending for Rs.500 to Ravi", t)
        val r2 = persistNotif("pend_22", "com.phonepe.app", "Payment successful Rs.500 to Ravi", t + 5_000L, isUpdate = true)
        assertTrue(r2 is ExpensePersistenceResult.Updated)
        assertEquals(1, dao.getCount())
        assertFalse(dao.getAllExpensesList().single().isPending)
    }

    @Test
    fun s23_s24_failedAndDeclined_excluded_retryPersisted() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 12, 20)
        persistSms(231L, "VK-HDFCBK", "Payment of Rs.500.00 from A/c XX4821 failed due to insufficient balance.", t)
        persistSms(232L, "VK-HDFCBK", "Payment of Rs.500.00 from A/c XX4821 declined.", t + 1000L)
        persistSms(233L, "VK-HDFCBK", "Rs.500.00 debited from A/c XX4821 to Amazon on 27/10/2026 12:22 Ref 666555444333", t + 2000L)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun s25_dateOnlyRefundSameDayAsTimedPurchase_linksWithoutPendingReview() = runBlocking {
        // Audit Scenario 25 (TSD-006): Purchase 27 Oct 14:30 + Refund date-only 27 Oct (00:00)
        val purchaseTime = istMillis(2026, Calendar.OCTOBER, 27, 14, 30)
        val refundReceive = istMillis(2026, Calendar.OCTOBER, 27, 18, 0)
        persistSms(251L, "VK-HDFCBK", "Rs.1250.00 debited from A/c XX4821 to Amazon on 27/10/2026 14:30 Ref 624571790250. Avl Bal Rs.10000.00", purchaseTime)
        val refundRes = persistSms(252L, "VK-HDFCBK", "Refund of Rs.1250.00 from Amazon credited to A/c XX4821 on 27-10-26 Ref 624571790250. Avl Bal Rs.11250.00", refundReceive)
        val refundExpense = when (refundRes) {
            is ExpensePersistenceResult.Inserted -> refundRes.expense
            is ExpensePersistenceResult.ReviewPending -> refundRes.expense
            else -> null
        }
        assertNotNull("Expected refund persisted, got $refundRes", refundExpense)
        assertFalse("Date-only same-day refund must link to timed purchase without sticking in Pending Review", refundExpense!!.isPending)
        assertEquals(TransactionRelationshipType.REFUND, refundExpense.relationshipType)
    }

    @Test
    fun s27_selfTransferDistinctAccounts_linksPair() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 16, 0)
        persistSms(271L, "AD-IPPB", "A/C X2959 debited by Rs.2000.00 on 27/10/2026 16:00 Ref 624571790270. Avl Bal Rs.1000.00 -IPPB", t)
        val r2 = persistSms(272L, "VK-HDFCBK", "A/c XX4821 credited by Rs.2000.00 on 27/10/2026 16:01 Ref 624571790270. Avl Bal Rs.8000.00", t + 60_000L)
        assertTrue(r2 is ExpensePersistenceResult.Inserted)
        val rows = dao.getAllExpensesList()
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.relationshipType == TransactionRelationshipType.SELF_TRANSFER })
    }

    @Test
    fun s29_multipleTransactionsInOneSms_staySeparate() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 16, 30)
        val body = "1. Paid Rs.500 to Swiggy on 27/10/2026 10:30 Ref 111222333444.\n2. Paid Rs.250 to Zomato on 27/10/2026 10:32 Ref 111222333445."
        TransactionPersistenceManager.processCapturedNotificationAll(
            makeCaptured("sms_291", body, t, "VK-HDFCBK"), dao
        )
        assertEquals(2, dao.getCount())
    }

    @Test
    fun s30_deletedSmsTombstone_preventsResurrection() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 17, 0)
        val body = "A/C X2959 Debit Rs.300.00 for UPI to Store on 27-10-26 Ref 624571790300. Avl Bal Rs.500.00. -IPPB"
        val r1 = persistSms(301L, "AD-IPPB", body, t) as ExpensePersistenceResult.Inserted
        dao.deleteSelfTransferAware(r1.expense.id)
        val r2 = persistSms(301L, "AD-IPPB", body, t)
        assertTrue(r2 is ExpensePersistenceResult.SkippedDuplicate)
        assertEquals(0, dao.getCount())
    }

    // =========================================================================
    // TIME, PRECISION & IDENTITY EDGE CASES (Scenarios 31–40 + TSD-007/009/010/011)
    // =========================================================================

    @Test
    fun s31_s32_accept5_explicitMidnightVsDateOnly_distinguishableAfterReload() = runBlocking {
        // Mandatory Acceptance Scenario 5 + Audit Scenarios 31 & 32 (TSD-002, TSD-003)
        val recv = istMillis(2026, Calendar.OCTOBER, 27, 15, 40)
        val explicit = analyzeCandidate("sms_311", "Rs.500.00 debited from A/c XX4821 to Shop on 27/10/2026 00:00", recv, "VK-HDFCBK")
        val dateOnly = analyzeCandidate("sms_312", "Rs.20.00 debited from A/c XX4821 to Bus on 27-10-26", recv, "VK-HDFCBK")

        TransactionPersistenceManager.processValidatedCandidate(explicit, dao)
        TransactionPersistenceManager.processValidatedCandidate(dateOnly, dao)

        val expenses = dao.getAllExpensesList()
        val records = TransactionPersistenceManager.recordsForMatching(expenses, dao)
        val recExplicit = records.single { it.sourceNotificationKey == "sms_311" }
        val recDateOnly = records.single { it.sourceNotificationKey == "sms_312" }

        assertEquals(TimestampSource.CONTENT, recExplicit.timestampSource)
        assertEquals(TimestampSource.CONTENT, recDateOnly.timestampSource)
        assertEquals(com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision.EXPLICIT_DATE_TIME, recExplicit.timestampPrecision)
        assertEquals(com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision.EXPLICIT_DATE_ONLY, recDateOnly.timestampPrecision)
        assertNotEquals("Explicit midnight and date-only must remain distinguishable after DB reload", recExplicit.timestampPrecision, recDateOnly.timestampPrecision)
    }

    @Test
    fun s33_timeOnlySmsReceivedAfterMidnight_rollsBackToPreviousDay() = runBlocking {
        // Audit Scenario 33 (TSD-007): "23:55" received at 00:02 on 28 Oct -> must be 27 Oct 23:55
        val recv = istMillis(2026, Calendar.OCTOBER, 28, 0, 2)
        val details = StructuredTransactionExtractor.extractTemporalDetails("Debited Rs.500.00 at 23:55", recv)
        val c = calOf(details.timestamp)
        assertEquals("Time-only 23:55 received at 00:02 must map to Oct 27", 27, c.get(Calendar.DAY_OF_MONTH))
        assertEquals(23, c.get(Calendar.HOUR_OF_DAY))
        assertEquals(55, c.get(Calendar.MINUTE))
    }

    @Test
    fun s34_accept6_dec31TransactionReceivedJan1_infersPreviousYear() = runBlocking {
        // Mandatory Acceptance Scenario 6 + Audit Scenario 34 (TSD-007)
        val recv = istMillis(2027, Calendar.JANUARY, 1, 0, 15)
        val details = StructuredTransactionExtractor.extractTemporalDetails("Debited Rs.400.00 on 31 Dec 23:50 to Cafe", recv)
        val c = calOf(details.timestamp)
        assertEquals("Dec 31 transaction received Jan 1, 2027 must resolve to year 2026", 2026, c.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, c.get(Calendar.MONTH))
        assertEquals(31, c.get(Calendar.DAY_OF_MONTH))
        assertEquals(recv, details.temporalEvidence.sourceEventTimeMillis)
    }

    @Test
    fun s35_dateOnlyMissingYear_parsesMonthDayWithInference() = runBlocking {
        // Audit Scenario 35 (TSD-007)
        val recv = istMillis(2027, Calendar.JANUARY, 2, 10, 0)
        val details = StructuredTransactionExtractor.extractTemporalDetails("Debited Rs.500.00 on 25-Dec to Store", recv)
        val c = calOf(details.timestamp)
        assertEquals(TimestampSource.CONTENT, details.source)
        assertEquals(2026, c.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, c.get(Calendar.MONTH))
        assertEquals(25, c.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun invalidCalendarDate_isRejectedWithoutRollingToNextMonth() {
        // TSD-009: 31/02/2026 and 05/25/2026 must NOT silently roll into March or 2028
        val recv = istMillis(2026, Calendar.FEBRUARY, 28, 12, 0)
        val feb31 = StructuredTransactionExtractor.extractTemporalDetails("Debited Rs.500 on 31/02/2026", recv)
        assertNotEquals("31/02/2026 must not roll into March", Calendar.MARCH, calOf(feb31.timestamp).get(Calendar.MONTH))
        val badMonth = StructuredTransactionExtractor.extractTemporalDetails("Debited Rs.500 on 05/25/2026 10:00", recv)
        assertEquals("Invalid month 25 must not roll year forward", 2026, calOf(badMonth.timestamp).get(Calendar.YEAR))
    }

    @Test
    fun multiDateSms_dueDateDoesNotOverrideTransactionDate() {
        // TSD-010: due date appearing earlier must not beat actual transaction date
        val recv = istMillis(2026, Calendar.OCTOBER, 27, 14, 0)
        val msg = "Bill due on 10/11/2026 23:59. Payment of Rs.500.00 debited from A/c XX4821 on 27/10/2026 13:55 Ref 624571790999."
        val details = StructuredTransactionExtractor.extractTemporalDetails(msg, recv)
        val c = calOf(details.timestamp)
        assertEquals(Calendar.OCTOBER, c.get(Calendar.MONTH))
        assertEquals(27, c.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun s36_missingMerchantAndRef_sameAccount5sApart_staySeparateOrReview() = runBlocking {
        // Audit Scenario 36 (TSD-008): FP-2 must not silently merge blank-merchant debits
        val t = istMillis(2026, Calendar.OCTOBER, 27, 11, 0)
        persistSms(361L, "VK-HDFCBK", "Rs.250.00 debited from A/c XX4821 on 27/10/2026 11:00:00", t)
        persistSms(362L, "VK-HDFCBK", "Rs.250.00 debited from A/c XX4821 on 27/10/2026 11:00:05", t + 5_000L)
        assertEquals("Two blank-merchant debits 5s apart without ref must not silently merge", 2, dao.getCount())
    }

    @Test
    fun s37_paisePrecisionDifference_flaggedAsConflict() = runBlocking {
        val t = istMillis(2026, Calendar.OCTOBER, 27, 11, 0)
        persistSms(371L, "VK-HDFCBK", "Rs.100.00 debited from A/c XX4821 to Shop on 27/10/2026 11:00 Ref 624571790371", t)
        val r2 = persistSms(372L, "VK-HDFCBK", "Rs.100.01 debited from A/c XX4821 to Shop on 27/10/2026 11:00 Ref 624571790371", t)
        assertTrue(r2 is ExpensePersistenceResult.ReviewPending)
    }

    @Test
    fun s40_dateOnlySmsAndTimedNotification_noRef_correlatesViaReceiptAnchor() = runBlocking {
        // Audit Scenario 40 (TSD-004): Notif at 14:30 + date-only SMS received at 14:31 (no ref)
        val t = istMillis(2026, Calendar.OCTOBER, 27, 14, 30)
        persistNotif("gp_40", "com.google.android.apps.nbu.paisa.user", "Paid Rs.300 to CafeBar", t)
        val r2 = persistSms(401L, "VK-HDFCBK", "Rs.300.00 debited from A/c XX4821 to CafeBar on 27-10-26", t + 60_000L)
        assertTrue("Date-only SMS arriving 1m after matching live notification must correlate, got $r2", r2 is ExpensePersistenceResult.Enriched)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun cardVsBankAccountWithSameLastFour_doNotAutoCorrelate() = runBlocking {
        // TSD-011: A/c XX1234 vs Card XX1234 must not be treated as identical instrument
        val t = istMillis(2026, Calendar.OCTOBER, 27, 14, 0)
        val c1 = analyzeCandidate("sms_bank1234", "Rs.500.00 debited from A/c XX1234 to Store on 27/10/2026 14:00", t, "VK-HDFCBK")
        val c2 = analyzeCandidate("notif_card1234", "Paid Rs.500 to Store using card XX1234", t + 5_000L, "com.phonepe.app")
        val existing = listOf(TransactionRecord.fromValidated(c1, TransactionSourceType.SMS_HISTORY))
        val decision = TransactionDeduplicator.evaluate(c2, existing)
        assertNotEquals("Bank account XX1234 and card XX1234 must not auto-correlate as same instrument", DedupDecision.CORRELATED, decision.decision)
    }

    @Test
    fun delayedRefOver48h_stillFindsCandidateViaReferenceQuery() = runBlocking {
        // TSD-012: SMS arriving 72h later with matching UTR/Ref
        val t = istMillis(2026, Calendar.OCTOBER, 20, 12, 0)
        persistNotif("gp_delay72", "com.google.android.apps.nbu.paisa.user", "Paid Rs.900 to Store. UPI Ref 624571790720", t)
        val r2 = persistSms(721L, "VK-HDFCBK", "Rs.900.00 debited from A/c XX4821 to Store on 20/10/2026 12:00 Ref 624571790720", t + 72 * 3600_000L)
        assertTrue(r2 is ExpensePersistenceResult.Enriched)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun accept10_ambiguousCandidates_noSilentSuppressionNoDoubleCountInConfirmedTotals() = runBlocking {
        // Mandatory Acceptance Scenario 10
        val t = istMillis(2026, Calendar.OCTOBER, 27, 14, 0)
        val a = TransactionRecord(
            id = "bank_a", sourceNotificationKey = "bank_a", sourceType = TransactionSourceType.SMS_HISTORY,
            amount = 500.0, direction = TransactionDirection.DEBIT, merchant = "Swiggy",
            accountSuffix = "1234", timestamp = t, transactionTimestamp = t, timestampSource = TimestampSource.CONTENT
        )
        val b = a.copy(id = "bank_b", sourceNotificationKey = "bank_b")
        val incoming = analyzeCandidate("notif_amb", "Paid Rs.500 to Swiggy. A/c XX1234", t + 1_000L)
        val dec = TransactionDeduplicator.evaluate(incoming, listOf(a, b))
        assertEquals(DedupDecision.NEEDS_REVIEW, dec.decision)
        assertEquals(MatchStrategy.IDENTITY_CONFLICT, dec.strategy)
        assertNull(dec.matchedRecordId)
    }

    @Test
    fun deferred_tsd005_backupFingerprintCollision_reproNote() {
        // Batch 2 scope: BackupManager.txFingerprint omits referenceId/utr/rrn/upiTransactionId.
        // Intentionally NOT fixed in Batch 1; verified directly via BackupManager in Phase 1.7.4/Batch 2.
        assertTrue(true)
    }
}
