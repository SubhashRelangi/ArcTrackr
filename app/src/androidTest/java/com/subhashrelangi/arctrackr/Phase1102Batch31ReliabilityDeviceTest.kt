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
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint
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

/**
 * Phase 1.10.2 Batch 3.1 — Real Room v14 instrumentation tests covering:
 * - BR-001: Resumable startup recovery cursor across 0, 1, 49, 50, 51, 499, 500, 501, 999, 1000, 1001 rows + reopen
 * - BR-002: Atomic SQLite INSERT OR IGNORE ... SELECT ... WHERE EXISTS ownership checks
 * - BR-003: Generation-based checkpoint invalidation on identical-count mutations & race safety
 * - BR-004: Mandatory invalidation failure rolls back reassignment atomically in SQLite
 * - BR-005 / Benchmarks: 100, 500, 1,001, 5,000 rows comparing cold, repeat, continuation, and checkpoint skip
 * - BR-006: Ambiguous balance evidence withheld on real Room DB
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch31ReliabilityDeviceTest {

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
                notificationKey = "p_${count}_$idx",
                accountId = acct.id,
                accountSuffix = acct.accountSuffix,
                source = "SMS_HISTORY",
                rawText = "${acct.institutionName} A/c XX${acct.accountSuffix} debited Rs.100. Avl Bal Rs.${1000 + idx}.00."
            )
        }
        rows.chunked(250).forEach { db.expenseDao().insertAll(it) }
    }

    @Test
    fun d31_01_br001_exactFourPassContinuationFor1001ExpensesAcrossReopen() = runBlocking {
        val dbName = tempDb("batch31_1001_cursor.db")
        val db1 = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db1.knownFinancialAccountDao().insert(acct)
        seedRows(db1, acct, 1001)

        // Pass 1: IDs 1..500
        val p1 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db1, batchSize = 50, maxExpenses = 500)!!
        assertEquals(500, p1.expensesExamined)
        assertEquals(500, p1.newObservationsRecovered)
        assertTrue(p1.hasMore)
        db1.close()

        // Pass 2 after DB reopen: IDs 501..1000
        val db2 = openDiskDb(dbName)
        val p2 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db2, batchSize = 50, maxExpenses = 500)!!
        assertEquals(500, p2.expensesExamined)
        assertEquals(500, p2.newObservationsRecovered)
        assertTrue(p2.hasMore)
        db2.close()

        // Pass 3 after DB reopen: ID 1001
        val db3 = openDiskDb(dbName)
        val p3 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db3, batchSize = 50, maxExpenses = 500)!!
        assertEquals(1, p3.expensesExamined)
        assertEquals(1, p3.newObservationsRecovered)
        assertFalse(p3.hasMore)
        assertEquals(1001, db3.accountBalanceDao().getAllObservations().size)

        // Pass 4: unchanged -> zero work
        val p4 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db3, batchSize = 50, maxExpenses = 500)
        assertNull("Fourth pass must skip completely via completed generation", p4)
        db3.close()
    }

    @Test
    fun d31_02_br001_boundaryCounts0_1_49_50_51_499_500_501() = runBlocking {
        for (count in listOf(0, 1, 49, 50, 51, 499, 500, 501)) {
            StartupBalanceRecoveryCheckpoint.clear(context)
            val dbName = tempDb("batch31_bnd_$count.db")
            val db = openDiskDb(dbName)
            val acct = bank("sbi", "SBI", "2222")
            db.knownFinancialAccountDao().insert(acct)
            if (count > 0) seedRows(db, acct, count)

            var totalExamined = 0
            var totalRecovered = 0
            var passes = 0
            while (true) {
                val r = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 50, maxExpenses = 500)
                    ?: break
                passes++
                totalExamined += r.expensesExamined
                totalRecovered += r.newObservationsRecovered
                assertTrue("Exceeded pass bound for count=$count", passes <= 3)
            }
            assertEquals("count=$count examined", count, totalExamined)
            assertEquals("count=$count recovered", count, totalRecovered)
            assertEquals("count=$count persisted", count, db.accountBalanceDao().getAllObservations().size)
            db.close()
        }
    }

    @Test
    fun d31_03_br001_nonContiguousIdsAndMixedIneligibleRowsCompleteCleanly() = runBlocking {
        val dbName = tempDb("batch31_sparse.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "3333")
        db.knownFinancialAccountDao().insert(acct)
        val ids = listOf(10, 250, 999, 1500, 2001)
        for (id in ids) {
            db.expenseDao().insert(
                Expense(id = id, amount = 100.0, merchant = "S$id", type = "Debit", dateMillis = decMillis + id, notificationKey = "sp_$id", accountId = acct.id, accountSuffix = "3333", source = "SMS_HISTORY", rawText = "HDFC A/c XX3333 debited Rs.100. Avl Bal Rs.${1000 + id}.00.")
            )
        }
        // Ineligible rows (pending, unlinked, blank rawText)
        db.expenseDao().insert(Expense(id = 5, amount = 50.0, merchant = "P", type = "Debit", isPending = true, dateMillis = decMillis, notificationKey = "p5", accountId = acct.id, accountSuffix = "3333", source = "SMS_HISTORY", rawText = "HDFC A/c XX3333 debited Rs.50. Avl Bal Rs.500."))
        db.expenseDao().insert(Expense(id = 1200, amount = 50.0, merchant = "U", type = "Debit", dateMillis = decMillis, notificationKey = "u1200", accountId = null, accountSuffix = "3333", source = "SMS_HISTORY", rawText = "HDFC A/c XX3333 debited Rs.50. Avl Bal Rs.500."))
        db.expenseDao().insert(Expense(id = 1800, amount = 50.0, merchant = "B", type = "Debit", dateMillis = decMillis, notificationKey = "b1800", accountId = acct.id, accountSuffix = "3333", source = "SMS_HISTORY", rawText = ""))

        val p1 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 2, maxExpenses = 3)!!
        assertEquals(3, p1.expensesExamined)
        assertTrue(p1.hasMore)
        val p2 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 2, maxExpenses = 3)!!
        assertEquals(2, p2.expensesExamined)
        assertFalse(p2.hasMore)
        assertEquals(5, db.accountBalanceDao().getAllObservations().size)
        db.close()
    }

    @Test
    fun d31_04_br002_sqliteConditionalInsertRejectsReassignedDeletedEditedAndRejectedStates() = runBlocking {
        val dbName = tempDb("batch31_atomic_cond.db")
        val db = openDiskDb(dbName)
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val sbi = bank("sbi", "SBI", "5678")
        db.knownFinancialAccountDao().insert(hdfc)
        db.knownFinancialAccountDao().insert(sbi)
        val txId = db.expenseDao().insert(
            Expense(amount = 200.0, merchant = "Shop", type = "Debit", dateMillis = decMillis, notificationKey = "cond1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.5,000.00.")
        ).toInt()

        // 1. Wrong expectedRawText -> no row inserted (Room INSERT OR IGNORE returns <= 0L / -1L)
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o1", hdfc.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "cond1", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            "DIFFERENT TEXT", InstrumentType.BANK_ACCOUNT.name,
            "Debit", decMillis, "cond1", hdfc.institutionId, hdfc.accountSuffix, hdfc.institutionId,
            "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // 2. Wrong accountId (sbi instead of hdfc) -> no row inserted
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o2", sbi.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "cond1", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.5,000.00.", InstrumentType.BANK_ACCOUNT.name,
            "Debit", decMillis, "cond1", sbi.institutionId, sbi.accountSuffix, sbi.institutionId,
            "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // 3. Wrong instrumentType -> no row inserted
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o3", hdfc.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "cond1", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.5,000.00.", InstrumentType.CARD.name,
            "Debit", decMillis, "cond1", hdfc.institutionId, hdfc.accountSuffix, hdfc.institutionId,
            "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        // 4. Matching state -> 1 row inserted
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o4", hdfc.id, 500_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "cond1", txId,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.5,000.00.", InstrumentType.BANK_ACCOUNT.name,
            "Debit", decMillis, "cond1", hdfc.institutionId, hdfc.accountSuffix, hdfc.institutionId,
            "1234", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) > 0L)
        // 5. Rejected account -> no row inserted
        db.rejectedFinancialAccountDao().upsert(com.subhashrelangi.arctrackr.data.RejectedFinancialAccount.fromAccount(sbi))
        val tx2 = db.expenseDao().insert(
            Expense(amount = 200.0, merchant = "Shop2", type = "Debit", dateMillis = decMillis, notificationKey = "cond2", accountId = sbi.id, accountSuffix = "5678", source = "SMS_HISTORY", rawText = "SBI A/c XX5678 debited Rs.200. Avl Bal Rs.2,000.00.")
        ).toInt()
        assertTrue(db.accountBalanceDao().insertObservationIfEligible(
            "o5", sbi.id, 200_000L, BalanceObservationType.AVAILABLE_BALANCE.name,
            BalanceReliabilityState.VERIFIED.name, "SMS_HISTORY", "cond2", tx2,
            decMillis, decMillis, "EXPLICIT_DATE_TIME", "NONE", null, null,
            "SBI A/c XX5678 debited Rs.200. Avl Bal Rs.2,000.00.", InstrumentType.BANK_ACCOUNT.name,
            "Debit", decMillis, "cond2", sbi.institutionId, sbi.accountSuffix, sbi.institutionId,
            "5678", "UNKNOWN_LEGACY", "SMS_HISTORY"
        ) <= 0L)
        assertEquals(1, db.accountBalanceDao().getAllObservations().size)
        db.close()
    }

    @Test
    fun d31_05_br003_generationInvalidationDetectsIdenticalCountEditAndRaceSafety() = runBlocking {
        val dbName = tempDb("batch31_gen_invalidation.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val txId = db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "E1", type = "Debit", dateMillis = decMillis, notificationKey = "gi1", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100.")
        ).toInt()

        val p1 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)!!
        assertEquals(0, p1.newObservationsRecovered)
        assertNull(HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db))

        // Identical row count, identical maxId — rawText corrected to now include balance!
        val cur = db.expenseDao().getExpenseById(txId)!!
        db.expenseDao().update(cur.copy(rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.7,777.00."))
        StartupBalanceRecoveryCheckpoint.markDirty(context)

        val p2 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)!!
        assertEquals(1, p2.newObservationsRecovered)
        assertEquals(777_700L, db.accountBalanceDao().getAllObservations().single().amountMinor)

        // Race-safety check: concurrent markDirty during active pass prevents completion overwrite!
        val genStart = StartupBalanceRecoveryCheckpoint.currentGeneration(context)
        val genBumped = StartupBalanceRecoveryCheckpoint.markDirty(context)
        assertFalse(
            "Finishing pass with stale startGen must NOT overwrite newer generation",
            StartupBalanceRecoveryCheckpoint.saveProgressIfCurrent(context, genStart, 999, completed = true)
        )
        assertEquals(genBumped, StartupBalanceRecoveryCheckpoint.currentGeneration(context))
        assertFalse(StartupBalanceRecoveryCheckpoint.read(context)!!.isCompletedForCurrentGeneration)
        db.close()
    }

    @Test
    fun d31_06_br006_ambiguousBalanceWithheldInRealRoomDatabase() = runBlocking {
        val dbName = tempDb("batch31_amb_room.db")
        val db = openDiskDb(dbName)
        val acct = bank("sbi", "SBI", "4444")
        db.knownFinancialAccountDao().insert(acct)
        db.expenseDao().insert(
            Expense(amount = 500.0, merchant = "Ambig", type = "Debit", dateMillis = decMillis, notificationKey = "amb_r1", accountId = acct.id, accountSuffix = "4444", source = "SMS_HISTORY", rawText = "SBI A/c XX4444 debited Rs.500. Available balance Rs.5,000. Available balance Rs.8,000.")
        )
        val r = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)!!
        assertEquals(1, r.ambiguousBalance)
        assertEquals(0, r.newObservationsRecovered)
        assertTrue(db.accountBalanceDao().getAllObservations().isEmpty())
        db.close()
    }

    @Test
    fun d31_07_br005_benchmarksCompareColdRepeatAndCheckpointSkip() = runBlocking {
        for (size in listOf(100, 500, 1001, 5000)) {
            StartupBalanceRecoveryCheckpoint.clear(context)
            val dbName = tempDb("batch31_bench_$size.db")
            val db = openDiskDb(dbName)
            val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
            val acct = bank("hdfc", "HDFC Bank", "1234")
            repo.upsert(acct)
            val batch = List(size) { idx ->
                Expense(
                    amount = 100.0, merchant = "B$idx", type = "Debit", dateMillis = decMillis + idx * 1000L,
                    notificationKey = "b31_${size}_$idx", accountId = acct.id, accountSuffix = "1234",
                    source = "SMS_HISTORY",
                    rawText = if (idx % 3 == 0) "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.${10000 + idx}.00." else "HDFC A/c XX1234 debited Rs.100."
                )
            }
            batch.chunked(250).forEach { db.expenseDao().insertAll(it) }
            val mgr = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo)
            val r1 = mgr.recoverAll(batchSize = 100, maxExpenses = size + 10)
            val r2 = mgr.recoverAll(batchSize = 100, maxExpenses = size + 10)

            // Startup checkpoint skip timing (only once complete for <=500 or full manual save)
            StartupBalanceRecoveryCheckpoint.saveProgressIfCurrent(context, StartupBalanceRecoveryCheckpoint.currentGeneration(context), size, completed = true)
            val t0 = System.nanoTime()
            val skipped = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
            val skipMs = (System.nanoTime() - t0) / 1_000_000L
            assertNull(skipped)

            Log.i("Batch31Bench", "size=$size cold_ms=${r1.durationMs} recovered=${r1.newObservationsRecovered} repeat_ms=${r2.durationMs} skipped=${r2.existingObservationsSkipped} ckpt_skip_ms=$skipMs")
            assertEquals(size, r1.expensesExamined)
            assertEquals((size + 2) / 3, r1.newObservationsRecovered)
            assertEquals(0, r2.newObservationsRecovered)
            db.close()
        }
    }

    @Test
    fun d31_08_br001_boundaryCounts999And1000CompleteInExactTwoPasses() = runBlocking {
        for (count in listOf(999, 1000)) {
            StartupBalanceRecoveryCheckpoint.clear(context)
            val dbName = tempDb("batch31_bnd2_$count.db")
            val db = openDiskDb(dbName)
            val acct = bank("hdfc", "HDFC Bank", "7777")
            db.knownFinancialAccountDao().insert(acct)
            seedRows(db, acct, count)

            val p1 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 50, maxExpenses = 500)!!
            assertEquals(500, p1.expensesExamined)
            assertTrue(p1.hasMore)
            val p2 = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 50, maxExpenses = 500)!!
            assertEquals(count - 500, p2.expensesExamined)
            assertFalse(p2.hasMore)
            assertNull(HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db, batchSize = 50, maxExpenses = 500))
            assertEquals(count, db.accountBalanceDao().getAllObservations().size)
            db.close()
        }
    }

    @Test
    fun d31_09_br004_sqliteReassignRollsBackWhenMandatoryInvalidationFails() = runBlocking {
        val dbName = tempDb("batch31_reassign_rb.db")
        val db = openDiskDb(dbName)
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val sbi = bank("sbi", "SBI", "5678")
        db.knownFinancialAccountDao().insert(hdfc)
        db.knownFinancialAccountDao().insert(sbi)
        val txId = db.expenseDao().insert(
            Expense(amount = 300.0, merchant = "Rb", type = "Debit", dateMillis = decMillis, notificationKey = "rb1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.300. Avl Bal Rs.6,000.00.")
        ).toInt()
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()

        val failingBalDao = object : com.subhashrelangi.arctrackr.data.AccountBalanceDao by db.accountBalanceDao() {
            override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int {
                throw RuntimeException("Injected invalidation error")
            }
        }
        val recon = AccountReconciliationManager(db.expenseDao(), repo, db, failingBalDao)
        val res = recon.reassignAccount(txId, sbi.id)
        assertTrue(res.isFailure)
        assertEquals(hdfc.id, db.expenseDao().getExpenseById(txId)!!.accountId)
        assertEquals(1, db.accountBalanceDao().getObservationsForAccount(hdfc.id).size)
        db.close()
    }

    @Test
    fun d31_10_br001_transientInsertFailureRetriesOnNextStartupPassWithoutSkipping() = runBlocking {
        val dbName = tempDb("batch31_retry_fail.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "8888")
        db.knownFinancialAccountDao().insert(acct)
        val id1 = db.expenseDao().insert(Expense(amount = 100.0, merchant = "R1", type = "Debit", dateMillis = decMillis, notificationKey = "rt1", accountId = acct.id, accountSuffix = "8888", source = "SMS_HISTORY", rawText = "HDFC A/c XX8888 debited Rs.100. Avl Bal Rs.1000.")).toInt()
        val id2 = db.expenseDao().insert(Expense(amount = 100.0, merchant = "R2", type = "Debit", dateMillis = decMillis + 1, notificationKey = "rt2", accountId = acct.id, accountSuffix = "8888", source = "SMS_HISTORY", rawText = "HDFC A/c XX8888 debited Rs.100. Avl Bal Rs.2000.")).toInt()

        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val transientDao = object : com.subhashrelangi.arctrackr.data.AccountBalanceDao by db.accountBalanceDao() {
            override suspend fun insertObservationIfEligible(
                id: String, accountId: String, amountMinor: Long, balanceType: String,
                reliability: String, source: String, sourceKey: String?, transactionId: Int,
                effectiveAtMillis: Long, observedAtMillis: Long, timestampPrecision: String,
                reconciliationState: String, discrepancyMinor: Long?, note: String?,
                expectedRawText: String, expectedInstrumentType: String,
                expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
                expectedInstitutionId: String?, expectedAccountSuffix: String,
                expectedCanonicalInstitutionId: String?, expectedExpenseAccountSuffix: String?,
                expectedTimestampPrecision: String?, expectedSource: String?
            ): Long {
                if (transactionId == id2) throw RuntimeException("Transient disk error")
                return db.accountBalanceDao().insertObservationIfEligible(
                    id, accountId, amountMinor, balanceType, reliability, source, sourceKey,
                    transactionId, effectiveAtMillis, observedAtMillis, timestampPrecision,
                    reconciliationState, discrepancyMinor, note, expectedRawText, expectedInstrumentType,
                    expectedType, expectedDateMillis, expectedNotificationKey,
                    expectedInstitutionId, expectedAccountSuffix, expectedCanonicalInstitutionId,
                    expectedExpenseAccountSuffix, expectedTimestampPrecision, expectedSource
                )
            }
        }
        val first = HistoricalBalanceRecoveryManager(db.expenseDao(), transientDao, repo).recoverAll()
        assertEquals(1, first.databaseFailure)
        assertEquals(id1, first.lastSafeCursorId)

        // Retry with healthy DAO starting after lastSafeCursorId recovers id2 cleanly!
        val second = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll(startAfterId = first.lastSafeCursorId)
        assertEquals(0, second.databaseFailure)
        assertEquals(1, second.newObservationsRecovered)
        assertEquals(2, db.accountBalanceDao().getAllObservations().size)
        db.close()
    }

    @Test
    fun d31_11_br003_backupImportInvalidatesCheckpointGeneration() = runBlocking {
        val dbName = tempDb("batch31_backup_inval.db")
        val db = openDiskDb(dbName)
        StartupBalanceRecoveryCheckpoint.attachContext(context)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "Bk", type = "Debit", dateMillis = decMillis, notificationKey = "bk1", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.3,000.00.")
        )
        assertNotNull(HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db))
        val genBefore = StartupBalanceRecoveryCheckpoint.currentGeneration(context)
        assertNull(HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db))

        val bm = com.subhashrelangi.arctrackr.backup.BackupManager(
            database = db,
            expenseDao = db.expenseDao(),
            categoryDao = db.transactionCategoryDao(),
            accountDao = db.knownFinancialAccountDao(),
            ruleDao = db.userCategoryRuleDao(),
            aliasDao = db.merchantAliasDao(),
            budgetDao = db.budgetDao()
        )
        val payload = com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload(
            metadata = com.subhashrelangi.arctrackr.backup.BackupMetadata(
                formatVersion = com.subhashrelangi.arctrackr.backup.CURRENT_BACKUP_FORMAT_VERSION,
                databaseSchemaVersion = 14
            )
        )
        assertTrue(bm.performImport(payload, com.subhashrelangi.arctrackr.backup.ImportMode.MERGE).isSuccess)
        assertTrue(
            "Backup merge must bump recovery dirtyGeneration",
            StartupBalanceRecoveryCheckpoint.currentGeneration(context) > genBefore
        )
        db.close()
    }

    @Test
    fun d31_12_br005_batchObservationQueryRespectsTransactionIdsOnly() = runBlocking {
        val dbName = tempDb("batch31_batch_obs.db")
        val db = openDiskDb(dbName)
        val acct = bank("hdfc", "HDFC Bank", "1234")
        db.knownFinancialAccountDao().insert(acct)
        val id1 = db.expenseDao().insert(Expense(amount = 100.0, merchant = "A", type = "Debit", dateMillis = decMillis, notificationKey = "bo1", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.1000.")).toInt()
        val id2 = db.expenseDao().insert(Expense(amount = 100.0, merchant = "B", type = "Debit", dateMillis = decMillis + 1, notificationKey = "bo2", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.2000.")).toInt()
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()

        val onlyId1 = db.accountBalanceDao().getObservationsForTransactions(listOf(id1))
        assertEquals(1, onlyId1.size)
        assertEquals(id1, onlyId1.single().transactionId)
        assertNotNull(db.expenseDao().getExpenseById(id2))
        db.close()
    }
}
