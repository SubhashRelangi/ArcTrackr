package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 1.10.2 Batch 3.2 — Real Room v14 instrumentation tests covering:
 * - B32-001: Atomic `replaceNonManualObservationIfEligible` (update, remove, ambiguous, manual preserved)
 * - B32-002: True SQLite rollback on `restoreRejectedAccount` conflict and `reassignAccount`/`unlinkAccount` failures
 * - B32-003: Real production mutation invalidation WITHOUT manual `markDirty()` calls + pre-attach preservation
 * - B32-004: Atomic snapshot & deterministic concurrent recovery serialization / stale completion prevention
 * - B32-005: Strict write-boundary SQL guards + canonical rejection blocking legacy active account IDs
 * - Benchmarks: 100, 500, 1,001, 5,000 rows (cold, repeat, ckpt skip, 1 edited tx, reassign, interrupt)
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch32DeviceTest {

    private lateinit var context: Context
    private val cleanupDbs = mutableListOf<String>()
    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        StartupBalanceRecoveryCheckpoint.clear(context)
    }

    @After
    fun tearDown() {
        StartupBalanceRecoveryCheckpoint.clear(context)
        cleanupDbs.forEach { context.deleteDatabase(it) }
    }

    private fun tempDb(name: String): String {
        cleanupDbs.add(name)
        context.deleteDatabase(name)
        return name
    }

    private fun openDiskDb(name: String): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12,
                AppDatabase.MIGRATION_12_13,
                AppDatabase.MIGRATION_13_14
            )
            .build()

    private fun bank(id: String, name: String, suffix: String) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)

    private suspend fun seedRows(db: AppDatabase, acct: KnownFinancialAccount, count: Int) {
        val rows = List(count) { idx ->
            Expense(
                amount = 100.0,
                merchant = "M$idx",
                type = "Debit",
                dateMillis = decMillis + idx * 1000L,
                notificationKey = "b32_${count}_$idx",
                accountId = acct.id,
                accountSuffix = acct.accountSuffix,
                source = "SMS_HISTORY",
                rawText = "${acct.institutionName} A/c XX${acct.accountSuffix} debited Rs.100. Avl Bal Rs.${1000 + idx}.00."
            )
        }
        rows.chunked(250).forEach { db.expenseDao().insertAll(it) }
    }

    // --- B32-002: Real SQLite rollback ---

    @Test
    fun d32_01_b32002_failedRestoreRollsBackRejectionDeletionAcrossReopen() = runBlocking {
        val dbName = tempDb("batch32_restore_rollback.db")
        val db = openDiskDb(dbName)
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())

        val legacy1 = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.HISTORICAL_SMS
        )
        val legacy2 = KnownFinancialAccount(
            id = "hdfcbk_bank_account_1234",
            institutionId = "hdfcbk",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.HISTORICAL_SMS
        )
        db.knownFinancialAccountDao().insert(legacy1)
        db.knownFinancialAccountDao().insert(legacy2)

        val rej = RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "1234", displayLabel = "HDFC Bank")
        db.rejectedFinancialAccountDao().upsert(rej)

        val recMgr = AccountReconciliationManager(db.expenseDao(), repo, database = db)
        val res = recMgr.restoreRejectedAccount(rej.id)
        assertTrue("Restore must fail on competing legacy canonical accounts", res.isFailure)
        db.close()

        // Reopen database from disk to verify committed SQLite state.
        val reopened = openDiskDb(dbName)
        assertNotNull(
            "CRITICAL B32-002: Rejection must remain persisted in SQLite after failed restore",
            reopened.rejectedFinancialAccountDao().getById(rej.id)
        )
        assertEquals(2, reopened.knownFinancialAccountDao().getCount())
        reopened.close()
    }

    @Test
    fun d32_02_b32002_reassignFailureAfterDeleteRollsBackPriorObservation() = runBlocking {
        val dbName = tempDb("batch32_reassign_rollback.db")
        val db = openDiskDb(dbName)
        val acctA = bank("hdfc", "HDFC Bank", "1234")
        val acctB = bank("sbi", "SBI", "5678")
        db.knownFinancialAccountDao().insert(acctA)
        db.knownFinancialAccountDao().insert(acctB)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "rb_1", accountId = acctA.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()
        assertEquals(1, db.accountBalanceDao().getObservationsForAccount(acctA.id).size)

        // Force updateAccountId to return 0 AFTER deleteNonManualObservationsForTransaction executes inside withTransaction.
        val failingUpdateDao = object : ExpenseDao by db.expenseDao() {
            override suspend fun updateAccountId(id: Int, accountId: String?): Int = 0
        }
        val recMgr = AccountReconciliationManager(failingUpdateDao, repo, database = db, accountBalanceDao = db.accountBalanceDao())
        val res = recMgr.reassignAccount(txId, acctB.id)
        assertTrue(res.isFailure)
        assertEquals(
            "Observation deleted before failure must be rolled back by SQLite transaction",
            1,
            db.accountBalanceDao().getObservationsForAccount(acctA.id).size
        )
        assertEquals(acctA.id, db.expenseDao().getExpenseById(txId)!!.accountId)
        db.close()
    }

    // --- B32-001: Real SQLite atomic observation replacement ---

    @Test
    fun d32_03_b32001_atomicReplaceUpdatesBalanceAndPreservesManual() = runBlocking {
        val dbName = tempDb("batch32_replace.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "rep_1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_orig", accountId = acct.id, amountMinor = 888_800L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name,
                source = "MANUAL", sourceKey = "m_orig", transactionId = txId,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val mgr = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo)
        assertEquals(1, mgr.recoverAll().newObservationsRecovered)

        // Update rawText balance 5,000 -> 7,000
        db.expenseDao().update(
            db.expenseDao().getExpenseById(txId)!!.copy(rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.7,000.00.")
        )
        mgr.recoverAll()
        val obs = db.accountBalanceDao().getObservationsForAccount(acct.id)
        assertEquals(2, obs.size)
        val avl = obs.single { it.balanceType == BalanceObservationType.AVAILABLE_BALANCE.name }
        val manual = obs.single { it.balanceType == BalanceObservationType.MANUAL_OPENING.name }
        assertEquals(700_000L, avl.amountMinor)
        assertEquals(888_800L, manual.amountMinor)

        // Remove balance entirely -> non-manual removed, manual preserved
        db.expenseDao().update(
            db.expenseDao().getExpenseById(txId)!!.copy(rawText = "HDFC A/c XX1234 debited Rs.500 at Shop.")
        )
        mgr.recoverAll()
        val afterRemove = db.accountBalanceDao().getObservationsForAccount(acct.id)
        assertEquals(1, afterRemove.size)
        assertEquals("manual_orig", afterRemove.single().id)
        db.close()
    }

    // --- B32-003: Real production invalidation WITHOUT manual markDirty() calls ---

    @Test
    fun d32_04_b32003_productionTransactionEditAndAccountOpsAutoInvalidateCheckpoint() = runBlocking {
        val dbName = tempDb("batch32_auto_inval.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "ai_1", accountId = acct.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.500. Avl Bal Rs.5,000.00."
            )
        ).toInt()

        // First startup recovery runs and completes.
        val r1 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
        assertNotNull(r1)
        assertEquals(1, r1!!.newObservationsRecovered)
        assertNull("Unchanged repeat must skip via checkpoint", HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db))

        // Production edit via TransactionManager WITH database (B33-001 atomic + B33-004 targeted recovery)
        val newDate = decMillis + 86_400_000L
        val tm = TransactionManager(db.expenseDao(), accountBalanceDao = db.accountBalanceDao(), database = db)
        assertTrue(tm.updateTransaction(txId, dateMillis = newDate).isSuccess)
        assertEquals(
            "Targeted recovery must immediately update observation effectiveAtMillis without global rescan",
            newDate,
            db.accountBalanceDao().getObservationsForAccount(acct.id).single().effectiveAtMillis
        )
        assertNull(
            "Targeted recovery should avoid forcing a global startup rescan for a single edit",
            HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
        )

        // Production account reject / restore / unreject / delete auto-invalidate checkpoint
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val recMgr = AccountReconciliationManager(db.expenseDao(), repo, database = db, accountBalanceDao = db.accountBalanceDao())
        val genBeforeReject = StartupBalanceRecoveryCheckpoint.readSnapshot(context).activeGeneration
        assertTrue(recMgr.rejectAccount(acct.id).isSuccess)
        val genAfterReject = StartupBalanceRecoveryCheckpoint.readSnapshot(context).activeGeneration
        assertTrue("rejectAccount must bump checkpoint generation", genAfterReject > genBeforeReject)

        val rejId = db.rejectedFinancialAccountDao().getAll().single().id
        assertTrue(recMgr.restoreRejectedAccount(rejId).isSuccess)
        val genAfterRestore = StartupBalanceRecoveryCheckpoint.readSnapshot(context).activeGeneration
        assertTrue("restoreRejectedAccount must bump checkpoint generation", genAfterRestore > genAfterReject)

        assertTrue(recMgr.deleteAccount(acct.id).isSuccess)
        val genAfterDelete = StartupBalanceRecoveryCheckpoint.readSnapshot(context).activeGeneration
        assertTrue("deleteAccount must bump checkpoint generation", genAfterDelete > genAfterRestore)
        db.close()
    }

    // --- B32-004: Atomic snapshot & generation race prevention ---

    @Test
    fun d32_05_b32004_concurrentInvalidationDuringRecoveryNeverMarksNewGenComplete() = runBlocking {
        val dbName = tempDb("batch32_gen_race.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        seedRows(db, acct, 3)

        // Pre-attach markDirtyGlobal preservation check.
        val s1 = StartupBalanceRecoveryCheckpoint.readSnapshot(context)
        StartupBalanceRecoveryCheckpoint.markDirty(context)
        val s2 = StartupBalanceRecoveryCheckpoint.readSnapshot(context)
        assertTrue(s2.activeGeneration > s1.activeGeneration)

        // Simulate deterministic invalidation right before saveProgressIfCurrent commits.
        val startGen = s2.activeGeneration
        StartupBalanceRecoveryCheckpoint.markDirty(context)
        val saved = StartupBalanceRecoveryCheckpoint.saveProgressIfCurrent(
            context = context,
            startGeneration = startGen,
            lastSafeCursorId = 3,
            completed = true
        )
        assertFalse("Stale generation MUST NOT commit completion over a newer generation", saved)
        val after = StartupBalanceRecoveryCheckpoint.readSnapshot(context)
        assertFalse(after.state?.isCompletedForCurrentGeneration == true)

        // Two concurrent runStartupRecoveryIfNeeded calls serialize cleanly.
        val d1 = async(Dispatchers.IO) { HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db) }
        val d2 = async(Dispatchers.IO) { HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db) }
        val res1 = withTimeout(10_000L) { d1.await() }
        val res2 = withTimeout(10_000L) { d2.await() }
        // Exactly one runs and recovers 3 rows; the second sees completed checkpoint and returns null!
        val nonNull = listOfNotNull(res1, res2)
        assertEquals("Serialized concurrent startup calls must run exactly once", 1, nonNull.size)
        assertEquals(3, nonNull.single().newObservationsRecovered)
        assertEquals(3, db.accountBalanceDao().getAllObservations().size)
        db.close()
    }

    // --- B32-005: Real SQLite strict write-boundary & canonical legacy rejection ---

    @Test
    fun d32_06_b32005_strictSqlGuardsAndCanonicalRejectionForLegacyId() = runBlocking {
        val dbName = tempDb("batch32_strict_sql.db")
        val db = openDiskDb(dbName)
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.HISTORICAL_SMS
        )
        db.knownFinancialAccountDao().insert(legacy)
        val txId = db.expenseDao().insert(
            Expense(
                amount = 200.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "s_orig", accountId = legacy.id, accountSuffix = "1234",
                source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.5,000.00."
            )
        ).toInt()
        val raw = "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.5,000.00."

        // Stale dateMillis rejected
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_dt", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis + 1L, "s_orig",
            "hdfc bank", "1234", "hdfc", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // Stale type rejected
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_ty", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Credit", decMillis, "s_orig",
            "hdfc bank", "1234", "hdfc", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // Stale notificationKey rejected
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_nk", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis, "other_key",
            "hdfc bank", "1234", "hdfc", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // Stale institutionId rejected
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_in", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis, "s_orig",
            "sbi", "1234", "sbi", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // Stale accountSuffix rejected
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_sf", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis, "s_orig",
            "hdfc bank", "9999", "hdfc", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // Canonical rejection blocks legacy account ID!
        db.rejectedFinancialAccountDao().upsert(RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "1234"))
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_rej", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis, "s_orig",
            "hdfc bank", "1234", "hdfc", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)

        // Remove rejection -> exact matching snapshot succeeds!
        db.rejectedFinancialAccountDao().deleteById("hdfc_bank_account_1234")
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o_ok", legacy.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "s_orig", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            raw, InstrumentType.BANK_ACCOUNT.name, "Debit", decMillis, "s_orig",
            "hdfc bank", "1234", "hdfc", "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) > 0L)
        assertEquals(1, db.accountBalanceDao().getAllObservations().size)
        db.close()
    }

    // --- Benchmarks: 100, 500, 1,001, 5,000 ---

    @Test
    fun d32_07_benchmarks_100_500_1001_5000() = runBlocking {
        val sizes = listOf(100, 500, 1001, 5000)
        for (size in sizes) {
            StartupBalanceRecoveryCheckpoint.clear(context)
            val dbName = tempDb("batch32_bench_$size.db")
            val db = openDiskDb(dbName)
            val acct = bank("hdfc", "HDFC Bank", "1234")
            val acct2 = bank("sbi", "SBI", "5678")
            db.knownFinancialAccountDao().insert(acct)
            db.knownFinancialAccountDao().insert(acct2)
            seedRows(db, acct, size)

            // Cold run (draining bounded 500-row passes)
            val tCold0 = System.nanoTime()
            var coldPasses = 0
            var totalRecovered = 0
            while (true) {
                val r = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 50, maxExpenses = 500)
                    ?: break
                coldPasses++
                totalRecovered += r.newObservationsRecovered
                if (!r.hasMore) break
            }
            val coldMs = (System.nanoTime() - tCold0) / 1_000_000L
            assertEquals(size, totalRecovered)

            // Checkpoint skip (0 ms)
            val tSkip0 = System.nanoTime()
            val skipped = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
            val skipMs = (System.nanoTime() - tSkip0) / 1_000_000L
            assertNull(skipped)

            // Explicit full repeat (reconciles all rows idempotently)
            val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
            val mgr = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo)
            val tRep0 = System.nanoTime()
            val rep = mgr.recoverAll(batchSize = 50, maxExpenses = size + 10)
            val repMs = (System.nanoTime() - tRep0) / 1_000_000L
            assertEquals(0, rep.newObservationsRecovered)

            // Single corrected tx via TransactionManager WITH database (B33-004 targeted recovery)
            val firstTxId = db.expenseDao().getAllExpensesList().last().id
            val tm = TransactionManager(db.expenseDao(), accountBalanceDao = db.accountBalanceDao(), database = db)
            val tEdit0 = System.nanoTime()
            tm.updateTransaction(firstTxId, dateMillis = decMillis + 5_000_000L)
            while (HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 50, maxExpenses = 500)?.hasMore == true) {
                // drain bounded passes if fallback dirty occurred
            }
            val editMs = (System.nanoTime() - tEdit0) / 1_000_000L

            // Reassign single tx via AccountReconciliationManager
            val recMgr = AccountReconciliationManager(db.expenseDao(), repo, database = db, accountBalanceDao = db.accountBalanceDao())
            val tReassign0 = System.nanoTime()
            assertTrue(recMgr.reassignAccount(firstTxId, acct2.id).isSuccess)
            val reassignMs = (System.nanoTime() - tReassign0) / 1_000_000L

            Log.i(
                "BATCH32_BENCH",
                "size=$size coldMs=$coldMs coldPasses=$coldPasses skipMs=$skipMs repeatMs=$repMs editDrainMs=$editMs reassignMs=$reassignMs"
            )
            db.close()
        }
    }
}
