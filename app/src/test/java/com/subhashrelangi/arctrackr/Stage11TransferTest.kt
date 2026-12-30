package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.notification.DailyDigestEvaluator
import com.subhashrelangi.arctrackr.engine.notification.SmartPromptEvaluator
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Stage11TransferTest {
    private val dao = FakeExpenseDao()
    private val time = 1794639600000L
    private val debit = "HDFC Bank A/c XX1234 debited by INR 4200 towards your ICICI Credit Card XX9876 bill payment. UTR 431908123456"
    private val credit = "Payment of INR 4200 received towards your ICICI Credit Card XX9876. UTR 431908123456"
    private val sale = "INR 4200 spent on ICICI Credit Card XX9876 at Croma. UTR 431908123455"
    private val repo = KnownFinancialAccountRepository(FakeKnownFinancialAccountDao())
    private val bank = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234")
    private val card = KnownFinancialAccount.create("icici", "ICICI Bank", "9876", InstrumentType.CARD)

    init {
        repo.upsert(bank)
        repo.upsert(card)
    }

    private suspend fun post(text: String, key: String, sender: String = "VK-ICICIB") {
        TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo(sender, key, time, text = text), dao, KnownFinancialAccountMatcher(repo)
        )
    }

    private suspend fun totals(spent: Double, income: Double = 0.0) {
        val rows = dao.getAllExpensesList()
        val summary = AnalyticsManager(dao).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(spent, summary.totalExpenses, 0.0)
        assertEquals(income, summary.totalIncome, 0.0)
        assertEquals(spent, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Debit"), 0.0)
        assertEquals(income, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Credit"), 0.0)
        assertEquals(spent, DailyDigestEvaluator.evaluateDailySummary(rows, referenceTimeMillis = time).totalSpent, 0.0)
        assertEquals(spent, BudgetManager(FakeBudgetDao(), dao).calculateBudgetProgress(
            Budget(name = "Overall", amountLimit = 5000.0), rows, emptyList(), time
        ).spent, 0.0)
    }

    @Test fun purchaseCountsOnceEvenBeforeRepaymentReceiptArrives() = runBlocking {
        post(sale, "sale")
        post(debit, "debit", "VK-HDFCBK")
        val source = dao.getAllExpensesList().single { it.notificationKey == "debit" }
        assertEquals(bank.id, source.accountId)
        assertEquals("1234", source.accountSuffix)
        assertFalse(SmartPromptEvaluator.isHighValueSpend(source, 1000.0))
        totals(4200.0)
        repeat(2) { post(credit, "credit") }
        assertEquals(3, dao.getCount())
        val rows = dao.getAllExpensesList().filter { it.notificationKey != "sale" }
        assertTrue(rows.all { it.relationshipType == "CARD_REPAYMENT" && !it.isPending })
        assertNotNull(rows.first().relationshipId)
        assertEquals(1, rows.map { it.relationshipId }.distinct().size)
        assertEquals(card.id, rows.single { it.type == "Credit" }.accountId)
        totals(4200.0)
    }

    @Test fun receiptFirstIsNotIncomeAndDeletionLeavesStandaloneReceipt() = runBlocking {
        post(credit, "credit")
        totals(0.0)
        post(debit, "debit", "VK-HDFCBK")
        val rows = dao.getAllExpensesList()
        assertEquals(2, rows.size)
        assertNotNull(rows.first().relationshipId)
        dao.deleteSelfTransferAware(rows.single { it.type == "Debit" }.id)
        assertNull(dao.getAllExpensesList().single().relationshipId)
        totals(0.0)
    }

    @Test fun smsScanAssignsFundingBankAndCardToDifferentGroups() = runBlocking {
        val inbox = InMemorySmsReader(hasPermission = true, records = listOf(
            SmsRecord(101, "VK-HDFCBK", debit, time),
            SmsRecord(102, "VK-ICICIB", credit, time + 2000)
        ))
        val importer = HistoricalSmsImportManager(inbox, dao)
        val preview = importer.scan(0, Long.MAX_VALUE) as SmsScanResult.Success
        val funding = preview.scannedItems.single { it.candidate.candidate.sourceNotificationKey == "sms_101" }.accountIdentity
        assertEquals(InstrumentType.BANK_ACCOUNT, funding.instrumentType)
        assertEquals("hdfc", funding.institutionId)
        assertEquals("1234", funding.accountSuffix)
        val result = importer.importTransactions(preview) as SmsImportResult.Success
        assertEquals(2, result.insertedCount)
        assertEquals(0.0, result.totalIncomeImported, 0.0)
        assertEquals(0.0, result.totalAmountImported, 0.0)
        totals(0.0)
    }

    @Test fun pendingCreditCannotHideASettledDebit() = runBlocking {
        post("A/c XX1234 debited by INR 4200 to Croma. UTR 431908123456", "sale", "VK-HDFCBK")
        post("Payment of INR 4200 received in your A/c XX9876 pending. UTR 431908123456", "pending")
        assertNull(dao.getAllExpensesList().single { it.notificationKey == "sale" }.relationshipType)
        totals(4200.0)
    }

    @Test fun thirdAccountCannotJoinAnExistingPair() = runBlocking {
        post("A/c XX1234 debited by INR 4200. UTR 431908123456", "from", "VK-HDFCBK")
        post("INR 4200 credited to your A/c XX9876. UTR 431908123456", "to")
        post("INR 4200 credited to your A/c XX5555. UTR 431908123456", "third", "VK-SBIUPI")
        val rows = dao.getAllExpensesList()
        assertEquals(2, rows.count { it.relationshipType == "SELF_TRANSFER" })
        assertTrue(rows.single { it.notificationKey == "third" }.isPending)
        totals(0.0)
    }

    @Test fun cardPurchasesAndSalaryAreStillExternal() = runBlocking {
        post(sale, "sale")
        post("Salary INR 4200 credited to your A/c XX1234. UTR 431908123459", "salary", "VK-HDFCBK")
        post("Credit card payment of INR 4200 is due on 15-Oct", "due")
        assertEquals(2, dao.getCount())
        totals(4200.0, 4200.0)
    }

    @Test fun mismatchedCardNumbersCannotBePaired() = runBlocking {
        post(debit, "debit", "VK-HDFCBK")
        post(credit.replace("9876", "5555"), "other")
        val rows = dao.getAllExpensesList()
        assertEquals(2, rows.size)
        assertTrue(rows.all { it.relationshipId == null })
        assertTrue(rows.single { it.notificationKey == "other" }.isPending)
    }

    @Test fun anotherPersonsBillRemainsSpending() = runBlocking {
        post(debit.replace("your ICICI", "Raj's ICICI"), "bill", "VK-HDFCBK")
        assertNull(dao.getAllExpensesList().single().relationshipType)
        totals(4200.0)
    }

    @Test fun importedTransferKeepsGrossPreviewAndExcludesBothLegsFromTotals() = runBlocking {
        val inbox = InMemorySmsReader(hasPermission = true, records = listOf(
            SmsRecord(201, "VK-HDFCBK", "A/c XX1234 debited by INR 4200. UTR 431908123456", time),
            SmsRecord(202, "VK-ICICIB", "INR 4200 credited to your A/c XX9876. UTR 431908123456", time + 2000)
        ))
        val importer = HistoricalSmsImportManager(inbox, dao)
        val preview = importer.scan(0, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(4200.0, preview.totalDebitAmount, 0.0)
        assertEquals(4200.0, preview.totalCreditAmount, 0.0)
        val result = importer.importTransactions(preview) as SmsImportResult.Success
        assertEquals(2, result.insertedCount)
        assertEquals(0.0, result.totalIncomeImported, 0.0)
        assertEquals(0.0, result.totalAmountImported, 0.0)
        assertTrue(dao.getAllExpensesList().externalActivity().isEmpty())
    }
}
