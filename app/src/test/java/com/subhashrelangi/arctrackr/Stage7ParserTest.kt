package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.pipeline.*
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Stage7ParserTest {
    private fun event(body: String, sender: String = "AD-SBIUPI-T") =
        CapturedNotificationInfo(sender, "stage7", 1731580000000L, text = body)

    private fun candidates(event: CapturedNotificationInfo, mode: TransactionAnalysis.Mode = TransactionAnalysis.Mode.DIRECT) =
        (TransactionAnalysis.analyze(event, mode) as? TransactionAnalysis.Candidates)?.items.orEmpty()
            .filterNot { it.isRejected }.map { it.candidate }

    @Test fun hdfcDebitAndInlineBalanceStaySeparateInPreviewAndLiveCapture() {
        val sms = event("HDFC Bank A/c XX1234 debited by INR 1,250.75 at Apollo Pharmacy Avl Bal INR 18,745.25 UPI Ref 431908123456", "VM-HDFCBK-T")
        for (mode in TransactionAnalysis.Mode.entries) {
            val item = candidates(sms, mode).single()
            assertEquals(1250.75, item.amount)
            assertEquals(18745.25, item.balance)
            assertEquals(TransactionDirection.DEBIT, item.direction)
            assertEquals("431908123456", item.referenceId)
        }
    }

    @Test fun cardSpendExcludesInlineAvailableLimit() {
        val item = candidates(event("INR 899.50 spent on ICICI Bank Card XX4321 at Croma Available Limit INR 41,100.50", "VM-ICICIB-T")).single()
        assertEquals(899.50, item.amount)
        assertEquals("Croma", item.merchant)
        // Phase 1.9.12 (Stage 3): "Available Limit" is semantically AVAILABLE_CREDIT (distinct from Total CREDIT_LIMIT).
        assertEquals(41100.50, item.secondaryAmounts.single { it.type == SecondaryAmountType.AVAILABLE_CREDIT }.amount, 0.0)
        assertEquals(TransactionDirection.DEBIT, item.direction)
    }

    @Test fun compactBankUpiRecordsPreserveDirectionAndReference() {
        for ((code, direction) in listOf("CR" to TransactionDirection.CREDIT, "DR" to TransactionDirection.DEBIT)) {
            val sms = event("SBI A/c XX1234 INR 275.50 UPI/$code/431908123456/MEERA Transaction successful")
            for (mode in TransactionAnalysis.Mode.entries) {
                val item = candidates(sms, mode).single()
                assertEquals(direction, item.direction)
                assertEquals("431908123456", item.upiTransactionId)
                assertEquals("431908123456", item.referenceId)
                assertEquals("SBI", item.bank)
            }
        }
    }

    @Test fun compactRecordRequiresBankAndCompletionWithoutConflictingDirections() {
        val body = "A/c XX1234 INR 275.50 UPI/CR/431908123456/MEERA"
        for (sms in listOf(event(body), event("$body Transaction successful", "com.example.chat"),
            event("$body Transaction successful UPI/DR/431908123457/ANIL"), event("$body Transaction failed"))) {
            assertTrue(candidates(sms).none { it.direction != TransactionDirection.UNKNOWN })
        }
    }

    @Test fun ledgerFieldsAloneCannotCreateExpenses() = runBlocking {
        val dao = FakeExpenseDao()
        for (body in listOf("A/c XX1234 Avl Bal INR 18,745.25", "Card XX4321 Available Limit INR 41,100.50")) {
            TransactionPersistenceManager.processCapturedNotificationAll(event(body), dao)
        }
        assertEquals(0, dao.getCount())
    }

    @Test fun siblingStatusAndVpaStayWithTheirOwnPayment() {
        val alert = event("Paid ₹450 to apollo@okaxis successful. Paid ₹1250 to Reliance Digital.", "com.phonepe.app")
        val (first, second) = candidates(alert)
        assertEquals(TransactionStatus.SUCCESS, first.status)
        assertEquals("apollo@okaxis", first.upiId)
        assertNull(second.status)
        assertNull(second.upiId)
    }

    @Test fun mixedReferencesRemainLocalIncludingEvidence() {
        val alert = event("Paid ₹450 to Apollo Pharmacy. UPI Ref 431908123456. Received ₹1250 from Meera. UTR 431908123457", "com.phonepe.app")
        val (debit, credit) = candidates(alert)
        assertEquals(TransactionDirection.DEBIT, debit.direction)
        assertEquals(TransactionDirection.CREDIT, credit.direction)
        assertNull(debit.utr)
        assertNull(credit.upiTransactionId)
        assertEquals("431908123457", credit.referenceId)
        assertTrue(credit.evidence.values.none { it.sourceSnippet.contains("431908123456") })
    }

    @Test fun missingReferenceDoesNotMergeSameValuePurchasesOnReplay() = runBlocking {
        val alert = event("Paid ₹450 to Apollo Pharmacy from A/c XX1234 via UPI. UPI Ref 431908123456. Paid ₹450 to Reliance Digital.", "com.phonepe.app")
        val second = candidates(alert)[1]
        assertNull(second.referenceId)
        assertNull(second.accountSuffix)
        assertNull(second.paymentRail)
        val dao = FakeExpenseDao()
        repeat(2) { TransactionPersistenceManager.processCapturedNotificationAll(alert, dao) }
        assertEquals(2, dao.getCount())
    }
}
