package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.BackupSerializer
import com.subhashrelangi.arctrackr.backup.BackupValidator
import com.subhashrelangi.arctrackr.backup.CURRENT_BACKUP_FORMAT_VERSION
import com.subhashrelangi.arctrackr.backup.RejectedAccountBackupDto
import com.subhashrelangi.arctrackr.backup.ValidationResult
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationPolicy
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.ExistingAccountMatchDecision
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.SuffixEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phase 1.10.2 Batch 2.1 — Rejection Consistency and Account Identity Integrity
 * JVM Regression Suite covering RCS-006 through RCS-010 (30 scenarios).
 */
class Phase1102Batch21IntegrityTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var recon: AccountReconciliationManager
    private lateinit var backfiller: AccountReconciliationBackfiller

    private val baseTime = 1767300000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        accountDao = FakeKnownFinancialAccountDao()
        rejectedDao = FakeRejectedFinancialAccountDao()
        expenseDao.linkedAccountDaoForConditionalChecks = accountDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        accountRepo = KnownFinancialAccountRepository(accountDao, rejectedDao)
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, expenseDao)
        recon = AccountReconciliationManager(expenseDao, accountRepo)
        backfiller = AccountReconciliationBackfiller(expenseDao, accountRepo, matcher)
    }

    private fun hdfc(suffix: String = "1234", source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = suffix,
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = source
        )

    private fun ippb(suffix: String = "1234", source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(
            institutionId = "ippb",
            institutionName = "IPPB",
            accountSuffix = suffix,
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = source
        )

    private fun interceptingExpenseDao(
        delegate: ExpenseDao,
        beforeConditionalLink: suspend (Int, String, String?) -> Unit
    ): ExpenseDao = object : ExpenseDao by delegate {
        override suspend fun linkAccountIfUnassignedAndEligible(
            id: Int,
            accountId: String,
            accountSuffix: String?,
            expectedPreviousSuffix: String?
        ): Int {
            beforeConditionalLink(id, accountId, accountSuffix)
            return delegate.linkAccountIfUnassignedAndEligible(id, accountId, accountSuffix, expectedPreviousSuffix)
        }
    }

    // =========================================================================
    // RCS-006 — Stale Account Suffix Overwrite During Backfill (5 scenarios)
    // =========================================================================

    @Test
    fun rcs006_01_staleSuffixChangedFrom1234To5678MustNotOverwrite() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 500.0,
                merchant = "Shop",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = "1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()
        val staleSnapshot = expenseDao.getExpenseById(txId)!!

        val racingDao = interceptingExpenseDao(expenseDao) { id, _, _ ->
            // Simulate intervening user/pipeline suffix correction while accountId remains NULL.
            expenseDao.updateAccountMetadata(id, null, "5678")
        }
        val racingBackfiller = AccountReconciliationBackfiller(racingDao, accountRepo, matcher)

        val outcome = racingBackfiller.backfillSingleExpense(staleSnapshot)
        val finalRow = expenseDao.getExpenseById(txId)!!

        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, outcome)
        assertNull("AccountId must stay NULL after stale suffix race", finalRow.accountId)
        assertEquals("Updated suffix 5678 must not be overwritten with stale 1234", "5678", finalRow.accountSuffix)
    }

    @Test
    fun rcs006_02_staleSuffixChangedFromNullTo5678MustNotOverwrite() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 300.0,
                merchant = "Cafe",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = null,
                rawText = "Rs.300 debited from your HDFC A/c XX1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()
        val staleSnapshot = expenseDao.getExpenseById(txId)!!

        val racingDao = interceptingExpenseDao(expenseDao) { id, _, _ ->
            expenseDao.updateAccountMetadata(id, null, "5678")
        }
        val racingBackfiller = AccountReconciliationBackfiller(racingDao, accountRepo, matcher)

        val outcome = racingBackfiller.backfillSingleExpense(staleSnapshot)
        val finalRow = expenseDao.getExpenseById(txId)!!

        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, outcome)
        assertNull(finalRow.accountId)
        assertEquals("5678", finalRow.accountSuffix)
    }

    @Test
    fun rcs006_03_staleSuffixClearedFrom1234ToNullMustNotLink() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 450.0,
                merchant = "Store",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = "1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()
        val staleSnapshot = expenseDao.getExpenseById(txId)!!

        val racingDao = interceptingExpenseDao(expenseDao) { id, _, _ ->
            expenseDao.updateAccountMetadata(id, null, null)
        }
        val racingBackfiller = AccountReconciliationBackfiller(racingDao, accountRepo, matcher)

        val outcome = racingBackfiller.backfillSingleExpense(staleSnapshot)
        val finalRow = expenseDao.getExpenseById(txId)!!

        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, outcome)
        assertNull(finalRow.accountId)
        assertNull(finalRow.accountSuffix)
    }

    @Test
    fun rcs006_04_legitimateNullSuffixEnrichmentStillLinks() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 250.0,
                merchant = "Metro",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = null,
                rawText = "Rs.250 debited from your HDFC A/c XX1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()
        val snapshot = expenseDao.getExpenseById(txId)!!

        val outcome = backfiller.backfillSingleExpense(snapshot)
        val finalRow = expenseDao.getExpenseById(txId)!!

        assertEquals(AccountReconciliationBackfiller.Outcome.RECONCILED, outcome)
        assertEquals(acct.id, finalRow.accountId)
        assertEquals("1234", finalRow.accountSuffix)
    }

    @Test
    fun rcs006_05_backfillMatchesCanonicalInstitutionAliasInNote() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(
                amount = 900.0,
                merchant = "Groceries",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = "1234",
                note = "Bank: HDFC"
            )
        ).toInt()
        val snapshot = expenseDao.getExpenseById(txId)!!

        val outcome = backfiller.backfillSingleExpense(snapshot)
        val finalRow = expenseDao.getExpenseById(txId)!!

        assertEquals(AccountReconciliationBackfiller.Outcome.RECONCILED, outcome)
        assertEquals(acct.id, finalRow.accountId)
    }

    // =========================================================================
    // RCS-007 — Backup Validator & Conflict Policy (5 scenarios)
    // =========================================================================

    @Test
    fun rcs007_01_backupValidatorRejectsContradictoryRejectionIdAndFields() {
        val mismatched = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "sbi_bank_account_9999",
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime
                )
            )
        )
        assertTrue(
            "Validator must reject contradictory rejection ID vs canonical fields",
            BackupValidator.validate(mismatched) is ValidationResult.Failure
        )
    }

    @Test
    fun rcs007_02_backupValidatorRejectsAliasDuplicateRejections() {
        val aliasDup = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "hdfc_bank_account_1234",
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime
                ),
                RejectedAccountBackupDto(
                    id = "hdfc_bank_bank_account_1234",
                    institutionId = "hdfc_bank",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime + 100
                )
            )
        )
        assertTrue(
            "Validator must reject alias-duplicate rejection records",
            BackupValidator.validate(aliasDup) is ValidationResult.Failure
        )
    }

    @Test
    fun rcs007_03_backupValidatorAcceptsCanonicalLegacyAliasIdMatchingNormalizedFields() {
        val valid = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "hdfc_bank_account_1234",
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime,
                    displayLabel = "HDFC Bank"
                )
            )
        )
        assertTrue(BackupValidator.validate(valid) is ValidationResult.Success)
    }

    @Test
    fun rcs007_04_backupSerializerPreservesRejectedAccountsWithDeterministicChecksum() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 14),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "hdfc_bank_account_1234",
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime,
                    reason = RejectedFinancialAccount.REASON_USER_REJECTED,
                    displayLabel = "HDFC Bank"
                )
            )
        )
        val out = ByteArrayOutputStream()
        val meta = BackupSerializer.writePayload(payload, out)
        val parsed = BackupSerializer.readPayload(ByteArrayInputStream(out.toByteArray()))
        assertEquals(1, parsed.rejectedAccounts.size)
        assertEquals(meta.checksum, BackupSerializer.computePayloadChecksum(parsed))
        assertTrue(BackupValidator.validate(parsed) is ValidationResult.Success)
    }

    @Test
    fun rcs007_05_backupValidatorRejectsInvalidWalletRejectionWithoutProviderId() {
        val badWallet = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "unknown_wallet",
                    institutionId = "",
                    instrumentType = "WALLET",
                    accountSuffix = "",
                    rejectedAtMillis = baseTime
                )
            )
        )
        assertTrue(BackupValidator.validate(badWallet) is ValidationResult.Failure)
    }

    // =========================================================================
    // RCS-008 — Manual Account Creation Rejection Consistency (6 scenarios)
    // =========================================================================

    @Test
    fun rcs008_01_userConfirmedUpsertMustNotBypassExistingRejection() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        assertTrue(recon.rejectAccount(acct.id).isSuccess)
        assertTrue(accountRepo.isRejected(acct.id))

        var threw = false
        try {
            accountRepo.upsert(acct.copy(source = AccountSource.USER_CONFIRMED, confidence = IdentityConfidence.HIGH))
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue("USER_CONFIRMED upsert must not silently bypass active rejection", threw)
        assertNull("Active account must not coexist with rejection", accountRepo.getById(acct.id))
        assertTrue("Rejection must remain intact", accountRepo.isRejected(acct.id))
    }

    @Test
    fun rcs008_02_registerAccountMustNotCreateActiveRecordWhileRejected() = runBlocking {
        val acct = hdfc("1234")
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").isSuccess)

        var threw = false
        try {
            recon.registerAccount(acct)
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue(threw)
        assertNull(accountRepo.getById(acct.id))
        assertTrue(accountRepo.isRejected(acct.id))
    }

    @Test
    fun rcs008_03_registerAccountBlockingMustNotBypassRejection() = runBlocking {
        val acct = hdfc("1234")
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").isSuccess)

        var threw = false
        try {
            recon.registerAccountBlocking(acct)
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue(threw)
        assertNull(accountRepo.getById(acct.id))
        assertTrue(accountRepo.isRejected(acct.id))
    }

    @Test
    fun rcs008_04_aliasManualCreationBlockedWhenCanonicalIdentityRejected() = runBlocking {
        assertTrue(recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").isSuccess)

        val aliasAccount = KnownFinancialAccount.create(
            institutionId = "hdfc_bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        var threw = false
        try {
            accountRepo.upsert(aliasAccount)
        } catch (_: IllegalStateException) {
            threw = true
        }

        assertTrue("Alias manual creation must be blocked when canonical identity is rejected", threw)
        assertEquals(0, accountRepo.getCount())
        assertEquals(1, accountRepo.getRejectedCount())
    }

    @Test
    fun rcs008_05_explicitRestoreAtomicallyRemovesOnlyExactRejectionAndPreservesOthers() = runBlocking {
        val h1234 = recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").getOrThrow()
        val h5678 = recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "5678", "HDFC Bank").getOrThrow()

        val restored = recon.restoreRejectedAccount(h1234.id).getOrThrow()
        assertEquals(AccountSource.USER_CONFIRMED, restored.source)
        assertEquals(IdentityConfidence.HIGH, restored.confidence)
        assertFalse(accountRepo.isRejected(h1234.id))
        assertNotNull(accountRepo.getById(h1234.id))
        assertTrue("Unrelated rejection must remain intact", accountRepo.isRejected(h5678.id))
    }

    @Test
    fun rcs008_06_concurrentManualCreationAndRejectionNeverLeaveBothActiveAndRejected() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(15) { i ->
                val suffix = (2000 + i).toString()
                val acct = hdfc(suffix)
                accountRepo.upsert(acct)
                val start = CountDownLatch(1)
                val f1 = pool.submit {
                    start.await()
                    runBlocking { recon.rejectAccount(acct.id) }
                }
                val f2 = pool.submit {
                    start.await()
                    try {
                        recon.registerAccountBlocking(acct)
                    } catch (_: IllegalStateException) {
                        null
                    }
                }
                start.countDown()
                f1.get(5, TimeUnit.SECONDS)
                f2.get(5, TimeUnit.SECONDS)
                val isActive = accountRepo.getById(acct.id) != null
                val isRejected = accountRepo.isRejected(acct.id)
                assertFalse("Active and rejected must never coexist for suffix $suffix", isActive && isRejected)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // RCS-009 — Canonical Institution Identity Normalization (7 scenarios)
    // =========================================================================

    @Test
    fun rcs009_01_hdfcVariantsNormalizeToSameCanonicalId() {
        val variants = listOf("HDFC", "HDFC Bank", "hdfc", "hdfc_bank", "HDFC BANK", "  hdfc-bank  ")
        for (v in variants) {
            val acc = KnownFinancialAccount.create(
                institutionId = v,
                institutionName = v,
                accountSuffix = "1234",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.USER_CONFIRMED
            )
            assertEquals("Variant '$v' must normalize to canonical 'hdfc'", "hdfc", acc.institutionId)
            assertEquals("hdfc_bank_account_1234", acc.id)
        }
    }

    @Test
    fun rcs009_02_sbiIppbApgbVariantsNormalizeToCanonicalIds() {
        val sbi = KnownFinancialAccount.create("State Bank of India", "State Bank of India", "1111", InstrumentType.BANK_ACCOUNT)
        val sbiUnderscore = KnownFinancialAccount.create("state_bank_of_india", "State Bank of India", "1111", InstrumentType.BANK_ACCOUNT)
        assertEquals("sbi", sbi.institutionId)
        assertEquals(sbi.id, sbiUnderscore.id)

        val ippb = KnownFinancialAccount.create("India Post Payments Bank", "India Post Payments Bank", "2222", InstrumentType.BANK_ACCOUNT)
        val ippbShort = KnownFinancialAccount.create("IPPB", "IPPB", "2222", InstrumentType.BANK_ACCOUNT)
        assertEquals("ippb", ippb.institutionId)
        assertEquals(ippb.id, ippbShort.id)

        val apgb = KnownFinancialAccount.create("APGBank", "APGBank", "3333", InstrumentType.BANK_ACCOUNT)
        val apgbShort = KnownFinancialAccount.create("apgb", "APGB", "3333", InstrumentType.BANK_ACCOUNT)
        assertEquals("apgb", apgb.institutionId)
        assertEquals(apgb.id, apgbShort.id)
    }

    @Test
    fun rcs009_03_customInstitutionPreservedWithoutFuzzyMerging() {
        val custom1 = KnownFinancialAccount.create("Mercantile Co-op Bank", "Mercantile Co-op Bank", "4444", InstrumentType.BANK_ACCOUNT)
        val custom2 = KnownFinancialAccount.create("Standard Chartered", "Standard Chartered", "4444", InstrumentType.BANK_ACCOUNT)
        assertNotEquals(custom1.id, custom2.id)
        assertNotEquals("hdfc", custom1.institutionId)
        assertEquals("Mercantile Co-op Bank", custom1.institutionName)
        assertTrue(!custom1.institutionId.isNullOrBlank())
    }

    @Test
    fun rcs009_04_distinctRecognizedBanksNeverCollide() {
        val ids = listOf("HDFC Bank", "ICICI Bank", "IndusInd Bank", "Indian Bank", "IDFC FIRST Bank", "IDBI Bank")
            .map { CanonicalInstitutionRegistry.normalizeToId(it) ?: it }
        assertEquals("Distinct banks must produce distinct IDs", ids.size, ids.toSet().size)
    }

    @Test
    fun rcs009_05_walletAndPaymentsBankRemainStrictlyDistinct() {
        val wallet = KnownFinancialAccount.create("Paytm Wallet", "Paytm Wallet", "", InstrumentType.WALLET)
        val pb = KnownFinancialAccount.create("Paytm Payments Bank", "Paytm Payments Bank", "5555", InstrumentType.BANK_ACCOUNT)
        assertEquals("paytm", wallet.institutionId)
        assertEquals("paytmpb", pb.institutionId)
        assertNotEquals(wallet.id, pb.id)
        assertEquals("paytm_wallet", wallet.id)
        assertEquals("paytmpb_bank_account_5555", pb.id)
    }

    @Test
    fun rcs009_06_rejectedAccountCreateNormalizesCanonicalInstitutionAliases() {
        val r1 = RejectedFinancialAccount.create("HDFC Bank", InstrumentType.BANK_ACCOUNT, "1234", displayLabel = "HDFC Bank")
        val r2 = RejectedFinancialAccount.create("hdfc_bank", InstrumentType.BANK_ACCOUNT, "1234", displayLabel = "HDFC Bank")
        val r3 = RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "1234", displayLabel = "HDFC Bank")
        assertEquals("hdfc", r1.institutionId)
        assertEquals(r1.id, r2.id)
        assertEquals(r1.id, r3.id)
    }

    @Test
    fun rcs009_07_whitespaceAndPunctuationNeverCreateEmptyOrBrokenIds() {
        val acc = KnownFinancialAccount.create("  Bank  of   Baroda  ", "Bank of Baroda", "6789", InstrumentType.BANK_ACCOUNT)
        assertEquals("bob", acc.institutionId)
        assertEquals("bob_bank_account_6789", acc.id)

        val wallet = WalletProviderRegistry.createWalletAccount("PhonePe Wallet")
        assertEquals("phonepe", wallet.institutionId)
        assertEquals("phonepe_wallet", wallet.id)
    }

    // =========================================================================
    // RCS-010 — Same-Suffix Rejection Must Not Transfer Ownership (7 scenarios)
    // =========================================================================

    @Test
    fun rcs010_01_backfillDoesNotAssignSuffixOnlyTxToIppbAfterHdfcRejected() = runBlocking {
        val h = hdfc("1234")
        val p = ippb("1234")
        accountRepo.upsert(h)
        accountRepo.upsert(p)
        val txId = expenseDao.insert(
            Expense(
                amount = 1200.0,
                merchant = "Utility",
                type = "Debit",
                dateMillis = baseTime,
                accountId = h.id,
                accountSuffix = "1234",
                note = "A/c: XX1234"
            )
        ).toInt()

        assertTrue(recon.rejectAccount(h.id).isSuccess)
        val afterReject = expenseDao.getExpenseById(txId)!!
        assertNull(afterReject.accountId)

        val outcome = backfiller.backfillSingleExpense(afterReject)
        val afterBackfill = expenseDao.getExpenseById(txId)!!

        assertNotEquals(
            "Rejecting HDFC 1234 must NOT make IPPB 1234 inherit an unlinked suffix-only expense",
            AccountReconciliationBackfiller.Outcome.RECONCILED,
            outcome
        )
        assertNull("Expense must remain unresolved (null accountId)", afterBackfill.accountId)
    }

    @Test
    fun rcs010_02_backfillStillLinksExplicitIppbEvidenceAfterHdfcRejected() = runBlocking {
        val h = hdfc("1234")
        val p = ippb("1234")
        accountRepo.upsert(h)
        accountRepo.upsert(p)
        assertTrue(recon.rejectAccount(h.id).isSuccess)

        val txId = expenseDao.insert(
            Expense(
                amount = 800.0,
                merchant = "PostOffice",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = "1234",
                note = "Bank: IPPB | A/c: XX1234"
            )
        ).toInt()
        val exp = expenseDao.getExpenseById(txId)!!

        val outcome = backfiller.backfillSingleExpense(exp)
        assertEquals(AccountReconciliationBackfiller.Outcome.RECONCILED, outcome)
        assertEquals(p.id, expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun rcs010_03_backfillNeverLinksExplicitHdfcTxToIppbAfterHdfcRejected() = runBlocking {
        val h = hdfc("1234")
        val p = ippb("1234")
        accountRepo.upsert(h)
        accountRepo.upsert(p)
        assertTrue(recon.rejectAccount(h.id).isSuccess)

        val txId = expenseDao.insert(
            Expense(
                amount = 650.0,
                merchant = "Market",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = "1234",
                note = "Bank: HDFC Bank | A/c: XX1234"
            )
        ).toInt()
        val exp = expenseDao.getExpenseById(txId)!!

        val outcome = backfiller.backfillSingleExpense(exp)
        assertEquals(AccountReconciliationBackfiller.Outcome.UNMATCHED, outcome)
        assertNull(expenseDao.getExpenseById(txId)!!.accountId)
    }

    @Test
    fun rcs010_04_matcherRefusesSuffixOnlyMatchToIppbWhenHdfcRejected() {
        val h = hdfc("1234")
        val p = ippb("1234")
        accountRepo.upsert(h)
        accountRepo.upsert(p)
        runBlocking { assertTrue(recon.rejectAccount(h.id).isSuccess) }

        val result = matcher.match(suffix = "1234", instrumentType = InstrumentType.BANK_ACCOUNT, institutionId = null)
        assertFalse(
            "Suffix-only match must NOT unambiguously pick IPPB 1234 when HDFC 1234 is rejected",
            result is KnownFinancialAccountMatchResult.Matched
        )
    }

    @Test
    fun rcs010_05_matcherStillMatchesExplicitIppbWhenHdfcRejected() {
        val h = hdfc("1234")
        val p = ippb("1234")
        accountRepo.upsert(h)
        accountRepo.upsert(p)
        runBlocking { assertTrue(recon.rejectAccount(h.id).isSuccess) }

        val result = matcher.match(suffix = "1234", instrumentType = InstrumentType.BANK_ACCOUNT, institutionId = "ippb")
        assertTrue(result is KnownFinancialAccountMatchResult.Matched)
        assertEquals(p.id, (result as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    @Test
    fun rcs010_06_policyRefusesUnambiguousSuffixOnlyMatchWhenSiblingRejected() {
        val p = ippb("1234")
        val rejectedHdfc = RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "1234", displayLabel = "HDFC Bank")
        val suffixOnlyIdentity = FinancialAccountIdentity(
            institutionId = null,
            institutionName = null,
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.MEDIUM,
            evidenceSource = "suffix_only",
            bankEvidence = BankEvidenceKind.NONE,
            suffixEvidence = SuffixEvidenceKind.OWNER_ACCOUNT_CLAUSE
        )

        val eval = AccountRegistrationPolicy.evaluateWithSnapshot(
            identity = suffixOnlyIdentity,
            lifecycleOutcome = AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED,
            existingAccounts = listOf(p),
            rejectedAccountIds = setOf(rejectedHdfc.id)
        )
        assertFalse(
            "Policy must not unambiguously match IPPB 1234 when HDFC 1234 is rejected and bank evidence is missing",
            eval.existingAccountMatch is ExistingAccountMatchDecision.Matched
        )
        assertTrue(eval.requiresUserReview)
    }

    @Test
    fun rcs010_07_cardAndBankShareSuffixSafelyWhenOnlyBankRejected() = runBlocking {
        val hBank = hdfc("1234")
        val hCard = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(hBank)
        accountRepo.upsert(hCard)
        assertTrue(recon.rejectAccount(hBank.id).isSuccess)

        // Explicit CARD match succeeds even though BANK_ACCOUNT 1234 is rejected
        val cardMatch = matcher.match(suffix = "1234", instrumentType = InstrumentType.CARD, institutionId = "hdfc")
        assertTrue(cardMatch is KnownFinancialAccountMatchResult.Matched)
        assertEquals(hCard.id, (cardMatch as KnownFinancialAccountMatchResult.Matched).account.id)

        // Unknown-instrument suffix-only match must NOT collapse onto the card
        val unknownMatch = matcher.match(suffix = "1234", instrumentType = InstrumentType.UNKNOWN, institutionId = null)
        assertFalse(unknownMatch is KnownFinancialAccountMatchResult.Matched)
    }

    @Test
    fun rcs010_08_hybridBalanceEngineExcludesRejectedSuffixFromUniqueSuffixFallback() {
        val p = ippb("1234")
        val tx = Expense(
            id = 10,
            amount = 500.0,
            merchant = "Unlinked1234",
            type = "Debit",
            dateMillis = baseTime + 5_000L,
            accountId = null,
            accountSuffix = "1234"
        )
        val obs = com.subhashrelangi.arctrackr.data.AccountBalanceObservation(
            id = "obs_ippb_1234",
            accountId = p.id,
            balanceType = com.subhashrelangi.arctrackr.data.BalanceObservationType.AVAILABLE_BALANCE.name,
            amountMinor = 200_000L,
            reliability = com.subhashrelangi.arctrackr.data.BalanceReliabilityState.VERIFIED.name,
            source = "SMS_HISTORY",
            effectiveAtMillis = baseTime,
            observedAtMillis = baseTime,
            timestampPrecision = com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision.EXPLICIT_DATE_TIME.name
        )

        val portfolio = com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine.computePortfolio(
            accounts = listOf(p),
            observations = listOf(obs),
            expenses = listOf(tx),
            rejectedSuffixes = setOf("1234")
        )
        val ippbBal = portfolio.accountBalances.single { it.accountId == p.id }
        assertEquals(
            "Unlinked 1234 debit must NOT reduce IPPB 1234 balance when HDFC 1234 is rejected",
            200_000L,
            ippbBal.balancePaise
        )
    }

    @Test
    fun rcs008_07_accountRejectedExceptionThrownOnConfirmedUpsertBypass() = runBlocking {
        val rej = recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "9090", "HDFC Bank").getOrThrow()
        var caught: com.subhashrelangi.arctrackr.data.AccountRejectedException? = null
        try {
            accountRepo.upsert(hdfc("9090", source = AccountSource.USER_CONFIRMED))
        } catch (e: com.subhashrelangi.arctrackr.data.AccountRejectedException) {
            caught = e
        }
        assertNotNull("Expected typed AccountRejectedException", caught)
        assertEquals(rej.id, caught!!.rejectionId)
        assertNull(accountRepo.getById(rej.id))
        assertTrue(accountRepo.isRejected(rej.id))
    }

    @Test
    fun rcs008_08_unrelatedCustomBankAllowedWhileHdfcRejected() = runBlocking {
        recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").getOrThrow()
        val custom = KnownFinancialAccount.create(
            institutionId = "Local Coop Bank",
            institutionName = "Local Coop Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        val saved = accountRepo.upsert(custom)
        assertEquals(custom.id, saved.id)
        assertNotNull(accountRepo.getById(custom.id))
        assertTrue(accountRepo.isRejected("hdfc_bank_account_1234"))
    }

    @Test
    fun rcs007_06_backupValidatorHandlesCashCanonicalIdStrictly() {
        val validCash = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "cash_liquid",
                    institutionId = "cash",
                    instrumentType = "CASH",
                    accountSuffix = "",
                    rejectedAtMillis = baseTime,
                    displayLabel = "Liquid Cash"
                )
            )
        )
        assertTrue(BackupValidator.validate(validCash) is ValidationResult.Success)

        val badCash = validCash.copy(
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "cash_wrong_id",
                    institutionId = "cash",
                    instrumentType = "CASH",
                    accountSuffix = "",
                    rejectedAtMillis = baseTime
                )
            )
        )
        assertTrue(BackupValidator.validate(badCash) is ValidationResult.Failure)
    }
}
