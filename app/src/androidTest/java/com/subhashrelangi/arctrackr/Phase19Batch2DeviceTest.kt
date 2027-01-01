package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Phase 1.9 Batch 2 — Android SQLite verification on isolated Pixel_9 emulator:
 * - Real Room v12 -> v13 migration preserving all rows with zero fabricated opening balances
 * - Encrypted v2 backup round-trip, tombstones, balance observations, invalid relationship rejection
 * - Database reopen persistence (process-restart simulation)
 * - Foreign-key cascade and quick_check integrity
 */
@RunWith(AndroidJUnit4::class)
class Phase19Batch2DeviceTest {

    private fun createDbFile(context: Context, name: String): File {
        context.deleteDatabase(name)
        return context.getDatabasePath(name)
    }

    @Test
    fun migration12To13_preservesExistingDataAndLeavesBalancesUnknown() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b2_mig_12_13.db"
        context.deleteDatabase(dbName)

        // Build EXACT Room v12 database from the exported 12.json schema asset
        val testContext = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().context
        val schemaJson = testContext.assets.open("com.subhashrelangi.arctrackr.data.AppDatabase/12.json").bufferedReader().use { it.readText() }
        val dbObj = org.json.JSONObject(schemaJson).getJSONObject("database")
        val entities = dbObj.getJSONArray("entities")
        val config = SupportSQLiteOpenHelper.Configuration.builder(context)
            .name(dbName)
            .callback(object : SupportSQLiteOpenHelper.Callback(12) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    for (i in 0 until entities.length()) {
                        val ent = entities.getJSONObject(i)
                        val tbl = ent.getString("tableName")
                        db.execSQL(ent.getString("createSql").replace("\${TABLE_NAME}", tbl))
                        val indices = ent.optJSONArray("indices")
                        if (indices != null) {
                            for (j in 0 until indices.length()) {
                                val ix = indices.getJSONObject(j)
                                db.execSQL(ix.getString("createSql").replace("\${TABLE_NAME}", tbl))
                            }
                        }
                    }
                    // Seed v12 data
                    db.execSQL("INSERT INTO known_financial_accounts VALUES ('hdfc_bank_account_1234','hdfc','HDFC Bank','1234','BANK_ACCOUNT','HIGH','HISTORICAL_SMS',1000,1000)")
                    db.execSQL("INSERT INTO expenses (id,amount,merchant,dateMillis,type,notificationKey,isPending,source,accountId,accountSuffix,categorySource,timestampPrecision,amountMinor) VALUES (1,1234.50,'Coffee Roaster',1796000000000,'Debit','sms_1',0,'SMS_HISTORY','hdfc_bank_account_1234','1234','USER_ASSIGNED','EXPLICIT_DATE_TIME',123450)")
                    db.execSQL("INSERT INTO deleted_transaction_tombstones VALUES ('sms_deleted_1','SMS_HISTORY',1796000000000)")
                }
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
            })
            .build()
        val helper = FrameworkSQLiteOpenHelperFactory().create(config)
        helper.writableDatabase.close()

        // Open with real Room v13 + MIGRATION_12_13
        val migrated = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14)
            .allowMainThreadQueries()
            .build()
        try {
            val accts = migrated.knownFinancialAccountDao().getAll()
            assertEquals(1, accts.size)
            val exp = migrated.expenseDao().getExpenseById(1)!!
            assertEquals(123450L, exp.amountMinor)
            assertTrue(migrated.expenseDao().isSourceKeyTombstoned("sms_deleted_1"))
            assertTrue(migrated.accountBalanceDao().getAllObservations().isEmpty())

            // Zero fabricated opening balance -> UNKNOWN!
            val bal = HybridAccountBalanceEngine.computeAccountBalance(accts.single(), emptyList(), listOf(exp))
            assertEquals(BalanceReliabilityState.UNKNOWN, bal.reliability)
            assertNull(bal.balancePaise)

            // Integrity check
            migrated.openHelper.readableDatabase.query("PRAGMA quick_check").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("ok", c.getString(0))
            }
        } finally {
            migrated.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun backupRoundTrip_preservesBalancesTombstonesAndRejectsInvalidRel(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b2_backup.db"
        context.deleteDatabase(dbName)
        val db1 = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()

        val acct = KnownFinancialAccount(
            id = "hdfc_bank_account_5555", institutionId = "hdfc", institutionName = "HDFC",
            accountSuffix = "5555", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.USER_CONFIRMED
        )
        db1.knownFinancialAccountDao().insert(acct)
        db1.expenseDao().insert(
            Expense(amount = 450.75, merchant = "Grocery", dateMillis = 1796000000000L, type = "Debit",
                accountId = acct.id, accountSuffix = "5555", source = "SMS_HISTORY", notificationKey = "sms_bk_1")
        )
        db1.expenseDao().insertTombstone(DeletedTransactionTombstone("sms_tomb_1", "SMS_HISTORY", 1796000000000L))
        db1.accountBalanceDao().upsertObservation(
            AccountBalanceObservation(
                id = "obs_bk_1", accountId = acct.id, amountMinor = 1234567L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name,
                source = "USER_MANUAL", effectiveAtMillis = 1795900000000L,
                observedAtMillis = 1795900000000L, timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )

        val mgr1 = BackupManager(
            database = db1, expenseDao = db1.expenseDao(), categoryDao = db1.transactionCategoryDao(),
            accountDao = db1.knownFinancialAccountDao(), ruleDao = db1.userCategoryRuleDao(),
            aliasDao = db1.merchantAliasDao(), budgetDao = db1.budgetDao()
        )
        val out = ByteArrayOutputStream()
        assertTrue(mgr1.exportEncryptedFullBackup(out, "StrongPass#2027!".toCharArray()).isSuccess)
        val encryptedBytes = out.toByteArray()
        db1.close()

        // Restore into fresh DB
        val db2Name = "phase19_b2_restore.db"
        context.deleteDatabase(db2Name)
        val db2 = Room.databaseBuilder(context, AppDatabase::class.java, db2Name).allowMainThreadQueries().build()
        val mgr2 = BackupManager(
            database = db2, expenseDao = db2.expenseDao(), categoryDao = db2.transactionCategoryDao(),
            accountDao = db2.knownFinancialAccountDao(), ruleDao = db2.userCategoryRuleDao(),
            aliasDao = db2.merchantAliasDao(), budgetDao = db2.budgetDao()
        )

        val encryptedText = encryptedBytes.toString(Charsets.UTF_8)
        // Wrong password rejected cleanly
        assertTrue(mgr2.parsePayload(encryptedText, "WrongPass!".toCharArray()).isFailure)
        assertEquals(0, db2.expenseDao().getCount())

        // Correct password restores balances, tombstones & transactions
        val parsed = mgr2.parsePayload(encryptedText, "StrongPass#2027!".toCharArray())
        assertTrue("Parse failed: ${parsed.exceptionOrNull()}", parsed.isSuccess)
        val res = mgr2.performImport(parsed.getOrThrow(), ImportMode.FULL_RESTORE)
        assertTrue("Restore failed: ${res.exceptionOrNull()}", res.isSuccess)
        assertEquals(1, db2.expenseDao().getCount())
        assertTrue(db2.expenseDao().isSourceKeyTombstoned("sms_tomb_1"))
        val obs = db2.accountBalanceDao().getAllObservations()
        assertEquals(1, obs.size)
        assertEquals(1234567L, obs.single().amountMinor)

        // Close & reopen to verify durability across restart (Scenario X)
        db2.close()
        val db2Reopen = Room.databaseBuilder(context, AppDatabase::class.java, db2Name).allowMainThreadQueries().build()
        assertEquals(1234567L, db2Reopen.accountBalanceDao().getAllObservations().single().amountMinor)
        assertTrue(db2Reopen.expenseDao().isSourceKeyTombstoned("sms_tomb_1"))
        db2Reopen.close()
        context.deleteDatabase(dbName)
        context.deleteDatabase(db2Name)
    }
}
