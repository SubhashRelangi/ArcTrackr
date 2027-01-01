package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Budget
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.MockData
import com.subhashrelangi.arctrackr.data.TransactionCategory
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.FinancialMoney
import com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.OffsetDateTime
import java.util.TimeZone

/**
 * Phase 1.9 Batch 1 — Isolated Android SQLite verification.
 * Runs exclusively against an isolated in-memory Room database with synthetic data.
 */
@RunWith(AndroidJUnit4::class)
class Phase19Batch1DeviceTest {

    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun scenarioH_demoModeEnterAndExitPreservesAllRealUserRecords() = runBlocking {
        // Seed genuine-user-like synthetic records
        val realAcct = KnownFinancialAccount(
            id = "hdfc_bank_account_7711",
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "7711",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        db.knownFinancialAccountDao().insert(realAcct)
        val realCat = TransactionCategory(id = "custom_pets", name = "Pets", iconKey = "pets", colorKey = "teal", isSystem = false)
        db.transactionCategoryDao().upsert(realCat)
        val realBudget = Budget(id = "real_budget_1", name = "Groceries Monthly", amountLimit = 12000.0, periodType = "MONTHLY", isEnabled = true)
        db.budgetDao().insert(realBudget)
        val realExpId = db.expenseDao().insert(
            Expense(
                amount = 1850.50,
                merchant = "Real Vet Clinic",
                dateMillis = ms("2026-12-10T10:00:00+05:30"),
                type = "Debit",
                accountId = realAcct.id,
                accountSuffix = "7711",
                categoryId = realCat.id,
                source = "MANUAL",
                notificationKey = "manual_real_1"
            )
        ).toInt()

        // Enter & Exit demo mode through production MockData lifecycle
        MockData.seedCompleteDemoData(db)
        MockData.clearDemoData(db)

        // Verify ZERO real records were modified or deleted (FIN-043)
        assertEquals(1, db.expenseDao().getCount())
        val afterExp = db.expenseDao().getExpenseById(realExpId)
        assertNotNull(afterExp)
        assertEquals("Real Vet Clinic", afterExp!!.merchant)
        assertEquals(185050L, afterExp.amountMinor)
        assertEquals(1, db.knownFinancialAccountDao().getAll().size)
        assertEquals(realAcct.id, db.knownFinancialAccountDao().getAll().single().id)
        assertEquals(1, db.budgetDao().getAll().size)
        assertEquals(realBudget.id, db.budgetDao().getAll().single().id)
        assertEquals(1, db.transactionCategoryDao().getAll().count { it.id == realCat.id })
    }

    @Test
    fun reviewDismissalIgnoreAndLinkedTransferDeletionInSqlite() = runBlocking {
        val dao = db.expenseDao()
        val mgr = TransactionManager(dao, db.transactionCategoryDao())

        // 1. Pending SMS expense declined -> deleted + tombstoned
        val decId = dao.insert(
            Expense(amount = 500.0, merchant = "Decline Me", dateMillis = ms("2026-12-15T10:00:00+05:30"),
                type = "Debit", isPending = true, source = "SMS_HISTORY", notificationKey = "sms_b1_dec")
        ).toInt()
        assertTrue(mgr.dismissTransaction(decId).getOrThrow())
        assertNull(dao.getExpenseById(decId))
        assertTrue(dao.isSourceKeyTombstoned("sms_b1_dec"))

        // 2. Unlinked account ignored -> strictly stays isPending = true
        val ignId = dao.insert(
            Expense(amount = 750.0, merchant = "Ignore Acct", dateMillis = ms("2026-12-15T11:00:00+05:30"),
                type = "Debit", isPending = true, source = "SMS_HISTORY", notificationKey = "sms_b1_ign")
        ).toInt()
        val ignAfter = mgr.ignoreAccountReview(ignId).getOrThrow()
        assertTrue(ignAfter.isPending)
        assertTrue(dao.getExpenseById(ignId)!!.isPending)

        // 3. Linked transfer delete single leg -> surviving leg moves to pending Review
        val t1 = dao.insert(
            Expense(amount = 5000.0, merchant = "Self Out", dateMillis = ms("2026-12-15T12:00:00+05:30"),
                type = "Debit", relationshipType = TransactionRelationshipType.SELF_TRANSFER,
                relationshipId = "pair-sql-1", accountId = "b1", source = "SMS_HISTORY", notificationKey = "sms_b1_t1")
        ).toInt()
        val t2 = dao.insert(
            Expense(amount = 5000.0, merchant = "Self In", dateMillis = ms("2026-12-15T12:00:00+05:30"),
                type = "Credit", relationshipType = TransactionRelationshipType.SELF_TRANSFER,
                relationshipId = "pair-sql-1", accountId = "b2", source = "SMS_HISTORY", notificationKey = "sms_b1_t2")
        ).toInt()
        assertEquals(1, mgr.deleteTransferTransaction(t1, deleteBoth = false).getOrThrow())
        assertTrue(dao.isSourceKeyTombstoned("sms_b1_t1"))
        val surv = dao.getExpenseById(t2)!!
        assertTrue(surv.isPending)
        assertNull(surv.relationshipId)

        // 4. Delete both legs atomically
        val t3 = dao.insert(
            Expense(amount = 2000.0, merchant = "Both Out", dateMillis = ms("2026-12-16T12:00:00+05:30"),
                type = "Debit", relationshipType = TransactionRelationshipType.SELF_TRANSFER,
                relationshipId = "pair-sql-2", accountId = "b1", source = "SMS_HISTORY", notificationKey = "sms_b1_t3")
        ).toInt()
        dao.insert(
            Expense(amount = 2000.0, merchant = "Both In", dateMillis = ms("2026-12-16T12:00:00+05:30"),
                type = "Credit", relationshipType = TransactionRelationshipType.SELF_TRANSFER,
                relationshipId = "pair-sql-2", accountId = "b2", source = "SMS_HISTORY", notificationKey = "sms_b1_t4")
        )
        assertEquals(2, mgr.deleteTransferTransaction(t3, deleteBoth = true).getOrThrow())
        assertTrue(dao.isSourceKeyTombstoned("sms_b1_t3"))
        assertTrue(dao.isSourceKeyTombstoned("sms_b1_t4"))
    }

    @Test
    fun monthlySeparationRefundsAndPaisePrecisionInSqlite() = runBlocking {
        val ist = TimeZone.getTimeZone("Asia/Kolkata")
        val dao = db.expenseDao()
        dao.insert(Expense(amount = 1000.0, merchant = "Oct", dateMillis = ms("2026-10-10T10:00:00+05:30"), type = "Debit"))
        dao.insert(Expense(amount = 2000.0, merchant = "Nov", dateMillis = ms("2026-11-10T10:00:00+05:30"), type = "Debit",
            relationshipType = TransactionRelationshipType.PURCHASE, relationshipId = "cross-1"))
        dao.insert(Expense(amount = 3000.0, merchant = "Dec", dateMillis = ms("2026-12-10T10:00:00+05:30"), type = "Debit"))
        dao.insert(Expense(amount = 400.0, merchant = "Nov Refund in Dec", dateMillis = ms("2026-12-12T10:00:00+05:30"),
            type = "Credit", relationshipType = TransactionRelationshipType.REFUND, relationshipId = "cross-1"))
        dao.insert(Expense(amount = 500.0, merchant = "Pending Unk", dateMillis = ms("2026-12-14T10:00:00+05:30"),
            type = "Unknown", isPending = true))
        dao.insert(Expense(amount = 12.75, merchant = "Paise Coffee", dateMillis = ms("2026-12-15T10:00:00+05:30"), type = "Debit"))

        val all = dao.getAllExpensesList()
        val octSum = FinancialSummaryEngine.summarize(all, FinancialPeriodEngine.monthBounds("2026-10", ist))
        val novSum = FinancialSummaryEngine.summarize(all, FinancialPeriodEngine.monthBounds("2026-11", ist))
        val decSum = FinancialSummaryEngine.summarize(all, FinancialPeriodEngine.monthBounds("2026-12", ist))

        assertEquals(100000L, octSum.netSpendingPaise)
        assertEquals(200000L, novSum.netSpendingPaise)
        assertEquals(301275L, decSum.grossExpensesPaise)
        assertEquals(40000L, decSum.refundsPaise)
        assertEquals(261275L, decSum.netSpendingPaise)
        assertEquals(1, decSum.pendingCount)
        assertEquals(1, decSum.unknownCount)
        assertEquals("₹2,612.75", FinancialMoney.formatPaise(decSum.netSpendingPaise))
    }
}
