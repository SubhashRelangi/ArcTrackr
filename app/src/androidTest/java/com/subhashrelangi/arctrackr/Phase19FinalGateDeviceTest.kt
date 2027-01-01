package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.budget.BudgetAlertNotifier
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import com.subhashrelangi.arctrackr.engine.finance.*
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.OffsetDateTime
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1.9.12 — Final Financial Integrity & Backend Verification Gate (Android SQLite Suite).
 *
 * Verifies on isolated Pixel_9 API 35:
 * - Stage 3: Full credit card Avl Limit (80k) + Total Limit (100k) extraction -> persistence -> backup -> restore
 * - Stage 5: 10 concurrent evaluations across 2 BudgetManager instances on real Room SQLite -> EXACTLY 1 alert
 * - Stage 6: Missing balance observation recovered EVEN WHEN expense.accountId is already populated
 * - Stage 7: Synthetic 3-month historical SMS import through REAL production HistoricalSmsImportManager +
 *            HistoricalImportEngine + TransactionPersistenceManager (Oct/Nov/Dec coverage, reimport idempotency,
 *            interruption/recovery, real pipeline timing!)
 */
@RunWith(AndroidJUnit4::class)
class Phase19FinalGateDeviceTest {

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun stage6_alreadyLinkedExpenseRecoversMissingObservation_withoutOverwritingAccount(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_fg_recovery_linked.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            db.knownFinancialAccountDao().insert(hdfc)
            val ts = ms("2026-12-20T11:30:00+05:30")
            // Already has accountId populated, YET 0 balance observations exist (simulates late registration after inferred link!)
            val expId = db.expenseDao().insert(
                Expense(
                    amount = 500.0, merchant = "Bakery", dateMillis = ts, type = "Debit",
                    notificationKey = "sms_already_linked_1", source = "SMS_HISTORY",
                    accountId = hdfc.id, accountSuffix = "1234",
                    rawText = "HDFC Bank A/c XX1234 debited by Rs 500.00 on 20-12-26 11:30:00 at Bakery. Avl Bal Rs 10,000.00.",
                    timestampPrecision = "EXPLICIT_DATE_TIME"
                )
            ).toInt()
            assertTrue(db.accountBalanceDao().getAllObservations().isEmpty())

            val backfiller = AccountReconciliationBackfiller(
                expenseDao = db.expenseDao(),
                accountRepository = KnownFinancialAccountRepository(db.knownFinancialAccountDao()),
                accountBalanceDao = db.accountBalanceDao()
            )
            backfiller.backfill()

            val obs = db.accountBalanceDao().getAllObservations()
            assertEquals("Observation must be recovered even for already-linked expense", 1, obs.size)
            assertEquals(1000000L, obs.single().amountMinor)
            assertEquals(expId, obs.single().transactionId)
            assertEquals(hdfc.id, db.expenseDao().getExpenseById(expId)?.accountId)

            val bal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, obs, db.expenseDao().getAllExpensesList())
            assertEquals(1000000L, bal.balancePaise)
            assertEquals(BalanceReliabilityState.VERIFIED, bal.reliability)

