package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.AccountBackupDto
import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.BackupSerializer
import com.subhashrelangi.arctrackr.backup.BackupValidator
import com.subhashrelangi.arctrackr.backup.CURRENT_BACKUP_FORMAT_VERSION
import com.subhashrelangi.arctrackr.backup.ExpenseBackupDto
import com.subhashrelangi.arctrackr.backup.ImportMode
import com.subhashrelangi.arctrackr.backup.RejectedAccountBackupDto
import com.subhashrelangi.arctrackr.backup.ValidationResult
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccountDao
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationPolicy
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationReason
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.ExistingAccountMatchDecision
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.RegistrationDecision
import com.subhashrelangi.arctrackr.engine.account.SuffixEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch

/**
 * Phase 1.10.2 Batch 2 — Persistent Account Rejection (AID-006), Atomic Backfill (RCS-005),
 * Explicit Restoration, and Backup Compatibility JVM Regression Suite (38 scenarios).
 */
class Phase1102Batch2RejectionTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var recon: AccountReconciliationManager
    private lateinit var backfiller: AccountReconciliationBackfiller
    private lateinit var scope: CoroutineScope

    private val baseTime = 1767300000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        importDao = FakeHistoricalImportDao(expenseDao)
        accountDao = FakeKnownFinancialAccountDao()
        rejectedDao = FakeRejectedFinancialAccountDao()
        expenseDao.linkedAccountDaoForConditionalChecks = accountDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        accountRepo = KnownFinancialAccountRepository(accountDao, rejectedDao)
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, expenseDao)
        recon = AccountReconciliationManager(expenseDao, accountRepo)
        backfiller = AccountReconciliationBackfiller(expenseDao, accountRepo, matcher)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        TransactionPersistenceManager.matcher = matcher
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.matcher = null
    }

    private fun strongIdentity(
        instId: String,
        instName: String,
        suffix: String,
        type: InstrumentType = InstrumentType.BANK_ACCOUNT
    ) = FinancialAccountIdentity(
        institutionId = instId,
        institutionName = instName,
        accountSuffix = if (type == InstrumentType.CARD) null else suffix,
        cardSuffix = if (type == InstrumentType.CARD) suffix else null,
        instrumentType = type,
        confidence = IdentityConfidence.HIGH,
        evidenceSource = "bank=BODY_AND_SENDER;suffix=${if (type == InstrumentType.CARD) "BODY_CARD" else "BODY_ACCOUNT"}",
        bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
        suffixEvidence = if (type == InstrumentType.CARD) SuffixEvidenceKind.BODY_CARD else SuffixEvidenceKind.BODY_ACCOUNT
    )

    // =========================================================================
    // 1. Rejection Identity & Collision Safety (1..8)
    // =========================================================================

    @Test
    fun b2_01_rejectHdfc1234_doesNotSuppressIppb1234OrSbi1234() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").isSuccess)
        val records = listOf(
            SmsRecord(1L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX1234 at A Ref 111100001111", baseTime),
            SmsRecord(2L, "AD-IPPB", "Rs.600.00 debited from your IPPB A/c XX1234 at B Ref 111100001112", baseTime + 1000L),
            SmsRecord(3L, "AD-SBIINB", "Rs.700.00 debited from your SBI A/c XX1234 at C Ref 111100001113", baseTime + 2000L)
        )
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = records), expenseDao, TransactionPersistenceManager, synchronizer)
        mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertNull("Rejected HDFC 1234 must NOT be created", accountRepo.getById("hdfc_bank_account_1234"))
        assertNotNull("IPPB 1234 must remain allowed", accountRepo.getById("ippb_bank_account_1234"))
        assertNotNull("SBI 1234 must remain allowed", accountRepo.getById("sbi_bank_account_1234"))
        assertEquals(3, expenseDao.getCount())
        val hdfcTx = expenseDao.getAllExpensesList().single { it.notificationKey == "sms_1" }
        assertNull("Rejected HDFC tx must remain unlinked (never assigned to IPPB/SBI)", hdfcTx.accountId)
        assertEquals(500.0, hdfcTx.amount, 0.001)
    }

    @Test
    fun b2_02_rejectHdfc1234_doesNotSuppressHdfc5678() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").isSuccess)
        val synced = synchronizer.synchronize(strongIdentity("hdfc", "HDFC Bank", "5678"), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        assertNotNull(synced)
        assertEquals("hdfc_bank_account_5678", synced!!.id)
    }

    @Test
    fun b2_03_rejectHdfcBank1234_doesNotSuppressHdfcCard1234() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").isSuccess)
        val synced = synchronizer.synchronize(strongIdentity("hdfc", "HDFC Bank", "1234", InstrumentType.CARD), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        assertNotNull(synced)
        assertEquals("hdfc_card_1234", synced!!.id)
    }

    @Test
    fun b2_04_walletProviderAwareRejection_doesNotAffectOtherWallets() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("phonepe", InstrumentType.WALLET, "", "PhonePe Wallet").isSuccess)
        assertTrue(accountRepo.isRejected("phonepe_wallet"))
        assertFalse(accountRepo.isRejected("paytm_wallet"))
        val paytm = WalletProviderRegistry.createWalletAccount("paytm", source = AccountSource.USER_CONFIRMED)
        accountRepo.upsert(paytm)
        assertNotNull(accountRepo.getById("paytm_wallet"))
    }

    @Test
    fun b2_05_cashRejectionUsesCanonicalCashLiquidId() = runBlocking {
        val rej = recon.rejectAccountIdentity("cash", InstrumentType.CASH, "", "Liquid Cash").getOrThrow()
        assertEquals("cash_liquid", rej.id)
        assertTrue(accountRepo.isRejected("cash_liquid"))
    }

    @Test
    fun b2_06_refusesBroadUnknownInstitutionRejection() = runBlocking {
        val res = recon.rejectAccountIdentity(null, InstrumentType.BANK_ACCOUNT, "1234")
        assertTrue("Unknown-institution suffix-only rejection MUST be refused", res.isFailure)
        assertEquals(0, rejectedDao.getCount())
    }

    @Test
    fun b2_07_refusesInvalidSuffixAndUnknownInstrumentRejection() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "12").isFailure)
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.UNKNOWN, "1234").isFailure)
        assertEquals(0, rejectedDao.getCount())
    }

    @Test
    fun b2_08_repeatedRejectionIsIdempotent() = runBlocking {
        val r1 = recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").getOrThrow()
        val r2 = recon.rejectAccountIdentity("HDFC", InstrumentType.BANK_ACCOUNT, "XXXX1234", "HDFC Bank").getOrThrow()
        assertEquals(r1.id, r2.id)
        assertEquals(1, rejectedDao.getCount())
    }

    // =========================================================================
    // 2. Centralized Policy & Ingestion Bypass Prevention (9..18)
    // =========================================================================

    @Test
    fun b2_09_policyDeniesAllInferredLifecycleOutcomesForRejectedAccount() {
        val id = strongIdentity("hdfc", "HDFC Bank", "1234")
        val outcomes = listOf(
            AccountRegistrationLifecycleOutcome.PREVIEW_ONLY,
            AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED,
            AccountRegistrationLifecycleOutcome.INSERTED_PENDING,
            AccountRegistrationLifecycleOutcome.UPDATED,
            AccountRegistrationLifecycleOutcome.ENRICHED,
            AccountRegistrationLifecycleOutcome.REVIEW_PENDING,
            AccountRegistrationLifecycleOutcome.DUPLICATE
        )
        for (outcome in outcomes) {
            val eval = AccountRegistrationPolicy.evaluateWithSnapshot(id, outcome, emptyList(), setOf("hdfc_bank_account_1234"))
            assertEquals("Expected DENY for $outcome", RegistrationDecision.DENY, eval.registrationDecision)
            assertTrue("Expected USER_REJECTED_ACCOUNT reason for $outcome", eval.reasons.contains(AccountRegistrationReason.USER_REJECTED_ACCOUNT))
            assertEquals(ExistingAccountMatchDecision.None, eval.existingAccountMatch)
            assertNull(eval.candidateAccountId)
        }
    }

    @Test
    fun b2_10_policyAllowsExplicitUserConfirmedForRejectedAccount() {
        val id = strongIdentity("hdfc", "HDFC Bank", "1234")
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(
            id,
            AccountRegistrationLifecycleOutcome.USER_CONFIRMED,
            emptyList(),
            setOf("hdfc_bank_account_1234")
        )
        assertEquals(RegistrationDecision.REGISTER_NEW, eval.registrationDecision)
        assertTrue(eval.reasons.contains(AccountRegistrationReason.USER_CONFIRMED_ACTION))
    }

    @Test
    fun b2_11_historicalSmsImportNeverRecreatesRejectedAccountAndPreservesValidTx() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank").isSuccess)
        val sms = SmsRecord(11L, "AD-HDFCBK", "Rs.850.00 debited from your HDFC A/c XX4321 at Store Ref 222200001111", baseTime)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val res = mgr.importTransactions(scan) as SmsImportResult.Success
        assertEquals(1, res.insertedCount)
        assertEquals(0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals(850.0, saved.amount, 0.001)
        assertEquals("Store", saved.merchant)
        assertNull(saved.accountId)
        assertEquals("4321", saved.accountSuffix)
    }

    @Test
    fun b2_12_historicalImportEngineAndRecoveryNeverRecreateRejectedAccount() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("sbi", InstrumentType.BANK_ACCOUNT, "5678", "SBI").isSuccess)
        val sms = SmsRecord(12L, "AD-SBIINB", "Rs.420.00 debited from your SBI A/c XX5678 at Cafe Ref 222200001112", baseTime)
        val reader = InMemorySmsReader(records = listOf(sms))
        val mgr = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val engine = HistoricalImportEngine(expenseDao, importDao, reader, { true }, persistenceManager = TransactionPersistenceManager, synchronizer = synchronizer, scope = scope)
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(1, started.snapshot.insertedCount)
        assertEquals(0, accountRepo.getCount())
        engine.dropInMemoryCacheForTesting(started.sessionId)
        engine.resumeSession(started.sessionId, launchAsync = false)
        assertEquals(0, accountRepo.getCount())
        assertNull(expenseDao.getAllExpensesList().single().accountId)
    }

    @Test
    fun b2_13_liveNotificationNeverLinksOrMatchesRejectedAccount() = runBlocking {
        // Seed active AND rejected row simultaneously to verify defense-in-depth in matcher + persistence
        accountRepo.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED))
        accountRepo.recordRejection(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "4321"))

        val body = "Rs.299.00 debited from your HDFC A/c XX4321 at Shop Ref 222200001113"
        val match = matcher.match("4321", InstrumentType.BANK_ACCOUNT, "hdfc")
        assertEquals(KnownFinancialAccountMatchResult.Unmatched, match)

        val captured = CapturedNotificationInfo("com.google.android.apps.messaging", "live_rej_1", baseTime, "AD-HDFCBK", body, category = "sms")
        val res = TransactionPersistenceManager.processCapturedNotification(captured, expenseDao, matcher) as ExpensePersistenceResult.Inserted
        assertNull(res.expense.accountId)
        assertEquals(299.0, res.expense.amount, 0.001)
    }

    @Test
    fun b2_14_repositoryRefusesInferredUpsertOfRejectedAccount() = runBlocking {
        accountRepo.recordRejection(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "4321"))
        var blocked = false
        try {
            accountRepo.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS))
        } catch (_: IllegalStateException) {
            blocked = true
        }
        assertTrue("Repository must refuse inferred upsert of rejected identity", blocked)
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun b2_15_synchronizerRefusesRejectedAccountEvenWithHighConfidence() = runBlocking {
        accountRepo.recordRejection(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "4321"))
        val synced = synchronizer.synchronize(
            strongIdentity("hdfc", "HDFC Bank", "4321"),
            AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
        )
        assertNull(synced)
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun b2_16_duplicateEnrichmentNeverLinksOrResurrectsRejectedAccount() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321").isSuccess)
        val expId = expenseDao.insert(Expense(amount = 350.0, merchant = "Store", type = "Debit", dateMillis = baseTime, notificationKey = "sms_dup_rej", accountId = null, accountSuffix = "4321")).toInt()
        val sms = SmsRecord(16L, "AD-HDFCBK", "Rs.350.00 debited from your HDFC A/c XX4321 at Store Ref 222200001116", baseTime)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), expenseDao, TransactionPersistenceManager, synchronizer)
        mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
        assertEquals(0, accountRepo.getCount())
        assertNull(expenseDao.getExpenseById(expId)!!.accountId)
    }

    @Test
    fun b2_17_repeatedHistoricalScansNeverRecreateRejectedAccount() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321").isSuccess)
        val sms = SmsRecord(17L, "AD-HDFCBK", "Rs.120.00 debited from your HDFC A/c XX4321 at A Ref 222200001117", baseTime)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), expenseDao, TransactionPersistenceManager, synchronizer)
        repeat(3) {
            mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
        }
        assertEquals(0, accountRepo.getCount())
        assertEquals(1, expenseDao.getCount())
        assertNull(expenseDao.getAllExpensesList().single().accountId)
    }

    @Test
    fun b2_18_separateRepositoryInstanceSeesRejectionImmediatelyNoStaleCache() = runBlocking {
        val repoA = KnownFinancialAccountRepository(accountDao, rejectedDao)
        val repoB = KnownFinancialAccountRepository(accountDao, rejectedDao)
        repoA.recordRejection(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "4321"))
        val syncB = HistoricalSmsAccountRegistrySynchronizer(repoB, expenseDao)
        assertNull(syncB.synchronize(strongIdentity("hdfc", "HDFC Bank", "4321"), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED))
        assertEquals(0, accountDao.getCount())
    }

    // =========================================================================
    // 3. Account Lifecycle Distinction & Explicit Restoration (19..24)
    // =========================================================================

    @Test
    fun b2_19_deleteAccountDoesNotCreateRejectionRecord() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(acct)
        assertTrue(recon.deleteAccount(acct.id).isSuccess)
        assertEquals(0, accountRepo.getCount())
        assertEquals("Simple remove/delete must NOT create permanent rejection tombstone", 0, rejectedDao.getCount())
    }

    @Test
    fun b2_20_unlinkTransactionDoesNotRejectAccount() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(Expense(amount = 100.0, merchant = "X", type = "Debit", dateMillis = baseTime, accountId = acct.id, accountSuffix = "4321")).toInt()
        assertTrue(recon.unlinkAccount(txId).isSuccess)
        assertNotNull(accountRepo.getById(acct.id))
        assertEquals(0, rejectedDao.getCount())
    }

    @Test
    fun b2_21_mergeAccountsDoesNotRejectSourceInstitution() = runBlocking {
        val unknown = KnownFinancialAccount.create(null, null, "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.LOW, AccountSource.HISTORICAL_SMS)
        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(unknown)
        accountRepo.upsert(hdfc)
        assertTrue(recon.mergeAccounts(unknown.id, hdfc.id).isSuccess)
        assertEquals(0, rejectedDao.getCount())
    }

    @Test
    fun b2_22_rejectAccountUnlinksExpensesPreservesDataAndRecordsRejection() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(Expense(amount = 550.0, merchant = "Merchant", type = "Debit", dateMillis = baseTime, accountId = acct.id, accountSuffix = "4321", note = "Keep me")).toInt()

        val res = recon.rejectAccount(acct.id)
        assertTrue(res.isSuccess)
        assertEquals(1, res.getOrThrow())
        assertNull(accountRepo.getById(acct.id))
        assertTrue(accountRepo.isRejected(acct.id))
        val tx = expenseDao.getExpenseById(txId)!!
        assertNull(tx.accountId)
        assertEquals("4321", tx.accountSuffix)
        assertEquals(550.0, tx.amount, 0.001)
        assertEquals("Merchant", tx.merchant)
        assertEquals("Keep me", tx.note)
    }

    @Test
    fun b2_23_explicitRestoreClearsOnlyTargetRejectionWithoutBulkReassigningExpenses() = runBlocking {
        recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank")
        recon.rejectAccountIdentity("icici", InstrumentType.BANK_ACCOUNT, "5678", "ICICI Bank")
        val oldTxId = expenseDao.insert(Expense(amount = 200.0, merchant = "Old", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "1234")).toInt()

        val restored = recon.restoreRejectedAccount("hdfc_bank_account_1234").getOrThrow()
        assertEquals("hdfc_bank_account_1234", restored.id)
        assertEquals(AccountSource.USER_CONFIRMED, restored.source)
        assertEquals(IdentityConfidence.HIGH, restored.confidence)
        assertFalse(accountRepo.isRejected("hdfc_bank_account_1234"))
        assertTrue("Other rejection records must remain intact", accountRepo.isRejected("icici_bank_account_5678"))
        assertNull("Restoration must NOT auto-reassign historical expenses", expenseDao.getExpenseById(oldTxId)!!.accountId)
    }

    @Test
    fun b2_24_restorationFollowedByNewSmsMatchesRestoredConfirmedAccount() = runBlocking {
        recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank")
        assertTrue(recon.restoreRejectedAccount("hdfc_bank_account_4321").isSuccess)
        val sms = SmsRecord(24L, "AD-HDFCBK", "Rs.310.00 debited from your HDFC A/c XX4321 at Store Ref 333300001124", baseTime)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), expenseDao, TransactionPersistenceManager, synchronizer)
        mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals("hdfc_bank_account_4321", saved.accountId)
        assertEquals(AccountSource.USER_CONFIRMED, accountRepo.getById("hdfc_bank_account_4321")!!.source)
    }

    // =========================================================================
    // 4. RCS-005 — Atomic Conditional Account Backfill (25..29)
    // =========================================================================

    @Test
    fun b2_25_conditionalBackfillRefusesToOverwriteInterveningManualAssignment() = runBlocking {
        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val sbi = KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(hdfc)
        accountRepo.upsert(sbi)
        val txId = expenseDao.insert(Expense(amount = 400.0, merchant = "Shop", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321", note = "Bank: HDFC Bank")).toInt()
        val staleSnapshot = expenseDao.getExpenseById(txId)!!

        // Intervening manual assignment happens AFTER staleSnapshot was read
        assertTrue(recon.assignAccount(txId, sbi.id).isSuccess)
        val outcome = backfiller.backfillSingleExpense(staleSnapshot)
        assertEquals("Zero-row conditional update MUST report SKIPPED, never RECONCILED", AccountReconciliationBackfiller.Outcome.SKIPPED, outcome)
        assertEquals("Manual assignment MUST remain protected", sbi.id, expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun b2_26_conditionalBackfillSkipsDeletedAccount() = runBlocking {
        val txId = expenseDao.insert(Expense(amount = 300.0, merchant = "Cafe", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321", note = "Bank: HDFC Bank")).toInt()
        val updatedRows = expenseDao.linkAccountIfUnassignedAndEligible(txId, "hdfc_bank_account_4321", "4321", "4321")
        assertEquals(0, updatedRows)
        assertNull(expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun b2_27_conditionalBackfillSkipsRejectedAccountEvenIfRowStillPresent() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(acct)
        accountRepo.recordRejection(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "4321"))
        val txId = expenseDao.insert(Expense(amount = 300.0, merchant = "Cafe", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321", note = "Bank: HDFC Bank")).toInt()
        val outcome = backfiller.backfillSingleExpense(expenseDao.getExpenseById(txId)!!)
        assertEquals(AccountReconciliationBackfiller.Outcome.UNMATCHED, outcome)
        assertNull(expenseDao.getExpenseById(txId)!!.accountId)
        assertEquals(0, expenseDao.linkAccountIfUnassignedAndEligible(txId, acct.id, "4321", "4321"))
    }

    @Test
    fun b2_28_suffixOnlyBackfillNeverClearsManualAccountOrOverwritesNewerSuffix() = runBlocking {
        val acct = KnownFinancialAccount.create("sbi", "SBI", "9999", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(Expense(amount = 200.0, merchant = "Tea", type = "Debit", dateMillis = baseTime, accountId = acct.id, accountSuffix = "9999")).toInt()
        assertEquals(0, expenseDao.updateAccountSuffixIfUnassigned(txId, "4321"))
        val after = expenseDao.getExpenseById(txId)!!
        assertEquals(acct.id, after.accountId)
        assertEquals("9999", after.accountSuffix)
    }

    @Test
    fun b2_29_deletedExpenseDuringBackfillReturnsSkipped() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(Expense(amount = 200.0, merchant = "Tea", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321", note = "Bank: HDFC Bank")).toInt()
        val snapshot = expenseDao.getExpenseById(txId)!!
        expenseDao.delete(snapshot)
        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, backfiller.backfillSingleExpense(snapshot))
    }

    // =========================================================================
    // 5. Backup & Restore Compatibility (30..36)
    // =========================================================================

    @Test
    fun b2_30_backupValidatorAcceptsValidRejectedAccountsAndLegacyEmptyList() {
        val validPayload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto("hdfc_bank_account_1234", "hdfc", "BANK_ACCOUNT", "1234", baseTime, "USER_REJECTED", "HDFC Bank")
            )
        )
        assertTrue(BackupValidator.validate(validPayload) is ValidationResult.Success)

        val legacyJson = """{"metadata":{"formatVersion":2,"databaseSchemaVersion":13,"exportedAt":1767300000000},"categories":[],"accounts":[],"transactions":[],"rules":[],"aliases":[],"budgets":[],"budgetAlertStates":[]}"""
        val parsed = BackupSerializer.fromJsonString(legacyJson)
        assertTrue(parsed.rejectedAccounts.isEmpty())
        assertTrue(BackupValidator.validate(parsed) is ValidationResult.Success)
    }

    @Test
    fun b2_31_backupValidatorRejectsMalformedRejectionRecords() {
        val badSuffix = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            rejectedAccounts = listOf(RejectedAccountBackupDto("hdfc_bank_account_12", "hdfc", "BANK_ACCOUNT", "12", baseTime))
        )
        assertTrue(BackupValidator.validate(badSuffix) is ValidationResult.Failure)

        val missingInst = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            rejectedAccounts = listOf(RejectedAccountBackupDto("unknown_bank_account_1234", null, "BANK_ACCOUNT", "1234", baseTime))
        )
        assertTrue(BackupValidator.validate(missingInst) is ValidationResult.Failure)

        val dupId = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto("hdfc_bank_account_1234", "hdfc", "BANK_ACCOUNT", "1234", baseTime),
                RejectedAccountBackupDto("hdfc_bank_account_1234", "hdfc", "BANK_ACCOUNT", "1234", baseTime + 1)
            )
        )
        assertTrue(BackupValidator.validate(dupId) is ValidationResult.Failure)
    }

    @Test
    fun b2_32_backupChecksumDetectsTamperedRejectedAccountsAndPreservesLegacyChecksum() {
        val basePayload = ArcTrackrBackupPayload(metadata = BackupMetadata(formatVersion = 2, databaseSchemaVersion = 13))
        val out = ByteArrayOutputStream()
        val meta = BackupSerializer.writePayload(basePayload, out)
        val roundTripped = BackupSerializer.readPayload(ByteArrayInputStream(out.toByteArray()))
        assertEquals(meta.checksum, BackupSerializer.computePayloadChecksum(roundTripped))

        val withRej = basePayload.copy(
            rejectedAccounts = listOf(RejectedAccountBackupDto("hdfc_bank_account_1234", "hdfc", "BANK_ACCOUNT", "1234", baseTime))
        )
        val outRej = ByteArrayOutputStream()
        val metaRej = BackupSerializer.writePayload(withRej, outRej)
        val tampered = BackupSerializer.readPayload(ByteArrayInputStream(outRej.toByteArray())).let {
            it.copy(rejectedAccounts = it.rejectedAccounts.map { r -> r.copy(accountSuffix = "5678") })
        }
        assertFalse(metaRej.checksum == BackupSerializer.computePayloadChecksum(tampered))
    }

    @Test
    fun b2_33_mergeRestoreNeverResurrectsLocallyRejectedAccountOrMisAssignsToSiblingBank() = runBlocking {
        // Test via real BackupManager with a fake AppDatabase-less setup is limited for rejectedDao;
        // full Room merge tests run in Phase1102Batch2RejectionAndMigrationDeviceTest.
        // Here verify BackupValidator handles backup containing BOTH active + rejected for same identity cleanly.
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(
                AccountBackupDto("hdfc_bank_account_1234", "hdfc", "HDFC Bank", "1234", "BANK_ACCOUNT", "HIGH", "HISTORICAL_SMS"),
                AccountBackupDto("sbi_bank_account_1234", "sbi", "SBI", "1234", "BANK_ACCOUNT", "HIGH", "USER_CONFIRMED")
            ),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto("hdfc_bank_account_1234", "hdfc", "BANK_ACCOUNT", "1234", baseTime)
            ),
            transactions = listOf(
                ExpenseBackupDto(1, 500.0, "Store", baseTime, "Debit", "sms_1", accountId = "hdfc_bank_account_1234", accountSuffix = "1234")
            )
        )
        assertTrue(BackupValidator.validate(payload, fullRestore = true) is ValidationResult.Success)
    }

    // =========================================================================
    // 6. Concurrency & Failure Injection (34..38)
    // =========================================================================

    @Test
    fun b2_34_simultaneousRejectionRequestsAreIdempotent() = runBlocking {
        val gate = CountDownLatch(1)
        val jobs = (0 until 6).map {
            async(Dispatchers.IO) {
                gate.await()
                recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank")
            }
        }
        gate.countDown()
        val results = jobs.awaitAll()
        assertTrue(results.all { it.isSuccess })
        assertEquals(1, rejectedDao.getCount())
        assertTrue(accountRepo.isRejected("hdfc_bank_account_4321"))
    }

    @Test
    fun b2_35_concurrentRejectionAndHistoricalImportNeverLeaveActiveRejectedAccount() = runBlocking {
        val sms = SmsRecord(35L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 444400001135", baseTime)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val gate = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) { gate.await(); recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank") }
        val j2 = async(Dispatchers.IO) { gate.await(); mgr.importTransactions(scan) }
        gate.countDown()
        awaitAll(j1, j2)

        assertTrue(accountRepo.isRejected("hdfc_bank_account_4321"))
        assertNull("After concurrent reject + import, rejected account must NOT remain active", accountRepo.getById("hdfc_bank_account_4321"))
        assertEquals(1, expenseDao.getCount())
    }

    @Test
    fun b2_36_failureDuringRejectionInsertDoesNotDeleteActiveAccount() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(acct)
        val failRejDao = object : RejectedFinancialAccountDao by rejectedDao {
            override fun upsert(rejection: RejectedFinancialAccount): Long {
                throw IllegalStateException("Injected rejection insert failure")
            }
        }
        val failingRepo = KnownFinancialAccountRepository(accountDao, failRejDao)
        val failingRecon = AccountReconciliationManager(expenseDao, failingRepo)
        var failed = false
        try {
            failingRecon.rejectAccount(acct.id)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertNotNull("Active account MUST remain intact when rejection persistence fails", accountDao.getById(acct.id))
        assertEquals(0, rejectedDao.getCount())
    }

    @Test
    fun b2_37_unrejectOnlyRemovesRejectionWithoutCreatingAccount() = runBlocking {
        recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank")
        assertTrue(recon.unrejectOnly("hdfc_bank_account_4321").getOrThrow())
        assertFalse(accountRepo.isRejected("hdfc_bank_account_4321"))
        assertNull(accountRepo.getById("hdfc_bank_account_4321"))
    }

    @Test
    fun b2_38_multipleSynchronizerInstancesHonorRejectionConcurrently() = runBlocking {
        accountRepo.recordRejection(RejectedFinancialAccount.create("sbi", InstrumentType.BANK_ACCOUNT, "9020"))
        val gate = CountDownLatch(1)
        val jobs = (0 until 6).map {
            async(Dispatchers.IO) {
                gate.await()
                val sync = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(accountDao, rejectedDao), expenseDao)
                sync.evaluateAndSynchronize(strongIdentity("sbi", "SBI", "9020"), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED).second
            }
        }
        gate.countDown()
        val outcomes = jobs.awaitAll()
        assertTrue(outcomes.all { it == null })
        assertEquals(0, accountDao.getCount())
    }
}
