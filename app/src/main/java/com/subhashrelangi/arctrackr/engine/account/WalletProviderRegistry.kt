package com.subhashrelangi.arctrackr.engine.account

import android.content.Context
import android.content.pm.PackageManager
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount

/**
 * Representation of a supported digital wallet or payment app provider.
 */
data class WalletProvider(
    val id: String,
    val canonicalName: String,
    val packageName: String,
    val keywords: List<String>,
    val senderTokens: List<String>
)

/**
 * Industrial registry for digital wallets and liquid cash instruments.
 *
 * Guarantees:
 * 1. Digital wallets have a single instance per payment provider (no arbitrary suffixes needed).
 * 2. Installed payment apps (PhonePe, Paytm, Google Pay, Amazon Pay, etc.) can be detected on-device.
 * 3. Liquid Cash is modeled as a first-class, zero-input account ("cash_liquid").
 * 4. Deterministic canonical IDs: "${providerId}_wallet" for wallets, "cash_liquid" for cash.
 */
object WalletProviderRegistry {

    val PHONEPE = WalletProvider(
        id = "phonepe",
        canonicalName = "PhonePe Wallet",
        packageName = "com.phonepe.app",
        keywords = listOf("phonepe wallet", "phonepe gift card", "phonepe balance"),
        senderTokens = listOf("PHONEPE", "PHNPE")
    )

    val PAYTM = WalletProvider(
        id = "paytm",
        canonicalName = "Paytm Wallet",
        packageName = "net.one97.paytm",
        keywords = listOf("paytm wallet", "paytm balance"),
        senderTokens = listOf("PAYTM", "PYTM")
    )

    val AMAZON_PAY = WalletProvider(
        id = "amazon_pay",
        canonicalName = "Amazon Pay Balance",
        packageName = "in.amazon.mShop.android.shopping",
        keywords = listOf("amazon pay balance", "amazon pay wallet", "amazon balance", "amazon gift card"),
        senderTokens = listOf("AMAZON", "AMZPAY")
    )

    val GPAY = WalletProvider(
        id = "gpay",
        canonicalName = "Google Pay Balance",
        packageName = "com.google.android.apps.nbu.paisa.user",
        keywords = listOf("google pay balance", "gpay wallet", "gpay balance"),
        senderTokens = listOf("GOOGLE", "GOOGPAY")
    )

    val MOBIKWIK = WalletProvider(
        id = "mobikwik",
        canonicalName = "MobiKwik Wallet",
        packageName = "com.mobikwik_new",
        keywords = listOf("mobikwik wallet", "mobikwik balance"),
        senderTokens = listOf("MBKWIK", "MOBIKWIK")
    )

    val CRED = WalletProvider(
        id = "cred",
        canonicalName = "CRED Balance",
        packageName = "com.dreamplug.androidapp",
        keywords = listOf("cred balance", "cred cash", "cred wallet"),
        senderTokens = listOf("CRED")
    )

    private val ALL_PROVIDERS = listOf(
        PHONEPE,
        PAYTM,
        AMAZON_PAY,
        GPAY,
        MOBIKWIK,
        CRED
    )

    fun getAllSupportedWallets(): List<WalletProvider> = ALL_PROVIDERS

    /**
     * Inspects device packages to determine which supported payment apps are installed.
     */
    fun getInstalledWallets(context: Context): List<WalletProvider> {
        val pm = context.packageManager
        return ALL_PROVIDERS.filter { provider ->
            isPackageInstalled(pm, provider.packageName)
        }
    }

