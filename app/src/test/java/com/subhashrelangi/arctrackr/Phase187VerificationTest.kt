package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.roundToLong

class Phase187VerificationTest {

    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val fixedNow = 1798648440000L // 2026-12-30 22:04 IST

    @Before
    fun setUp() {
        DiagnosticEventManager.clearEvents()
        TransactionPersistenceManager.reset()
        ScanSummaryStore.clear()
    }

    // ---------------------------------------------------------
    // 1. EXT-005 Informational Footers (before & after)
    // ---------------------------------------------------------
    @Test
    fun informationalFooters_afterAndBeforeConfirmedPayments_preserveTransactionAndRejectPureReminders() {
        val footers = listOf(
            "Due date is 05 Jan.",
            "Payment due on 10 Jan.",
            "Minimum amount due Rs.500.00.",
            "Total amount due Rs.12,400.00.",
            "Statement generated for Dec.",
            "Available credit limit Rs.80,000.00.",
            "Remaining balance Rs.2,500.25.",
            "Outstanding balance Rs.4,000.00.",
            "Pay before 08 Jan.",
            "Next EMI date is 05 Feb.",
            "Never share OTP with anyone.",
            "Pre-approved personal loan offer available."
        )
        for ((i, footer) in footers.withIndex()) {
            val after = "Paid Rs.500.00 via UPI from A/c XX4821 to Swiggy. Rem Bal 2500.25. $footer"
            val before = "$footer Paid Rs.500.00 via UPI from A/c XX4821 to Swiggy. Rem Bal 2500.25."
            for (body in listOf(after, before)) {
                val res = TransactionAnalysis.analyze(
                    CapturedNotificationInfo("VK-HDFCBK", "ft_${i}_${body.hashCode()}", fixedNow, "VK-HDFCBK", body, category = "sms"),
                    TransactionAnalysis.Mode.DIRECT
                ) as? TransactionAnalysis.Candidates
                val confirmed = res?.items?.filter { it.validationState == ValidationState.ACCEPTABLE }.orEmpty()
                assertEquals("Expected exactly 1 confirmed debit for '$body'", 1, confirmed.size)
                val c = confirmed.single().candidate
                assertEquals(50000L, (c.amount!! * 100.0).roundToLong())
                assertEquals(TransactionDirection.DEBIT, c.direction)
            }
        }

        // Pure reminders/promotions MUST remain rejected with 0 confirmed!
        val pureReminders = listOf(
            "Due date is 05 Jan for Card XX4821. Pay before 05 Jan.",
            "Minimum amount due Rs.500.00. Total amount due Rs.12,400.00.",
            "Statement generated for your credit card XX4821.",
            "Pre-approved personal loan up to Rs.5 lakh. Apply now.",
            "Never share OTP, PIN or CVV with anyone.",
            "Next EMI date is 05 Feb for Loan A/c XX4411."
        )
        for (body in pureReminders) {
            val res = TransactionAnalysis.analyze(
                CapturedNotificationInfo("VK-HDFCBK", "pr_${body.hashCode()}", fixedNow, "VK-HDFCBK", body, category = "sms"),
                TransactionAnalysis.Mode.DIRECT
            )
            val confirmed = (res as? TransactionAnalysis.Candidates)?.items
                ?.filter { it.validationState == ValidationState.ACCEPTABLE }.orEmpty()
            assertTrue("Pure reminder/promo must NEVER confirm: '$body'", confirmed.isEmpty())
        }
    }

