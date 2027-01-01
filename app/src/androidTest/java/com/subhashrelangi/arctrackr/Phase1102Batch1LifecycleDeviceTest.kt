package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.ScannedTransactionItem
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
import com.subhashrelangi.arctrackr.engine.pipeline.DedupDecision
import com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel
import com.subhashrelangi.arctrackr.engine.pipeline.MatchStrategy
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionSourceEvent
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionSourceType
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 1.10.2 Batch 1 — Real Room v13 instrumentation tests verifying account registration
 * lifecycle, atomicity, ReviewPending safety, neutral evidence rejection, wallet sentence
 * splitting, USER_CONFIRMED protection, and concurrent ingestion consistency on Pixel_9 emulator.
 *
 * Uses strictly synthetic in-memory Room v13 database and synthetic SMS/notification payloads.
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch1LifecycleDeviceTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var scope: CoroutineScope

    private val baseTime = 1767200000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = AppDatabase.createInMemoryDatabase(context)
        accountRepo = KnownFinancialAccountRepository(database.knownFinancialAccountDao())
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, database.expenseDao())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        TransactionPersistenceManager.ensureInitialized(database)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        database.close()
    }

    @Test
    fun d01_scanPreviewAndCancel_zeroRoomMutations() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(1L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 111122223333", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(0, database.knownFinancialAccountDao().getCount())
        assertEquals(0, database.expenseDao().getCount())

        val cancelled = manager.importTransactions(scan) { false }
        assertEquals(SmsImportResult.Cancelled, cancelled)
        assertEquals(0, database.knownFinancialAccountDao().getCount())
        assertEquals(0, database.expenseDao().getCount())
    }

    @Test
    fun d02_confirmedImportAtomicallyRegistersAndLinksAccountInRoomV13() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(2L, "AD-IPPB", "Rs.750.00 debited from your IPPB A/c XX2468 at Mart Ref 222233334444", baseTime)
            )
        )
        val engine = HistoricalImportEngine(
            expenseDao = database.expenseDao(),
            importDao = database.historicalImportDao(),
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            synchronizer = synchronizer,
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(database) },
            scope = scope
        )
        val manager = HistoricalSmsImportManager(reader, database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)

        val account = database.knownFinancialAccountDao().getById("ippb_bank_account_2468")
        assertNotNull(account)
        val saved = database.expenseDao().getAllExpensesList().single()
        assertEquals("ippb_bank_account_2468", saved.accountId)
        assertEquals("2468", saved.accountSuffix)
    }

    @Test
    fun d03_reviewPendingNeverRegistersAccountOrPersistsDanglingIdInRoom() = runBlocking {
        val body = "Rs.900.00 transaction alert for your SBI A/c XX7788 Ref 333344445555"
        val candidate = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_d03",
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
        val item = ScannedTransactionItem(
            candidate = validated,
            sourceEvent = TransactionSourceEvent(TransactionSourceType.SMS_HISTORY, "sms_d03", "AD-SBIINB", body, baseTime),
            plannedDecision = DedupDecision.NEEDS_REVIEW,
            matchStrategy = MatchStrategy.NONE,
            reason = "Direction unknown",
            accountIdentity = identity
        )
        val scan = SmsScanResult.Success(0L, Long.MAX_VALUE, 1, 1, 0, 0, 1, 0, 0, 0, 1, 0, 0.0, 0.0, listOf(item))
        val engine = HistoricalImportEngine(
            expenseDao = database.expenseDao(),
            importDao = database.historicalImportDao(),
            smsReader = InMemorySmsReader(),
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            synchronizer = synchronizer,
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(database) },
            scope = scope
        )
        val started = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(1, started.snapshot.pendingReviewCount)
        assertEquals("ReviewPending must NOT create account in Room", 0, database.knownFinancialAccountDao().getCount())
        val saved = database.expenseDao().getAllExpensesList().single()
        assertTrue(saved.isPending)
        assertNull("ReviewPending must NOT hold dangling accountId", saved.accountId)
    }

    @Test
    fun d04_neutralMentionPreservesValidTxWithoutRegisteringAccount() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(4L, "+919876543210", "Rs.500 debited from A/c XX4321. HDFC Bank.", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        assertEquals(0, database.knownFinancialAccountDao().getCount())
        val saved = database.expenseDao().getAllExpensesList().single()
        assertEquals(500.0, saved.amount, 0.001)
        assertNull(saved.accountId)
        assertEquals("4321", saved.accountSuffix)
    }

    @Test
    fun d05_walletNumericSentenceDoesNotLinkToConfirmedWallet() = runBlocking {
        accountRepo.upsert(WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED))
        val body = "You paid Rs.500.00 via UPI Rs.500. PhonePe Wallet balance: Rs.100."
        val captured = CapturedNotificationInfo("VM-PHONEPE", "live_d05", baseTime, "VM-PHONEPE", body, category = "sms")
        val res = TransactionPersistenceManager.processCapturedNotification(captured, database.expenseDao(), matcher)
        if (res is ExpensePersistenceResult.Inserted) {
            assertNull("UPI payment must NOT link to PhonePe Wallet", res.expense.accountId)
        }
        assertEquals(1, database.knownFinancialAccountDao().getCount())
    }

    @Test
    fun d06_userConfirmedAccountProtectedAgainstInferredDowngrade() = runBlocking {
        val confirmed = KnownFinancialAccount.create(
            institutionId = "hdfc",
            institutionName = "My Primary HDFC",
            accountSuffix = "4321",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        accountRepo.upsert(confirmed)
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(6L, "AD-HDFCBK", "Rs.250.00 debited from your HDFC A/c XX4321 at Store Ref 666677778888", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        val persisted = database.knownFinancialAccountDao().getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.USER_CONFIRMED, persisted.source)
        assertEquals(IdentityConfidence.HIGH, persisted.confidence)
        assertEquals("My Primary HDFC", persisted.institutionName)
        assertEquals("hdfc_bank_account_4321", database.expenseDao().getAllExpensesList().single().accountId)
    }

    @Test
    fun d07_concurrentSmsAndNotificationIngestionConsistentInRoom() = runBlocking {
        val body = "Rs.650.00 debited from your HDFC A/c XX4321 at Store Ref 777788889999"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(7L, "AD-HDFCBK", body, baseTime)))
        val manager = HistoricalSmsImportManager(reader, database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val live = CapturedNotificationInfo("com.google.android.apps.messaging", "live_d07", baseTime + 500L, "AD-HDFCBK", body, category = "sms")

        listOf(
            async(Dispatchers.IO) { manager.importTransactions(scan) },
            async(Dispatchers.IO) { TransactionPersistenceManager.processCapturedNotification(live, database.expenseDao(), matcher) },
            async(Dispatchers.IO) { manager.importTransactions(scan) }
        ).awaitAll()

        assertEquals(1, database.expenseDao().getCount())
        assertEquals("Exact 1 eligible account must be registered (RCS-004)", 1, database.knownFinancialAccountDao().getCount())
        val saved = database.expenseDao().getAllExpensesList().single()
        assertEquals("hdfc_bank_account_4321", saved.accountId)
        assertEquals("4321", saved.accountSuffix)
        val acct = database.knownFinancialAccountDao().getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.HISTORICAL_SMS, acct.source)
        assertEquals(IdentityConfidence.HIGH, acct.confidence)
    }

    @Test
    fun d08_duplicateAfterDeleteDoesNotResurrectAccountInRoom() = runBlocking {
        val reader = InMemorySmsReader(
            records = listOf(
                SmsRecord(8L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 888899990000", baseTime)
            )
        )
        val manager = HistoricalSmsImportManager(reader, database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals(1, database.knownFinancialAccountDao().getCount())

        val recon = AccountReconciliationManager(database.expenseDao(), accountRepo, database)
        assertTrue(recon.deleteAccount("hdfc_bank_account_4321").isSuccess)
        assertEquals(0, database.knownFinancialAccountDao().getCount())
        assertNull(database.expenseDao().getAllExpensesList().single().accountId)

        val res2 = manager.importTransactions(scan) as SmsImportResult.Success
        assertEquals(1, res2.duplicatesSkippedCount)
        assertEquals("DUPLICATE outcome must NOT resurrect deleted account", 0, database.knownFinancialAccountDao().getCount())
    }
}
