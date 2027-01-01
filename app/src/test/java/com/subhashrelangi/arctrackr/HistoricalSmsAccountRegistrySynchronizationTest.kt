package com.subhashrelangi.arctrackr
import com.subhashrelangi.arctrackr.engine.ingestion.*

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.*
import com.subhashrelangi.arctrackr.service.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Milestone 3: Historical SMS -> Known Financial Account Synchronization Unit Tests.
 */
class HistoricalSmsAccountRegistrySynchronizationTest {

    private lateinit var fakeDao: FakeKnownFinancialAccountDao
    private lateinit var repository: KnownFinancialAccountRepository
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer

    @Before
    fun setUp() {
        fakeDao = FakeKnownFinancialAccountDao()
        repository = KnownFinancialAccountRepository(fakeDao)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(repository)
    }

    // ==================================================
    // TEST 1 — Known HDFC account creates registry record
    // ==================================================
    @Test
    fun test01_knownHdfcAccountCreatesRegistryRecord() = runBlocking {
        // Phase 1.10.2 Batch 1: updated from weak BODY_EXPLICIT to strong owner evidence (BODY_AND_SENDER);
        // BODY_EXPLICIT rejection is verified in Phase1102Batch1LifecycleTest.s28/s29.
        val identity = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            evidenceSource = "bank=BODY_AND_SENDER;suffix=BODY_ACCOUNT",
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
            suffixEvidence = SuffixEvidenceKind.BODY_ACCOUNT
        )

        val result = synchronizer.synchronize(identity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertNotNull(result)
        assertEquals("hdfc_bank_account_9020", result?.id)
        assertEquals("hdfc", result?.institutionId)
        assertEquals("HDFC Bank", result?.institutionName)
        assertEquals("9020", result?.accountSuffix)
        assertEquals(InstrumentType.BANK_ACCOUNT, result?.instrumentType)
        assertEquals(IdentityConfidence.HIGH, result?.confidence)
        assertEquals(AccountSource.HISTORICAL_SMS, result?.source)

        val inDb = repository.getById("hdfc_bank_account_9020")
        assertNotNull(inDb)
    }

