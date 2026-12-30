package com.subhashrelangi.arctrackr.engine.category

/**
 * Lightweight, conservative offline fuzzy merchant suggester (Phase 1, Stage 11).
 *
 * Guarantees:
 * - Suggestions ONLY — never auto-assigns categories, creates permanent rules, or merges identities.
 * - Rejects short (<5 char), generic, numeric, VPA ('@'), or likely personal-name strings.
 * - Rejects ambiguous or closely competing matches across different categories.
 * - Bounded candidate scan (`maxCandidates`) with length-difference pre-filter.
 * - Zero invented confidence percentages.
 */
object FuzzyMerchantMatcher {

    private const val MIN_MERCHANT_LENGTH = 5
    private const val MAX_CANDIDATES = 500
    private const val MIN_SIMILARITY_RATIO = 0.78

    private val GENERIC_TOKENS = setOf(
        "enterprises", "enterprise", "traders", "trader", "stores", "store",
        "services", "service", "agency", "agencies", "india", "payments",
        "payment", "solutions", "global", "general", "mart", "shop",
        "center", "centre", "works", "brothers", "sons", "company",
        "pvt", "ltd", "limited", "private", "llp", "corp", "inc",
        "online", "digital", "ventures", "group", "co"
    )

    private val PURE_NUMERIC_OR_MASKED = Regex("""^[xX*•●\d\s\-_./]+$""")

    data class CandidateMerchant(
        val canonicalName: String,
        val categoryId: String,
        val sourceId: String
    )

    data class Suggestion(
        val matchedMerchant: String,
        val categoryId: String,
        val sourceId: String,
        val editDistance: Int,
        val maxAllowedDistance: Int,
        val reason: String
    )

    /**
     * Suggests a single unambiguous fuzzy match from [candidates], or null when unsafe/ambiguous.
     */
    fun suggest(
        rawMerchant: String?,
        candidates: List<CandidateMerchant>
    ): Suggestion? {
        if (rawMerchant.isNullOrBlank() || candidates.isEmpty()) return null
        val trimmed = rawMerchant.trim()
        if ('@' in trimmed) return null
        if (CategoryInferenceRule.isPlaceholderMerchant(trimmed)) return null
        if (PURE_NUMERIC_OR_MASKED.matches(trimmed)) return null

        val query = MerchantIdentity.preferenceKey(trimmed)
        if (query.length < MIN_MERCHANT_LENGTH) return null
        if (query.contains(' ')) {
            val tokens = query.split(' ').filter { it.isNotBlank() }
            // Skip multi-word personal-name-like strings or generic businesses
            if (tokens.all { it in GENERIC_TOKENS }) return null
            if (tokens.size == 2 && tokens.none { it.length >= 6 && it !in GENERIC_TOKENS }) return null
            // Skip strings containing generic business suffixes where two unrelated businesses easily look close
            if (tokens.any { it in GENERIC_TOKENS }) return null
        } else if (query in GENERIC_TOKENS) {
            return null
        }

        val maxDistance = when {
            query.length <= 6 -> 1
            query.length <= 12 -> 2
            else -> 2
        }

        val bounded = if (candidates.size > MAX_CANDIDATES) candidates.take(MAX_CANDIDATES) else candidates

        data class ScoredMatch(
            val candidate: CandidateMerchant,
            val distance: Int,
            val ratio: Double
        )

        val matches = mutableListOf<ScoredMatch>()
        for (candidate in bounded) {
            val target = MerchantIdentity.preferenceKey(candidate.canonicalName)
            if (target.length < MIN_MERCHANT_LENGTH) continue
            if (target == query) continue // Exact matches belong to rule/alias layers, not fuzzy
            val lenDiff = kotlin.math.abs(query.length - target.length)
            if (lenDiff > maxDistance) continue
            // Avoid matching unrelated businesses that differ only in generic suffixes
            if (target.contains(' ') && target.split(' ').any { it in GENERIC_TOKENS }) continue

            val dist = damerauLevenshtein(query, target)
            if (dist == 0 || dist > maxDistance) continue

            val maxLen = maxOf(query.length, target.length).toDouble()
            val ratio = 1.0 - (dist / maxLen)
            if (ratio < MIN_SIMILARITY_RATIO) continue

            // Guard single-letter first-char mismatch on short names (e.g. "pastry" vs "bastry")
            if (query.length <= 6 && query[0] != target[0]) continue

            matches.add(ScoredMatch(candidate, dist, ratio))
        }

        if (matches.isEmpty()) return null

        val sorted = matches.sortedWith(compareBy<ScoredMatch> { it.distance }.thenByDescending { it.ratio })
        val best = sorted.first()

        // Reject ambiguous competition from any other category
        val competing = sorted.drop(1).firstOrNull {
            !CanonicalCategoryTaxonomy.isSameCanonicalDomain(it.candidate.categoryId, best.candidate.categoryId)
        }
        if (competing != null && (competing.distance <= best.distance || competing.ratio >= best.ratio - 0.08)) {
            return null
        }

        // Also reject when multiple distinct merchant names tie at the same best edit distance
        // even within the same category unless they normalize identically.
        val tiedDistinct = sorted.filter { it.distance == best.distance }
            .map { MerchantIdentity.preferenceKey(it.candidate.canonicalName) }
            .distinct()
        if (tiedDistinct.size > 1) return null

        return Suggestion(
            matchedMerchant = best.candidate.canonicalName,
            categoryId = best.candidate.categoryId,
            sourceId = best.candidate.sourceId,
            editDistance = best.distance,
            maxAllowedDistance = maxDistance,
            reason = "Conservative spelling match to '${best.candidate.canonicalName}' (edit distance ${best.distance})"
        )
    }

    /**
     * Optimal string alignment (restricted Damerau-Levenshtein) distance supporting
     * single insertions, deletions, substitutions, and adjacent transpositions.
     */
    internal fun damerauLevenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m

        val dp = Array(m + 1) { IntArray(n + 1) }
        for (i in 0..m) dp[i][0] = i
        for (j in 0..n) dp[0][j] = j

        for (i in 1..m) {
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                var value = minOf(
                    dp[i - 1][j] + 1,       // deletion
                    dp[i][j - 1] + 1,       // insertion
                    dp[i - 1][j - 1] + cost // substitution
                )
                if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) {
                    value = minOf(value, dp[i - 2][j - 2] + 1) // transposition
                }
                dp[i][j] = value
            }
        }
        return dp[m][n]
    }
}
