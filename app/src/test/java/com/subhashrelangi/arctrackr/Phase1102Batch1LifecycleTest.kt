package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportItemOutcome
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationPolicy
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationReason
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.ExistingAccountMatchDecision
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.OwnershipEvidenceLevel
import com.subhashrelangi.arctrackr.engine.account.RegistrationDecision
import com.subhashrelangi.arctrackr.engine.account.SuffixEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.DedupDecision
import com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel
import com.subhashrelangi.arctrackr.engine.pipeline.FinancialClassifier
import com.subhashrelangi.arctrackr.engine.pipeline.MatchStrategy
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionSourceEvent
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionSourceType
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1.10.2 Batch 1 — Account Registration Lifecycle & Ownership Eligibility regression tests.
 *
 * Uses REAL production entry points and verifies final persisted database state rather than
 * return values alone. Strictly synthetic data.
 */
class Phase1102Batch1LifecycleTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var reconciliationManager: AccountReconciliationManager
    private lateinit var transactionManager: TransactionManager
    private lateinit var scope: CoroutineScope

    private val baseTime = 1767200000000L // synthetic timestamp

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        importDao = FakeHistoricalImportDao(expenseDao)
        accountDao = FakeKnownFinancialAccountDao()
        accountRepo = KnownFinancialAccountRepository(accountDao)
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, expenseDao)
        reconciliationManager = AccountReconciliationManager(expenseDao, accountRepo)
        transactionManager = TransactionManager(expenseDao)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        TransactionPersistenceManager.matcher = matcher
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.matcher = null
    }

    private fun runPipeline(
        body: String,
        sender: String,
        key: String = "sms_b1",
        postTime: Long = baseTime
    ): Triple<StructuredTransactionCandidate, ValidatedTransactionCandidate, FinancialAccountIdentity> {
        val captured = CapturedNotificationInfo(
            packageName = sender,
            notificationKey = key,
            postTime = postTime,
            title = sender,
            text = body,
            category = "sms"
        )
        val norm = NotificationNormalizer.normalize(captured)!!
        val cls = FinancialClassifier.classify(norm)
        val struct = StructuredTransactionExtractor.extractDirect(norm, cls)
        val validated = TransactionValidator.validate(struct, cls)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, sender)
        return Triple(struct, validated, identity)
    }

    private fun newEngine(reader: InMemorySmsReader, dao: FakeExpenseDao = expenseDao, sync: HistoricalSmsAccountRegistrySynchronizer? = synchronizer) =
        HistoricalImportEngine(
            expenseDao = dao,
            importDao = importDao,
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            synchronizer = sync,
            scope = scope
        )

    private fun failingInsertExpenseDao(): FakeExpenseDao = object : FakeExpenseDao() {
        override suspend fun insert(expense: Expense): Long {
            throw IllegalStateException("Synthetic DB insert failure")
        }
    }

    private fun failingAccountDao(): com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao {
        val delegate = FakeKnownFinancialAccountDao()
        return object : com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao by delegate {
            override fun insert(account: KnownFinancialAccount): Long {
                throw IllegalStateException("Synthetic account registry write failure")
            }
        }
    }

    // =========================================================================
    // A. AID-005 — Transaction Persistence Lifecycle (No Premature / Pending Sync)
    // =========================================================================

    @Test
    fun s01_scanPreviewWithoutConfirmation_registersNoAccountsAndNoExpenses() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(1L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 111222333444", baseTime),
                SmsRecord(2L, "AD-SBIINB", "Rs.1200.00 credited to your SBI A/c XX5678 from Employer Ref 222333444555", baseTime + 1000L)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(2, scan.scannedItems.size)
        assertEquals(2, scan.accountGroups.size)
        assertEquals("Preview scan must never register accounts", 0, accountRepo.getCount())
        assertEquals("Preview scan must never insert expenses", 0, expenseDao.getCount())
    }

    @Test
    fun s02_scanFollowedByCancellation_registersNoAccountsAndNoExpenses() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(10L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 111222333445", baseTime),
                SmsRecord(11L, "AD-SBIINB", "Rs.900.00 debited from your SBI A/c XX5678 at Cafe Ref 111222333446", baseTime + 5000L)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        // Cancel immediately on first import progress callback
        val res = manager.importTransactions(scan) { false }
        assertEquals(com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Cancelled, res)
        assertEquals("Cancelled import before any commit must NOT register accounts", 0, accountRepo.getCount())
        assertEquals("Cancelled import before any commit must NOT insert expenses", 0, expenseDao.getCount())
    }

    @Test
    fun s03_deselectedAccountGroup_neitherExpenseNorAccountPersisted() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(20L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 222333444001", baseTime),
                SmsRecord(21L, "AD-SBIINB", "Rs.800.00 debited from your SBI A/c XX5678 at Mart Ref 222333444002", baseTime + 2000L)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan, selectedGroupIds = setOf("hdfc_bank_account_4321"))

        assertEquals(1, accountRepo.getCount())
        assertNotNull(accountRepo.getById("hdfc_bank_account_4321"))
        assertNull("Deselected group account must never be registered", accountRepo.getById("sbi_bank_account_5678"))
        assertEquals(1, expenseDao.getCount())
        assertEquals("hdfc_bank_account_4321", expenseDao.getAllExpensesList().single().accountId)
    }

    @Test
    fun s04_confirmedImport_registersEligibleAccountAndLinksExpense() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(30L, "AD-IPPB", "Rs.350.00 debited from your IPPB A/c XX2468 at Grocery Ref 333444555001", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val res = manager.importTransactions(scan) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals(1, res.insertedCount)
        assertEquals(1, accountRepo.getCount())
        val acct = accountRepo.getById("ippb_bank_account_2468")
        assertNotNull(acct)
        assertEquals(IdentityConfidence.HIGH, acct!!.confidence)
        val exp = expenseDao.getAllExpensesList().single()
        assertEquals("ippb_bank_account_2468", exp.accountId)
        assertEquals("2468", exp.accountSuffix)
    }

    @Test
    fun s05_failedExpenseInsertion_inImportManager_mustNotRegisterAccount() = runBlocking {
        val failDao = failingInsertExpenseDao()
        val sync = HistoricalSmsAccountRegistrySynchronizer(accountRepo, failDao)
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(40L, "AD-HDFCBK", "Rs.750.00 debited from your HDFC A/c XX4321 at Store Ref 444555666001", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, failDao, TransactionPersistenceManager, sync)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val res = manager.importTransactions(scan) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals(0, res.insertedCount)
        assertEquals(1, res.errorCount)
        assertEquals("Failed expense insertion must NEVER register an account (AID-005)", 0, accountRepo.getCount())
        assertEquals(0, failDao.getCount())
    }

    @Test
    fun s06_failedExpenseInsertion_inImportEngine_mustNotRegisterAccount() = runBlocking {
        val failDao = failingInsertExpenseDao()
        val impDao = FakeHistoricalImportDao(failDao)
        val sync = HistoricalSmsAccountRegistrySynchronizer(accountRepo, failDao)
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(41L, "AD-SBIINB", "Rs.750.00 debited from your SBI A/c XX5678 at Store Ref 444555666002", baseTime)
            )
        )
        val engine = HistoricalImportEngine(
            expenseDao = failDao,
            importDao = impDao,
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            synchronizer = sync,
            scope = scope
        )
        val manager = HistoricalSmsImportManager(reader, failDao, TransactionPersistenceManager, sync)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.FAILED, started.snapshot.state)
        assertEquals("Failed engine expense insertion must NEVER register an account", 0, accountRepo.getCount())
        assertEquals(0, failDao.getCount())
    }

    @Test
    fun s07_failedAccountRegistration_preservesExpenseWithNullAccountIdAndNoDanglingLink() = runBlocking {
        val brokenAccountDao = failingAccountDao()
        val brokenRepo = KnownFinancialAccountRepository(brokenAccountDao)
        val brokenSync = HistoricalSmsAccountRegistrySynchronizer(brokenRepo, expenseDao)
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(50L, "AD-HDFCBK", "Rs.600.00 debited from your HDFC A/c XX4321 at Store Ref 555666777001", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, brokenSync)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val res = manager.importTransactions(scan) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals("Expense must remain preserved even when account registration fails", 1, res.insertedCount)
        assertEquals(1, expenseDao.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals(600.0, saved.amount, 0.001)
        assertNull("Expense must NEVER hold a dangling accountId when registration failed", saved.accountId)
        assertEquals("4321", saved.accountSuffix)
    }

    @Test
    fun s08_reviewPendingInImportEngine_doesNotRegisterNewAccountOrPersistDanglingId() = runBlocking {
        // Unknown-direction positive event -> persists as ReviewPending!
        val body = "Rs.900.00 transaction alert for your SBI A/c XX7788 Ref 666777888001"
        val reader = InMemorySmsReader(
            records = listOf(SmsRecord(60L, "AD-SBIINB", body, baseTime))
        )
        val candidate = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_60",
            packageName = "AD-SBIINB",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 900.0,
            merchant = "Store",
            direction = TransactionDirection.UNKNOWN,
            bank = "SBI",
            accountSuffix = "7788",
            rawContent = body
        )
        val validated = ValidatedTransactionCandidate(
            candidate = candidate,
            validationState = ValidationState.NEEDS_REVIEW,
            evidenceLevel = EvidenceLevel.MODERATE,
            isStructurallyValid = true
        )
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-SBIINB")
        val item = com.subhashrelangi.arctrackr.engine.account.ScannedTransactionItem(
            candidate = validated,
            sourceEvent = TransactionSourceEvent(TransactionSourceType.SMS_HISTORY, "sms_60", "AD-SBIINB", body, baseTime),
            plannedDecision = DedupDecision.NEEDS_REVIEW,
            matchStrategy = MatchStrategy.NONE,
            reason = "Direction unknown",
            accountIdentity = identity
        )
        val scan = SmsScanResult.Success(0L, Long.MAX_VALUE, 1, 1, 0, 0, 1, 0, 0, 0, 1, 0, 0.0, 0.0, listOf(item))

        val engine = newEngine(reader)
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(1, started.snapshot.pendingReviewCount)
        assertEquals("ReviewPending MUST NOT register a new account (AID-005)", 0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertTrue(saved.isPending)
        assertNull("ReviewPending expense MUST NOT hold a dangling nonexistent accountId", saved.accountId)
        assertEquals("7788", saved.accountSuffix)
    }

    @Test
    fun s09_reviewPendingInImportManager_doesNotRegisterNewAccountOrPersistDanglingId() = runBlocking {
        val body = "Rs.900.00 transaction alert for your SBI A/c XX7788 Ref 666777888002"
        val reader = InMemorySmsReader(
            records = listOf(SmsRecord(61L, "AD-SBIINB", body, baseTime))
        )
        val candidate = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_61",
            packageName = "AD-SBIINB",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 900.0,
            merchant = "Store",
            direction = TransactionDirection.UNKNOWN,
            bank = "SBI",
            accountSuffix = "7788",
            rawContent = body
        )
        val validated = ValidatedTransactionCandidate(
            candidate = candidate,
            validationState = ValidationState.NEEDS_REVIEW,
            evidenceLevel = EvidenceLevel.MODERATE,
            isStructurallyValid = true
        )
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-SBIINB")
        val item = com.subhashrelangi.arctrackr.engine.account.ScannedTransactionItem(
            candidate = validated,
            sourceEvent = TransactionSourceEvent(TransactionSourceType.SMS_HISTORY, "sms_61", "AD-SBIINB", body, baseTime),
            plannedDecision = DedupDecision.NEEDS_REVIEW,
            matchStrategy = MatchStrategy.NONE,
            reason = "Direction unknown",
            accountIdentity = identity
        )
        val scan = SmsScanResult.Success(0L, Long.MAX_VALUE, 1, 1, 0, 0, 1, 0, 0, 0, 1, 0, 0.0, 0.0, listOf(item))

        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val res = manager.importTransactions(scan) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals(1, res.reviewPendingCount)
        assertEquals("ReviewPending in HistoricalSmsImportManager MUST NOT register an account (AID-005)", 0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertTrue(saved.isPending)
        assertNull("ReviewPending expense MUST NOT hold a dangling nonexistent accountId", saved.accountId)
    }

    @Test
    fun s10_insertedPendingTransaction_doesNotAutoRegisterAccount() = runBlocking {
        val body = "Rs.450.00 debited from your HDFC A/c XX4321 at Store (PENDING) Ref 666777888003"
        val candidate = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_62",
            packageName = "AD-HDFCBK",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 450.0,
            merchant = "Store",
            direction = TransactionDirection.DEBIT,
            status = TransactionStatus.PENDING,
            bank = "HDFC Bank",
            accountSuffix = "4321",
            rawContent = body
        )
        val validated = ValidatedTransactionCandidate(
            candidate = candidate,
            validationState = ValidationState.NEEDS_REVIEW,
            evidenceLevel = EvidenceLevel.MODERATE,
            isStructurallyValid = true
        )
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-HDFCBK")
        val item = com.subhashrelangi.arctrackr.engine.account.ScannedTransactionItem(
            candidate = validated,
            sourceEvent = TransactionSourceEvent(TransactionSourceType.SMS_HISTORY, "sms_62", "AD-HDFCBK", body, baseTime),
            plannedDecision = DedupDecision.NEW_TRANSACTION,
            matchStrategy = MatchStrategy.NONE,
            reason = "Pending",
            accountIdentity = identity
        )
        val scan = SmsScanResult.Success(0L, Long.MAX_VALUE, 1, 1, 0, 0, 1, 1, 0, 0, 1, 0, 450.0, 0.0, listOf(item))
        val engine = newEngine(InMemorySmsReader())
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(1, started.snapshot.insertedCount)
        assertEquals("Inserted(isPending=true) must NOT auto-register a new account", 0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertTrue(saved.isPending)
        assertNull("Pending inserted expense must NOT hold a dangling accountId", saved.accountId)
    }

    @Test
    fun s11_pendingExpenseApprovedByUser_keepsExpenseAndAllowsManualAccountLink() = runBlocking {
        val pendingId = expenseDao.insert(
            Expense(
                amount = 900.0,
                merchant = "Store",
                type = "Debit",
                dateMillis = baseTime,
                isPending = true,
                accountId = null,
                accountSuffix = "7788"
            )
        ).toInt()
        val approved = expenseDao.approvePendingTransactions(listOf(pendingId))
        assertEquals(1, approved)
        assertEquals(0, accountRepo.getCount())
        val userAcct = KnownFinancialAccount.create("sbi", "SBI", "7788", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        reconciliationManager.registerAccount(userAcct)
        val assigned = reconciliationManager.assignAccount(pendingId, userAcct.id)
        assertTrue(assigned.isSuccess)
        val saved = expenseDao.getExpenseById(pendingId)!!
        assertEquals(false, saved.isPending)
        assertEquals("sbi_bank_account_7788", saved.accountId)
        assertEquals(AccountSource.USER_CONFIRMED, accountRepo.getById(userAcct.id)!!.source)
    }

    @Test
    fun s12_pendingExpenseDismissedByUser_registersNoAccountAndTombstonesSource() = runBlocking {
        val pendingId = expenseDao.insert(
            Expense(
                amount = 900.0,
                merchant = "Store",
                type = "Debit",
                dateMillis = baseTime,
                isPending = true,
                source = "SMS_HISTORY",
                notificationKey = "sms_dismiss_1",
                accountId = null,
                accountSuffix = "7788"
            )
        ).toInt()
        val dismissed = transactionManager.dismissTransaction(pendingId)
        assertTrue(dismissed.isSuccess)
        assertEquals(0, expenseDao.getCount())
        assertEquals(0, accountRepo.getCount())
        assertTrue(expenseDao.isSourceKeyTombstoned("sms_dismiss_1"))
    }

    @Test
    fun s13_duplicateSmsImport_createsNoDuplicateAccountOrExpense() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(70L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 777888999001", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan1 = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan1)
        assertEquals(1, expenseDao.getCount())
        assertEquals(1, accountRepo.getCount())

        // Delete account externally? No, repeat import with existing account and existing expense
        val scan2 = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val res2 = manager.importTransactions(scan2) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals(0, res2.insertedCount)
        assertEquals(1, res2.duplicatesSkippedCount)
        assertEquals(1, expenseDao.getCount())
        assertEquals(1, accountRepo.getCount())
    }

    @Test
    fun s14_duplicateSmsAfterAccountRemoved_duplicateOutcomeDoesNotResurrectAccount() = runBlocking {
        val body = "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 777888999002"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(71L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan1 = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan1)
        assertEquals(1, accountRepo.getCount())
        // User deletes account
        reconciliationManager.deleteAccount("hdfc_bank_account_4321")
        assertEquals(0, accountRepo.getCount())
        assertNull(expenseDao.getAllExpensesList().single().accountId)

        // Re-importing the exact duplicate transaction must NOT resurrect the account via DUPLICATE path
        val res2 = manager.importTransactions(scan1) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals(0, res2.insertedCount)
        assertEquals(1, res2.duplicatesSkippedCount)
        assertEquals("DUPLICATE outcome must NOT register a new account", 0, accountRepo.getCount())
    }

    @Test
    fun s15_duplicateLiveNotification_createsNoAccountAndNoDuplicateExpense() = runBlocking {
        val body = "Rs.400.00 debited from your HDFC A/c XX4321 at Cafe Ref 777888999003"
        val n1 = CapturedNotificationInfo("com.google.android.apps.messaging", "live_dup_1", baseTime, "AD-HDFCBK", body, category = "sms")
        val r1 = TransactionPersistenceManager.processCapturedNotification(n1, expenseDao, matcher)
        assertTrue(r1 is ExpensePersistenceResult.Inserted)
        val r2 = TransactionPersistenceManager.processCapturedNotification(n1, expenseDao, matcher)
        assertTrue(r2 is ExpensePersistenceResult.SkippedDuplicate)
        assertEquals(1, expenseDao.getCount())
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun s16_simultaneousSmsAndNotificationIngestion_staysConsistentWithZeroDuplicates() = runBlocking {
        val body = "Rs.650.00 debited from your HDFC A/c XX4321 at Store Ref 888999000111"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(80L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val live = CapturedNotificationInfo("com.google.android.apps.messaging", "live_conc_1", baseTime + 500L, "AD-HDFCBK", body, category = "sms")

        val tasks = listOf(
            async(Dispatchers.IO) { manager.importTransactions(scan) },
            async(Dispatchers.IO) { TransactionPersistenceManager.processCapturedNotification(live, expenseDao, matcher) },
            async(Dispatchers.IO) { manager.importTransactions(scan) }
        )
        tasks.awaitAll()

        assertEquals("Exactly one logical expense must survive concurrent ingestion", 1, expenseDao.getCount())
        assertEquals("Account registry must have exact 1 record for hdfc_bank_account_4321", 1, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals("hdfc_bank_account_4321", saved.accountId)
        assertEquals("4321", saved.accountSuffix)
        val acct = accountRepo.getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.HISTORICAL_SMS, acct.source)
        assertEquals(IdentityConfidence.HIGH, acct.confidence)
    }

    @Test
    fun s17_repeatedHistoricalImport_isIdempotent() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(90L, "AD-HDFCBK", "Rs.100.00 debited from your HDFC A/c XX4321 at A Ref 999000111001", baseTime),
                SmsRecord(91L, "AD-SBIINB", "Rs.200.00 debited from your SBI A/c XX5678 at B Ref 999000111002", baseTime + 1000L)
            )
        )
        val engine = newEngine(reader)
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        engine.startImport(scan, null, null, launchAsync = false)
        engine.startImport(scan, null, null, launchAsync = false)
        assertEquals(2, expenseDao.getCount())
        assertEquals(2, accountRepo.getCount())
    }

    @Test
    fun s18_interruptedHistoricalImport_registersOnlyCommittedAccounts() = runBlocking {
        val r1 = SmsRecord(100L, "AD-HDFCBK", "Rs.150.00 debited from your HDFC A/c XX4321 at A Ref 101010101001", baseTime)
        val r2 = SmsRecord(101L, "AD-SBIINB", "Rs.250.00 debited from your SBI A/c XX5678 at B Ref 101010101002", baseTime + 2000L)
        val reader = InMemorySmsReader(records = listOf(r1, r2))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val calls = AtomicInteger(0)
        // Allow item 0 to process, cancel before item 1!
        val res = manager.importTransactions(scan) { calls.incrementAndGet() <= 1 }
        assertEquals(com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Cancelled, res)
        assertEquals(1, expenseDao.getCount())
        assertEquals("Only the committed item's account may be registered (AID-005)", 1, accountRepo.getCount())
        val committedAcctId = expenseDao.getAllExpensesList().single().accountId
        assertNotNull(committedAcctId)
        assertNotNull(accountRepo.getById(committedAcctId!!))
    }

    @Test
    fun s19_historicalImportRecovery_completesRemainingAndRegistersEligibleAccount() = runBlocking {
        val r1 = SmsRecord(110L, "AD-HDFCBK", "Rs.150.00 debited from your HDFC A/c XX4321 at A Ref 111010101001", baseTime)
        val r2 = SmsRecord(111L, "AD-SBIINB", "Rs.250.00 debited from your SBI A/c XX5678 at B Ref 111010101002", baseTime + 2000L)
        val reader = InMemorySmsReader(records = listOf(r1, r2))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val engine = newEngine(reader)
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)
        assertEquals(2, expenseDao.getCount())
        assertEquals(2, accountRepo.getCount())
        // Verify recovery re-run is a clean no-op
        engine.dropInMemoryCacheForTesting(started.sessionId)
        engine.resumeSession(started.sessionId, launchAsync = false)
        assertEquals(2, expenseDao.getCount())
        assertEquals(2, accountRepo.getCount())
    }

    @Test
    fun s20_userConfirmedAccountMatching_linksWithoutOverwritingOrDuplicating() = runBlocking {
        val confirmed = KnownFinancialAccount.create(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        accountRepo.upsert(confirmed)
        val body = "Rs.320.00 debited from your HDFC A/c XX4321 at Store Ref 121212121001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(120L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(1, accountRepo.getCount())
        val acct = accountRepo.getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.USER_CONFIRMED, acct.source)
        assertEquals(IdentityConfidence.HIGH, acct.confidence)
        assertEquals("hdfc_bank_account_4321", expenseDao.getAllExpensesList().single().accountId)
    }

    // =========================================================================
    // B. Ownership Eligibility & Weak Evidence Protection
    // =========================================================================

    @Test
    fun s21_unknownBank_doesNotAutoRegisterAccountAndPreservesExpense() = runBlocking {
        val body = "Rs.500.00 debited from your A/c XX4321 at Store Ref 131313131001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(130L, "+919876543210", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals("Unknown bank must NOT auto-register an owned account", 0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals(500.0, saved.amount, 0.001)
        assertNull("Expense must remain unlinked for user review", saved.accountId)
        assertEquals("4321", saved.accountSuffix)
    }

    @Test
    fun s22_sameSuffixAcrossMultipleBanks_stayStrictlySeparate() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(140L, "AD-HDFCBK", "Rs.100.00 debited from your HDFC A/c XX9020 at A Ref 141414141001", baseTime),
                SmsRecord(141L, "AD-SBIINB", "Rs.200.00 debited from your SBI A/c XX9020 at B Ref 141414141002", baseTime + 1000L)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(2, accountRepo.getCount())
        assertNotNull(accountRepo.getById("hdfc_bank_account_9020"))
        assertNotNull(accountRepo.getById("sbi_bank_account_9020"))
    }

    @Test
    fun s23_sameSuffixAcrossBankAccountAndCard_stayStrictlySeparate() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(150L, "AD-HDFCBK", "Rs.100.00 debited from your HDFC A/c XX9020 at A Ref 151515151001", baseTime),
                SmsRecord(151L, "AD-HDFCBK", "Rs.250.00 spent on your HDFC credit card XX9020 at B Ref 151515151002", baseTime + 1000L)
            )
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(2, accountRepo.getCount())
        assertNotNull(accountRepo.getById("hdfc_bank_account_9020"))
        assertNotNull(accountRepo.getById("hdfc_card_9020"))
    }

    @Test
    fun s24_counterpartyOnlyAccountSuffix_registersNoAccountAndPreservesExpense() = runBlocking {
        val body = "Rs.500.00 transferred to beneficiary A/c XX9876 Ref 161616161001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(160L, "AD-IPPB", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals(500.0, saved.amount, 0.001)
        assertNull(saved.accountId)
        assertNull(saved.accountSuffix)
    }

    @Test
    fun s25_conflictingBankEvidence_registersNoAccountAndPreservesExpense() = runBlocking {
        val body = "Rs.500.00 debited from your SBI A/c XX4321 at Store Ref 171717171001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(170L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals(500.0, saved.amount, 0.001)
        assertNull(saved.accountId)
    }

    @Test
    fun s26_existingIncorrectInferredAccount_notMatchedOnConflictOrNeutralEvidence() = runBlocking {
        accountRepo.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS))
        val body = "Rs.500.00 debited from your SBI A/c XX4321 at Store Ref 181818181001"
        val (struct, _, _) = runPipeline(body, "AD-HDFCBK", "sms_180")
        assertTrue(matcher.match(struct) !is KnownFinancialAccountMatchResult.Matched)
    }

    @Test
    fun s27_neutralBankMentionWithValidSuffix_neverRegistersAccountOrLinksDanglingId() = runBlocking {
        val cases = listOf(
            "Rs.500 debited from A/c XX4321. HDFC Bank." to "+919876543210",
            "Rs.500 debited from A/c XX4321. Call HDFC customer care." to "+919876543210",
            "Rs.500 debited from A/c XX4321. Powered by HDFC gateway." to "+919876543210",
            "Rs.500 debited from A/c XX4321. Beneficiary bank: HDFC." to "+919876543210",
            "Rs.500 debited from A/c XX4321. Cashback offer on HDFC." to "+919876543210"
        )
        for ((idx, pair) in cases.withIndex()) {
            val eDao = FakeExpenseDao()
            val aDao = FakeKnownFinancialAccountDao()
            val aRepo = KnownFinancialAccountRepository(aDao)
            val sync = HistoricalSmsAccountRegistrySynchronizer(aRepo, eDao)
            val (body, sender) = pair
            val reader = InMemorySmsReader(records = listOf(SmsRecord(200L + idx, sender, body, baseTime + idx * 1000L)))
            val manager = HistoricalSmsImportManager(reader, eDao, TransactionPersistenceManager, sync)
            val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
            assertEquals("Valid tx must still scan for: $body", 1, scan.scannedItems.size)
            val identity = scan.scannedItems.single().accountIdentity
            assertNotEquals("Neutral/incidental mention must NOT be HIGH: $body", IdentityConfidence.HIGH, identity.confidence)
            manager.importTransactions(scan)
            assertEquals("Neutral/incidental bank mention must NEVER register an account for: $body", 0, aRepo.getCount())
            val saved = eDao.getAllExpensesList().single()
            assertEquals("Valid tx must remain preserved for: $body", 500.0, saved.amount, 0.001)
            assertNull("Expense must NOT link to unregistered/neutral bank account for: $body", saved.accountId)
            assertEquals("4321", saved.accountSuffix)
        }
    }

    @Test
    fun s28_neutralBankMentionDirectSynchronizerCall_rejected() = runBlocking {
        val neutral = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.MEDIUM,
            evidenceSource = "bank=BODY_EXPLICIT;suffix=BODY_ACCOUNT"
        )
        assertNull("BODY_EXPLICIT neutral mention must NOT register via synchronizer", synchronizer.synchronize(neutral, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED))
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun s29_neutralBankMentionEvenIfConfidenceSpoofedHigh_rejected() = runBlocking {
        val spoofed = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            evidenceSource = "bank=BODY_EXPLICIT;suffix=BODY_ACCOUNT"
        )
        assertNull("BODY_EXPLICIT must NEVER bypass eligibility even with HIGH confidence", synchronizer.synchronize(spoofed, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED))
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun s30_ifscAndUpiHandlesAndPromo_neverRegisterOwnedAccounts() = runBlocking {
        val bodies = listOf(
            "Rs.500.00 debited from your A/c XX4321 IFSC HDFC0001234 Ref 191919191001" to "+919876543210",
            "Rs.500.00 paid to merchant@okhdfcbank from A/c XX4321 Ref 191919191002" to "+919876543210",
            "Get Rs.500 cashback on HDFC cards today!" to "VM-PROMO"
        )
        for ((idx, pair) in bodies.withIndex()) {
            val eDao = FakeExpenseDao()
            val aDao = FakeKnownFinancialAccountDao()
            val aRepo = KnownFinancialAccountRepository(aDao)
            val sync = HistoricalSmsAccountRegistrySynchronizer(aRepo, eDao)
            val reader = InMemorySmsReader(records = listOf(SmsRecord(220L + idx, pair.second, pair.first, baseTime)))
            val manager = HistoricalSmsImportManager(reader, eDao, TransactionPersistenceManager, sync)
            val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
            manager.importTransactions(scan)
            assertEquals("Must NOT register account for: ${pair.first}", 0, aRepo.getCount())
        }
    }

    // =========================================================================
    // C. Wallet Sentence & Clause Splitting (Numeric Ending Sentences & Formatting)
    // =========================================================================

    @Test
    fun s31_walletNumericEndingSentences_neverMisclassifiedAsWallet() {
        val falsePositives = listOf(
            "You paid via UPI Rs.500. PhonePe Wallet balance: Rs.100." to "VM-PHONEPE",
            "Paid Rs.250.00. Your PhonePe Wallet balance is Rs.120." to "VM-PHONEPE",
            "Payment successful for INR 700. Paytm Wallet balance: 90." to "VK-PAYTM",
            "Rs.500 debited from SBI account. PhonePe Wallet available." to "AD-SBIINB",
            "UPI payment completed. Your wallet balance is Rs.100." to "VM-PHONEPE",
            "Paid Rs.500 via UPI, PhonePe Wallet balance: Rs.100" to "VM-PHONEPE",
            "Paid Rs.1,250.75 via UPI; Paytm Wallet balance: Rs.90.50." to "VK-PAYTM",
            "Paid Rs.500.\nPhonePe Wallet balance: Rs.100." to "VM-PHONEPE"
        )
        // Trap: pre-register PhonePe & Paytm wallets as USER_CONFIRMED
        accountRepo.upsert(WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED))
        accountRepo.upsert(WalletProviderRegistry.createWalletAccount("paytm", source = AccountSource.USER_CONFIRMED))

        for ((body, sender) in falsePositives) {
            val detected = WalletProviderRegistry.findConfirmedWalletTransaction(body, sender)
            assertNull("Wallet false positive for: $body (detected=${detected?.id})", detected)
        }
    }

    @Test
    fun s32_walletGenuineTransactions_preservedWithDecimalsAndIndianFormatting() {
        val positives = listOf(
            Triple("Rs.500 debited from your PhonePe Wallet.", "VM-PHONEPE", "phonepe"),
            Triple("Rs.250.50 credited to Paytm Wallet.", "VK-PAYTM", "paytm"),
            Triple("Rs.100 added to your PhonePe Wallet successfully.", "VM-PHONEPE", "phonepe"),
            Triple("Rs.500 debited from PhonePe Wallet. Available balance Rs.80.", "VM-PHONEPE", "phonepe"),
            Triple("Your wallet has been credited with Rs.1,250.75.", "VM-PHONEPE", "phonepe"),
            Triple("Rs.1,00,000.00 credited to Paytm Wallet. Available balance Rs.1,00,090.50.", "VK-PAYTM", "paytm"),
            Triple("Refund of Rs.349.00 credited to your PhonePe Wallet.", "VM-PHONEPE", "phonepe"),
            Triple("Rs.500 debited from PhonePe Wallet, available balance Rs.80", "VM-PHONEPE", "phonepe")
        )
        for ((body, sender, expected) in positives) {
            val detected = WalletProviderRegistry.findConfirmedWalletTransaction(body, sender)
            assertEquals("Legitimate wallet transaction missed for: $body", expected, detected?.id)
        }
    }

    @Test
    fun s33_walletFailedAndDeclined_rejected() {
        val failed = listOf(
            "Rs.500.00 payment from your PhonePe Wallet failed.",
            "Your Paytm Wallet transaction of Rs.250.50 was declined.",
            "Rs.100.00 debit from PhonePe Wallet cancelled."
        )
        for (body in failed) {
            assertNull("Failed/declined wallet tx must be rejected: $body", WalletProviderRegistry.findConfirmedWalletTransaction(body, "VM-PHONEPE"))
        }
    }

    @Test
    fun s34_existingUserConfirmedWallet_matchesGenuineWalletTxAndStaysConfirmed() = runBlocking {
        val wallet = WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED)
        accountRepo.upsert(wallet)
        val body = "Rs.250.00 debited from your PhonePe Wallet at Coffee Ref 232323232001"
        val captured = CapturedNotificationInfo("VM-PHONEPE", "live_wallet_1", baseTime, "VM-PHONEPE", body, category = "sms")
        val res = TransactionPersistenceManager.processCapturedNotification(captured, expenseDao, matcher)
        assertTrue(res is ExpensePersistenceResult.Inserted)
        val saved = (res as ExpensePersistenceResult.Inserted).expense
        assertEquals("phonepe_wallet", saved.accountId)
        assertEquals(AccountSource.USER_CONFIRMED, accountRepo.getById("phonepe_wallet")!!.source)
    }

    @Test
    fun s35_unconfirmedWallet_doesNotRegisterOwnedAccountAndPreservesExpense() = runBlocking {
        val body = "Rs.180.00 debited from your PhonePe Wallet at Store Ref 242424242001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(240L, "VM-PHONEPE", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals(180.0, saved.amount, 0.001)
        assertNull(saved.accountId)
    }

    @Test
    fun s36_paymentAppWithoutStoredValueEvidence_neverLinksToRegisteredWallet() = runBlocking {
        accountRepo.upsert(WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED))
        val body = "You paid Rs.500.00 via UPI Rs.500. PhonePe Wallet balance: Rs.100."
        val captured = CapturedNotificationInfo("VM-PHONEPE", "live_upi_nowallet", baseTime, "VM-PHONEPE", body, category = "sms")
        val res = TransactionPersistenceManager.processCapturedNotification(captured, expenseDao, matcher)
        if (res is ExpensePersistenceResult.Inserted) {
            assertNull("UPI payment must NOT link to PhonePe Wallet", res.expense.accountId)
        }
    }

    // =========================================================================
    // D. Transaction Types & Negative Controls
    // =========================================================================

    @Test
    fun s37_failedCardPayment_registersNoAccount() = runBlocking {
        val body = "Transaction of Rs.2500.00 on your HDFC credit card XX9020 failed due to insufficient funds."
        val reader = InMemorySmsReader(records = listOf(SmsRecord(250L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun s38_genuineBankCredit_registersEligibleAccount() = runBlocking {
        val body = "Rs.15000.00 credited to your SBI A/c XX5678 on 01-Jan-27 NEFT Ref 262626262001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(260L, "AD-SBIINB", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(1, accountRepo.getCount())
        assertNotNull(accountRepo.getById("sbi_bank_account_5678"))
        assertEquals("Credit", expenseDao.getAllExpensesList().single().type)
        assertEquals("sbi_bank_account_5678", expenseDao.getAllExpensesList().single().accountId)
    }

    @Test
    fun s39_genuineBankDebit_registersEligibleAccount() = runBlocking {
        val body = "Rs.1250.50 debited from your HDFC A/c XX4321 at Grocery Ref 272727272001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(270L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(1, accountRepo.getCount())
        assertNotNull(accountRepo.getById("hdfc_bank_account_4321"))
        assertEquals("Debit", expenseDao.getAllExpensesList().single().type)
        assertEquals("hdfc_bank_account_4321", expenseDao.getAllExpensesList().single().accountId)
    }

    @Test
    fun s40_creditCardRepayment_registersOnlyFundingBankAccountNotDestinationCard() = runBlocking {
        val body = "Rs.5000.00 debited from your SBI A/c XX4321 towards your HDFC credit card XX9999 payment"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(280L, "AD-SBIINB", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(1, accountRepo.getCount())
        assertNotNull(accountRepo.getById("sbi_bank_account_4321"))
        assertNull("Destination card issuer must not be auto-registered from repayment SMS", accountRepo.getById("hdfc_card_9999"))
    }

    @Test
    fun s41_standalonePendingRefund_preservesTxWithoutAutoRegisteringAccount() = runBlocking {
        val body = "Refund of Rs.799.00 credited to your HDFC A/c XX4321 from Merchant Ref 292929292001"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(290L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        // Unlinked standalone refund is persisted as isPending=true; must NOT auto-register a new account yet.
        assertEquals(0, accountRepo.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertTrue(saved.isPending)
        assertNull(saved.accountId)
        assertEquals("4321", saved.accountSuffix)
    }

    @Test
    fun s41b_genuineRefundWithOriginalPurchase_registersEligibleOwnerAccount() = runBlocking {
        val purchase = SmsRecord(291L, "AD-HDFCBK", "Rs.799.00 debited from your HDFC A/c XX4321 at Merchant Ref 292929292002", baseTime)
        val refund = SmsRecord(292L, "AD-HDFCBK", "Refund of Rs.799.00 credited to your HDFC A/c XX4321 from Merchant Ref 292929292002", baseTime + 60_000L)
        val reader = InMemorySmsReader(records = listOf(purchase, refund))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(1, accountRepo.getCount())
        assertNotNull(accountRepo.getById("hdfc_bank_account_4321"))
        val expenses = expenseDao.getAllExpensesList()
        assertEquals(2, expenses.size)
        assertTrue(expenses.all { it.accountId == "hdfc_bank_account_4321" })
    }

    @Test
    fun s42_genericBalanceInquiry_registersNoAccount() = runBlocking {
        val body = "Your available balance in HDFC A/c XX4321 is Rs.12,345.67."
        val reader = InMemorySmsReader(records = listOf(SmsRecord(300L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(0, accountRepo.getCount())
    }

    @Test
    fun s43_userConfirmedAccount_neverOverwrittenOrDowngradedByInferredMetadata() = runBlocking {
        val confirmed = KnownFinancialAccount.create(
            institutionId = "hdfc",
            institutionName = "HDFC Bank Primary",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        accountRepo.upsert(confirmed)
        // Attempt inferred upsert with weaker confidence and different display name
        accountRepo.upsert(
            KnownFinancialAccount.create(
                institutionId = "hdfc",
                institutionName = "HDFC Bank",
                accountSuffix = "4321",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.MEDIUM,
                source = AccountSource.HISTORICAL_SMS
            )
        )
        val persisted = accountRepo.getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.USER_CONFIRMED, persisted.source)
        assertEquals(IdentityConfidence.HIGH, persisted.confidence)
        assertEquals("USER_CONFIRMED display name must not be overwritten by inferred SMS", "HDFC Bank Primary", persisted.institutionName)
    }

    // =========================================================================
    // E. Centralized AccountRegistrationPolicy — 5 Independent Decisions
    // =========================================================================

    @Test
    fun s44_policySeparatesFiveDecisionsForPreviewOnly() {
        val strong = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
            suffixEvidence = SuffixEvidenceKind.BODY_ACCOUNT
        )
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(strong, AccountRegistrationLifecycleOutcome.PREVIEW_ONLY, emptyList())
        assertEquals(false, eval.isValidTransaction)
        assertEquals(OwnershipEvidenceLevel.STRONG_OWNER, eval.ownershipLevel)
        assertEquals(ExistingAccountMatchDecision.None, eval.existingAccountMatch)
        assertEquals(RegistrationDecision.DENY, eval.registrationDecision)
        assertTrue(eval.reasons.contains(AccountRegistrationReason.PREVIEW_OR_SCAN_ONLY))
        assertEquals(false, eval.requiresUserReview)
        assertNull(eval.candidateAccountId)
    }

    @Test
    fun s45_policySeparatesFiveDecisionsForValidTxWithWeakEvidence() {
        val weak = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.MEDIUM,
            bankEvidence = BankEvidenceKind.BODY_EXPLICIT,
            suffixEvidence = SuffixEvidenceKind.BODY_ACCOUNT
        )
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(weak, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED, emptyList())
        assertEquals(true, eval.isValidTransaction)
        assertEquals(OwnershipEvidenceLevel.WEAK_OR_NEUTRAL, eval.ownershipLevel)
        assertEquals(RegistrationDecision.DENY, eval.registrationDecision)
        assertTrue(eval.reasons.contains(AccountRegistrationReason.UNRELIABLE_INSTITUTION_EVIDENCE))
        assertEquals(true, eval.requiresUserReview)
        assertNull(eval.candidateAccountId)
    }

    @Test
    fun s46_policyAllowsMatchingExistingConfirmedAccountDuringReviewPending() {
        val existing = KnownFinancialAccount.create("sbi", "SBI", "7788", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val strong = FinancialAccountIdentity(
            institutionId = "sbi",
            institutionName = "SBI",
            accountSuffix = "7788",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
            suffixEvidence = SuffixEvidenceKind.BODY_ACCOUNT
        )
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(strong, AccountRegistrationLifecycleOutcome.REVIEW_PENDING, listOf(existing))
        assertEquals(true, eval.isValidTransaction)
        assertEquals(OwnershipEvidenceLevel.STRONG_OWNER, eval.ownershipLevel)
        assertTrue(eval.existingAccountMatch is ExistingAccountMatchDecision.Matched)
        assertEquals(RegistrationDecision.MATCH_EXISTING_ONLY, eval.registrationDecision)
        assertTrue(eval.reasons.contains(AccountRegistrationReason.TRANSACTION_PENDING_REVIEW))
        assertEquals(true, eval.requiresUserReview)
        assertEquals("sbi_bank_account_7788", eval.candidateAccountId)
    }

    @Test
    fun s47_policyProtectsExistingUserConfirmedOnConfirmedInsert() {
        val existing = KnownFinancialAccount.create("hdfc", "HDFC Primary", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val strong = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
            suffixEvidence = SuffixEvidenceKind.BODY_ACCOUNT
        )
        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(strong, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED, listOf(existing))
        assertEquals(true, eval.isValidTransaction)
        assertEquals(RegistrationDecision.MATCH_EXISTING_ONLY, eval.registrationDecision)
        assertTrue(eval.reasons.contains(AccountRegistrationReason.EXISTING_USER_CONFIRMED_PROTECTED))
        assertEquals(false, eval.mayMutateExisting)
        assertEquals(false, eval.mayAutoRegister)
    }

    @Test
    fun s48_policyDeniesConflictAmbiguityAndUnconfirmedWalletWithTypedReasons() {
        val conflict = FinancialAccountIdentity(
            institutionId = null,
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.LOW,
            bankEvidence = BankEvidenceKind.CONFLICT_BODY_SENDER,
            hasInstitutionConflict = true
        )
        val e1 = AccountRegistrationPolicy.evaluateWithSnapshot(conflict, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED, emptyList())
        assertEquals(OwnershipEvidenceLevel.CONFLICTING_INSTITUTION, e1.ownershipLevel)
        assertEquals(RegistrationDecision.DENY, e1.registrationDecision)
        assertTrue(e1.reasons.contains(AccountRegistrationReason.INSTITUTION_CONFLICT))

        val ambig = FinancialAccountIdentity(
            institutionId = "sbi",
            institutionName = "SBI",
            accountSuffix = null,
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.LOW,
            bankEvidence = BankEvidenceKind.SENDER_HEADER,
            suffixEvidence = SuffixEvidenceKind.SUFFIX_AMBIGUOUS,
            hasSuffixAmbiguity = true
        )
        val e2 = AccountRegistrationPolicy.evaluateWithSnapshot(ambig, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED, emptyList())
        assertEquals(OwnershipEvidenceLevel.AMBIGUOUS_SUFFIX, e2.ownershipLevel)
        assertEquals(RegistrationDecision.DENY, e2.registrationDecision)
        assertTrue(e2.reasons.contains(AccountRegistrationReason.SUFFIX_AMBIGUOUS))

        val wallet = FinancialAccountIdentity(
            institutionId = "phonepe",
            institutionName = "PhonePe Wallet",
            instrumentType = InstrumentType.WALLET,
            confidence = IdentityConfidence.MEDIUM,
            bankEvidence = BankEvidenceKind.WALLET_BODY_INFERRED,
            isSmsInferredWallet = true
        )
        val e3 = AccountRegistrationPolicy.evaluateWithSnapshot(wallet, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED, emptyList())
        assertEquals(OwnershipEvidenceLevel.WEAK_OR_NEUTRAL, e3.ownershipLevel)
        assertEquals(RegistrationDecision.DENY, e3.registrationDecision)
        assertTrue(e3.reasons.contains(AccountRegistrationReason.UNCONFIRMED_WALLET))
    }
}