    /**
     * Checks if a specific payment app package is installed on the device.
     */
    fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean {
        return try {
            pm.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Finds a registered wallet provider by its canonical ID.
     */
    fun getProviderById(id: String): WalletProvider? {
        val clean = id.trim().lowercase()
        return ALL_PROVIDERS.firstOrNull { it.id == clean }
    }

    private val PROMO_WALLET_EXCLUSIONS = Regex(
        """(?i)\b(?:get\s+(?:rs\.?|inr|₹)?\s*\d+|earn\s+|win\s+|won\s+|claim\s+|cashback\s+(?:in|to|offer)|offer\b|reward\b|scratch\s*card|referral|coupon|promo|voucher\s+code|link\s+your\s+bank|check\s+your\b|add\s+money\b|not\s+used|balance\s+(?:is|rs\.?|inr|₹))\b"""
    )

    private val FAILED_WALLET_EXCLUSIONS = Regex(
        """(?i)\b(?:failed|failure|declined|unsuccessful|rejected|cancelled|canceled|not\s+completed|could\s+not\s+be\s+processed|pending)\b"""
    )

    private val PAYMENTS_BANK_EXCLUSIONS = Regex(
        """(?i)\b(?:paytm\s*payments?\s*bank|airtel\s*payments?\s*bank|india\s*post\s*payments?\s*bank|jio\s*payments?\s*bank)\b"""
    )

    private val WALLET_DEBIT_VERBS = Regex(
        """(?i)\b(?:debited|deducted|paid|spent|used|redeemed|sent|transferred|charged|payment\s+of)\b"""
    )

    private val WALLET_CREDIT_VERBS = Regex(
        """(?i)\b(?:credited|added|loaded|topped\s*up|top[-\s]*up|refunded|deposited|received)\b"""
    )

    // Split into sentences/clauses preserving currency abbreviations ("Rs.500", "INR.700", "Re.100"),
    // decimal amounts ("250.50"), Indian comma formatting ("1,250.75"), and numeric labels ("no.123", "ref.456"),
    // while correctly splitting digit-ending sentences ("Rs.500. PhonePe Wallet") and independent comma clauses.
    private val CLAUSE_SPLIT_REGEX = Regex(
        """(?<!\bRs)(?<!\bRe)(?<!\bINR)(?<!\bno)(?<!\bref)(?<!\bamt)(?<!\bSr)(?<!\bDr)(?<!\bMr)\.(?!\d)|[\n;!?]+|,(?!\d)""",
        RegexOption.IGNORE_CASE
    )

    // Matches non-transactional balance-display snippets (e.g. "phonepe wallet balance: rs.100",
    // "paytm wallet balance 90", "wallet available") when they are NOT part of a debit/credit action.
    private val STATIC_BALANCE_DISPLAY_REGEX = Regex(
        """(?i)\b(?:wallet|gift\s*card|pay\s*balance|balance)\s*(?:balance\s*)?(?:is\b|[:=\-])|\bwallet\s+available\b|\bavailable\s+balance\b|\bavl\.?\s*bal(?:ance)?\b"""
    )

    private val VERB_GOVERNED_WALLET_REGEX = Regex(
        """(?i)(?:\b(?:debited|deducted|paid|spent|used|redeemed|sent|transferred|charged)\s+(?:from|via|using|through|in|on)\s+(?:your\s+)?[^.;,!?]{0,25}\b(?:wallet|gift\s*card|pay\s*balance)\b|\b(?:credited|added|loaded|topped\s*up|top[-\s]*up|refunded|deposited|received)\s+(?:to|into|in)\s+(?:your\s+)?[^.;,!?]{0,25}\b(?:wallet|gift\s*card|pay\s*balance)\b|\b(?:wallet|gift\s*card|pay\s*balance)\b\s+(?:has\s+been\s+|was\s+|is\s+)?(?:debited|deducted|credited|loaded|topped\s*up|refunded|charged|used)\b)"""
    )

    /**
     * Strictly matches a genuine stored-value digital wallet TRANSACTION (AID-003, Phase 1.10.1.1 Finding D,
     * Phase 1.10.2 Batch 1 sentence/clause boundary hardening).
     *
     * Requires the transaction action verb AND stored-value wallet phrase to be semantically
     * associated inside the SAME clause/sentence (never stitched across unrelated sentences,
     * including sentences ending in numeric amounts like "Paid Rs.500. PhonePe Wallet balance: Rs.100.").
     * Rejects:
     * - Payments banks (PAYTMB, AIRTELPB, IPPB, JIOPAY)
     * - Failed, declined, cancelled, rejected, or pending wallet payments
     * - UPI app-only mentions (e.g. "paid via PhonePe" without "wallet"/"gift card"/"pay balance")
     * - Promotional / cashback / reward / offer / referral / "check your" / "add money" mentions
     * - Generic balance inquiries ("Your PhonePe balance is Rs.0.00", "Paytm Wallet balance: 90")
     */
    fun findConfirmedWalletTransaction(
        text: String,
        sender: String? = null
    ): WalletProvider? {
        if (text.isBlank()) return null

        val upperSender = sender?.uppercase() ?: ""
        if (upperSender.contains("PAYTMB") || upperSender.contains("AIRTELPB") ||
            upperSender.contains("IPPB") || upperSender.contains("JIOPAY")
        ) {
            return null
        }

        val lowerText = text.lowercase()
        if (PAYMENTS_BANK_EXCLUSIONS.containsMatchIn(lowerText)) {
            return null
        }

        val clauses = CLAUSE_SPLIT_REGEX.split(lowerText)
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        for (clause in clauses) {
            if (FAILED_WALLET_EXCLUSIONS.containsMatchIn(clause)) continue
            if (PROMO_WALLET_EXCLUSIONS.containsMatchIn(clause)) continue

            val hasTxAction = WALLET_DEBIT_VERBS.containsMatchIn(clause) ||
                WALLET_CREDIT_VERBS.containsMatchIn(clause)
            if (!hasTxAction) continue

            // Guard against static balance displays sharing a clause with an unrelated payment verb
            // unless the wallet phrase is explicitly governed by the transaction verb itself.
            if (STATIC_BALANCE_DISPLAY_REGEX.containsMatchIn(clause) &&
                !VERB_GOVERNED_WALLET_REGEX.containsMatchIn(clause)
            ) {
                continue
            }

            // 1. Explicit stored-value wallet phrase in the SAME clause as the transaction verb
            for (provider in ALL_PROVIDERS) {
                if (provider.keywords.any { kw -> clause.contains(kw) }) {
                    return provider
                }
            }

            // 2. Recognized wallet sender + explicit stored-value noun + tx action in the SAME clause
            if (!sender.isNullOrBlank() && !sender.contains('.')) {
                val cleanSender = sender.substringAfter("-").substringBefore("-").trim().uppercase()
                for (provider in ALL_PROVIDERS) {
                    if (provider.senderTokens.any { cleanSender == it || (it.length >= 4 && cleanSender.contains(it)) }) {
                        val hasStoredValueNoun = clause.contains("wallet") ||
                            clause.contains("gift card") ||
                            clause.contains("pay balance")
                        if (hasStoredValueNoun) {
                            return provider
                        }
                    }
                }
            }
        }

        return null
    }

    /**
     * Matches text or sender tokens against known wallet providers ONLY when explicit
     * stored-value wallet transaction evidence exists (delegates to [findConfirmedWalletTransaction]).
     */
    fun findProviderFromText(text: String, sender: String? = null): WalletProvider? =
        findConfirmedWalletTransaction(text, sender)

    /**
     * Normalizes a wallet provider ID, canonical name, or keyword to its canonical provider ID
     * (e.g. "PhonePe Wallet" -> "phonepe", "paytm_wallet" -> "paytm").
     * Falls back to a safe lowercase underscore slug for custom user-entered wallet names.
     */
    fun normalizeProviderId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim()
        val spaced = clean.replace(Regex("[_\\-.]+"), " ").replace(Regex("\\s+"), " ").trim()
        val withoutWalletSuffix = spaced.replace(Regex("(?i)\\s+(?:wallet|balance)$"), "").trim()

        val exact = getAllSupportedWallets().firstOrNull { p ->
            p.id.equals(clean, ignoreCase = true) ||
                p.id.equals(spaced.replace(" ", "_"), ignoreCase = true) ||
                p.canonicalName.equals(spaced, ignoreCase = true) ||
                p.id.equals(withoutWalletSuffix.replace(" ", "_"), ignoreCase = true) ||
                p.senderTokens.any { it.equals(withoutWalletSuffix, ignoreCase = true) } ||
                p.keywords.any { it.equals(spaced, ignoreCase = true) }
        }
        if (exact != null) return exact.id

        return withoutWalletSuffix
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .takeUnless { it.isBlank() }
    }

    /**
     * Creates a new [KnownFinancialAccount] for a digital wallet.
     */
    fun createWalletAccount(
        providerId: String,
        customName: String? = null,
        source: AccountSource = AccountSource.USER_CONFIRMED
    ): KnownFinancialAccount {
        val canonicalId = normalizeProviderId(providerId) ?: providerId.trim().lowercase()
        val provider = getProviderById(canonicalId)
        val name = customName?.takeUnless { it.isBlank() }
            ?: provider?.canonicalName
            ?: "${canonicalId.replaceFirstChar { it.uppercase() }} Wallet"
        return KnownFinancialAccount.create(
            institutionId = canonicalId,
            institutionName = name,
            accountSuffix = "",
            instrumentType = InstrumentType.WALLET,
            confidence = IdentityConfidence.HIGH,
            source = source
        )
    }

    /**
     * Creates a new [KnownFinancialAccount] for liquid physical cash.
     */
    fun createLiquidCashAccount(
        customName: String? = null,
        source: AccountSource = AccountSource.USER_CONFIRMED
    ): KnownFinancialAccount {
        val name = customName?.takeUnless { it.isBlank() } ?: "Liquid Cash"
        return KnownFinancialAccount.create(
            institutionId = "cash",
            institutionName = name,
            accountSuffix = "",
            instrumentType = InstrumentType.CASH,
            confidence = IdentityConfidence.HIGH,
            source = source
        )
    }
}
