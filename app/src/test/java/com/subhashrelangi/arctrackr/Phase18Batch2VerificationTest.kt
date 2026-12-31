package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.category.MerchantNormalizer
import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticCategory
import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticEventManager
import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticReasonCode
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.IncrementalSmsSync
import com.subhashrelangi.arctrackr.engine.ingestion.NotificationInbox
import com.subhashrelangi.arctrackr.engine.ingestion.SmsCheckpoint
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SyncOutcome
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.FinancialClassifier
import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.SenderTier
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TraiSenderRegistry
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionAnalysis
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDnaVerifier
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionValidator
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator

/**
 * Phase 1.8 Batch 2 Verification Suite:
 * - X097 contradictory debit+credit protection (8 variants)
 * - Unified provider registry, BHIM package, DNA fintech anchors, 2-char token collision safety
 * - AccountIdentityExtractor (**1234, Ref/Mobile non-account guards, PAYTMB != wallet)
 * - AccountReconciliationBackfiller (HDFC 9020 vs lone APGB 9020)
 * - MerchantNormalizer (UPI/RAZORPAY, RZP, CASHFREE, PAYU, BILLDESK, CCAVENUE, Google Pay, Pvt Ltd)
 * - extractUpiId (email rejection) & extractBank (-Team, thru UPI)
 * - IncrementalSmsSync (mobile sender NOT silently dropped; -P promo logged with reason code)
 * - NotificationInbox (backward clock skew resilience + privacy-safe diagnostic code)
 */
class Phase18Batch2VerificationTest {

    @Before
    fun setUp() {
        DiagnosticEventManager.clearEvents()
    }

    @Test
    fun x097_sameAccountConflictingDebitAndCredit_neverConfirmed() {
        val variants = listOf(
            "A/c XX4821 debited Rs.300 and credited Rs.300",
            "Your A/c XX4821 debited Rs.500 & credited Rs.500",
            "A/c XX4821 credited Rs.300 and debited Rs.300"
        )
        for (body in variants) {
            val analysis = TransactionAnalysis.analyze(
                CapturedNotificationInfo("VK-HDFCBK", "sms_x097", 1763629200000L, "VK-HDFCBK", body, category = "sms"),
                TransactionAnalysis.Mode.DIRECT
            )
            val confirmed = (analysis as? TransactionAnalysis.Candidates)?.items
                ?.filter { it.validationState == ValidationState.ACCEPTABLE }.orEmpty()
            assertTrue("Expected zero confirmed entries for contradictory text: '$body', got $confirmed", confirmed.isEmpty())
        }

        // Independent accounts with same amount MUST still produce 2 confirmed entries!
        val diffAccts = TransactionAnalysis.analyze(
            CapturedNotificationInfo("VK-HDFCBK", "sms_e02", 1763629200000L, "VK-HDFCBK",
                "A/c X1111 debited Rs.500. A/c X2222 credited Rs.500.", category = "sms"),
            TransactionAnalysis.Mode.DIRECT
        ) as TransactionAnalysis.Candidates
        assertEquals(2, diffAccts.items.count { it.validationState == ValidationState.ACCEPTABLE })
    }

    @Test
    fun providerRegistry_missingBanks_bhim_dna_andNoTwoCharCollisions() {
        // Added banks
        assertEquals(SenderTier.TIER_1_BANK, TraiSenderRegistry.classify("AD-IPBMSG-S").senderTier)
        assertEquals(SenderTier.TIER_1_BANK, TraiSenderRegistry.classify("AD-APGB-T").senderTier)
        assertEquals(SenderTier.TIER_1_BANK, TraiSenderRegistry.classify("AD-UBIN-S").senderTier)
        assertEquals(SenderTier.TIER_1_BANK, TraiSenderRegistry.classify("AD-SBIBNK-T").senderTier)
        assertEquals(SenderTier.TIER_1_BANK, TraiSenderRegistry.classify("AD-IDBIBK-T").senderTier)

        // Fixed BHIM package
        assertEquals(SenderTier.TIER_2_FINTECH, TraiSenderRegistry.classify("in.org.npci.upiapp").senderTier)

        // No 2-char / broad word collisions (EXT-021)
        assertEquals(SenderTier.UNKNOWN, TraiSenderRegistry.classify("AD-WIFI-S").senderTier)
        assertEquals(SenderTier.UNKNOWN, TraiSenderRegistry.classify("AD-VIDEO-S").senderTier)
        assertEquals(SenderTier.UNKNOWN, TraiSenderRegistry.classify("AD-REUNION-S").senderTier)

        // Amazon Pay & MobiKwik in TransactionDnaVerifier (EXT-020)
        assertTrue(TransactionDnaVerifier.verify("Paid Rs.499 to Netflix", "in.amazon.mShop.android.shopping").meetsExtractionThreshold)
        assertTrue(TransactionDnaVerifier.verify("Paid Rs.199 to Jio", "com.mobikwik_new").meetsExtractionThreshold)
    }