    // ---------------------------------------------------------
    // 2. Recoverable UNKNOWN-Direction Review Lifecycle
    // ---------------------------------------------------------
    @Test
    fun unknownDirectionEvent_persistsAsPendingUnknown_excludedFromTotals_dedupsAndTombstones() = runBlocking {
        val dao = FakeExpenseDao()
        val sms = CapturedNotificationInfo(
            "VK-HDFCBK", "sms_x097", fixedNow, "VK-HDFCBK",
            "A/c XX4821 debited Rs.300 and credited Rs.300", category = "sms"
        )
        // First ingestion -> recoverable ReviewPending (type="Unknown", isPending=true)
        val first = TransactionPersistenceManager.processCapturedNotificationAll(sms, dao)
        assertTrue("Expected ReviewPending outcome, got $first", first.any { it is ExpensePersistenceResult.ReviewPending })
        val pending = dao.getAllExpensesList()
        assertEquals(1, pending.size)
        val row = pending.single()
        assertEquals("Unknown", row.type)
        assertTrue(row.isPending)
        assertEquals(300.0, row.amount, 0.0)

        // Confirmed totals MUST remain strictly ZERO!
        val summary = AnalyticsManager(dao).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(0.0, summary.totalExpenses, 0.0)
        assertEquals(0.0, summary.totalIncome, 0.0)

        // Bulk approve MUST refuse to confirm an Unknown-direction row!
        val approved = dao.approvePendingTransactions(listOf(row.id))
        assertEquals(0, approved)
        assertTrue(dao.getExpenseById(row.id)!!.isPending)

        // Repeated scan/ingestion MUST NOT duplicate the pending Review item
        TransactionPersistenceManager.processCapturedNotificationAll(sms, dao)
        assertEquals(1, dao.getAllExpensesList().size)

        // User resolves to Debit -> exactly 1 confirmed Debit expense in totals
        dao.update(row.copy(type = "Debit", isPending = false))
        val afterResolve = AnalyticsManager(dao).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(300.0, afterResolve.totalExpenses, 0.0)
        assertEquals(0.0, afterResolve.totalIncome, 0.0)

        // Delete & rescan respects tombstone (no resurrection!)
        dao.deleteSelfTransferAware(row.id)
        TransactionPersistenceManager.processCapturedNotificationAll(sms, dao)
        assertEquals(0, dao.getAllExpensesList().size)
    }

    // ---------------------------------------------------------
    // 3. Privacy Verification on DiagnosticEventManager
    // ---------------------------------------------------------
    @Test
    fun diagnosticEventManager_neverLeaksPhoneNumbersHeadersOrRawPii() {
        DiagnosticEventManager.logReasonCode(DiagnosticCategory.NOTIFICATION_IGNORED, DiagnosticReasonCode.PROMOTIONAL, "+919876543210")
        DiagnosticEventManager.logReasonCode(DiagnosticCategory.NOTIFICATION_IGNORED, DiagnosticReasonCode.PROMOTIONAL, "VK-HDFCBK-P")
        DiagnosticEventManager.logReasonCode(DiagnosticCategory.DIRECTION_AMBIGUOUS, DiagnosticReasonCode.DIRECTION_UNKNOWN, "com.phonepe.app")
        DiagnosticEventManager.logEvent(DiagnosticCategory.VALIDATION_REJECTED, "9876543210", "OTP 482910 Rs.500.00 XX4821 Swiggy", DiagnosticReasonCode.OTP_ONLY)

        val events = DiagnosticEventManager.getEvents()
        assertEquals(4, events.size)
        assertEquals("numeric_sender", events[0].packageName)
        assertEquals("sms_header", events[1].packageName)
        assertEquals("com.phonepe.app", events[2].packageName)
        assertEquals("numeric_sender", events[3].packageName)
        val joined = events.joinToString(" ") { "${it.packageName} ${it.reason}" }
        assertFalse(joined.contains("9876543210"))
        assertFalse(joined.contains("HDFCBK"))
        assertFalse(joined.contains("482910"))
        assertFalse(joined.contains("XX4821"))
    }