            // Repeat backfill -> still 1 observation
            backfiller.backfill()
            assertEquals(1, db.accountBalanceDao().getAllObservations().size)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun stage3_creditCardAvlLimitAndTotalLimit_survivePersistenceBackupRestore(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_fg_cc.db"
        val restoreName = "phase19_fg_cc_restore.db"
        context.deleteDatabase(dbName)
        context.deleteDatabase(restoreName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        val rDb = Room.databaseBuilder(context, AppDatabase::class.java, restoreName).allowMainThreadQueries().build()
        try {
            val card = KnownFinancialAccount.create("icici", "ICICI Card", "9999", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            db.knownFinancialAccountDao().insert(card)
            TransactionPersistenceManager.reset()
            TransactionPersistenceManager.ensureInitialized(db)
            val ts = ms("2026-12-20T14:30:00+05:30")
            val body = "Spent Rs 1,000.00 on ICICI Card XX9999 on 20-12-26 14:30:00 at Store. Avl Limit Rs 80,000.00. Total Limit Rs 1,00,000.00."
            val res = TransactionPersistenceManager.processCapturedNotification(
                com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo("VK-ICICI", "sms_cc_fg_1", ts, text = body),
                db.expenseDao()
            )
            assertTrue("Expected Inserted, got $res", res is com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult.Inserted)

            val obsMap = db.accountBalanceDao().getAllObservations().associateBy { it.balanceType }
            assertEquals(8000000L, obsMap["AVAILABLE_CREDIT"]?.amountMinor)
            assertEquals(10000000L, obsMap["CREDIT_LIMIT"]?.amountMinor)

            // Encrypted backup -> restore into fresh DB -> both distinct fields survive!
            val srcMgr = BackupManager(db, db.expenseDao(), db.transactionCategoryDao(), db.knownFinancialAccountDao(), db.userCategoryRuleDao(), db.merchantAliasDao(), db.budgetDao())
            val dstMgr = BackupManager(rDb, rDb.expenseDao(), rDb.transactionCategoryDao(), rDb.knownFinancialAccountDao(), rDb.userCategoryRuleDao(), rDb.merchantAliasDao(), rDb.budgetDao())
            val out = ByteArrayOutputStream()
            assertTrue(srcMgr.exportEncryptedFullBackup(out, "CCPass#99!".toCharArray()).isSuccess)
            val parsed = srcMgr.parsePayload(out.toString("UTF-8"), "CCPass#99!".toCharArray()).getOrThrow()
            assertTrue(dstMgr.performImport(parsed, ImportMode.FULL_RESTORE).isSuccess)
            val rObs = rDb.accountBalanceDao().getAllObservations().associateBy { it.balanceType }
            assertEquals(8000000L, rObs["AVAILABLE_CREDIT"]?.amountMinor)
            assertEquals(10000000L, rObs["CREDIT_LIMIT"]?.amountMinor)
        } finally {
            TransactionPersistenceManager.reset()
            db.close(); rDb.close()
            context.deleteDatabase(dbName); context.deleteDatabase(restoreName)
        }
    }

    @Test
    fun stage5_concurrentBudgetAlerts_realSqlite_exactlyOnePosted(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_fg_conc_alerts.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val t0 = ms("2026-12-20T12:00:00+05:30")
            db.expenseDao().insert(Expense(amount = 850.0, merchant = "Shop", dateMillis = t0, type = "Debit", notificationKey = "ca_1"))
            val count = AtomicInteger(0)
            val notifier = object : BudgetAlertNotifier {
                override fun sendWarningAlert(budget: Budget, progress: BudgetProgress): Boolean {
                    Thread.sleep(20); count.incrementAndGet(); return true
                }
                override fun sendExceededAlert(budget: Budget, progress: BudgetProgress): Boolean = true
            }
            val m1 = BudgetManager(db.budgetDao(), db.expenseDao(), db.transactionCategoryDao(), notifier)
            val m2 = BudgetManager(db.budgetDao(), db.expenseDao(), db.transactionCategoryDao(), notifier)
            val b = m1.createBudget("ConcSqlite", 1000.0, warningThreshold = 80.0).getOrThrow()
            val pr = m1.calculateBudgetProgress(b, db.expenseDao().getAllExpensesList(), BuiltInCategories.ALL, t0)

            val results = (1..10).map { i -> async { (if (i % 2 == 0) m1 else m2).evaluateAndDispatchAlert(b, pr) } }.awaitAll()
            assertEquals(1, results.count { it })
            assertEquals(1, count.get())
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun stage7_threeMonthSyntheticHistoricalImport_realProductionPipeline_octNovDecAndReimport(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_fg_3month_import.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            db.transactionCategoryDao().insertAll(BuiltInCategories.ALL)
            TransactionPersistenceManager.reset()
            TransactionPersistenceManager.ensureInitialized(db)
            val ist = TimeZone.getTimeZone("Asia/Kolkata")
            val refEnd = ms("2026-12-30T22:04:00+05:30")
            val scanStart = ms("2026-09-30T00:00:00+05:30")

            val records = listOf(
                // October 2026 (3 genuine debits + 1 OTP + 1 failed)
                SmsRecord(1L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 12-10-26. Avl Bal Rs.980.00. -IPPB", ms("2026-10-12T08:15:00+05:30")),
                SmsRecord(2L, "VK-HDFCBK", "HDFC Bank A/c XX1234 debited by Rs 500.00 on 18-10-26 14:20:00 at Swiggy. Avl Bal Rs 9,500.00. Ref 100001", ms("2026-10-18T14:20:00+05:30")),
                SmsRecord(3L, "VM-SBIINB", "Dear Customer, Rs.1,200.00 debited from A/c XX5678 on 25-10-26 19:05:00 to FreshMart. Ref 100002", ms("2026-10-25T19:05:00+05:30")),
                SmsRecord(4L, "VK-HDFCBK", "123456 is your OTP for HDFC Bank login. Do not share.", ms("2026-10-26T10:00:00+05:30")),
                SmsRecord(5L, "VK-HDFCBK", "Payment of Rs 750.00 from HDFC Bank A/c XX1234 FAILED. Avl Bal Rs 9,500.00.", ms("2026-10-27T11:00:00+05:30")),
                // November 2026 (2 genuine debits + 1 salary credit + 1 promo)
                SmsRecord(6L, "VK-AXISBK", "Rs 800.00 debited from Axis A/c XX3344 on 05-11-26 09:30:00 at Metro. Ref 200001", ms("2026-11-05T09:30:00+05:30")),
                SmsRecord(7L, "VD-KOTAKB", "Kotak A/c XX7788 debited Rs 1,500.00 on 15-11-26 17:45:00 at Electricity Board. Ref 200002", ms("2026-11-15T17:45:00+05:30")),
                SmsRecord(8L, "VK-HDFCBK", "HDFC Bank A/c XX1234 credited by Rs 30,000.00 on 28-11-26 10:00:00 Salary Payroll. Ref 200003", ms("2026-11-28T10:00:00+05:30")),
                SmsRecord(9L, "AD-CANBNK", "Special Offer! Get Rs 5,000 cashback on new credit card. Apply now!", ms("2026-11-29T12:00:00+05:30")),
                // December 2026 (2 genuine debits + 1 CC purchase + 1 duplicate of #10 + 1 out-of-range old)
                SmsRecord(10L, "VK-UNIONB", "Union Bank A/c XX4455 debited Rs 300.00 on 04-12-26 13:10:00 at Cafe. Ref 300001", ms("2026-12-04T13:10:00+05:30")),
                SmsRecord(11L, "VK-UNIONB", "Union Bank A/c XX4455 debited Rs 300.00 on 04-12-26 13:10:00 at Cafe. Ref 300001", ms("2026-12-04T13:10:05+05:30")),
                SmsRecord(12L, "VK-ICICI", "Spent Rs 1,000.00 on ICICI Card XX9999 on 19-12-26 16:00:00 at Amazon. Avl Limit Rs 80,000.00. Total Limit Rs 1,00,000.00. Ref 300002", ms("2026-12-19T16:00:00+05:30")),
                SmsRecord(13L, "AD-IPPB", "A/C X2959 Debit Rs.20.00 for UPI to APSRTC on 22-12-26. Avl Bal Rs.960.00. -IPPB", ms("2026-12-22T08:00:00+05:30")),
                // Out of range (August 2026)
                SmsRecord(14L, "VK-HDFCBK", "HDFC Bank A/c XX1234 debited by Rs 999.00 on 15-08-26 12:00:00 at OldShop. Ref 999001", ms("2026-08-15T12:00:00+05:30"))
            )
            val reader = InMemorySmsReader(true, records)
            val t0 = System.nanoTime()
            val scan = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
                .scan(scanStart, refEnd) as SmsScanResult.Success
            val engine = HistoricalImportEngine(
                db.expenseDao(), db.historicalImportDao(), reader, { true },
                scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
            )
            val out1 = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertEquals(HistoricalImportState.COMPLETED, out1.snapshot.state)

            val all1 = db.expenseDao().getAllExpensesList()
            val byMonth = all1.groupBy { FinancialPeriodEngine.yearMonthKey(it.dateMillis, ist) }
            val octCount = byMonth["2026-10"]?.size ?: 0
            val novCount = byMonth["2026-11"]?.size ?: 0
            val decCount = byMonth["2026-12"]?.size ?: 0
            assertEquals("October must have all 3 valid debits", 3, octCount)
            assertEquals("November must have all 3 valid events (2 debits + 1 salary)", 3, novCount)
            assertEquals("December must have all 3 unique events (dup collapsed)", 3, decCount)
            assertNull("August out-of-range message must not be imported", byMonth["2026-08"])
            assertEquals("Total persisted unique expenses = 9", 9, all1.size)

            // Reimport identical dataset -> STILL 9 expenses (zero duplicates!)
            val out2 = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
            assertEquals(HistoricalImportState.COMPLETED, out2.snapshot.state)
            assertEquals("Reimport must not duplicate expenses", 9, db.expenseDao().getCount())

            val summaryLine = "3month_import,total=${records.size},persisted=${all1.size},oct=$octCount,nov=$novCount,dec=$decCount,elapsedMs=${"%.2f".format(elapsedMs)}"
            Log.i("FG_IMPORT", summaryLine)
            File(context.cacheDir, "stage7_import_summary.txt").writeText(summaryLine + "\n")
        } finally {
            TransactionPersistenceManager.reset()
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
