package com.subhashrelangi.arctrackr

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.SmsReadResult
import com.subhashrelangi.arctrackr.engine.ingestion.SmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated Android runtime verification for Phase 1.10.1 (AID-001 through AID-004).
 * Uses exclusively in-memory Room v13 and synthetic SMS/notification payloads.
 */
@RunWith(AndroidJUnit4::class)
class Phase1101AccountOwnershipDeviceTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = KnownFinancialAccountRepository(db.knownFinancialAccountDao())
        matcher = KnownFinancialAccountMatcher(repository)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(repository, db.expenseDao())
        TransactionPersistenceManager.matcher = matcher
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.matcher = null
        db.close()
    }

    private class SyntheticSmsReader(private val records: List<SmsRecord>) : SmsReader {
        override fun readSms(
            startTimeMillis: Long,
            endTimeMillis: Long,
            onRecord: (SmsRecord) -> Boolean
        ): SmsReadResult {
            val filtered = records.filter { it.dateMillis in startTimeMillis..endTimeMillis }
            var count = 0
            for (r in filtered) {
                count++
                if (!onRecord(r)) return SmsReadResult.Success(count)
            }
            return SmsReadResult.Success(count)
        }
    }

    @Test
    fun historicalImport_beneficiaryBankMention_registersOnlyOwnerAccount() = runBlocking {
        val now = 1766500000000L
        val reader = SyntheticSmsReader(
            listOf(
                SmsRecord(
                    id = 101L,
                    address = "AD-IPPB",
                    body = "Rs.500.00 debited from your A/c XX4321 and transferred to HDFC Bank A/c XX9876. Ref 123456789012",
                    dateMillis = now
                ),
                SmsRecord(
                    id = 102L,
                    address = "VK-SBIINB-T",
                    body = "Rs.1200.00 credited to your A/c XX1122 from HDFC Bank A/c XX5566. Ref 998877665544",
                    dateMillis = now + 10_000L
                )
            )
        )
        val manager = HistoricalSmsImportManager(
            smsReader = reader,
            dao = db.expenseDao(),
            persistenceManager = TransactionPersistenceManager,
            synchronizer = synchronizer
        )

        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(2, scan.scannedItems.size)
        manager.importTransactions(scan)

        val accounts = repository.getAll()
        assertEquals("Expected only 2 owner accounts, got ${accounts.map { it.id }}", 2, accounts.size)
        assertNotNull(repository.getById("ippb_bank_account_4321"))
        assertNotNull(repository.getById("sbi_bank_account_1122"))
        assertNull("Beneficiary HDFC must NEVER be registered", repository.getById("hdfc_bank_account_9876"))
        assertNull("Remitter HDFC must NEVER be registered", repository.getById("hdfc_bank_account_5566"))
    }

    @Test
    fun historicalImport_walletMention_doesNotAutoRegisterWallet() = runBlocking {
        val now = 1766500100000L
        val reader = SyntheticSmsReader(
            listOf(
                SmsRecord(
                    id = 201L,
                    address = "VM-PHONEPE",
                    body = "Paid Rs.150.00 to Cafe using PhonePe Wallet. Ref 445566778899",
                    dateMillis = now
                )
            )
        )
        val manager = HistoricalSmsImportManager(
            smsReader = reader,
            dao = db.expenseDao(),
            persistenceManager = TransactionPersistenceManager,
            synchronizer = synchronizer
        )

        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(1, scan.scannedItems.size)
        assertEquals(InstrumentType.WALLET, scan.scannedItems[0].accountIdentity.instrumentType)
        assertEquals(IdentityConfidence.MEDIUM, scan.scannedItems[0].accountIdentity.confidence)

        manager.importTransactions(scan)
        assertEquals("Wallet must NOT auto-register without user confirmation", 0, repository.getCount())
        assertEquals("Transaction itself must still persist", 1, db.expenseDao().getCount())
    }

    @Test
    fun liveNotification_beneficiaryBank_linksToCorrectOwnerAccount() = runBlocking {
        repository.upsert(
            KnownFinancialAccount.create(
                institutionId = "ippb",
                institutionName = "IPPB",
                accountSuffix = "4321",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.USER_CONFIRMED
            )
        )

        val captured = CapturedNotificationInfo(
            packageName = "AD-IPPB",
            notificationKey = "p1101_live_1",
            postTime = 1766500200000L,
            title = "AD-IPPB",
            text = "Rs.250.00 debited from A/c XX4321 transferred to HDFC Bank A/c XX9999. Ref 112233445566",
            category = "sms"
        )
        val results = TransactionPersistenceManager.processCapturedNotificationAll(captured, db.expenseDao())
        assertEquals(1, results.size)
        val inserted = results[0] as ExpensePersistenceResult.Inserted
        assertEquals("ippb_bank_account_4321", inserted.accountEnrichment?.accountId)
        assertEquals(1, repository.getCount())
    }

    @Test
    fun contradictoryEvidence_doesNotRegisterOrMislink() = runBlocking {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT))

        val conflictCand = StructuredTransactionCandidate(
            sourceNotificationKey = "p1101_conflict_1",
            packageName = "AD-HDFCBK",
            postTime = 1766500300000L,
            amount = 500.0,
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            rawContent = "Rs.500.00 debited from your IPPB A/c XX4321 at Store"
        )
        val match = matcher.match(conflictCand)
        assertTrue("Expected non-Matched on conflict, got $match", match !is KnownFinancialAccountMatchResult.Matched)
    }

    @Test
    fun userConfirmedWallet_remainsIntactAcrossSync() = runBlocking {
        val wallet = WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED)
        repository.upsert(wallet)

        val identity = AccountIdentityExtractor.extractIdentity(
            candidate = com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate(
                candidate = StructuredTransactionCandidate(
                    sourceNotificationKey = "p1101_w_1",
                    packageName = "VM-PHONEPE",
                    postTime = 1766500400000L,
                    amount = 200.0,
                    direction = TransactionDirection.DEBIT,
                    rawContent = "Paid Rs 200 using PhonePe Wallet at Store"
                ),
                validationState = com.subhashrelangi.arctrackr.engine.pipeline.ValidationState.ACCEPTABLE,
                evidenceLevel = com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel.STRONG,
                isStructurallyValid = true,
                rejectionReasons = emptyList()
            ),
            rawBody = "Paid Rs 200 using PhonePe Wallet at Store",
            sender = "VM-PHONEPE"
        )
        synchronizer.synchronize(identity, com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        val persisted = repository.getById("phonepe_wallet")!!
        assertEquals(AccountSource.USER_CONFIRMED, persisted.source)
        assertEquals(IdentityConfidence.HIGH, persisted.confidence)
    }
}
