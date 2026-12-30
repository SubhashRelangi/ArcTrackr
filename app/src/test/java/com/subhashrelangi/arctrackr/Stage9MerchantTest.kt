package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.MerchantAlias
import com.subhashrelangi.arctrackr.engine.category.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Stage9MerchantTest {
    private val engine = CategoryInferenceEngine()
    private fun infer(name: String) = engine.inferCategory(CategoryInferenceInput(merchant = name))

    @Test fun uniqueRuleIdsAndMatchingConditions() {
        val rules = BuiltInInferenceRules.ALL_RULES
        val duplicateIds = rules.groupBy { it.id }.filterValues { it.size > 1 }
        assertEquals(emptySet<String>(), duplicateIds.keys)
        val duplicateConditions = rules.groupBy {
            it.copy(id = "", categoryId = "", pattern = MerchantNormalizer.normalize(it.pattern, false), priority = 0)
        }.filterValues { it.size > 1 }
        assertTrue(duplicateConditions.values.toString(), duplicateConditions.isEmpty())
    }

    @Test fun dmartSpellingsHaveOneGroceryCategory() {
        for (name in listOf("DMart", "D-Mart", "D Mart", "dmart@okaxis")) {
            val result = infer(name)
            assertEquals(name, "food_dining", result.suggestedCategoryId)
            assertTrue(name, result.isAutoAssignable)
        }
    }

    @Test fun streamingServiceTakesPrecedenceOverMarketplace() {
        assertEquals("entertainment", infer("Amazon Prime Video").suggestedCategoryId)
        assertEquals("shopping", infer("Amazon Marketplace").suggestedCategoryId)
        assertFalse(MerchantNormalizer.containsToken("notprime videography", "prime video"))
    }

    @Test fun orderIdentifiersAreNotMerchantEvidence() {
        val name = "POS Croma Pvt Ltd Order ID ZOMATO-4812"
        assertEquals("croma", MerchantNormalizer.forInference(name))
        val result = infer(name)
        assertEquals("shopping", result.suggestedCategoryId)
        assertEquals(name, result.resolvedMerchant)
        assertEquals("healthcare", infer("1mg").suggestedCategoryId)
    }

    @Test fun merchantCleanupStaysSeparateFromStoredKeysAndDisplayText() {
        val vpa = "reliance.digital@okaxis"
        assertEquals("reliance digital", MerchantNormalizer.forInference(vpa))
        assertEquals("reliance digital@okaxis", MerchantNormalizer.normalize(vpa))
        val result = infer(vpa)
        assertEquals("shopping", result.suggestedCategoryId)
        assertEquals(vpa, result.resolvedMerchant)
        assertEquals("private kitchen", MerchantNormalizer.forInference("Private Kitchen Ltd"))
        assertEquals("studio 54", MerchantNormalizer.forInference("Studio 54"))
    }

    @Test fun userRulesOverrideBuiltInDmartCategory() {
        val rule = com.subhashrelangi.arctrackr.data.UserCategoryRule(
            matchType = com.subhashrelangi.arctrackr.data.UserRuleMatchType.MERCHANT_EXACT,
            pattern = "DMart", normalizedPattern = "dmart", categoryId = "shopping"
        )
        val result = engine.inferCategory(CategoryInferenceInput(merchant = "DMart", userRules = listOf(rule)))
        assertEquals("shopping", result.suggestedCategoryId)
        assertEquals(rule.id, result.matchedUserRuleId)
    }

    @Test fun savedAliasesRetainFullVpaIdentity() {
        val alias = MerchantAlias(alias = "name@okaxis", normalizedAlias = "name@okaxis", canonicalMerchant = "Croma")
        fun category(merchant: String) = engine.inferCategory(CategoryInferenceInput(
            merchant = merchant, merchantAliases = listOf(alias)
        )).suggestedCategoryId
        assertEquals("shopping", category("name@okaxis"))
        assertNull(category("name@ybl"))
    }

    @Test fun legacyManualCategoryIsProtectedDuringInference() {
        val result = engine.inferCategory(CategoryInferenceInput(
            merchant = "Croma", existingCategoryId = "office", existingCategorySource = "USER_MANUAL"
        ))
        assertEquals(CategoryInferenceStatus.USER_ASSIGNED_PRESERVED, result.status)
        assertEquals("office", result.suggestedCategoryId)
    }

    @Test fun historicalReassignmentSkipsLegacyManualChoices() = runBlocking {
        val dao = FakeExpenseDao()
        val categories = FakeTransactionCategoryDao()
        CategoryManager(categories, dao).ensureBuiltInCategoriesSeeded()
        dao.insert(Expense(id = 1, merchant = "Croma", amount = 850.0, dateMillis = 1000,
            type = "Debit", notificationKey = "manual", categoryId = "other", categorySource = "USER_MANUAL"))
        val applier = HistoricalRuleApplier(dao, categories, FakeUserCategoryRuleDao(), FakeMerchantAliasDao())
        assertEquals(1, applier.generatePreview().protectedCount)
        assertEquals(0, dao.updateCategoryMetadataIfNotUserAssigned(1, "shopping", "Shopping", CategorySource.INFERRED))
        assertEquals("other", dao.getAllExpensesList().single().categoryId)
    }
}
