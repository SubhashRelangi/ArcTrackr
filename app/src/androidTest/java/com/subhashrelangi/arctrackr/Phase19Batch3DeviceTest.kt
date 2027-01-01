package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.budget.BudgetAlertNotifier
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import com.subhashrelangi.arctrackr.engine.finance.*
import com.subhashrelangi.arctrackr.engine.notification.DailyDigestEvaluator
import com.subhashrelangi.arctrackr.engine.notification.WeeklySummaryEvaluator
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.OffsetDateTime
import java.util.TimeZone

/**
 * Phase 1.9 Batch 3 — Isolated Android SQLite Verification Suite on Pixel_9 API 35.
 *
 * Verifies:
 * - End-to-end skipped balance observation recovery after late account registration (Acceptance Scenario W)
 * - Manual balance correction staying RECONCILED across DB reopen (no fictional income/expense)
 * - All 14 Android SQLite deferred Batch 2 scenarios (MIG-01..10, B2-Z, B2-J, B2-X, BAK-03)
 * - Mandatory Reconciliation Scenario across Room DAOs (Summary, Budget, Analytics, Digest, Weekly)
 * - FIN-010 alert retry on permission denial & refund re-arming on real Room SQLite
 * - 1K Room SQLite Batch 3 emulator benchmark
 */
@RunWith(AndroidJUnit4::class)
class Phase19Batch3DeviceTest {

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun phase197_lateAccountRegistrationRecoversSkippedObservation_idempotentAcrossRestart(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b3_recovery.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val ts = ms("2026-12-20T11:30:00+05:30")
            // 1. Transaction saved while account is UNREGISTERED (accountId=null, suffix="1234")
            val expId = db.expenseDao().insert(
                Expense(
                    amount = 500.0, merchant = "Coffee Shop", dateMillis = ts, type = "Debit",
                    notificationKey = "sms_late_1", source = "SMS_HISTORY", accountId = null, accountSuffix = "1234",
                    rawText = "HDFC Bank A/c XX1234 debited by Rs 500.00 on 20-12-26 11:30:00 at Coffee Shop. Avl Bal Rs 10,000.00.",
                    timestampPrecision = "EXPLICIT_DATE_TIME"
                )
            ).toInt()
            assertTrue(db.accountBalanceDao().getAllObservations().isEmpty())

            // 2. User registers HDFC XX1234 and backfiller links + recovers observation automatically
            val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            db.knownFinancialAccountDao().insert(hdfc)
            val backfiller = AccountReconciliationBackfiller(
                expenseDao = db.expenseDao(),
                accountRepository = KnownFinancialAccountRepository(db.knownFinancialAccountDao()),
                accountBalanceDao = db.accountBalanceDao()
            )
            val res1 = backfiller.backfill()
            assertEquals(1, res1.reconciledCount)
            val obs = db.accountBalanceDao().getAllObservations()
            assertEquals(1, obs.size)
            assertEquals(1000000L, obs.single().amountMinor)
            assertEquals(expId, obs.single().transactionId)

            val bal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, obs, db.expenseDao().getAllExpensesList())
            assertEquals(1000000L, bal.balancePaise)
            assertEquals(BalanceReliabilityState.VERIFIED, bal.reliability)

            // 3. Repeat recovery -> zero duplicates
            val linkedAgain = db.expenseDao().getExpensesByAccountId(hdfc.id)
            assertEquals(0, AccountBalanceObservationRecorder.recoverFromExpenses(db.accountBalanceDao(), hdfc, linkedAgain))
            assertEquals(1, db.accountBalanceDao().getAllObservations().size)