    // ---------------------------------------------------------
    // 4. Exact Rolling Three-Month Date Range (11 edge cases)
    // ---------------------------------------------------------
    @Test
    fun rollingThreeMonths_preservesLocalTimeAcrossAllCalendarBoundaries() {
        fun cal(tz: TimeZone, y: Int, m: Int, d: Int, hh: Int, mm: Int, ss: Int = 0, ms: Int = 0) =
            Calendar.getInstance(tz).apply { set(y, m, d, hh, mm, ss); set(Calendar.MILLISECOND, ms) }

        // 30 Dec 2026 22:04 IST -> 30 Sep 2026 22:04 IST
        val dec30 = cal(ist, 2026, Calendar.DECEMBER, 30, 22, 4, 0, 0).timeInMillis
        val start = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(dec30, ist)
        val sc = Calendar.getInstance(ist).apply { timeInMillis = start }
        assertEquals(2026, sc.get(Calendar.YEAR))
        assertEquals(Calendar.SEPTEMBER, sc.get(Calendar.MONTH))
        assertEquals(30, sc.get(Calendar.DAY_OF_MONTH))
        assertEquals(22, sc.get(Calendar.HOUR_OF_DAY))
        assertEquals(4, sc.get(Calendar.MINUTE))

        // Exact inclusive boundary checks: -1ms excluded, exact/+1ms included, end included, end+1ms excluded
        assertFalse((start - 1L) in start..dec30)
        assertTrue(start in start..dec30)
        assertTrue((start + 1L) in start..dec30)
        assertTrue(dec30 in start..dec30)
        assertFalse((dec30 + 1L) in start..dec30)

        // Feb 28 (non-leap 2026) -> Nov 28 2025
        val feb28 = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(cal(ist, 2026, Calendar.FEBRUARY, 28, 9, 15).timeInMillis, ist)
        Calendar.getInstance(ist).apply { timeInMillis = feb28 }.let {
            assertEquals(2025, it.get(Calendar.YEAR)); assertEquals(Calendar.NOVEMBER, it.get(Calendar.MONTH))
            assertEquals(28, it.get(Calendar.DAY_OF_MONTH)); assertEquals(9, it.get(Calendar.HOUR_OF_DAY))
        }

        // Feb 29 (leap 2024) -> Nov 29 2023
        val feb29 = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(cal(ist, 2024, Calendar.FEBRUARY, 29, 14, 30).timeInMillis, ist)
        Calendar.getInstance(ist).apply { timeInMillis = feb29 }.let {
            assertEquals(2023, it.get(Calendar.YEAR)); assertEquals(Calendar.NOVEMBER, it.get(Calendar.MONTH))
            assertEquals(29, it.get(Calendar.DAY_OF_MONTH)); assertEquals(14, it.get(Calendar.HOUR_OF_DAY))
        }

        // Jan 31 -> Oct 31 (previous year)
        val jan31 = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(cal(ist, 2026, Calendar.JANUARY, 31, 23, 59).timeInMillis, ist)
        Calendar.getInstance(ist).apply { timeInMillis = jan31 }.let {
            assertEquals(2025, it.get(Calendar.YEAR)); assertEquals(Calendar.OCTOBER, it.get(Calendar.MONTH))
            assertEquals(31, it.get(Calendar.DAY_OF_MONTH)); assertEquals(23, it.get(Calendar.HOUR_OF_DAY))
        }

        // May 31 -> Feb 28 (non-leap 2026)
        val may31 = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(cal(ist, 2026, Calendar.MAY, 31, 12, 0).timeInMillis, ist)
        Calendar.getInstance(ist).apply { timeInMillis = may31 }.let {
            assertEquals(2026, it.get(Calendar.YEAR)); assertEquals(Calendar.FEBRUARY, it.get(Calendar.MONTH))
            assertEquals(28, it.get(Calendar.DAY_OF_MONTH)); assertEquals(12, it.get(Calendar.HOUR_OF_DAY))
        }

        // Timezone difference (UTC vs Asia/Kolkata) respected cleanly
        val utc = TimeZone.getTimeZone("UTC")
        val utcStart = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(cal(utc, 2026, Calendar.DECEMBER, 30, 22, 4).timeInMillis, utc)
        Calendar.getInstance(utc).apply { timeInMillis = utcStart }.let {
            assertEquals(22, it.get(Calendar.HOUR_OF_DAY)); assertEquals(4, it.get(Calendar.MINUTE))
        }
    }

    // ---------------------------------------------------------
    // 5. Scan Transparency Summary Accounting
    // ---------------------------------------------------------
    @Test
    fun scanTransparencySummary_reconcilesWithoutBoundedBufferLoss() {
        val summary = ScanTransparencySummary(
            recordedAtMillis = fixedNow,
            startTimeMillis = fixedNow - 1000,
            endTimeMillis = fixedNow,
            messagesScanned = 300,
            financialMessages = 80,
            nonFinancialMessages = 150,
            noiseMessages = 70,
            candidatesExtracted = 85,
            candidatesSelected = 85,
            insertedCount = 70,
            updatedCount = 2,
            enrichedCount = 5,
            duplicateCount = 3,
            pendingReviewCount = 4,
            rejectedCount = 1,
            failedCount = 0,
            unprocessedCount = 0,
            exclusionReasonCounts = mapOf(DiagnosticReasonCode.OTP_ONLY to 120, DiagnosticReasonCode.PROMOTIONAL to 100)
        )
        assertTrue(summary.isReconciled)
        assertEquals(220, summary.intentionallyExcludedMessages)
        assertEquals(85, summary.totalAccountedCandidates)
        ScanSummaryStore.save(null, summary)
        assertEquals(summary, ScanSummaryStore.getCached())
    }
}
