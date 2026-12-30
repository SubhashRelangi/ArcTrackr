package com.subhashrelangi.arctrackr.engine.category

import com.subhashrelangi.arctrackr.data.UserCategoryRule

/**
 * Shared merchant identity helpers for Phase 1 personalized preference learning.
 *
 * Keeps raw display names, persisted alias keys, and normalized learning keys
 * distinct so we never corrupt historical merchant text or merge unrelated entities.
 */
object MerchantIdentity {

    const val LEARNED_RULE_NAME_PREFIX = "ArcMind: Remembered"

    private val GATEWAY_ONLY_NAMES = setOf(
        "razorpay", "paytm", "phonepe", "googlepay", "google pay", "gpay",
        "bharatpe", "pinelabs", "pine labs", "ccavenue", "billdesk",
        "cashfree", "payu", "mobikwik", "cred", "bhim", "amazon pay"
    )

    private val GENERIC_UNLEARNABLE_NAMES = setOf(
        "unknown", "unknown merchant", "merchant", "payment", "upi", "bank",
        "card", "atm", "cash", "transfer", "self transfer", "self", "neft",
        "rtgs", "imps", "debit", "credit", "refund", "reversal", "salary",
        "online", "store", "shop", "mart", "enterprises", "traders",
        "services", "agency", "india", "payments", "order", "bill"
    )

    private val PHONE_LIKE_VPA = Regex("""^(?:\+?91)?[6-9]\d{9}@.+$""")
    private val PURE_NUMERIC_OR_MASKED = Regex("""^[xX*•●\d\s\-_./]+$""")
    private val TRAILING_ORDER_REF = Regex(
        """(?i)[\s*#:/_-]+(?:order|ord|txn)(?:\s*(?:id|no\.?))?[\s*#:/_-]+(?=[a-z0-9_-]*\d)[a-z0-9_-]{3,40}$"""
    )
    private val TRAILING_STUCK_ORDER = Regex("""(?i)[\s*#:/_-]+order\d{2,20}$""")
    private val LEGAL_SUFFIXES = setOf("pvt", "ltd", "private", "limited", "llp", "inc", "corp")

    /**
     * Returns true when [rule] was created by explicit user preference learning
     * rather than manually authored in Category Rules.
     */
    fun isLearnedPreference(rule: UserCategoryRule): Boolean =
        rule.name?.startsWith(LEARNED_RULE_NAME_PREFIX) == true

    /**
     * Returns true when [rawMerchant] is specific enough to safely remember a global
     * category preference without risking false matches on gateways, placeholders,
     * phone-number VPAs, or generic words.
     */
    fun isSafeToLearn(rawMerchant: String?): Boolean {
        if (rawMerchant.isNullOrBlank()) return false
        val trimmed = rawMerchant.trim()
        if (trimmed.length < 3) return false
        if (CategoryInferenceRule.isPlaceholderMerchant(trimmed)) return false
        if (PURE_NUMERIC_OR_MASKED.matches(trimmed)) return false
        if (PHONE_LIKE_VPA.matches(trimmed)) return false

        val normalized = preferenceKey(trimmed)
        if (normalized.length < 3) return false
        if (normalized in GATEWAY_ONLY_NAMES) return false
        if (normalized in GENERIC_UNLEARNABLE_NAMES) return false
        if (PURE_NUMERIC_OR_MASKED.matches(normalized)) return false
        return true
    }

    /**
     * Computes a conservative normalized key for explicit merchant preferences.
     *
     * Strips case, extra whitespace, punctuation, gateway transport prefixes,
     * trailing order IDs, and legal company suffixes — while preserving distinct
     * service tokens (e.g., "swiggy instamart" stays distinct from "swiggy",
     * "amazon prime video" stays distinct from "amazon") and full VPA addresses
     * when '@' is present so unrelated UPI handles sharing a local name never collide.
     */
    fun preferenceKey(rawMerchant: String?): String {
        if (rawMerchant.isNullOrBlank()) return ""
        val trimmed = rawMerchant.trim()
        // Keep full VPA distinct (e.g., ravi@okicici != ravi@oksbi) to avoid colliding different individuals.
        if ('@' in trimmed) {
            return trimmed.lowercase(java.util.Locale.ENGLISH)
        }
        val withoutOrder = TRAILING_STUCK_ORDER.replace(
            TRAILING_ORDER_REF.replace(trimmed, ""),
            ""
        )
        val normalized = MerchantNormalizer.normalize(withoutOrder, stripPrefixes = true)
        if (normalized.isBlank()) return ""
        val parts = normalized.split(' ').filter { it.isNotBlank() }
        val trimmedSuffixes = parts.dropLastWhile { it in LEGAL_SUFFIXES }
        return trimmedSuffixes.joinToString(" ").ifBlank { normalized }
    }

    /**
     * Clean human-facing label for a remembered merchant preference.
     */
    fun displayLabel(rawMerchant: String): String {
        val trimmed = rawMerchant.trim()
        if ('@' in trimmed) return trimmed.lowercase(java.util.Locale.ENGLISH)
        val cleaned = TRAILING_STUCK_ORDER.replace(
            TRAILING_ORDER_REF.replace(trimmed, ""),
            ""
        ).trim().trimEnd('*', '#', '-', ':', '.')
        return cleaned.ifBlank { trimmed }
    }
}