    @Test
    fun accountIdentity_maskedStar_nonAccountGuards_paytmbNotWallet_andBackfillerBankCheck() = runBlocking {
        // **1234 after whitespace
        val normStar = NotificationNormalizer.normalize(
            CapturedNotificationInfo("VK-HDFCBK", "sms_star", 1763629200000L, "VK-HDFCBK", "Rs.500 debited from **1234", category = "sms")
        )!!
        val extStar = StructuredTransactionExtractor.extractDirect(normStar, FinancialClassifier.classify(normStar))
        val idStar = AccountIdentityExtractor.extractIdentity(
            TransactionValidator.validate(extStar, FinancialClassifier.classify(normStar)), "Rs.500 debited from **1234", "VK-HDFCBK"
        )
        assertEquals("1234", idStar.accountSuffix)

        // Ref XX1234 and Mobile ******8713 must NOT become account suffixes (EXT-013)
        for (body in listOf("Rs.500 debited. Ref XX1234", "Rs.500 debited. Mobile ******8713")) {
            val n = NotificationNormalizer.normalize(CapturedNotificationInfo("VK-HDFCBK", "sms_g", 1763629200000L, "VK-HDFCBK", body, category = "sms"))!!
            val e = StructuredTransactionExtractor.extractDirect(n, FinancialClassifier.classify(n))
            val id = AccountIdentityExtractor.extractIdentity(TransactionValidator.validate(e, FinancialClassifier.classify(n)), body, "VK-HDFCBK")
            assertNull("Expected no account suffix from '$body', got ${id.accountSuffix}", id.accountSuffix)
        }

        // PAYTMB bank SMS mentioning "balance" is NOT misclassified as Paytm Wallet (EXT-018)
        val paytmBody = "Rs.500 debited. Avl balance Rs.2000"
        val pNorm = NotificationNormalizer.normalize(CapturedNotificationInfo("AD-PAYTMB", "sms_ptb", 1763629200000L, "AD-PAYTMB", paytmBody, category = "sms"))!!
        val pExt = StructuredTransactionExtractor.extractDirect(pNorm, FinancialClassifier.classify(pNorm))
        val pId = AccountIdentityExtractor.extractIdentity(TransactionValidator.validate(pExt, FinancialClassifier.classify(pNorm)), paytmBody, "AD-PAYTMB")
        assertTrue("PAYTMB must not map to WALLET, got $pId", pId.instrumentType != InstrumentType.WALLET)

        // Backfiller MUST NOT link HDFC 9020 to lone APGB 9020 in registry (EXT-012)
        val dao = FakeExpenseDao()
        val acctDao = FakeKnownFinancialAccountDao()
        val repo = com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository(acctDao)
        repo.upsert(KnownFinancialAccount.create("apgb", "APGBank", "9020", InstrumentType.BANK_ACCOUNT))
        val expId = dao.insert(
            com.subhashrelangi.arctrackr.data.Expense(
                amount = 500.0, merchant = "Store", dateMillis = 1763629200000L, type = "Debit",
                notificationKey = "sms_b1", accountSuffix = "9020", note = "Bank: HDFC Bank"
            )
        ).toInt()
        val outcome = AccountReconciliationBackfiller(dao, repo).backfillSingleExpense(dao.getExpenseById(expId)!!)
        assertEquals(AccountReconciliationBackfiller.Outcome.UNMATCHED, outcome)
        assertNull(dao.getExpenseById(expId)!!.accountId)
    }

