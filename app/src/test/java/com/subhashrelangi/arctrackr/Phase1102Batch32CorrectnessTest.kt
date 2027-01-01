package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.AccountBackupDto
import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.ExpenseBackupDto
import com.subhashrelangi.arctrackr.backup.ImportMode
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationPolicy
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.2 Batch 3.2 — Comprehensive JVM correctness, atomicity, concurrency,
 * write-boundary eligibility, and real-world synthetic identity regression tests (A–J).
 */
class Phase1102Batch32CorrectnessTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var balDao: FakeAccountBalanceDao
    private lateinit var accountRepo: KnownFinancialAccountRepository

    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        TransactionPersistenceManager.reset()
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

    private fun bank(id: String, name: String, suffix: String, source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    // --- B32-001: Stale existing non-manual observations ---

    @Test
    fun b32001_contradictoryBalanceRemovesStaleNonManualAndPreservesManual() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_amb_1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        balDao.insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_keep",
                accountId = acct.id,
                amountMinor = 999_900L,
                balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                reliability = BalanceReliabilityState.MANUAL.name,
                source = "MANUAL",
                sourceKey = "manual_1",
                transactionId = txId,
                effectiveAtMillis = decMillis,
                observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )

        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)

        // Introduce contradictory available balances.
        val existing = expenseDao.getExpenseById(txId)!!
        expenseDao.update(existing.copy(rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00. Avl Bal Rs.8,000.00."))

        val second = mgr.recoverAll()
        assertEquals(1, second.ambiguousBalance)
        val remaining = balDao.getObservationsForAccount(acct.id)
        assertEquals("Only manual correction may survive", 1, remaining.size)
        assertEquals("manual_keep", remaining.single().id)
    }

    @Test
    fun b32001_idempotentRepeatPassKeepsExactRowIds() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_idem_1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        )
        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)
        val firstId = balDao.getObservationsForAccount(acct.id).single().id

        val second = mgr.recoverAll()
        assertEquals(0, second.newObservationsRecovered)
        assertEquals(1, second.existingObservationsSkipped)
        assertEquals(firstId, balDao.getObservationsForAccount(acct.id).single().id)
    }

    @Test
    fun b32001_ownershipConflictRemovesStaleNonManualObservation() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_conf_1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)

        // Raw evidence rewritten to a completely different suffix.
        val existing = expenseDao.getExpenseById(txId)!!
        expenseDao.update(existing.copy(rawText = "HDFC A/c XX9999 debited Rs.500. Avl Bal Rs.5,000.00."))

        val second = mgr.recoverAll()
        assertEquals(1, second.ownershipConflict)
        assertTrue(balDao.getObservationsForAccount(acct.id).isEmpty())
    }

    @Test
    fun b32001_transactionManagerDeleteRemovesNonManualAndPreservesManual() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_del_1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        balDao.insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_del_keep", accountId = acct.id, amountMinor = 123_400L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name,
                source = "MANUAL", sourceKey = "m1", transactionId = txId,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo).recoverAll()
        assertEquals(2, balDao.getObservationsForAccount(acct.id).size)

        val tm = TransactionManager(expenseDao, accountBalanceDao = balDao)
        assertTrue(tm.deleteTransaction(txId).isSuccess)
        val left = balDao.getObservationsForAccount(acct.id)
        assertEquals(1, left.size)
        assertEquals("manual_del_keep", left.single().id)
    }

    @Test
    fun b32001_failedDbDeleteOnStaleRowLocksCursorAndReportsFailure() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(acct)
        val id1 = expenseDao.insert(
            Expense(amount = 500.0, merchant = "Shop1", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_df1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00.")
        ).toInt()
        val id2 = expenseDao.insert(
            Expense(amount = 500.0, merchant = "Shop2", type = "Debit", dateMillis = decMillis + 1000L,
                notificationKey = "sms_df2", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.6,000.00.")
        ).toInt()
        HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo).recoverAll()
        expenseDao.update(expenseDao.getExpenseById(id2)!!.copy(rawText = "HDFC A/c XX1234 debited Rs.500 at Shop2."))

        val failingDao = object : AccountBalanceDao by balDao {
            override suspend fun deleteNonManualObservationsForTxIfMatches(
                transactionId: Int, accountId: String, sourceKey: String?,
                expectedRawText: String, expectedType: String, expectedDateMillis: Long,
                expectedNotificationKey: String?, expectedExpenseAccountSuffix: String?
            ): Int = throw RuntimeException("Simulated delete failure")
        }
        val report = HistoricalBalanceRecoveryManager(expenseDao, failingDao, accountRepo).recoverAll()
        assertEquals(1, report.databaseFailure)
        assertEquals(id1, report.lastSafeCursorId)
        assertEquals("Original observation must survive failed delete", 2, balDao.getObservationsForAccount(acct.id).size)
    }

    // --- B32-002: Restoration & Reconciliation Atomicity ---

    @Test
    fun b32002_validRestoreRemovesOnlyTargetRejectionAndDoesNotReassignExpenses() = runBlocking {
        val hdfcRej = RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "1234", displayLabel = "HDFC Bank")
        val sbiRej = RejectedFinancialAccount.create("sbi", InstrumentType.BANK_ACCOUNT, "5678", displayLabel = "SBI")
        rejectedDao.upsert(hdfcRej)
        rejectedDao.upsert(sbiRej)
        val unlinkedTx = expenseDao.insert(
            Expense(amount = 200.0, merchant = "Cafe", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_unlinked_r", accountId = null, accountSuffix = "1234", source = "SMS_HISTORY")
        ).toInt()

        val recMgr = AccountReconciliationManager(expenseDao, accountRepo)
        val res = recMgr.restoreRejectedAccount(hdfcRej.id)
        assertTrue(res.isSuccess)
        assertEquals(AccountSource.USER_CONFIRMED, res.getOrThrow().source)
        assertNull(rejectedDao.getById(hdfcRej.id))
        assertNotNull("Unrelated rejection must remain intact", rejectedDao.getById(sbiRej.id))
        assertNull("Historical expense must not be auto-reassigned on restore", expenseDao.getExpenseById(unlinkedTx)!!.accountId)
    }

    // --- B32-005: Strict write-boundary guards & canonical rejection matching ---

    @Test
    fun b32005_staleDateTypeKeyInstitutionSuffixBlocked() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        val txId = expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis,
                notificationKey = "k_orig", accountId = hdfc.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        ).toInt()

        val mutations: List<Pair<String, () -> Unit>> = listOf(
            "dateMillis" to { runBlocking { expenseDao.update(expenseDao.getExpenseById(txId)!!.copy(dateMillis = decMillis + 5000L)) } },
            "type" to { runBlocking { expenseDao.update(expenseDao.getExpenseById(txId)!!.copy(type = "Credit")) } },
            "notificationKey" to { runBlocking { expenseDao.update(expenseDao.getExpenseById(txId)!!.copy(notificationKey = "k_changed")) } },
            "institutionId" to { accountDao.update(hdfc.copy(institutionId = "icici")) },
            "accountSuffix" to { accountDao.update(hdfc.copy(accountSuffix = "9999")) }
        )

        for ((label, mutate) in mutations) {
            setUp()
            accountRepo.upsert(hdfc)
            val id = expenseDao.insert(
                Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis,
                    notificationKey = "k_orig", accountId = hdfc.id, accountSuffix = "1234",
                    source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
            ).toInt()
            val racing = object : AccountBalanceDao by balDao {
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
                    // Apply mutation targeting the freshly created row id
                    when (label) {
                        "dateMillis" -> expenseDao.update(expenseDao.getExpenseById(transactionId)!!.copy(dateMillis = decMillis + 5000L))
                        "type" -> expenseDao.update(expenseDao.getExpenseById(transactionId)!!.copy(type = "Credit"))
                        "notificationKey" -> expenseDao.update(expenseDao.getExpenseById(transactionId)!!.copy(notificationKey = "k_changed"))
                        "institutionId" -> accountDao.update(hdfc.copy(institutionId = "icici"))
                        "accountSuffix" -> accountDao.update(hdfc.copy(accountSuffix = "9999"))
                    }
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
            val report = HistoricalBalanceRecoveryManager(expenseDao, racing, accountRepo).recoverAll()
            assertEquals("Stale $label must block observation insert (row=$id)", 0, report.newObservationsRecovered)
            assertEquals("Stale $label must count as staleSkipped", 1, report.staleSkipped)
            assertTrue("No observation persisted on stale $label", balDao.getAllObservations().isEmpty())
            @Suppress("UNUSED_EXPRESSION") mutate
        }
        assertTrue(txId > 0)
    }

    @Test
    fun b32005_canonicalRejectionBlocksLegacyAccountIdAtWriteBoundary() = runBlocking {
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.HISTORICAL_SMS
        )
        accountDao.insert(legacy)
        rejectedDao.upsert(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "1234"))
        val txId = expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis,
                notificationKey = "k_leg", accountId = legacy.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        ).toInt()

        val rowId = balDao.insertObservationIfEligible(
            id = "obs_leg", accountId = legacy.id, amountMinor = 1_000_000L,
            balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
            reliability = BalanceReliabilityState.VERIFIED.name, source = "SMS_HISTORY",
            sourceKey = "k_leg", transactionId = txId, effectiveAtMillis = decMillis,
            observedAtMillis = decMillis, timestampPrecision = "EXPLICIT_DATE_TIME",
            reconciliationState = "NONE", discrepancyMinor = null, note = null,
            expectedRawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.",
            expectedInstrumentType = InstrumentType.BANK_ACCOUNT.name,
            expectedType = "Debit", expectedDateMillis = decMillis, expectedNotificationKey = "k_leg",
            expectedInstitutionId = "hdfc bank", expectedAccountSuffix = "1234",
            expectedCanonicalInstitutionId = "hdfc",
            expectedExpenseAccountSuffix = "1234",
            expectedTimestampPrecision = "UNKNOWN_LEGACY",
            expectedSource = "SMS_HISTORY"
        )
        assertTrue("Canonical rejection must block legacy account ID insert", rowId <= 0L)
        assertTrue(balDao.getAllObservations().isEmpty())
    }

    // --- B32-006: Cancellation propagation & privacy-safe report ---

    @Test(expected = CancellationException::class)
    fun b32006_cancellationPropagatesThroughRecoverAll(): Unit = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        accountRepo.upsert(hdfc)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "S", type = "Debit", dateMillis = decMillis,
                notificationKey = "k_cancel", accountId = hdfc.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.10,000.00.")
        )
        val cancellingDao = object : AccountBalanceDao by balDao {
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
            ): Long = throw CancellationException("cancelled")
        }
        HistoricalBalanceRecoveryManager(expenseDao, cancellingDao, accountRepo).recoverAll()
    }

    // --- Real-World Identity Regression Scenarios A–J (Synthetic Only) ---

    @Test
    fun scenarioA_B_C_D_E_F_G_H_I_J_syntheticIdentitySuite() = runBlocking {
        // A: Three genuinely owned bank accounts stay intact
        val a1 = bank("hdfc", "HDFC Bank", "1111")
        val a2 = bank("sbi", "SBI", "2222")
        val a3 = bank("ippb", "IPPB", "3333")
        accountRepo.upsert(a1)
        accountRepo.upsert(a2)
        accountRepo.upsert(a3)
        assertEquals(3, accountRepo.getCount())

        // B: Counterparty-only bank mention cannot establish ownership
        val cpSuffix = AccountIdentityExtractor.resolveOwnerAccountSuffix(
            "Rs.500 sent to beneficiary ICICI A/c XX4444.", TransactionDirection.DEBIT
        )
        assertTrue(cpSuffix.isCounterpartyOnly || cpSuffix.suffix == null)

        // C: Payment app balance sentence after numeric amount is NOT a stored-value wallet transaction
        assertNull(
            "Payment app balance sentence must not classify as stored-value wallet transaction",
            WalletProviderRegistry.findConfirmedWalletTransaction("You paid via UPI Rs.500. PhonePe Wallet balance: Rs.100.")
        )

        // D: Two institutions sharing suffix 5555 remain distinct
        val d1 = bank("hdfc", "HDFC Bank", "5555")
        val d2 = bank("sbi", "SBI", "5555")
        accountRepo.upsert(d1)
        accountRepo.upsert(d2)
        assertEquals(2, accountRepo.findBySuffix("5555").size)

        // E & F: Rejected account stays suppressed against historical SMS & live notification ingestion
        val rej = RejectedFinancialAccount.create("axis", InstrumentType.BANK_ACCOUNT, "6666", displayLabel = "Axis Bank")
        rejectedDao.upsert(rej)
        val rawRej = "Rs.250 debited from Axis A/c XX6666. Avl Bal Rs.3,000."
        val candRej = StructuredTransactionExtractor.extractDirect(
            NotificationNormalizer.normalize(
                CapturedNotificationInfo("VM-AXISBK", "sms_rej_e", decMillis, rawRej)
            )!!
        )
        val validatedRej = com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator.validate(candRej)
        val identity = AccountIdentityExtractor.extractIdentity(
            candidate = validatedRej,
            rawBody = rawRej,
            sender = "VM-AXISBK"
        )
        val policyRes = AccountRegistrationPolicy.evaluate(
            identity = identity,
            lifecycleOutcome = com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED,
            repository = accountRepo
        )
        assertFalse(
            "Rejected account must not be auto-registered",
            policyRes.registrationDecision == com.subhashrelangi.arctrackr.engine.account.RegistrationDecision.REGISTER_NEW
        )
        assertNull("Rejected account must not be auto-created", accountRepo.getById(KnownFinancialAccount.generateId("axis", InstrumentType.BANK_ACCOUNT, "6666")))

        // G: Restore with competing legacy canonical identities fails safely & preserves rejection
        accountDao.insert(KnownFinancialAccount("icici_bank_bank_account_7777", "icici bank", "ICICI", "7777", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS))
        accountDao.insert(KnownFinancialAccount("icicib_bank_account_7777", "icicib", "ICICI", "7777", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS))
        val iciciRej = RejectedFinancialAccount.create("icici", InstrumentType.BANK_ACCOUNT, "7777", displayLabel = "ICICI Bank")
        rejectedDao.upsert(iciciRej)
        val recMgr = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = balDao)
        assertTrue(recMgr.restoreRejectedAccount(iciciRej.id).isFailure)
        assertNotNull(rejectedDao.getById(iciciRej.id))

        // H: Reassignment during historical recovery leaves zero stale observations on old account
        val txH = expenseDao.insert(
            Expense(amount = 300.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_h", accountId = a1.id, accountSuffix = "1111",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1111 debited Rs.300. Avl Bal Rs.9,000.00.")
        ).toInt()
        val racingH = object : AccountBalanceDao by balDao {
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
                if (transactionId == txH) expenseDao.updateAccountId(txH, a2.id)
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
        HistoricalBalanceRecoveryManager(expenseDao, racingH, accountRepo).recoverAll()
        assertTrue(balDao.getObservationsForAccount(a1.id).isEmpty())

        // I: Corrected transaction evidence after recovery updates observation accurately
        val txI = expenseDao.insert(
            Expense(amount = 100.0, merchant = "Mart", type = "Debit", dateMillis = decMillis,
                notificationKey = "sms_i", accountId = a3.id, accountSuffix = "3333",
                source = "SMS_HISTORY", rawText = "IPPB A/c XX3333 debited Rs.100. Avl Bal Rs.4,000.00.")
        ).toInt()
        val balMgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        balMgr.recoverAll()
        assertEquals(400_000L, balDao.getObservationsForAccount(a3.id).single().amountMinor)
        expenseDao.update(expenseDao.getExpenseById(txI)!!.copy(rawText = "IPPB A/c XX3333 debited Rs.100. Avl Bal Rs.4,500.00."))
        balMgr.recoverAll()
        assertEquals(450_000L, balDao.getObservationsForAccount(a3.id).single().amountMinor)

        // J: Backup restoration containing legacy account identifier stays canonical & consistent
        val legacyBackupAcct = KnownFinancialAccount(
            id = "kotak_bank_bank_account_8888",
            institutionId = "kotak bank",
            institutionName = "Kotak Bank",
            accountSuffix = "8888",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        val backupMgr = BackupManager(
            database = null,
            expenseDao = expenseDao,
            categoryDao = FakeTransactionCategoryDao(),
            accountDao = accountDao,
            ruleDao = FakeUserCategoryRuleDao(),
            aliasDao = FakeMerchantAliasDao(),
            budgetDao = FakeBudgetDao()
        )
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(AccountBackupDto.fromAccount(legacyBackupAcct)),
            transactions = listOf(
                ExpenseBackupDto.fromExpense(
                    Expense(
                        id = 9001, amount = 400.0, merchant = "Vendor", type = "Debit", dateMillis = decMillis,
                        notificationKey = "sms_j", accountId = legacyBackupAcct.id, accountSuffix = "8888", source = "SMS_HISTORY"
                    )
                )
            )
        )
        val importRes = backupMgr.performImport(payload, ImportMode.MERGE)
        assertTrue(importRes.isSuccess)
        assertTrue(accountDao.findBySuffix("8888").isNotEmpty())
    }
}
