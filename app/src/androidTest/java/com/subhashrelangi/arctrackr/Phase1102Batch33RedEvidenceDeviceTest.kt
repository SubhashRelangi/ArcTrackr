package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 1.10.2 Batch 3.3 — Genuine RED reproduction tests targeting unmodified HEAD `844b659`
 * on real isolated Room v14 databases (emulator-only).
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch33RedEvidenceDeviceTest {

    private lateinit var context: Context
    private val cleanupDbs = mutableListOf<String>()
    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @After
    fun tearDown() {
        cleanupDbs.forEach { context.deleteDatabase(it) }
    }

    private fun tempDb(name: String): String {
        cleanupDbs.add(name)
        context.deleteDatabase(name)
        return name
    }

    private fun openDiskDb(name: String): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12,
                AppDatabase.MIGRATION_12_13,
                AppDatabase.MIGRATION_13_14
            )
            .build()

    private fun bank(id: String, name: String, suffix: String) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

    @Test
    fun red33_01_b33001_updateTransactionCommitsExpenseWhenObsDeleteFails() = runBlocking {
        val dbName = tempDb("red33_update_atomicity.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "r33_u1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()
        assertEquals(1, db.accountBalanceDao().getObservationsForAccount(acct.id).size)

        val failingBalDao = object : AccountBalanceDao by db.accountBalanceDao() {
            override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int {
                throw RuntimeException("Injected invalidation failure")
            }
        }
        val tm = TransactionManager(db.expenseDao(), db.transactionCategoryDao(), failingBalDao, database = db)
        val res = tm.updateTransaction(txId, dateMillis = decMillis + 86_400_000L)
        assertTrue(res.isFailure)
        db.close()

        val reopened = openDiskDb(dbName)
        assertEquals(
            "CRITICAL B33-001: Expense dateMillis MUST roll back when observation invalidation fails",
            decMillis,
            reopened.expenseDao().getExpenseById(txId)!!.dateMillis
        )
        assertEquals(1, reopened.accountBalanceDao().getObservationsForAccount(acct.id).size)
        reopened.close()
    }

    @Test
    fun red33_02_b33001_deleteTransactionCommitsDeleteWhenObsDeleteFails() = runBlocking {
        val dbName = tempDb("red33_delete_atomicity.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "r33_d1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()

        val failingBalDao = object : AccountBalanceDao by db.accountBalanceDao() {
            override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int {
                throw RuntimeException("Injected invalidation failure")
            }
        }
        val tm = TransactionManager(db.expenseDao(), db.transactionCategoryDao(), failingBalDao, database = db)
        val res = tm.deleteTransaction(txId)
        assertTrue(res.isFailure)
        db.close()

        val reopened = openDiskDb(dbName)
        assertNotNull(
            "CRITICAL B33-001: Deleted expense MUST roll back when observation invalidation fails",
            reopened.expenseDao().getExpenseById(txId)
        )
        reopened.close()
    }

    @Test
    fun red33_03_b33002_changedExpenseAccountSuffixMustBlockStaleInsert() = runBlocking {
        val dbName = tempDb("red33_suffix_guard.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "r33_s1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val raw = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
        // Mutate ONLY expense.accountSuffix while keeping accountId unchanged!
        db.expenseDao().update(db.expenseDao().getExpenseById(txId)!!.copy(accountSuffix = "9999"))

        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val racingDao = object : AccountBalanceDao by db.accountBalanceDao() {
            override suspend fun insertObservationIfEligible(
                id: String, accountId: String, amountMinor: Long, balanceType: String,
                reliability: String, source: String, sourceKey: String?, transactionId: Int,
                effectiveAtMillis: Long, observedAtMillis: Long, timestampPrecision: String,
                reconciliationState: String, discrepancyMinor: Long?, note: String?,
                expectedRawText: String, expectedInstrumentType: String,
                expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
                expectedInstitutionId: String?, expectedAccountSuffix: String,
                expectedCanonicalInstitutionId: String?, expectedExpenseAccountSuffix: String?,
                expectedTimestampPrecision: String?, expectedSource: String?
            ): Long {
                return db.accountBalanceDao().insertObservationIfEligible(
                    id, accountId, amountMinor, balanceType, reliability, source, sourceKey,
                    transactionId, effectiveAtMillis, observedAtMillis, timestampPrecision,
                    reconciliationState, discrepancyMinor, note, expectedRawText, expectedInstrumentType,
                    expectedType, expectedDateMillis, expectedNotificationKey,
                    expectedInstitutionId, expectedAccountSuffix, expectedCanonicalInstitutionId,
                    expectedExpenseAccountSuffix, expectedTimestampPrecision, expectedSource
                )
            }
        }
        // Directly compare stale snapshot (suffix 1234) against mutated expense (suffix 9999).
        val snapshotSuffix = "1234"
        assertEquals("9999", db.expenseDao().getExpenseById(txId)!!.accountSuffix)
        val rowId = racingDao.insertObservationIfEligible(
            "o_stale_exp_sfx", acct.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "r33_s1", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis, "r33_s1",
            acct.institutionId, snapshotSuffix, acct.institutionId,
            snapshotSuffix, "UNKNOWN_LEGACY", "SMS_HISTORY"
        )
        assertTrue(
            "B33-002: Stale expense accountSuffix must block observation insert (actual rowId=$rowId)",
            rowId <= 0L
        )
        db.close()
    }

    @Test
    fun red33_04_b33005_rawTextClearedLeavesStaleObservationForever() = runBlocking {
        val dbName = tempDb("red33_rawtext_null.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "r33_null", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val mgr = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)

        // Clear rawText (makes expense ineligible for getBalanceRecoveryBatch!).
        db.expenseDao().update(db.expenseDao().getExpenseById(txId)!!.copy(rawText = null))

        mgr.recoverAll()
        assertTrue(
            "B33-005: Stale non-manual observation must be cleaned up when rawText becomes null",
            db.accountBalanceDao().getObservationsForAccount(acct.id).isEmpty()
        )
        db.close()
    }
}
