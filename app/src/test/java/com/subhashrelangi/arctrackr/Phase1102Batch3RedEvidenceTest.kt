package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationPolicy
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.ExistingAccountMatchDecision
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.SuffixEvidenceKind
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.2 Batch 3 — RED evidence tests targeting unmodified HEAD `4f68d4f`.
 * Verifies real pre-existing defects for AID-008 (balance semantics, zero balance,
 * non-bank balance filtering, conflicting-account balance isolation) and RCS-011
 * (legacy noncanonical account identity compatibility).
 */
class Phase1102Batch3RedEvidenceTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var balDao: FakeAccountBalanceDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var recon: AccountReconciliationManager

    private val baseTime = 1767300000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        accountDao = FakeKnownFinancialAccountDao()
        rejectedDao = FakeRejectedFinancialAccountDao()
        balDao = FakeAccountBalanceDao()
        expenseDao.linkedAccountDaoForConditionalChecks = accountDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        accountRepo = KnownFinancialAccountRepository(accountDao, rejectedDao)
        recon = AccountReconciliationManager(expenseDao, accountRepo)
    }

    private fun hdfc(suffix: String = "1234", source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create("hdfc", "HDFC Bank", suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    private fun ippb(suffix: String = "1234", source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create("ippb", "IPPB", suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    @Test
    fun red01_verifiedZeroBalanceMustBeRecoveredAsZeroMinor() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val exp = Expense(
            id = 1, amount = 500.0, merchant = "Store", type = "Debit",
            dateMillis = baseTime, notificationKey = "sms_zero_1", accountId = acct.id,
            accountSuffix = "1234", source = "SMS_HISTORY",
            rawText = "HDFC Bank A/c XX1234 debited by Rs.500.00. Avl Bal Rs.0.00."
        )
        val count = AccountBalanceObservationRecorder.recoverFromExpense(balDao, acct, exp)
        assertEquals("Verified zero balance must be recovered", 1, count)
        assertEquals(0L, balDao.getAllObservations().single().amountMinor)
    }

    @Test
    fun red02_ledgerClosingOpeningBalancesPreserveDistinctTypes() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val ledgerExp = Expense(
            id = 2, amount = 100.0, merchant = "M", type = "Debit",
            dateMillis = baseTime, notificationKey = "sms_led_1", accountId = acct.id,
            accountSuffix = "1234", source = "SMS_HISTORY",
            rawText = "HDFC A/c XX1234 debited Rs.100. Ledger Bal Rs.4,500.50."
        )
        val closingExp = ledgerExp.copy(
            id = 3, notificationKey = "sms_cls_1",
            rawText = "HDFC A/c XX1234 debited Rs.100. Closing Bal Rs.4,200.00."
        )
        val openingExp = ledgerExp.copy(
            id = 4, notificationKey = "sms_opn_1",
            rawText = "HDFC A/c XX1234 credited Rs.100. Opening Bal Rs.4,100.00."
        )
        AccountBalanceObservationRecorder.recoverFromExpense(balDao, acct, ledgerExp)
        AccountBalanceObservationRecorder.recoverFromExpense(balDao, acct, closingExp)
        AccountBalanceObservationRecorder.recoverFromExpense(balDao, acct, openingExp)
        val byKey = balDao.getAllObservations().associateBy { it.sourceKey }
        assertEquals(BalanceObservationType.LEDGER_BALANCE.name, byKey["sms_led_1"]?.balanceType)
        assertEquals(BalanceObservationType.CLOSING_BALANCE.name, byKey["sms_cls_1"]?.balanceType)
        assertEquals(BalanceObservationType.OPENING_BALANCE.name, byKey["sms_opn_1"]?.balanceType)
    }

    @Test
    fun red03_nonBankBalancesUpiLiteRewardsLoanFdMustNotBecomeBankBalance() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val samples = listOf(
            "HDFC A/c XX1234 debited Rs.100. UPI Lite balance Rs.500.00.",
            "HDFC A/c XX1234 debited Rs.100. Reward points balance 1250.",
            "HDFC A/c XX1234 debited Rs.5000. Loan outstanding Rs.2,50,000.00.",
            "HDFC A/c XX1234 debited Rs.10000. Fixed Deposit balance Rs.1,00,000.00."
        )
        samples.forEachIndexed { idx, txt ->
            val exp = Expense(
                id = 10 + idx, amount = 100.0, merchant = "M", type = "Debit",
                dateMillis = baseTime + idx, notificationKey = "sms_nb_$idx",
                accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = txt
            )
            AccountBalanceObservationRecorder.recoverFromExpense(balDao, acct, exp)
        }
        assertTrue(
            "UPI Lite, reward points, loan outstanding, and FD balances must NOT pollute bank balance observations",
            balDao.getAllObservations().isEmpty()
        )
    }

    @Test
    fun red04_conflictingBankRawTextMustNotRecordBalanceOnMismatchedAccount() = runBlocking {
        val p = ippb("1234")
        accountRepo.upsert(p)
        val hdfcExp = Expense(
            id = 20, amount = 500.0, merchant = "Shop", type = "Debit",
            dateMillis = baseTime, notificationKey = "sms_conf_1",
            accountId = p.id, accountSuffix = "1234", source = "SMS_HISTORY",
            rawText = "Your HDFC Bank A/c XX1234 debited by Rs.500.00. Avl Bal Rs.99,000.00."
        )
        val count = AccountBalanceObservationRecorder.recoverFromExpense(balDao, p, hdfcExp)
        assertEquals("HDFC balance must NOT be attached to IPPB account", 0, count)
    }

    @Test
    fun red05_rcs011_legacyAccountReusedWithoutCreatingDuplicateCanonicalRow() {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc_bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        accountDao.insert(legacy)

        val incomingCanonical = hdfc("1234", source = AccountSource.HISTORICAL_SMS)
        val result = accountRepo.upsert(incomingCanonical)

        assertEquals("Must reuse unique legacy persisted account ID", legacy.id, result.id)
        assertEquals("Must NOT create duplicate account row", 1, accountRepo.getCount())
        assertEquals(AccountSource.USER_CONFIRMED, result.source)
    }

    @Test
    fun red06_rcs011_policyMatchesUniqueLegacyAccountInsteadOfRegisterNew() {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc_bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        val identity = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            evidenceSource = "BODY_AND_SENDER",
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
            suffixEvidence = SuffixEvidenceKind.OWNER_ACCOUNT_CLAUSE
        )
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(
            identity = identity,
            lifecycleOutcome = AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED,
            existingAccounts = listOf(legacy)
        )
        assertTrue(
            "Policy must match unique legacy canonical-equivalent account",
            eval.existingAccountMatch is ExistingAccountMatchDecision.Matched
        )
        assertEquals(legacy.id, eval.existingMatchedAccount?.id)
    }

    @Test
    fun red07_rcs011_findByExactResolvesUniqueLegacyAccount() {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc_bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        accountDao.insert(legacy)
        val found = accountRepo.findByExact("hdfc", InstrumentType.BANK_ACCOUNT, "1234")
        assertNotNull("findByExact must resolve unique legacy canonical-equivalent row", found)
        assertEquals(legacy.id, found!!.id)
    }
}
