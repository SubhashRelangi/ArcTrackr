package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.2 Batch 3.1 — Genuine RED evidence tests targeting unmodified HEAD `01e60c7`.
 * Reproduces BR-002 (stale snapshot write), BR-004 (silent invalidation failure),
 * and BR-006 (ambiguous same-type, beneficiary, and previous/current balances).
 */
class Phase1102Batch31RedEvidenceTest {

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
    fun red31_01_br002_staleSnapshotMustNotPersistObservationAfterReassignment() = runBlocking {
        val acctA = bank("hdfc", "HDFC Bank", "1234")
        val acctB = bank("sbi", "SBI", "5678")
        accountRepo.upsert(acctA)
        accountRepo.upsert(acctB)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_race_a", accountId = acctA.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.12,000.00."
            )
        ).toInt()

        // Intercept insertObservationIfEligible to simulate intervening reassignment from A -> B right before write.
        val racingBalDao = object : AccountBalanceDao by balDao {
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
                expenseDao.updateAccountId(txId, acctB.id)
                return balDao.insertObservationIfEligible(
                    id, accountId, amountMinor, balanceType, reliability, source, sourceKey,
                    transactionId, effectiveAtMillis, observedAtMillis, timestampPrecision,
                    reconciliationState, discrepancyMinor, note, expectedRawText, expectedInstrumentType,
                    expectedType, expectedDateMillis, expectedNotificationKey,
                    expectedInstitutionId, expectedAccountSuffix, expectedCanonicalInstitutionId,
                    expectedExpenseAccountSuffix, expectedTimestampPrecision, expectedSource
                )
            }
        }
        val mgr = HistoricalBalanceRecoveryManager(expenseDao, racingBalDao, accountRepo)
        val report = mgr.recoverAll()

        assertEquals("Stale observation must NOT be inserted against old account A", 0, report.newObservationsRecovered)
        assertTrue("No observation may exist on account A after reassignment", balDao.getObservationsForAccount(acctA.id).isEmpty())
        assertEquals(acctB.id, expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun red31_02_br004_invalidationFailureOnReassignMustFailOperationNotSilentlyCommit() = runBlocking {
        val acctA = bank("hdfc", "HDFC Bank", "1234")
        val acctB = bank("sbi", "SBI", "5678")
        accountRepo.upsert(acctA)
        accountRepo.upsert(acctB)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_inv_fail", accountId = acctA.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.12,000.00."
            )
        ).toInt()
        HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo).recoverAll()
        assertEquals(1, balDao.getObservationsForAccount(acctA.id).size)

        val failingBalDao = object : AccountBalanceDao by balDao {
            override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int {
                throw RuntimeException("Simulated SQLite invalidation failure")
            }
        }
        val recon = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = failingBalDao)
        val res = recon.reassignAccount(txId, acctB.id)
        assertTrue("Reassign must NOT silently succeed when mandatory observation invalidation fails", res.isFailure)
    }

    @Test
    fun red31_03_br006_contradictoryAvailableBalancesFlaggedAmbiguousAndWithheld() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_amb_bal", accountId = sbi.id, accountSuffix = "1234",
                source = "SMS_HISTORY",
                rawText = "Your SBI A/c XX1234 was debited Rs.500. Available balance Rs.5,000. Available balance Rs.8,000."
            )
        )
        val report = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo).recoverAll()
        assertEquals("Contradictory same-type balances must NOT produce a verified observation", 0, report.newObservationsRecovered)
        assertEquals("Ambiguous balance diagnostic counter must increment", 1, report.ambiguousBalance)
    }

    @Test
    fun red31_04_br006_beneficiaryBalanceDoesNotPolluteOwnerAccount() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Transfer", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_ben_bal", accountId = sbi.id, accountSuffix = "1234",
                source = "SMS_HISTORY",
                rawText = "Your SBI A/c XX1234 was debited Rs.500. Available balance Rs.4,000. Beneficiary HDFC balance Rs.9,000."
            )
        )
        val report = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo).recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(400_000L, balDao.getObservationsForAccount(sbi.id).single().amountMinor)
    }

    @Test
    fun red31_05_br006_previousAndCurrentBalanceMappedDistinctlyWithoutFalseAmbiguity() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_prev_curr", accountId = sbi.id, accountSuffix = "1234",
                source = "SMS_HISTORY",
                rawText = "SBI A/c XX1234 debited Rs.500. Previous balance Rs.8,000. Current balance Rs.7,500."
            )
        ).toInt()
        val exp = expenseDao.getExpenseById(txId)!!
        AccountBalanceObservationRecorder.recoverFromExpense(balDao, sbi, exp, accountRepo)
        val obs = balDao.getObservationsForAccount(sbi.id).associateBy { it.balanceType }
        assertEquals(750_000L, obs[BalanceObservationType.AVAILABLE_BALANCE.name]?.amountMinor)
        assertEquals(800_000L, obs[BalanceObservationType.OPENING_BALANCE.name]?.amountMinor)
    }
}
