package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.2 Batch 3.2 — Genuine RED evidence tests targeting unmodified HEAD `f1da444`.
 *
 * Reproduces:
 * - B32-001: Stale existing non-manual observations retained after rawText correction, removal, or conflict.
 * - B32-002: `restoreRejectedAccount()` deletes the rejection record before `upsert` throws
 *   `AccountIdentityConflictException` and returns `Result.failure()` instead of throwing for rollback.
 * - B32-005: `FakeAccountBalanceDao.insertObservationIfEligible` mirrors production SQL gap (checks only
 *   rawText/accountId/instrumentType/exact rejection id, missing dateMillis/type/sourceKey/canonical rejection).
 */
class Phase1102Batch32RedEvidenceTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var balDao: FakeAccountBalanceDao
    private lateinit var accountRepo: KnownFinancialAccountRepository

    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        accountDao = FakeKnownFinancialAccountDao()
        rejectedDao = FakeRejectedFinancialAccountDao()
        balDao = FakeAccountBalanceDao()
        expenseDao.linkedAccountDaoForConditionalChecks = accountDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        balDao.linkedExpenseDaoForConditionalChecks = expenseDao
        balDao.linkedAccountDaoForConditionalChecks = accountDao
        balDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        accountRepo = KnownFinancialAccountRepository(accountDao, rejectedDao)
    }

    private fun bank(id: String, name: String, suffix: String) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

    @Test
    fun red32_01_b32001_correctedRawTextBalanceMustUpdateStaleObservation() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_b32_corr", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()

        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        val first = mgr.recoverAll()
        assertEquals(1, first.newObservationsRecovered)
        assertEquals(500_000L, balDao.getObservationsForAccount(acct.id).single().amountMinor)

        // Underlying evidence corrected from Rs.5,000.00 to Rs.7,000.00.
        val existing = expenseDao.getExpenseById(txId)!!
        expenseDao.update(existing.copy(rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.7,000.00."))

        mgr.recoverAll()
        val obsAfter = balDao.getObservationsForAccount(acct.id)
        assertEquals("Expected single updated observation", 1, obsAfter.size)
        assertEquals("Expected corrected balance Rs.7,000.00 (700000 paise)", 700_000L, obsAfter.single().amountMinor)
    }

    @Test
    fun red32_02_b32001_removedBalanceFromRawTextMustRemoveStaleObservation() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_b32_rem", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()

        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)

        // Balance removed from rawText entirely.
        val existing = expenseDao.getExpenseById(txId)!!
        expenseDao.update(existing.copy(rawText = "HDFC A/c XX1234 debited Rs.500 at Shop."))

        mgr.recoverAll()
        assertTrue(
            "Stale non-manual observation must be removed when evidence no longer contains a balance",
            balDao.getObservationsForAccount(acct.id).isEmpty()
        )
    }

    @Test
    fun red32_03_b32001_transactionManagerTypeOrDateChangeMustInvalidateStaleObservation() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_b32_tm", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()

        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)
        assertEquals(decMillis, balDao.getObservationsForAccount(acct.id).single().effectiveAtMillis)

        // User edits transaction timestamp via TransactionManager.
        val tm = TransactionManager(expenseDao)
        val newDate = decMillis + 86_400_000L
        assertTrue(tm.updateTransaction(txId, dateMillis = newDate).isSuccess)

        mgr.recoverAll()
        val obsAfter = balDao.getObservationsForAccount(acct.id)
        assertEquals(1, obsAfter.size)
        assertEquals("Observation timestamp must reflect updated transaction date", newDate, obsAfter.single().effectiveAtMillis)
    }

    @Test
    fun red32_04_b32002_failedRestoreDueToConflictMustPreserveRejection() = runBlocking {
        // Two competing legacy noncanonical rows sharing canonical identity (hdfc, BANK_ACCOUNT, 1234).
        val legacy1 = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.HISTORICAL_SMS
        )
        val legacy2 = KnownFinancialAccount(
            id = "hdfcbk_bank_account_1234",
            institutionId = "hdfcbk",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.HISTORICAL_SMS
        )
        accountDao.insert(legacy1)
        accountDao.insert(legacy2)

        val rejection = RejectedFinancialAccount.create(
            institutionId = "hdfc",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            accountSuffix = "1234",
            displayLabel = "HDFC Bank"
        )
        rejectedDao.upsert(rejection)

        val recMgr = AccountReconciliationManager(expenseDao, accountRepo)
        val result = recMgr.restoreRejectedAccount(rejection.id)

        assertTrue("Expected failure on competing legacy identity conflict", result.isFailure)
        assertNotNull(
            "CRITICAL B32-002: Rejection record MUST remain persisted after failed restoration",
            rejectedDao.getById(rejection.id)
        )
    }
}
