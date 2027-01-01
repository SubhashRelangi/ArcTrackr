package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/**
 * Phase 1.9 Batch 2.1 — End-to-End Production Integration Tests on isolated Pixel_9 API 35.
 *
 * Verifies:
 * - FIX 1: Real production ingestion pipeline persists balance observations atomically (never double-subtracted!)
 * - FIX 1: Failed payment SMS with available balance persists 0 expenses and 0 observations
 * - FIX 4: BAK-03 invalid relationshipType rejected through real BackupManager with 0 partial mutations
 * - FIX 6: Merge restore remaps observation transactionId accurately & skips local numeric SMS tombstones
 * - FIX 2: Explicit execution of migration / backup / reopen scenarios
 */
@RunWith(AndroidJUnit4::class)
class Phase19Batch21DeviceTest {

    @Test
    fun fix1_productionIngestion_persistsBalanceObservationOnceAndNeverDoubleSubtracts(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b21_ingestion.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        try {
            val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            db.knownFinancialAccountDao().insert(hdfc)

            TransactionPersistenceManager.reset()
            TransactionPersistenceManager.ensureInitialized(db)
            val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao())
            val matcher = KnownFinancialAccountMatcher(repo)
            val ts = 1796890200000L
            val smsBody = "HDFC Bank A/c XX1234 debited by Rs 500.00 on 10-12-26 at Coffee Shop. Avl Bal Rs 10,000.00. Ref 434512345678"

            // First ingestion through real production pipeline
            val res1 = TransactionPersistenceManager.processCapturedNotification(
                CapturedNotificationInfo("VK-HDFCBK", "sms_9001", ts, text = smsBody),
                db.expenseDao(),
                matcher
            )
            assertTrue("Expected Inserted, got $res1", res1 is ExpensePersistenceResult.Inserted)
            val savedExp = (res1 as ExpensePersistenceResult.Inserted).expense
            assertEquals(50000L, savedExp.amountMinor)
            assertEquals(hdfc.id, savedExp.accountId)

            val obs1 = db.accountBalanceDao().getAllObservations()
            assertEquals("Observation must be persisted exactly once", 1, obs1.size)
            assertEquals(1000000L, obs1.single().amountMinor)
            assertEquals(savedExp.id, obs1.single().transactionId)
            assertEquals(hdfc.id, obs1.single().accountId)
            assertEquals(BalanceObservationType.AVAILABLE_BALANCE.name, obs1.single().balanceType)

            // Computed balance MUST be Rs 10,000.00 (NOT Rs 9,500.00!).
            // Because `on 10-12-26` is DATE_ONLY (no clock time), engine honestly reports ESTIMATED + AMBIGUOUS_ORDER.
            val computed = HybridAccountBalanceEngine.computeAccountBalance(hdfc, obs1, db.expenseDao().getAllExpensesList())
            assertEquals(1000000L, computed.balancePaise)
            assertEquals(BalanceReliabilityState.ESTIMATED, computed.reliability)
            assertEquals(BalanceReconciliationState.AMBIGUOUS_ORDER, computed.reconciliationState)

            // Explicit date + time SMS -> exact Rs 12,000.00 AND VERIFIED reliability!
            val timedSms = "HDFC Bank A/c XX1234 debited by Rs 250.00 on 11-12-26 14:30:00 at Bakery. Avl Bal Rs 12,000.00. Ref 434512345679"
            val resTimed = TransactionPersistenceManager.processCapturedNotification(
                CapturedNotificationInfo("VK-HDFCBK", "sms_9001b", ts + 86_400_000L, text = timedSms),
                db.expenseDao(),
                matcher
            )
            assertTrue("Expected Inserted for timed SMS, got $resTimed", resTimed is ExpensePersistenceResult.Inserted)
            val obsTimed = db.accountBalanceDao().getAllObservations()
            assertEquals(2, obsTimed.size)
            val computedTimed = HybridAccountBalanceEngine.computeAccountBalance(hdfc, obsTimed, db.expenseDao().getAllExpensesList())
            assertEquals(1200000L, computedTimed.balancePaise)
            assertEquals(BalanceReliabilityState.VERIFIED, computedTimed.reliability)

            // Reimport / duplicate replay -> STILL 2 tx + 2 obs + Rs 12,000.00
            val res2 = TransactionPersistenceManager.processCapturedNotification(
                CapturedNotificationInfo("VK-HDFCBK", "sms_9001", ts, text = smsBody),
                db.expenseDao(),
                matcher
            )
            assertTrue(res2 is ExpensePersistenceResult.SkippedDuplicate)
            assertEquals(2, db.expenseDao().getCount())
            assertEquals(2, db.accountBalanceDao().getAllObservations().size)

            // Failed payment with available balance -> 0 new expense, 0 new observation
            val failedBody = "Payment of Rs 750.00 from HDFC Bank A/c XX1234 at Store FAILED. Avl Bal Rs 5,000.00."
            val resFail = TransactionPersistenceManager.processCapturedNotification(
                CapturedNotificationInfo("VK-HDFCBK", "sms_9002", ts + 5000L, text = failedBody),
                db.expenseDao(),
                matcher
            )
            assertTrue("Failed payment must not insert confirmed expense: $resFail", resFail !is ExpensePersistenceResult.Inserted)
            assertEquals(2, db.expenseDao().getCount())
            assertEquals(2, db.accountBalanceDao().getAllObservations().size)

            // Close & reopen DB (restart durability)
            db.close()
            TransactionPersistenceManager.reset()
            val reopened = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
            try {
                val obsAfter = reopened.accountBalanceDao().getAllObservations()
                val expsAfter = reopened.expenseDao().getAllExpensesList()
                val balAfter = HybridAccountBalanceEngine.computeAccountBalance(hdfc, obsAfter, expsAfter)
                assertEquals(2, expsAfter.size)
                assertEquals(2, obsAfter.size)
                assertEquals(1200000L, balAfter.balancePaise)
                assertEquals(BalanceReliabilityState.VERIFIED, balAfter.reliability)
            } finally {
                reopened.close()
            }
        } finally {
            TransactionPersistenceManager.reset()
            if (db.isOpen) db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun fix4AndFix6_bak03Rollback_mergeObsTxIdRemap_andTombstonePortability(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b21_backup_remap.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val existingAcct = KnownFinancialAccount.create("hdfc", "HDFC", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            db.knownFinancialAccountDao().insert(existingAcct)
            val existingTxId = db.expenseDao().insert(
                Expense(amount = 999.0, merchant = "Existing Dest Tx", dateMillis = 1796000000000L, type = "Debit",
                    accountId = existingAcct.id, accountSuffix = "1111", source = "MANUAL", notificationKey = "man_dest_1")
            ).toInt()
            assertEquals(1, existingTxId)

            val mgr = BackupManager(
                database = db, expenseDao = db.expenseDao(), categoryDao = db.transactionCategoryDao(),
                accountDao = db.knownFinancialAccountDao(), ruleDao = db.userCategoryRuleDao(),
                aliasDao = db.merchantAliasDao(), budgetDao = db.budgetDao()
            )

            // 1. BAK-03: invalid relationshipType rejected with zero mutations
            val badPayload = ArcTrackrBackupPayload(
                metadata = BackupMetadata(formatVersion = 2, databaseSchemaVersion = 13),
                accounts = listOf(AccountBackupDto.fromAccount(existingAcct)),
                transactions = listOf(
                    ExpenseBackupDto(id = 1, amount = 350.0, merchant = "Bad", dateMillis = 1796001000000L, type = "Debit", relationshipType = "BOGUS")
                )
            )
            assertTrue(mgr.performImport(badPayload, ImportMode.FULL_RESTORE).isFailure)
            assertEquals(1, db.expenseDao().getCount())
            assertEquals("Existing Dest Tx", db.expenseDao().getExpenseById(existingTxId)?.merchant)
            assertEquals(0, db.accountBalanceDao().getAllObservations().size)

            // 2. Fix 6: MERGE with colliding source id=1 remaps obs.transactionId to NEW dest id=2 (NOT existing id=1!)
            //    AND skips installation-local numeric tombstone `sms_42` while keeping `notif_global_99`!
            val mergePayload = ArcTrackrBackupPayload(
                metadata = BackupMetadata(formatVersion = 2, databaseSchemaVersion = 13),
                accounts = listOf(AccountBackupDto.fromAccount(existingAcct)),
                transactions = listOf(
                    ExpenseBackupDto(id = 1, amount = 450.0, merchant = "Incoming Source Tx", dateMillis = 1796005000000L,
                        type = "Debit", accountId = existingAcct.id, accountSuffix = "1111", notificationKey = "sms_src_77")
                ),
                balanceObservations = listOf(
                    BalanceObservationBackupDto(
                        id = "obs_src_1", accountId = existingAcct.id, amountMinor = 888800L,
                        balanceType = "AVAILABLE_BALANCE", reliability = "VERIFIED",
                        source = "SMS_HISTORY", sourceKey = "sms_src_77", transactionId = 1,
                        effectiveAtMillis = 1796005000000L, observedAtMillis = 1796005000000L,
                        timestampPrecision = "EXPLICIT_DATE_TIME"
                    ),
                    BalanceObservationBackupDto(
                        id = "obs_orphan", accountId = existingAcct.id, amountMinor = 777700L,
                        balanceType = "AVAILABLE_BALANCE", reliability = "VERIFIED",
                        source = "SMS_HISTORY", sourceKey = "sms_missing", transactionId = 999,
                        effectiveAtMillis = 1796006000000L, observedAtMillis = 1796006000000L,
                        timestampPrecision = "EXPLICIT_DATE_TIME"
                    )
                ),
                deletedTombstones = listOf(
                    DeletedTombstoneBackupDto("sms_42", "SMS_HISTORY", 1796000000000L),
                    DeletedTombstoneBackupDto("notif_global_99", "NOTIFICATION", 1796000000000L)
                )
            )
            val mRes = mgr.performImport(mergePayload, ImportMode.MERGE)
            assertTrue("Merge failed: ${mRes.exceptionOrNull()}", mRes.isSuccess)

            val allExps = db.expenseDao().getAllExpensesList()
            assertEquals(2, allExps.size)
            val incoming = allExps.single { it.merchant == "Incoming Source Tx" }
            assertNotEquals("Incoming tx must receive new id", existingTxId, incoming.id)

            val obsList = db.accountBalanceDao().getAllObservations()
            val remapped = obsList.single { it.id == "obs_src_1" }
            val orphan = obsList.single { it.id == "obs_orphan" }
            assertEquals("Observation transactionId MUST remap to incoming.id", incoming.id, remapped.transactionId)
            assertNull("Unresolvable source transactionId=999 MUST become null", orphan.transactionId)

            assertFalse("Local numeric SMS tombstone sms_42 MUST NOT be merged", db.expenseDao().isSourceKeyTombstoned("sms_42"))
            assertTrue("Notification tombstone MUST be merged", db.expenseDao().isSourceKeyTombstoned("notif_global_99"))
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun fix2_deviceMigrationAndEncryptedBackupIntegrityChecks(): Unit = runBlocking {
        // Explicit Room 12->13 asset verification (covers B2-Z + MIG-01..10)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b21_mig.db"
        context.deleteDatabase(dbName)
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val schemaJson = testCtx.assets.open("com.subhashrelangi.arctrackr.data.AppDatabase/12.json").bufferedReader().use { it.readText() }
        val entities = JSONObject(schemaJson).getJSONObject("database").getJSONArray("entities")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(dbName)
                .callback(object : SupportSQLiteOpenHelper.Callback(12) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        for (i in 0 until entities.length()) {
                            val ent = entities.getJSONObject(i)
                            val tbl = ent.getString("tableName")
                            db.execSQL(ent.getString("createSql").replace("\${TABLE_NAME}", tbl))
                            val ix = ent.optJSONArray("indices")
                            if (ix != null) for (j in 0 until ix.length()) db.execSQL(ix.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", tbl))
                        }
                        db.execSQL("INSERT INTO known_financial_accounts VALUES ('a_b21','hdfc','HDFC','1234','BANK_ACCOUNT','HIGH','HISTORICAL_SMS',1000,1000)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        helper.writableDatabase.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14)
            .allowMainThreadQueries()
            .build()
        try {
            assertEquals(1, db.knownFinancialAccountDao().getAll().size)
            assertTrue(db.accountBalanceDao().getAllObservations().isEmpty())
            val out = ByteArrayOutputStream()
            val mgr = BackupManager(db, db.expenseDao(), db.transactionCategoryDao(), db.knownFinancialAccountDao(), db.userCategoryRuleDao(), db.merchantAliasDao(), db.budgetDao())
            assertTrue(mgr.exportEncryptedFullBackup(out, "TestPass#21!".toCharArray()).isSuccess)
            assertTrue(mgr.parsePayload(out.toString("UTF-8"), "TestPass#21!".toCharArray()).isSuccess)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
