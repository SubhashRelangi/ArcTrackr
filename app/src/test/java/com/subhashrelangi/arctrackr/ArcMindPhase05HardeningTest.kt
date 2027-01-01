package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.category.BuiltInInferenceRules
import com.subhashrelangi.arctrackr.engine.category.CategoryInferenceEngine
import com.subhashrelangi.arctrackr.engine.category.CategoryInferenceInput
import com.subhashrelangi.arctrackr.engine.category.CategoryKnowledgeCache
import com.subhashrelangi.arctrackr.engine.category.CategoryManager
import com.subhashrelangi.arctrackr.engine.category.CategoryRuleManager
import com.subhashrelangi.arctrackr.engine.category.CategorySource
import com.subhashrelangi.arctrackr.engine.category.MerchantAliasManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.*
import com.subhashrelangi.arctrackr.service.*
import com.subhashrelangi.arctrackr.ui.insights.InsightsCalculations
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ArcMindPhase05HardeningTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var categoryDao: FakeTransactionCategoryDao
    private lateinit var ruleDao: FakeUserCategoryRuleDao
    private lateinit var aliasDao: FakeMerchantAliasDao
    private lateinit var budgetDao: FakeBudgetDao
    private lateinit var categoryManager: CategoryManager

    @Before
    fun setUp() = runBlocking {
        expenseDao = FakeExpenseDao()
        categoryDao = FakeTransactionCategoryDao()
        ruleDao = FakeUserCategoryRuleDao()
        aliasDao = FakeMerchantAliasDao()
        budgetDao = FakeBudgetDao()
        categoryManager = CategoryManager(categoryDao, expenseDao, null, ruleDao, budgetDao)
        categoryManager.ensureBuiltInCategoriesSeeded()
        TransactionPersistenceManager.ruleManager = null
        TransactionPersistenceManager.aliasManager = null
        TransactionPersistenceManager.categoryDao = null
        CategoryKnowledgeCache.invalidateAll()
    }

    @Test
    fun stage1_sharedCache_ruleCreateAndDelete_propagatesAcrossInstances() = runBlocking {
        val managerA = CategoryRuleManager(ruleDao, categoryDao)
        val managerB = CategoryRuleManager(ruleDao, categoryDao)

        // Warm B's cache
        assertTrue(managerB.getActiveRules().isEmpty())

        // Mutate via A
        val created = managerA.createRule("Sri Sai Enterprises", BuiltInCategories.FOOD_AND_DINING.id).getOrThrow()

        // B sees it immediately without restart
        assertEquals(listOf(created.id), managerB.getActiveRules().map { it.id })

        // Delete via A -> B sees empty immediately
        managerA.deleteRule(created.id)
        assertTrue(managerB.getActiveRules().isEmpty())
    }

    @Test
    fun stage1_sharedCache_aliasUpdate_propagatesAcrossInstances() = runBlocking {
        val managerA = MerchantAliasManager(aliasDao)
        val managerB = MerchantAliasManager(aliasDao)

        assertTrue(managerB.getActiveAliases().isEmpty())
        val created = managerA.createAlias("SSE Store", "Sri Sai Enterprises").getOrThrow()
        assertEquals(1, managerB.getActiveAliases().size)

        managerA.setAliasEnabled(created.id, false)
        assertTrue(managerB.getActiveAliases().isEmpty())
    }

    @Test
    fun stage1_sharedCache_categoryArchive_updatesPersistenceActiveIds() = runBlocking {
        TransactionPersistenceManager.categoryDao = categoryDao
        TransactionPersistenceManager.ruleManager = CategoryRuleManager(ruleDao, categoryDao)
        TransactionPersistenceManager.aliasManager = MerchantAliasManager(aliasDao)

        val custom = categoryManager.createCategory("Groceries").getOrThrow()
        TransactionPersistenceManager.ruleManager!!.createRule("Sri Sai Enterprises", custom.id).getOrThrow()
        val beforeIds = TransactionPersistenceManager.resolveActiveCategoryIds()!!
        assertTrue(beforeIds.contains(custom.id))

        categoryManager.archiveCategory(custom.id)
        val afterIds = TransactionPersistenceManager.resolveActiveCategoryIds()!!
        assertFalse(afterIds.contains(custom.id))
        assertTrue(TransactionPersistenceManager.ruleManager!!.getActiveRules().isEmpty())
    }

    @Test
    fun stage1_sharedCache_concurrentMutationsStayConsistent() = runBlocking {
        val managerA = CategoryRuleManager(ruleDao, categoryDao)
        val managerB = CategoryRuleManager(ruleDao, categoryDao)

        val results = (1..12).map { idx ->
            async {
                val target = if (idx % 2 == 0) managerA else managerB
                target.createRule("Local Shop $idx", BuiltInCategories.SHOPPING.id)
            }
        }.awaitAll()

        assertTrue(results.all { it.isSuccess })
        assertEquals(12, managerA.getActiveRules().size)
        assertEquals(12, managerB.getActiveRules().size)
    }

    @Test
    fun stage2_archivedCategory_neverAssignedDuringMapToExpense() {
        val archivedIds = BuiltInCategories.ALL.map { it.id }.toSet() - "shopping"
        val candidate = StructuredTransactionCandidate(
            sourceNotificationKey = "n_arch_1",
            packageName = "com.google.android.apps.nbu.paisa.user",
            postTime = 1_700_000_000_000L,
            amount = 1200.0,
            currency = "INR",
            direction = TransactionDirection.DEBIT,
            merchant = "Amazon",
            rawContent = "Paid Rs 1200 to Amazon",
            status = TransactionStatus.SUCCESS
        )
        val expense = TransactionPersistenceManager.mapToExpense(
            candidate = candidate,
            isPending = false,
            availableCategoryIds = archivedIds
        )
        assertNull("Archived category must not be assigned", expense.categoryId)
        assertNull("Fallback inferTag must not bypass excluded category", expense.tag)
        assertEquals(CategorySource.NONE, expense.categorySource)
    }

    @Test
    fun stage2_userRulePriority_monotonicInsideTierWithoutJumpingExact() {
        val engine = CategoryInferenceEngine()
        val exactRule = UserCategoryRule(
            id = "u_exact",
            matchType = UserRuleMatchType.MERCHANT_EXACT,
            pattern = "cafe coffee day",
            normalizedPattern = "cafe coffee day",
            categoryId = "food_dining",
            priority = 10
        )
        val containsRule = UserCategoryRule(
            id = "u_contains",
            matchType = UserRuleMatchType.MERCHANT_CONTAINS,
            pattern = "coffee",
            normalizedPattern = "coffee",
            categoryId = "shopping",
            priority = 200
        )
        val res = engine.inferCategory(
            CategoryInferenceInput(
                merchant = "Cafe Coffee Day",
                transactionType = "Debit",
                userRules = listOf(exactRule, containsRule)
            )
        )
        assertEquals("food_dining", res.suggestedCategoryId)
        assertEquals("u_exact", res.matchedUserRuleId)
    }

    @Test
    fun stage3_noiseDetector_confirmedSpendWithDueDateOrCreditLimit_isNotDropped() {
        val notif = NotificationNormalizer.normalize(
            CapturedNotificationInfo(
                packageName = "com.snapwork.hdfc",
                notificationKey = "cc_spend_1",
                postTime = 1_700_000_000_000L,
                title = "HDFC Credit Card",
                text = "Rs 2,500.00 spent on HDFC Credit Card XX4321 at Amazon. Avl credit limit Rs 75,000. Due date 15-Jan."
            )
        )!!
        val noise = NoiseDetector.detectNoise(notif)
        assertFalse("Real CC spend mentioning credit limit/due date must not be noise: ${noise.reasons}", noise.isNoise)
    }

    @Test
    fun stage3_noiseDetector_upiCollectRequest_isRejected() {
        val notif = NotificationNormalizer.normalize(
            CapturedNotificationInfo(
                packageName = "com.google.android.apps.nbu.paisa.user",
                notificationKey = "req_1",
                postTime = 1_700_000_000_000L,
                title = "Google Pay",
                text = "Rahul has requested Rs 500 from you. Approve this collect request."
            )
        )!!
        val noise = NoiseDetector.detectNoise(notif)
        assertTrue("Collect/payment request must be detected as noise", noise.isNoise)
        assertTrue(noise.matchedSignals.contains("PAYMENT_REQUEST"))
    }

    @Test
    fun stage3_currencyDetection_doesNotFalseMatchOrdersAsInr() {
        val notif = NotificationNormalizer.normalize(
            CapturedNotificationInfo(
                packageName = "com.example.bank",
                notificationKey = "usd_1",
                postTime = 1_700_000_000_000L,
                title = "Card Alert",
                text = "Paid $50 for 2 orders at Example Store"
            )
        )!!
        val extracted = StructuredTransactionExtractor.extractAll(notif).firstOrNull()
        assertNotEquals("Word 'orders' must not trigger INR currency", "INR", extracted?.currency)
    }

    @Test
    fun stage3_sbiBankDefinition_isDeduplicated() {
        val sbiCount = com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor.BANK_DEFINITIONS.count { it.id == "sbi" }
        assertEquals(1, sbiCount)
    }

    @Test
    fun stage3_amazonTitle_isNotBlockedAsBankCode() {
        assertEquals("Amazon", StructuredTransactionExtractor.extractMerchantFromTitle("Payment to Amazon"))
        assertEquals("Amazon", StructuredTransactionExtractor.extractMerchantFromTitle("Money received from Amazon"))
        // Verified BANK_CODE_PATTERNS no longer holds consumer brand "amazon";
        // TRAI header matcher intentionally remains strict for standalone merchant sender codes.
        assertEquals("Cafe Aroma", StructuredTransactionExtractor.extractMerchantFromTitle("Cafe Aroma"))
    }

    @Test
    fun stage3_notificationDelete_createsTombstoneAndBlocksReplay() = runBlocking {
        val exp = Expense(
            amount = 350.0,
            merchant = "Cafe Test",
            dateMillis = 1_700_000_000_000L,
            type = "Debit",
            notificationKey = "notif_replay_guard_1",
            source = "NOTIFICATION"
        )
        val id = expenseDao.insert(exp).toInt()
        expenseDao.deleteSelfTransferAware(id)
        assertTrue(expenseDao.isSourceKeyTombstoned("notif_replay_guard_1"))
    }

    @Test
    fun stage4_builtInMerchantConflicts_andDuplicateRuleIds() {
        val engine = CategoryInferenceEngine()
        val ids = BuiltInInferenceRules.ALL_RULES.map { it.id }
        assertEquals("Built-in rule IDs must be unique", ids.size, ids.toSet().size)

        assertEquals("food_dining", engine.testInference("SWIGGY").suggestedCategoryId)
        assertEquals("food_dining", engine.testInference("BUNDL TECHNOLOGIES").suggestedCategoryId)
        assertEquals("food_dining", engine.testInference("SWIGGY INSTAMART").suggestedCategoryId)
        assertEquals("shopping", engine.testInference("AMAZON").suggestedCategoryId)
        assertEquals("shopping", engine.testInference("AMAZON PAY").suggestedCategoryId)
        assertEquals("shopping", engine.testInference("AMAZON PRIME").suggestedCategoryId)
        assertEquals("entertainment", engine.testInference("AMAZON PRIME VIDEO").suggestedCategoryId)
        assertEquals("food_dining", engine.testInference("DMART").suggestedCategoryId)
        assertEquals("food_dining", engine.testInference("ZOMATO").suggestedCategoryId)
    }

    @Test
    fun stage5_backupValidator_rejectsTamperedChecksum_andAcceptsLegacyBlankChecksum() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(
                formatVersion = CURRENT_BACKUP_FORMAT_VERSION,
                databaseSchemaVersion = AppDatabase.DATABASE_VERSION
            ),
            categories = BuiltInCategories.ALL.map { CategoryBackupDto.fromCategory(it) },
            transactions = listOf(
                ExpenseBackupDto(
                    id = 1, amount = 250.0, merchant = "Swiggy", dateMillis = 1_700_000_000_000L,
                    type = "Debit", notificationKey = "k1", isPending = false, source = "NOTIFICATION",
                    categoryId = "food_dining", tag = "Food & Dining", categorySource = "INFERRED"
                )
            )
        )
        // Legacy blank checksum accepted
        assertTrue(BackupValidator.validate(payload) is ValidationResult.Success)

        val json = BackupSerializer.toJsonString(payload)
        val parsed = BackupSerializer.fromJsonString(json)
        assertTrue(BackupValidator.validate(parsed) is ValidationResult.Success)

        // Tamper merchant after checksum generated -> rejected
        val tampered = parsed.copy(
            transactions = parsed.transactions.map { it.copy(merchant = "Tampered Store") }
        )
        val failed = BackupValidator.validate(tampered)
        assertTrue("Tampered backup must fail checksum verification", failed is ValidationResult.Failure)
    }

    @Test
    fun stage6_insightsCalculations_reportsTruthfulDeficitAndNoFakePlaceholders() {
        val report = AnalyticsReport(
            dateRange = AnalyticsDateRange.ALL_TIME,
            startDateMillis = 0L,
            endDateMillis = Long.MAX_VALUE,
            summary = AnalyticsSummary(
                totalExpenses = 5000.0,
                totalIncome = 0.0,
                netAmount = -5000.0,
                totalTransactionCount = 2,
                expenseCount = 2,
                incomeCount = 0,
                pendingCount = 0,
                selfTransferCount = 0
            ),
            categoryBreakdown = emptyList(),
            uncategorized = UncategorizedAnalytics(0, 0.0, 0.0),
            monthlyTrends = emptyList(),
            topMerchants = emptyList(),
            categorySources = emptyList(),
            ruleEffectiveness = RuleAnalytics(),
            accountBreakdown = emptyList()
        )
        val velocity = InsightsCalculations.computeNetPositionVelocity(report)
        // Phase 1.9 Batch 3 (Acceptance Test D): zero income yields unavailable savings rate (never fabricated -100%).
        assertEquals("Unavailable (No Income)", velocity.savingsStatus)
        assertEquals(0.0, velocity.savingsRate, 0.01)
        assertFalse(velocity.dailyRunRateChangeText.contains("8%"))
        assertFalse(velocity.targetStatusText.contains("80k"))

        val health = InsightsCalculations.computeAutomationHealth(emptyList(), report)
        assertFalse(health.notificationSources.contains("GPay"))
        assertFalse(health.smsSources.contains("HDFC"))
    }
}
