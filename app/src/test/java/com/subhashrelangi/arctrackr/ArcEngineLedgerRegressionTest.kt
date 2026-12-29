package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.category.CategorySource
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionRecord
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Exercises the production scan, commit, notification and reporting paths against one ledger. */
class ArcEngineLedgerRegressionTest {
    private val dao = FakeExpenseDao()
    private val inbox = InMemorySmsReader(hasPermission = true, records = emptyList())
    private val importer = HistoricalSmsImportManager(inbox, dao, TransactionPersistenceManager)
    private val time = 1794639600000L // 14 Nov 2026, 12:30 IST
    private val debit = SmsRecord(
        101, "VK-HDFCBK",
        "A/c **1234 debited by Rs 500.00 on 14-Nov-26 to SWIGGY. UPI Ref 431908123456. Bal Rs 12,450.00",
        time
    )
    private val payment = CapturedNotificationInfo(
        packageName = "com.google.android.apps.nbu.paisa.user",
        notificationKey = "payment-101",
        postTime = time - 5000,
        text = "You paid ₹500 to SWIGGY. UPI Ref 431908123456"
    )

    private suspend fun preview(vararg messages: SmsRecord): SmsScanResult.Success {
        inbox.records = messages.toList()
        val before = dao.getAllExpensesList().map { it.copy() }
        val scan = importer.scan(0, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(messages.size, scan.messagesScanned)
        assertEquals("Preview changed the ledger", before, dao.getAllExpensesList())
        return scan
    }

    private suspend fun commit(scan: SmsScanResult.Success): SmsImportResult.Success {
        val result = importer.importTransactions(scan) as SmsImportResult.Success
        assertEquals(0, result.errorCount)
        return result
    }

    private suspend fun post(event: CapturedNotificationInfo) =
        TransactionPersistenceManager.processCapturedNotification(
            event, dao, accountMatcher = null, userRules = emptyList(), merchantAliases = emptyList()
        )

    private suspend fun checkTotals(rows: Int, spent: Double, income: Double = 0.0) {
        val summary = AnalyticsManager(dao).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(rows, summary.totalTransactionCount)
        assertEquals(0, summary.pendingCount)
        assertEquals(spent, summary.totalExpenses, 0.0)
        assertEquals(income, summary.totalIncome, 0.0)
        assertEquals(income.toBigDecimal().subtract(spent.toBigDecimal()).toDouble(), summary.netAmount, 0.0)
    }

    @Test
    fun bankDebitPreservesReferenceAndExcludesBalanceThroughImportAndReplay() = runBlocking {
        val scan = preview(debit)
        val candidate = scan.scannedItems.single().candidate.candidate
        assertEquals(TransactionDirection.DEBIT, candidate.direction)
        assertEquals("1234", candidate.accountSuffix)
        assertEquals("431908123456", candidate.referenceId)
        assertEquals(500.0, candidate.amount!!, 0.0)
        assertEquals(1, commit(scan).insertedCount)
        val row = dao.getAllExpensesList().single()
        assertEquals("sms_101", row.notificationKey)
        assertEquals("SMS_HISTORY", row.source)
        assertEquals("1234", row.accountSuffix)
        assertEquals("SWIGGY", row.merchant.uppercase())
        assertEquals(0, commit(preview(debit)).insertedCount)
        checkTotals(1, 500.0)
    }

    @Test
    fun notificationThenBankImportEnrichesOnePayment() = runBlocking {
        assertTrue(post(payment) is ExpensePersistenceResult.Inserted)
        val originalId = dao.getAllExpensesList().single().id
        val scan = preview(debit)
        assertEquals(1, scan.correlationsCount)
        assertEquals(0.0, scan.totalDebitAmount, 0.0)
        assertEquals(0.0, scan.totalCreditAmount, 0.0)
        val result = commit(scan)
        assertEquals(1, result.enrichedCount)
        assertEquals(0.0, result.totalAmountImported, 0.0)
        val row = dao.getAllExpensesList().single()
        assertEquals(originalId, row.id)
        assertEquals("1234", row.accountSuffix)
        checkTotals(1, 500.0)
    }

    @Test
    fun bankImportThenNotificationPreservesUserMerchantAndCategory() = runBlocking {
        assertEquals(1, commit(preview(debit)).insertedCount)
        val edited = dao.getAllExpensesList().single().copy(
            merchant = "Office lunch", categoryId = "lunch", categorySource = CategorySource.USER_ASSIGNED
        )
        dao.update(edited)
        assertTrue(post(payment) is ExpensePersistenceResult.Enriched)
        val row = dao.getAllExpensesList().single()
        assertEquals(edited.id, row.id)
        assertEquals(edited.merchant, row.merchant)
        assertEquals(edited.categoryId, row.categoryId)
        assertEquals(edited.categorySource, row.categorySource)
        checkTotals(1, 500.0)
    }

    @Test
    fun repeatedPurchasesThreeMinutesApartWithDistinctReferencesBothCount() = runBlocking {
        val second = debit.copy(
            id = 102, dateMillis = time + 180000,
            body = debit.body.replace("431908123456", "431908123457")
        )
        val scan = preview(second, debit)
        assertEquals(1000.0, scan.totalDebitAmount, 0.0)
        assertEquals(2, scan.newTransactionsCount)
        assertEquals(2, commit(scan).insertedCount)
        assertEquals(setOf("sms_101", "sms_102"), dao.getAllExpensesList().map { it.notificationKey }.toSet())
        checkTotals(2, 1000.0)
    }

    @Test
    fun salaryAndPurchaseKeepSeparateTotalsWhenOnlySelectedItemsAreImported() = runBlocking {
        val salary = debit.copy(
            id = 103, dateMillis = time + 1000,
            body = "A/c **1234 credited with Rs 25,000.00 on 14-Nov-26 by transfer from EMPLOYER CORP. " +
                "UPI Ref 431900889900. Bal Rs 37,450.00"
        )
        val scan = preview(debit, salary)
        assertEquals(2, scan.newTransactionsCount)
        importer.importTransactions(scan, selectedGroupIds = null, selectedItemIds = setOf("sms_103"))
        checkTotals(1, 0.0, 25000.0)
        assertEquals(1, commit(preview(debit, salary)).insertedCount)
        checkTotals(2, 500.0, 25000.0)
    }

    @Test
    fun scheduledMandateAndOtpCannotWriteThroughEitherSource() = runBlocking {
        val messages = listOf(
            "Dear Customer, an autopay debit mandate for Rs. 499.00 to NETFLIX is scheduled for 18-Nov-26 from your A/c **1234",
            "OTP 843291 for a transaction of Rs. 25,000 at AMAZON on HDFC Bank Card XX1234. Do not share."
        )
        for ((index, text) in messages.withIndex()) {
            val scan = preview(debit.copy(id = 200L + index, body = text))
            assertTrue(text, scan.scannedItems.isEmpty())
            val result = post(payment.copy(packageName = "com.bank.app", notificationKey = "alert-$index", text = text))
            assertTrue(result.toString(), result is ExpensePersistenceResult.IgnoredNonFinancial ||
                result is ExpensePersistenceResult.Rejected)
        }
        checkTotals(0, 0.0)
    }

    @Test
    fun referencesSurviveRemovingRawTextAndEditingTheNote() = runBlocking {
        commit(preview(debit))
        val expense = dao.getAllExpensesList().single()
        val edited = expense.copy(rawText = null, note = "Receipt ref 999999999999")
        dao.update(edited)
        val events = dao.evidenceFor(listOf(expense.id))
        val record = TransactionRecord.fromExpense(edited, events)
        assertEquals("431908123456", record.referenceId)
        assertEquals("1234", record.accountSuffix)
        assertEquals(time, record.timestamp)
        assertEquals("VK-HDFCBK", events.single().provider)
        assertEquals(50000L, edited.amountMinor)
        assertTrue(post(payment) is ExpensePersistenceResult.Enriched)
        checkTotals(1, 500.0)
    }

    @Test
    fun deletingNotificationWithLinkedSmsPreventsReimport() = runBlocking {
        assertTrue(post(payment) is ExpensePersistenceResult.Inserted)
        val id = dao.getAllExpensesList().single().id
        val scan = preview(debit)
        assertEquals(1, dao.evidenceFor(listOf(id)).size)
        commit(scan)
        val events = dao.evidenceFor(listOf(id))
        assertEquals(setOf("payment-101", "sms_101"), events.map { it.sourceKey }.toSet())
        assertEquals(1, dao.deleteSelfTransferAware(id))
        assertTrue(dao.evidenceFor(listOf(id)).isEmpty())
        assertTrue(dao.isSourceKeyTombstoned("sms_101"))
        assertEquals(0, commit(preview(debit)).insertedCount)
        checkTotals(0, 0.0)
    }

    @Test
    fun decimalTotalsAndAmountEditsAreExactToThePaise() = runBlocking {
        val item = Expense(amount = 0.10, merchant = "Shop", dateMillis = time)
        val id = dao.insert(item).toInt()
        dao.insert(item.copy(amount = 0.20))
        dao.insert(item.copy(amount = 0.40, type = "Credit"))
        checkTotals(3, 0.30, 0.40)
        val edited = item.copy(id = id, amount = 2499.75)
        dao.update(edited)
        assertEquals(249975L, dao.getExpenseById(id)?.amountMinor)
        checkTotals(3, 2499.95, 0.40)
        assertNull(1.005.toPaiseOrNull())
        assertNull(Double.MAX_VALUE.toPaiseOrNull())
        assertNull(Double.NaN.toPaiseOrNull())
    }
}
