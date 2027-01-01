package com.subhashrelangi.arctrackr.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Main Room Database for ArcTrackr.
 */
@Database(
    entities = [
        Expense::class,
        TransactionEvidence::class,
        KnownFinancialAccount::class,
        TransactionCategory::class,
        UserCategoryRule::class,
        MerchantAlias::class,
        Budget::class,
        BudgetAlertState::class,
        DeletedTransactionTombstone::class,
        HistoricalImportSession::class,
        HistoricalImportItem::class,
        AccountBalanceObservation::class,
        AccountMetadata::class,
        RejectedFinancialAccount::class
    ],
    version = 14,
    exportSchema = true
)
@TypeConverters(KnownFinancialAccountConverters::class)
abstract class AppDatabase : RoomDatabase() {

    abstract fun expenseDao(): ExpenseDao
    abstract fun knownFinancialAccountDao(): KnownFinancialAccountDao
    abstract fun transactionCategoryDao(): TransactionCategoryDao
    abstract fun userCategoryRuleDao(): UserCategoryRuleDao
    abstract fun merchantAliasDao(): MerchantAliasDao
    abstract fun budgetDao(): BudgetDao
    abstract fun historicalImportDao(): HistoricalImportDao
    abstract fun accountBalanceDao(): AccountBalanceDao
    abstract fun rejectedFinancialAccountDao(): RejectedFinancialAccountDao

