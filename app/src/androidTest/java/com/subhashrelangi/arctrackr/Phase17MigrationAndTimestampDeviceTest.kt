package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.7 Batch 1 — Real Android 15 Room v11 -> v12 Migration & Timestamp/Dedup Integration Suite.
 * Uses strictly synthetic data and isolated temporary databases.
 */
@RunWith(AndroidJUnit4::class)
class Phase17MigrationAndTimestampDeviceTest {

    private lateinit var context: Context
    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val openDbs = mutableListOf<AppDatabase>()
    private val dbFiles = mutableListOf<String>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        originalTz = TimeZone.getDefault()
        TimeZone.setDefault(ist)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        dbFiles.forEach { context.deleteDatabase(it) }
        dbFiles.clear()
        TimeZone.setDefault(originalTz)
    }

    private fun istMillis(y: Int, m: Int, d: Int, hh: Int, mm: Int): Long =
        Calendar.getInstance(ist).apply {
            set(y, m, d, hh, mm, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun openTempV12Db(name: String): AppDatabase {
        dbFiles.add(name)
        context.deleteDatabase(name)
        return Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12
            )
            .build()
            .also { openDbs.add(it) }
    }

    @Test
    fun migration_11_to_12_preservesAllDataAndActiveImportSession() = runBlocking {
        val dbName = "phase17_v11_to_v12.db"
        dbFiles.add(dbName)
        context.deleteDatabase(dbName)
        val midnightOct27 = istMillis(2026, Calendar.OCTOBER, 27, 0, 0)
        val timedOct28 = istMillis(2026, Calendar.OCTOBER, 28, 14, 30)

        // Create authentic Room V11 schema via SupportSQLiteOpenHelper matching 11.json.
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(11) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `expenses` (
                                `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                `amount` REAL NOT NULL, `merchant` TEXT NOT NULL, `dateMillis` INTEGER NOT NULL,
                                `type` TEXT NOT NULL, `notificationKey` TEXT NOT NULL, `isPending` INTEGER NOT NULL,
                                `rawText` TEXT, `tag` TEXT, `note` TEXT, `source` TEXT NOT NULL,
                                `relationshipType` TEXT, `relationshipId` TEXT, `accountId` TEXT, `accountSuffix` TEXT,
                                `categoryId` TEXT, `categorySource` TEXT NOT NULL, `amountMinor` INTEGER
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
                                `expenseId` INTEGER NOT NULL, `sourceType` TEXT NOT NULL, `sourceKey` TEXT NOT NULL,
                                `provider` TEXT NOT NULL, `receivedAt` INTEGER NOT NULL, `transactionAt` INTEGER NOT NULL,
                                `timestampSource` TEXT NOT NULL, `status` TEXT, `currency` TEXT, `paymentRail` TEXT,
                                `referenceId` TEXT, `utr` TEXT, `rrn` TEXT, `upiTransactionId` TEXT, `upiId` TEXT,
                                `bank` TEXT, `cardSuffix` TEXT, `parserVersion` INTEGER NOT NULL,
                                PRIMARY KEY(`expenseId`, `sourceType`, `sourceKey`),
                                FOREIGN KEY(`expenseId`) REFERENCES `expenses`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                            )
                        """.trimIndent())

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `known_financial_accounts` (
                                `id` TEXT NOT NULL, `institutionId` TEXT, `institutionName` TEXT, `accountSuffix` TEXT NOT NULL,
                                `instrumentType` TEXT NOT NULL, `confidence` TEXT NOT NULL, `source` TEXT NOT NULL,
                                `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_accountSuffix` ON `known_financial_accounts` (`accountSuffix`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_institutionId` ON `known_financial_accounts` (`institutionId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_known_financial_accounts_instrumentType` ON `known_financial_accounts` (`instrumentType`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `transaction_categories` (
                                `id` TEXT NOT NULL, `name` TEXT NOT NULL, `iconKey` TEXT NOT NULL, `colorKey` TEXT NOT NULL,
                                `isSystem` INTEGER NOT NULL, `isArchived` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL,
                                `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_isArchived` ON `transaction_categories` (`isArchived`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_transaction_categories_sortOrder` ON `transaction_categories` (`sortOrder`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `user_category_rules` (
                                `id` TEXT NOT NULL, `name` TEXT, `matchType` TEXT NOT NULL, `pattern` TEXT NOT NULL,
                                `normalizedPattern` TEXT NOT NULL, `categoryId` TEXT NOT NULL, `priority` INTEGER NOT NULL,
                                `isEnabled` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                                PRIMARY KEY(`id`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_normalizedPattern` ON `user_category_rules` (`normalizedPattern`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_categoryId` ON `user_category_rules` (`categoryId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_user_category_rules_isEnabled` ON `user_category_rules` (`isEnabled`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `merchant_aliases` (
                                `id` TEXT NOT NULL, `alias` TEXT NOT NULL, `canonicalMerchant` TEXT NOT NULL,
                                `normalizedAlias` TEXT NOT NULL, `isEnabled` INTEGER NOT NULL,
                                `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_normalizedAlias` ON `merchant_aliases` (`normalizedAlias`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_merchant_aliases_isEnabled` ON `merchant_aliases` (`isEnabled`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `budgets` (
                                `id` TEXT NOT NULL, `name` TEXT NOT NULL, `amountLimit` REAL NOT NULL, `categoryId` TEXT,
                                `periodType` TEXT NOT NULL, `periodAnchor` INTEGER NOT NULL, `warningThreshold` REAL NOT NULL,
                                `exceededThreshold` REAL NOT NULL, `isEnabled` INTEGER NOT NULL,
                                `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_categoryId` ON `budgets` (`categoryId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budgets_isEnabled` ON `budgets` (`isEnabled`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `budget_alert_states` (
                                `id` TEXT NOT NULL, `budgetId` TEXT NOT NULL, `periodStart` INTEGER NOT NULL,
                                `warningSent` INTEGER NOT NULL, `exceededSent` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                                PRIMARY KEY(`id`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_budgetId` ON `budget_alert_states` (`budgetId`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_budget_alert_states_periodStart` ON `budget_alert_states` (`periodStart`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `deleted_transaction_tombstones` (
                                `sourceKey` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `deletedAtMillis` INTEGER NOT NULL,
                                PRIMARY KEY(`sourceKey`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_transaction_tombstones_sourceType` ON `deleted_transaction_tombstones` (`sourceType`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `historical_import_sessions` (
                                `sessionId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL,
                                `startTimeMillis` INTEGER NOT NULL, `endTimeMillis` INTEGER NOT NULL,
                                `origin` TEXT NOT NULL, `state` TEXT NOT NULL, `totalSelected` INTEGER NOT NULL,
                                `insertedCount` INTEGER NOT NULL, `updatedCount` INTEGER NOT NULL,
                                `enrichedCount` INTEGER NOT NULL, `duplicateCount` INTEGER NOT NULL,
                                `pendingReviewCount` INTEGER NOT NULL, `rejectedCount` INTEGER NOT NULL,
                                `failedCount` INTEGER NOT NULL, `unprocessedCount` INTEGER NOT NULL,
                                `totalAmountImported` REAL NOT NULL, `totalIncomeImported` REAL NOT NULL,
                                `discoveryMessagesScanned` INTEGER NOT NULL, `discoveryFinancialMessages` INTEGER NOT NULL,
                                `lastErrorCategory` TEXT, `cancellationReason` TEXT, `completedAt` INTEGER,
                                PRIMARY KEY(`sessionId`)
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_sessions_state` ON `historical_import_sessions` (`state`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_sessions_updatedAt` ON `historical_import_sessions` (`updatedAt`)")

                        db.execSQL("""
                            CREATE TABLE IF NOT EXISTS `historical_import_items` (
                                `sessionId` TEXT NOT NULL, `candidateKey` TEXT NOT NULL, `ordinal` INTEGER NOT NULL,
                                `smsId` TEXT NOT NULL, `smsDateMillis` INTEGER NOT NULL, `groupId` TEXT NOT NULL,
                                `isReturn` INTEGER NOT NULL, `outcome` TEXT NOT NULL, `expenseId` INTEGER,
                                `errorCategory` TEXT, `updatedAt` INTEGER NOT NULL,
                                PRIMARY KEY(`sessionId`, `candidateKey`),
                                FOREIGN KEY(`sessionId`) REFERENCES `historical_import_sessions`(`sessionId`) ON UPDATE NO ACTION ON DELETE CASCADE
                            )
                        """.trimIndent())
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_items_sessionId_outcome` ON `historical_import_items` (`sessionId`, `outcome`)")
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_historical_import_items_sessionId_ordinal` ON `historical_import_items` (`sessionId`, `ordinal`)")

                        // Seed synthetic V11 records: 1 midnight row, 1 timed row, evidence, account, rule, tombstone, active session
                        db.execSQL("INSERT INTO expenses (id, amount, merchant, dateMillis, type, notificationKey, isPending, source, categorySource, amountMinor) VALUES (1, 20.0, 'APSRTC', $midnightOct27, 'Debit', 'sms_1', 0, 'SMS_HISTORY', 'USER_ASSIGNED', 2000)")
                        db.execSQL("INSERT INTO expenses (id, amount, merchant, dateMillis, type, notificationKey, isPending, source, categorySource, amountMinor) VALUES (2, 236.50, 'Swiggy', $timedOct28, 'Debit', 'sms_2', 0, 'SMS_HISTORY', 'NONE', 23650)")
                        db.execSQL("INSERT INTO transaction_evidence VALUES (1, 'SMS_HISTORY', 'sms_1', 'AD-IPPB', ${midnightOct27 + 27000000}, $midnightOct27, 'CONTENT', 'SUCCESS', 'INR', 'UPI', NULL, NULL, NULL, NULL, NULL, 'IPPB', NULL, 1)")
                        db.execSQL("INSERT INTO transaction_evidence VALUES (2, 'SMS_HISTORY', 'sms_2', 'VK-HDFCBK', $timedOct28, $timedOct28, 'CONTENT', 'SUCCESS', 'INR', 'UPI', '624571790002', NULL, NULL, NULL, NULL, 'HDFC', NULL, 1)")
                        db.execSQL("INSERT INTO known_financial_accounts VALUES ('ippb_2959', 'ippb', 'IPPB', '2959', 'BANK_ACCOUNT', 'HIGH', 'SMS', $timedOct28, $timedOct28)")
                        db.execSQL("INSERT INTO deleted_transaction_tombstones VALUES ('sms_999', 'SMS_HISTORY', $timedOct28)")
                        db.execSQL("INSERT INTO historical_import_sessions VALUES ('sess_active', $timedOct28, $timedOct28, $midnightOct27, $timedOct28, 'ONBOARDING', 'RECOVERING', 3, 2, 0, 0, 0, 0, 0, 0, 1, 256.50, 0.0, 3, 3, 'INTERRUPTED', NULL, NULL)")
                        db.execSQL("INSERT INTO historical_import_items VALUES ('sess_active', 'sms_1', 0, 'sms_1', $midnightOct27, 'ippb_2959', 0, 'INSERTED', 1, NULL, $timedOct28)")
                        db.execSQL("INSERT INTO historical_import_items VALUES ('sess_active', 'sms_2', 1, 'sms_2', $timedOct28, 'hdfc_4821', 0, 'INSERTED', 2, NULL, $timedOct28)")
                        db.execSQL("INSERT INTO historical_import_items VALUES ('sess_active', 'sms_3', 2, 'sms_3', $timedOct28, 'hdfc_4821', 0, 'UNPROCESSED', NULL, NULL, $timedOct28)")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                })
                .build()
        )
        helper.writableDatabase.close()
        helper.close()

        // Open with Room V13 -> runs MIGRATION_11_12 + MIGRATION_12_13 AND strict Room schema hash validation!
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14)
            .build()
            .also { openDbs.add(it) }

        val expenses = db.expenseDao().getAllExpensesList()
        assertEquals(2, expenses.size)
        val e1 = expenses.single { it.id == 1 }
        val e2 = expenses.single { it.id == 2 }
        // Exact values preserved, midnight NOT blindly assumed date-only!
        assertEquals(midnightOct27, e1.dateMillis)
        assertEquals(2000L, e1.amountMinor)
        assertEquals("UNKNOWN_LEGACY", e1.timestampPrecision)
        assertNull(e1.timestampSource)
        assertEquals("USER_ASSIGNED", e1.categorySource)
        assertEquals(timedOct28, e2.dateMillis)
        assertEquals(23650L, e2.amountMinor)
        assertEquals("UNKNOWN_LEGACY", e2.timestampPrecision)

        val evs = db.expenseDao().evidenceFor(listOf(1, 2))
        assertEquals(2, evs.size)
        assertTrue(evs.all { it.timestampPrecision == "UNKNOWN_LEGACY" })

        assertEquals(1, db.knownFinancialAccountDao().getAll().size)
        assertTrue(db.expenseDao().isSourceKeyTombstoned("sms_999"))
        assertEquals("RECOVERING", db.historicalImportDao().getSession("sess_active")!!.state)
        assertEquals(1, db.historicalImportDao().getUnprocessedItems("sess_active").size)

        val integrity = db.openHelper.readableDatabase.query("PRAGMA integrity_check").use { it.moveToFirst(); it.getString(0) }
        val fkErrors = db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count }
        val idxCount = db.openHelper.readableDatabase.query("PRAGMA index_list('transaction_evidence')").use { it.count }
        Log.i("PHASE17_MIG", "integrity=$integrity fkErrors=$fkErrors evIndices=$idxCount expenses=${expenses.size} ev=${evs.size}")
        assertEquals("ok", integrity)
        assertEquals(0, fkErrors)
        assertTrue("Expected >= 5 new indices on transaction_evidence, got $idxCount", idxCount >= 5)
    }

    @Test
    fun realSqlite_apsrtcTwoFares_explicitMidnightVsDateOnly_refund_delayedRef_andCrossSource(): Unit = runBlocking {
        val db = openTempV12Db("phase17_integration.db")
        TransactionPersistenceManager.ensureInitialized(db)
        val dao = db.expenseDao()

        // 1. Two date-only APSRTC ₹20 fares (07:25 & 17:45) -> 2 expenses, 2 evidence, ₹40
        val r1 = istMillis(2026, Calendar.OCTOBER, 27, 7, 25)
        val r2 = istMillis(2026, Calendar.OCTOBER, 27, 17, 45)
        val reader = InMemorySmsReader(
            true,
            listOf(
                SmsRecord(1L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 27-10-26. Avl Bal Rs.500.00. -IPPB", r1),
                SmsRecord(2L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 27-10-26. Avl Bal Rs.480.00. -IPPB", r2)
            )
        )
        val scan = HistoricalSmsImportManager(reader, dao, TransactionPersistenceManager)
            .scan(istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0), istMillis(2026, Calendar.DECEMBER, 31, 23, 59)) as SmsScanResult.Success
        val engine = HistoricalImportEngine(dao, db.historicalImportDao(), reader, { true }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val out = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, out.snapshot.state)
        val apsrtcRows = dao.getAllExpensesList().filter { it.merchant.contains("APSRTC", true) }
        assertEquals(2, apsrtcRows.size)
        assertEquals(40.0, apsrtcRows.totalAmount(), 0.001)
        assertEquals(2, dao.evidenceFor(apsrtcRows.map { it.id }).size)
        assertTrue(apsrtcRows.all { it.timestampPrecision == TimestampPrecision.EXPLICIT_DATE_ONLY.name })

        // 2. Explicit midnight stays EXPLICIT_DATE_TIME after reload
        TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("VK-HDFCBK", "sms_10", istMillis(2026, Calendar.OCTOBER, 27, 12, 0), "VK-HDFCBK", "Rs.100.00 debited from A/c XX4821 to NightShop on 27/10/2026 00:00", category = "sms"),
            dao
        )
        val night = dao.getExpenseByNotificationKey("sms_10")!!
        assertEquals(TimestampPrecision.EXPLICIT_DATE_TIME.name, night.timestampPrecision)
        assertEquals(TimestampSource.CONTENT.name, night.timestampSource)

        // 3. Same-day date-only refund links cleanly to timed purchase
        val pTime = istMillis(2026, Calendar.OCTOBER, 28, 14, 30)
        TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("VK-HDFCBK", "sms_20", pTime, "VK-HDFCBK", "Rs.1250.00 debited from A/c XX4821 to Amazon on 28/10/2026 14:30 Ref 624571790250", category = "sms"),
            dao
        )
        val refRes = TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("VK-HDFCBK", "sms_21", pTime + 3600_000L, "VK-HDFCBK", "Refund of Rs.1250.00 from Amazon credited to A/c XX4821 on 28-10-26 Ref 624571790250", category = "sms"),
            dao
        ) as ExpensePersistenceResult.Inserted
        assertFalse(refRes.expense.isPending)
        assertEquals(TransactionRelationshipType.REFUND, refRes.expense.relationshipType)

        // 4. Same ₹500 bank SMS + PhonePe w/ matching ref -> 1 expense, 2 evidence, ₹500
        TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("VK-HDFCBK", "sms_30", pTime, "VK-HDFCBK", "Rs.500.00 debited from A/c XX4821 to Swiggy on 28/10/2026 14:30 Ref 431908123456", category = "sms"),
            dao
        )
        val corr = TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("com.phonepe.app", "pp_30", pTime + 5_000L, "PhonePe", "Paid Rs.500 to Swiggy. UPI Ref 431908123456"),
            dao
        )
        assertTrue(corr is ExpensePersistenceResult.Enriched)
        val swiggy = dao.getExpenseByNotificationKey("sms_30")!!
        assertEquals(2, dao.evidenceFor(listOf(swiggy.id)).size)

        // 5. Delayed 72h bank SMS with matching ref still correlates via indexed paymentsByReference
        val delayStart = istMillis(2026, Calendar.NOVEMBER, 1, 10, 0)
        TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("com.google.android.apps.nbu.paisa.user", "gp_40", delayStart, "GPay", "Paid Rs.800 to Croma. UPI Ref 987650001112"),
            dao
        )
        val delayRes = TransactionPersistenceManager.processCapturedNotification(
            CapturedNotificationInfo("VK-HDFCBK", "sms_40", delayStart + 72 * 3600_000L, "VK-HDFCBK", "Rs.800.00 debited from A/c XX4821 to Croma on 04/11/2026 10:00 Ref 987650001112", category = "sms"),
            dao
        )
        assertTrue("Expected Enriched or ReviewPending for 72h ref match, got $delayRes",
            delayRes is ExpensePersistenceResult.Enriched || delayRes is ExpensePersistenceResult.ReviewPending)
        Log.i("PHASE17_INT", "apsrtc=${apsrtcRows.size} nightPrec=${night.timestampPrecision} refundPending=${refRes.expense.isPending} swiggyEv=2 delayRes=${delayRes::class.simpleName}")
        Unit
    }
}
