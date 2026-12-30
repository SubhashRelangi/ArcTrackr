package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.category.*
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Covers all 18 required Phase 1 regression scenarios plus conservative fuzzy matching.
 */
class ArcMindPhase1MerchantIntelligenceTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var categoryDao: FakeTransactionCategoryDao
    private lateinit var ruleDao: FakeUserCategoryRuleDao
    private lateinit var aliasDao: FakeMerchantAliasDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var budgetDao: FakeBudgetDao
    private lateinit var categoryManager: CategoryManager
    private lateinit var transactionManager: TransactionManager
    private lateinit var ruleManager: CategoryRuleManager
    private lateinit var aliasManager: MerchantAliasManager
    private lateinit var learner: MerchantPreferenceLearner

    @Before
    fun setUp() = runBlocking {
        expenseDao = FakeExpenseDao()
        categoryDao = FakeTransactionCategoryDao()
        ruleDao = FakeUserCategoryRuleDao()
        aliasDao = FakeMerchantAliasDao()
        accountDao = FakeKnownFinancialAccountDao()
        budgetDao = FakeBudgetDao()
        categoryManager = CategoryManager(categoryDao, expenseDao, null, ruleDao, budgetDao)
        categoryManager.ensureBuiltInCategoriesSeeded()
        transactionManager = TransactionManager(expenseDao, categoryDao)
        ruleManager = CategoryRuleManager(ruleDao, categoryDao)
        aliasManager = MerchantAliasManager(aliasDao)
        learner = MerchantPreferenceLearner(ruleDao, categoryDao, ruleManager)

        TransactionPersistenceManager.categoryDao = categoryDao
        TransactionPersistenceManager.ruleManager = ruleManager
        TransactionPersistenceManager.aliasManager = aliasManager
        CategoryKnowledgeCache.invalidateAll()
    }

    private suspend fun ingest(
        merchant: String,
        amount: Double = 450.0,
        key: String,
        type: TransactionDirection = TransactionDirection.DEBIT,
        raw: String = "Paid Rs $amount to $merchant",
        referenceId: String? = null
    ): Expense {
        val candidate = StructuredTransactionCandidate(
            sourceNotificationKey = key,
            packageName = "com.google.android.apps.nbu.paisa.user",
            postTime = 1_700_000_000_000L,
            amount = amount,
            currency = "INR",
            direction = type,
            merchant = merchant,
            referenceId = referenceId,
            rawContent = raw,
            status = TransactionStatus.SUCCESS
        )
        val res = TransactionPersistenceManager.processValidatedCandidate(
            ValidatedTransactionCandidate(
                candidate = candidate,
                isStructurallyValid = true,
                evidenceLevel = EvidenceLevel.STRONG,
                validationState = ValidationState.ACCEPTABLE
            ),
            expenseDao
        )
        assertTrue("Expected Inserted but got $res", res is ExpensePersistenceResult.Inserted)
        return (res as ExpensePersistenceResult.Inserted).expense
    }

    @Test
    fun scenario01_unknownMerchantRemainsUncategorized() = runBlocking {
        val exp = ingest("Sri Sai Enterprises", key = "s1")
        assertNull(exp.categoryId)
        assertEquals(CategorySource.NONE, exp.categorySource)
    }

    @Test
    fun scenario02_justThisTimeDoesNotAffectFutureTransactions() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val first = ingest("Sri Sai Enterprises", key = "s2_1")
        transactionManager.updateTransaction(first.id, categoryId = groceries.id).getOrThrow()
        assertTrue(ruleDao.getAll().isEmpty())

        val second = ingest("Sri Sai Enterprises", amount = 280.0, key = "s2_2")
        assertNull("Just this time must not affect future txns", second.categoryId)
    }

    @Test
    fun scenario03_alwaysRememberAppliesToFutureTransactions() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val first = ingest("Sri Sai Enterprises", key = "s3_1")
        transactionManager.updateTransaction(first.id, categoryId = groceries.id).getOrThrow()

        val remembered = learner.rememberPreference(first.merchant, groceries.id)
        assertTrue(remembered is MerchantPreferenceLearner.RememberResult.Saved)

        val second = ingest("Sri Sai Enterprises", amount = 310.0, key = "s3_2")
        assertEquals(groceries.id, second.categoryId)
        assertEquals(CategorySource.INFERRED, second.categorySource)
    }

    @Test
    fun scenario04_changePreferenceTakesEffectImmediately() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        assertEquals(groceries.id, ingest("Sri Sai Enterprises", key = "s4_1").categoryId)

        learner.rememberPreference("Sri Sai Enterprises", "shopping")
        assertEquals("shopping", ingest("Sri Sai Enterprises", amount = 500.0, key = "s4_2").categoryId)
    }

    @Test
    fun scenario05_undoRestoresPreviousPreferenceAndKeepsTransactionEdit() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val tx = ingest("Sri Sai Enterprises", key = "s5_1")
        transactionManager.updateTransaction(tx.id, categoryId = groceries.id).getOrThrow()

        val firstSave = learner.rememberPreference("Sri Sai Enterprises", groceries.id) as MerchantPreferenceLearner.RememberResult.Saved
        val undo1 = learner.undoPreference(firstSave.undoSnapshot)
        assertTrue(undo1 is MerchantPreferenceLearner.UndoResult.Restored)
        assertTrue(ruleDao.getAll().isEmpty())
        assertEquals(groceries.id, expenseDao.getExpenseById(tx.id)?.categoryId)

        // Replace existing preference -> undo restores previous
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        val replaceSave = learner.rememberPreference("Sri Sai Enterprises", "shopping") as MerchantPreferenceLearner.RememberResult.Saved
        assertTrue(replaceSave.replacedExisting)
        learner.undoPreference(replaceSave.undoSnapshot)
        assertEquals(groceries.id, ingest("Sri Sai Enterprises", amount = 600.0, key = "s5_2").categoryId)
    }

    @Test
    fun scenario06_deletePreferencePreservesManualTransactionAssignments() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val tx = ingest("Sri Sai Enterprises", key = "s6_1")
        transactionManager.updateTransaction(tx.id, categoryId = groceries.id).getOrThrow()
        val saved = learner.rememberPreference("Sri Sai Enterprises", groceries.id) as MerchantPreferenceLearner.RememberResult.Saved

        learner.removePreference(saved.rule.id)
        assertEquals(groceries.id, expenseDao.getExpenseById(tx.id)?.categoryId)
        assertEquals(CategorySource.USER_ASSIGNED, expenseDao.getExpenseById(tx.id)?.categorySource)
        assertNull(ingest("Sri Sai Enterprises", amount = 700.0, key = "s6_2").categoryId)
    }

    @Test
    fun scenario07_archivedPreferredCategoryNoLongerApplied() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        categoryManager.archiveCategory(groceries.id)

        val next = ingest("Sri Sai Enterprises", key = "s7_1")
        assertNull("Archived category must not be applied", next.categoryId)
    }

    @Test
    fun scenario08_renamedCustomCategoryKeepsStableId() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)

        categoryManager.updateCategory(groceries.id, "Daily Provisions", groceries.iconKey, groceries.colorKey).getOrThrow()
        val next = ingest("Sri Sai Enterprises", key = "s8_1")
        assertEquals(groceries.id, next.categoryId)
    }

    @Test
    fun scenario09_preferencesPersistAcrossFreshManagerInstances() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)

        // Simulate app restart with brand-new managers on same DAOs
        val freshRuleManager = CategoryRuleManager(ruleDao, categoryDao)
        val freshLearner = MerchantPreferenceLearner(ruleDao, categoryDao, freshRuleManager)
        assertEquals(1, freshLearner.getRememberedPreferences().size)
        assertEquals(groceries.id, freshRuleManager.getActiveRules().single().categoryId)
    }

    @Test
    fun scenario10_backupExportAndRestorePreservesPreferences() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val saved = learner.rememberPreference("Sri Sai Enterprises", groceries.id) as MerchantPreferenceLearner.RememberResult.Saved
        val bm = BackupManager(null, expenseDao, categoryDao, accountDao, ruleDao, aliasDao, budgetDao)
        val out = java.io.ByteArrayOutputStream()
        bm.exportFullBackup(out).getOrThrow()
        val json = out.toString("UTF-8")

        // Wipe and restore
        ruleDao.deleteAll()
        categoryDao.deleteById(groceries.id)
        val restored = bm.performImport(BackupSerializer.fromJsonString(json), ImportMode.FULL_RESTORE)
        assertTrue(restored.isSuccess)
        val restoredPrefs = learner.getRememberedPreferences()
        assertEquals(1, restoredPrefs.size)
        assertEquals(saved.rule.categoryId, restoredPrefs.single().categoryId)
        assertEquals(groceries.id, ingest("Sri Sai Enterprises", key = "s10_1").categoryId)
    }

    @Test
    fun scenario11_personalTransferRemainsProtectedOverMerchantPreference() = runBlocking {
        learner.rememberPreference("Ravi Kumar", "shopping")
        val transfer = ingest(
            merchant = "Ravi Kumar",
            key = "s11_1",
            raw = "Transferred Rs 5000 to Ravi Kumar self transfer"
        )
        assertEquals("transfer", transfer.categoryId)
    }

    @Test
    fun scenario12_swiggyAndInstamartKeepDistinctPreferences() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Swiggy", "food_dining")
        learner.rememberPreference("Swiggy Instamart", groceries.id)

        assertEquals("food_dining", ingest("Swiggy", key = "s12_1").categoryId)
        assertEquals(groceries.id, ingest("Swiggy Instamart", amount = 650.0, key = "s12_2").categoryId)
    }

    @Test
    fun scenario13_and_fuzzy_positiveAndNegativeGuards() {
        val candidates = listOf(
            FuzzyMerchantMatcher.CandidateMerchant("ZOMATO", "food_dining", "r1"),
            FuzzyMerchantMatcher.CandidateMerchant("SWIGGY", "food_dining", "r2"),
            FuzzyMerchantMatcher.CandidateMerchant("NETFLIX", "entertainment", "r3"),
            FuzzyMerchantMatcher.CandidateMerchant("Sri Sai Enterprises", "food_dining", "r4"),
            FuzzyMerchantMatcher.CandidateMerchant("Amit Sharma", "transfer", "r5")
        )
        assertEquals("ZOMATO", FuzzyMerchantMatcher.suggest("ZOMTO", candidates)?.matchedMerchant)
        assertEquals("SWIGGY", FuzzyMerchantMatcher.suggest("SWIGY", candidates)?.matchedMerchant)
        assertEquals("NETFLIX", FuzzyMerchantMatcher.suggest("NETFLX", candidates)?.matchedMerchant)

        // Reject unrelated/generic/personal/VPA/short names
        assertNull(FuzzyMerchantMatcher.suggest("Sri Ram Enterprises", candidates))
        assertNull(FuzzyMerchantMatcher.suggest("Amit Verma", candidates))
        assertNull(FuzzyMerchantMatcher.suggest("zomato@okicici", candidates))
        assertNull(FuzzyMerchantMatcher.suggest("ABCD", candidates))
    }

    @Test
    fun scenario14_paymentGatewayRejectedAsLearnableMerchant() = runBlocking {
        assertFalse(MerchantIdentity.isSafeToLearn("Google Pay"))
        assertFalse(MerchantIdentity.isSafeToLearn("PhonePe"))
        assertFalse(MerchantIdentity.isSafeToLearn("Razorpay"))
        assertFalse(MerchantIdentity.isSafeToLearn("9876543210@ybl"))
        val res = learner.rememberPreference("Razorpay", "shopping")
        assertTrue(res is MerchantPreferenceLearner.RememberResult.Rejected)
    }

    @Test
    fun scenario15_concurrentCorrectionsDoNotCreateDuplicates() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val results = (1..8).map {
            async { learner.rememberPreference("Sri Sai Enterprises", groceries.id) }
        }.awaitAll()
        assertTrue(results.all { it is MerchantPreferenceLearner.RememberResult.Saved })
        assertEquals(1, ruleDao.getAll().size)
    }

    @Test
    fun scenario16_failedTransactionFromRememberedMerchantRejected() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        val captured = CapturedNotificationInfo(
            packageName = "com.google.android.apps.nbu.paisa.user",
            notificationKey = "s16_failed",
            postTime = 1_700_000_000_000L,
            title = "Google Pay",
            text = "UPI payment of Rs 450 to Sri Sai Enterprises failed. Ref 1234567890"
        )
        val res = TransactionPersistenceManager.processCapturedNotification(captured, expenseDao)
        assertTrue("Failed txn must be rejected, got $res", res is ExpensePersistenceResult.Rejected || res is ExpensePersistenceResult.IgnoredNonFinancial)
        assertEquals(0, expenseDao.getCount())
    }

    @Test
    fun scenario17_refundFromRememberedMerchantLinksToOriginalPurchase() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        val purchase = ingest(
            merchant = "Sri Sai Enterprises",
            amount = 450.0,
            key = "s17_p",
            raw = "Paid Rs 450 to Sri Sai Enterprises. UPI Ref 412345678901",
            referenceId = "412345678901"
        )
        val refund = TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo(
                packageName = "com.snapwork.hdfc",
                notificationKey = "s17_r",
                postTime = 1_700_000_060_000L,
                title = "HDFC Bank",
                text = "Refund of Rs 450.00 from Sri Sai Enterprises credited to A/c XX1234. Ref 412345678901"
            ),
            expenseDao
        )
        assertTrue("Expected linked refund insert, got $refund", refund is ExpensePersistenceResult.Inserted)
        val savedRefund = (refund as ExpensePersistenceResult.Inserted).expense
        assertEquals(TransactionRelationshipType.REFUND, savedRefund.relationshipType)
        assertNotNull(savedRefund.relationshipId)
        assertEquals(expenseDao.getExpenseById(purchase.id)?.relationshipId, savedRefund.relationshipId)
    }

    @Test
    fun scenario18_staleUndoPreservesNewerEdit() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val first = learner.rememberPreference("Sri Sai Enterprises", groceries.id, nowMillis = 1000L) as MerchantPreferenceLearner.RememberResult.Saved
        learner.rememberPreference("Sri Sai Enterprises", "shopping", nowMillis = 2000L)

        val staleUndo = learner.undoPreference(first.undoSnapshot)
        assertTrue(staleUndo is MerchantPreferenceLearner.UndoResult.SkippedNewerEdit)
        assertEquals("shopping", ruleDao.getAll().single().categoryId)
    }

    @Test
    fun clearLearnedPreferences_preservesManualRulesAndHistory() = runBlocking {
        val groceries = categoryManager.createCategory("Groceries").getOrThrow()
        val manual = ruleManager.createRule("Manual Shop", "shopping").getOrThrow()
        learner.rememberPreference("Sri Sai Enterprises", groceries.id)
        val cleared = learner.clearLearnedPreferences()
        assertEquals(1, cleared)
        assertEquals(listOf(manual.id), ruleDao.getAll().map { it.id })
    }
}
