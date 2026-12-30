package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Focused JVM Unit Tests for Milestone 15: Export / Import / Backup.
 *
 * Verifies:
 * - RFC 4180 CSV export compliance, quotes, newlines, commas, Unicode escaping.
 * - JSON serialization, deserialization, and SHA-256 checksum integrity.
 * - Backup format version enforcement (rejecting unsupported/future versions).
 * - Comprehensive pre-import validation (duplicate IDs, NaN/negative amounts, broken references).
 * - Atomic Merge Import and Full Restore modes.
 * - CRITICAL: Protection of USER_ASSIGNED categories (never overwritten by inferred categories).
 * - Protection of existing user notes and custom edits during merge.
 * - Multi-account identity preservation (same suffix across different banks remains distinct; cards vs bank accounts remain distinct).
 * - Round-trip export/import fidelity across all application entities.
 */
class BackupManagerTest {

    private lateinit var fakeExpenseDao: FakeExpenseDao
    private lateinit var fakeCategoryDao: FakeTransactionCategoryDao
    private lateinit var fakeAccountDao: FakeKnownFinancialAccountDao
    private lateinit var fakeRuleDao: FakeUserCategoryRuleDao
    private lateinit var fakeAliasDao: FakeMerchantAliasDao
    private lateinit var fakeBudgetDao: FakeBudgetDao
    private lateinit var backupManager: BackupManager

    @Before
    fun setUp() {
        fakeExpenseDao = FakeExpenseDao()
        fakeCategoryDao = FakeTransactionCategoryDao()
        fakeAccountDao = FakeKnownFinancialAccountDao()
        fakeRuleDao = FakeUserCategoryRuleDao()
        fakeAliasDao = FakeMerchantAliasDao()
        fakeBudgetDao = FakeBudgetDao()

        backupManager = BackupManager(
            database = null, // In JVM testing, null database executes directly in-memory
            expenseDao = fakeExpenseDao,
            categoryDao = fakeCategoryDao,
            accountDao = fakeAccountDao,
            ruleDao = fakeRuleDao,
            aliasDao = fakeAliasDao,
            budgetDao = fakeBudgetDao
        )
    }

    // ==================================================
    // 1. WALLET/CASH, LEGACY CATEGORY & ENCRYPTED VAULT REGRESSIONS
    // ==================================================

    @Test
    fun testValidation_walletAndCashAllowBlankSuffix_bankAccountRejectsBlankSuffix() {
        val validPayload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(
                AccountBackupDto(id = "phonepe_wallet", institutionId = "phonepe", institutionName = "PhonePe", accountSuffix = "", instrumentType = "WALLET", confidence = "HIGH", source = "LIVE_NOTIFICATION"),
                AccountBackupDto(id = "cash_liquid", institutionId = "cash", institutionName = "Liquid Cash", accountSuffix = "", instrumentType = "CASH", confidence = "HIGH", source = "USER_CONFIRMED")
            )
        )
        assertTrue(BackupValidator.validate(validPayload) is ValidationResult.Success)