    companion object {
        const val DATABASE_VERSION = 14

        @Volatile
        private var INSTANCE: AppDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN relationshipType TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE expenses ADD COLUMN relationshipId TEXT DEFAULT NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_expenses_relationshipId ON expenses (relationshipId)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `known_financial_accounts` (
                        `id` TEXT NOT NULL,
                        `institutionId` TEXT,
                        `institutionName` TEXT,
                        `accountSuffix` TEXT NOT NULL,
                        `instrumentType` TEXT NOT NULL,
                        `confidence` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_accountSuffix` ON `known_financial_accounts` (`accountSuffix`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_institutionId` ON `known_financial_accounts` (`institutionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_instrumentType` ON `known_financial_accounts` (`instrumentType`)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN accountId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE expenses ADD COLUMN accountSuffix TEXT DEFAULT NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_expenses_accountId ON expenses (accountId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_expenses_accountSuffix ON expenses (accountSuffix)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Create transaction_categories table
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `transaction_categories` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `iconKey` TEXT NOT NULL,
                        `colorKey` TEXT NOT NULL,
                        `isSystem` INTEGER NOT NULL,
                        `isArchived` INTEGER NOT NULL,
                        `sortOrder` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_isArchived` ON `transaction_categories` (`isArchived`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_sortOrder` ON `transaction_categories` (`sortOrder`)")

                // 2. Add categoryId column to expenses
                db.execSQL("ALTER TABLE expenses ADD COLUMN categoryId TEXT DEFAULT NULL")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_expenses_categoryId ON expenses (categoryId)")

                // 3. Seed built-in system categories
                val now = System.currentTimeMillis()
                for (cat in BuiltInCategories.ALL) {
                    val isSys = if (cat.isSystem) 1 else 0
                    val isArch = if (cat.isArchived) 1 else 0
                    db.execSQL(
                        """
                        INSERT OR IGNORE INTO transaction_categories (id, name, iconKey, colorKey, isSystem, isArchived, sortOrder, createdAt, updatedAt)
                        VALUES ('${cat.id}', '${cat.name}', '${cat.iconKey}', '${cat.colorKey}', $isSys, $isArch, ${cat.sortOrder}, $now, $now)
                        """.trimIndent()
                    )
                }

                // 4. Migrate existing Expense.tag data to Expense.categoryId
                db.execSQL("UPDATE expenses SET categoryId = 'food_dining' WHERE tag = 'Food & Dining' OR tag = 'Food'")
                db.execSQL("UPDATE expenses SET categoryId = 'shopping' WHERE tag = 'Shopping'")
                db.execSQL("UPDATE expenses SET categoryId = 'transport' WHERE tag = 'Transport'")
                db.execSQL("UPDATE expenses SET categoryId = 'bills_utilities' WHERE tag = 'Bills & Utilities' OR tag = 'Bills'")
                db.execSQL("UPDATE expenses SET categoryId = 'entertainment' WHERE tag = 'Entertainment'")
                db.execSQL("UPDATE expenses SET categoryId = 'healthcare' WHERE tag = 'Healthcare'")
                db.execSQL("UPDATE expenses SET categoryId = 'travel' WHERE tag = 'Travel'")
                db.execSQL("UPDATE expenses SET categoryId = 'education' WHERE tag = 'Education'")
                db.execSQL("UPDATE expenses SET categoryId = 'transfer' WHERE tag = 'Transfer'")
                db.execSQL("UPDATE expenses SET categoryId = 'cash_withdrawal' WHERE tag = 'Cash Withdrawal'")
                db.execSQL("UPDATE expenses SET categoryId = 'income' WHERE tag = 'Income' OR tag = 'Salary' OR tag = 'Allowance' OR tag = 'Refund' OR tag = 'Gift'")
                db.execSQL("UPDATE expenses SET categoryId = 'other' WHERE tag = 'Other'")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Add categorySource column to expenses
                db.execSQL("ALTER TABLE expenses ADD COLUMN categorySource TEXT NOT NULL DEFAULT 'NONE'")

                // 2. Mark existing categorized transactions as USER_ASSIGNED so inference won't overwrite them
                db.execSQL("UPDATE expenses SET categorySource = 'USER_ASSIGNED' WHERE categoryId IS NOT NULL")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Create user_category_rules table and indices
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `user_category_rules` (
                        `id` TEXT NOT NULL,
                        `name` TEXT,
                        `matchType` TEXT NOT NULL,
                        `pattern` TEXT NOT NULL,
                        `normalizedPattern` TEXT NOT NULL,
                        `categoryId` TEXT NOT NULL,
                        `priority` INTEGER NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_normalizedPattern` ON `user_category_rules` (`normalizedPattern`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_categoryId` ON `user_category_rules` (`categoryId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_isEnabled` ON `user_category_rules` (`isEnabled`)")

                // 2. Create merchant_aliases table and indices
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `merchant_aliases` (
                        `id` TEXT NOT NULL,
                        `alias` TEXT NOT NULL,
                        `canonicalMerchant` TEXT NOT NULL,
                        `normalizedAlias` TEXT NOT NULL,
                        `isEnabled` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_normalizedAlias` ON `merchant_aliases` (`normalizedAlias`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_isEnabled` ON `merchant_aliases` (`isEnabled`)")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. Create budgets table and indices
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `budgets` (
                        `id` TEXT NOT NULL,
                        `name` TEXT NOT NULL,
                        `amountLimit` REAL NOT NULL,
                        `categoryId` TEXT DEFAULT NULL,
                        `periodType` TEXT NOT NULL,
                        `periodAnchor` INTEGER NOT NULL DEFAULT 1,
                        `warningThreshold` REAL NOT NULL DEFAULT 80.0,
                        `exceededThreshold` REAL NOT NULL DEFAULT 100.0,
                        `isEnabled` INTEGER NOT NULL DEFAULT 1,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_categoryId` ON `budgets` (`categoryId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_isEnabled` ON `budgets` (`isEnabled`)")

                // 2. Create budget_alert_states table and indices
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `budget_alert_states` (
                        `id` TEXT NOT NULL,
                        `budgetId` TEXT NOT NULL,
                        `periodStart` INTEGER NOT NULL,
                        `warningSent` INTEGER NOT NULL DEFAULT 0,
                        `exceededSent` INTEGER NOT NULL DEFAULT 0,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_budgetId` ON `budget_alert_states` (`budgetId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_periodStart` ON `budget_alert_states` (`periodStart`)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `deleted_transaction_tombstones` (
                        `sourceKey` TEXT NOT NULL,
                        `sourceType` TEXT NOT NULL,
                        `deletedAtMillis` INTEGER NOT NULL,
                        PRIMARY KEY(`sourceKey`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_transaction_tombstones_sourceType` ON `deleted_transaction_tombstones` (`sourceType`)")
            }
        }

        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN amountMinor INTEGER")
                // Keep the original REAL column and only backfill amounts that round-trip.
                db.execSQL("""
                    UPDATE expenses SET amountMinor = CAST(ROUND(amount * 100) AS INTEGER)
                    WHERE ABS(amount) < 90071992547409
                      AND ROUND(amount * 100) / 100.0 = amount
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE transaction_evidence (
                        expenseId INTEGER NOT NULL, sourceType TEXT NOT NULL, sourceKey TEXT NOT NULL,
                        provider TEXT NOT NULL, receivedAt INTEGER NOT NULL, transactionAt INTEGER NOT NULL,
                        timestampSource TEXT NOT NULL, status TEXT, currency TEXT, paymentRail TEXT,
                        referenceId TEXT, utr TEXT, rrn TEXT, upiTransactionId TEXT, upiId TEXT,
                        bank TEXT, cardSuffix TEXT, parserVersion INTEGER NOT NULL,
                        PRIMARY KEY (expenseId, sourceType, sourceKey),
                        FOREIGN KEY (expenseId) REFERENCES expenses(id) ON DELETE CASCADE
                    )
                """.trimIndent())
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `historical_import_sessions` (
                        `sessionId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        `startTimeMillis` INTEGER NOT NULL,
                        `endTimeMillis` INTEGER NOT NULL,
                        `origin` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `totalSelected` INTEGER NOT NULL,
                        `insertedCount` INTEGER NOT NULL,
                        `updatedCount` INTEGER NOT NULL,
                        `enrichedCount` INTEGER NOT NULL,
                        `duplicateCount` INTEGER NOT NULL,
                        `pendingReviewCount` INTEGER NOT NULL,
                        `rejectedCount` INTEGER NOT NULL,
                        `failedCount` INTEGER NOT NULL,
                        `unprocessedCount` INTEGER NOT NULL,
                        `totalAmountImported` REAL NOT NULL,
                        `totalIncomeImported` REAL NOT NULL,
                        `discoveryMessagesScanned` INTEGER NOT NULL,
                        `discoveryFinancialMessages` INTEGER NOT NULL,
                        `lastErrorCategory` TEXT,
                        `cancellationReason` TEXT,
                        `completedAt` INTEGER,
                        PRIMARY KEY(`sessionId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_sessions_state` ON `historical_import_sessions` (`state`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_sessions_updatedAt` ON `historical_import_sessions` (`updatedAt`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `historical_import_items` (
                        `sessionId` TEXT NOT NULL,
                        `candidateKey` TEXT NOT NULL,
                        `ordinal` INTEGER NOT NULL,
                        `smsId` TEXT NOT NULL,
                        `smsDateMillis` INTEGER NOT NULL,
                        `groupId` TEXT NOT NULL,
                        `isReturn` INTEGER NOT NULL,
                        `outcome` TEXT NOT NULL,
                        `expenseId` INTEGER,
                        `errorCategory` TEXT,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`sessionId`, `candidateKey`),
                        FOREIGN KEY(`sessionId`) REFERENCES `historical_import_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_items_sessionId_outcome` ON `historical_import_items` (`sessionId`, `outcome`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_items_sessionId_ordinal` ON `historical_import_items` (`sessionId`, `ordinal`)")
            }
        }

        /**
         * Phase 1.7.2 additive migration (v11 -> v12):
         * - Adds timestampSource (nullable) and timestampPrecision (default 'UNKNOWN_LEGACY') to expenses.
         * - Adds timestampPrecision (default 'UNKNOWN_LEGACY') to transaction_evidence.
         * - Adds lookup indices on transaction_evidence for sourceKey, referenceId, upiTransactionId, utr, rrn (TSD-016).
         * - Strictly preserves every existing row, id, dateMillis, amount, amountMinor, relationship, and session.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE expenses ADD COLUMN timestampSource TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE expenses ADD COLUMN timestampPrecision TEXT NOT NULL DEFAULT 'UNKNOWN_LEGACY'")
                db.execSQL("ALTER TABLE transaction_evidence ADD COLUMN timestampPrecision TEXT NOT NULL DEFAULT 'UNKNOWN_LEGACY'")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_evidence_sourceKey` ON `transaction_evidence` (`sourceKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_evidence_referenceId` ON `transaction_evidence` (`referenceId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_evidence_upiTransactionId` ON `transaction_evidence` (`upiTransactionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_evidence_utr` ON `transaction_evidence` (`utr`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_evidence_rrn` ON `transaction_evidence` (`rrn`)")
            }
        }

        /**
         * Phase 1.9.6 additive migration (v12 -> v13):
         * - Creates `account_balance_observations` for verified, estimated, manual, and secondary
         *   balance snapshots (strict integer paise, unique `(accountId, sourceKey, balanceType)`).
         * - Creates `account_metadata` for optional subtype, archive, tracking, credit limit & cycle data.
         * - NEVER fabricates opening balances; existing accounts start as UNKNOWN.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `account_balance_observations` (
                        `id` TEXT NOT NULL,
                        `accountId` TEXT NOT NULL,
                        `amountMinor` INTEGER NOT NULL,
                        `balanceType` TEXT NOT NULL,
                        `reliability` TEXT NOT NULL,
                        `source` TEXT NOT NULL,
                        `sourceKey` TEXT,
                        `transactionId` INTEGER,
                        `effectiveAtMillis` INTEGER NOT NULL,
                        `observedAtMillis` INTEGER NOT NULL,
                        `timestampPrecision` TEXT NOT NULL DEFAULT 'UNKNOWN_LEGACY',
                        `reconciliationState` TEXT NOT NULL DEFAULT 'NONE',
                        `discrepancyMinor` INTEGER,
                        `note` TEXT,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`accountId`) REFERENCES `known_financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_observations_accountId` ON `account_balance_observations` (`accountId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_observations_effectiveAtMillis` ON `account_balance_observations` (`effectiveAtMillis`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_observations_accountId_effectiveAtMillis` ON `account_balance_observations` (`accountId`, `effectiveAtMillis`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_account_balance_observations_accountId_sourceKey_balanceType` ON `account_balance_observations` (`accountId`, `sourceKey`, `balanceType`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `account_metadata` (
                        `accountId` TEXT NOT NULL,
                        `displayName` TEXT,
                        `accountSubtype` TEXT,
                        `isArchived` INTEGER NOT NULL DEFAULT 0,
                        `isTracked` INTEGER NOT NULL DEFAULT 1,
                        `creditLimitMinor` INTEGER,
                        `billingCycleDay` INTEGER,
                        `statementDay` INTEGER,
                        `paymentDueDay` INTEGER,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`accountId`),
                        FOREIGN KEY(`accountId`) REFERENCES `known_financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * Phase 1.10.2 Batch 2 additive migration (v13 -> v14 / AID-006):
         * - Creates `rejected_financial_accounts` for persistent, canonical, reversible
         *   account rejection preferences (no full account numbers, no raw SMS, no credentials).
         * - Strictly preserves all existing tables, rows, IDs, links, observations, and tombstones.
         * - Initially empty: never infers historical rejections from zero counts or missing accounts.
         */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rejected_financial_accounts` (
                        `id` TEXT NOT NULL,
                        `institutionId` TEXT,
                        `instrumentType` TEXT NOT NULL,
                        `accountSuffix` TEXT NOT NULL,
                        `rejectedAtMillis` INTEGER NOT NULL,
                        `reason` TEXT NOT NULL,
                        `displayLabel` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_rejected_financial_accounts_accountSuffix` ON `rejected_financial_accounts` (`accountSuffix`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_rejected_financial_accounts_institutionId` ON `rejected_financial_accounts` (`institutionId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_rejected_financial_accounts_instrumentType` ON `rejected_financial_accounts` (`instrumentType`)")
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_rejected_financial_accounts_institutionId_instrumentType_accountSuffix` ON `rejected_financial_accounts` (`institutionId`, `instrumentType`, `accountSuffix`)")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "arctrackr_database"
                )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14)
                .build()
                INSTANCE = instance
                instance
            }
        }

        /**
         * Creates an isolated in-memory database for fast, isolated unit and integration testing.
         */
        fun createInMemoryDatabase(context: Context): AppDatabase {
            return Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                AppDatabase::class.java
            )
            .allowMainThreadQueries()
            .build()
        }
    }
}
