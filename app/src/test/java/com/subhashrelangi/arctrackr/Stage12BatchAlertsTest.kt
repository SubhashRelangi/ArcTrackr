package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.engine.notification.BudgetAlertTrigger
import com.subhashrelangi.arctrackr.engine.notification.DailyDigestEvaluator
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Stage12BatchAlertsTest {
    private val dao = FakeExpenseDao()
    private val now = 1794639600000L
    private val yesterday = DailyDigestEvaluator.calculateDayBounds(now).first - 1

    private suspend fun save(
        amount: Double, pending: Boolean = false, type: String = "Debit",
        relationship: String? = null, time: Long = now
    ): Expense {
        val row = Expense(amount = amount, merchant = "Croma", dateMillis = time,
            type = type, isPending = pending, relationshipType = relationship)
        return row.copy(id = dao.insert(row).toInt())
    }

    private suspend fun alert(batch: List<Expense>) =
        BudgetAlertTrigger.dailyLimitAlert(dao, batch, 900.0, now)

    @Test fun creditFirstAndTwoDebitsCrossLimitTogether() = runBlocking {
        save(800.0)
        val ids = listOf(save(5000.0, true, "Credit"), save(150.0, true), save(150.0, true)).map { it.id }
        val approved = dao.approvePendingAndReturn(ids)
        assertEquals(3, approved.size)
        assertTrue(approved.none { it.isPending })
        assertNotNull(alert(approved))
        assertNotNull(alert(approved.reversed()))
    }

    @Test fun staleAndDuplicateIdsCannotCountAgain() = runBlocking {
        val old = save(950.0)
        val fresh = save(60.0, true)
        val selection = listOf(old.id, fresh.id, fresh.id, 99999)
        val approved = dao.approvePendingAndReturn(selection)
        assertEquals(listOf(fresh.copy(isPending = false)), approved)
        assertNull(alert(approved))
        assertTrue(dao.approvePendingAndReturn(selection).isEmpty())
    }

    @Test fun refundInSameBatchCanPreventCrossing() = runBlocking {
        save(800.0)
        val purchase = save(150.0)
        val refund = save(60.0, type = "Credit", relationship = TransactionRelationshipType.REFUND)
        assertNull(alert(listOf(purchase, refund)))
    }

    @Test fun refundCannotCreateAnotherCrossingFromAboveLimit() = runBlocking {
        save(925.0)
        val refund = save(100.0, type = "Credit", relationship = TransactionRelationshipType.REVERSAL)
        assertNull(alert(listOf(refund, save(125.0))))
    }

    @Test fun historicalPendingAndInternalRowsDoNotInflateTodaysSpend() = runBlocking {
        save(800.0)
        save(200.0, true)
        val old = save(500.0, time = yesterday)
        val repayment = save(3000.0, relationship = TransactionRelationshipType.CARD_REPAYMENT)
        val transfer = save(450.0, relationship = TransactionRelationshipType.SELF_TRANSFER)
        assertNull(alert(listOf(old, repayment, transfer, save(99.99))))
        assertNotNull(alert(listOf(save(0.01))))
        assertNull(alert(listOf(old)))
    }

    @Test fun missingLedgerRowCannotManufactureCrossing() = runBlocking {
        val existing = save(950.0)
        assertNull(alert(listOf(existing.copy(id = 999))))
    }

    @Test fun multiPaymentCaptureDispatchesOneBatch() = runBlocking {
        save(800.0)
        val results = listOf(save(150.0), save(150.0), save(1000.0, true)).map {
            ExpensePersistenceResult.Inserted(it, it.isPending, "test")
        }
        var calls = 0
        TransactionPersistenceManager.dispatchCommitted(results) {
            calls++
            assertEquals(2, it.size)
            assertNotNull(alert(it))
        }
        assertEquals(1, calls)
    }

    @Test fun largeApprovalsStayBelowSqlParameterLimit() = runBlocking {
        val bounded = object : FakeExpenseDao() {
            override suspend fun getExpensesByIds(ids: List<Int>): List<Expense> {
                assertTrue(ids.size <= 900)
                return super.getExpensesByIds(ids)
            }

            override suspend fun updatePendingStatusByIds(ids: List<Int>): Int {
                assertTrue(ids.size <= 900)
                return super.updatePendingStatusByIds(ids)
            }
        }
        val ids = List(1001) {
            bounded.insert(Expense(amount = 1.0, merchant = "Metro", dateMillis = now, isPending = true)).toInt()
        }
        assertEquals(ids.toSet(), bounded.approvePendingAndReturn(ids).map { it.id }.toSet())
        assertTrue(bounded.getPendingExpensesList().isEmpty())
    }
}