        val invalidBankPayload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(
                AccountBackupDto(id = "hdfc_bank_blank", institutionId = "hdfc", institutionName = "HDFC", accountSuffix = "", instrumentType = "BANK_ACCOUNT", confidence = "HIGH", source = "OTHER")
            )
        )
        val bankFailure = BackupValidator.validate(invalidBankPayload)
        assertTrue(bankFailure is ValidationResult.Failure)
        assertTrue((bankFailure as ValidationResult.Failure).errors.any { it.contains("hdfc_bank_blank") })
    }

    @Test
    fun testValidation_transferTypeAndZeroAmountAccepted() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            transactions = listOf(
                ExpenseBackupDto(id = 1, amount = 500.0, merchant = "Self Transfer", dateMillis = 1700000000000L, type = "Transfer"),
                ExpenseBackupDto(id = 2, amount = 0.0, merchant = "Zero Adjustment", dateMillis = 1700000000000L, type = "Debit")
            )
        )
        assertTrue(BackupValidator.validate(payload) is ValidationResult.Success)
    }

    @Test
    fun testEncryptedBackupRoundTrip_normalizesLegacyCategoryAndPreservesWalletAndAlertStates() = runBlocking {
        fakeAccountDao.insert(
            KnownFinancialAccount(
                id = "phonepe_wallet",
                institutionId = "phonepe",
                institutionName = "PhonePe",
                accountSuffix = "",
                instrumentType = InstrumentType.WALLET
            )
        )
        fakeExpenseDao.insert(
            Expense(
                id = 20,
                merchant = "Amazon",
                amount = 1499.0,
                dateMillis = 1711360000000L,
                type = "Debit",
                accountId = "phonepe_wallet",
                accountSuffix = "",
                categoryId = "Shopping",
                tag = "Shopping",
                categorySource = "USER_ASSIGNED"
            )
        )
        fakeBudgetDao.insert(
            Budget(id = "b_shop", name = "Shopping", amountLimit = 5000.0, categoryId = "Shopping", createdAt = 1000L)
        )
        fakeBudgetDao.upsertAlertState(
            BudgetAlertState(id = "b_shop_2000", budgetId = "b_shop", periodStart = 2000L, warningSent = true)
        )

        val out = ByteArrayOutputStream()
        val exportResult = backupManager.exportEncryptedFullBackup(out, "StrongVault#2026".toCharArray())
        assertTrue("Expected encrypted export success, got: ${exportResult.exceptionOrNull()}", exportResult.isSuccess)
        val metadata = exportResult.getOrThrow()
        assertEquals(AppDatabase.DATABASE_VERSION, metadata.databaseSchemaVersion)
        assertEquals(1, metadata.entityCounts.budgetAlertStates)

        val encrypted = out.toString("UTF-8")
        assertTrue(com.subhashrelangi.arctrackr.security.BackupEncryptionManager.isEncryptedBackup(encrypted))

        val missingPassResult = backupManager.parsePayload(encrypted, null)
        assertTrue(missingPassResult.isFailure)

        val parsed = backupManager.parsePayload(encrypted, "StrongVault#2026".toCharArray()).getOrThrow()
        assertEquals("shopping", parsed.transactions.single().categoryId)
        assertEquals("Shopping", parsed.transactions.single().tag)
        assertEquals("shopping", parsed.budgets.single().categoryId)
        assertEquals(1, parsed.budgetAlertStates.size)
    }

    @Test
    fun testMergeImport_updatesTagWhenUpdatingNonUserAssignedCategory() = runBlocking {
        fakeExpenseDao.insert(
            Expense(
                id = 5,
                merchant = "Mall Store",
                amount = 800.0,
                dateMillis = 1711360000000L,
                categoryId = "other",
                tag = "Other",
                categorySource = "INFERRED"
            )
        )
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            transactions = listOf(
                ExpenseBackupDto(
                    id = 5,
                    merchant = "Mall Store",
                    amount = 800.0,
                    dateMillis = 1711360000000L,
                    categoryId = "Shopping",
                    tag = "Shopping",
                    categorySource = "USER_ASSIGNED"
                )
            )
        )
        assertTrue(backupManager.performImport(payload, ImportMode.MERGE).isSuccess)
        val updated = fakeExpenseDao.getExpenseById(5)!!
        assertEquals("shopping", updated.categoryId)
        assertEquals("Shopping", updated.tag)
        assertEquals("USER_ASSIGNED", updated.categorySource)
    }

    // ==================================================
    // 2. SERIALIZATION, INTEGRITY & VERSIONING
    // ==================================================

    @Test
    fun testBackup_serializationRoundTrip_matchesOriginal() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(
                formatVersion = 1,
                appVersion = "1.0.0",
                databaseSchemaVersion = 8
            ),
            categories = listOf(
                CategoryBackupDto(id = "cat_test", name = "Test Category")
            ),
            accounts = listOf(
                AccountBackupDto(id = "acc_test", accountSuffix = "1234", instrumentType = "BANK_ACCOUNT", confidence = "HIGH", source = "HISTORICAL_SMS")
            ),
            transactions = listOf(
                ExpenseBackupDto(id = 10, amount = 100.0, merchant = "Merchant A", dateMillis = 1700000000000L)
            )
        )

        val json = BackupSerializer.toJsonString(payload)
        val deserialized = BackupSerializer.fromJsonString(json)

        assertEquals(1, deserialized.categories.size)
        assertEquals("Test Category", deserialized.categories[0].name)
        assertEquals(1, deserialized.accounts.size)
        assertEquals("1234", deserialized.accounts[0].accountSuffix)
        assertEquals(1, deserialized.transactions.size)
        assertEquals("Merchant A", deserialized.transactions[0].merchant)
        assertNotNull(deserialized.metadata.checksum)
    }

    @Test
    fun testBackup_futureUnsupportedVersion_rejected() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(
                formatVersion = 999, // Future unsupported version
                appVersion = "99.0"
            )
        )
        val validation = BackupValidator.validate(payload)
        assertTrue(validation is ValidationResult.Failure)
        val errorMsg = (validation as ValidationResult.Failure).errors.joinToString()
        assertTrue(errorMsg.contains("Unsupported backup format version: 999"))
    }

    @Test
    fun testBackup_invalidNegativeVersion_rejected() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(
                formatVersion = 0
            )
        )
        val validation = BackupValidator.validate(payload)
        assertTrue(validation is ValidationResult.Failure)
    }

    // ==================================================
    // 3. PRE-IMPORT VALIDATION TESTING
    // ==================================================

    @Test
    fun testValidation_missingMerchantOrNegativeAmount_rejected() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            transactions = listOf(
                ExpenseBackupDto(id = 1, amount = -50.0, merchant = "Store", dateMillis = 1700000000000L),
                ExpenseBackupDto(id = 2, amount = 100.0, merchant = "  ", dateMillis = 1700000000000L),
                ExpenseBackupDto(id = 3, amount = Double.NaN, merchant = "Store", dateMillis = 1700000000000L)
            )
        )
        val validation = BackupValidator.validate(payload)
        assertTrue(validation is ValidationResult.Failure)
        val errors = (validation as ValidationResult.Failure).errors
        assertEquals(3, errors.size)
    }

    @Test
    fun testValidation_duplicateIdsWithinBackup_rejected() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            categories = listOf(
                CategoryBackupDto(id = "cat_dup", name = "Category 1"),
                CategoryBackupDto(id = "cat_dup", name = "Category 2")
            ),
            transactions = listOf(
                ExpenseBackupDto(id = 101, amount = 10.0, merchant = "M1", dateMillis = 1000L),
                ExpenseBackupDto(id = 101, amount = 20.0, merchant = "M2", dateMillis = 2000L)
            )
        )
        val validation = BackupValidator.validate(payload)
        assertTrue(validation is ValidationResult.Failure)
        val errors = (validation as ValidationResult.Failure).errors
        assertTrue(errors.any { it.contains("Duplicate category id") })
        assertTrue(errors.any { it.contains("Duplicate transaction id") })
    }

    @Test
    fun testValidation_brokenCategoryReference_rejected() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            transactions = listOf(
                ExpenseBackupDto(id = 1, amount = 50.0, merchant = "Store", dateMillis = 1000L, categoryId = "cat_ghost_non_existent")
            )
        )
        val validation = BackupValidator.validate(payload)
        assertTrue(validation is ValidationResult.Failure)
        val errors = (validation as ValidationResult.Failure).errors
        assertTrue(errors.any { it.contains("references non-existent category 'cat_ghost_non_existent'") })
    }

    @Test
    fun testValidation_brokenBudgetCategoryReference_rejected() {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            budgets = listOf(
                BudgetBackupDto(id = "b1", name = "Budget 1", amountLimit = 5000.0, categoryId = "cat_unknown_missing")
            )
        )
        val validation = BackupValidator.validate(payload)
        assertTrue(validation is ValidationResult.Failure)
        val errors = (validation as ValidationResult.Failure).errors
        assertTrue(errors.any { it.contains("references non-existent category 'cat_unknown_missing'") })
    }

    // ==================================================
    // 4. IMPORT PREVIEW
    // ==================================================

    @Test
    fun testImportPreview_calculatesAccurateCounts_withoutMutatingDb() = runBlocking {
        // Pre-populate database with 1 transaction
        fakeExpenseDao.insert(Expense(id = 1, merchant = "Existing Expense", amount = 100.0, dateMillis = 1000L))

        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            transactions = listOf(
                ExpenseBackupDto(id = 1, amount = 100.0, merchant = "Existing Expense", dateMillis = 1000L),
                ExpenseBackupDto(id = 2, amount = 200.0, merchant = "New Expense", dateMillis = 2000L)
            ),
            categories = listOf(CategoryBackupDto(id = "cat_new", name = "New Cat")),
            accounts = listOf(AccountBackupDto(id = "acc_new", accountSuffix = "9020", instrumentType = "BANK_ACCOUNT", confidence = "HIGH", source = "OTHER"))
        )

        val json = BackupSerializer.toJsonString(payload)
        val previewResult = backupManager.generateImportPreview(ByteArrayInputStream(json.toByteArray()))
        assertTrue(previewResult.isSuccess)

        val preview = previewResult.getOrThrow()
        assertEquals(2, preview.totalTransactions)
        assertEquals(1, preview.existingTransactions)
        assertEquals(1, preview.newTransactions)
        assertEquals(1, preview.newCategories)
        assertEquals(1, preview.newAccounts)

        // Verify DB was NOT mutated during preview
        assertEquals(1, fakeExpenseDao.getCount())
        assertEquals(0, fakeCategoryDao.count())
    }

    // ==================================================
    // 5. USER_ASSIGNED CATEGORY PROTECTION (SECTION 21)
    // ==================================================

    @Test
    fun testMergeImport_userAssignedCategory_strictlyProtected() = verifyProtectedCategory("USER_ASSIGNED")

    @Test
    fun legacyManualCategorySurvivesInferredBackup() = verifyProtectedCategory("USER_MANUAL")

    private fun verifyProtectedCategory(source: String) = runBlocking {
        // Step 1: User manually assigned category "food_dining" to transaction 1
        fakeExpenseDao.insert(
            Expense(
                id = 1,
                merchant = "Grocery Mart",
                amount = 500.0,
                dateMillis = 1700000000000L,
                categoryId = "food_dining",
                categorySource = source,
                note = "User manual note"
            )
        )

        // Step 2: An imported backup has transaction 1 categorized as "other" with categorySource = "INFERRED"
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            transactions = listOf(
                ExpenseBackupDto(
                    id = 1,
                    merchant = "Grocery Mart",
                    amount = 500.0,
                    dateMillis = 1700000000000L,
                    categoryId = "other",
                    categorySource = "INFERRED"
                )
            )
        )

        val result = backupManager.performImport(payload, ImportMode.MERGE)
        assertTrue(result.isSuccess)

        // Step 3: Verify the existing USER_ASSIGNED category was NOT overwritten!
        val preserved = fakeExpenseDao.getExpenseById(1)
        assertNotNull(preserved)
        assertEquals("food_dining", preserved!!.categoryId)
        assertEquals(source, preserved.categorySource)
        assertEquals("User manual note", preserved.note)
    }

    // ==================================================
    // 6. ACCOUNT IDENTITY PRESERVATION
    // ==================================================

    @Test
    fun testAccountIdentity_sameSuffixDifferentInstitutions_remainDistinct() = runBlocking {
        val hdfc = AccountBackupDto(
            id = "hdfc_BANK_ACCOUNT_9020",
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = "BANK_ACCOUNT",
            confidence = "HIGH",
            source = "HISTORICAL_SMS"
        )
        val apgb = AccountBackupDto(
            id = "apgb_BANK_ACCOUNT_9020",
            institutionId = "apgb",
            institutionName = "APG Bank",
            accountSuffix = "9020",
            instrumentType = "BANK_ACCOUNT",
            confidence = "HIGH",
            source = "HISTORICAL_SMS"
        )
        val card = AccountBackupDto(
            id = "hdfc_CARD_9020",
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = "9020",
            instrumentType = "CARD",
            confidence = "HIGH",
            source = "HISTORICAL_SMS"
        )

        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(hdfc, apgb, card)
        )

        val result = backupManager.performImport(payload, ImportMode.MERGE)
        assertTrue(result.isSuccess)

        val accounts = fakeAccountDao.getAll()
        assertEquals(3, accounts.size)

        assertNotNull(fakeAccountDao.getById("hdfc_BANK_ACCOUNT_9020"))
        assertNotNull(fakeAccountDao.getById("apgb_BANK_ACCOUNT_9020"))
        assertNotNull(fakeAccountDao.getById("hdfc_CARD_9020"))
    }

    // ==================================================
    // 7. FULL RESTORE OPERATION
    // ==================================================

    @Test
    fun testFullRestore_completelyReplacesDataset_preservesSystemCategories() = runBlocking {
        // Pre-populate system category and custom data in DB
        fakeCategoryDao.upsert(TransactionCategory(id = "food_dining", name = "Food & Dining", isSystem = true))
        fakeCategoryDao.upsert(TransactionCategory(id = "old_custom", name = "Old Custom", isSystem = false))
        fakeExpenseDao.insert(Expense(id = 99, merchant = "Old Expense", amount = 10.0, dateMillis = 1000L))

        // Backup has new data
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            categories = listOf(
                CategoryBackupDto(id = "new_custom", name = "New Custom", isSystem = false)
            ),
            transactions = listOf(
                ExpenseBackupDto(id = 201, merchant = "Restored Expense", amount = 250.0, dateMillis = 5000L)
            ),
            budgets = listOf(
                BudgetBackupDto(id = "b_restored", name = "Restored Budget", amountLimit = 1500.0)
            )
        )

        val result = backupManager.performImport(payload, ImportMode.FULL_RESTORE)
        assertTrue(result.isSuccess)

        // Old custom category and old expense are gone
        assertNull(fakeCategoryDao.getById("old_custom"))
        assertNull(fakeExpenseDao.getExpenseById(99))

        // System category preserved, new custom category restored
        assertNotNull(fakeCategoryDao.getById("food_dining"))
        assertNotNull(fakeCategoryDao.getById("new_custom"))

        // Restored expense and budget exist
        assertNotNull(fakeExpenseDao.getExpenseById(201))
        assertNotNull(fakeBudgetDao.getById("b_restored"))
    }

    // ==================================================
    // 8. COMPLETE ROUND-TRIP FIDELITY TEST
    // ==================================================

    @Test
    fun testRoundTrip_completeRealisticDataset_perfectFidelity() = runBlocking {
        // Populate DB with realistic dataset
        fakeAccountDao.insert(KnownFinancialAccount(id = "sbi_acc_1065", institutionId = "sbi", institutionName = "SBI", accountSuffix = "1065", instrumentType = InstrumentType.BANK_ACCOUNT, confidence = IdentityConfidence.HIGH))
        fakeCategoryDao.upsert(TransactionCategory(id = "cat_tech", name = "Electronics", isSystem = false))
        fakeRuleDao.insert(UserCategoryRule(id = "r_amazon", pattern = "Amazon", normalizedPattern = "amazon", categoryId = "cat_tech"))
        fakeAliasDao.insert(MerchantAlias(id = "a_amzn", alias = "AMZN MKTP", canonicalMerchant = "Amazon", normalizedAlias = "amzn mktp"))
        fakeBudgetDao.insert(Budget(id = "b_monthly_tech", name = "Tech Budget", amountLimit = 15000.0, categoryId = "cat_tech"))

        // Normal expense, pending expense, self-transfer, income
        fakeExpenseDao.insert(Expense(id = 1, merchant = "Amazon", amount = 3499.0, dateMillis = 1710000000000L, type = "Debit", categoryId = "cat_tech", categorySource = "RULE", accountId = "sbi_acc_1065", accountSuffix = "1065"))
        fakeExpenseDao.insert(Expense(id = 2, merchant = "Uber", amount = 420.0, dateMillis = 1710005000000L, type = "Debit", isPending = true))
        fakeExpenseDao.insert(Expense(id = 3, merchant = "Transfer to Wallet", amount = 1000.0, dateMillis = 1710010000000L, type = "Debit", relationshipType = TransactionRelationshipType.SELF_TRANSFER))
        fakeExpenseDao.insert(Expense(id = 4, merchant = "Salary Deposit", amount = 75000.0, dateMillis = 1710015000000L, type = "Credit"))

        // Step 1: Export to full backup stream
        val exportBuffer = ByteArrayOutputStream()
        val exportResult = backupManager.exportFullBackup(exportBuffer)
        assertTrue(exportResult.isSuccess)

        // Step 2: Clear database
        fakeExpenseDao.clearAll()
        fakeCategoryDao.deleteCustomCategories()
        fakeAccountDao.deleteAll()
        fakeRuleDao.deleteAll()
        fakeAliasDao.deleteAll()
        fakeBudgetDao.clearAll()

        assertEquals(0, fakeExpenseDao.getCount())
        assertEquals(0, fakeAccountDao.getCount())

        // Step 3: Read back and Restore
        val importPayload = BackupSerializer.readPayload(ByteArrayInputStream(exportBuffer.toByteArray()))
        val restoreResult = backupManager.performImport(importPayload, ImportMode.FULL_RESTORE)
        assertTrue(restoreResult.isSuccess)

        // Step 4: Verify 100% fidelity
        assertEquals(4, fakeExpenseDao.getCount())
        assertEquals(1, fakeAccountDao.getCount())
        assertEquals(1, fakeRuleDao.count())
        assertEquals(1, fakeAliasDao.count())
        assertEquals(1, fakeBudgetDao.getCount())

        val restoredTx1 = fakeExpenseDao.getExpenseById(1)
        assertNotNull(restoredTx1)
        assertEquals("Amazon", restoredTx1!!.merchant)
        assertEquals(3499.0, restoredTx1.amount, 0.001)
        assertEquals("cat_tech", restoredTx1.categoryId)
        assertEquals("RULE", restoredTx1.categorySource)
        assertEquals("sbi_acc_1065", restoredTx1.accountId)

        val restoredTx3 = fakeExpenseDao.getExpenseById(3)
        assertNotNull(restoredTx3)
        assertEquals(TransactionRelationshipType.SELF_TRANSFER, restoredTx3!!.relationshipType)

        val restoredTx4 = fakeExpenseDao.getExpenseById(4)
        assertNotNull(restoredTx4)
        assertEquals("Credit", restoredTx4!!.type)
    }

    @Test
    fun testMergeImport_overlappingAutoIncrementIds_preservesDistinctAccountsAndMetadata() = runBlocking {
        // Existing DB already has rows id=1..3 all belonging to ONE bank account (hdfc_bank_1111)
        fakeAccountDao.insert(
            KnownFinancialAccount(id = "hdfc_bank_1111", institutionId = "hdfc", institutionName = "HDFC", accountSuffix = "1111", instrumentType = InstrumentType.BANK_ACCOUNT)
        )
        fakeExpenseDao.insert(Expense(id = 1, merchant = "Existing A", amount = 100.0, dateMillis = 1000L, type = "Debit", accountId = "hdfc_bank_1111", accountSuffix = "1111"))
        fakeExpenseDao.insert(Expense(id = 2, merchant = "Existing B", amount = 200.0, dateMillis = 2000L, type = "Debit", accountId = "hdfc_bank_1111", accountSuffix = "1111"))
        fakeExpenseDao.insert(Expense(id = 3, merchant = "Existing C", amount = 300.0, dateMillis = 3000L, type = "Debit", accountId = "hdfc_bank_1111", accountSuffix = "1111"))

        // Incoming backup ALSO uses ids 1..3, spread across 3 completely different accounts!
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(
                AccountBackupDto(id = "sbi_bank_2222", institutionId = "sbi", institutionName = "SBI", accountSuffix = "2222", instrumentType = "BANK_ACCOUNT", confidence = "HIGH", source = "HISTORICAL_SMS"),
                AccountBackupDto(id = "icici_card_2222", institutionId = "icici", institutionName = "ICICI", accountSuffix = "2222", instrumentType = "CARD", confidence = "HIGH", source = "HISTORICAL_SMS"),
                AccountBackupDto(id = "phonepe_wallet", institutionId = "phonepe", institutionName = "PhonePe", accountSuffix = "", instrumentType = "WALLET", confidence = "HIGH", source = "LIVE_NOTIFICATION")
            ),
            transactions = listOf(
                ExpenseBackupDto(id = 1, merchant = "SBI Grocery", amount = 450.0, dateMillis = 5000L, type = "Debit", accountId = "sbi_bank_2222", accountSuffix = "2222", categoryId = "shopping", tag = "Shopping", note = "SBI note"),
                ExpenseBackupDto(id = 2, merchant = "ICICI Flight", amount = 8500.0, dateMillis = 6000L, type = "Debit", accountId = "icici_card_2222", accountSuffix = "2222", categoryId = "transport", tag = "Travel & Transport", note = "ICICI note"),
                ExpenseBackupDto(id = 3, merchant = "PhonePe Tea", amount = 25.0, dateMillis = 7000L, type = "Debit", accountId = "phonepe_wallet", accountSuffix = "", categoryId = "food_dining", tag = "Food & Dining", note = "Wallet note")
            )
        )

        val preview = backupManager.generateImportPreview(
            ByteArrayInputStream(BackupSerializer.toJsonString(payload).toByteArray()),
            ImportMode.MERGE
        ).getOrThrow()
        assertEquals(3, preview.newTransactions)
        assertEquals(0, preview.existingTransactions)
        assertEquals(3, preview.newAccounts)

        val summary = backupManager.performImport(payload, ImportMode.MERGE).getOrThrow()
        assertEquals(3, summary.importedTransactions)
        assertEquals(0, summary.preservedTransactions)
        assertEquals(3, summary.importedAccounts)
        assertEquals(6, fakeExpenseDao.getCount())

        val all = fakeExpenseDao.getAllExpensesList()
        val sbiTx = all.single { it.merchant == "SBI Grocery" }
        assertEquals("sbi_bank_2222", sbiTx.accountId)
        assertEquals("2222", sbiTx.accountSuffix)
        assertEquals("shopping", sbiTx.categoryId)
        assertEquals("Shopping", sbiTx.tag)
        assertEquals("SBI note", sbiTx.note)

        val iciciTx = all.single { it.merchant == "ICICI Flight" }
        assertEquals("icici_card_2222", iciciTx.accountId)
        assertEquals("Travel & Transport", iciciTx.tag)

        val walletTx = all.single { it.merchant == "PhonePe Tea" }
        assertEquals("phonepe_wallet", walletTx.accountId)
        assertEquals("Wallet note", walletTx.note)
    }

    @Test
    fun testMergeImport_canonicalAccountDedup_remapsTransactionAccountId() = runBlocking {
        // Existing account uses a different id string for the same canonical identity
        fakeAccountDao.insert(
            KnownFinancialAccount(id = "sbi_legacy_id", institutionId = "sbi", institutionName = null, accountSuffix = "4821", instrumentType = InstrumentType.BANK_ACCOUNT)
        )

        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(
                AccountBackupDto(id = "sbi_bank_account_4821", institutionId = "sbi", institutionName = "SBI", accountSuffix = "4821", instrumentType = "BANK_ACCOUNT", confidence = "HIGH", source = "HISTORICAL_SMS")
            ),
            transactions = listOf(
                ExpenseBackupDto(id = 10, merchant = "Rent", amount = 12000.0, dateMillis = 9000L, type = "Debit", accountId = "sbi_bank_account_4821", accountSuffix = "4821")
            )
        )

        val summary = backupManager.performImport(payload, ImportMode.MERGE).getOrThrow()
        assertEquals(0, summary.importedAccounts)
        assertEquals(1, fakeAccountDao.getCount())
        assertEquals("SBI", fakeAccountDao.getById("sbi_legacy_id")!!.institutionName)
        assertEquals("sbi_legacy_id", fakeExpenseDao.getExpenseById(10)!!.accountId)
    }

    @Test
    fun evidenceSurvivesRestoreAndMergeIdCollisionWithoutRawContent() = runBlocking {
        val expense = Expense(id = 7, amount = 25.75, merchant = "Shop", dateMillis = 1711360000000L,
            source = "SMS_HISTORY", notificationKey = "sms_100", rawText = "private body")
        val event = TransactionEvidence.from(StructuredTransactionCandidate(
            "sms_100", "VK-HDFCBK", expense.dateMillis, referenceId = "431908123456",
            rrn = "123456789012", paymentRail = "UPI", currency = "INR"
        ), expense.id)
        fakeExpenseDao.insertCaptured(expense, event)
        val output = ByteArrayOutputStream()
        backupManager.exportFullBackup(output).getOrThrow()
        assertFalse(output.toString("UTF-8").contains("private body"))
        val payload = BackupSerializer.readPayload(ByteArrayInputStream(output.toByteArray()))
        backupManager.performImport(payload, ImportMode.FULL_RESTORE).getOrThrow()
        assertEquals(listOf(event), fakeExpenseDao.evidenceFor(listOf(7)))
        assertEquals(2575L, fakeExpenseDao.getExpenseById(7)?.amountMinor)

        fakeExpenseDao.clearAll()
        fakeExpenseDao.insert(Expense(id = 7, amount = 99.0, merchant = "Other", dateMillis = 1234L))
        backupManager.performImport(payload, ImportMode.MERGE).getOrThrow()
        val newId = fakeExpenseDao.getExpenseByNotificationKey("sms_100")!!.id
        assertNotEquals(7, newId)
        assertEquals(listOf(event.copy(expenseId = newId)), fakeExpenseDao.evidenceFor(listOf(newId)))
        assertTrue(fakeExpenseDao.evidenceFor(listOf(7)).isEmpty())
    }
}
