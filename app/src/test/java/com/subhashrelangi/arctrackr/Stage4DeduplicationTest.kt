package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class Stage4DeduplicationTest {
    private val dao = FakeExpenseDao()
    private val time = 1794639600000L
    private fun payment(
        key: String = "phonepe", ref: String? = "431908123456", amount: Double = 500.0,
        at: Long = time, merchant: String = "Swiggy", account: String = "1234"
    ): ValidatedTransactionCandidate {
        val provider = if (key.startsWith("sms_")) "VK-HDFCBK" else "com.phonepe.app"
        return ValidatedTransactionCandidate(
            candidate = StructuredTransactionCandidate(
                key, provider, at, amount = amount, merchant = merchant,
                direction = TransactionDirection.DEBIT, status = TransactionStatus.SUCCESS,
                accountSuffix = account, referenceId = ref, currency = "INR"
            ),
            validationState = ValidationState.ACCEPTABLE,
            evidenceLevel = EvidenceLevel.STRONG,
            isStructurallyValid = true
        )
    }

    private suspend fun save(candidate: ValidatedTransactionCandidate) =
        TransactionPersistenceManager.processValidatedCandidate(candidate, dao)

    @Test
    fun reusedKeyPreservesBothPaymentsAndReplaysEitherOne() = runBlocking {
        val first = payment()
        val second = payment(ref = "431908123457", at = time + 180000)
        assertTrue(save(first) is ExpensePersistenceResult.Inserted)
        assertTrue(save(second) is ExpensePersistenceResult.Inserted)
        for (event in listOf(second, first)) {
            assertTrue(save(event) is ExpensePersistenceResult.SkippedDuplicate)
        }
        val rows = dao.getAllExpensesList()
        assertEquals(2, rows.map { it.notificationKey }.distinct().size)
        assertEquals(1000.0, rows.sumOf { it.amount }, 0.0)
        assertEquals(setOf("431908123456", "431908123457"),
            dao.evidenceFor(rows.map { it.id }).map { it.referenceId }.toSet())
    }

    @Test
    fun reusedKeyMatchesTheCorrectExistingBankPayment() = runBlocking {
        save(payment())
        val bank = payment("sms_52", "431908123457", 799.0, time + 300000, "Airtel")
        val bankId = (save(bank) as ExpensePersistenceResult.Inserted).expense.id
        val alert = payment("phonepe", "431908123457", 799.0, time + 301000, "Airtel")
        val match = save(alert) as ExpensePersistenceResult.Enriched
        assertEquals(bankId, match.enrichedExpense.id)
        assertEquals(2, dao.getCount())
        assertEquals(2, dao.evidenceFor(listOf(bankId)).size)
        assertTrue(save(alert) is ExpensePersistenceResult.SkippedDuplicate)
    }

    @Test
    fun sameProviderRepeatedPaymentsWithoutReferencesAreIndependent() = runBlocking {
        for (index in 0..2) {
            val event = payment("pay$index", null, at = time + index * 180000)
            assertTrue(save(event) is ExpensePersistenceResult.Inserted)
        }
        assertEquals(3, dao.getCount())
    }

    @Test
    fun compatibleReferenceOutranksConflictInEitherOrder() {
        val incoming = payment()
        val good = TransactionRecord.fromValidated(payment("bank"))
        val conflict = good.copy(id = "other", amount = 500.01)
        for (records in listOf(listOf(good, conflict), listOf(conflict, good))) {
            val decision = TransactionDeduplicator.evaluate(incoming, records)
            assertEquals("bank", decision.matchedRecordId)
            assertTrue(decision.isCorrelated)
        }
        assertTrue(TransactionDeduplicator.evaluate(incoming, listOf(conflict)).needsReview)
    }

    @Test
    fun ambiguousFingerprintDoesNotPickAnArbitraryPayment() {
        val a = TransactionRecord.fromValidated(payment("bank-a", null), TransactionSourceType.SMS_HISTORY)
        val b = a.copy(id = "bank-b", sourceNotificationKey = "bank-b")
        val result = TransactionDeduplicator.evaluate(payment(ref = null), listOf(a, b))
        assertTrue(result.needsReview)
        assertNull(result.matchedRecordId)
    }

    @Test
    fun simultaneousAlertsCommitOneExpenseWithBothSources() = runBlocking {
        val events = listOf(payment(), payment("sms_42"))
        val start = CompletableDeferred<Unit>()
        val workers = List(12) { i -> async(Dispatchers.Default) {
            start.await()
            save(events[i % 2])
        } }
        start.complete(Unit)
        val results = workers.awaitAll()
        assertEquals(1, results.count { it is ExpensePersistenceResult.Inserted })
        assertEquals(1, results.count { it is ExpensePersistenceResult.Enriched })
        assertEquals(10, results.count { it is ExpensePersistenceResult.SkippedDuplicate })
        val row = dao.getAllExpensesList().single()
        assertEquals(2, dao.evidenceFor(listOf(row.id)).size)
    }

    @Test
    fun twoNoReferencePaymentsCanReuseAnAndroidKey() = runBlocking {
        val one = payment(ref = null)
        val two = payment(ref = null, merchant = "Airtel", amount = 799.0, at = time + 5000)
        assertTrue(save(one) is ExpensePersistenceResult.Inserted)
        assertTrue(save(two) is ExpensePersistenceResult.Inserted)
        assertTrue(save(two) is ExpensePersistenceResult.SkippedDuplicate)
        assertEquals(2, dao.getCount())
    }

    @Test
    fun conflictingBankAccountCannotOverrideCompatibleReference() {
        val incoming = payment()
        val good = TransactionRecord.fromValidated(payment("bank"))
        val other = good.copy(id = "other", accountSuffix = "5678")
        val result = TransactionDeduplicator.evaluate(incoming, listOf(other, good))
        assertEquals("bank", result.matchedRecordId)
        assertTrue(TransactionDeduplicator.evaluate(incoming, listOf(other)).needsReview)
    }

    @Test
    fun claimedRowStillRecognizesSourceReplayAndExplicitReference() = runBlocking {
        val claimed = mutableSetOf<String>()
        val first = payment()
        save(first)
        repeat(2) {
            val result = TransactionPersistenceManager.processValidatedCandidate(first, dao, claimed)
            assertTrue(result is ExpensePersistenceResult.SkippedDuplicate)
        }
        val bank = TransactionPersistenceManager.processValidatedCandidate(payment("sms_53"), dao, claimed)
        assertTrue(bank is ExpensePersistenceResult.Enriched)
        assertEquals(1, dao.getCount())
    }

    @Test
    fun differentUtrsStaySeparateEvenWhenOrderReferenceMatches() {
        val original = payment()
        val incoming = original.copy(candidate = original.candidate.copy(utr = "UTR10001"))
        val previous = TransactionRecord.fromValidated(original).copy(utr = "UTR10002")
        assertTrue(TransactionDeduplicator.evaluate(incoming, listOf(previous)).isNew)
    }

    @Test
    fun paymentAppUpdateWithNewReferenceIsParsedAsAnotherPurchase() = runBlocking {
        val first = CapturedNotificationInfo(
            packageName = "com.phonepe.app", notificationKey = "phonepe-payment",
            postTime = time, text = "Paid ₹240 to Blinkit. UPI Ref 551282913450"
        )
        val second = first.copy(
            postTime = time + 300000, isUpdate = true,
            text = "Paid ₹799 to Airtel. UPI Ref 551282913499"
        )
        for (notification in listOf(first, second, first, second)) {
            TransactionPersistenceManager.processCapturedNotification(notification, dao)
        }
        val rows = dao.getAllExpensesList()
        assertEquals(listOf(240.0, 799.0), rows.map { it.amount }.sorted())
        assertTrue(rows.none { it.isPending })
        assertEquals(setOf("551282913450", "551282913499"),
            dao.evidenceFor(rows.map { it.id }).map { it.referenceId }.toSet())
    }
}