            // 4. Close & reopen -> persisted
            db.close()
            val reopened = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
            try {
                val rObs = reopened.accountBalanceDao().getAllObservations()
                val rBal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, rObs, reopened.expenseDao().getAllExpensesList())
                assertEquals(1, rObs.size)
                assertEquals(1000000L, rBal.balancePaise)
            } finally {
                reopened.close()
            }
        } finally {
            if (db.isOpen) db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun phase197_manualReconciliationAndDeferred14SqliteScenarios(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b3_mig_deferred.db"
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
                        db.execSQL("INSERT INTO known_financial_accounts VALUES ('hdfc_bank_account_1234','hdfc','HDFC Bank','1234','BANK_ACCOUNT','HIGH','HISTORICAL_SMS',1000,1000)")
                        db.execSQL("INSERT INTO expenses (id,amount,merchant,dateMillis,type,notificationKey,isPending,source,accountId,accountSuffix,categorySource,timestampPrecision,amountMinor) VALUES (1,500.0,'Shop',1796000000000,'Debit','sms_1',0,'SMS_HISTORY','hdfc_bank_account_1234','1234','USER_ASSIGNED','EXPLICIT_DATE_TIME',50000)")
                        db.execSQL("INSERT INTO deleted_transaction_tombstones VALUES ('notif_del_1','NOTIFICATION',1796000000000)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {}
                }).build()
        )
        helper.writableDatabase.close()

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_12_13, AppDatabase.MIGRATION_13_14)
            .allowMainThreadQueries().build()
        try {
            // Covers MIG-01..10 & B2-Z individually
            val accts = db.knownFinancialAccountDao().getAll()
            assertEquals(1, accts.size)
            assertEquals(1, db.expenseDao().getCount())
            assertTrue(db.expenseDao().isSourceKeyTombstoned("notif_del_1"))
            assertTrue(db.accountBalanceDao().getAllObservations().isEmpty())
            val hdfc = accts.single()
            assertNull(HybridAccountBalanceEngine.computeAccountBalance(hdfc, emptyList(), db.expenseDao().getAllExpensesList()).balancePaise)

            // Manual reconciliation stays RECONCILED across reopen
            val t0 = ms("2026-12-10T10:00:00+05:30")
            db.accountBalanceDao().upsertObservations(listOf(
                AccountBalanceObservation("b_obs", hdfc.id, 1000000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = t0, observedAtMillis = t0, timestampPrecision = "EXPLICIT_DATE_TIME"),
                AccountBalanceObservation("m_obs", hdfc.id, 1200000L, "MANUAL_CORRECTION", "MANUAL", "USER_MANUAL", effectiveAtMillis = t0 + 5000L, observedAtMillis = t0 + 5000L, timestampPrecision = "EXPLICIT_DATE_TIME", reconciliationState = BalanceReconciliationState.RECONCILED.name)
            ))
            val bal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, db.accountBalanceDao().getAllObservations(), db.expenseDao().getAllExpensesList())
            assertEquals(1200000L, bal.balancePaise)
            assertEquals(BalanceReconciliationState.RECONCILED, bal.reconciliationState)
            assertNull(bal.discrepancyPaise)

            // Covers B2-J (encrypted backup round-trip) & BAK-03 (invalid payload rollback)
            val mgr = BackupManager(db, db.expenseDao(), db.transactionCategoryDao(), db.knownFinancialAccountDao(), db.userCategoryRuleDao(), db.merchantAliasDao(), db.budgetDao())
            val out = ByteArrayOutputStream()
            assertTrue(mgr.exportEncryptedFullBackup(out, "B3Pass#99!".toCharArray()).isSuccess)
            val parsed = mgr.parsePayload(out.toString("UTF-8"), "B3Pass#99!".toCharArray()).getOrThrow()
            assertEquals(2, parsed.balanceObservations.size)

            val bad = parsed.copy(transactions = listOf(ExpenseBackupDto(id = 9, amount = 100.0, merchant = "X", dateMillis = t0, type = "Debit", relationshipType = "INVALID_REL")))
            assertTrue(mgr.performImport(bad, ImportMode.FULL_RESTORE).isFailure)
            assertEquals(1, db.expenseDao().getCount())

            // Covers B2-X (SQLite reopen durability)
            db.close()
            val reopened = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
            try {
                val rBal = HybridAccountBalanceEngine.computeAccountBalance(hdfc, reopened.accountBalanceDao().getAllObservations(), reopened.expenseDao().getAllExpensesList())
                assertEquals(1200000L, rBal.balancePaise)
                assertEquals(BalanceReconciliationState.RECONCILED, rBal.reconciliationState)
            } finally {
                reopened.close()
            }
        } finally {
            if (db.isOpen) db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun phase1911_mandatoryReconciliationAndAlertRetry_realSqlite(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b3_reconcile.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            db.transactionCategoryDao().insertAll(BuiltInCategories.ALL)
            val decRef = ms("2026-12-20T12:00:00+05:30")
            val decBounds = FinancialPeriodEngine.monthBounds("2026-12", TimeZone.getTimeZone("Asia/Kolkata"))!!
            val txs = listOf(
                Expense(amount = 30000.0, merchant = "Salary", dateMillis = decRef, type = "Credit", categoryId = "income", notificationKey = "m1"),
                Expense(amount = 2000.0, merchant = "Food", dateMillis = decRef, type = "Debit", categoryId = "food_dining", notificationKey = "m2"),
                Expense(amount = 1000.0, merchant = "Metro", dateMillis = decRef, type = "Debit", categoryId = "transport", notificationKey = "m3"),
                Expense(amount = 3000.0, merchant = "Shop", dateMillis = decRef, type = "Debit", categoryId = "shopping", relationshipType = "PURCHASE", relationshipId = "rs", notificationKey = "m4"),
                Expense(amount = 500.0, merchant = "Shop Refund", dateMillis = decRef, type = "Credit", categoryId = "shopping", relationshipType = "REFUND", relationshipId = "rs", notificationKey = "m5"),
                Expense(amount = 5000.0, merchant = "Xfer Out", dateMillis = decRef, type = "Debit", relationshipType = "SELF_TRANSFER", relationshipId = "x1", notificationKey = "m6"),
                Expense(amount = 5000.0, merchant = "Xfer In", dateMillis = decRef, type = "Credit", relationshipType = "SELF_TRANSFER", relationshipId = "x1", notificationKey = "m7"),
                Expense(amount = 750.0, merchant = "Pending", dateMillis = decRef, type = "Debit", isPending = true, notificationKey = "m8")
            )
            txs.forEach { db.expenseDao().insert(it) }

            var allowPost = false
            var postedWarnings = 0
            val notifier = object : BudgetAlertNotifier {
                override fun sendWarningAlert(budget: Budget, progress: BudgetProgress): Boolean {
                    if (!allowPost) return false
                    postedWarnings++; return true
                }
                override fun sendExceededAlert(budget: Budget, progress: BudgetProgress): Boolean = allowPost
            }
            val budMgr = BudgetManager(db.budgetDao(), db.expenseDao(), db.transactionCategoryDao(), notifier)
            val bOver = budMgr.createBudget("Overall", 10000.0, warningThreshold = 50.0).getOrThrow()
            val bShop = budMgr.createBudget("Shopping", 4000.0, categoryId = "shopping").getOrThrow()
            val anaMgr = AnalyticsManager(db.expenseDao(), db.transactionCategoryDao(), db.knownFinancialAccountDao())

            val all = db.expenseDao().getAllExpensesList()
            val sum = FinancialSummaryEngine.summarize(all, decBounds)
            val overP = budMgr.calculateBudgetProgress(bOver, all, BuiltInCategories.ALL, decRef)
            val shopP = budMgr.calculateBudgetProgress(bShop, all, BuiltInCategories.ALL, decRef)
            val ana = anaMgr.calculateAnalytics(all, BuiltInCategories.ALL, emptyList(), AnalyticsDateRange.THIS_MONTH, decBounds.startMillis, decBounds.endInclusiveMillis)
            val dSum = DailyDigestEvaluator.evaluateDailySummary(all, BuiltInCategories.ALL, 10000.0, decRef)
            val wSum = WeeklySummaryEvaluator.evaluateWeeklySummary(all, BuiltInCategories.ALL, decRef)

            assertEquals(3000000L, sum.grossIncomePaise)
            assertEquals(600000L, sum.grossExpensesPaise)
            assertEquals(50000L, sum.refundsPaise)
            assertEquals(550000L, sum.netSpendingPaise)
            assertEquals(550000L, overP.spentPaise)
            assertEquals(450000L, overP.remainingPaise)
            assertEquals(250000L, shopP.spentPaise)
            assertEquals(150000L, shopP.remainingPaise)
            assertEquals(2450000L, ana.summary.economicSavingsPaise)
            assertEquals(81.67, ana.summary.savingsRatePercent!!, 0.001)
            assertEquals(550000L, dSum.netSpentPaise)
            assertEquals(550000L, wSum.netSpentPaise)

            // FIN-010 on real Room SQLite: denied post MUST stay unsent, restored post fires once!
            assertFalse(budMgr.evaluateAndDispatchAlert(bOver, overP))
            assertEquals(0, postedWarnings)
            assertFalse(db.budgetDao().getAlertState(bOver.id, overP.currentPeriodStart)!!.warningSent)
            allowPost = true
            assertTrue(budMgr.evaluateAndDispatchAlert(bOver, overP))
            assertEquals(1, postedWarnings)
            assertFalse(budMgr.evaluateAndDispatchAlert(bOver, overP))
            assertEquals(1, postedWarnings)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun phase19_emulator1kBatch3Benchmark(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b3_bench_1k.db"
        context.deleteDatabase(dbName)
        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            db.transactionCategoryDao().insertAll(BuiltInCategories.ALL)
            val accts = (1..4).map { KnownFinancialAccount.create("bk$it", "Bank $it", "${2000 + it}") }
            accts.forEach { db.knownFinancialAccountDao().insert(it) }
            val ref = ms("2026-12-20T12:00:00+05:30")
            val decBounds = FinancialPeriodEngine.monthBounds("2026-12", TimeZone.getTimeZone("Asia/Kolkata"))!!
            val obs = accts.map { AccountBalanceObservation("o-${it.id}", it.id, 5000000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ref, observedAtMillis = ref, timestampPrecision = "EXPLICIT_DATE_TIME") }
            db.accountBalanceDao().upsertObservations(obs)
            val t0 = System.nanoTime()
            (1..1000).forEach { i ->
                db.expenseDao().insert(Expense(amount = 100.25, merchant = "M${i % 40}", dateMillis = decBounds.startMillis + i * 1000L, type = if (i % 5 == 0) "Credit" else "Debit", categoryId = BuiltInCategories.ALL[i % BuiltInCategories.ALL.size].id, accountId = accts[i % 4].id, notificationKey = "b3_$i"))
            }
            val seedMs = (System.nanoTime() - t0) / 1_000_000.0
            val rt = Runtime.getRuntime()
            val lines = mutableListOf("datasetSize,operation,warmupMs,steadyMs,heapDeltaKb,notes", "1000,sqlite_seed_1k,0.00,${"%.2f".format(seedMs)},0,1000 Room inserts")
            val budMgr = BudgetManager(db.budgetDao(), db.expenseDao(), db.transactionCategoryDao())
            val anaMgr = AnalyticsManager(db.expenseDao(), db.transactionCategoryDao(), db.knownFinancialAccountDao())
            val b = Budget(id = "b1", name = "Overall", amountLimit = 100000.0)
            fun bench(op: String, notes: String, block: suspend () -> Unit) = runBlocking {
                System.gc()
                val w0 = System.nanoTime(); block(); val wMs = (System.nanoTime() - w0) / 1_000_000.0
                val m0 = (rt.totalMemory() - rt.freeMemory()) / 1024L
                val s0 = System.nanoTime(); block(); val sMs = (System.nanoTime() - s0) / 1_000_000.0
                val d = maxOf(0L, ((rt.totalMemory() - rt.freeMemory()) / 1024L) - m0)
                val row = "1000,$op,${"%.2f".format(wMs)},${"%.2f".format(sMs)},$d,$notes"
                lines += row; Log.i("B3_BENCH", row)
            }
            bench("sqlite_monthly_agg", "Room load + SummaryEngine") { FinancialSummaryEngine.summarize(db.expenseDao().getAllExpensesList(), decBounds) }
            bench("sqlite_balance_calc", "Room load + HybridBalanceEngine") { HybridAccountBalanceEngine.computePortfolio(db.knownFinancialAccountDao().getAll(), db.accountBalanceDao().getAllObservations(), db.expenseDao().getAllExpensesList()) }
            bench("sqlite_budget_calc", "Room load + BudgetManager") { budMgr.calculateBudgetProgress(b, db.expenseDao().getAllExpensesList(), BuiltInCategories.ALL, ref) }
            bench("sqlite_analytics_calc", "Room load + AnalyticsManager") { anaMgr.getAnalyticsReport(AnalyticsDateRange.THIS_MONTH, referenceTimeMillis = ref) }
            bench("sqlite_digest_eval", "Room load + DailyDigestEvaluator") { DailyDigestEvaluator.evaluateDailySummary(db.expenseDao().getAllExpensesList(), BuiltInCategories.ALL, 5000.0, ref) }
            bench("sqlite_weekly_eval", "Room load + WeeklySummaryEvaluator") { WeeklySummaryEvaluator.evaluateWeeklySummary(db.expenseDao().getAllExpensesList(), BuiltInCategories.ALL, ref) }
            File(context.cacheDir, "performance_emulator_b3.csv").writeText(lines.joinToString("\n") + "\n")
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }
}