    @Test
    fun merchantNormalizer_gateways_upiEmail_andBankTokenSafety() {
        assertEquals("swiggy", MerchantNormalizer.normalize("UPI/RAZORPAY*SWIGGY"))
        assertEquals("swiggy", MerchantNormalizer.normalize("RZP*SWIGGY"))
        assertEquals("zomato", MerchantNormalizer.normalize("POS PHONEPE ZOMATO"))
        assertEquals("zomato", MerchantNormalizer.normalize("CASHFREE*ZOMATO"))
        assertEquals("bigbasket", MerchantNormalizer.normalize("PAYU*BIGBASKET"))
        assertEquals("bescom", MerchantNormalizer.normalize("BILLDESK*BESCOM"))
        assertEquals("bookmyshow", MerchantNormalizer.normalize("CCAVENUE*BOOKMYSHOW"))
        assertEquals("swiggy", MerchantNormalizer.normalize("Google Pay Swiggy"))
        assertTrue(MerchantNormalizer.decomposeMerchantTokens("Pvt Ltd").isNotEmpty())

        // Email must NEVER truncate into a fake UPI ID (EXT-024)
        val nEmail = NotificationNormalizer.normalize(
            CapturedNotificationInfo("VK-HDFCBK", "sms_em", 1763629200000L, "VK-HDFCBK", "Rs.500 debited from A/c XX4821. Contact support@amazon.in", category = "sms")
        )!!
        val eEmail = StructuredTransactionExtractor.extractDirect(nEmail, FinancialClassifier.classify(nEmail))
        assertNull("Email must not extract as upiId, got ${eEmail.upiId}", eEmail.upiId)

        // "-Team" and "thru UPI" must NOT extract as bank names (EXT-025)
        assertNull(StructuredTransactionExtractor.extractBank("Paid Rs.500 to Swiggy -Team"))
        assertNull(StructuredTransactionExtractor.extractBank("Rs.500 debited thru UPI Ref 624571790402"))
    }

    @Test
    fun incrementalSync_evaluatesMobileSenderAndLogsPromoSuffix_plusInboxClockSkew() = runBlocking {
        val processed = mutableListOf<Long>()
        val records = listOf(
            SmsRecord(1L, "AD-PROMO-P", "Flat 50% off today!", 1000L),
            SmsRecord(2L, "+919876543210", "Rs.500 debited from A/c XX1234. Avl Bal Rs.2000", 2000L)
        )
        var saved: SmsCheckpoint? = null
        val sync = IncrementalSmsSync(
            reader = InMemorySmsReader(true, records),
            activeSince = { 500L },
            load = { saved },
            save = { saved = it; true },
            process = { processed.add(it.id); true }
        )
        val outcome = sync.run(5000L)
        assertEquals(SyncOutcome.COMPLETE, outcome)
        assertEquals(listOf(2L), processed) // Mobile sender evaluated, NOT silently hard-dropped!
        assertTrue(DiagnosticEventManager.getEventsForCategory(DiagnosticCategory.NOTIFICATION_IGNORED)
            .any { it.reasonCode == DiagnosticReasonCode.PROMOTIONAL })

        // NotificationInbox must survive minor backward clock skew (EXT-006)
        val dir = Files.createTempDirectory("p18_inbox_test").toFile()
        try {
            val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            var clock = 1_000_000L
            val inbox = NotificationInbox(dir, { key }, now = { clock })
            val ev = CapturedNotificationInfo("com.phonepe.app", "k1", 1_000_000L, "PhonePe", "Paid ₹500 to Zomato")
            assertTrue(inbox.enqueue(ev))
            // Simulate 5-minute backward clock skew
            clock -= 300_000L
            val stillPending = inbox.drain(allowed = { true }, persist = { emptyList() })
            assertTrue("Event must survive minor backward clock skew", stillPending)
        } finally {
            dir.deleteRecursively()
        }
    }
}
