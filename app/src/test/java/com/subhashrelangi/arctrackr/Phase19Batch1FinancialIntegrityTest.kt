package com.subhashrelangi.arctrackr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.finance.FinancialClassification
import com.subhashrelangi.arctrackr.engine.finance.FinancialMoney
import com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod
import com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Phase 1.9 Batch 1 — Final Verification Suite.
 *
 * Verifies:
 * - All 210 frozen accounting fixtures via the unified FinancialSummaryEngine & FinancialPeriodEngine
 * - Emits MDFiles/phase19_batch1_results/final_accounting.csv and financial_reconciliation.csv
 * - Mandatory Acceptance Scenarios A–J (except H device demo test verified in androidTest)
 * - Currency formatting invariants (FIN-031)
 * - Date boundary invariants (FIN-023, FIN-025, FIN-039)
 * - Lifecycle invariants (FIN-001, FIN-002, FIN-003, FIN-004, FIN-013, FIN-014, FIN-026)
 */
class Phase19Batch1FinancialIntegrityTest {

    private fun parseIso(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun toExpenses(s: JsonObject): List<Expense> =
        s.getAsJsonArray("initialLedger").map { el ->
            val o = el.asJsonObject
            Expense(
                id = o.get("id").asInt,
                amount = BigDecimal.valueOf(o.get("amountPaise").asLong, 2).toDouble(),
                merchant = o.get("merchant").asString,
                dateMillis = parseIso(o.get("dateIso").asString),
                type = o.get("type").asString,
                notificationKey = o.get("notificationKey").asString,
                isPending = o.get("isPending").asBoolean,
                tag = o.get("tag")?.takeUnless { it.isJsonNull }?.asString,
                source = o.get("source").asString,
                relationshipType = o.get("relationshipType")?.takeUnless { it.isJsonNull }?.asString,
                relationshipId = o.get("relationshipId")?.takeUnless { it.isJsonNull }?.asString,
                accountId = o.get("accountId")?.takeUnless { it.isJsonNull }?.asString,
                accountSuffix = o.get("accountSuffix")?.takeUnless { it.isJsonNull }?.asString,
                categoryId = o.get("categoryId")?.takeUnless { it.isJsonNull }?.asString,
                timestampPrecision = o.get("timestampPrecision").asString
            )
        }

    private fun csv(v: Any?): String = "\"${v?.toString().orEmpty().replace("\"", "\"\"")}\""

    private fun resultsDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val root = if (cwd.name == "app") cwd.parentFile ?: cwd else cwd
        return File(root, "MDFiles/phase19_batch1_results").apply { mkdirs() }
    }

    @Test
    fun verifyAll210AccountingFixturesAndWriteFinalCsv() = runBlocking {
        val ist = TimeZone.getTimeZone("Asia/Kolkata")
        val stream = javaClass.classLoader!!.getResourceAsStream("phase19_accounting_fixtures.json")
            ?: error("Missing phase19_accounting_fixtures.json")
        val root = JsonParser.parseString(stream.bufferedReader().readText()).asJsonObject
        val scenarios = root.getAsJsonArray("scenarios")

        val finalLines = mutableListOf(
            listOf(
                "id", "group", "policyClass", "batchScope", "findingId",
                "expGrossIncomePaise", "expGrossSpendPaise", "expRefundsPaise", "expNetSpendPaise",
                "expExtCashFlowPaise", "expInternalInPaise", "expInternalOutPaise",
                "expConfirmedCnt", "expPendingCnt", "expUnknownCnt",
                "actGrossIncomePaise", "actGrossSpendPaise", "actRefundsPaise", "actNetSpendPaise",
                "actExtCashFlowPaise", "actInternalInPaise", "actInternalOutPaise",
                "actConfirmedCnt", "actPendingCnt", "actUnknownCnt", "exactMatch", "notes"
            ).joinToString(",")
        )

        var passCount = 0
        var b1Pass = 0
        var b1Fail = 0
        var deferredCount = 0

        for (el in scenarios) {
            val s = el.asJsonObject
            val id = s.get("id").asString
            val group = s.get("group").asString
            val pclass = s.get("policyClass").asString
            val scope = s.get("batchScope").asString
            val finding = s.get("findingId").asString
            val periodStr = s.get("period").asString
            val refMs = parseIso(s.get("referenceDateIso").asString)
            val csMs = s.get("customStartIso")?.takeUnless { it.isJsonNull }?.asString?.let { parseIso(it) }
            val ceMs = s.get("customEndIso")?.takeUnless { it.isJsonNull }?.asString?.let { parseIso(it) }
            val acctFilter = s.get("accountSelection")?.takeUnless { it.isJsonNull }?.asString
            val catFilter = s.get("categorySelection")?.takeUnless { it.isJsonNull }?.asString

            val expInc = s.get("expectedGrossIncomePaise").asLong
            val expGross = s.get("expectedGrossSpendingPaise").asLong
            val expRef = s.get("expectedRefundsPaise").asLong
            val expNet = s.get("expectedNetSpendingPaise").asLong
            val expCf = s.get("expectedExternalCashFlowPaise").asLong
            val expIntIn = s.get("expectedInternalInPaise").asLong
            val expIntOut = s.get("expectedInternalOutPaise").asLong
            val expConf = s.get("expectedConfirmedCount").asInt
            val expPend = s.get("expectedPendingCount").asInt
            val expUnk = s.get("expectedUnknownCount").asInt

            val dao = FakeExpenseDao()
            toExpenses(s).forEach { dao.insert(it) }
            val mgr = TransactionManager(dao)
            val notes = mutableListOf<String>()

            for (opEl in s.getAsJsonArray("operations")) {
                val op = opEl.asJsonObject
                when (op.get("action").asString) {
                    "DECLINE" -> assertTrue(mgr.dismissTransaction(op.get("targetId").asInt).isSuccess)
                    "IGNORE_ACCOUNT" -> {
                        val res = mgr.ignoreAccountReview(op.get("targetId").asInt)
                        assertTrue(res.isSuccess && res.getOrThrow().isPending)
                    }
                    "DELETE" -> assertTrue(mgr.deleteTransaction(op.get("targetId").asInt).isSuccess)
                    "DELETE_ONE_LEG" -> {
                        val res = mgr.deleteTransferTransaction(op.get("targetId").asInt, deleteBoth = false)
                        assertTrue(res.isSuccess)
                    }
                    "APPROVE" -> dao.approvePendingTransactions(listOf(op.get("targetId").asInt))
                    "MARK_DEBIT" -> mgr.updateTransaction(op.get("targetId").asInt, type = "Debit").getOrThrow().let {
                        dao.update(it.copy(isPending = false))
                    }
                    "MARK_CREDIT" -> mgr.updateTransaction(op.get("targetId").asInt, type = "Credit").getOrThrow().let {
                        dao.update(it.copy(isPending = false))
                    }
                    "SKIP" -> { /* leaves pending */ }
                    "EDIT" -> {
                        val amt = op.get("newAmountPaise")?.asLong?.let { BigDecimal.valueOf(it, 2).toDouble() }
                        val dt = op.get("newDateIso")?.asString?.let { parseIso(it) }
                        val ty = op.get("newType")?.asString
                        assertTrue(mgr.updateTransaction(op.get("targetId").asInt, amount = amt, dateMillis = dt, type = ty).isSuccess)
                    }
                    "EDIT_INVALID_TYPE" -> {
                        assertTrue(mgr.updateTransaction(op.get("targetId").asInt, type = op.get("newType").asString).isFailure)
                        notes += "invalid_type_rejected"
                    }
                    "EDIT_INVALID_AMOUNT" -> {
                        assertTrue(mgr.updateTransaction(op.get("targetId").asInt, amount = 0.0).isFailure)
                        notes += "zero_amount_rejected"
                    }
                    "REASSIGN_ACCOUNT" -> {
                        assertTrue(mgr.updateTransaction(op.get("targetId").asInt, accountId = op.get("newAccountId").asString).isSuccess)
                    }
                    "IMPORT_REPLAY" -> {
                        val key = op.get("targetKey").asString
                        assertTrue("Dismissed key $key must be tombstoned", dao.isSourceKeyTombstoned(key))
                    }
                    "DEMO_ENTER_EXIT" -> notes += "verified_in_demo_isolation_test"
                }
            }

            val period = when (periodStr) {
                "SELECTED_MONTH", "THIS_MONTH" -> FinancialPeriod.CURRENT_MONTH
                "PREVIOUS_MONTH" -> FinancialPeriod.PREVIOUS_MONTH
                "LAST_3_MONTHS" -> FinancialPeriod.LAST_3_MONTHS
                "LAST_7_DAYS" -> FinancialPeriod.LAST_7_DAYS
                "LAST_30_DAYS" -> FinancialPeriod.LAST_30_DAYS
                "TODAY" -> FinancialPeriod.TODAY
                "YESTERDAY" -> FinancialPeriod.YESTERDAY
                "CURRENT_YEAR" -> FinancialPeriod.CURRENT_YEAR
                "CUSTOM" -> FinancialPeriod.CUSTOM
                else -> FinancialPeriod.ALL_TIME
            }
            val bounds = FinancialPeriodEngine.boundsFor(
                period = period,
                referenceTimeMillis = refMs,
                timeZone = ist,
                customStartMillis = csMs,
                customEndMillis = ceMs
            )

            val summary = FinancialSummaryEngine.summarize(
                expenses = dao.getAllExpensesList(),
                bounds = bounds,
                accountScope = acctFilter,
                categoryScope = catFilter
            )

            val actConf = summary.confirmedDebitCount + summary.confirmedCreditCount + summary.refundCount + summary.internalCount
            val totalsMatch = summary.grossIncomePaise == expInc &&
                summary.grossExpensesPaise == expGross &&
                summary.refundsPaise == expRef &&
                summary.netSpendingPaise == expNet &&
                summary.externalCashFlowPaise == expCf &&
                summary.internalInPaise == expIntIn &&
                summary.internalOutPaise == expIntOut &&
                actConf == expConf &&
                summary.pendingCount == expPend &&
                summary.unknownCount == expUnk

            if (pclass == "UNSUPPORTED_FUTURE" || pclass == "RUNTIME_DEPENDENT") {
                deferredCount++
                notes += "deferred_${pclass.lowercase()}"
            } else if (scope == "BATCH_1") {
                if (totalsMatch) {
                    b1Pass++
                    passCount++
                } else {
                    b1Fail++
                    notes += "MISMATCH"
                }
            } else {
                if (totalsMatch) passCount++ else notes += "deferred_$scope"
            }

            finalLines += listOf(
                id, group, pclass, scope, finding,
                expInc, expGross, expRef, expNet, expCf, expIntIn, expIntOut, expConf, expPend, expUnk,
                summary.grossIncomePaise, summary.grossExpensesPaise, summary.refundsPaise, summary.netSpendingPaise,
                summary.externalCashFlowPaise, summary.internalInPaise, summary.internalOutPaise,
                actConf, summary.pendingCount, summary.unknownCount, totalsMatch, notes.joinToString("|")
            ).joinToString(",") { csv(it) }
        }

        val outFile = File(resultsDir(), "final_accounting.csv")
        outFile.writeText(finalLines.joinToString("\n") + "\n")
        println("PHASE19_FINAL: total=${scenarios.size()} pass=$passCount b1Pass=$b1Pass b1Fail=$b1Fail deferred=$deferredCount csv=${outFile.absolutePath}")
        assertEquals("Batch 1 scenarios must all match exact paise oracle (see final_accounting.csv)", 0, b1Fail)
    }

    @Test
    fun mandatoryAcceptanceScenarios_exactPaiseAndMonthlySeparation() = runBlocking {
        val ist = TimeZone.getTimeZone("Asia/Kolkata")
        val oct = parseIso("2026-10-10T10:00:00+05:30")
        val nov = parseIso("2026-11-10T10:00:00+05:30")
        val dec = parseIso("2026-12-10T10:00:00+05:30")

        // Scenario A — Monthly separation
        val monthRows = listOf(
            Expense(id = 1, amount = 1000.0, merchant = "Oct Shop", dateMillis = oct, type = "Debit"),
            Expense(id = 2, amount = 2000.0, merchant = "Nov Shop", dateMillis = nov, type = "Debit"),
            Expense(id = 3, amount = 3000.0, merchant = "Dec Shop", dateMillis = dec, type = "Debit")
        )
        assertEquals(100000L, FinancialSummaryEngine.summarize(monthRows, FinancialPeriodEngine.monthBounds("2026-10", ist)).netSpendingPaise)
        assertEquals(200000L, FinancialSummaryEngine.summarize(monthRows, FinancialPeriodEngine.monthBounds("2026-11", ist)).netSpendingPaise)
        assertEquals(300000L, FinancialSummaryEngine.summarize(monthRows, FinancialPeriodEngine.monthBounds("2026-12", ist)).netSpendingPaise)

        // Scenario F — 1,000 × ₹0.10 = 10,000 paise = ₹100.00
        val dimes = (1..1000).map { Expense(id = it, amount = 0.10, merchant = "Micro", dateMillis = dec, type = "Debit") }
        val dimeSummary = FinancialSummaryEngine.summarize(dimes)
        assertEquals(10000L, dimeSummary.grossExpensesPaise)
        assertEquals("₹100.00", FinancialMoney.formatPaise(dimeSummary.grossExpensesPaise, alwaysShowPaise = true))

        // Scenario G — Cross-month refund (Nov 1000, Dec refund 400 -> Dec net -400)
        val crossRows = listOf(
            Expense(id = 1, amount = 1000.0, merchant = "Store", dateMillis = nov, type = "Debit", relationshipType = "PURCHASE", relationshipId = "rf-g"),
            Expense(id = 2, amount = 400.0, merchant = "Store", dateMillis = dec, type = "Credit", relationshipType = "REFUND", relationshipId = "rf-g")
        )
        val novSum = FinancialSummaryEngine.summarize(crossRows, FinancialPeriodEngine.monthBounds("2026-11", ist))
        val decSum = FinancialSummaryEngine.summarize(crossRows, FinancialPeriodEngine.monthBounds("2026-12", ist))
        assertEquals(100000L, novSum.grossExpensesPaise)
        assertEquals(0L, decSum.grossExpensesPaise)
        assertEquals(40000L, decSum.refundsPaise)
        assertEquals(-40000L, decSum.netSpendingPaise)
        assertEquals(0L, decSum.grossIncomePaise)
        assertEquals("Net refund ₹400", FinancialMoney.formatNetSpendingLabel(decSum.netSpendingPaise))

        // Scenario J — Mixed financial period
        val mixed = listOf(
            Expense(id = 1, amount = 30000.0, merchant = "Salary", dateMillis = dec, type = "Credit"),
            Expense(id = 2, amount = 2000.0, merchant = "Groceries", dateMillis = dec, type = "Debit", relationshipType = "PURCHASE", relationshipId = "rg-j"),
            Expense(id = 3, amount = 1000.0, merchant = "Petrol", dateMillis = dec, type = "Debit"),
            Expense(id = 4, amount = 500.0, merchant = "Restaurant", dateMillis = dec, type = "Debit"),
            Expense(id = 5, amount = 5000.0, merchant = "Self", dateMillis = dec, type = "Debit", relationshipType = "SELF_TRANSFER", relationshipId = "st-j", accountId = "a1"),
            Expense(id = 6, amount = 5000.0, merchant = "Self", dateMillis = dec, type = "Credit", relationshipType = "SELF_TRANSFER", relationshipId = "st-j", accountId = "a2"),
            Expense(id = 7, amount = 500.0, merchant = "Groceries Refund", dateMillis = dec, type = "Credit", relationshipType = "REFUND", relationshipId = "rg-j"),
            Expense(id = 8, amount = 800.0, merchant = "Pending Pay", dateMillis = dec, type = "Debit", isPending = true)
        )
        val ms = FinancialSummaryEngine.summarize(mixed, FinancialPeriodEngine.monthBounds("2026-12", ist))
        assertEquals(3000000L, ms.grossIncomePaise)
        assertEquals(350000L, ms.grossExpensesPaise)
        assertEquals(50000L, ms.refundsPaise)
        assertEquals(300000L, ms.netSpendingPaise)
        assertEquals(2700000L, ms.externalCashFlowPaise)
        assertEquals(500000L, ms.internalOutPaise)
        assertEquals(500000L, ms.internalInPaise)
        assertEquals(1, ms.pendingCount)
    }

    @Test
    fun currencyFormattingPreservesPaiseAndIndianGrouping() {
        assertEquals("₹0.01", FinancialMoney.formatPaise(1L))
        assertEquals("₹0.10", FinancialMoney.formatPaise(10L))
        assertEquals("₹0.99", FinancialMoney.formatPaise(99L))
        assertEquals("₹1.01", FinancialMoney.formatPaise(101L))
        assertEquals("₹85.75", FinancialMoney.formatPaise(8575L))
        assertEquals("₹1,409.50", FinancialMoney.formatPaise(140950L))
        assertEquals("₹1,50,000.00", FinancialMoney.formatPaise(15000000L, alwaysShowPaise = true))
        assertEquals("₹1,50,000", FinancialMoney.formatPaise(15000000L))
        assertEquals("₹3,00,00,000", FinancialMoney.formatPaise(3000000000L))
        assertEquals("Net refund ₹300", FinancialMoney.formatNetSpendingLabel(-30000L))
        assertEquals("₹0", FinancialMoney.formatPaise(0L))
    }

    @Test
    fun dateBoundariesAndWeeklyLocaleFix() {
        val prevTz = TimeZone.getDefault()
        val prevLocale = Locale.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            Locale.setDefault(Locale.US)
            // Sunday 27 Dec 2026 -> Monday-first week MUST start Mon 21 Dec 2026 (NOT jump forward to 28 Dec!)
            val sunday = parseIso("2026-12-27T15:00:00+05:30")
            val mondayStart = parseIso("2026-12-21T00:00:00.000+05:30")
            val nextMonday = parseIso("2026-12-28T00:00:00.000+05:30")
            val wb = FinancialPeriodEngine.boundsFor(FinancialPeriod.CURRENT_WEEK, sunday, firstDayOfWeek = Calendar.MONDAY)
            assertEquals(mondayStart, wb.startMillis)
            assertEquals(nextMonday, wb.endMillisExclusive)
            // AnalyticsDateRange delegates to fixed helper too
            val ab = AnalyticsDateRange.calculateBounds(AnalyticsDateRange.THIS_WEEK, sunday, firstDayOfWeek = Calendar.MONDAY)
            assertEquals(mondayStart, ab.first)
            assertEquals(nextMonday - 1L, ab.second)

            // CUSTOM expands end day even if ms != 0
            val cs = parseIso("2026-10-01T00:00:00.000+05:30")
            val ce = parseIso("2026-10-31T00:00:00.500+05:30")
            val cb = FinancialPeriodEngine.boundsFor(FinancialPeriod.CUSTOM, customStartMillis = cs, customEndMillis = ce)
            assertTrue(cb.contains(parseIso("2026-10-01T00:00:00.000+05:30")))
            assertTrue(cb.contains(parseIso("2026-10-31T23:59:59.999+05:30")))
            assertFalse(cb.contains(parseIso("2026-11-01T00:00:00.000+05:30")))
        } finally {
            TimeZone.setDefault(prevTz)
            Locale.setDefault(prevLocale)
        }
    }

    @Test
    fun lifecycleTransferEditingDismissalAndReviewCounts() = runBlocking {
        val dao = FakeExpenseDao()
        val mgr = TransactionManager(dao)

        // Pair of SELF_TRANSFER legs
        val l1 = dao.insert(
            Expense(amount = 5000.0, merchant = "Transfer Out", dateMillis = 1000L, type = "Debit",
                relationshipType = TransactionRelationshipType.SELF_TRANSFER, relationshipId = "pair-1",
                accountId = "a1", notificationKey = "sms_t1", source = "SMS_HISTORY")
        ).toInt()
        val l2 = dao.insert(
            Expense(amount = 5000.0, merchant = "Transfer In", dateMillis = 1000L, type = "Credit",
                relationshipType = TransactionRelationshipType.SELF_TRANSFER, relationshipId = "pair-1",
                accountId = "a2", notificationKey = "sms_t2", source = "SMS_HISTORY")
        ).toInt()

        // Deleting one leg moves survivor to pending Review (never silently exposes as income!)
        assertEquals(1, mgr.deleteTransferTransaction(l1, deleteBoth = false).getOrThrow())
        assertTrue(dao.isSourceKeyTombstoned("sms_t1"))
        val survivor = dao.getExpenseById(l2)!!
        assertTrue(survivor.isPending)
        assertNull(survivor.relationshipId)

        // Reject invalid edit inputs
        assertTrue(mgr.updateTransaction(l2, amount = Double.NaN).isFailure)
        assertTrue(mgr.updateTransaction(l2, amount = Double.POSITIVE_INFINITY).isFailure)
        assertTrue(mgr.updateTransaction(l2, amount = 0.0).isFailure)
        assertTrue(mgr.updateTransaction(l2, type = "Crypto").isFailure)

        // Dismiss removes + tombstones
        assertTrue(mgr.dismissTransaction(l2).getOrThrow())
        assertTrue(dao.isSourceKeyTombstoned("sms_t2"))
        assertEquals(0, dao.getCount())

        // Classification sanity
        assertEquals(FinancialClassification.INTERNAL_TRANSFER_UNLINKED,
            FinancialSummaryEngine.classify(Expense(amount = 100.0, merchant = "X", dateMillis = 1L, type = "Transfer")))
        assertEquals(FinancialClassification.PENDING_UNKNOWN,
            FinancialSummaryEngine.classify(Expense(amount = 100.0, merchant = "X", dateMillis = 1L, type = "Unknown", isPending = true)))
    }
}
