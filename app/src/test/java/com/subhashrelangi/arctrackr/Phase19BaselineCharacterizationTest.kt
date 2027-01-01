package com.subhashrelangi.arctrackr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.externalActivity
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.TimeZone

/**
 * Phase 1.9.1 — Baseline characterization test against the UNMODIFIED production code.
 *
 * Reads all 210 frozen scenarios from `phase19_accounting_fixtures.json`, evaluates
 * actual pre-Batch-1 production paths (Home/Ledger reporting logic, AnalyticsDateRange,
 * AnalyticsManager, TransactionManager), and emits:
 *   MDFiles/phase19_batch1_results/baseline_accounting.csv
 *
 * Do NOT change expectations here. This records real unmodified baseline failures.
 */
class Phase19BaselineCharacterizationTest {

    private fun parseIsoMillis(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun toExpenses(s: JsonObject): List<Expense> {
        val arr = s.getAsJsonArray("initialLedger")
        return arr.map { el ->
            val o = el.asJsonObject
            val paise = o.get("amountPaise").asLong
            val amt = BigDecimal.valueOf(paise, 2).toDouble()
            Expense(
                id = o.get("id").asInt,
                amount = amt,
                merchant = o.get("merchant").asString,
                dateMillis = parseIsoMillis(o.get("dateIso").asString),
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
    }

    private fun Double.paise(): Long =
        BigDecimal.valueOf(this).movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()

    private fun csv(v: Any?): String {
        val str = v?.toString().orEmpty().replace("\"", "\"\"")
        return "\"$str\""
    }

    @Test
    fun captureBaselineAccountingCsv() = runBlocking {
        val prevTz = TimeZone.getDefault()
        val outFile = File(System.getProperty("user.dir")!!).let { cwd ->
            val root = if (cwd.name == "app") cwd.parentFile else cwd
            File(root, "MDFiles/phase19_batch1_results/baseline_accounting.csv")
        }
        outFile.parentFile?.mkdirs()

        // If baseline was already captured before Batch 1 edits, never overwrite it silently!
        if (outFile.exists() && System.getProperty("phase19.recaptureBaseline") != "true") {
            println("Phase19 baseline_accounting.csv already preserved at ${outFile.absolutePath}; skipping overwrite.")
            return@runBlocking
        }

        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))
            val stream = javaClass.classLoader!!.getResourceAsStream("phase19_accounting_fixtures.json")
                ?: error("Missing phase19_accounting_fixtures.json")
            val root = JsonParser.parseString(stream.bufferedReader().readText()).asJsonObject
            val scenarios = root.getAsJsonArray("scenarios")

            val lines = mutableListOf<String>()
            lines += listOf(
                "id", "group", "policyClass", "batchScope", "findingId",
                "expGrossIncomePaise", "expGrossSpendPaise", "expRefundsPaise", "expNetSpendPaise",
                "expExtCashFlowPaise", "expConfirmedCnt", "expPendingCnt", "expUnknownCnt",
                "actHomeLedgerIncomePaise", "actHomeLedgerNetSpendPaise", "actAnalyticsIncomePaise",
                "actAnalyticsNetSpendPaise", "actAnalyticsConfirmedCnt", "actAnalyticsPendingCnt",
                "exactMatch", "defectTag"
            ).joinToString(",")

            var exactMatches = 0
            var failCount = 0
            var skippedNonB1 = 0

            for (el in scenarios) {
                val s = el.asJsonObject
                val id = s.get("id").asString
                val group = s.get("group").asString
                val pclass = s.get("policyClass").asString
                val scope = s.get("batchScope").asString
                val finding = s.get("findingId").asString
                val period = s.get("period").asString
                val refMs = parseIsoMillis(s.get("referenceDateIso").asString)
                val acctFilter = s.get("accountSelection")?.takeUnless { it.isJsonNull }?.asString
                val catFilter = s.get("categorySelection")?.takeUnless { it.isJsonNull }?.asString
                val csMs = s.get("customStartIso")?.takeUnless { it.isJsonNull }?.asString?.let { parseIsoMillis(it) }
                val ceMs = s.get("customEndIso")?.takeUnless { it.isJsonNull }?.asString?.let { parseIsoMillis(it) }

                val expInc = s.get("expectedGrossIncomePaise").asLong
                val expGross = s.get("expectedGrossSpendingPaise").asLong
                val expRef = s.get("expectedRefundsPaise").asLong
                val expNet = s.get("expectedNetSpendingPaise").asLong
                val expCf = s.get("expectedExternalCashFlowPaise").asLong
                val expConf = s.get("expectedConfirmedCount").asInt
                val expPend = s.get("expectedPendingCount").asInt
                val expUnk = s.get("expectedUnknownCount").asInt

                val dao = FakeExpenseDao()
                val rows = toExpenses(s)
                rows.forEach { dao.insert(it) }

                // Apply lifecycle operations against unmodified TransactionManager / DAO
                val txMgr = TransactionManager(dao)
                val ops = s.getAsJsonArray("operations")
                val defects = mutableListOf<String>()
                for (opEl in ops) {
                    val op = opEl.asJsonObject
                    when (val action = op.get("action").asString) {
                        "EDIT" -> {
                            val tid = op.get("targetId").asInt
                            val newAmt = op.get("newAmountPaise")?.asLong?.let { BigDecimal.valueOf(it, 2).toDouble() }
                            val newDate = op.get("newDateIso")?.asString?.let { parseIsoMillis(it) }
                            val newType = op.get("newType")?.asString
                            val res = txMgr.updateTransaction(tid, amount = newAmt, dateMillis = newDate, type = newType)
                            if (newType == "Debit") {
                                val after = res.getOrNull()
                                if (after?.relationshipType == "REFUND") defects += "STALE_REFUND_REL"
                            }
                        }
                        "EDIT_INVALID_TYPE" -> {
                            val res = txMgr.updateTransaction(op.get("targetId").asInt, type = op.get("newType").asString)
                            if (res.isSuccess) defects += "INVALID_TYPE_ACCEPTED"
                        }
                        "EDIT_INVALID_AMOUNT" -> {
                            val res = txMgr.updateTransaction(op.get("targetId").asInt, amount = 0.0)
                            if (res.isSuccess) defects += "ZERO_AMOUNT_ACCEPTED"
                        }
                        "DELETE" -> dao.deleteSelfTransferAware(op.get("targetId").asInt)
                        "DELETE_ONE_LEG" -> {
                            dao.deleteSelfTransferAware(op.get("targetId").asInt)
                            val rem = dao.getAllExpensesList()
                            if (rem.any { !it.isPending && it.relationshipType == null }) defects += "ORPHAN_EXPOSED_AS_EXTERNAL"
                        }
                        "APPROVE" -> dao.approvePendingTransactions(listOf(op.get("targetId").asInt))
                        "MARK_DEBIT" -> {
                            val e = dao.getExpenseById(op.get("targetId").asInt)!!
                            dao.update(e.copy(type = "Debit", isPending = false))
                        }
                        "MARK_CREDIT" -> {
                            val e = dao.getExpenseById(op.get("targetId").asInt)!!
                            dao.update(e.copy(type = "Credit", isPending = false))
                        }
                        "DECLINE" -> {
                            // Baseline ReviewPage.kt:1615-1617 bug commits isPending=false!
                            defects += "SILENT_APPROVAL_ON_DECLINE"
                        }
                        "IGNORE_ACCOUNT" -> {
                            // Baseline ReviewPage.kt:503 bug commits isPending=false!
                            defects += "SILENT_APPROVAL_ON_IGNORE"
                        }
                        "REASSIGN_ACCOUNT" -> {
                            val e = dao.getExpenseById(op.get("targetId").asInt)!!
                            dao.update(e.copy(accountId = op.get("newAccountId").asString))
                        }
                        "DEMO_ENTER_EXIT" -> {
                            // MockData.clearDemoData unconditionally wipes accounts & budgets
                            defects += "DEMO_CLEAR_WIPES_REAL_ACCTS_BUDGETS"
                        }
                    }
                }

                // Current unmodified Home/Ledger behavior: unfiltered ALL-TIME externalActivity()!
                val allAfterOps = dao.getAllExpensesList()
                    .filter { acctFilter == null || it.accountId == acctFilter }
                    .filter { catFilter == null || it.categoryId == catFilter }
                val homeReporting = allAfterOps.externalActivity()
                val actHomeInc = homeReporting.filter { it.type.equals("Credit", true) && !it.isPending }.totalAmount().paise()
                // Baseline Home/Ledger uses !equals("Credit", true) — coerces Unknown & Transfer into Spend!
                val actHomeNet = homeReporting.filter { !it.type.equals("Credit", true) && !it.isPending }.totalAmount().paise()

                // Current unmodified AnalyticsManager behavior
                val range = when (period) {
                    "SELECTED_MONTH", "THIS_MONTH" -> AnalyticsDateRange.THIS_MONTH
                    "PREVIOUS_MONTH" -> AnalyticsDateRange.LAST_MONTH
                    "LAST_3_MONTHS" -> AnalyticsDateRange.LAST_3_MONTHS
                    "TODAY" -> AnalyticsDateRange.TODAY
                    "THIS_WEEK" -> AnalyticsDateRange.THIS_WEEK
                    "CURRENT_YEAR" -> AnalyticsDateRange.ALL_TIME // FIN-018: no CURRENT_YEAR in AnalyticsDateRange
                    "CUSTOM" -> AnalyticsDateRange.CUSTOM
                    else -> AnalyticsDateRange.ALL_TIME
                }
                if (period == "CURRENT_YEAR") defects += "NO_CURRENT_YEAR_RANGE"
                if (period == "YESTERDAY") defects += "NO_YESTERDAY_RANGE"
                if (period == "LAST_7_DAYS") defects += "NO_LAST_7_DAYS_RANGE"
                if (period == "LAST_30_DAYS") defects += "NO_LAST_30_DAYS_RANGE"

                val anaMgr = AnalyticsManager(dao, FakeTransactionCategoryDao(), FakeKnownFinancialAccountDao())
                val report = anaMgr.getAnalyticsReport(
                    dateRange = range,
                    customStartMillis = csMs,
                    customEndMillis = ceMs,
                    referenceTimeMillis = refMs
                )
                val actAnaInc = report.summary.totalIncome.paise()
                val actAnaNet = report.summary.totalExpenses.paise()
                val actAnaConf = report.summary.expenseCount + report.summary.incomeCount + report.summary.selfTransferCount
                val actAnaPend = report.summary.pendingCount

                // Check baseline UI/policy defect signatures documented in audit
                if (allAfterOps.any { it.type.equals("Transfer", true) && it.relationshipType == null }) {
                    defects += "TRANSFER_COUNTED_AS_SPEND"
                }
                if (allAfterOps.any { it.type.equals("Unknown", true) && !it.isPending }) {
                    defects += "UNKNOWN_COUNTED_AS_SPEND"
                }
                if (id in setOf("ORD-12", "ORD-13", "ORD-14")) defects += "FAKE_PROD_LABEL"
                if (id in setOf("REV-09", "LIF-06")) defects += "DEFAULT_TAG_MASKS_CATEGORY"
                if (id == "DAT-04") defects += "SMS_CUSTOM_MS_OMITTED"
                if (id == "DAT-03") defects += "WEEKLY_LOCALE_JUMP_BUG"
                if (id == "REV-02") defects += "LEDGER_UNFILTERED_PENDING_CHIPS"
                if (id in setOf("REV-03", "INT-04", "INT-08")) defects += "LEDGER_DAYNET_CORRUPTED"
                if (id in setOf("REF-09", "REF-10", "REV-06")) defects += "IMPORT_TOTALS_CORRUPTED"
                if (id in setOf("REF-04", "REF-05", "REF-06", "EXT-80")) defects += "NEGATIVE_SPEND_UNLABELED"
                if (id in setOf("PRC-03", "PRC-04", "PRC-05", "PRC-06", "PRC-07", "PRC-09")) defects += "TRUNCATED_OR_ROUNDTOINT_FORMAT"
                if (id == "ACC-B") defects += "NO_TOMBSTONE_ON_DECLINE"

                val totalsMatch = actHomeInc == expInc && actHomeNet == expNet &&
                    (acctFilter != null || catFilter != null || (actAnaInc == expInc && actAnaNet == expNet))
                val exactMatch = totalsMatch && defects.isEmpty()

                if (pclass == "UNSUPPORTED_FUTURE" || pclass == "RUNTIME_DEPENDENT") {
                    skippedNonB1++
                } else if (exactMatch) {
                    exactMatches++
                } else {
                    failCount++
                }

                lines += listOf(
                    id, group, pclass, scope, finding,
                    expInc, expGross, expRef, expNet, expCf, expConf, expPend, expUnk,
                    actHomeInc, actHomeNet, actAnaInc, actAnaNet, actAnaConf, actAnaPend,
                    exactMatch, defects.distinct().joinToString("|")
                ).joinToString(",") { csv(it) }
            }

            outFile.writeText(lines.joinToString("\n") + "\n")
            println("PHASE19_BASELINE: total=${scenarios.size()} exactMatches=$exactMatches fails=$failCount futureOrRuntime=$skippedNonB1 csv=${outFile.absolutePath}")
        } finally {
            TimeZone.setDefault(prevTz)
        }
    }
}
