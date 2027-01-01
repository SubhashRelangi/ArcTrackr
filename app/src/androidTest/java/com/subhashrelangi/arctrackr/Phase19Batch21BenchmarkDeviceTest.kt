package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Phase 1.9 Batch 2.1 — Isolated Android SQLite 1K emulator benchmark (FIX 9).
 *
 * Uses a dedicated temporary database file (never touches arctrackr_database).
 * Reports warm-up + steady-state latency and JVM heap delta for real SQLite & AES-GCM operations.
 */
@RunWith(AndroidJUnit4::class)
class Phase19Batch21BenchmarkDeviceTest {

    @Test
    fun fix9_emulator1kRoomBenchmark(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "phase19_b21_bench_1k.db"
        val restoreDbName = "phase19_b21_bench_restore_1k.db"
        context.deleteDatabase(dbName)
        context.deleteDatabase(restoreDbName)

        val db = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .allowMainThreadQueries()
            .build()
        val restoreDb = Room.databaseBuilder(context, AppDatabase::class.java, restoreDbName)
            .allowMainThreadQueries()
            .build()

        try {
            val accts = (1..4).map {
                KnownFinancialAccount.create(
                    institutionId = "bank$it",
                    institutionName = "Bank $it",
                    accountSuffix = "${1000 + it}",
                    instrumentType = InstrumentType.BANK_ACCOUNT,
                    confidence = IdentityConfidence.HIGH,
                    source = AccountSource.USER_CONFIRMED
                )
            }
            accts.forEach { db.knownFinancialAccountDao().insert(it) }

            val baseTs = 1796000000000L
            val obs = accts.map {
                AccountBalanceObservation(
                    id = "obs-${it.id}",
                    accountId = it.id,
                    amountMinor = 5000000L,
                    balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
                    reliability = BalanceReliabilityState.VERIFIED.name,
                    source = "SMS_HISTORY",
                    effectiveAtMillis = baseTs,
                    observedAtMillis = baseTs,
                    timestampPrecision = "EXPLICIT_DATE_TIME"
                )
            }
            db.accountBalanceDao().upsertObservations(obs)

            val txs = (1..1000).map { i ->
                Expense(
                    amount = 100.25,
                    merchant = "Merchant $i",
                    dateMillis = baseTs + (i * 1000L),
                    type = if (i % 5 == 0) "Credit" else "Debit",
                    notificationKey = "bench_sms_$i",
                    source = "SMS_HISTORY",
                    accountId = accts[i % accts.size].id,
                    accountSuffix = accts[i % accts.size].accountSuffix,
                    timestampPrecision = "EXPLICIT_DATE_TIME"
                )
            }
            val tInsert0 = System.nanoTime()
            txs.forEach { db.expenseDao().insert(it) }
            val insertMs = (System.nanoTime() - tInsert0) / 1_000_000.0
            assertEquals(1000, db.expenseDao().getCount())

            val rt = Runtime.getRuntime()
            val lines = mutableListOf("datasetSize,operation,warmupMs,steadyMs,heapDeltaKb,notes")
            lines += "1000,sqlite_seed_1k_inserts,0.00,${"%.2f".format(insertMs)},0,1000 individual Room inserts"

            fun bench(name: String, notes: String, block: suspend () -> Unit) = runBlocking {
                System.gc()
                val w0 = System.nanoTime()
                block()
                val wMs = (System.nanoTime() - w0) / 1_000_000.0
                val memBefore = (rt.totalMemory() - rt.freeMemory()) / 1024L
                val s0 = System.nanoTime()
                block()
                val sMs = (System.nanoTime() - s0) / 1_000_000.0
                val memDelta = maxOf(0L, ((rt.totalMemory() - rt.freeMemory()) / 1024L) - memBefore)
                val row = "1000,$name,${"%.2f".format(wMs)},${"%.2f".format(sMs)},$memDelta,$notes"
                lines += row
                Log.i("B21_BENCH", row)
            }

            bench("sqlite_monthly_aggregation", "Room load + FinancialSummaryEngine") {
                val loaded = db.expenseDao().getAllExpensesList()
                val s = FinancialSummaryEngine.summarize(loaded)
                assertTrue(s.grossExpensesPaise > 0L)
            }
            bench("sqlite_balance_recalculation", "Room load + HybridAccountBalanceEngine 4 accts") {
                val loadedAccts = db.knownFinancialAccountDao().getAll()
                val loadedObs = db.accountBalanceDao().getAllObservations()
                val loadedTxs = db.expenseDao().getAllExpensesList()
                val p = HybridAccountBalanceEngine.computePortfolio(loadedAccts, loadedObs, loadedTxs)
                assertTrue(p.liquidAssetsPaise != null)
            }
            val txMgr = TransactionManager(db.expenseDao())
            bench("sqlite_transaction_edit", "10 updates via TransactionManager") {
                for (i in 1..10) {
                    txMgr.updateTransaction(i, amount = 250.50)
                }
            }

            val srcMgr = BackupManager(
                db, db.expenseDao(), db.transactionCategoryDao(),
                db.knownFinancialAccountDao(), db.userCategoryRuleDao(),
                db.merchantAliasDao(), db.budgetDao()
            )
            val dstMgr = BackupManager(
                restoreDb, restoreDb.expenseDao(), restoreDb.transactionCategoryDao(),
                restoreDb.knownFinancialAccountDao(), restoreDb.userCategoryRuleDao(),
                restoreDb.merchantAliasDao(), restoreDb.budgetDao()
            )
            var encBytes = ByteArray(0)
            bench("sqlite_encrypted_export", "AES-256-GCM + PBKDF2 100k + SHA256") {
                val out = ByteArrayOutputStream()
                assertTrue(srcMgr.exportEncryptedFullBackup(out, "BenchPass#21!".toCharArray()).isSuccess)
                encBytes = out.toByteArray()
            }
            lateinit var parsed: ArcTrackrBackupPayload
            bench("sqlite_encrypted_parse_validate", "Decrypt + validate v2 payload") {
                val res = srcMgr.parsePayload(encBytes.toString(Charsets.UTF_8), "BenchPass#21!".toCharArray())
                assertTrue(res.isSuccess)
                parsed = res.getOrThrow()
            }
            bench("sqlite_full_restore_1k", "Atomic Room FULL_RESTORE 1000 txs + 4 obs") {
                assertTrue(dstMgr.performImport(parsed, ImportMode.FULL_RESTORE).isSuccess)
                assertEquals(1000, restoreDb.expenseDao().getCount())
            }

            File(context.cacheDir, "performance_emulator.csv").writeText(lines.joinToString("\n") + "\n")
        } finally {
            db.close()
            restoreDb.close()
            context.deleteDatabase(dbName)
            context.deleteDatabase(restoreDbName)
        }
    }
}
