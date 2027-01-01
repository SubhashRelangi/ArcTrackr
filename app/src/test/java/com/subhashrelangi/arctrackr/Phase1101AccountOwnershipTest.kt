package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel
import com.subhashrelangi.arctrackr.engine.pipeline.FinancialClassifier
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.1 regression tests covering:
 * - AID-001: Role/clause-scoped owner institution resolution (no global index-0 bank override)
 * - AID-002: Unified institution resolution across AccountIdentityExtractor and StructuredTransactionExtractor
 * - AID-003: Strict digital wallet ownership policy (no false wallet auto-registration)
 * - AID-004: Safe account suffix binding, collision protection, and registration guards
 *
 * Uses strictly synthetic institutions/suffixes/messages with zero personal data.
 */
class Phase1101AccountOwnershipTest {

    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var repository: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer

    @Before
    fun setUp() {
        accountDao = FakeKnownFinancialAccountDao()
        repository = KnownFinancialAccountRepository(accountDao)
        matcher = KnownFinancialAccountMatcher(repository)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(repository)
    }

    private fun extractCandidate(
        body: String,
        sender: String,
        key: String = "sms_p1101_1",
        postTime: Long = 1766000000000L
    ): ValidatedTransactionCandidate {
        val captured = CapturedNotificationInfo(
            packageName = sender,
            notificationKey = key,
            postTime = postTime,
            title = sender,
            text = body,
            category = "sms"
        )
        val normalized = NotificationNormalizer.normalize(captured)!!
        val classified = FinancialClassifier.classify(normalized)
        val struct = StructuredTransactionExtractor.extractDirect(normalized, classified)
        return ValidatedTransactionCandidate(
            candidate = struct,
            validationState = ValidationState.ACCEPTABLE,
            evidenceLevel = EvidenceLevel.STRONG,
            isStructurallyValid = true,
            rejectionReasons = emptyList()
        )
    }

    private fun syntheticCandidate(
        body: String,
        sender: String,
        direction: TransactionDirection = TransactionDirection.DEBIT,
        accountSuffix: String? = null,
        cardSuffix: String? = null,
        bank: String? = null
    ): ValidatedTransactionCandidate {
        val struct = StructuredTransactionCandidate(
            sourceNotificationKey = "syn_${body.hashCode()}",
            packageName = sender,
            postTime = 1766000000000L,
            amount = 500.0,
            direction = direction,
            status = TransactionStatus.SUCCESS,
            accountSuffix = accountSuffix,
            cardSuffix = cardSuffix,
            bank = bank,
            rawContent = body
        )
        return ValidatedTransactionCandidate(
            candidate = struct,
            validationState = ValidationState.ACCEPTABLE,
            evidenceLevel = EvidenceLevel.STRONG,
            isStructurallyValid = true,
            rejectionReasons = emptyList()
        )
    }

    // =========================================================================
    // AID-001: Role / Clause-Scoped Owner Institution Resolution (22 tests)
    // =========================================================================

