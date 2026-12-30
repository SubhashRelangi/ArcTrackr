package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Stage8PaymentOutcomeTest {
    private val dao = FakeExpenseDao()
    private val time = 1794639600000L
    private val manager = TransactionPersistenceManager
    private fun event(body: String) = CapturedNotificationInfo("com.phonepe.app", "pay-8", time, text = body)

    @Test fun declinedHasItsOwnStatusAndEvidence() {
        val alert = event("Payment of ₹850 to Croma declined. UPI Ref 431908123456")
        val candidate = StructuredTransactionExtractor.extract(NotificationNormalizer.normalize(alert)!!)!!
        assertEquals(TransactionStatus.DECLINED, candidate.status)
        assertEquals("declined", candidate.evidence["status"]?.sourceSnippet)
    }

    @Test fun unsuccessfulAttemptsNeverEnterRecoveryOrReview() = runBlocking {
        for (outcome in listOf("failed", "declined", "unsuccessful", "was not successful")) {
            val alert = event("Payment of ₹850 to Croma $outcome. UPI Ref 431908123456")
            assertFalse(outcome, NotificationInbox.eligible(alert))
            assertTrue(outcome, manager.processCapturedNotification(alert, dao) is ExpensePersistenceResult.Rejected)
        }
        assertEquals(0, dao.getCount())
    }

    @Test fun explicitNonDebitCannotBecomeSpend() = runBlocking {
        val alert = event("Your A/c XX1234 was not debited by INR 850.00 for UPI Ref 431908123456")
        manager.processCapturedNotification(alert, dao)
        assertFalse(NotificationInbox.eligible(alert))
        assertEquals(0, dao.getCount())
    }

    @Test fun hypotheticalRefundInstructionsAreNotEvidenceOfADebit() = runBlocking {
        val alert = event("Payment of ₹850 to Croma failed. If debited, funds will be refunded. UPI Ref 431908123456")
        manager.processCapturedNotification(alert, dao)
        assertFalse(NotificationInbox.eligible(alert))
        assertEquals(0, dao.getCount())
    }

    @Test fun actualDebitWithFailedTransferRequiresReview() = runBlocking {
        val alert = event("A/c XX1234 debited by INR 850. UPI transfer failed. UPI Ref 431908123456")
        manager.processCapturedNotification(alert, dao)
        assertTrue(dao.getAllExpensesList().single().isPending)
    }

    @Test fun successfulRetryCanReuseNotificationKey() = runBlocking {
        val failed = event("Payment of ₹850 to Croma declined. UPI Ref 431908123456")
        manager.processCapturedNotification(failed, dao)
        assertEquals(0, dao.getCount())
        val retry = failed.copy(text = "Paid ₹850 to Croma. UPI Ref 431908123457", isUpdate = true)
        repeat(2) { manager.processCapturedNotification(retry, dao) }
        val row = dao.getAllExpensesList().single()
        assertFalse(row.isPending)
        assertEquals(850.0, row.amount, 0.0)
    }

    @Test fun failedSmsDoesNotCompeteWithSuccessfulRetry() = runBlocking {
        val records = listOf(
            SmsRecord(21, "VK-HDFCBK", "Payment of ₹850 to Croma failed. A/c XX1234 was not debited. UPI Ref 431908123456", time),
            SmsRecord(22, "VK-HDFCBK", "A/c XX1234 debited by INR 850 to Croma. UPI Ref 431908123457", time + 8000)
        )
        val importer = HistoricalSmsImportManager(InMemorySmsReader(hasPermission = true, records = records), dao, manager)
        val preview = importer.scan(0, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals("431908123457", preview.scannedItems.single().candidate.candidate.referenceId)
        assertEquals(850.0, preview.totalDebitAmount, 0.0)
        importer.importTransactions(preview)
        assertFalse(dao.getAllExpensesList().single().isPending)
    }

    @Test fun declinedSiblingDoesNotSuppressSuccessfulPayment() = runBlocking {
        val alert = event("Payment of ₹850 to Croma declined. UPI Ref 431908123456. Paid ₹125 to Zomato. UPI Ref 431908123457")
        assertTrue(NotificationInbox.eligible(alert))
        repeat(2) { manager.processCapturedNotificationAll(alert, dao) }
        val row = dao.getAllExpensesList().single()
        assertEquals(125.0, row.amount, 0.0)
        assertFalse(row.isPending)
    }

    @Test fun failedUpdateCannotRewriteSuccessfulPayment() = runBlocking {
        val success = event("Paid ₹850 to Croma. UPI Ref 431908123456")
        manager.processCapturedNotification(success, dao)
        val before = dao.getAllExpensesList().single().copy()
        val evidence = dao.evidenceFor(listOf(before.id))
        val failed = success.copy(text = "Payment of ₹850 to Croma failed. UPI Ref 431908123456", isUpdate = true)
        assertTrue(manager.processCapturedNotification(failed, dao) is ExpensePersistenceResult.Rejected)
        assertEquals(before, dao.getAllExpensesList().single())
        assertEquals(evidence, dao.evidenceFor(listOf(before.id)))
    }

    @Test fun actualCreditMentioningEarlierFailureRemainsReviewable() = runBlocking {
        val refund = event("INR 850 credited to your A/c XX1234 for failed UPI transaction. UPI Ref 431908123456")
        manager.processCapturedNotification(refund, dao)
        assertTrue(dao.getAllExpensesList().single().isPending)
    }
}
