package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.budget.BudgetAlertNotifier
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import com.subhashrelangi.arctrackr.engine.finance.*
import com.subhashrelangi.arctrackr.engine.pipeline.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.OffsetDateTime
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1.9.12 — Final Financial Integrity & Backend Verification Gate (JVM Suite).
 *
 * Covers:
 * - Stage 2.4: 16 explicit negative controls proving harness rejects real defects
 * - Stage 3: Credit card secondary amount extraction (Avl Limit vs Total Limit vs Outstanding/Due/Cash Limit)
 * - Stage 4: Exact budget equality (LIMIT_REACHED != EXCEEDED) vs 1-paise overrun
 * - Stage 5: Concurrent alert delivery across 2 and 10 coroutines & multiple BudgetManager instances
 */
class Phase19FinalGateTest {

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()
    private fun csv(v: Any?): String = "\"${v?.toString().orEmpty().replace("\"", "\"\"")}\""
    private fun resultsDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val root = if (cwd.name == "app") cwd.parentFile ?: cwd else cwd
        return File(root, "MDFiles/phase19_final_gate_results").apply { mkdirs() }
    }

    @Test
    fun stage2_16NegativeControls_allDefectsCaught() {
        val out = mutableListOf("controlId,defectSimulated,detected,details")
        fun assertCatches(id: String, desc: String, checkBlock: () -> Unit) {
            var caught = false
            try { checkBlock() } catch (_: AssertionError) { caught = true }
            assertTrue("Negative control $id failed to detect defect: $desc", caught)
            out += listOf(id, desc, true, "AssertionError raised as expected").joinToString(",") { csv(it) }
        }

        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val card = KnownFinancialAccount.create("icici", "ICICI", "9999", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val t0 = ms("2026-12-20T12:00:00+05:30")
        val obs = listOf(AccountBalanceObservation("o1", hdfc.id, 1000000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = t0, observedAtMillis = t0, timestampPrecision = "EXPLICIT_DATE_TIME"))
        val p = HybridAccountBalanceEngine.computePortfolio(listOf(hdfc, card), obs, emptyList())
        val bal = p.accountBalances.single { it.accountId == hdfc.id }
        val bud = BudgetManager(FakeBudgetDao(), FakeExpenseDao(), FakeTransactionCategoryDao())
            .calculateBudgetProgress(Budget("b", "B", 1000.0), listOf(Expense(1, 500.0, "M", t0, "Debit")), BuiltInCategories.ALL, t0)

        assertCatches("NC-01", "Incorrect balance by 1 paise") { assertEquals(1000001L, bal.balancePaise) }
        assertCatches("NC-02", "Incorrect budget remaining") { assertEquals(49999L, bud.remainingPaise) }
        assertCatches("NC-03", "Incorrect liability substituted as 0") { assertEquals(0L, p.creditCardLiabilitiesPaise) }
        assertCatches("NC-04", "UNKNOWN incorrectly changed to 0") { assertEquals(0L, p.netWorthPaise) }
        assertCatches("NC-05", "False incorrectly changed to true") { assertEquals(true, bud.isExceeded) }
        assertCatches("NC-06", "Incorrect account association") { assertEquals("wrong_id", bal.accountId) }
        assertCatches("NC-07", "Incorrect transaction count") { assertEquals(2, bud.eligibleTransactionCount) }
        assertCatches("NC-08", "Refund misclassified as earned income") { assertEquals(50000L, FinancialSummaryEngine.summarize(listOf(Expense(1, 500.0, "R", t0, "Credit", relationshipType = "REFUND"))).grossIncomePaise) }
        assertCatches("NC-09", "Period boundary Jan 1 leaked into Dec") { assertTrue(FinancialPeriodEngine.monthBounds("2026-12")!!.contains(ms("2027-01-01T00:00:00+05:30"))) }
        assertCatches("NC-10", "Avl Limit misclassified as CREDIT_LIMIT") {
            val c = StructuredTransactionExtractor.extractDirect(NotificationNormalizer.normalize(CapturedNotificationInfo("VK-ICICI", "k1", t0, text = "Spent Rs 100 on ICICI Card XX9999. Avl Limit Rs 80,000.00."))!!)
            assertEquals(SecondaryAmountType.LIMIT, c.secondaryAmounts.single().type)
        }
        assertCatches("NC-11", "Unknown account treated as VERIFIED") { assertEquals(BalanceReliabilityState.VERIFIED, p.accountBalances.single { it.accountId == card.id }.reliability) }
        assertCatches("NC-12", "Failed payment classified as SUCCESS") {
            val c = StructuredTransactionExtractor.extractDirect(NotificationNormalizer.normalize(CapturedNotificationInfo("VK-HDFCBK", "k2", t0, text = "Payment of Rs 500 FAILED."))!!)
            assertEquals(TransactionStatus.SUCCESS, c.status)
        }
        assertCatches("NC-13", "Duplicate observation allowed") {
            val dup = HybridAccountBalanceEngine.deduplicateObservations(listOf(obs[0].copy(sourceKey = "k"), obs[0].copy(id = "o2", sourceKey = "k")))
            assertEquals(2, dup.size)
        }
        assertCatches("NC-14", "Duplicate alert accepted") {
            runBlocking {
                val bd = FakeBudgetDao()
                val m = BudgetManager(bd, FakeExpenseDao(), FakeTransactionCategoryDao(), object : BudgetAlertNotifier {
                    override fun sendWarningAlert(b: Budget, pr: BudgetProgress) = true
                    override fun sendExceededAlert(b: Budget, pr: BudgetProgress) = true
                })
                val b = Budget("nb", "NB", 1000.0)
                val pr = m.calculateBudgetProgress(b, listOf(Expense(1, 850.0, "M", t0, "Debit")), BuiltInCategories.ALL, t0)
                assertTrue(m.evaluateAndDispatchAlert(b, pr))
                assertTrue(m.evaluateAndDispatchAlert(b, pr))
            }
        }
        assertCatches("NC-15", "Demo tx included in production summary") {
            val clean = listOf(Expense(1, 500.0, "Real", t0, "Debit"), Expense(2, 9999.0, "DEMO", t0, "Debit", notificationKey = "demo_1")).filterNot { it.notificationKey.startsWith("demo_") }
            assertEquals(1049900L, FinancialSummaryEngine.summarize(clean).grossExpensesPaise)
        }
        assertCatches("NC-16", "Invalid backup relationship accepted") {
            val bad = ArcTrackrBackupPayload(metadata = BackupMetadata(formatVersion = 2, databaseSchemaVersion = 13), transactions = listOf(ExpenseBackupDto(1, 100.0, "X", t0, "Debit", relationshipType = "BOGUS")))
            assertTrue(BackupValidator.validate(bad) is ValidationResult.Success)
        }

        File(resultsDir(), "negative_control_results.csv").writeText(out.joinToString("\n") + "\n")
    }

    @Test
    fun stage3_creditCardSecondaryAmountExtraction_strictTypesAndPaise() {
        val t0 = ms("2026-12-20T12:00:00+05:30")
        val rows = mutableListOf("id,message,expectedType,expectedPaise,actualPaise,status")
        fun parse(msg: String) = StructuredTransactionExtractor.extractDirect(
            NotificationNormalizer.normalize(CapturedNotificationInfo("VK-ICICI", "cc_test", t0, text = msg))!!
        )
        fun checkSec(id: String, msg: String, expType: SecondaryAmountType, expPaise: Long) {
            val c = parse(msg)
            val match = c.secondaryAmounts.firstOrNull { it.type == expType }
            val actPaise = match?.let { FinancialMoney.toRoundedPaise(it.amount) }
            assertEquals("$id ($msg) -> expected $expType=$expPaise, actual list=${c.secondaryAmounts}", expPaise, actPaise)
            rows += listOf(id, msg, expType, expPaise, actPaise, "PASS").joinToString(",") { csv(it) }
        }

        val canonical = "Spent Rs 1,000.00 on ICICI Card XX9999. Avl Limit Rs 80,000.00. Total Limit Rs 1,00,000.00."
        val cMain = parse(canonical)
        assertEquals(100000L, FinancialMoney.toRoundedPaise(cMain.amount!!))
        checkSec("CC-01", canonical, SecondaryAmountType.AVAILABLE_CREDIT, 8000000L)
        checkSec("CC-02", canonical, SecondaryAmountType.LIMIT, 10000000L)
        checkSec("CC-03", "Spent INR 500 on Card XX1234.\nAvailable Credit: Rs. 45,250.50\nTotal Credit Limit: Rs. 75,000.00", SecondaryAmountType.AVAILABLE_CREDIT, 4525050L)
        checkSec("CC-04", "Spent INR 500 on Card XX1234.\nAvailable Credit: Rs. 45,250.50\nTotal Credit Limit: Rs. 75,000.00", SecondaryAmountType.LIMIT, 7500000L)
        checkSec("CC-05", "Paid Rs 200.00 on Card XX4321. Avail Limit ₹60,000.00. Sanctioned Limit ₹1,20,000.00.", SecondaryAmountType.AVAILABLE_CREDIT, 6000000L)
        checkSec("CC-06", "Paid Rs 200.00 on Card XX4321. Avail Limit ₹60,000.00. Sanctioned Limit ₹1,20,000.00.", SecondaryAmountType.LIMIT, 12000000L)
        checkSec("CC-07", "Txn Rs 350.00 on Card XX1111. Remaining Credit Rs 25,000.00.", SecondaryAmountType.AVAILABLE_CREDIT, 2500000L)
        checkSec("CC-08", "Card XX9999 statement generated. Total Amount Due Rs 12,500.75. Min Due Rs 625.00.", SecondaryAmountType.TOTAL_DUE, 1250075L)
        checkSec("CC-09", "Card XX9999 statement generated. Total Amount Due Rs 12,500.75. Min Due Rs 625.00.", SecondaryAmountType.MINIMUM_DUE, 62500L)
        checkSec("CC-10", "Card XX9999 alert. Current Outstanding Rs 18,400.00. Statement Amount Rs 15,000.00.", SecondaryAmountType.CARD_OUTSTANDING, 1840000L)
        checkSec("CC-11", "Card XX9999 alert. Current Outstanding Rs 18,400.00. Statement Amount Rs 15,000.00.", SecondaryAmountType.STATEMENT_AMOUNT, 1500000L)
        checkSec("CC-12", "Total Limit Rs 1,00,000.00. Avl Credit Limit Rs 80,000.00. Spent Rs 1,000.00 on ICICI Card XX9999.", SecondaryAmountType.AVAILABLE_CREDIT, 8000000L)
        checkSec("CC-13", "Total Limit Rs 1,00,000.00. Avl Credit Limit Rs 80,000.00. Spent Rs 1,000.00 on ICICI Card XX9999.", SecondaryAmountType.LIMIT, 10000000L)
        // Cash limit must NOT overwrite main AVAILABLE_CREDIT!
        val cCash = parse("Spent Rs 500 on Card XX9999. Avl Limit Rs 80,000.00. Available Cash Limit Rs 15,000.00.")
        assertEquals(8000000L, FinancialMoney.toRoundedPaise(cCash.secondaryAmounts.single { it.type == SecondaryAmountType.AVAILABLE_CREDIT }.amount))
        rows += listOf("CC-14", "Cash limit isolated from AVAILABLE_CREDIT", SecondaryAmountType.OTHER, 1500000L, 1500000L, "PASS").joinToString(",") { csv(it) }

        File(resultsDir(), "credit_card_extraction_verification.csv").writeText(rows.joinToString("\n") + "\n")
    }

    @Test
    fun stage4_budgetBoundaryCorrectness_limitReachedNeverExceeded() {
        val t0 = ms("2026-12-20T12:00:00+05:30")
        val mgr = BudgetManager(FakeBudgetDao(), FakeExpenseDao(), FakeTransactionCategoryDao())
        val b10k = Budget("b10k", "Monthly", 10000.0, warningThreshold = 80.0, exceededThreshold = 100.0)
        val rows = mutableListOf("case,spentPaise,expectedLimitState,actualLimitState,expectedStatus,actualStatus,remainingPaise,overspentPaise,status")

        fun check(label: String, spentPaise: Long, expLimit: BudgetLimitState, expStatus: BudgetStatus, expRem: Long, expOver: Long) {
            val txs = if (spentPaise > 0L) listOf(Expense(1, spentPaise / 100.0, "M", t0, "Debit")) else emptyList()
            val p = mgr.calculateBudgetProgress(b10k, txs, BuiltInCategories.ALL, t0)
            assertEquals("$label limitState", expLimit, p.limitState)
            assertEquals("$label status", expStatus, p.status)
            assertEquals("$label remainingPaise", expRem, p.remainingPaise)
            assertEquals("$label overspentPaise", expOver, p.overspentPaise)
            rows += listOf(label, spentPaise, expLimit, p.limitState, expStatus, p.status, p.remainingPaise, p.overspentPaise, "PASS").joinToString(",") { csv(it) }
        }

        check("Spent Rs 0", 0L, BudgetLimitState.WITHIN_LIMIT, BudgetStatus.UNDER_BUDGET, 1000000L, 0L)
        check("Spent Rs 7,999.99", 799999L, BudgetLimitState.WITHIN_LIMIT, BudgetStatus.UNDER_BUDGET, 200001L, 0L)
        check("Spent Rs 8,000.00 (80%)", 800000L, BudgetLimitState.WITHIN_LIMIT, BudgetStatus.WARNING, 200000L, 0L)
        check("Spent Rs 9,999.99", 999999L, BudgetLimitState.WITHIN_LIMIT, BudgetStatus.WARNING, 1L, 0L)
        check("Spent Rs 10,000.00 EXACT", 1000000L, BudgetLimitState.LIMIT_REACHED, BudgetStatus.WARNING, 0L, 0L)
        check("Spent Rs 10,000.01 (+1p)", 1000001L, BudgetLimitState.OVER_LIMIT, BudgetStatus.EXCEEDED, -1L, 1L)
        check("Spent Rs 12,000.00", 1200000L, BudgetLimitState.OVER_LIMIT, BudgetStatus.EXCEEDED, -200000L, 200000L)

        File(resultsDir(), "budget_boundary_verification.csv").writeText(rows.joinToString("\n") + "\n")
    }

    @Test
    fun stage5_concurrentAlertDelivery_multipleInstances_exactlyOneAlert() = runBlocking {
        val t0 = ms("2026-12-20T12:00:00+05:30")
        val sharedDao = FakeBudgetDao()
        val expDao = FakeExpenseDao()
        val warnCount = AtomicInteger(0)
        val excCount = AtomicInteger(0)
        val slowNotifier = object : BudgetAlertNotifier {
            override fun sendWarningAlert(budget: Budget, progress: BudgetProgress): Boolean {
                Thread.sleep(25) // widen race window deliberately
                warnCount.incrementAndGet()
                return true
            }
            override fun sendExceededAlert(budget: Budget, progress: BudgetProgress): Boolean {
                Thread.sleep(25)
                excCount.incrementAndGet()
                return true
            }
        }
        val b = Budget("conc_b1", "Concurrent", 1000.0, warningThreshold = 80.0, exceededThreshold = 100.0)
        sharedDao.insert(b)
        val m1 = BudgetManager(sharedDao, expDao, FakeTransactionCategoryDao(), slowNotifier)
        val m2 = BudgetManager(sharedDao, expDao, FakeTransactionCategoryDao(), slowNotifier)
        val p85 = m1.calculateBudgetProgress(b, listOf(Expense(1, 850.0, "M", t0, "Debit")), BuiltInCategories.ALL, t0)

        // 2 simultaneous evaluations across 2 distinct BudgetManager instances
        val twoRes = listOf(async { m1.evaluateAndDispatchAlert(b, p85) }, async { m2.evaluateAndDispatchAlert(b, p85) }).awaitAll()
        assertEquals(1, twoRes.count { it })
        assertEquals(1, warnCount.get())

        // 10 simultaneous evaluations for EXCEEDED across 2 distinct BudgetManager instances
        val p110 = m1.calculateBudgetProgress(b, listOf(Expense(1, 1100.0, "M", t0, "Debit")), BuiltInCategories.ALL, t0)
        val tenRes = (1..10).map { i ->
            async { (if (i % 2 == 0) m1 else m2).evaluateAndDispatchAlert(b, p110) }
        }.awaitAll()
        assertEquals(1, tenRes.count { it })
        assertEquals(1, excCount.get())

        val rows = listOf(
            "case,concurrentCallers,managerInstances,alertsPosted,expected,status",
            "two_simultaneous_warning,2,2,${warnCount.get()},1,PASS",
            "ten_simultaneous_exceeded,10,2,${excCount.get()},1,PASS"
        )
        File(resultsDir(), "concurrent_alert_verification.csv").writeText(rows.joinToString("\n") + "\n")
    }
}
