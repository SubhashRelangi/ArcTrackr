package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccountDao
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.2 Batch 3.1 — JVM Reliability, Atomic Ownership (BR-002), Failure Semantics (BR-004),
 * Bounded Queries (BR-005), and Ambiguous Balance Evidence (BR-006) regression suite (25 scenarios).
 */
class Phase1102Batch31ReliabilityTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var balDao: FakeAccountBalanceDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var recovery: HistoricalBalanceRecoveryManager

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
        recovery = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
    }

    private fun bank(id: String, name: String, suffix: String) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

    private fun card(id: String, name: String, suffix: String) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

    // --- BR-002: Atomic observation ownership checks ---

    @Test
    fun br002_01_rawTextModifiedBetweenParseAndInsertSkipsStaleObservation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "r1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        ).toInt()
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
                val cur = expenseDao.getExpenseById(txId)!!
                expenseDao.update(cur.copy(rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.2,000.00."))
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
        val report = HistoricalBalanceRecoveryManager(expenseDao, racingBalDao, accountRepo).recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(1, report.staleSkipped)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    @Test
    fun br002_02_expenseDeletedBetweenParseAndInsertSkipsStaleObservation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "r2", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        ).toInt()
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
                expenseDao.delete(expenseDao.getExpenseById(txId)!!)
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
        val report = HistoricalBalanceRecoveryManager(expenseDao, racingBalDao, accountRepo).recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(1, report.staleSkipped)
    }

    @Test
    fun br002_03_accountRejectedBetweenParseAndInsertSkipsStaleObservation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "r3", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        )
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
                rejectedDao.upsert(com.subhashrelangi.arctrackr.data.RejectedFinancialAccount.fromAccount(hdfc))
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
        val report = HistoricalBalanceRecoveryManager(expenseDao, racingBalDao, accountRepo).recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(1, report.staleSkipped)
    }

    @Test
    fun br002_04_expenseFlippedPendingBetweenParseAndInsertSkipsStaleObservation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "r4", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        ).toInt()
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
                val cur = expenseDao.getExpenseById(txId)!!
                expenseDao.update(cur.copy(isPending = true))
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
        val report = HistoricalBalanceRecoveryManager(expenseDao, racingBalDao, accountRepo).recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(1, report.staleSkipped)
    }

    // --- BR-004: Failure handling, fail-closed rejection lookup, cursor retention, cancellation ---

    @Test
    fun br004_01_rejectionLookupFailureFailsClosedWithDatabaseFailure() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "f1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        )
        val failingRejDao = object : RejectedFinancialAccountDao by rejectedDao {
            override fun getByIds(ids: List<String>) = throw RuntimeException("Simulated rejection table error")
        }
        val failingRepo = KnownFinancialAccountRepository(accountDao, failingRejDao)
        val report = HistoricalBalanceRecoveryManager(expenseDao, balDao, failingRepo).recoverAll()
        assertEquals("Rejection lookup failure must fail closed", 1, report.databaseFailure)
        assertEquals(0, report.newObservationsRecovered)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    @Test
    fun br004_02_failedRecordLocksLastSafeCursorBeforeFailureForRetry() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val id1 = expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "c1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.1000.")).toInt()
        val id2 = expenseDao.insert(Expense(amount = 100.0, merchant = "B", type = "Debit", dateMillis = decMillis + 1, notificationKey = "c2", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.2000.")).toInt()
        expenseDao.insert(Expense(amount = 100.0, merchant = "C", type = "Debit", dateMillis = decMillis + 2, notificationKey = "c3", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.3000."))

        val selectiveFailDao = object : AccountBalanceDao by balDao {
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
                if (transactionId == id2) throw RuntimeException("Transient failure on id2")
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
        val report = HistoricalBalanceRecoveryManager(expenseDao, selectiveFailDao, accountRepo).recoverAll()
        assertEquals(1, report.databaseFailure)
        assertEquals("Safe cursor must stop at id1 (before failed id2) so id2 is retried", id1, report.lastSafeCursorId)
    }

    @Test
    fun br004_03_unlinkAbortsWhenInvalidationFails() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "u1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.1000.")).toInt()
        val failingBalDao = object : AccountBalanceDao by balDao {
            override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int {
                throw RuntimeException("Simulated delete failure")
            }
        }
        val recon = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = failingBalDao)
        val res = recon.unlinkAccount(txId)
        assertTrue(res.isFailure)
        assertEquals(hdfc.id, expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun br004_04_bulkReassignAbortsWhenInvalidationFails() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val sbi = bank("sbi", "SBI", "5678")
        accountRepo.upsert(hdfc)
        accountRepo.upsert(sbi)
        val txId = expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "brf1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.1000.")).toInt()
        val failingBalDao = object : AccountBalanceDao by balDao {
            override suspend fun deleteNonManualObservationsForTransactions(transactionIds: List<Int>): Int {
                throw RuntimeException("Simulated bulk delete failure")
            }
        }
        val recon = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = failingBalDao)
        val res = recon.bulkReassign(listOf(txId), sbi.id)
        assertTrue(res.isFailure)
        assertEquals(hdfc.id, expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun br004_05_bulkUnlinkAbortsWhenInvalidationFails() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "buf1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.1000.")).toInt()
        val failingBalDao = object : AccountBalanceDao by balDao {
            override suspend fun deleteNonManualObservationsForTransactions(transactionIds: List<Int>): Int {
                throw RuntimeException("Simulated bulk unlink failure")
            }
        }
        val recon = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = failingBalDao)
        val res = recon.bulkUnlink(listOf(txId))
        assertTrue(res.isFailure)
        assertEquals(hdfc.id, expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun br004_06_cancellationExceptionPropagatesFromRecovery() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "can1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.1000."))
        val cancelDao = object : AccountBalanceDao by balDao {
            override suspend fun getObservationsForTransactions(transactionIds: List<Int>): List<AccountBalanceObservation> {
                throw CancellationException("Cancelled mid-batch")
            }
        }
        var propagated = false
        try {
            HistoricalBalanceRecoveryManager(expenseDao, cancelDao, accountRepo).recoverAll()
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue("CancellationException must propagate cleanly", propagated)
    }

    // --- BR-005: Bounded queries (NO getAll() / getAllObservations()) ---

    @Test
    fun br005_01_recoveryNeverCallsUnboundedGetAllOrGetAllObservations() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "bnd1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.4,000.00."))

        var getAllAccountsCalls = 0
        var getAllObsCalls = 0
        val guardAcctDao = object : KnownFinancialAccountDao by accountDao {
            override fun getAll(): List<KnownFinancialAccount> {
                getAllAccountsCalls++
                return accountDao.getAll()
            }
        }
        val guardBalDao = object : AccountBalanceDao by balDao {
            override suspend fun getAllObservations(): List<AccountBalanceObservation> {
                getAllObsCalls++
                return balDao.getAllObservations()
            }
        }
        val repo = KnownFinancialAccountRepository(guardAcctDao, rejectedDao)
        val report = HistoricalBalanceRecoveryManager(expenseDao, guardBalDao, repo).recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals("Recovery must NEVER call accountDao.getAll()", 0, getAllAccountsCalls)
        assertEquals("Recovery must NEVER call accountBalanceDao.getAllObservations()", 0, getAllObsCalls)
    }

    @Test
    fun br005_02_repeatPassFastSkipsAlreadyRecoveredRows() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "fs1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.4,000.00."))
        val r1 = recovery.recoverAll()
        val r2 = recovery.recoverAll()
        assertEquals(1, r1.newObservationsRecovered)
        assertEquals(0, r2.newObservationsRecovered)
        assertEquals(1, r2.existingObservationsSkipped)
    }

    // --- BR-006: Ambiguous balance evidence (Examples A–G) ---

    @Test
    fun br006_01_equivalentRepresentations5000And5000_00CollapseWithoutAmbiguity() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "eq1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Available balance Rs.5,000. Avl Bal Rs.5,000.00.")
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(0, report.ambiguousBalance)
        assertEquals(500_000L, balDao.getAllObservations().single().amountMinor)
    }

    @Test
    fun br006_02_ledgerAndAvailableBalancesPreservedDistinctly() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "la1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Ledger balance Rs.5,000. Available balance Rs.4,500.")
        )
        val report = recovery.recoverAll()
        assertEquals(2, report.newObservationsRecovered)
        assertEquals(0, report.ambiguousBalance)
        val byType = balDao.getAllObservations().associateBy { it.balanceType }
        assertEquals(500_000L, byType[BalanceObservationType.LEDGER_BALANCE.name]?.amountMinor)
        assertEquals(450_000L, byType[BalanceObservationType.AVAILABLE_BALANCE.name]?.amountMinor)
    }

    @Test
    fun br006_03_cardLimitAvailableCreditAndOutstandingPreservedDistinctly() = runBlocking {
        val c = card("hdfc", "HDFC Bank", "9988")
        accountRepo.upsert(c)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "cl1", accountId = c.id, accountSuffix = "9988", source = "SMS_HISTORY", rawText = "HDFC Credit Card XX9988 charged Rs.500. Credit limit Rs.50,000. Available credit Rs.39,000. Current outstanding Rs.11,000.")
        )
        val report = recovery.recoverAll()
        assertEquals(3, report.newObservationsRecovered)
        assertEquals(0, report.ambiguousBalance)
        val computed = HybridAccountBalanceEngine.computeAccountBalance(c, balDao.getAllObservations(), emptyList())
        assertEquals(5_000_000L, computed.creditLimitPaise)
        assertEquals(3_900_000L, computed.availableCreditPaise)
        assertEquals(1_100_000L, computed.balancePaise)
    }

    @Test
    fun br006_04_beneficiaryBalanceBeforeOwnerBalanceStillFilteredOut() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "T", type = "Debit", dateMillis = decMillis, notificationKey = "bo1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Beneficiary balance Rs.9,000. Available balance Rs.4,000.")
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(0, report.ambiguousBalance)
        assertEquals(400_000L, balDao.getAllObservations().single().amountMinor)
    }

    @Test
    fun br006_05_ambiguousAvailableBalanceStillPreservesUnambiguousLedgerBalance() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "mix1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Ledger balance Rs.6,000. Available balance Rs.5,000. Available balance Rs.8,000.")
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.ambiguousBalance)
        assertEquals(1, report.newObservationsRecovered)
        val obs = balDao.getAllObservations().single()
        assertEquals(BalanceObservationType.LEDGER_BALANCE.name, obs.balanceType)
        assertEquals(600_000L, obs.amountMinor)
    }

    @Test
    fun br006_06_verifiedZeroBalanceStillPreservedWithAmbiguityDetection() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "z1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Available balance Rs.0.00.")
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.newObservationsRecovered)
        assertEquals(0, report.ambiguousBalance)
        assertEquals(0L, balDao.getAllObservations().single().amountMinor)
    }

    @Test
    fun br006_07_zeroVsNonZeroSameTypeFlaggedAmbiguous() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "zv1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Available balance Rs.0.00. Available balance Rs.500.00.")
        )
        val report = recovery.recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(1, report.ambiguousBalance)
    }

    @Test
    fun br006_08_extractObservationsWithAmbiguityReportsExactAmbiguousTypes() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        val raw = "SBI A/c XX1234 debited Rs.500. Avl Bal Rs.1,000. Avl Bal Rs.2,000."
        val norm = com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer.normalize(
            com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo("SMS", "k1", decMillis, raw)
        )!!
        val cand = com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor.extractDirect(norm)
        val res = AccountBalanceObservationRecorder.extractObservationsWithAmbiguity(cand, sbi.id, 1, "SMS_HISTORY", false)
        assertTrue(res.observations.isEmpty())
        assertEquals(setOf(BalanceObservationType.AVAILABLE_BALANCE), res.ambiguousTypes)
    }

    @Test
    fun br006_09_transactionAmountNeverConfusedWithBalanceInAmbiguityCheck() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 999.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "tx1", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.999. UPI Ref 123456789012.")
        )
        val report = recovery.recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(0, report.ambiguousBalance)
        assertNull(HybridAccountBalanceEngine.computeAccountBalance(sbi, balDao.getAllObservations(), emptyList()).balancePaise)
    }

    @Test
    fun br003_01_generationCheckpointDetectsConcurrentMutationDuringPass() {
        // Pure unit test of State contract:
        val stale = com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.State(
            version = com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.CURRENT_RECOVERY_VERSION,
            dirtyGeneration = 2L, completedGeneration = 1L, cursorGeneration = 1L, lastSafeCursorId = 500
        )
        assertFalse(stale.isCompletedForCurrentGeneration)
        assertEquals(0, stale.resumeCursorId())
    }

    @Test
    fun br002_05_accountInstrumentChangedBetweenParseAndInsertSkipsStaleObservation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "r5", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        )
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
                accountDao.update(hdfc.copy(instrumentType = InstrumentType.CARD))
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
        val report = HistoricalBalanceRecoveryManager(expenseDao, racingBalDao, accountRepo).recoverAll()
        assertEquals(0, report.newObservationsRecovered)
        assertEquals(1, report.staleSkipped)
    }

    @Test
    fun br004_07_accountLookupFailureFailsClosedWithDatabaseFailure() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis, notificationKey = "f2", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        )
        val failingAcctDao = object : KnownFinancialAccountDao by accountDao {
            override fun getByIds(ids: List<String>) = throw RuntimeException("Simulated account table error")
        }
        val failingRepo = KnownFinancialAccountRepository(failingAcctDao, rejectedDao)
        val report = HistoricalBalanceRecoveryManager(expenseDao, balDao, failingRepo).recoverAll()
        assertEquals(1, report.databaseFailure)
        assertEquals(0, report.newObservationsRecovered)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    @Test
    fun br006_10_conflictingClosingBalancesWithheldWhileAvailablePreserved() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234")
        accountRepo.upsert(sbi)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "cls_amb", accountId = sbi.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "SBI A/c XX1234 debited Rs.500. Available balance Rs.4,500. Closing balance Rs.4,000. Closing balance Rs.4,800.")
        )
        val report = recovery.recoverAll()
        assertEquals(1, report.ambiguousBalance)
        assertEquals(1, report.newObservationsRecovered)
        val obs = balDao.getAllObservations().single()
        assertEquals(BalanceObservationType.AVAILABLE_BALANCE.name, obs.balanceType)
        assertEquals(450_000L, obs.amountMinor)
    }
}
