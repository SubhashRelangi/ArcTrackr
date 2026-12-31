package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Budget
import com.subhashrelangi.arctrackr.engine.analytics.*
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.notification.DailyDigestEvaluator
import com.subhashrelangi.arctrackr.engine.notification.WeeklySummaryEvaluator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Stage10ReturnTest {
    private val dao = FakeExpenseDao()
    private val manager = TransactionPersistenceManager
    private val time = 1794639600000L
    private val purchase = "A/c XX1234 debited by INR 1250.75 to Croma. UPI Ref 431908123456"
    private fun refund(amount: String, utr: String) =
        "Refund of INR $amount credited to your A/c XX1234 from Croma. Original UPI Ref 431908123456. UTR $utr"
    private suspend fun post(key: String, text: String, delay: Long = 0) {
        manager.processCapturedNotification(
            CapturedNotificationInfo("VK-HDFCBK", key, time + delay, text = text), dao
        )
    }

    private suspend fun totals(spent: Double, income: Double = 0.0) {
        val summary = AnalyticsManager(dao).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(spent, summary.totalExpenses, 0.0)
        assertEquals(income, summary.totalIncome, 0.0)
        assertEquals(spent, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Debit"), 0.0)
        assertEquals(income, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Credit"), 0.0)
        val budget = BudgetManager(FakeBudgetDao(), dao).calculateBudgetProgress(
            Budget(name = "Monthly", amountLimit = 2000.0), dao.getAllExpensesList(), emptyList(), time
        )
        assertEquals(spent, budget.spent, 0.0)
    }

    @Test fun partialReturnsUseDistinctUtrsAndStopAtPurchaseAmount() = runBlocking {
        post("sale", purchase)
        post("first", refund("200.25", "501234567891"), 3 * 86400000L)
        val rows = dao.getAllExpensesList()
        val sale = rows.single { it.type == "Debit" }
        val credit = rows.single { it.type == "Credit" }
        assertNotNull(sale.relationshipId)
        assertEquals(sale.relationshipId, credit.relationshipId)
        assertEquals("REFUND", credit.relationshipType)
        assertEquals(sale.categoryId, credit.categoryId)
        assertEquals(1250.75, sale.amount, 0.0)
        totals(1050.50)
        post("second", refund("1050.50", "501234567892"), 4 * 86400000L)
        post("sms_42", refund("1050.50", "501234567892"), 4 * 86400000L + 500)
        assertEquals(3, dao.getCount())
        totals(0.0)
        post("extra", refund("0.01", "501234567893"), 5 * 86400000L)
        assertEquals(1, dao.getAllExpensesList().count { it.isPending })
        totals(0.0)
    }

    @Test fun creditedReversalOnReusedKeyDoesNotReplacePurchase() = runBlocking {
        post("same", purchase)
        val text = "UPI reversal INR 1250.75 credited to your A/c XX1234. UPI Ref 431908123456"
        repeat(2) { post("same", text, 5000) }
        assertEquals(2, dao.getCount())
        assertEquals("REVERSAL", dao.getAllExpensesList().single { it.type == "Credit" }.relationshipType)
        totals(0.0)
    }

    @Test fun conflictingAccountCannotCreateSelfTransferOrOffset() = runBlocking {
        post("sale", purchase)
        post("different", refund("1250.75", "501234567891").replace("1234 from", "9999 from"), 1000)
        val rows = dao.getAllExpensesList()
        assertTrue(rows.single { it.type == "Credit" }.isPending)
        assertNull(rows.single { it.type == "Debit" }.relationshipId)
        totals(1250.75)
    }

    @Test fun unmatchedReturnIsReviewableAndSalaryStaysIncome() = runBlocking {
        post("unmatched", refund("200.25", "501234567891"))
        assertTrue(dao.getAllExpensesList().single().isPending)
        post("salary", "Salary INR 45000 credited to your A/c XX1234. UTR 598765432101", 5000)
        totals(0.0, 45000.0)
    }

    @Test fun newestFirstSmsImportMatchesOlderPurchaseAndReplaysSafely() = runBlocking {
        val inbox = InMemorySmsReader(hasPermission = true, records = listOf(
            SmsRecord(22, "VK-HDFCBK", refund("250.75", "501234567891"), time + 5000),
            SmsRecord(21, "VK-HDFCBK", purchase, time)
        ))
        val importer = HistoricalSmsImportManager(inbox, dao, manager)
        repeat(2) {
            val preview = importer.scan(0, Long.MAX_VALUE) as SmsScanResult.Success
            assertEquals(0.0, preview.totalCreditAmount, 0.0)
            val result = importer.importTransactions(preview) as SmsImportResult.Success
            assertEquals(0.0, result.totalIncomeImported, 0.0)
            assertEquals(2, dao.getCount())
            totals(1000.0)
        }
    }

    @Test fun concurrentPartialRefundsCannotExceedOriginal() = runBlocking {
        post("sale", purchase)
        listOf("501234567891", "501234567892").map { id ->
            async(Dispatchers.Default) { post(id, refund("800.00", id), 1000) }
        }.awaitAll()
        val credits = dao.getAllExpensesList().filter { it.type == "Credit" }
        assertEquals(2, credits.size)
        assertEquals(1, credits.count { it.isPending })
        totals(450.75)
    }

    @Test fun returnAffectsPostingDayAndOriginalCategory() = runBlocking {
        post("sale", purchase)
        val later = time + 86400000L
        post("credit", refund("250.75", "501234567891"), later - time)
        val rows = dao.getAllExpensesList()
        val daily = DailyDigestEvaluator.evaluateDailySummary(rows, referenceTimeMillis = later)
        assertEquals(-250.75, daily.totalSpent, 0.0)
        val weekly = WeeklySummaryEvaluator.evaluateWeeklySummary(rows, referenceTimeMillis = later)
        assertEquals(1000.0, weekly.totalSpent, 0.0)
        val monthly = BudgetManager(FakeBudgetDao(), dao).calculateBudgetProgress(
            Budget(name = "Shopping", categoryId = "shopping", amountLimit = 2000.0), rows, emptyList(), time
        )
        assertEquals(1000.0, monthly.spent, 0.0)
        val report = AnalyticsManager(dao).getAnalyticsReport(AnalyticsDateRange.ALL_TIME)
        assertEquals(1000.0, report.categoryBreakdown.single().totalAmount, 0.0)
        assertEquals(1000.0, report.monthlyTrends.single().totalExpenses, 0.0)
        assertEquals(1, report.summary.expenseCount)
        assertEquals(0, report.summary.incomeCount)
    }

    @Test fun ambiguousReversalDoesNotBecomeAnImportedDebit() = runBlocking {
        val inbox = InMemorySmsReader(hasPermission = true, records = listOf(
            SmsRecord(30, "VK-HDFCBK", "Payment of ₹500 reversed for txn 882910", time)
        ))
        val importer = HistoricalSmsImportManager(inbox, dao, manager)
        val preview = importer.scan(0, Long.MAX_VALUE) as SmsScanResult.Success
        importer.importTransactions(preview)
        // Phase 1.8.7: Never becomes a confirmed Debit; recoverable pending Review item with type='Unknown' is safe.
        val rows = dao.getAllExpensesList()
        assertTrue("Ambiguous reversal must never become Debit or confirmed entry: $rows", rows.all { it.isPending && it.type == "Unknown" })
        assertEquals(0.0, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Debit"), 0.0)
        assertEquals(0.0, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Credit"), 0.0)
    }

    @Test fun refundWithoutAPurchaseReferenceCannotMatchByAmountAlone() = runBlocking {
        post("sale", purchase)
        post("refund", "Refund of INR 1250.75 credited to your A/c XX1234 from Croma", 5000)
        assertTrue(dao.getAllExpensesList().single { it.type == "Credit" }.isPending)
        totals(1250.75)
    }

    @Test fun bankCreditAndDetailedRefundCollapseInEitherOrder() = runBlocking {
        post("sale", purchase)
        val bank = "INR 250.75 credited to your A/c XX1234. UTR 501234567891"
        post("sms_501", bank, 1000)
        post("detailed", refund("250.75", "501234567891"), 1500)
        assertEquals(2, dao.getCount())
        totals(1000.0)
        post("second", refund("250.75", "501234567892"), 2500)
        post("sms_502", bank.replace("501234567891", "501234567892"), 2900)
        assertEquals(3, dao.getCount())
        totals(749.25)
    }

    @Test fun multipleOriginalsWithSameReferenceRequireReview() = runBlocking {
        post("sale", purchase)
        val first = dao.getAllExpensesList().single()
        val other = dao.insert(first.copy(id = 0, notificationKey = "another")).toInt()
        dao.saveEvidence(dao.evidenceFor(listOf(first.id)).single().copy(expenseId = other, sourceKey = "another"))
        post("refund", refund("250.75", "501234567891"), 1500)
        assertTrue(dao.getAllExpensesList().single { it.type == "Credit" }.isPending)
        totals(2501.50)
    }
}
