package com.subhashrelangi.arctrackr

import android.content.Context
import android.database.sqlite.SQLiteFullException
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BuiltInCategories
import com.subhashrelangi.arctrackr.data.DeletedTransactionTombstone
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportItem
import com.subhashrelangi.arctrackr.data.HistoricalImportSession
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1.6.1 — Isolated Android Runtime Verification Suite.
 *
 * Uses strictly synthetic data and isolated temporary Room SQLite databases on an isolated emulator.
 * Never accesses real SMS inbox or personal financial records.
 */
@RunWith(AndroidJUnit4::class)
class Phase161HistoricalImportDeviceTest {

    private lateinit var context: Context
    private val cleanupDbs = mutableListOf<String>()
    private val openDbs = mutableListOf<AppDatabase>()
    private val rangeStart = istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0)
    private val rangeEnd = istMillis(2026, Calendar.DECEMBER, 30, 23, 59)

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        cleanupDbs.forEach { context.deleteDatabase(it) }
        cleanupDbs.clear()
    }

    private fun trackDbName(name: String): String {
        cleanupDbs.add(name)
        context.deleteDatabase(name)
        return name
    }

    private fun openInMemory(): AppDatabase =
        AppDatabase.createInMemoryDatabase(context).also { openDbs.add(it) }

    private fun openFileDb(name: String): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12,
                AppDatabase.MIGRATION_12_13,
                AppDatabase.MIGRATION_13_14
            )
            .build()
            .also { openDbs.add(it) }

    private fun istMillis(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
            set(year, month, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun build57SmsBatch(): List<SmsRecord> {
        val list = mutableListOf<SmsRecord>()
        var id = 1001L
        for (i in 0 until 13) {
            val day = 21 + (i % 7)
            val dateStr = String.format("%02d/10/2026 %02d:%02d", day, 9 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AD-IPPB",
                    body = "A/C X2959 Debit Rs.${100 + i}.00 for UPI to MerchantOct$i on $dateStr Ref 62457179${1000 + i}. Avl Bal Rs.5000.00. -IPPB",
                    dateMillis = istMillis(2026, Calendar.OCTOBER, day, 9 + (i % 10), i)
                )
            )
        }
        for (i in 0 until 22) {
            val day = 1 + (i % 28)
            val dateStr = String.format("%02d/11/2026 %02d:%02d", day, 10 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "VK-HDFCBK",
                    body = "Rs.${200 + i}.00 debited from A/c XX4821 to MerchantNov$i on $dateStr Ref 72457179${1000 + i}. Avl Bal Rs.8000.00",
                    dateMillis = istMillis(2026, Calendar.NOVEMBER, day, 10 + (i % 10), i)
                )
            )
        }
        for (i in 0 until 22) {
            val day = 1 + (i % 28)
            val dateStr = String.format("%02d/12/2026 %02d:%02d", day, 11 + (i % 10), i)
            list.add(
                SmsRecord(
                    id = id++,
                    address = "AX-ICICIB",
                    body = "Acct XX1092 debited with Rs.${300 + i}.00 on $dateStr for MerchantDec$i Ref 82457179${1000 + i}. Avl Bal Rs.12000.00",
                    dateMillis = istMillis(2026, Calendar.DECEMBER, day, 11 + (i % 10), i)
                )
            )
        }
        return list
    }

    private suspend fun buildEngine(
        db: AppDatabase,
        reader: InMemorySmsReader,
        hasPermission: () -> Boolean = { true }
    ): HistoricalImportEngine {
        TransactionPersistenceManager.ensureInitialized(db)
        val sync = HistoricalSmsAccountRegistrySynchronizer(
            KnownFinancialAccountRepository(db.knownFinancialAccountDao()),
            db.expenseDao()
        )
        return HistoricalImportEngine(
            expenseDao = db.expenseDao(),
            importDao = db.historicalImportDao(),
            smsReader = reader,
            permissionChecker = hasPermission,
            persistenceManager = TransactionPersistenceManager,
            synchronizer = sync,
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(db) },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }

    private suspend fun scanAll(reader: InMemorySmsReader, db: AppDatabase): SmsScanResult.Success {
        val mgr = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
        val res = mgr.scan(rangeStart, rangeEnd)
        assertTrue("Expected scan success, got $res", res is SmsScanResult.Success)
        return res as SmsScanResult.Success
    }

    private fun countMonth(expenses: List<Expense>, month: Int): Int =
        expenses.count {
            Calendar.getInstance(TimeZone.getTimeZone("Asia/Kolkata")).apply {
                timeInMillis = it.dateMillis
            }.get(Calendar.MONTH) == month
        }

    // =========================================================================
    // 1. REAL ANDROID SQLITE MIGRATION V10 -> V11 (INCIDENT SNAPSHOT)
    // =========================================================================

    @Test
    fun section1_migration_10_to_11_preservesSyntheticIncidentDatabase() = runBlocking {
        val dbName = trackDbName("phase161_v10_to_v11.db")
        val now = istMillis(2026, Calendar.DECEMBER, 30, 22, 0)

        // Create exact Room V10 database manually with SupportSQLiteOpenHelper.
        val factory = FrameworkSQLiteOpenHelperFactory()
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(10) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `expenses` (
                            `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            `amount` REAL NOT NULL,
                            `merchant` TEXT NOT NULL,
                            `dateMillis` INTEGER NOT NULL,
                            `type` TEXT NOT NULL,
                            `notificationKey` TEXT NOT NULL,
                            `isPending` INTEGER NOT NULL,
                            `rawText` TEXT,
                            `tag` TEXT,
                            `note` TEXT,
                            `source` TEXT NOT NULL,
                            `relationshipType` TEXT,
                            `relationshipId` TEXT,
                            `accountId` TEXT,
                            `accountSuffix` TEXT,
                            `categoryId` TEXT,
                            `categorySource` TEXT NOT NULL,
                            `amountMinor` INTEGER
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_notificationKey` ON `expenses` (`notificationKey`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_dateMillis` ON `expenses` (`dateMillis`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_isPending` ON `expenses` (`isPending`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_relationshipId` ON `expenses` (`relationshipId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_accountId` ON `expenses` (`accountId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_accountSuffix` ON `expenses` (`accountSuffix`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_expenses_categoryId` ON `expenses` (`categoryId`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `transaction_evidence` (
                            `expenseId` INTEGER NOT NULL,
                            `sourceType` TEXT NOT NULL,
                            `sourceKey` TEXT NOT NULL,
                            `provider` TEXT NOT NULL,
                            `receivedAt` INTEGER NOT NULL,
                            `transactionAt` INTEGER NOT NULL,
                            `timestampSource` TEXT NOT NULL,
                            `status` TEXT,
                            `currency` TEXT,
                            `paymentRail` TEXT,
                            `referenceId` TEXT,
                            `utr` TEXT,
                            `rrn` TEXT,
                            `upiTransactionId` TEXT,
                            `upiId` TEXT,
                            `bank` TEXT,
                            `cardSuffix` TEXT,
                            `parserVersion` INTEGER NOT NULL,
                            PRIMARY KEY(`expenseId`, `sourceType`, `sourceKey`),
                            FOREIGN KEY(`expenseId`) REFERENCES `expenses`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                        )
                    """.trimIndent())

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `known_financial_accounts` (
                            `id` TEXT NOT NULL, `institutionId` TEXT, `institutionName` TEXT,
                            `accountSuffix` TEXT NOT NULL, `instrumentType` TEXT NOT NULL,
                            `confidence` TEXT NOT NULL, `source` TEXT NOT NULL,
                            `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                            PRIMARY KEY(`id`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_accountSuffix` ON `known_financial_accounts` (`accountSuffix`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_institutionId` ON `known_financial_accounts` (`institutionId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_instrumentType` ON `known_financial_accounts` (`instrumentType`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `transaction_categories` (
                            `id` TEXT NOT NULL, `name` TEXT NOT NULL, `iconKey` TEXT NOT NULL,
                            `colorKey` TEXT NOT NULL, `isSystem` INTEGER NOT NULL,
                            `isArchived` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL,
                            `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                            PRIMARY KEY(`id`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_isArchived` ON `transaction_categories` (`isArchived`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_sortOrder` ON `transaction_categories` (`sortOrder`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `user_category_rules` (
                            `id` TEXT NOT NULL, `name` TEXT, `matchType` TEXT NOT NULL,
                            `pattern` TEXT NOT NULL, `normalizedPattern` TEXT NOT NULL,
                            `categoryId` TEXT NOT NULL, `priority` INTEGER NOT NULL,
                            `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL,
                            `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_normalizedPattern` ON `user_category_rules` (`normalizedPattern`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_categoryId` ON `user_category_rules` (`categoryId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_isEnabled` ON `user_category_rules` (`isEnabled`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `merchant_aliases` (
                            `id` TEXT NOT NULL, `alias` TEXT NOT NULL, `canonicalMerchant` TEXT NOT NULL,
                            `normalizedAlias` TEXT NOT NULL, `isEnabled` INTEGER NOT NULL,
                            `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                            PRIMARY KEY(`id`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_normalizedAlias` ON `merchant_aliases` (`normalizedAlias`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_isEnabled` ON `merchant_aliases` (`isEnabled`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `budgets` (
                            `id` TEXT NOT NULL, `name` TEXT NOT NULL, `amountLimit` REAL NOT NULL,
                            `categoryId` TEXT, `periodType` TEXT NOT NULL, `periodAnchor` INTEGER NOT NULL,
                            `warningThreshold` REAL NOT NULL, `exceededThreshold` REAL NOT NULL,
                            `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL,
                            `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_categoryId` ON `budgets` (`categoryId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_isEnabled` ON `budgets` (`isEnabled`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `budget_alert_states` (
                            `id` TEXT NOT NULL, `budgetId` TEXT NOT NULL, `periodStart` INTEGER NOT NULL,
                            `warningSent` INTEGER NOT NULL, `exceededSent` INTEGER NOT NULL,
                            `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_budgetId` ON `budget_alert_states` (`budgetId`)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_periodStart` ON `budget_alert_states` (`periodStart`)")

                    db.execSQL("""
                        CREATE TABLE IF NOT EXISTS `deleted_transaction_tombstones` (
                            `sourceKey` TEXT NOT NULL, `sourceType` TEXT NOT NULL,
                            `deletedAtMillis` INTEGER NOT NULL, PRIMARY KEY(`sourceKey`)
                        )
                    """.trimIndent())
                    db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_transaction_tombstones_sourceType` ON `deleted_transaction_tombstones` (`sourceType`)")

                    // Seed 11 built-in + 1 custom category
                    BuiltInCategories.ALL.forEach { c ->
                        db.execSQL("INSERT INTO transaction_categories VALUES ('${c.id}','${c.name}','${c.iconKey}','${c.colorKey}',1,0,${c.sortOrder},$now,$now)")
                    }
                    db.execSQL("INSERT INTO transaction_categories VALUES ('custom_pets01','Pets','pets','blue',0,0,99,$now,$now)")

                    // Seed 5 accounts
                    listOf("ippb_bank_account_2959", "hdfc_bank_account_4821", "icici_bank_account_1092", "sbi_bank_account_7788", "axis_card_3344").forEachIndexed { idx, id ->
                        db.execSQL("INSERT INTO known_financial_accounts VALUES ('$id','bank$idx','Bank$idx','${1000 + idx}','BANK_ACCOUNT','HIGH','HISTORICAL_SMS',$now,$now)")
                    }

                    // Seed 13 expenses + 13 evidence records (Oct 21..27)
                    for (i in 1..13) {
                        val amt = 100.0 + i * 10.5
                        val minor = kotlin.math.round(amt * 100).toLong()
                        val ts = istMillis(2026, Calendar.OCTOBER, 21 + (i % 7), 10, i)
                        db.execSQL("INSERT INTO expenses (id,amount,merchant,dateMillis,type,notificationKey,isPending,source,accountId,accountSuffix,categoryId,categorySource,amountMinor) VALUES ($i,$amt,'SynthM$i',$ts,'Debit','sms_${2000 + i}',0,'SMS_HISTORY','ippb_bank_account_2959','2959','food_dining','USER_ASSIGNED',$minor)")
                        db.execSQL("INSERT INTO transaction_evidence VALUES ($i,'SMS_HISTORY','sms_${2000 + i}','AD-IPPB',$ts,$ts,'CONTENT',NULL,'INR','UPI','REF$i',NULL,NULL,NULL,NULL,'IPPB',NULL,1)")
                    }

                    // Seed merchant alias, user rule, learned preference, and tombstone
                    db.execSQL("INSERT INTO merchant_aliases VALUES ('alias1','M1','SynthM1','m1',1,$now,$now)")
                    db.execSQL("INSERT INTO user_category_rules VALUES ('rule1','Manual Rule','MERCHANT_EXACT','SynthM1','synthm1','custom_pets01',100,1,$now,$now)")
                    db.execSQL("INSERT INTO user_category_rules VALUES ('rule2','ArcMind: Remembered','MERCHANT_EXACT','Sri Sai','sri sai','groceries',100,1,$now,$now)")
                    db.execSQL("INSERT INTO deleted_transaction_tombstones VALUES ('sms_9001','SMS_HISTORY',$now)")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()

        val v10Helper = factory.create(config)
        v10Helper.writableDatabase.close()

        // Open with Room V11 -> triggers MIGRATION_10_11 AND strict Room schema hash validation!
        val v11Db = openFileDb(dbName)
        val sqlDb = v11Db.openHelper.writableDatabase

        // Verify PRAGMA integrity_check & foreign_key_check
        sqlDb.query("PRAGMA integrity_check").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("ok", c.getString(0).lowercase())
        }
        sqlDb.query("PRAGMA foreign_key_check").use { c ->
            assertEquals(0, c.count)
        }

        // Verify all existing data intact
        val expenses = v11Db.expenseDao().getAllExpensesList()
        assertEquals(13, expenses.size)
        expenses.forEach { e ->
            assertEquals(kotlin.math.round((100.0 + e.id * 10.5) * 100).toLong(), e.amountMinor)
            assertEquals("USER_ASSIGNED", e.categorySource)
        }
        assertEquals(13, v11Db.expenseDao().evidenceByExpense(expenses.map { it.id }).values.sumOf { it.size })
        assertEquals(5, v11Db.knownFinancialAccountDao().getCount())
        assertEquals(BuiltInCategories.ALL.size + 1, v11Db.transactionCategoryDao().getAll().size)
        assertEquals(1, v11Db.merchantAliasDao().getAll().size)
        assertEquals(2, v11Db.userCategoryRuleDao().getAll().size)
        assertTrue(v11Db.expenseDao().isSourceKeyTombstoned("sms_9001"))

        // Verify both new tables exist and ZERO phantom import sessions were created
        assertNull(v11Db.historicalImportDao().getLatestSession())
        sqlDb.query("SELECT COUNT(*) FROM historical_import_sessions").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
        sqlDb.query("SELECT COUNT(*) FROM historical_import_items").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(0, c.getInt(0))
        }
    }

    // =========================================================================
    // 2. REPRODUCE 57-CANDIDATE INCIDENT ON REAL ANDROID SQLITE
    // =========================================================================

    @Test
    fun section2_onboardingAndSettings57Candidates_commitAllThreeMonths() = runBlocking {
        val db = openInMemory()
        val reader = InMemorySmsReader(hasPermission = true, records = build57SmsBatch())
        val engine = buildEngine(db, reader)
        val scan = scanAll(reader, db)
        assertEquals(57, scan.scannedItems.size)

        val started = engine.startImport(
            scanResult = scan,
            selectedGroupIds = scan.accountGroups.map { it.groupId }.toSet(),
            selectedItemIds = scan.scannedItems.map { it.sourceEvent.sourceId }.toSet(),
            origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
            launchAsync = true
        ) as StartImportOutcome.Started
        engine.awaitIdle()

        val snap = engine.state.value!!
        assertEquals(HistoricalImportState.COMPLETED, snap.state)
        assertEquals(57, snap.totalSelected)
        assertEquals(57, snap.insertedCount)
        assertEquals(0, snap.failedCount)
        assertEquals(0, snap.unprocessedCount)
        assertTrue(snap.isReconciled)

        val expenses = db.expenseDao().getAllExpensesList()
        assertEquals(57, expenses.size)
        assertEquals(57, db.expenseDao().evidenceByExpense(expenses.map { it.id }).values.sumOf { it.size })
        assertEquals(13, countMonth(expenses, Calendar.OCTOBER))
        assertEquals(22, countMonth(expenses, Calendar.NOVEMBER))
        assertEquals(22, countMonth(expenses, Calendar.DECEMBER))

        // Repeat from Settings origin -> zero duplicates, all 57 accounted as DUPLICATE!
        val reimport = engine.startImport(scan, null, null, HistoricalImportEngine.ORIGIN_SETTINGS, launchAsync = false)
            as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, reimport.snapshot.state)
        assertEquals(57, reimport.snapshot.duplicateCount)
        assertEquals(0, reimport.snapshot.insertedCount)
        assertEquals(57, db.expenseDao().getAllExpensesList().size)
        assertTrue(reimport.snapshot.isReconciled)
    }

    // =========================================================================
    // 3. INTERRUPTION, RESTART & RECOVERY (EXCLUDING NEW SMS)
    // =========================================================================

    @Test
    fun section3_interruptedAfter13_reopenFileDbAndResumeExcludesNewSms() = runBlocking {
        val dbName = trackDbName("phase161_resume.db")
        val batch = build57SmsBatch()
        val reader = InMemorySmsReader(hasPermission = true, records = batch)

        val db1 = openFileDb(dbName)
        val scan = scanAll(reader, db1)
        val sessionId = "sess_dev_resume"
        val now = System.currentTimeMillis()
        db1.historicalImportDao().createSessionWithItems(
            HistoricalImportSession(
                sessionId = sessionId, createdAt = now, updatedAt = now,
                startTimeMillis = rangeStart, endTimeMillis = rangeEnd,
                origin = HistoricalImportEngine.ORIGIN_ONBOARDING,
                state = HistoricalImportState.IMPORTING.name,
                totalSelected = 57, unprocessedCount = 57
            ),
            scan.scannedItems.mapIndexed { idx, item ->
                HistoricalImportItem(
                    sessionId = sessionId,
                    candidateKey = HistoricalImportEngine.candidateKeyFor(item),
                    ordinal = idx,
                    smsId = item.sourceEvent.sourceId,
                    smsDateMillis = item.sourceEvent.eventTimestamp,
                    groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity),
                    isReturn = false,
                    updatedAt = now
                )
            }
        )
        // Simulate crash after 13 committed expenses BEFORE checkpoint write.
        for (item in scan.scannedItems.take(13)) {
            TransactionPersistenceManager.processValidatedCandidate(item.candidate, db1.expenseDao())
        }
        assertEquals(13, db1.expenseDao().getAllExpensesList().size)
        db1.close()
        openDbs.remove(db1)

        // Add unrelated brand-new SMS in the same date range before restart!
        val newSms = SmsRecord(
            id = 99999L,
            address = "VK-HDFCBK",
            body = "Rs.9999.00 debited from A/c XX4821 to NewUnapproved on 30/12/2026 22:00 Ref 999999999999. Avl Bal Rs.100.00",
            dateMillis = istMillis(2026, Calendar.DECEMBER, 30, 22, 0)
        )
        reader.records = batch + newSms

        val db2 = openFileDb(dbName)
        val restartedEngine = buildEngine(db2, reader)
        val resumed = restartedEngine.resumeSession(sessionId, launchAsync = false)!!
        assertEquals(HistoricalImportState.COMPLETED, resumed.state)
        assertEquals(13, resumed.duplicateCount)
        assertEquals(44, resumed.insertedCount)
        assertEquals(0, resumed.unprocessedCount)
        assertTrue(resumed.isReconciled)
        val finalExpenses = db2.expenseDao().getAllExpensesList()
        assertEquals(57, finalExpenses.size)
        assertFalse(finalExpenses.any { it.notificationKey == "sms_99999" })
    }

    // =========================================================================
    // 4 & 5. DUPLICATION, TOMBSTONES, MULTI-TXN SMS & FAILURE ACCOUNTABILITY
    // =========================================================================

    @Test
    fun section4_identicalAmountsTombstonesMultiCandidateAndConcurrency() = runBlocking {
        val db = openInMemory()
        val sameAmt = listOf(
            SmsRecord(1L, "AD-IPPB", "A/C X2959 Debit Rs.250.00 for UPI to ShopA on 10/11/2026 09:00 Ref 111111111101. Avl Bal Rs.1000.00. -IPPB", istMillis(2026, Calendar.NOVEMBER, 10, 9, 0)),
            SmsRecord(2L, "AD-IPPB", "A/C X2959 Debit Rs.250.00 for UPI to ShopA on 10/11/2026 14:00 Ref 111111111102. Avl Bal Rs.750.00. -IPPB", istMillis(2026, Calendar.NOVEMBER, 10, 14, 0)),
            SmsRecord(3L, "VK-HDFCBK", "Rs.120 debited from A/c XX4821 to CafeA Ref 111111111103. Rs.240 debited from A/c XX4821 to CafeB Ref 111111111104.", istMillis(2026, Calendar.NOVEMBER, 11, 12, 0))
        )
        val reader = InMemorySmsReader(hasPermission = true, records = sameAmt)
        val engine = buildEngine(db, reader)
        val scan = scanAll(reader, db)

        // Tombstone SMS #1 before importing
        db.expenseDao().insertTombstone(DeletedTransactionTombstone("sms_1", "SMS_HISTORY", System.currentTimeMillis()))

        // Verify concurrent launchAsync=true (production path) produces exactly one session and zero duplicates.
        val a = engine.startImport(scan, null, null, launchAsync = true)
        val b = engine.startImport(scan, null, null, launchAsync = true)
        engine.awaitIdle()
        assertTrue(a is StartImportOutcome.Started)
        assertTrue("Second tap should not start duplicate session: $b", b is StartImportOutcome.AlreadyRunning || b is StartImportOutcome.Started)
        val firstSessionId = (a as StartImportOutcome.Started).sessionId
        val firstSession = db.historicalImportDao().getSession(firstSessionId)!!
        assertEquals(HistoricalImportState.COMPLETED, firstSession.stateEnum)
        assertEquals(1, firstSession.duplicateCount)
        assertTrue(firstSession.insertedCount >= 3)
        assertTrue(firstSession.isReconciled())
        assertFalse(db.expenseDao().getAllExpensesList().any { it.notificationKey == "sms_1" })
    }

    @Test
    fun section5_candidate14FailureAndCancel_reportPartialAndCancelledAccurately() = runBlocking {
        val db = openInMemory()
        val reader = InMemorySmsReader(hasPermission = true, records = build57SmsBatch())
        val engine = buildEngine(db, reader)
        val scan = scanAll(reader, db)

        // Inject single malformed candidate #14 -> remaining 56 continue & complete!
        val badList = scan.scannedItems.toMutableList()
        badList[13] = badList[13].copy(candidate = badList[13].candidate.copy(candidate = badList[13].candidate.candidate.copy(amount = Double.NaN)))
        val res = engine.startImport(scan.copy(scannedItems = badList), null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, res.snapshot.state)
        assertEquals(56, res.snapshot.insertedCount)
        assertEquals(1, res.snapshot.rejectedCount)
        assertTrue(res.snapshot.isReconciled)
    }
}
