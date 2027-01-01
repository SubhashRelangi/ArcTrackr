package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.AccountBackupDto
import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.BackupSerializer
import com.subhashrelangi.arctrackr.backup.ExpenseBackupDto
import com.subhashrelangi.arctrackr.backup.ImportMode
import com.subhashrelangi.arctrackr.backup.RejectedAccountBackupDto
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccountDao
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.SuffixEvidenceKind
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch

/**
 * Phase 1.10.2 Batch 2 — Real Room v14 Migration, Persistent Rejection (AID-006),
 * Atomic Conditional Backfill (RCS-005), Rollback, Concurrency & Backup Compatibility
 * instrumentation tests running on isolated Pixel_9 emulator.
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch2RejectionAndMigrationDeviceTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var recon: AccountReconciliationManager
    private lateinit var backfiller: AccountReconciliationBackfiller
    private val cleanupDbs = mutableListOf<String>()
    private val baseTime = 1767300000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = AppDatabase.createInMemoryDatabase(context)
        accountRepo = KnownFinancialAccountRepository(
            database.knownFinancialAccountDao(),
            database.rejectedFinancialAccountDao()
        )
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, database.expenseDao())
        recon = AccountReconciliationManager(database.expenseDao(), accountRepo, database)
        backfiller = AccountReconciliationBackfiller(database.expenseDao(), accountRepo, matcher, database.accountBalanceDao())
        TransactionPersistenceManager.ensureInitialized(database)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        database.close()
        cleanupDbs.forEach { context.deleteDatabase(it) }
    }

    private fun tempDb(name: String): String {
        cleanupDbs.add(name)
        context.deleteDatabase(name)
        return name
    }

    private fun createV13Schema(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS `expenses` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `amount` REAL NOT NULL, `merchant` TEXT NOT NULL, `dateMillis` INTEGER NOT NULL, `type` TEXT NOT NULL, `notificationKey` TEXT NOT NULL, `isPending` INTEGER NOT NULL, `rawText` TEXT, `tag` TEXT, `note` TEXT, `source` TEXT NOT NULL, `relationshipType` TEXT, `relationshipId` TEXT, `accountId` TEXT, `accountSuffix` TEXT, `categoryId` TEXT, `categorySource` TEXT NOT NULL, `amountMinor` INTEGER, `timestampSource` TEXT DEFAULT NULL, `timestampPrecision` TEXT NOT NULL DEFAULT 'UNKNOWN_LEGACY')""")
        listOf("notificationKey", "dateMillis", "isPending", "relationshipId", "accountId", "accountSuffix", "categoryId").forEach {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_$it` ON `expenses` (`$it`)")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS `transaction_evidence` (`expenseId` INTEGER NOT NULL, `sourceType` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, `provider` TEXT NOT NULL, `receivedAt` INTEGER NOT NULL, `transactionAt` INTEGER NOT NULL, `timestampSource` TEXT NOT NULL, `status` TEXT, `currency` TEXT, `paymentRail` TEXT, `referenceId` TEXT, `utr` TEXT, `rrn` TEXT, `upiTransactionId` TEXT, `upiId` TEXT, `bank` TEXT, `cardSuffix` TEXT, `parserVersion` INTEGER NOT NULL, `timestampPrecision` TEXT NOT NULL DEFAULT 'UNKNOWN_LEGACY', PRIMARY KEY(`expenseId`, `sourceType`, `sourceKey`), FOREIGN KEY(`expenseId`) REFERENCES `expenses`(`id`) ON DELETE CASCADE)""")
        listOf("sourceKey", "referenceId", "upiTransactionId", "utr", "rrn").forEach {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_evidence_$it` ON `transaction_evidence` (`$it`)")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS `known_financial_accounts` (`id` TEXT NOT NULL, `institutionId` TEXT, `institutionName` TEXT, `accountSuffix` TEXT NOT NULL, `instrumentType` TEXT NOT NULL, `confidence` TEXT NOT NULL, `source` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        listOf("accountSuffix", "institutionId", "instrumentType").forEach {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_$it` ON `known_financial_accounts` (`$it`)")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS `transaction_categories` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `iconKey` TEXT NOT NULL, `colorKey` TEXT NOT NULL, `isSystem` INTEGER NOT NULL, `isArchived` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_isArchived` ON `transaction_categories` (`isArchived`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_sortOrder` ON `transaction_categories` (`sortOrder`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `user_category_rules` (`id` TEXT NOT NULL, `name` TEXT, `matchType` TEXT NOT NULL, `pattern` TEXT NOT NULL, `normalizedPattern` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `priority` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        listOf("normalizedPattern", "categoryId", "isEnabled").forEach {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_$it` ON `user_category_rules` (`$it`)")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS `merchant_aliases` (`id` TEXT NOT NULL, `alias` TEXT NOT NULL, `canonicalMerchant` TEXT NOT NULL, `normalizedAlias` TEXT NOT NULL, `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_normalizedAlias` ON `merchant_aliases` (`normalizedAlias`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_isEnabled` ON `merchant_aliases` (`isEnabled`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `budgets` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `amountLimit` REAL NOT NULL, `categoryId` TEXT, `periodType` TEXT NOT NULL, `periodAnchor` INTEGER NOT NULL DEFAULT 1, `warningThreshold` REAL NOT NULL DEFAULT 80.0, `exceededThreshold` REAL NOT NULL DEFAULT 100.0, `isEnabled` INTEGER NOT NULL DEFAULT 1, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_categoryId` ON `budgets` (`categoryId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_isEnabled` ON `budgets` (`isEnabled`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `budget_alert_states` (`id` TEXT NOT NULL, `budgetId` TEXT NOT NULL, `periodStart` INTEGER NOT NULL, `warningSent` INTEGER NOT NULL DEFAULT 0, `exceededSent` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_budgetId` ON `budget_alert_states` (`budgetId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_periodStart` ON `budget_alert_states` (`periodStart`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `deleted_transaction_tombstones` (`sourceKey` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `deletedAtMillis` INTEGER NOT NULL, PRIMARY KEY(`sourceKey`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_transaction_tombstones_sourceType` ON `deleted_transaction_tombstones` (`sourceType`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `historical_import_sessions` (`sessionId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, `startTimeMillis` INTEGER NOT NULL, `endTimeMillis` INTEGER NOT NULL, `origin` TEXT NOT NULL, `state` TEXT NOT NULL, `totalSelected` INTEGER NOT NULL, `insertedCount` INTEGER NOT NULL, `updatedCount` INTEGER NOT NULL, `enrichedCount` INTEGER NOT NULL, `duplicateCount` INTEGER NOT NULL, `pendingReviewCount` INTEGER NOT NULL, `rejectedCount` INTEGER NOT NULL, `failedCount` INTEGER NOT NULL, `unprocessedCount` INTEGER NOT NULL, `totalAmountImported` REAL NOT NULL, `totalIncomeImported` REAL NOT NULL, `discoveryMessagesScanned` INTEGER NOT NULL, `discoveryFinancialMessages` INTEGER NOT NULL, `lastErrorCategory` TEXT, `cancellationReason` TEXT, `completedAt` INTEGER, PRIMARY KEY(`sessionId`))""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_sessions_state` ON `historical_import_sessions` (`state`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_sessions_updatedAt` ON `historical_import_sessions` (`updatedAt`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `historical_import_items` (`sessionId` TEXT NOT NULL, `candidateKey` TEXT NOT NULL, `ordinal` INTEGER NOT NULL, `smsId` TEXT NOT NULL, `smsDateMillis` INTEGER NOT NULL, `groupId` TEXT NOT NULL, `isReturn` INTEGER NOT NULL, `outcome` TEXT NOT NULL, `expenseId` INTEGER, `errorCategory` TEXT, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`sessionId`, `candidateKey`), FOREIGN KEY(`sessionId`) REFERENCES `historical_import_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_items_sessionId_outcome` ON `historical_import_items` (`sessionId`, `outcome`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_items_sessionId_ordinal` ON `historical_import_items` (`sessionId`, `ordinal`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `account_balance_observations` (`id` TEXT NOT NULL, `accountId` TEXT NOT NULL, `amountMinor` INTEGER NOT NULL, `balanceType` TEXT NOT NULL, `reliability` TEXT NOT NULL, `source` TEXT NOT NULL, `sourceKey` TEXT, `transactionId` INTEGER, `effectiveAtMillis` INTEGER NOT NULL, `observedAtMillis` INTEGER NOT NULL, `timestampPrecision` TEXT NOT NULL DEFAULT 'UNKNOWN_LEGACY', `reconciliationState` TEXT NOT NULL DEFAULT 'NONE', `discrepancyMinor` INTEGER, `note` TEXT, PRIMARY KEY(`id`), FOREIGN KEY(`accountId`) REFERENCES `known_financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_observations_accountId` ON `account_balance_observations` (`accountId`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_observations_effectiveAtMillis` ON `account_balance_observations` (`effectiveAtMillis`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_account_balance_observations_accountId_effectiveAtMillis` ON `account_balance_observations` (`accountId`, `effectiveAtMillis`)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_account_balance_observations_accountId_sourceKey_balanceType` ON `account_balance_observations` (`accountId`, `sourceKey`, `balanceType`)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `account_metadata` (`accountId` TEXT NOT NULL, `displayName` TEXT, `accountSubtype` TEXT, `isArchived` INTEGER NOT NULL DEFAULT 0, `isTracked` INTEGER NOT NULL DEFAULT 1, `creditLimitMinor` INTEGER, `billingCycleDay` INTEGER, `statementDay` INTEGER, `paymentDueDay` INTEGER, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`accountId`), FOREIGN KEY(`accountId`) REFERENCES `known_financial_accounts`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)""")
    }

    private fun seedRepresentativeV13(db: SupportSQLiteDatabase) {
        // 5 registered instruments (including shared suffix 1234, confirmed & inferred)
        db.execSQL("INSERT INTO known_financial_accounts VALUES ('hdfc_bank_account_1234','hdfc','HDFC Bank','1234','BANK_ACCOUNT','HIGH','HISTORICAL_SMS',$baseTime,$baseTime)")
        db.execSQL("INSERT INTO known_financial_accounts VALUES ('ippb_bank_account_1234','ippb','IPPB','1234','BANK_ACCOUNT','HIGH','USER_CONFIRMED',$baseTime,$baseTime)")
        db.execSQL("INSERT INTO known_financial_accounts VALUES ('sbi_bank_account_5678','sbi','SBI','5678','BANK_ACCOUNT','HIGH','USER_CONFIRMED',$baseTime,$baseTime)")
        db.execSQL("INSERT INTO known_financial_accounts VALUES ('hdfc_card_9020','hdfc','HDFC Bank','9020','CARD','HIGH','HISTORICAL_SMS',$baseTime,$baseTime)")
        db.execSQL("INSERT INTO known_financial_accounts VALUES ('phonepe_wallet','phonepe','PhonePe Wallet','','WALLET','HIGH','USER_CONFIRMED',$baseTime,$baseTime)")

        // 21 financial transactions + 22 transaction_evidence rows
        for (i in 1..21) {
            val acctId = when (i % 5) {
                0 -> "ippb_bank_account_1234"
                1 -> "hdfc_bank_account_1234"
                2 -> "sbi_bank_account_5678"
                3 -> "hdfc_card_9020"
                else -> "phonepe_wallet"
            }
            val suffix = when (i % 5) {
                0, 1 -> "1234"; 2 -> "5678"; 3 -> "9020"; else -> ""
            }
            val minor = (10000L + i * 250L)
            db.execSQL("INSERT INTO expenses VALUES ($i,${minor / 100.0},'SynthMerchant$i',${baseTime + i * 1000L},'Debit','sms_mig_$i',0,NULL,'Shopping','Note$i','SMS_HISTORY',NULL,NULL,'$acctId','$suffix','shopping','USER_ASSIGNED',$minor,'EXPLICIT_DATE_TIME','EXPLICIT_DATE_TIME')")
            db.execSQL("INSERT INTO transaction_evidence VALUES ($i,'SMS_HISTORY','sms_mig_$i','AD-SYNTH',${baseTime + i * 1000L},${baseTime + i * 1000L},'EXPLICIT_DATE_TIME','SUCCESS','INR','UPI','REF$i',NULL,NULL,NULL,NULL,NULL,NULL,1,'EXPLICIT_DATE_TIME')")
        }
        // 22nd evidence row (correlated notification on tx #1)
        db.execSQL("INSERT INTO transaction_evidence VALUES (1,'NOTIFICATION','notif_mig_1','com.synth.app',${baseTime + 2000L},${baseTime + 1000L},'EXPLICIT_DATE_TIME','SUCCESS','INR','UPI','REF1',NULL,NULL,NULL,NULL,NULL,NULL,1,'EXPLICIT_DATE_TIME')")

        // Categories, rules, aliases, budgets, tombstones, import session, metadata, observations
        db.execSQL("INSERT INTO transaction_categories VALUES ('shopping','Shopping','bag','blue',1,0,1,$baseTime,$baseTime)")
        db.execSQL("INSERT INTO user_category_rules VALUES ('rule_1','Rule1','MERCHANT_EXACT','SynthMerchant1','synthmerchant1','shopping',100,1,$baseTime,$baseTime)")
        db.execSQL("INSERT INTO merchant_aliases VALUES ('alias_1','SM1','SynthMerchant1','sm1',1,$baseTime,$baseTime)")
        db.execSQL("INSERT INTO budgets VALUES ('bud_1','Monthly',50000.0,'shopping','MONTHLY',1,80.0,100.0,1,$baseTime,$baseTime)")
        db.execSQL("INSERT INTO deleted_transaction_tombstones VALUES ('sms_deleted_1','SMS_HISTORY',$baseTime)")
        db.execSQL("INSERT INTO historical_import_sessions VALUES ('sess_1',$baseTime,$baseTime,0,$baseTime,'SETTINGS','COMPLETED',21,21,0,0,0,0,0,0,0,2677.5,0.0,30,21,NULL,NULL,$baseTime)")
        db.execSQL("INSERT INTO account_metadata VALUES ('ippb_bank_account_1234','Primary IPPB','SAVINGS',0,1,NULL,NULL,NULL,NULL,$baseTime)")
        db.execSQL("INSERT INTO account_balance_observations VALUES ('obs_1','ippb_bank_account_1234',500000,'AVAILABLE_BALANCE','VERIFIED','SMS_HISTORY','sms_mig_5',5,$baseTime,$baseTime,'EXPLICIT_DATE_TIME','NONE',NULL,NULL)")
    }

    @Test
    fun m01_freshV14DatabaseHasRejectedTableAndIndices() {
        val db = database.openHelper.writableDatabase
        assertEquals(14, db.version)
        val integrity = db.query("PRAGMA integrity_check").use { c -> c.moveToFirst(); c.getString(0) }
        assertEquals("ok", integrity)
        val fk = db.query("PRAGMA foreign_key_check").use { c -> c.count }
        assertEquals(0, fk)
        val indices = mutableSetOf<String>()
        db.query("PRAGMA index_list(rejected_financial_accounts)").use { c ->
            while (c.moveToNext()) indices.add(c.getString(c.getColumnIndexOrThrow("name")))
        }
        assertTrue(indices.contains("index_rejected_financial_accounts_accountSuffix"))
        assertTrue(indices.contains("index_rejected_financial_accounts_institutionId"))
        assertTrue(indices.contains("index_rejected_financial_accounts_instrumentType"))
        assertTrue(indices.contains("index_rejected_financial_accounts_institutionId_instrumentType_accountSuffix"))
    }

    @Test
    fun m02_emptyV13ToV14MigrationPassesValidation() = runBlocking {
        val dbName = tempDb("mig_empty_v13_v14.db")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(13) {
                    override fun onCreate(db: SupportSQLiteDatabase) { createV13Schema(db) }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        helper.writableDatabase.close()
        helper.close()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_13_14)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(14, roomDb.openHelper.writableDatabase.version)
            assertEquals(0, roomDb.rejectedFinancialAccountDao().getCount())
            assertEquals(0, roomDb.expenseDao().getCount())
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun m03_populatedV13ToV14MigrationPreservesAll21Tx22Evidence5Accounts() = runBlocking {
        val dbName = tempDb("mig_populated_v13_v14.db")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(13) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        createV13Schema(db)
                        seedRepresentativeV13(db)
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        helper.writableDatabase.close()
        helper.close()

        var roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_13_14)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(21, roomDb.expenseDao().getCount())
            val evCount = roomDb.openHelper.readableDatabase.query("SELECT COUNT(*) FROM transaction_evidence").use { it.moveToFirst(); it.getInt(0) }
            assertEquals(22, evCount)
            assertEquals(5, roomDb.knownFinancialAccountDao().getCount())
            assertEquals(AccountSource.USER_CONFIRMED, roomDb.knownFinancialAccountDao().getById("ippb_bank_account_1234")!!.source)
            assertEquals(AccountSource.HISTORICAL_SMS, roomDb.knownFinancialAccountDao().getById("hdfc_bank_account_1234")!!.source)
            assertTrue(roomDb.expenseDao().isSourceKeyTombstoned("sms_deleted_1"))
            assertEquals(1, roomDb.userCategoryRuleDao().getAll().size)
            assertEquals(1, roomDb.merchantAliasDao().getAll().size)
            assertEquals(1, roomDb.budgetDao().getAll().size)
            assertEquals(1, roomDb.accountBalanceDao().getAllObservations().size)
            assertEquals(1, roomDb.accountBalanceDao().getAllMetadata().size)
            assertNotNull(roomDb.historicalImportDao().getSession("sess_1"))
            assertEquals("Rejection registry must start EMPTY after v13->v14 migration", 0, roomDb.rejectedFinancialAccountDao().getCount())

            val integrity = roomDb.openHelper.readableDatabase.query("PRAGMA integrity_check").use { it.moveToFirst(); it.getString(0) }
            assertEquals("ok", integrity)
            val fk = roomDb.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count }
            assertEquals(0, fk)

            // Reopen DB to verify clean persistence
            roomDb.close()
            roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
            assertEquals(21, roomDb.expenseDao().getCount())
            assertEquals(10250L, roomDb.expenseDao().getExpenseById(1)!!.amountMinor)
            assertEquals("hdfc_bank_account_1234", roomDb.expenseDao().getExpenseById(1)!!.accountId)
            assertEquals(0, roomDb.rejectedFinancialAccountDao().getCount())
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun m04_migrationChain_v10_v11_v12_to_v14() {
        val dbName = tempDb("mig_chain_v10_v14.db")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `expenses` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `amount` REAL NOT NULL, `merchant` TEXT NOT NULL, `dateMillis` INTEGER NOT NULL, `type` TEXT NOT NULL, `notificationKey` TEXT NOT NULL, `isPending` INTEGER NOT NULL, `rawText` TEXT, `tag` TEXT, `note` TEXT, `source` TEXT NOT NULL, `relationshipType` TEXT, `relationshipId` TEXT, `accountId` TEXT, `accountSuffix` TEXT, `categoryId` TEXT, `categorySource` TEXT NOT NULL, `amountMinor` INTEGER)""")
                        listOf("notificationKey", "dateMillis", "isPending", "relationshipId", "accountId", "accountSuffix", "categoryId").forEach {
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_$it` ON `expenses` (`$it`)")
                        }
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `transaction_evidence` (`expenseId` INTEGER NOT NULL, `sourceType` TEXT NOT NULL, `sourceKey` TEXT NOT NULL, `provider` TEXT NOT NULL, `receivedAt` INTEGER NOT NULL, `transactionAt` INTEGER NOT NULL, `timestampSource` TEXT NOT NULL, `status` TEXT, `currency` TEXT, `paymentRail` TEXT, `referenceId` TEXT, `utr` TEXT, `rrn` TEXT, `upiTransactionId` TEXT, `upiId` TEXT, `bank` TEXT, `cardSuffix` TEXT, `parserVersion` INTEGER NOT NULL, PRIMARY KEY(`expenseId`, `sourceType`, `sourceKey`), FOREIGN KEY(`expenseId`) REFERENCES `expenses`(`id`) ON DELETE CASCADE)""")
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `known_financial_accounts` (`id` TEXT NOT NULL, `institutionId` TEXT, `institutionName` TEXT, `accountSuffix` TEXT NOT NULL, `instrumentType` TEXT NOT NULL, `confidence` TEXT NOT NULL, `source` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                        listOf("accountSuffix", "institutionId", "instrumentType").forEach {
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_$it` ON `known_financial_accounts` (`$it`)")
                        }
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `transaction_categories` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `iconKey` TEXT NOT NULL, `colorKey` TEXT NOT NULL, `isSystem` INTEGER NOT NULL, `isArchived` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_isArchived` ON `transaction_categories` (`isArchived`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_sortOrder` ON `transaction_categories` (`sortOrder`)")
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `user_category_rules` (`id` TEXT NOT NULL, `name` TEXT, `matchType` TEXT NOT NULL, `pattern` TEXT NOT NULL, `normalizedPattern` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `priority` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                        listOf("normalizedPattern", "categoryId", "isEnabled").forEach {
                            db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_$it` ON `user_category_rules` (`$it`)")
                        }
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `merchant_aliases` (`id` TEXT NOT NULL, `alias` TEXT NOT NULL, `canonicalMerchant` TEXT NOT NULL, `normalizedAlias` TEXT NOT NULL, `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_normalizedAlias` ON `merchant_aliases` (`normalizedAlias`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_isEnabled` ON `merchant_aliases` (`isEnabled`)")
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `budgets` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `amountLimit` REAL NOT NULL, `categoryId` TEXT, `periodType` TEXT NOT NULL, `periodAnchor` INTEGER NOT NULL DEFAULT 1, `warningThreshold` REAL NOT NULL DEFAULT 80.0, `exceededThreshold` REAL NOT NULL DEFAULT 100.0, `isEnabled` INTEGER NOT NULL DEFAULT 1, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_categoryId` ON `budgets` (`categoryId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_isEnabled` ON `budgets` (`isEnabled`)")
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `budget_alert_states` (`id` TEXT NOT NULL, `budgetId` TEXT NOT NULL, `periodStart` INTEGER NOT NULL, `warningSent` INTEGER NOT NULL DEFAULT 0, `exceededSent` INTEGER NOT NULL DEFAULT 0, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_budgetId` ON `budget_alert_states` (`budgetId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_periodStart` ON `budget_alert_states` (`periodStart`)")
                        db.execSQL("""CREATE TABLE IF NOT EXISTS `deleted_transaction_tombstones` (`sourceKey` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `deletedAtMillis` INTEGER NOT NULL, PRIMARY KEY(`sourceKey`))""")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_transaction_tombstones_sourceType` ON `deleted_transaction_tombstones` (`sourceType`)")
                        db.execSQL("INSERT INTO expenses VALUES (1,123.45,'LegacyV10',$baseTime,'Debit','sms_v10',0,NULL,NULL,NULL,'SMS_HISTORY',NULL,NULL,NULL,NULL,NULL,'NONE',12345)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        helper.writableDatabase.close()
        helper.close()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(14, roomDb.openHelper.writableDatabase.version)
            assertEquals(0, roomDb.rejectedFinancialAccountDao().getCount())
            val cur = roomDb.openHelper.readableDatabase.query("SELECT merchant, amountMinor FROM expenses WHERE id = 1")
            assertTrue(cur.moveToFirst())
            assertEquals("LegacyV10", cur.getString(0))
            assertEquals(12345L, cur.getLong(1))
            cur.close()
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun d01_atomicRejectAccountRollbackOnDeleteFailure() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(acct)
        val txId = database.expenseDao().insert(Expense(amount = 500.0, merchant = "Store", type = "Debit", dateMillis = baseTime, accountId = acct.id, accountSuffix = "4321")).toInt()

        val realAcctDao = database.knownFinancialAccountDao()
        val failDelete = object : KnownFinancialAccountDao by realAcctDao {
            override fun deleteById(id: String): Int = throw IllegalStateException("Injected delete failure")
        }
        val failingRecon = AccountReconciliationManager(
            database.expenseDao(),
            KnownFinancialAccountRepository(failDelete, database.rejectedFinancialAccountDao()),
            database
        )
        val result = failingRecon.rejectAccount(acct.id)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertNotNull("Rolled back active account must persist", realAcctDao.getById(acct.id))
        assertEquals("Rolled back rejection table must stay empty", 0, database.rejectedFinancialAccountDao().getCount())
        assertEquals("Rolled back expense link must persist", acct.id, database.expenseDao().getExpenseById(txId)!!.accountId)
    }

    @Test
    fun d02_atomicRestoreRollbackOnUpsertFailure() = runBlocking {
        recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank")
        val realAcctDao = database.knownFinancialAccountDao()
        val failInsert = object : KnownFinancialAccountDao by realAcctDao {
            override fun insert(account: KnownFinancialAccount): Long = throw IllegalStateException("Injected restore insert failure")
        }
        val failingRecon = AccountReconciliationManager(
            database.expenseDao(),
            KnownFinancialAccountRepository(failInsert, database.rejectedFinancialAccountDao()),
            database
        )
        val result = failingRecon.restoreRejectedAccount("hdfc_bank_account_4321")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertTrue("Rejection must roll back intact on failed restore", database.rejectedFinancialAccountDao().isRejected("hdfc_bank_account_4321"))
        assertNull(realAcctDao.getById("hdfc_bank_account_4321"))
    }

    @Test
    fun d03_rcs005_roomConditionalBackfillGuardsManualDeleteAndRejection() = runBlocking {
        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val sbi = KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(hdfc)
        accountRepo.upsert(sbi)

        // Case 1: Intervening manual assignment between read & write
        val tx1 = database.expenseDao().insert(Expense(amount = 400.0, merchant = "Shop", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321", note = "Bank: HDFC Bank")).toInt()
        val stale1 = database.expenseDao().getExpenseById(tx1)!!
        assertTrue(recon.assignAccount(tx1, sbi.id).isSuccess)
        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, backfiller.backfillSingleExpense(stale1))
        assertEquals(sbi.id, database.expenseDao().getExpenseById(tx1)!!.accountId)

        // Case 2: SQLite EXISTS prevents linking deleted account
        val tx2 = database.expenseDao().insert(Expense(amount = 200.0, merchant = "Cafe", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "7777")).toInt()
        assertEquals(0, database.expenseDao().linkAccountIfUnassignedAndEligible(tx2, "nonexistent_bank_account_7777", "7777", "7777"))
        assertNull(database.expenseDao().getExpenseById(tx2)!!.accountId)

        // Case 3: SQLite NOT EXISTS prevents linking rejected account
        val tx3 = database.expenseDao().insert(Expense(amount = 300.0, merchant = "Mart", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321")).toInt()
        accountRepo.recordRejection(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "4321"))
        assertEquals(0, database.expenseDao().linkAccountIfUnassignedAndEligible(tx3, hdfc.id, "4321", "4321"))
        assertNull(database.expenseDao().getExpenseById(tx3)!!.accountId)

        // Case 4: Suffix-only conditional update never clears manual assignment
        assertEquals(0, database.expenseDao().updateAccountSuffixIfUnassigned(tx1, "1111"))
        assertEquals(sbi.id, database.expenseDao().getExpenseById(tx1)!!.accountId)
        assertEquals("4321", database.expenseDao().getExpenseById(tx1)!!.accountSuffix)
    }

    @Test
    fun d04_rejectionPersistsAcrossDiskDatabaseReopen() = runBlocking {
        val dbName = tempDb("rej_persist_reopen.db")
        var diskDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val repo1 = KnownFinancialAccountRepository(diskDb.knownFinancialAccountDao(), diskDb.rejectedFinancialAccountDao())
            val recon1 = AccountReconciliationManager(diskDb.expenseDao(), repo1, diskDb)
            recon1.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank")
            diskDb.close()

            diskDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
            assertTrue(diskDb.rejectedFinancialAccountDao().isRejected("hdfc_bank_account_4321"))
            val repo2 = KnownFinancialAccountRepository(diskDb.knownFinancialAccountDao(), diskDb.rejectedFinancialAccountDao())
            val sync2 = HistoricalSmsAccountRegistrySynchronizer(repo2, diskDb.expenseDao())
            val sms = SmsRecord(401L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 555500001401", baseTime)
            val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), diskDb.expenseDao(), TransactionPersistenceManager, sync2)
            mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
            assertEquals(0, diskDb.knownFinancialAccountDao().getCount())
            assertNull(diskDb.expenseDao().getAllExpensesList().single().accountId)
        } finally {
            diskDb.close()
        }
    }

    @Test
    fun d05_backupExportFullRestoreAndMergeRespectRejectionsAndLegacyBackups() = runBlocking {
        // Seed active SBI + rejected HDFC sharing suffix 1234
        val sbi = KnownFinancialAccount.create("sbi", "SBI", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(sbi)
        recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank")
        database.expenseDao().insert(Expense(amount = 450.0, merchant = "Store", type = "Debit", dateMillis = baseTime, notificationKey = "sms_bk_1", accountId = sbi.id, accountSuffix = "1234"))

        val backupMgr = BackupManager(
            database, database.expenseDao(), database.transactionCategoryDao(),
            database.knownFinancialAccountDao(), database.userCategoryRuleDao(),
            database.merchantAliasDao(), database.budgetDao()
        )
        val out = ByteArrayOutputStream()
        assertTrue(backupMgr.exportEncryptedFullBackup(out, "SafePass#14!".toCharArray()).isSuccess)
        val parsed = backupMgr.parsePayload(out.toString("UTF-8"), "SafePass#14!".toCharArray()).getOrThrow()
        assertEquals(1, parsed.rejectedAccounts.size)
        assertEquals("hdfc_bank_account_1234", parsed.rejectedAccounts.single().id)

        // Full restore into fresh DB preserves rejection & SBI & tx
        val freshDb = AppDatabase.createInMemoryDatabase(context)
        try {
            val freshMgr = BackupManager(
                freshDb, freshDb.expenseDao(), freshDb.transactionCategoryDao(),
                freshDb.knownFinancialAccountDao(), freshDb.userCategoryRuleDao(),
                freshDb.merchantAliasDao(), freshDb.budgetDao()
            )
            assertTrue(freshMgr.performImport(parsed, ImportMode.FULL_RESTORE).isSuccess)
            assertTrue(freshDb.rejectedFinancialAccountDao().isRejected("hdfc_bank_account_1234"))
            assertNotNull(freshDb.knownFinancialAccountDao().getById("sbi_bank_account_1234"))
            assertEquals(1, freshDb.expenseDao().getCount())

            // Merge a conflicting backup containing ACTIVE HDFC 1234 + tx referencing HDFC 1234:
            // Local rejection MUST win AND tx MUST NOT fall back to sibling SBI 1234!
            val conflictPayload = ArcTrackrBackupPayload(
                metadata = BackupMetadata(),
                accounts = listOf(AccountBackupDto("hdfc_bank_account_1234", "hdfc", "HDFC Bank", "1234", "BANK_ACCOUNT", "HIGH", "HISTORICAL_SMS")),
                transactions = listOf(ExpenseBackupDto(99, 777.0, "ConflictShop", baseTime + 5000L, "Debit", "sms_bk_conflict", accountId = "hdfc_bank_account_1234", accountSuffix = "1234"))
            )
            assertTrue(freshMgr.performImport(conflictPayload, ImportMode.MERGE).isSuccess)
            assertNull("Merge MUST NOT resurrect locally rejected HDFC 1234", freshDb.knownFinancialAccountDao().getById("hdfc_bank_account_1234"))
            val mergedTx = freshDb.expenseDao().getAllExpensesList().single { it.notificationKey == "sms_bk_conflict" }
            assertNull("Rejected HDFC tx MUST NOT mis-assign to sibling SBI 1234", mergedTx.accountId)
            // Repeated merge stays idempotent
            assertTrue(freshMgr.performImport(conflictPayload, ImportMode.MERGE).isSuccess)
            assertEquals(2, freshDb.expenseDao().getCount())
            assertEquals(1, freshDb.rejectedFinancialAccountDao().getCount())
        } finally {
            freshDb.close()
        }
    }

    @Test
    fun d06_concurrentRejectAndSmsImportAcrossInstancesInRoom() = runBlocking {
        val sms = SmsRecord(601L, "AD-HDFCBK", "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 666600001601", baseTime)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val gate = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) {
            gate.await()
            val r = KnownFinancialAccountRepository(database.knownFinancialAccountDao(), database.rejectedFinancialAccountDao())
            AccountReconciliationManager(database.expenseDao(), r, database)
                .rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank")
        }
        val j2 = async(Dispatchers.IO) { gate.await(); mgr.importTransactions(scan) }
        gate.countDown()
        awaitAll(j1, j2)

        assertTrue(database.rejectedFinancialAccountDao().isRejected("hdfc_bank_account_4321"))
        assertNull(database.knownFinancialAccountDao().getById("hdfc_bank_account_4321"))
        assertEquals(1, database.expenseDao().getCount())
        assertNull(database.expenseDao().getAllExpensesList().single().accountId)
    }

    @Test
    fun d07_backupWithBothActiveAndRejectedForSameIdentity_rejectionWinsOnFullRestore() = runBlocking {
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(),
            accounts = listOf(AccountBackupDto("hdfc_bank_account_1234", "hdfc", "HDFC Bank", "1234", "BANK_ACCOUNT", "HIGH", "HISTORICAL_SMS")),
            rejectedAccounts = listOf(RejectedAccountBackupDto("hdfc_bank_account_1234", "hdfc", "BANK_ACCOUNT", "1234", baseTime)),
            transactions = listOf(ExpenseBackupDto(1, 500.0, "Store", baseTime, "Debit", "sms_both", accountId = "hdfc_bank_account_1234", accountSuffix = "1234"))
        )
        val backupMgr = BackupManager(
            database, database.expenseDao(), database.transactionCategoryDao(),
            database.knownFinancialAccountDao(), database.userCategoryRuleDao(),
            database.merchantAliasDao(), database.budgetDao()
        )
        assertTrue(backupMgr.performImport(payload, ImportMode.FULL_RESTORE).isSuccess)
        assertTrue(database.rejectedFinancialAccountDao().isRejected("hdfc_bank_account_1234"))
        assertNull(database.knownFinancialAccountDao().getById("hdfc_bank_account_1234"))
        assertNull(database.expenseDao().getAllExpensesList().single().accountId)
    }
}
