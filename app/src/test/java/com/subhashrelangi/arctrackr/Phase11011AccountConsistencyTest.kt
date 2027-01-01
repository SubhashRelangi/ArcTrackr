package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.FinancialClassifier
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.1.1 regression suite testing Findings A through E across the REAL
 * production extraction, validation, identity, matching, sync, persistence, and
 * reconciliation pipeline (no hand-built shortcuts for end-to-end cases).
 */
class Phase11011AccountConsistencyTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var repository: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        accountDao = FakeKnownFinancialAccountDao()
        repository = KnownFinancialAccountRepository(accountDao)
        matcher = KnownFinancialAccountMatcher(repository)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(repository, expenseDao)
        TransactionPersistenceManager.matcher = matcher
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.matcher = null
    }

    private fun runPipeline(body: String, sender: String, key: String = "sms_11011"): Triple<
        com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate,
        com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate,
        com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
    > {
        val captured = CapturedNotificationInfo(
            packageName = sender,
            notificationKey = key,
            postTime = 1766600000000L,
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

    // =========================================================================
    // FINDING A — Account Suffix Consistency Across Every Pipeline Stage
    // =========================================================================

    @Test
    fun findingA_01_beneficiaryFirstDebit_allStagesAgreeOn1234() = runBlocking {
        val body = "Rs.1000 transferred to beneficiary A/c XX9999 from your A/c XX1234 Ref 1234567890"
        val sender = "AD-IPPB"

        // Stage 1: Raw -> Structured -> Validated -> Identity
        val (struct, validated, identity) = runPipeline(body, sender, "sms_a1")
        assertEquals("Structured candidate must extract owner suffix 1234", "1234", struct.accountSuffix)
        assertEquals("AccountIdentity must extract owner suffix 1234", "1234", identity.accountSuffix)
        assertEquals("ippb", identity.institutionId)

        // Stage 2: Matcher with only WRONG (9999) registered -> must NOT match!
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "9999", InstrumentType.BANK_ACCOUNT))
        val wrongMatch = matcher.match(struct)
        assertEquals("Must NOT match beneficiary account 9999", KnownFinancialAccountMatchResult.Unmatched, wrongMatch)

        // Stage 3: Matcher with BOTH 9999 and 1234 registered -> must match 1234!
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "1234", InstrumentType.BANK_ACCOUNT))
        val rightMatch = matcher.match(struct)
        assertTrue("Expected Matched 1234, got $rightMatch", rightMatch is KnownFinancialAccountMatchResult.Matched)
        assertEquals("ippb_bank_account_1234", (rightMatch as KnownFinancialAccountMatchResult.Matched).account.id)

        // Stage 4: Live notification persistence
        val captured = CapturedNotificationInfo(sender, "live_a1", 1766600001000L, sender, body, category = "sms")
        val liveRes = TransactionPersistenceManager.processCapturedNotificationAll(captured, expenseDao)
        val inserted = liveRes.single() as ExpensePersistenceResult.Inserted
        assertEquals("ippb_bank_account_1234", inserted.expense.accountId)
        assertEquals("1234", inserted.expense.accountSuffix)

        // Stage 5: Reconciliation backfiller on unresolved expense with same rawText
        val unresolved = Expense(
            amount = 1000.0,
            merchant = "Beneficiary",
            type = "Debit",
            dateMillis = 1766600002000L,
            rawText = body,
            note = "Bank: IPPB",
            accountId = null,
            accountSuffix = null
        )
        val uId = expenseDao.insert(unresolved).toInt()
        val backfiller = AccountReconciliationBackfiller(expenseDao, repository, matcher)
        val outcome = backfiller.backfillSingleExpense(expenseDao.getExpenseById(uId)!!)
        assertEquals(AccountReconciliationBackfiller.Outcome.RECONCILED, outcome)
        val reconciled = expenseDao.getExpenseById(uId)!!
        assertEquals("ippb_bank_account_1234", reconciled.accountId)
        assertEquals("1234", reconciled.accountSuffix)

        assertNotNull(validated)
    }

    @Test
    fun findingA_02_remitterFirstCredit_allStagesAgreeOn4321() = runBlocking {
        val body = "Rs.2000 received from A/c XX8888 and credited to your A/c XX4321 Ref 1234567890"
        val sender = "AD-SBIINB"

        val (struct, _, identity) = runPipeline(body, sender, "sms_a2")
        assertEquals("Structured candidate must extract owner suffix 4321", "4321", struct.accountSuffix)
        assertEquals("AccountIdentity must extract owner suffix 4321", "4321", identity.accountSuffix)
        assertEquals("sbi", identity.institutionId)

        // Only wrong (remitter 8888) registered
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "8888", InstrumentType.BANK_ACCOUNT))
        assertEquals(KnownFinancialAccountMatchResult.Unmatched, matcher.match(struct))

        // Both registered
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))
        val match = matcher.match(struct)
        assertTrue(match is KnownFinancialAccountMatchResult.Matched)
        assertEquals("sbi_bank_account_4321", (match as KnownFinancialAccountMatchResult.Matched).account.id)

        // Historical import end-to-end
        val reader = InMemorySmsReader(
            hasPermission = true,
            records = listOf(SmsRecord(20L, sender, body, 1766600003000L))
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals("4321", scan.scannedItems.single().accountIdentity.accountSuffix)
        manager.importTransactions(scan)
        val saved = expenseDao.getAllExpensesList().single()
        assertEquals("sbi_bank_account_4321", saved.accountId)
        assertEquals("4321", saved.accountSuffix)

        // Backfiller agrees on 4321
        val unresolved = Expense(
            amount = 2000.0,
            merchant = "Sender",
            type = "Credit",
            dateMillis = 1766600004000L,
            rawText = body,
            note = "Bank: SBI",
            accountId = null,
            accountSuffix = null
        )
        val uId = expenseDao.insert(unresolved).toInt()
        val backfiller = AccountReconciliationBackfiller(expenseDao, repository, matcher)
        assertEquals(AccountReconciliationBackfiller.Outcome.RECONCILED, backfiller.backfillSingleExpense(expenseDao.getExpenseById(uId)!!))
        assertEquals("sbi_bank_account_4321", expenseDao.getExpenseById(uId)!!.accountId)
        assertEquals("4321", expenseDao.getExpenseById(uId)!!.accountSuffix)
    }

    // =========================================================================
    // FINDING B — Single Counterparty Suffix Must Never Claim Ownership
    // =========================================================================

    @Test
    fun findingB_01_singleCounterpartySuffixesNeverBecomeOwnerSuffix() = runBlocking {
        val cases = listOf(
            "Rs.500 transferred to beneficiary A/c XX9876 Ref 111222333444" to "AD-IPPB",
            "Rs.800 sent to recipient account XX4567 Ref 111222333445" to "AD-SBIINB",
            "Rs.1200 received from remitter A/c XX6789 Ref 111222333446" to "AD-SBIINB",
            "Payment completed to HDFC account XX4455 Ref 111222333447" to "AD-IPPB",
            "Rs.900 credited from sender account XX7788 Ref 111222333448" to "VK-APGB",
            "Your SBI account was debited Rs.600 towards beneficiary A/c XX1234 Ref 111222333449" to "AD-SBIINB"
        )

        // Pre-register every counterparty suffix as a trap user account!
        for (suffix in listOf("9876", "4567", "6789", "4455", "7788", "1234")) {
            repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", suffix, InstrumentType.BANK_ACCOUNT))
            repository.upsert(KnownFinancialAccount.create("sbi", "SBI", suffix, InstrumentType.BANK_ACCOUNT))
            repository.upsert(KnownFinancialAccount.create("apgb", "APGBank", suffix, InstrumentType.BANK_ACCOUNT))
            repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", suffix, InstrumentType.BANK_ACCOUNT))
        }

        for ((idx, pair) in cases.withIndex()) {
            val (body, sender) = pair
            val (struct, _, identity) = runPipeline(body, sender, "sms_b_$idx")
            assertNull("Counterparty suffix leaked into structured candidate for: $body", struct.accountSuffix)
            assertNull("Counterparty suffix leaked into AccountIdentity for: $body", identity.accountSuffix)
            assertNotEquals("Counterparty-only suffix must never yield HIGH for: $body", IdentityConfidence.HIGH, identity.confidence)
            val m = matcher.match(struct)
            assertTrue("Must NOT match user account via counterparty suffix for: $body (got $m)", m !is KnownFinancialAccountMatchResult.Matched)
        }
    }

    @Test
    fun findingB_02_historicalImportCounterpartyOnlyDoesNotRegisterAccountAndPreservesTx() = runBlocking {
        val body = "Rs.500 transferred to beneficiary A/c XX9876 Ref 555666777888"
        val reader = InMemorySmsReader(
            hasPermission = true,
            records = listOf(SmsRecord(30L, "AD-IPPB", body, 1766600010000L))
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(1, scan.scannedItems.size)
        assertNull(scan.scannedItems[0].accountIdentity.accountSuffix)

        manager.importTransactions(scan)
        assertEquals("Counterparty-only account must NOT be registered", 0, repository.getCount())
        val saved = expenseDao.getAllExpensesList()
        assertEquals("Valid transaction must still be preserved", 1, saved.size)
        assertNull("Expense must not link to counterparty suffix", saved[0].accountId)
        assertNull("Expense accountSuffix must stay null", saved[0].accountSuffix)
    }

    @Test
    fun findingB_03_positiveControlsSingleOwnerSuffixStillWork() {
        val positives = listOf(
            Triple("Your A/c XX1234 debited Rs.500.00 Ref 111122223333", "AD-SBIINB", "1234"),
            Triple("Rs.500.00 credited to your A/c XX1234 Ref 111122223334", "AD-IPPB", "1234"),
            Triple("Rs.500.00 debited from SBI A/c XX1234 Ref 111122223335", "AD-SBIINB", "1234"),
            Triple("A/c XX4321 debited Rs.750.00 at Store Ref 111122223336", "VK-APGB", "4321")
        )
        for ((body, sender, expected) in positives) {
            val (struct, _, identity) = runPipeline(body, sender)
            assertEquals("Positive control struct suffix failed: $body", expected, struct.accountSuffix)
            assertEquals("Positive control identity suffix failed: $body", expected, identity.accountSuffix)
            assertEquals("Positive control confidence failed: $body", IdentityConfidence.HIGH, identity.confidence)
        }
    }

    // =========================================================================
    // FINDING C — Card Repayment Conflict Bypass
    // =========================================================================

    @Test
    fun findingC_01_validCrossBankCardRepaymentsMatchFundingBank() {
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "9999", InstrumentType.CARD))

        val body = "Rs.5000.00 debited from your SBI A/c XX4321 towards your HDFC credit card XX9999 payment"
        val (struct, _, identity) = runPipeline(body, "AD-SBIINB", "sms_c1")
        assertEquals("sbi", identity.institutionId)
        assertEquals("4321", identity.accountSuffix)
        val match = matcher.match(struct)
        assertTrue("Expected Matched sbi_bank_account_4321, got $match", match is KnownFinancialAccountMatchResult.Matched)
        assertEquals("sbi_bank_account_4321", (match as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    @Test
    fun findingC_02_contradictorySenderAndFundingBankNeverMatches() {
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "9999", InstrumentType.CARD))

        // Sender AD-HDFCBK contradicts explicit funding bank SBI
        val body = "Rs.5000.00 debited from your SBI A/c XX4321 towards your HDFC credit card XX9999 payment"
        val (struct, _, identity) = runPipeline(body, "AD-HDFCBK", "sms_c2")
        assertNull("Contradictory sender vs funding bank must return null institution", identity.institutionId)
        assertNotEquals(IdentityConfidence.HIGH, identity.confidence)
        val match = matcher.match(struct)
        assertTrue("Contradictory card repayment must NOT match (got $match)", match !is KnownFinancialAccountMatchResult.Matched)
    }

    @Test
    fun findingC_03_cardIssuerWithoutFundingBankNeverFallsBackToCardBankAsFunding() {
        // Trap: HDFC bank account with same suffix 4321 as unknown funding account
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))

        val body = "Rs.3000.00 debited from your A/c XX4321 towards your HDFC credit card XX9999 payment"
        val (struct, _, identity) = runPipeline(body, "+919876543210", "sms_c3")
        assertNull("Destination card issuer must not become funding bank", identity.institutionId)
        val match = matcher.match(struct)
        assertTrue("Ambiguous funding bank must NOT guess HDFC (got $match)", match !is KnownFinancialAccountMatchResult.Matched)
    }

    @Test
    fun findingC_04_sameSuffixFundingAccountAndCreditCardKeepsBankAccount() {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.CARD))

        val body = "Rs.2500.00 debited from your IPPB A/c XX4321 towards your HDFC credit card XX4321 payment"
        val (struct, _, identity) = runPipeline(body, "AD-IPPB", "sms_c4")
        assertEquals("ippb", identity.institutionId)
        assertEquals(InstrumentType.BANK_ACCOUNT, identity.instrumentType)
        val match = matcher.match(struct)
        assertTrue(match is KnownFinancialAccountMatchResult.Matched)
        assertEquals("ippb_bank_account_4321", (match as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    @Test
    fun findingC_05_staleCandidateBankCannotOverrideFundingConflict() {
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))
        val body = "Rs.5000.00 debited from your SBI A/c XX4321 towards your HDFC credit card XX9999 payment"
        val (struct, _, _) = runPipeline(body, "AD-HDFCBK", "sms_c5")
        val poisoned = struct.copy(bank = "HDFC Bank")
        val match = matcher.match(poisoned)
        assertEquals("Conflicting funding clause vs sender/bank must return Unmatched", KnownFinancialAccountMatchResult.Unmatched, match)
    }

    // =========================================================================
    // FINDING D — Wallet Clause Isolation & Failure Exclusions
    // =========================================================================

    @Test
    fun findingD_01_unrelatedClausesNeverCombineIntoWalletTransaction() {
        val falsePositives = listOf(
            "You paid Rs.500 through UPI. Your PhonePe wallet balance is Rs.100." to "VM-PHONEPE",
            "Rs.450 debited from your SBI account. Check your PhonePe Wallet." to "AD-SBIINB",
            "Payment received via UPI. Add money to your wallet." to "VM-PHONEPE",
            "Rs.250 paid successfully. PhonePe Wallet balance Rs.0." to "VM-PHONEPE",
            "Rs.500 payment from PhonePe Wallet failed." to "VM-PHONEPE",
            "Your PhonePe Wallet payment was declined." to "VM-PHONEPE",
            "Rs.500 debited from your PhonePe Wallet failed. Amount reversed." to "VM-PHONEPE"
        )

        // Trap: pre-register PhonePe Wallet as USER_CONFIRMED
        repository.upsert(WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED))

        for ((body, sender) in falsePositives) {
            assertNull("False wallet match for: $body", WalletProviderRegistry.findConfirmedWalletTransaction(body, sender))
            val (struct, _, identity) = runPipeline(body, sender)
            assertNotEquals("Must not classify as WALLET identity for: $body", InstrumentType.WALLET, identity.instrumentType)
            val m = matcher.match(struct)
            assertTrue("Must NOT match registered wallet for: $body (got $m)", m !is KnownFinancialAccountMatchResult.Matched)
        }
    }

    @Test
    fun findingD_02_genuineWalletTransactionsStillMatchAtMediumConfidence() {
        val positives = listOf(
            "Rs.500 debited from your PhonePe Wallet." to "VM-PHONEPE" to "phonepe",
            "Your PhonePe Wallet has been credited with Rs.250." to "VM-PHONEPE" to "phonepe",
            "Rs.100 added to your Paytm Wallet successfully." to "VK-PAYTM" to "paytm"
        )

        for ((msgPair, expectedId) in positives) {
            val (body, sender) = msgPair
            val provider = WalletProviderRegistry.findConfirmedWalletTransaction(body, sender)
            assertEquals("Expected wallet provider for: $body", expectedId, provider?.id)
            val (_, _, identity) = runPipeline(body, sender)
            assertEquals(InstrumentType.WALLET, identity.instrumentType)
            assertEquals(expectedId, identity.institutionId)
            assertEquals(IdentityConfidence.MEDIUM, identity.confidence)
        }
    }

    @Test
    fun findingD_03_unregisteredWalletNotPersistedAsDanglingAccountId() = runBlocking {
        val body = "Rs.500 debited from your PhonePe Wallet at Store Ref 777888999000"
        val reader = InMemorySmsReader(
            hasPermission = true,
            records = listOf(SmsRecord(40L, "VM-PHONEPE", body, 1766600020000L))
        )
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)
        assertEquals("SMS-inferred wallet must NOT auto-register", 0, repository.getCount())
        val saved = expenseDao.getAllExpensesList().single()
        assertNull("Expense must NOT hold dangling unregistered phonepe_wallet accountId", saved.accountId)
    }

    // =========================================================================
    // FINDING E — Ownership Confidence for Weak / Incidental Bank Mentions
    // =========================================================================

    @Test
    fun findingE_01_incidentalOrSeparateSentenceBankNeverYieldsHighOwnership() {
        val cases = listOf(
            "Rs.500.00 debited from A/c XX4321. Beneficiary bank: HDFC Bank." to "+919876543210",
            "Rs.500.00 debited from A/c XX4321. Call HDFC customer care for help." to "+919876543210",
            "Rs.500.00 debited from A/c XX4321. Powered by Razorpay HDFC gateway." to "+919876543210",
            "Rs.500.00 debited from A/c XX4321. Cashback offer on HDFC Bank." to "+919876543210",
            "Rs.500.00 debited from A/c XX4321. IFSC HDFC0001234." to "+919876543210"
        )
        for ((body, sender) in cases) {
            val (_, _, identity) = runPipeline(body, sender)
            assertNotEquals("Incidental bank mention must NEVER yield HIGH confidence: $body (evidence=${identity.evidenceSource})", IdentityConfidence.HIGH, identity.confidence)
            assertNull("Incidental bank mention must not claim institution ownership: $body (got ${identity.institutionId})", identity.institutionId)
        }
    }

    @Test
    fun findingE_02_neutralOnlyResolutionNeverYieldsHighConfidence() {
        val res = CanonicalInstitutionRegistry.resolve(
            text = "Rs.500.00 debited from A/c XX4321. HDFC Bank.",
            sender = "+919876543210"
        )
        // Even if a standalone neutral mention resolves, AccountIdentityExtractor must NEVER score it HIGH
        val (_, _, identity) = runPipeline("Rs.500.00 debited from A/c XX4321. HDFC Bank.", "+919876543210")
        assertNotEquals("BODY_EXPLICIT neutral mention must NOT yield HIGH ownership confidence (res=$res)", IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun findingE_03_strongSignalsStillYieldHighConfidence() {
        val positives = listOf(
            "Rs.500.00 debited from A/c XX4321 -IPPB" to "+919876543210" to "ippb",
            "Rs.500.00 debited from A/c XX4321 to Store" to "AD-SBIINB" to "sbi",
            "Rs.500.00 debited from your HDFC Bank A/c XX4321 at Store" to "AD-HDFCBK" to "hdfc"
        )
        for ((msgPair, expectedBank) in positives) {
            val (body, sender) = msgPair
            val (_, _, identity) = runPipeline(body, sender)
            assertEquals("Expected $expectedBank for $body ($sender)", expectedBank, identity.institutionId)
            assertEquals("Strong owner evidence must remain HIGH for $body", IdentityConfidence.HIGH, identity.confidence)
        }
    }
}
