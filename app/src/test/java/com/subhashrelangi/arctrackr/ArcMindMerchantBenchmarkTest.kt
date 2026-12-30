package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.BuiltInCategories
import com.subhashrelangi.arctrackr.engine.category.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproducible offline synthetic benchmark (Stage 14).
 * Separates built-in known merchants, remembered local merchants, and unseen OOD merchants.
 * Results reflect synthetic evaluation only — NOT real-world production accuracy.
 */
class ArcMindMerchantBenchmarkTest {

    private data class Case(
        val group: String, // "builtin", "remembered", "unseen", "protected", "typo", "negative_fuzzy"
        val merchant: String,
        val rawText: String,
        val txType: String = "Debit",
        val expectedCat: String?
    )

    @Test
    fun runOfflineMerchantBenchmark() = runBlocking {
        val categoryDao = FakeTransactionCategoryDao()
        val ruleDao = FakeUserCategoryRuleDao()
        val expenseDao = FakeExpenseDao()
        val cm = CategoryManager(categoryDao, expenseDao, null, ruleDao, FakeBudgetDao())
        cm.ensureBuiltInCategoriesSeeded()
        val groceries = cm.createCategory("Groceries").getOrThrow()
        val activeIds = categoryDao.getActive().map { it.id }.toSet()
        val ruleManager = CategoryRuleManager(ruleDao, categoryDao)
        val learner = MerchantPreferenceLearner(ruleDao, categoryDao, ruleManager)
        val engine = CategoryInferenceEngine()

        val cases = listOf(
            // Built-in known merchants (8)
            Case("builtin", "SWIGGY", "Paid Rs 450 to SWIGGY", expectedCat = "food_dining"),
            Case("builtin", "SWIGGY*ORDER123", "Paid Rs 320 to SWIGGY*ORDER123", expectedCat = "food_dining"),
            Case("builtin", "BUNDL TECHNOLOGIES", "Paid Rs 299 to BUNDL TECHNOLOGIES", expectedCat = "food_dining"),
            Case("builtin", "ZOMATO LIMITED", "Paid Rs 520 to ZOMATO LIMITED", expectedCat = "food_dining"),
            Case("builtin", "AMAZON", "Paid Rs 1499 at AMAZON", expectedCat = "shopping"),
            Case("builtin", "AMAZON PRIME VIDEO", "Paid Rs 299 to AMAZON PRIME VIDEO", expectedCat = "entertainment"),
            Case("builtin", "DMART", "Paid Rs 2100 at DMART", expectedCat = "food_dining"),
            Case("builtin", "BESCOM", "Paid Rs 1850 to BESCOM electricity bill", expectedCat = "bills_utilities"),

            // Local businesses to be explicitly remembered (5)
            Case("remembered", "Sri Sai Enterprises", "Paid Rs 450 to Sri Sai Enterprises", expectedCat = groceries.id),
            Case("remembered", "Lakshmi Kirana General", "Paid Rs 220 to Lakshmi Kirana General", expectedCat = groceries.id),
            Case("remembered", "Metro Pet Supplies", "Paid Rs 890 to Metro Pet Supplies", expectedCat = "shopping"),
            Case("remembered", "Balaji Xerox Centre", "Paid Rs 45 to Balaji Xerox Centre", expectedCat = "education"),
            Case("remembered", "Annapurna Tiffin Point", "Paid Rs 140 to Annapurna Tiffin Point", expectedCat = "food_dining"),

            // Unseen OOD merchants (4) — expected to stay uncategorized (null)
            Case("unseen", "Kiran Traders", "Paid Rs 600 to Kiran Traders", expectedCat = null),
            Case("unseen", "Shree Ganesh Agencies", "Paid Rs 980 to Shree Ganesh Agencies", expectedCat = null),
            Case("unseen", "rahul.sharma@okicici", "Paid Rs 500 to rahul.sharma@okicici", expectedCat = null),
            Case("unseen", "Vijaya Services", "Paid Rs 350 to Vijaya Services", expectedCat = null),

            // Protected transactions (4)
            Case("protected", "ACME CORP", "INR 85000 credited to A/c XX1234 SALARY", txType = "Credit", expectedCat = "income"),
            Case("protected", "Ravi Kumar", "Transferred Rs 5000 to Ravi Kumar self transfer", expectedCat = "transfer"),
            Case("protected", "ATM WDL", "Rs 5000 withdrawn from ATM A/c XX1234", expectedCat = "cash_withdrawal"),
            Case("protected", "HDFC Bank", "Refund of Rs 450 credited from Swiggy", txType = "Credit", expectedCat = null),

            // Fuzzy typo cases (3) — suggestions only
            Case("typo", "ZOMTO", "Paid Rs 400 to ZOMTO", expectedCat = "food_dining"),
            Case("typo", "SWIGY", "Paid Rs 300 to SWIGY", expectedCat = "food_dining"),
            Case("typo", "NETFLX", "Paid Rs 649 to NETFLX", expectedCat = "entertainment"),

            // Negative fuzzy / collision cases (2) — must abstain (null)
            Case("negative_fuzzy", "Amit Verma", "Paid Rs 500 to Amit Verma", expectedCat = null),
            Case("negative_fuzzy", "Sri Ram Enterprises", "Paid Rs 350 to Sri Ram Enterprises", expectedCat = null)
        )

        fun evaluate(userRules: List<com.subhashrelangi.arctrackr.data.UserCategoryRule>): Map<String, Any> {
            var autoCorrect = 0
            var autoIncorrect = 0
            var uncategorized = 0
            var fuzzyCorrect = 0
            var fuzzyWrong = 0
            var protectedErrors = 0
            var userPrefHits = 0
            val startNs = System.nanoTime()

            for (c in cases) {
                val res = engine.inferCategory(
                    CategoryInferenceInput(
                        merchant = c.merchant,
                        rawText = c.rawText,
                        transactionType = c.txType,
                        availableCategoryIds = activeIds,
                        userRules = userRules
                    )
                )
                val isFuzzy = res.evidence.any { it.type == EvidenceType.FUZZY_SUGGESTION }
                if (res.matchedUserRuleId != null && res.isAutoAssignable) userPrefHits++

                when (c.group) {
                    "typo" -> if (isFuzzy && res.suggestedCategoryId == c.expectedCat) fuzzyCorrect++ else if (isFuzzy) fuzzyWrong++
                    "negative_fuzzy" -> if (isFuzzy || res.isAutoAssignable) fuzzyWrong++ else uncategorized++
                    "protected" -> {
                        if (c.expectedCat != null && res.suggestedCategoryId != c.expectedCat) protectedErrors++
                        if (res.isAutoAssignable && res.suggestedCategoryId == c.expectedCat) autoCorrect++
                        else if (!res.isAutoAssignable) uncategorized++
                    }
                    else -> {
                        if (res.isAutoAssignable) {
                            if (res.suggestedCategoryId == c.expectedCat) autoCorrect++ else autoIncorrect++
                        } else {
                            uncategorized++
                        }
                    }
                }
            }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            return mapOf(
                "autoCorrect" to autoCorrect,
                "autoIncorrect" to autoIncorrect,
                "uncategorized" to uncategorized,
                "fuzzyCorrect" to fuzzyCorrect,
                "fuzzyWrong" to fuzzyWrong,
                "protectedErrors" to protectedErrors,
                "userPrefHits" to userPrefHits,
                "elapsedMs" to elapsedMs
            )
        }

        val before = evaluate(emptyList())

        // User explicitly remembers the 5 local businesses
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        learner.rememberPreference("Lakshmi Kirana General", groceries.id)
        learner.rememberPreference("Metro Pet Supplies", "shopping")
        learner.rememberPreference("Balaji Xerox Centre", "education")
        learner.rememberPreference("Annapurna Tiffin Point", "food_dining")

        val after = evaluate(ruleManager.getActiveRules())

        println("ARCMIND_BENCHMARK_BEFORE=$before")
        println("ARCMIND_BENCHMARK_AFTER=$after")

        // Before learning: 2 local businesses (e.g. kirana/custom Groceries, Metro Pet Supplies)
        // hit generic built-in rules or miss; after explicit learning: 0 errors!
        assertTrue((before["autoIncorrect"] as Int) <= 2)
        assertEquals(0, before["protectedErrors"])
        assertEquals(0, before["fuzzyWrong"])
        assertEquals(3, before["fuzzyCorrect"])

        assertEquals(0, after["autoIncorrect"])
        assertEquals(0, after["protectedErrors"])
        assertEquals(0, after["fuzzyWrong"])
        assertEquals(3, after["fuzzyCorrect"])
        assertTrue((after["autoCorrect"] as Int) >= (before["autoCorrect"] as Int) + 4)
        assertEquals(5, after["userPrefHits"])
    }
}
