package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountIdentityConflictException
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReconciliationState
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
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
import com.subhashrelangi.arctrackr.engine.finance.ComputedAccountBalance
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.2 Batch 3 — Historical Balance Recovery (AID-008), Exact Money & Freshness,
 * Manual Reconciliation Protection, Lifecycle Recovery, and Legacy Compatibility (RCS-011)
 * JVM Regression Suite (33 scenarios).
 */
class Phase1102Batch3RecoveryTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var balDao: FakeAccountBalanceDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var recon: AccountReconciliationManager
    private lateinit var recovery: HistoricalBalanceRecoveryManager

    private val octMillis = 1760000000000L
    private val decMillis = 1765500000000L
    private val janMillis = 1767300000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        accountDao = FakeKnownFinancialAccountDao()
        rejectedDao = FakeRejectedFinancialAccountDao()
        balDao = FakeAccountBalanceDao()
        expenseDao.linkedAccountDaoForConditionalChecks = accountDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        accountRepo = KnownFinancialAccountRepository(accountDao, rejectedDao)
        recon = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = balDao)
        recovery = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
    }

    private fun bank(instId: String, name: String, suffix: String, source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(instId, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    private fun card(instId: String, name: String, suffix: String) =
        KnownFinancialAccount.create(instId, name, suffix, InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

    // =========================================================================
    // 1. INR Formatting, Multi-Bank Coverage & Semantic Classification (1..12)
    // =========================================================================

    @Test
    fun b3_01_inrFormatsExactPaiseWithoutRoundingErrors() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val cases = listOf(
            "HDFC A/c XX1234 debited Rs.100. Avl Bal ₹1,409." to 140900L,
            "HDFC A/c XX1234 debited Rs.100. Avl Bal ₹1,409.00." to 140900L,
            "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs. 1,409.50." to 140950L,
            "HDFC A/c XX1234 debited Rs.100. Avl Bal INR 1409.50." to 140950L,
            "HDFC A/c XX1234 debited Rs.100. Avl Bal ₹1,23,456.78." to 12345678L,
            "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs 0.00." to 0L,
            "HDFC A/c XX1234 debited Rs.100. Avl Bal INR 10,00,000.00." to 100000000L
        )
        cases.forEachIndexed { idx, (raw, expected) ->
            expenseDao.insert(
                Expense(
                    amount = 100.0, merchant = "M$idx", type = "Debit", dateMillis = decMillis + idx,
                    notificationKey = "sms_inr_$idx", accountId = hdfc.id, accountSuffix = "1234",
                    source = "SMS_HISTORY", rawText = raw, timestampPrecision = "EXPLICIT_DATE_TIME"
                )
            )
        }
        val report = recovery.recoverAll()
        assertEquals(7, report.newObservationsRecovered)
        val byKey = balDao.getAllObservations().associateBy { it.sourceKey }
        cases.forEachIndexed { idx, (_, expected) ->
            assertEquals("Case $idx", expected, byKey["sms_inr_$idx"]?.amountMinor)
        }
    }

    @Test
    fun b3_02_multiBankSyntheticMessagesRecoverAcrossSupportedInstitutions() = runBlocking {
        val banks = listOf(
            Triple("sbi", "SBI", "Your SBI A/c XX1001 debited by Rs.500.00. Avl Bal Rs.4,250.75."),
            Triple("ippb", "IPPB", "Rs.250 credited to your IPPB A/c XX1002. Available balance INR 1,250.00."),
            Triple("apgb", "APGBank", "Your APGB account ending 1003 has been debited by INR 100. Available Balance Rs.2,500."),
            Triple("icici", "ICICI Bank", "ICICI Bank A/c XX1004 debited Rs.300. Avl Bal Rs.12,345.67."),
            Triple("axis", "Axis Bank", "Axis Bank A/c XX1005 debited Rs.450. Avl Bal Rs.8,900.00."),
            Triple("canara", "Canara Bank", "Canara Bank A/c XX1006 credited Rs.1,000. Avl Bal Rs.21,000.50."),
            Triple("union", "Union Bank", "Union Bank A/c XX1007 debited Rs.200. Avl Bal Rs.5,600.00."),
            Triple("kotak", "Kotak Bank", "Kotak Bank A/c XX1008 debited Rs.150. Avl Bal Rs.3,450.25.")
        )
        banks.forEachIndexed { idx, (id, name, txt) ->
            val suffix = (1001 + idx).toString()
            val acct = bank(id, name, suffix)
            accountRepo.upsert(acct)
            expenseDao.insert(
                Expense(
                    amount = 100.0, merchant = "M$idx", type = if (txt.contains("credited")) "Credit" else "Debit",
                    dateMillis = decMillis + idx, notificationKey = "sms_mb_$idx",
                    accountId = acct.id, accountSuffix = suffix, source = "SMS_HISTORY", rawText = txt
                )
            )
        }
        val report = recovery.recoverAll()
        assertEquals(banks.size, report.newObservationsRecovered)
        assertEquals(0, report.ownershipConflict)
    }

    @Test
    fun b3_03_transactionAmountAloneNeverBecomesBalance() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(
                amount = 1500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_txonly", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "Your account was credited by Rs.750. Balance information unavailable."
            )
        )
        val report = recovery.recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    @Test
    fun b3_04_creditLimitAndAvailableCreditNeverBecomeCashBalance() = runBlocking {
        val c = card("hdfc", "HDFC Bank", "9876")
        accountRepo.upsert(c)
        expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Mall", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_card_lim", accountId = c.id, accountSuffix = "9876",
                source = "SMS_HISTORY",
                rawText = "Your credit card XX9876 was charged Rs.500. Total credit limit Rs.50,000. Available credit Rs.42,500."
            )
        )
        recovery.recoverAll()
        val computed = HybridAccountBalanceEngine.computeAccountBalance(c, balDao.getAllObservations(), expenseDao.getAllExpensesList())
        assertNull("Credit limit/available credit must NOT become card outstanding liability", computed.balancePaise)
        assertEquals(5_000_000L, computed.creditLimitPaise)
        assertEquals(4_250_000L, computed.availableCreditPaise)
    }

    @Test
    fun b3_05_minimumDueNeverBecomesOutstandingLiability() = runBlocking {
        val c = card("sbi", "SBI", "7777")
        accountRepo.upsert(c)
        expenseDao.insert(
            Expense(
                amount = 1200.0, merchant = "Bill", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_min_due", accountId = c.id, accountSuffix = "7777",
                source = "SMS_HISTORY",
                rawText = "SBI Card XX7777 statement generated. Minimum amount due Rs.600.00. Total amount due Rs.12,000.00."
            )
        )
        recovery.recoverAll()
        val computed = HybridAccountBalanceEngine.computeAccountBalance(c, balDao.getAllObservations(), expenseDao.getAllExpensesList())
        assertNull(computed.balancePaise)
        assertEquals(60_000L, computed.minimumDuePaise)
        assertEquals(1_200_000L, computed.totalDuePaise)
    }

    @Test
    fun b3_06_failedDeclinedCancelledTransactionsNeverRecordBalances() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val texts = listOf(
            "HDFC A/c XX1234 payment of Rs.300 failed. Available balance Rs.9,500.",
            "HDFC A/c XX1234 transaction of Rs.400 declined. Avl Bal Rs.9,500.",
            "HDFC A/c XX1234 payment of Rs.500 cancelled. Avl Bal Rs.9,500."
        )
        texts.forEachIndexed { idx, txt ->
            expenseDao.insert(
                Expense(
                    amount = 300.0, merchant = "M", type = "Debit", dateMillis = decMillis + idx,
                    notificationKey = "sms_fdc_$idx", accountId = acct.id, accountSuffix = "1234",
                    source = "SMS_HISTORY", rawText = txt
                )
            )
        }
        val report = recovery.recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    @Test
    fun b3_07_balancePrecedingTransactionAmountStillExtractedCorrectly() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(
                amount = 1409.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_before", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY",
                rawText = "Avl Bal Rs.41,959.00. Rs.1,409 debited from HDFC A/c XX1234. UPI Ref 123456789012."
            )
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(4_195_900L, balDao.getAllObservations().single().amountMinor)
    }

    @Test
    fun b3_08_multilineSmsWithUpiRefAndBeneficiarySuffixUsesOwnerBalance() = runBlocking {
        val acct = bank("sbi", "SBI", "1234")
        accountRepo.upsert(acct)
        val multiline = "Rs.2,000 transferred from your SBI account XX1234\nto beneficiary XX5678.\nUPI Ref 123456789012.\nAvl Bal Rs.8,500."
        expenseDao.insert(
            Expense(
                amount = 2000.0, merchant = "Transfer", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_multi", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = multiline
            )
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(850_000L, balDao.getAllObservations().single().amountMinor)
    }

    @Test
    fun b3_09_promotionalAndTruncatedSmsWithoutBalanceProduceNoObservation() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(
                amount = 100.0, merchant = "Offer", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_promo", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC exclusive! Get Rs.500 cashback on shopping today."
            )
        )
        expenseDao.insert(
            Expense(
                amount = 100.0, merchant = "Cut", type = "Debit", dateMillis = decMillis + 1,
                notificationKey = "sms_trunc", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal"
            )
        )
        val report = recovery.recoverAll()
        assertEquals(0, report.newObservationsRecovered)
    }

    @Test
    fun b3_10_unknownAccountBalanceRemainsNullNotZero() {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, emptyList(), emptyList())
        assertFalse(computed.isKnown)
        assertNull(computed.balancePaise)
        assertEquals(BalanceReliabilityState.UNKNOWN, computed.reliability)
    }

    @Test
    fun b3_11_verifiedZeroBalanceIsDistinguishableFromUnknown() {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        val obs = AccountBalanceObservation(
            id = "zero_obs", accountId = acct.id, amountMinor = 0L,
            balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
            reliability = BalanceReliabilityState.VERIFIED.name, source = "SMS_HISTORY",
            sourceKey = "sms_z", effectiveAtMillis = decMillis, observedAtMillis = decMillis,
            timestampPrecision = "EXPLICIT_DATE_TIME"
        )
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, listOf(obs), emptyList())
        assertTrue(computed.isKnown)
        assertEquals(0L, computed.balancePaise)
        assertEquals(BalanceReliabilityState.VERIFIED, computed.reliability)
    }

    @Test
    fun b3_12_recoveryPreservesOriginalExpenseFieldsUnchanged() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val original = Expense(
            amount = 777.50, merchant = "MyCustomMerchant", type = "Debit", dateMillis = octMillis,
            note = "User edited note", tag = "Groceries", categoryId = "groceries",
            notificationKey = "sms_preserve", accountId = acct.id, accountSuffix = "1234",
            source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.777.50. Avl Bal Rs.15,000.25."
        )
        val id = expenseDao.insert(original).toInt()
        val before = expenseDao.getExpenseById(id)!!
        recovery.recoverAll()
        val after = expenseDao.getExpenseById(id)!!
        assertEquals(before, after)
    }

    // =========================================================================
    // 2. Timestamps, Freshness & Manual Reconciliation Protection (13..18)
    // =========================================================================

    @Test
    fun b3_13_recoveredOctoberBalanceNeverOverwritesNewerDecemberBalance() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        balDao.upsertObservation(
            AccountBalanceObservation(
                id = "dec_obs", accountId = acct.id, amountMinor = 1_200_000L,
                balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
                reliability = BalanceReliabilityState.VERIFIED.name, source = "LIVE_NOTIFICATION",
                sourceKey = "notif_dec", effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        expenseDao.insert(
            Expense(
                amount = 200.0, merchant = "OctShop", type = "Debit", dateMillis = octMillis,
                notificationKey = "sms_oct", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.50,000.00.",
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        recovery.recoverAll()
        val octObs = balDao.getAllObservations().single { it.sourceKey == "sms_oct" }
        assertEquals("Recovered observation must preserve historical timestamp", octMillis, octObs.effectiveAtMillis)
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, balDao.getAllObservations(), emptyList())
        assertEquals(1_200_000L, computed.balancePaise)
        assertEquals(decMillis, computed.asOfMillis)
    }

    @Test
    fun b3_14_manualReconciliationProtectedAgainstOlderRecoveredSms() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        balDao.upsertObservation(
            AccountBalanceObservation(
                id = "manual_jan", accountId = acct.id, amountMinor = 700_000L,
                balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "USER_MANUAL",
                effectiveAtMillis = janMillis, observedAtMillis = janMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME",
                reconciliationState = BalanceReconciliationState.RECONCILED.name
            )
        )
        expenseDao.insert(
            Expense(
                amount = 100.0, merchant = "OldShop", type = "Debit", dateMillis = octMillis,
                notificationKey = "sms_old_5000", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.5,000.00."
            )
        )
        recovery.recoverAll()
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, balDao.getAllObservations(), emptyList())
        assertEquals(700_000L, computed.balancePaise)
        assertEquals(BalanceReliabilityState.MANUAL, computed.reliability)
        assertEquals(BalanceReconciliationState.RECONCILED, computed.reconciliationState)
    }

    @Test
    fun b3_15_manualZeroBalanceTreatedAsKnownNotMissing() {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        val manualZero = AccountBalanceObservation(
            id = "manual_zero", accountId = acct.id, amountMinor = 0L,
            balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
            reliability = BalanceReliabilityState.MANUAL.name, source = "USER_MANUAL",
            effectiveAtMillis = janMillis, observedAtMillis = janMillis,
            timestampPrecision = "EXPLICIT_DATE_TIME"
        )
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, listOf(manualZero), emptyList())
        assertTrue(computed.isKnown)
        assertEquals(0L, computed.balancePaise)
        assertEquals(BalanceReliabilityState.MANUAL, computed.reliability)
    }

    @Test
    fun b3_16_newerVerifiedSmsUpdatesCurrentWhilePreservingManualHistory() {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        val manual = AccountBalanceObservation(
            id = "manual_1", accountId = acct.id, amountMinor = 700_000L,
            balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
            reliability = BalanceReliabilityState.MANUAL.name, source = "USER_MANUAL",
            effectiveAtMillis = decMillis, observedAtMillis = decMillis,
            timestampPrecision = "EXPLICIT_DATE_TIME"
        )
        val newerBank = AccountBalanceObservation(
            id = "bank_2", accountId = acct.id, amountMinor = 650_000L,
            balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
            reliability = BalanceReliabilityState.VERIFIED.name, source = "LIVE_NOTIFICATION",
            sourceKey = "n2", effectiveAtMillis = janMillis, observedAtMillis = janMillis,
            timestampPrecision = "EXPLICIT_DATE_TIME"
        )
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, listOf(manual, newerBank), emptyList())
        assertEquals(650_000L, computed.balancePaise)
        assertEquals(BalanceReconciliationState.DISCREPANCY, computed.reconciliationState)
        assertEquals(-50_000L, computed.discrepancyPaise)
    }

    @Test
    fun b3_17_stalenessHelperDetectsOldHistoricalBalance() {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        val oldObs = AccountBalanceObservation(
            id = "old_obs", accountId = acct.id, amountMinor = 100_000L,
            balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
            reliability = BalanceReliabilityState.VERIFIED.name, source = "SMS_HISTORY",
            effectiveAtMillis = octMillis, observedAtMillis = octMillis,
            timestampPrecision = "EXPLICIT_DATE_ONLY"
        )
        val computed = HybridAccountBalanceEngine.computeAccountBalance(acct, listOf(oldObs), emptyList())
        assertTrue(computed.isStale(nowMillis = janMillis))
        assertFalse(computed.isStale(nowMillis = octMillis + 1000L))
        assertFalse(
            ComputedAccountBalance(acct.id, InstrumentType.BANK_ACCOUNT, false, null, BalanceReliabilityState.UNKNOWN, BalanceReconciliationState.NONE)
                .isStale(nowMillis = janMillis)
        )
    }

    @Test
    fun b3_18_repeatedRecoveryIsStrictlyIdempotent() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(
                amount = 100.0, merchant = "Cafe", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_idem", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.9,999.00."
            )
        )
        val r1 = recovery.recoverAll()
        val r2 = recovery.recoverAll()
        val r3 = recovery.recoverAll()
        assertEquals(1, r1.newObservationsRecovered)
        assertEquals(0, r2.newObservationsRecovered)
        assertEquals(1, r2.existingObservationsSkipped)
        assertEquals(0, r3.newObservationsRecovered)
        assertEquals(1, balDao.getAllObservations().size)
    }

    // =========================================================================
    // 3. Account Assignment, Reassignment & Unlink Recovery (19..24)
    // =========================================================================

    @Test
    fun b3_19_assignAccountRecoversMissingObservation() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_assign", accountId = null, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.12,000.00."
            )
        ).toInt()
        assertTrue(balDao.getAllObservations().isEmpty())

        assertTrue(recon.assignAccount(txId, acct.id).isSuccess)
        val obs = balDao.getObservationsForAccount(acct.id)
        assertEquals(1, obs.size)
        assertEquals(1_200_000L, obs.single().amountMinor)
    }

    @Test
    fun b3_20_reassignAccountRemovesOldNonManualObservationAndRefusesConflictingNewAccount() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val ippb = bank("ippb", "IPPB", "1234")
        accountRepo.upsert(hdfc)
        accountRepo.upsert(ippb)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_reassign", accountId = hdfc.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC Bank A/c XX1234 debited Rs.500. Avl Bal Rs.18,000.00."
            )
        ).toInt()
        recovery.recoverAll()
        assertEquals(1, balDao.getObservationsForAccount(hdfc.id).size)

        // Manual reconciliation on HDFC must be preserved!
        balDao.upsertObservation(
            AccountBalanceObservation(
                id = "hdfc_manual", accountId = hdfc.id, amountMinor = 2_000_000L,
                balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "USER_MANUAL",
                transactionId = txId, effectiveAtMillis = janMillis, observedAtMillis = janMillis
            )
        )

        assertTrue(recon.reassignAccount(txId, ippb.id).isSuccess)
        val hdfcObs = balDao.getObservationsForAccount(hdfc.id)
        assertEquals("Only manual observation may remain on HDFC", 1, hdfcObs.size)
        assertEquals("hdfc_manual", hdfcObs.single().id)
        assertTrue("HDFC balance must NOT transfer to IPPB", balDao.getObservationsForAccount(ippb.id).isEmpty())
    }

    @Test
    fun b3_21_unlinkAccountRemovesNonManualObservationAndPreservesManual() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(
            Expense(
                amount = 300.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_unlink", accountId = hdfc.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.300. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        recovery.recoverAll()
        balDao.upsertObservation(
            AccountBalanceObservation(
                id = "m_keep", accountId = hdfc.id, amountMinor = 600_000L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "USER_MANUAL",
                effectiveAtMillis = octMillis, observedAtMillis = octMillis
            )
        )
        assertTrue(recon.unlinkAccount(txId).isSuccess)
        val remaining = balDao.getObservationsForAccount(hdfc.id)
        assertEquals(1, remaining.size)
        assertEquals("m_keep", remaining.single().id)
    }

    @Test
    fun b3_22_bulkAssignRecoversEligibleObservations() = runBlocking {
        val acct = bank("sbi", "SBI", "4455")
        accountRepo.upsert(acct)
        val id1 = expenseDao.insert(
            Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "b1", accountId = null, accountSuffix = "4455", source = "SMS_HISTORY", rawText = "SBI A/c XX4455 debited Rs.100. Avl Bal Rs.3,000.00.")
        ).toInt()
        val id2 = expenseDao.insert(
            Expense(amount = 200.0, merchant = "B", type = "Debit", dateMillis = decMillis + 1000, notificationKey = "b2", accountId = null, accountSuffix = "4455", source = "SMS_HISTORY", rawText = "SBI A/c XX4455 debited Rs.200. Avl Bal Rs.2,800.00.")
        ).toInt()
        assertTrue(recon.bulkAssign(listOf(id1, id2), acct.id).isSuccess)
        assertEquals(2, balDao.getObservationsForAccount(acct.id).size)
    }

    @Test
    fun b3_23_bulkReassignClearsOldAndDoesNotTransferMismatchedBalance() = runBlocking {
        val sbi = bank("sbi", "SBI", "4455")
        val axis = bank("axis", "Axis Bank", "4455")
        accountRepo.upsert(sbi)
        accountRepo.upsert(axis)
        val id1 = expenseDao.insert(
            Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "br1", accountId = sbi.id, accountSuffix = "4455", source = "SMS_HISTORY", rawText = "SBI A/c XX4455 debited Rs.100. Avl Bal Rs.3,000.00.")
        ).toInt()
        recovery.recoverAll()
        assertTrue(recon.bulkReassign(listOf(id1), axis.id).isSuccess)
        assertTrue(balDao.getObservationsForAccount(sbi.id).isEmpty())
        assertTrue(balDao.getObservationsForAccount(axis.id).isEmpty())
    }

    @Test
    fun b3_24_rejectedAccountNeverReceivesRecoveredObservation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(
            Expense(amount = 400.0, merchant = "X", type = "Debit", dateMillis = decMillis, notificationKey = "sms_rej_bal", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.400. Avl Bal Rs.9,000.00.")
        ).toInt()
        assertTrue(recon.rejectAccount(hdfc.id).isSuccess)
        assertEquals(0, AccountBalanceObservationRecorder.recoverFromExpense(balDao, hdfc, expenseDao.getExpenseById(txId)!!.copy(accountId = hdfc.id), accountRepo))
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    // =========================================================================
    // 4. Bounded Pagination, Failure Injection & Privacy Diagnostics (25..28)
    // =========================================================================

    @Test
    fun b3_25_boundedBatchRecoveryReportsHasMoreAndResumesFromCursor() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        repeat(5) { idx ->
            expenseDao.insert(
                Expense(
                    amount = 100.0, merchant = "M$idx", type = "Debit", dateMillis = decMillis + idx,
                    notificationKey = "sms_pg_$idx", accountId = acct.id, accountSuffix = "1234",
                    source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.${1000 + idx}.00."
                )
            )
        }
        val first = recovery.recoverAll(batchSize = 2, maxExpenses = 3)
        assertEquals(3, first.expensesExamined)
        assertEquals(3, first.newObservationsRecovered)
        assertTrue(first.hasMore)

        val second = recovery.recoverAll(batchSize = 2, maxExpenses = 5, startAfterId = first.lastExaminedExpenseId)
        assertEquals(2, second.expensesExamined)
        assertEquals(2, second.newObservationsRecovered)
        assertFalse(second.hasMore)
        assertEquals(5, balDao.getAllObservations().size)
    }

    @Test
    fun b3_26_insertFailureRecordedInAggregateReportWithoutCrashing() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(amount = 100.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "sms_fail", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.5,000.00.")
        )
        balDao.failOnInsert = true
        val report = recovery.recoverAll()
        assertEquals(1, report.databaseFailure)
        assertEquals(0, report.newObservationsRecovered)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    @Test
    fun b3_27_sameSuffixRejectedHdfcDoesNotLeakBalanceToIppb() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val ippb = bank("ippb", "IPPB", "1234")
        accountRepo.upsert(hdfc)
        accountRepo.upsert(ippb)
        assertTrue(recon.rejectAccount(hdfc.id).isSuccess)
        expenseDao.insert(
            Expense(amount = 200.0, merchant = "Post", type = "Debit", dateMillis = decMillis, notificationKey = "sms_ip", accountId = ippb.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "IPPB A/c XX1234 debited Rs.200. Avl Bal Rs.1,500.00.")
        )
        expenseDao.insert(
            Expense(amount = 300.0, merchant = "HdfcMislinked", type = "Debit", dateMillis = decMillis + 1, notificationKey = "sms_hd", accountId = ippb.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC Bank A/c XX1234 debited Rs.300. Avl Bal Rs.88,000.00.")
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(1, report.ownershipConflict)
        val obs = balDao.getObservationsForAccount(ippb.id)
        assertEquals(1, obs.size)
        assertEquals(150_000L, obs.single().amountMinor)
    }

    @Test
    fun b3_28_reportContainsNoSensitiveFieldsAndTracksExactCounts() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "SecretMerchant", type = "Debit", dateMillis = decMillis, notificationKey = "sms_priv", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.12,345.00.")
        )
        val report = recovery.recoverAll()
        val text = report.toString()
        assertFalse(text.contains("SecretMerchant"))
        assertFalse(text.contains("1234"))
        assertFalse(text.contains("12,345"))
        assertFalse(text.contains("hdfc_bank_account"))
    }

    // =========================================================================
    // 5. RCS-011 — Legacy Noncanonical Account Identity Compatibility (29..33)
    // =========================================================================

    @Test
    fun b3_29_rcs011_competingLegacyAndCanonicalRowsThrowIdentityConflict() {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234", institutionId = "hdfc_bank", institutionName = "HDFC Bank",
            accountSuffix = "1234", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.USER_CONFIRMED
        )
        val canonical = KnownFinancialAccount(
            id = "hdfc_bank_account_1234", institutionId = "hdfc", institutionName = "HDFC Bank",
            accountSuffix = "1234", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.HISTORICAL_SMS
        )
        accountDao.insert(legacy)
        accountDao.insert(canonical)

        val identity = FinancialAccountIdentity(
            institutionId = "hdfc", institutionName = "HDFC Bank", accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT, confidence = IdentityConfidence.HIGH,
            evidenceSource = "BODY_AND_SENDER", bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
            suffixEvidence = SuffixEvidenceKind.OWNER_ACCOUNT_CLAUSE
        )
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(
            identity = identity,
            lifecycleOutcome = AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED,
            existingAccounts = listOf(legacy, canonical)
        )
        assertEquals(ExistingAccountMatchDecision.Conflict, eval.existingAccountMatch)
        assertTrue(eval.requiresUserReview)

        var threw = false
        try {
            accountRepo.upsert(bank("hdfc", "HDFC Bank", "1234", source = AccountSource.HISTORICAL_SMS).copy(id = "hdfc_alias_temp_1234"))
        } catch (_: AccountIdentityConflictException) {
            threw = true
        }
        assertTrue("Expected AccountIdentityConflictException when >1 canonical equivalents exist", threw)
    }

    @Test
    fun b3_30_rcs011_legacyActiveAccountFollowedByCanonicalRejectionBlocksReUpsert() = runBlocking {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_5555", institutionId = "hdfc_bank", institutionName = "HDFC Bank",
            accountSuffix = "5555", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.HISTORICAL_SMS
        )
        accountDao.insert(legacy)
        assertTrue(recon.rejectAccount(legacy.id).isSuccess)
        assertNull(accountRepo.getById(legacy.id))
        assertTrue(accountRepo.isRejected("hdfc_bank_account_5555"))

        var threw = false
        try {
            accountRepo.upsert(bank("hdfc", "HDFC Bank", "5555", source = AccountSource.HISTORICAL_SMS))
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun b3_31_rcs011_restoreWithLegacyEquivalentAlreadyActiveReusesStableId() = runBlocking {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_6666", institutionId = "hdfc_bank", institutionName = "HDFC Bank",
            accountSuffix = "6666", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.HISTORICAL_SMS
        )
        accountDao.insert(legacy)
        val rej = com.subhashrelangi.arctrackr.data.RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "6666", displayLabel = "HDFC Bank")
        rejectedDao.upsert(rej)

        val restored = recon.restoreRejectedAccount(rej.id).getOrThrow()
        assertEquals(legacy.id, restored.id)
        assertEquals(1, accountRepo.getCount())
        assertEquals(AccountSource.USER_CONFIRMED, restored.source)
        assertFalse(accountRepo.isRejected(rej.id))
    }

    @Test
    fun b3_32_rcs011_legacyCustomInstitutionResemblingBankStaysDistinct() {
        val custom = KnownFinancialAccount(
            id = "hdfc_cooperative_bank_account_1234", institutionId = "hdfc_cooperative",
            institutionName = "HDFC Cooperative Society", accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT, confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        accountDao.insert(custom)
        val hdfc = bank("hdfc", "HDFC Bank", "1234", source = AccountSource.HISTORICAL_SMS)
        val saved = accountRepo.upsert(hdfc)
        assertEquals(hdfc.id, saved.id)
        assertEquals(2, accountRepo.getCount())
    }

    @Test
    fun b3_33_rcs011_recoveryWorksOnLegacyNoncanonicalAccountWithoutDuplicating() = runBlocking {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_7890", institutionId = "hdfc_bank", institutionName = "HDFC Bank",
            accountSuffix = "7890", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.USER_CONFIRMED
        )
        accountDao.insert(legacy)
        expenseDao.insert(
            Expense(
                amount = 450.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_leg_bal", accountId = legacy.id, accountSuffix = "7890",
                source = "SMS_HISTORY", rawText = "HDFC Bank A/c XX7890 debited Rs.450. Avl Bal Rs.31,200.50."
            )
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(1, accountRepo.getCount())
        val obs = balDao.getObservationsForAccount(legacy.id)
        assertEquals(1, obs.size)
        assertEquals(3_120_050L, obs.single().amountMinor)
    }
}
