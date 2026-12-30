package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.engine.ingestion.NotificationInbox
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import javax.crypto.KeyGenerator

class NotificationInboxTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").generateKey()
    private var now = 1700000000000L
    private fun inbox() = NotificationInbox(folder.root, { key }, { now })
    private val payment = CapturedNotificationInfo(
        "com.phonepe.app", "payment-update", now, title = "PhonePe",
        text = "Paid ₹450 to Apollo Pharmacy. UPI Ref: 431900554433. Paid ₹1250 to Reliance Digital. UPI Ref: 431900554434.",
        isUpdate = true
    )

    @Test fun excludesSummariesPromotionsAndOtp() {
        assertTrue(NotificationInbox.eligible(payment))
        assertFalse(NotificationInbox.eligible(payment.copy(isGroupSummary = true)))
        assertFalse(NotificationInbox.eligible(payment.copy(text = "OTP 123456 for payment of ₹450")))
        assertFalse(NotificationInbox.eligible(payment.copy(text = "Recharge for ₹299 to get 1.5GB/day")))
    }

    @Test fun encryptedReopenAndReplayAfterCommit() = runBlocking {
        val dao = FakeExpenseDao()
        assertTrue(inbox().enqueue(payment))
        val file = folder.root.listFiles()!!.single()
        assertFalse(file.readBytes().decodeToString().contains("Apollo"))
        val alerts = mutableListOf<Double>()
        suspend fun process(event: CapturedNotificationInfo): List<ExpensePersistenceResult> {
            assertEquals(payment, event)
            val results = TransactionPersistenceManager.processCapturedNotificationAll(event, dao)
            TransactionPersistenceManager.dispatchCommitted(results) { batch -> alerts.addAll(batch.map { it.amount }) }
            return results
        }
        process(payment) // Process died before acknowledging the file.
        assertEquals(listOf(450.0, 1250.0), alerts)
        assertFalse(inbox().drain({ true }, ::process))
        assertEquals(2, dao.getCount())
        assertEquals(170000L, dao.getAllExpensesList().sumOf { it.amountMinor!! })
        assertEquals(2, alerts.size)
        assertFalse(file.exists())
    }

    @Test fun partialFailureRetriesOnlyMissingPaymentAfterBackoff() = runBlocking {
        val dao = object : FakeExpenseDao() {
            var fail = true
            override suspend fun insert(expense: Expense): Long {
                if (fail && expense.amount == 1250.0) error("Temporary storage failure")
                return super.insert(expense)
            }
        }
        val alerts = mutableListOf<Double>()
        suspend fun process(event: CapturedNotificationInfo): List<ExpensePersistenceResult> {
            val results = TransactionPersistenceManager.processCapturedNotificationAll(event, dao)
            TransactionPersistenceManager.dispatchCommitted(results) { batch -> alerts.addAll(batch.map { it.amount }) }
            return results
        }
        assertTrue(inbox().enqueue(payment))
        assertTrue(inbox().drain({ true }, ::process))
        assertEquals(1, dao.getCount())
        dao.fail = false
        assertTrue(inbox().drain({ true }) { error("Too early") })
        now += 60_000
        assertFalse(inbox().drain({ true }, ::process))
        assertEquals(listOf(450.0, 1250.0), alerts)
        assertEquals(2, dao.getCount())
    }

    @Test fun revocationClearsFilesWithoutDecrypting() {
        assertTrue(inbox().enqueue(payment))
        val locked = NotificationInbox(folder.root, { error("Key unavailable") }, { now })
        assertFalse(locked.discardAll())
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun disabledPackagePurgesEvenDuringBackoff() = runBlocking {
        assertTrue(inbox().enqueue(payment))
        assertTrue(inbox().drain({ true }) { error("Storage offline") })
        assertFalse(inbox().drain({ it != payment.packageName }) { error("Disabled") })
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }

    @Test fun discardsExpiredAndTamperedEntries() = runBlocking {
        assertTrue(inbox().enqueue(payment))
        now += NotificationInbox.TTL
        assertFalse(inbox().drain({ true }) { error("Expired") })
        assertTrue(inbox().enqueue(payment))
        val file = folder.root.listFiles()!!.single()
        file.writeBytes(file.readBytes().apply { this[14] = this[14].inc() })
        assertFalse(inbox().drain({ true }) { error("Corrupted") })
    }

    @Test fun cancellationLeavesUnacknowledgedPaymentAvailableImmediately() = runBlocking {
        assertTrue(inbox().enqueue(payment))
        try {
            inbox().drain({ true }) { throw kotlinx.coroutines.CancellationException() }
            fail("Cancellation swallowed")
        } catch (_: kotlinx.coroutines.CancellationException) {
            // JobScheduler stopped the worker.
        }
        var restored: CapturedNotificationInfo? = null
        assertFalse(inbox().drain({ true }) {
            restored = it
            listOf(ExpensePersistenceResult.Rejected("Terminal outcome"))
        })
        assertEquals(payment, restored)
    }

    @Test fun persistentFailureHasBoundedRetries() = runBlocking {
        assertTrue(inbox().enqueue(payment))
        var attempts = 0
        repeat(8) { attempt ->
            val pending = inbox().drain({ true }) {
                attempts++
                error("Storage offline")
            }
            assertEquals(attempt < 7, pending)
            now += 60_000L shl attempt
        }
        assertEquals(8, attempts)
        assertTrue(folder.root.listFiles()!!.isEmpty())
    }
}
