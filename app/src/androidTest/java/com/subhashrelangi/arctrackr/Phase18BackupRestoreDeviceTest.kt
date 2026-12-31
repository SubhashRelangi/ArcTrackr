package com.subhashrelangi.arctrackr

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.UUID

class Phase18BackupRestoreDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun AppDatabase.manager() = BackupManager(this, expenseDao(), transactionCategoryDao(),
        knownFinancialAccountDao(), userCategoryRuleDao(), merchantAliasDao(), budgetDao())

    @Test fun encryptedMergeAndRollbackOnEvidenceFailure(): Unit = runBlocking {
        val name = "restore-${UUID.randomUUID()}.db"
        val source = AppDatabase.createInMemoryDatabase(context)
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var target = open()
        try {
            val account = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4821", InstrumentType.BANK_ACCOUNT)
            source.knownFinancialAccountDao().insert(account)
            val time = 1798648440123L
            val pending = Expense(amount = 321.09, merchant = "City Books", dateMillis = time,
                isPending = true, type = "Unknown", source = "SMS_HISTORY", notificationKey = "sms_812",
                accountId = account.id, accountSuffix = "4821", timestampPrecision = "EXPLICIT_DATE_TIME")
            val id = source.expenseDao().insert(pending).toInt()
            val first = TransactionEvidence(id, "SMS_HISTORY", "sms_812", "HDFC", time, time,
                "CONTENT", null, "INR", null, "123456789012", null, null, null, null, "HDFC",
                null, 1, pending.timestampPrecision)
            val events = listOf(first, first.copy(sourceType = "NOTIFICATION", sourceKey = "qa_notice", receivedAt = time + 10))
            events.forEach { source.expenseDao().saveEvidence(it) }
            val bytes = ByteArrayOutputStream()
            val secret = UUID.randomUUID().toString()
            source.manager().exportEncryptedFullBackup(bytes, secret.toCharArray()).getOrThrow()
            val encrypted = bytes.toString("UTF-8")
            val manager = target.manager()
            val original = Expense(id = id, amount = 77.25, merchant = "Cafe", dateMillis = time)
            target.expenseDao().insert(original)
            assertTrue(manager.parsePayload(encrypted, UUID.randomUUID().toString().toCharArray()).isFailure)
            assertTrue(manager.parsePayload(encrypted.take(encrypted.length / 2), secret.toCharArray()).isFailure)
            val payload = manager.parsePayload(encrypted, secret.toCharArray()).getOrThrow()
            assertEquals(1, payload.transactions.size)
            val invalid = payload.copy(transactions = listOf(payload.transactions.single().copy(isPending = false)))
            assertTrue(manager.performImport(invalid, ImportMode.FULL_RESTORE).isFailure)
            assertEquals(listOf(original), target.expenseDao().getAllExpensesList())

            // Interrupt a real restore after the old ledger was cleared and its replacement inserted.
            val sql = target.openHelper.writableDatabase
            sql.execSQL("CREATE TRIGGER interrupt_restore BEFORE INSERT ON transaction_evidence BEGIN SELECT RAISE(ABORT, 'test interruption'); END")
            val interrupted = manager.performImport(payload, ImportMode.FULL_RESTORE)
            assertTrue(interrupted.isFailure)
            assertTrue(interrupted.exceptionOrNull().toString().contains("test interruption"))
            assertEquals(listOf(original), target.expenseDao().getAllExpensesList())
            assertEquals(0, target.knownFinancialAccountDao().getCount())
            sql.execSQL("DROP TRIGGER interrupt_restore")
            repeat(2) { manager.performImport(payload, ImportMode.MERGE).getOrThrow() }
            target.close()
            target = open()
            val dao = target.expenseDao()
            assertEquals(2, dao.getCount())
            val row = dao.getPendingExpensesList().single()
            assertNotEquals(id, row.id)
            assertEquals(pending.copy(id = row.id), row)
            assertEquals(events.map { it.copy(expenseId = row.id) }.toSet(), dao.evidenceFor(listOf(row.id)).toSet())
            assertEquals("4821", target.knownFinancialAccountDao().getById(row.accountId!!)!!.accountSuffix)
            assertTrue(dao.approvePendingAndReturn(listOf(row.id)).isEmpty())
            assertEquals(77.25, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Debit"), 0.0)
            assertEquals(0.0, dao.getTotalAmountBetween(0, Long.MAX_VALUE, "Credit"), 0.0)
            dao.deleteSelfTransferAware(row.id)
            events.forEach { assertTrue(dao.isSourceKeyTombstoned(it.sourceKey)) }
            assertTrue(dao.evidenceFor(listOf(row.id)).isEmpty())
        } finally {
            source.close()
            target.close()
            context.deleteDatabase(name)
        }
    }

    // Use -e restartPhase seed and -e restartPhase verify in separate runner processes.
    @Test fun restoredReviewSurvivesRestart(): Unit = runBlocking {
        val phase = InstrumentationRegistry.getArguments().getString("restartPhase")
        val name = "phase18-restart-checkpoint.db"
        val marker = context.getSharedPreferences("phase18-restart-checkpoint", 0)
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        val row = Expense(id = 71, amount = 505.09, merchant = "Market", type = "Unknown",
            dateMillis = 1798648440123, isPending = true, timestampPrecision = "EXPLICIT_DATE_TIME")
        if (phase != "verify") {
            val db = open()
            try {
                db.manager().performImport(ArcTrackrBackupPayload(BackupMetadata(),
                    transactions = listOf(ExpenseBackupDto.fromExpense(row))), ImportMode.FULL_RESTORE).getOrThrow()
            } finally { db.close() }
            if (phase == "seed") {
                check(marker.edit().putInt("writer", android.os.Process.myPid()).commit())
                return@runBlocking
            }
        }
        try {
            if (phase == "verify") {
                assertTrue(marker.contains("writer"))
                assertNotEquals(marker.getInt("writer", -1), android.os.Process.myPid())
            }
            val db = open()
            try {
                assertEquals(listOf(row), db.expenseDao().getPendingExpensesList())
                assertEquals(0, db.expenseDao().approvePendingTransactions(listOf(row.id)))
            } finally { db.close() }
        } finally {
            marker.edit().clear().commit()
            context.deleteDatabase(name)
        }
    }
}