    @Test
    fun aid001_01_debitToBeneficiaryBankDoesNotOverrideSender() {
        val body = "Rs.500.00 debited from your A/c XX4321 and transferred to HDFC Bank A/c XX9876. Ref 123456789012"
        val validated = extractCandidate(body, "AD-IPPB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertEquals("ippb", identity.institutionId)
        assertEquals("IPPB", identity.institutionName)
        assertEquals("4321", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_02_debitToBeneficiaryBankWithNoOwnerBankInBodyUsesSender() {
        val body = "A/c XX1122 debited Rs.1200 to beneficiary HDFC A/c XX8899 Ref 445566778899"
        val validated = extractCandidate(body, "VK-SBIINB-T")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VK-SBIINB-T")
        assertEquals("sbi", identity.institutionId)
        assertEquals("1122", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_03_creditFromRemitterBankDoesNotOverrideSender() {
        val body = "Rs.2500.00 credited to your A/c XX7711 from HDFC Bank A/c XX5566 Ref 998877665544"
        val validated = extractCandidate(body, "AD-SBIINB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-SBIINB")
        assertEquals("sbi", identity.institutionId)
        assertEquals("7711", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_04_regionalBankTransferToEarlyListBank() {
        val body = "Your A/c XX3344 debited Rs.800.00 transferred to HDFC Bank A/c XX6677 -APGBank"
        val validated = extractCandidate(body, "VK-APGB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VK-APGB")
        assertEquals("apgb", identity.institutionId)
        assertEquals("3344", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_05_ifscCodeOfBeneficiaryDoesNotClaimOwnership() {
        val body = "Rs.900.00 debited from A/c XX4102 IMPS to Rohit IFSC HDFC0001234 Ref 334455667788"
        val validated = extractCandidate(body, "AD-IPPB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertEquals("ippb", identity.institutionId)
        assertEquals("4102", identity.accountSuffix)
    }

    @Test
    fun aid001_06_ifscCodeWithoutSenderDoesNotMintBeneficiaryBank() {
        val body = "Rs.900.00 debited from A/c XX4102 IMPS to Rohit IFSC HDFC0001234 Ref 334455667788"
        val validated = extractCandidate(body, "+919876543210")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertNull("IFSC code must not identify owner bank", identity.institutionId)
        assertEquals("4102", identity.accountSuffix)
        assertEquals(IdentityConfidence.MEDIUM, identity.confidence)
    }

    @Test
    fun aid001_07_upiPspHandleOkhdfcbankDoesNotMintHdfcAccount() {
        val body = "Rs.250.00 debited from A/c XX4102 to merchant@okhdfcbank UPI Ref 112233445566"
        val validated = extractCandidate(body, "AD-IPPB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertEquals("ippb", identity.institutionId)
        assertEquals("4102", identity.accountSuffix)
    }

    @Test
    fun aid001_08_upiPspHandleWithoutSenderDoesNotMintHdfcAccount() {
        val body = "Rs.250.00 debited from A/c XX4102 to merchant@okhdfcbank UPI Ref 112233445566"
        val validated = extractCandidate(body, "+919876543210")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertNull("UPI PSP handle must not identify owner bank", identity.institutionId)
        assertEquals("4102", identity.accountSuffix)
    }

    @Test
    fun aid001_09_upiPspHandleOkiciciAndOkaxisIgnored() {
        val body = "Rs.100.00 paid from A/c XX5501 to shop@okicici via UPI Ref 776655443322"
        val validated = extractCandidate(body, "JD-APGB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "JD-APGB")
        assertEquals("apgb", identity.institutionId)
        assertEquals("5501", identity.accountSuffix)

        val body2 = "Rs.100.00 paid from A/c XX5501 to shop@okaxis via UPI Ref 776655443323"
        val validated2 = extractCandidate(body2, "JD-CANBNK")
        val identity2 = AccountIdentityExtractor.extractIdentity(validated2, body2, "JD-CANBNK")
        assertEquals("canara", identity2.institutionId)
    }

    @Test
    fun aid001_10_senderMatchesOwnerBankGenuineHdfcStillWorks() {
        val body = "Rs.450.00 debited from HDFC Bank A/c XX8811 to Cafe Ref 123123123123"
        val validated = extractCandidate(body, "AD-HDFCBK")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-HDFCBK")
        assertEquals("hdfc", identity.institutionId)
        assertEquals("HDFC Bank", identity.institutionName)
        assertEquals("8811", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_11_genuineHdfcWithoutSenderStillWorks() {
        val body = "Rs.450.00 debited from your HDFC Bank A/c XX8811 to Cafe Ref 123123123123"
        val validated = extractCandidate(body, "+919876543210")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertEquals("hdfc", identity.institutionId)
        assertEquals("8811", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_12_genuineHdfcCreditCardStillWorks() {
        val body = "Rs.1499.00 spent on HDFC Bank Card XX2233 at Store Ref 556677889900"
        val validated = extractCandidate(body, "VK-HDFCBK-S")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VK-HDFCBK-S")
        assertEquals("hdfc", identity.institutionId)
        assertEquals("2233", identity.cardSuffix)
        assertEquals(InstrumentType.CARD, identity.instrumentType)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_13_contradictoryOwnerClauseAndSenderLowersConfidenceAndAvoidsHigh() {
        val body = "Rs.500.00 debited from your SBI A/c XX4321 at Store Ref 111222333444"
        val validated = extractCandidate(body, "AD-HDFCBK")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-HDFCBK")
        assertNull("Contradictory owner clause and sender must not guess a bank", identity.institutionId)
        assertNotEquals("Conflict must never yield HIGH confidence", IdentityConfidence.HIGH, identity.confidence)
        assertTrue(identity.evidenceSource?.contains("CONFLICT") == true)
    }

    @Test
    fun aid001_14_trailingBankSignatureBeatsBeneficiaryBankMention() {
        val body = "Rs.700.00 transferred from A/c XX9090 to ICICI Bank beneficiary A/c XX1212 -IPPB"
        val validated = extractCandidate(body, "+919876543210")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertEquals("ippb", identity.institutionId)
        assertEquals("9090", identity.accountSuffix)
    }

    @Test
    fun aid001_15_ownerClauseBeatsMerchantMentionContainingBankName() {
        val body = "Rs.600.00 debited from your Federal Bank A/c XX6543 to HDFC Life Insurance Ref 901234567890"
        val validated = extractCandidate(body, "AD-FEDBNK")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-FEDBNK")
        assertEquals("federal", identity.institutionId)
        assertEquals("6543", identity.accountSuffix)
    }

    @Test
    fun aid001_16_ownerClauseWithBankMerchantWithoutSenderStillPicksOwner() {
        val body = "Rs.600.00 debited from your Federal Bank A/c XX6543 to HDFC Life Insurance Ref 901234567890"
        val validated = extractCandidate(body, "+919876543210")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertEquals("federal", identity.institutionId)
        assertEquals("6543", identity.accountSuffix)
    }

    @Test
    fun aid001_17_traiChannelSuffixHeaderParsedCorrectly() {
        val body = "Rs.350.00 debited from A/c XX7890 to Bakery Ref 443322110099"
        val validated = extractCandidate(body, "JM-IPPBMS-T")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "JM-IPPBMS-T")
        assertEquals("ippb", identity.institutionId)
        assertEquals("7890", identity.accountSuffix)
        assertEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_18_receivedFromBankNameInCreditIgnoredForOwner() {
        val body = "Rs.1500.00 received from Axis Bank A/c XX2222 into your A/c XX7777 Ref 121212121212"
        val validated = extractCandidate(body, "VK-CANBNK-S")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VK-CANBNK-S")
        assertEquals("canara", identity.institutionId)
        assertEquals("7777", identity.accountSuffix)
    }

    @Test
    fun aid001_19_creditedToYourAccountFromBankWithoutSenderLeavesBankNull() {
        val body = "Rs.1500.00 credited to your A/c XX7777 from Axis Bank A/c XX2222 Ref 121212121212"
        val validated = extractCandidate(body, "+919876543210")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertNull("Remitter bank on credit must not be assigned as owner bank", identity.institutionId)
        assertEquals("7777", identity.accountSuffix)
    }

    @Test
    fun aid001_20_urlContainingBankNameDoesNotClaimOwnership() {
        val body = "Rs.200.00 debited from A/c XX4321. Info https://hdfc.example/help/123 -APGB"
        val validated = extractCandidate(body, "AD-APGB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-APGB")
        assertEquals("apgb", identity.institutionId)
        assertEquals("4321", identity.accountSuffix)
    }

    @Test
    fun aid001_21_bankTransferWithThruClauseAndCounterpartyBank() {
        val body = "Rs.400.00 sent to HDFC beneficiary A/c XX9999 thru IPPB from A/c XX1234"
        val validated = extractCandidate(body, "AD-IPPB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertEquals("ippb", identity.institutionId)
        assertEquals("1234", identity.accountSuffix)
    }

    @Test
    fun aid001_22_twoConflictingOwnerBanksInSingleBodyReturnsAmbiguous() {
        val body = "Rs.500.00 debited from your HDFC Bank A/c XX1111 and SBI A/c XX2222 Ref 990011223344"
        val validated = syntheticCandidate(body, "+919876543210", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertNull("Two conflicting owner banks must not pick index 0", identity.institutionId)
        assertNotEquals(IdentityConfidence.HIGH, identity.confidence)
    }

    @Test
    fun aid001_23_reverseOrderRegistryDoesNotChangeBankSelection() {
        val cases = listOf(
            "Rs.500.00 debited from your A/c XX4321 to HDFC Bank A/c XX9876" to "AD-IPPB",
            "Rs.500.00 debited from your HDFC Bank A/c XX4321 to SBI A/c XX9876" to "AD-HDFCBK",
            "Rs.500.00 debited from your A/c XX4321 to ICICI Bank and Axis Bank" to "+919876543210",
            "Rs.500.00 credited to your APGBank A/c XX1001 from HDFC Bank A/c XX9999" to "+919876543210"
        )
        for ((body, sender) in cases) {
            val viaCanonicalForward = AccountIdentityExtractor.resolveInstitutionFromText(body, sender, reverseRegistry = false)
            val viaCanonicalReverse = AccountIdentityExtractor.resolveInstitutionFromText(body, sender, reverseRegistry = true)
            assertEquals("Order independence violated for: $body ($sender)", viaCanonicalForward.institutionId, viaCanonicalReverse.institutionId)
            assertEquals("Conflict flag order independence violated for: $body", viaCanonicalForward.hasConflict, viaCanonicalReverse.hasConflict)
        }
    }

    // =========================================================================
    // AID-002: Unified Institution Registry Agreement (10 tests)
    // =========================================================================

    @Test
    fun aid002_01_extractorAndIdentityAgreeOnIppbToHdfc() {
        val body = "Rs.500.00 debited from A/c XX4321 transferred to HDFC Bank A/c XX9999 -IPPB"
        val sender = "AD-IPPB"
        val structBank = StructuredTransactionExtractor.extractBank(body, sender)
        val validated = extractCandidate(body, sender)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, sender)
        assertEquals("IPPB", structBank)
        assertEquals("ippb", identity.institutionId)
        assertEquals(structBank, identity.institutionName)
    }

    @Test
    fun aid002_02_extractorAndIdentityAgreeOnApgb() {
        val body = "Rs.250.00 debited from your A/c XX1122 to merchant@okhdfcbank -APGBank"
        val sender = "VK-APGB"
        val structBank = StructuredTransactionExtractor.extractBank(body, sender)
        val validated = extractCandidate(body, sender)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, sender)
        assertEquals("APGBank", structBank)
        assertEquals("apgb", identity.institutionId)
    }

    @Test
    fun aid002_03_extractorAndIdentityAgreeOnSbiWithHdfcBeneficiary() {
        val body = "Your A/c XX3344 debited Rs.1000 transferred to HDFC A/c XX8888"
        val sender = "AD-SBIINB"
        val structBank = StructuredTransactionExtractor.extractBank(body, sender)
        val validated = extractCandidate(body, sender)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, sender)
        assertEquals("SBI", structBank)
        assertEquals("sbi", identity.institutionId)
    }

    @Test
    fun aid002_04_extractorIgnoresBeneficiaryBankWithoutSender() {
        val body = "Rs.500.00 debited from A/c XX4321 transferred to HDFC Bank A/c XX9999"
        val structBank = StructuredTransactionExtractor.extractBank(body, "+919876543210")
        val textBank = AccountIdentityExtractor.extractBankFromText(body)
        assertNull("extractBank must ignore beneficiary bank", structBank)
        assertNull("extractBankFromText must ignore beneficiary bank", textBank)
    }

    @Test
    fun aid002_05_extractorReturnsNullOnConflict() {
        val body = "Rs.500.00 debited from your SBI A/c XX1234 Ref 1234567890"
        val structBank = StructuredTransactionExtractor.extractBank(body, "AD-HDFCBK")
        assertNull("Contradictory sender and owner bank must return null", structBank)
    }

    @Test
    fun aid002_06_extractorIgnoresPackageNamesAsSender() {
        val body = "Rs.500.00 debited from A/c XX1234 to Store"
        val structBank = StructuredTransactionExtractor.extractBank(body, "com.hdfc.bank")
        assertNull("Android package name must not infer bank", structBank)
    }

    @Test
    fun aid002_07_extractorPreservesCanonicalNameForAllLegacyCodes() {
        val body = "Rs.100.00 debited from A/c XX1234 -IPBMSG"
        assertEquals("IPPB", StructuredTransactionExtractor.extractBank(body))

        val body2 = "Rs.100.00 debited from A/c XX1234 -APGB"
        assertEquals("APGBank", StructuredTransactionExtractor.extractBank(body2))
    }

    @Test
    fun aid002_08_extractorIgnoresNoiseHyphenTokens() {
        assertNull(StructuredTransactionExtractor.extractBank("Paid Rs.500 to Swiggy -Team"))
        assertNull(StructuredTransactionExtractor.extractBank("Rs.500 debited thru UPI Ref 123456789"))
        assertNull(StructuredTransactionExtractor.extractBank("Alert via https://example.com/HDFC-Bank"))
    }

    @Test
    fun aid002_09_extractorAndIdentityAgreeOnPaymentsBanks() {
        val body = "Rs.300.00 debited from Paytm Payments Bank A/c XX1234 balance Rs.500"
        val structBank = StructuredTransactionExtractor.extractBank(body, "AD-PAYTMB")
        val validated = extractCandidate(body, "AD-PAYTMB")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-PAYTMB")
        assertEquals("Paytm Payments Bank", structBank)
        assertEquals("paytmpb", identity.institutionId)
        assertEquals(InstrumentType.BANK_ACCOUNT, identity.instrumentType)
    }

    @Test
    fun aid002_10_extractBankFromTextIgnoresPspAndIfsc() {
        assertNull(AccountIdentityExtractor.extractBankFromText("Paid Rs.200 to shop@okhdfcbank"))
        assertNull(AccountIdentityExtractor.extractBankFromText("IMPS Ref 123 IFSC HDFC0001234"))
        assertNull(AccountIdentityExtractor.extractBankFromText("Transferred to HDFC Bank A/c XX9999"))
    }

    // =========================================================================
    // AID-003: Strict Digital Wallet Ownership Policy (14 tests)
    // =========================================================================

    @Test
    fun aid003_01_phonePeUpiAppPaymentDoesNotCreateWallet() {
        val body = "Rs.250.00 paid via PhonePe to Cafe Ref 112233445566"
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        assertNotEquals(InstrumentType.WALLET, identity.instrumentType)
    }

    @Test
    fun aid003_02_phonePePromotionalCashbackMentionDoesNotCreateWallet() {
        val body = "Get Rs.50 cashback in your PhonePe Wallet on your next recharge!"
        assertNull(WalletProviderRegistry.findConfirmedWalletTransaction(body, "VM-PHONEPE"))
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.CREDIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        assertNotEquals(InstrumentType.WALLET, identity.instrumentType)
    }

    @Test
    fun aid003_03_phonePeGenericBalanceInquiryDoesNotCreateWallet() {
        val body = "Your PhonePe balance is Rs.0.00. Link your bank account to pay!"
        assertNull(WalletProviderRegistry.findConfirmedWalletTransaction(body, "VM-PHONEPE"))
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.UNKNOWN)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        assertNotEquals(InstrumentType.WALLET, identity.instrumentType)
    }

    @Test
    fun aid003_04_phonePeScratchCardRewardDoesNotCreateWallet() {
        val body = "Congrats! You won a reward credited as PhonePe gift card offer. Claim now!"
        assertNull(WalletProviderRegistry.findConfirmedWalletTransaction(body, "VM-PHONEPE"))
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.CREDIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        assertNotEquals(InstrumentType.WALLET, identity.instrumentType)
    }

    @Test
    fun aid003_05_genuinePhonePeWalletDebitIsDetectedAtMediumConfidence() {
        val body = "Paid Rs 150 to Starbucks using PhonePe Wallet"
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        assertEquals(InstrumentType.WALLET, identity.instrumentType)
        assertEquals("phonepe", identity.institutionId)
        assertEquals("PhonePe Wallet", identity.institutionName)
        assertEquals("SMS-inferred wallet must be MEDIUM, never auto HIGH", IdentityConfidence.MEDIUM, identity.confidence)
    }

    @Test
    fun aid003_06_genuinePhonePeWalletCreditTopUpIsDetectedAtMediumConfidence() {
        val body = "Rs.500.00 added to your PhonePe Wallet. Ref 99887766"
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.CREDIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        assertEquals(InstrumentType.WALLET, identity.instrumentType)
        assertEquals("phonepe", identity.institutionId)
        assertEquals(IdentityConfidence.MEDIUM, identity.confidence)
    }

    @Test
    fun aid003_07_genuinePaytmWalletDebitDetectedAtMediumConfidence() {
        val body = "Debited Rs. 40 from your Paytm Wallet at Store"
        val validated = syntheticCandidate(body, "VK-PAYTM", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VK-PAYTM")
        assertEquals(InstrumentType.WALLET, identity.instrumentType)
        assertEquals("paytm", identity.institutionId)
        assertEquals(IdentityConfidence.MEDIUM, identity.confidence)
    }

    @Test
    fun aid003_08_genuineAmazonPayBalanceDebitDetectedAtMediumConfidence() {
        val body = "Paid Rs. 299 from your Amazon Pay balance to Uber"
        val validated = syntheticCandidate(body, "AX-AMAZON", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AX-AMAZON")
        assertEquals(InstrumentType.WALLET, identity.instrumentType)
        assertEquals("amazon_pay", identity.institutionId)
        assertEquals(IdentityConfidence.MEDIUM, identity.confidence)
    }

    @Test
    fun aid003_09_smsInferredWalletIsNotAutoRegisteredInRegistry() = runBlocking {
        val body = "Paid Rs 150 to Starbucks using PhonePe Wallet"
        val validated = syntheticCandidate(body, "VM-PHONEPE", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "VM-PHONEPE")
        val synced = synchronizer.synchronize(identity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        assertNull("SMS-inferred MEDIUM wallet must NOT auto-register without user confirmation", synced)
        assertEquals(0, repository.getCount())
    }

    @Test
    fun aid003_10_paytmPaymentsBankNeverBecomesWallet() {
        val body = "Rs.1000.00 debited from Paytm Payments Bank A/c XX4455. Available balance Rs.5000. Paytm Wallet not used."
        val validated = syntheticCandidate(body, "AD-PAYTMB", TransactionDirection.DEBIT, accountSuffix = "4455")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-PAYTMB")
        assertEquals(InstrumentType.BANK_ACCOUNT, identity.instrumentType)
        assertEquals("paytmpb", identity.institutionId)
    }

    @Test
    fun aid003_11_airtelPaymentsBankNeverBecomesWallet() {
        val body = "Rs.500.00 debited from Airtel Payments Bank A/c XX6677. Avl balance Rs.2000"
        val validated = syntheticCandidate(body, "AD-AIRTELPB", TransactionDirection.DEBIT, accountSuffix = "6677")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-AIRTELPB")
        assertEquals(InstrumentType.BANK_ACCOUNT, identity.instrumentType)
        assertEquals("airtelpb", identity.institutionId)
    }

    @Test
    fun aid003_12_ippbNeverBecomesWallet() {
        val body = "Rs.300.00 paid from India Post Payments Bank A/c XX8899 using PhonePe Wallet link"
        val validated = syntheticCandidate(body, "AD-IPPB", TransactionDirection.DEBIT, accountSuffix = "8899")
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertEquals(InstrumentType.BANK_ACCOUNT, identity.instrumentType)
        assertEquals("ippb", identity.institutionId)
    }

    @Test
    fun aid003_13_walletMatcherDoesNotMatchPromoTextEvenIfWalletRegistered() {
        repository.upsert(WalletProviderRegistry.createWalletAccount("phonepe"))
        val promoCand = StructuredTransactionCandidate(
            sourceNotificationKey = "promo_w1",
            packageName = "com.phonepe.app",
            postTime = 1766000000000L,
            rawContent = "Get Rs.50 cashback in your PhonePe Wallet today!"
        )
        assertEquals(KnownFinancialAccountMatchResult.NoAccountData, matcher.match(promoCand))
    }

    @Test
    fun aid003_14_userConfirmedWalletIsPreserved() {
        val wallet = WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED)
        repository.upsert(wallet)
        val debitCand = StructuredTransactionCandidate(
            sourceNotificationKey = "tx_w1",
            packageName = "com.phonepe.app",
            postTime = 1766000000000L,
            rawContent = "Paid Rs 250 using PhonePe Wallet at Store"
        )
        val match = matcher.match(debitCand)
        assertTrue(match is KnownFinancialAccountMatchResult.Matched)
        assertEquals("phonepe_wallet", (match as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    // =========================================================================
    // AID-004: Safe Suffix Binding, Collisions & Registration Guards (14 tests)
    // =========================================================================

    @Test
    fun aid004_01_multiSuffixDebitBindsOwnerFromSuffixNotBeneficiaryToSuffix() {
        val body = "Rs.1000.00 transferred to beneficiary A/c XX9999 from your A/c XX1234 Ref 1234567890"
        val validated = syntheticCandidate(body, "AD-IPPB", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertEquals("1234", identity.accountSuffix)
        assertEquals("ippb", identity.institutionId)
    }

    @Test
    fun aid004_02_multiSuffixCreditBindsOwnerToSuffixNotRemitterFromSuffix() {
        val body = "Rs.2000.00 received from A/c XX8888 and credited to your A/c XX4321 Ref 1234567890"
        val validated = syntheticCandidate(body, "AD-SBIINB", TransactionDirection.CREDIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-SBIINB")
        assertEquals("4321", identity.accountSuffix)
        assertEquals("sbi", identity.institutionId)
    }

    @Test
    fun aid004_03_multiSuffixWithoutClearOwnerMarksAmbiguousAndNotHigh() {
        val body = "Transfer Rs.500.00 between A/c XX1111 and A/c XX2222 Ref 556677889900"
        val validated = syntheticCandidate(body, "AD-SBIINB", TransactionDirection.UNKNOWN)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-SBIINB")
        assertNotEquals("Ambiguous multi-suffix must not be HIGH", IdentityConfidence.HIGH, identity.confidence)
        assertTrue(identity.evidenceSource?.contains("SUFFIX_AMBIGUOUS") == true)
    }

    @Test
    fun aid004_04_sameSuffixDifferentBanksRemainSeparateInMatcher() {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "5566", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "5566", InstrumentType.BANK_ACCOUNT))

        val noBank = matcher.match(suffix = "5566", instrumentType = InstrumentType.BANK_ACCOUNT, institutionId = null)
        assertTrue(noBank is KnownFinancialAccountMatchResult.Ambiguous)

        val ippbOnly = matcher.match(suffix = "5566", instrumentType = InstrumentType.BANK_ACCOUNT, institutionId = "ippb")
        assertTrue(ippbOnly is KnownFinancialAccountMatchResult.Matched)
        assertEquals("ippb_bank_account_5566", (ippbOnly as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    @Test
    fun aid004_05_conflictingInstitutionNeverFallsBackToLoneSuffixAccount() {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "5566", InstrumentType.BANK_ACCOUNT))
        val result = matcher.match(suffix = "5566", instrumentType = InstrumentType.BANK_ACCOUNT, institutionId = "hdfc")
        assertEquals(KnownFinancialAccountMatchResult.Unmatched, result)
    }

    @Test
    fun aid004_06_liveCandidateWithBeneficiaryBankDoesNotMismatchRegisteredOwnerAccount() {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "5566", InstrumentType.BANK_ACCOUNT))
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "live_benef_1",
            packageName = "AD-IPPB",
            postTime = 1766000000000L,
            amount = 500.0,
            direction = TransactionDirection.DEBIT,
            accountSuffix = "5566",
            rawContent = "Rs.500.00 debited from A/c XX5566 transferred to HDFC Bank A/c XX9999"
        )
        val match = matcher.match(cand)
        assertTrue("Expected Matched IPPB 5566, got $match", match is KnownFinancialAccountMatchResult.Matched)
        assertEquals("ippb_bank_account_5566", (match as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    @Test
    fun aid004_07_liveCandidateWithConflictingSenderAndBodyDoesNotAutoLink() {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "5566", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "5566", InstrumentType.BANK_ACCOUNT))
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "live_conf_1",
            packageName = "AD-HDFCBK",
            postTime = 1766000000000L,
            amount = 500.0,
            direction = TransactionDirection.DEBIT,
            accountSuffix = "5566",
            rawContent = "Rs.500.00 debited from your IPPB A/c XX5566 at Store"
        )
        val match = matcher.match(cand)
        assertTrue("Conflicting institution must NOT silently pick one account, got $match", match !is KnownFinancialAccountMatchResult.Matched)
    }

    @Test
    fun aid004_08_synchronizerRejectsConflictingIdentity() = runBlocking {
        val conflictIdentity = FinancialAccountIdentity(
            institutionId = null,
            institutionName = null,
            accountSuffix = "5566",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.LOW,
            evidenceSource = "bank=CONFLICT;suffix=BODY_ACCOUNT"
        )
        val synced = synchronizer.synchronize(conflictIdentity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        assertNull("Conflicting identity must NOT auto-register an account", synced)
        assertEquals(0, repository.getCount())
    }

    @Test
    fun aid004_09_synchronizerRejectsAmbiguousSuffixIdentity() = runBlocking {
        val ambigIdentity = FinancialAccountIdentity(
            institutionId = "sbi",
            institutionName = "SBI",
            accountSuffix = "1111",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.LOW,
            evidenceSource = "bank=SENDER_HEADER;suffix=SUFFIX_AMBIGUOUS"
        )
        val synced = synchronizer.synchronize(ambigIdentity, AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        assertNull("Ambiguous suffix identity must NOT auto-register an account", synced)
        assertEquals(0, repository.getCount())
    }

    @Test
    fun aid004_10_userConfirmedAccountNeverDowngradedByHistoricalScan() = runBlocking {
        val userAcct = KnownFinancialAccount.create(
            institutionId = "ippb",
            institutionName = "IPPB",
            accountSuffix = "5566",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        repository.upsert(userAcct)
        synchronizer.synchronize(
            FinancialAccountIdentity(
                institutionId = "ippb",
                institutionName = "IPPB",
                accountSuffix = "5566",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.MEDIUM,
                evidenceSource = "bank=SENDER_HEADER;suffix=BODY_ACCOUNT"
            ),
            AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
        )
        val persisted = repository.getById("ippb_bank_account_5566")!!
        assertEquals(AccountSource.USER_CONFIRMED, persisted.source)
        assertEquals(IdentityConfidence.HIGH, persisted.confidence)
    }

    @Test
    fun aid004_11_cardAndBankWithSameSuffixStayStrictlySeparate() {
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.CARD))

        val cardMatch = matcher.match(suffix = "4321", instrumentType = InstrumentType.CARD, institutionId = "sbi")
        assertTrue(cardMatch is KnownFinancialAccountMatchResult.Matched)
        assertEquals("sbi_card_4321", (cardMatch as KnownFinancialAccountMatchResult.Matched).account.id)

        val bankMatch = matcher.match(suffix = "4321", instrumentType = InstrumentType.BANK_ACCOUNT, institutionId = "sbi")
        assertTrue(bankMatch is KnownFinancialAccountMatchResult.Matched)
        assertEquals("sbi_bank_account_4321", (bankMatch as KnownFinancialAccountMatchResult.Matched).account.id)
    }

    @Test
    fun aid004_12_cardBillRepaymentUsesFundingBankNotDestinationCardBank() {
        val body = "Rs.5000.00 debited from your SBI A/c XX4321 towards your HDFC credit card XX9999 payment"
        val validated = syntheticCandidate(
            body = body,
            sender = "AD-SBIINB",
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            cardSuffix = "9999"
        )
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-SBIINB")
        assertEquals("sbi", identity.institutionId)
        assertEquals("4321", identity.accountSuffix)
        assertEquals(InstrumentType.BANK_ACCOUNT, identity.instrumentType)
    }

    @Test
    fun aid004_13_unknownBankWithValidSuffixStillPreservesTransactionIdentityForReview() {
        val body = "Rs.750.00 debited from A/c XX6789 to Cafe Ref 112233445566"
        val validated = extractCandidate(body, "+919876543210")
        assertEquals(750.0, validated.candidate.amount ?: 0.0, 0.001)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "+919876543210")
        assertNull(identity.institutionId)
        assertEquals("6789", identity.accountSuffix)
        assertEquals(IdentityConfidence.MEDIUM, identity.confidence)
    }

    @Test
    fun aid004_14_maskedRefOrOtpNumberNeverBecomesAccountSuffix() {
        val body = "Rs.300.00 debited from your account. Ref XX9876 OTP **4321 Mobile ******8713"
        val validated = syntheticCandidate(body, "AD-IPPB", TransactionDirection.DEBIT)
        val identity = AccountIdentityExtractor.extractIdentity(validated, body, "AD-IPPB")
        assertNull("Ref/OTP/Mobile masks must never become account suffix", identity.accountSuffix)
        assertEquals("ippb", identity.institutionId)
    }
}