    // ==================================================
    // TEST 2 — Same account from multiple SMS messages
    // ==================================================
    @Test
    fun test02_sameAccountFromMultipleSmsMessages_resultsInOneRecord() = runBlocking {
        val identity1 = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.MEDIUM,
            bankEvidence = BankEvidenceKind.BODY_OWNER_CLAUSE
        )
        val identity2 = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        val identity3 = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.MEDIUM,
            bankEvidence = BankEvidenceKind.BODY_OWNER_CLAUSE
        )

        synchronizer.synchronize(identity1, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        synchronizer.synchronize(identity2, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        synchronizer.synchronize(identity3, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertEquals(1, repository.getCount())
        val saved = repository.getById("hdfc_bank_account_9020")
        assertNotNull(saved)
        assertEquals(IdentityConfidence.HIGH, saved?.confidence)
    }

    // ==================================================
    // TEST 3 — Same suffix different banks
    // ==================================================
    @Test
    fun test03_sameSuffixDifferentBanks_remainSeparate() = runBlocking {
        val hdfc = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        val apgb = FinancialAccountIdentity(
            institutionId = "apgb",
            institutionName = "APG Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )

        synchronizer.synchronize(hdfc, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        synchronizer.synchronize(apgb, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertEquals(2, repository.getCount())
        assertNotNull(repository.getById("hdfc_bank_account_9020"))
        assertNotNull(repository.getById("apgb_bank_account_9020"))
    }

    // ==================================================
    // TEST 4 — Same bank different accounts
    // ==================================================
    @Test
    fun test04_sameBankDifferentAccounts_remainSeparate() = runBlocking {
        val acc1 = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        val acc2 = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "4381",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )

        synchronizer.synchronize(acc1, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        synchronizer.synchronize(acc2, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertEquals(2, repository.getCount())
        assertNotNull(repository.getById("hdfc_bank_account_9020"))
        assertNotNull(repository.getById("hdfc_bank_account_4381"))
    }

    // ==================================================
    // TEST 5 — Card/account distinction
    // ==================================================
    @Test
    fun test05_cardAndAccountDoNotCollide() = runBlocking {
        val bankAccount = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        val card = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            cardSuffix = "9020",
            instrumentType = InstrumentType.CARD,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )

        synchronizer.synchronize(bankAccount, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        synchronizer.synchronize(card, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertEquals(2, repository.getCount())
        assertNotNull(repository.getById("hdfc_bank_account_9020"))
        assertNotNull(repository.getById("hdfc_card_9020"))
    }

    // ==================================================
    // TEST 6 — Unknown institution (Phase 1.10.2 Batch 1 policy)
    // ==================================================
    @Test
    fun test06_unknownInstitutionWithValidSuffixDoesNotAutoCreateAccount() = runBlocking {
        // Phase 1.10.2 Batch 1 Section 4: Automatic creation of bank accounts requires
        // reliable institution identification. Unknown-bank identities must be denied auto-registration.
        val unknownAcc = FinancialAccountIdentity(
            institutionId = null,
            institutionName = null,
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.LOW
        )

        val result = synchronizer.synchronize(unknownAcc, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertNull("Unknown institution must NOT auto-register an owned account", result)
        assertEquals(0, repository.getCount())
    }

    // ==================================================
    // TEST 7 — No suffix
    // ==================================================
    @Test
    fun test07_identityWithoutSuffixDoesNotCreateRegistryRecord() = runBlocking {
        val noSuffixIdentity = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = null,
            cardSuffix = null,
            instrumentType = InstrumentType.BANK_ACCOUNT
        )

        val result = synchronizer.synchronize(noSuffixIdentity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertNull("Should not synchronize identity without account suffix", result)
        assertEquals(0, repository.getCount())
    }

    // ==================================================
    // TEST 8 — No financial transaction (promotional noise)
    // ==================================================
    @Test
    fun test08_promotionalNoiseSmsDoesNotReachSynchronization() = runBlocking {
        val fakeSmsReader = InMemorySmsReader(
            records = listOf(
                SmsRecord(
                    id = 1L,
                    address = "PROMO",
                    body = "Congratulations! Get ₹5,000 cashback! XXXXX9020",
                    dateMillis = 1711360000000L
                )
            )
        )
        val fakeExpenseDao = FakeExpenseDao()
        val manager = HistoricalSmsImportManager(
            smsReader = fakeSmsReader,
            dao = fakeExpenseDao,
            synchronizer = synchronizer
        )

        val scanResult = manager.scan(0L, System.currentTimeMillis())
        assertTrue(scanResult is SmsScanResult.Success)
        assertEquals(0, (scanResult as SmsScanResult.Success).scannedItems.size)

        manager.importTransactions(scanResult)
        assertEquals(0, repository.getCount())
    }

    // ==================================================
    // TEST 9 — Unknown -> HDFC reconciliation
    // ==================================================
    @Test
    fun test09_unknownToHdfcReconciliation() = runBlocking {
        // Step 1: Pre-existing legacy provisional unknown account in the registry
        repository.upsert(
            KnownFinancialAccount(
                id = "unknown_bank_account_9020",
                institutionId = null,
                institutionName = null,
                accountSuffix = "9020",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.LOW,
                source = AccountSource.HISTORICAL_SMS
            )
        )
        assertNotNull(repository.getById("unknown_bank_account_9020"))

        // Step 2: Definitive HDFC identity arrives
        val hdfcIdentity = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        synchronizer.synchronize(hdfcIdentity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        // Step 3: Phase 1.10.2 Batch 1.1 (RCS-001) — Matching suffix alone must NEVER delete
        // the pre-existing unknown account or silently bulk-reassign its historical transactions.
        assertEquals(2, repository.getCount())
        assertNotNull("hdfc_bank_account_9020 must exist", repository.getById("hdfc_bank_account_9020"))
        assertNotNull("unknown_bank_account_9020 must be preserved for user review", repository.getById("unknown_bank_account_9020"))
    }

    // ==================================================
    // TEST 10 — Unknown suffix ambiguity
    // ==================================================
    @Test
    fun test10_unknownSuffixAmbiguityPreservesBothRecords() = runBlocking {
        // Existing in registry: unknown_bank_account_9020
        repository.upsert(
            KnownFinancialAccount(
                id = "unknown_bank_account_9020",
                institutionId = null,
                institutionName = null,
                accountSuffix = "9020",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.LOW,
                source = AccountSource.HISTORICAL_SMS
            )
        )
        // Existing in registry: apgb_bank_account_9020
        repository.upsert(
            KnownFinancialAccount(
                id = "apgb_bank_account_9020",
                institutionId = "apgb",
                institutionName = "APG Bank",
                accountSuffix = "9020",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.HISTORICAL_SMS
            )
        )

        // Incoming: HDFC BANK_ACCOUNT 9020
        synchronizer.synchronize(
            FinancialAccountIdentity(
                institutionId = "hdfc",
                institutionName = "HDFC Bank",
                accountSuffix = "9020",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.HIGH,
                bankEvidence = BankEvidenceKind.BODY_AND_SENDER
            ),
            AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
        )

        // Suffix 9020 is ambiguous across APGB and HDFC: unknown record must NOT be arbitrarily deleted
        assertEquals(3, repository.getCount())
        assertNotNull(repository.getById("unknown_bank_account_9020"))
        assertNotNull(repository.getById("apgb_bank_account_9020"))
        assertNotNull(repository.getById("hdfc_bank_account_9020"))

        // Also verify batch synchronization preserves pre-existing unknown when both known exist in batch
        val freshRepo = KnownFinancialAccountRepository(FakeKnownFinancialAccountDao())
        freshRepo.upsert(
            KnownFinancialAccount(
                id = "unknown_bank_account_9020",
                institutionId = null,
                institutionName = null,
                accountSuffix = "9020",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.LOW,
                source = AccountSource.HISTORICAL_SMS
            )
        )
        val freshSynchronizer = HistoricalSmsAccountRegistrySynchronizer(freshRepo)
        freshSynchronizer.synchronizeAll(
            listOf(
                FinancialAccountIdentity(institutionId = null, accountSuffix = "9020"),
                FinancialAccountIdentity(institutionId = "apgb", institutionName = "APG Bank", accountSuffix = "9020", instrumentType = InstrumentType.BANK_ACCOUNT, confidence = IdentityConfidence.HIGH, bankEvidence = BankEvidenceKind.BODY_AND_SENDER),
                FinancialAccountIdentity(institutionId = "hdfc", institutionName = "HDFC Bank", accountSuffix = "9020", instrumentType = InstrumentType.BANK_ACCOUNT, confidence = IdentityConfidence.HIGH, bankEvidence = BankEvidenceKind.BODY_AND_SENDER)
            ),
            AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
        )
        assertEquals(3, freshRepo.getCount())
        assertNotNull(freshRepo.getById("unknown_bank_account_9020"))
        assertNotNull(freshRepo.getById("apgb_bank_account_9020"))
        assertNotNull(freshRepo.getById("hdfc_bank_account_9020"))
    }

    // ==================================================
    // TEST 11 — Existing known account upgrades metadata
    // ==================================================
    @Test
    fun test11_existingKnownAccountUpgradesMetadata() = runBlocking {
        // Pre-existing legacy MEDIUM account in registry
        repository.upsert(
            KnownFinancialAccount.create(
                institutionId = "hdfc",
                institutionName = "HDFC Bank",
                accountSuffix = "9020",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.MEDIUM,
                source = AccountSource.HISTORICAL_SMS
            )
        )

        val upgraded = FinancialAccountIdentity(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        synchronizer.synchronize(upgraded, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertEquals(1, repository.getCount())
        val saved = repository.getById("hdfc_bank_account_9020")
        assertEquals(IdentityConfidence.HIGH, saved?.confidence)
    }

    // ==================================================
    // TEST 12 — Historical source
    // ==================================================
    @Test
    fun test12_allSynchronizedAccountsHaveHistoricalSmsSource() = runBlocking {
        val identity = FinancialAccountIdentity(
            institutionId = "sbi",
            institutionName = "State Bank of India",
            accountSuffix = "1065",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            bankEvidence = BankEvidenceKind.BODY_AND_SENDER
        )
        val result = synchronizer.synchronize(identity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)

        assertEquals(AccountSource.HISTORICAL_SMS, result?.source)
    }

    // ==================================================
    // TEST 13 — Selected account behavior
    // ==================================================
    @Test
    fun test13_selectedAccountImportSynchronizesOnlySelectedAccounts() = runBlocking {
        val fakeSmsReader = InMemorySmsReader(
            records = listOf(
                SmsRecord(
                    id = 1L,
                    address = "AD-HDFCBK",
                    body = "Rs.500 debited from A/c XX9020 to Ravi. UPI Ref: 1111",
                    dateMillis = 1711360000000L
                ),
                SmsRecord(
                    id = 2L,
                    address = "AD-HDFCBK",
                    body = "Rs.250 debited from A/c XX4381 to Store. UPI Ref: 2222",
                    dateMillis = 1711360000000L
                ),
                SmsRecord(
                    id = 3L,
                    address = "VK-APGBANK",
                    body = "Rs.100 credited to A/c XX1065 from Raju. UPI Ref: 3333",
                    dateMillis = 1711360000000L
                )
            )
        )
        val fakeExpenseDao = FakeExpenseDao()
        val manager = HistoricalSmsImportManager(
            smsReader = fakeSmsReader,
            dao = fakeExpenseDao,
            synchronizer = synchronizer
        )

        val scanResult = manager.scan(0L, System.currentTimeMillis()) as SmsScanResult.Success
        assertEquals(3, scanResult.accountGroups.size)

        // Select ONLY HDFC 9020
        val selectedGroupIds = setOf("hdfc_bank_account_9020")
        manager.importTransactions(scanResult, selectedGroupIds)

        // Only HDFC 9020 should exist in the registry
        assertEquals(1, repository.getCount())
        assertNotNull(repository.getById("hdfc_bank_account_9020"))
        assertNull(repository.getById("hdfc_bank_account_4381"))
        assertNull(repository.getById("apgb_bank_account_1065"))
    }

    // ==================================================
    // TEST 14 — Scan is non-destructive
    // ==================================================
    @Test
    fun test14_scanIsNonDestructiveAndRegistryChangesOccurOnlyOnImport() = runBlocking {
        val fakeSmsReader = InMemorySmsReader(
            records = listOf(
                SmsRecord(
                    id = 1L,
                    address = "AD-HDFCBK",
                    body = "Rs.500 debited from A/c XX9020 to Ravi. UPI Ref: 1111",
                    dateMillis = 1711360000000L
                )
            )
        )
        val fakeExpenseDao = FakeExpenseDao()
        val manager = HistoricalSmsImportManager(
            smsReader = fakeSmsReader,
            dao = fakeExpenseDao,
            synchronizer = synchronizer
        )

        // 1. Scan phase: ZERO registry writes
        val scanResult = manager.scan(0L, System.currentTimeMillis()) as SmsScanResult.Success
        assertEquals(0, repository.getCount())
        assertEquals(1, scanResult.accountGroups.size)

        // 2. Import phase: Selected accounts are synchronized
        manager.importTransactions(scanResult)
        assertEquals(1, repository.getCount())
        assertNotNull(repository.getById("hdfc_bank_account_9020"))
    }
}
