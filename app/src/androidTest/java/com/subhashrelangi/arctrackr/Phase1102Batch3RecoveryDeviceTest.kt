package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReconciliationState
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine
import com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint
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
import java.util.concurrent.CountDownLatch

/**
 * Phase 1.10.2 Batch 3 — Real Room v14 instrumentation tests covering:
 * - Representative 21-tx / 22-evidence / 5-instrument database recovery (3x idempotent + reopen)
 * - Bounded cursor pagination & versioned startup checkpoint
 * - Manual reconciliation preservation & non-manual invalidation on reassign/unlink
 * - Legacy noncanonical account identity compatibility (RCS-011)
 * - Rejected account balance isolation across reopen
 * - Concurrency & deadlock freedom
 * - Synthetic recovery benchmarks (100, 1,000, 5,000 expenses)
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch3RecoveryDeviceTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var recon: AccountReconciliationManager
    private lateinit var recovery: HistoricalBalanceRecoveryManager
    private val cleanupDbs = mutableListOf<String>()
    private val octMillis = 1760000000000L
    private val novMillis = 1762700000000L
    private val decMillis = 1765500000000L
    private val janMillis = 1767300000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        StartupBalanceRecoveryCheckpoint.clear(context)
        database = AppDatabase.createInMemoryDatabase(context)
        accountRepo = KnownFinancialAccountRepository(
            database.knownFinancialAccountDao(),
            database.rejectedFinancialAccountDao()
        )
        recon = AccountReconciliationManager(database.expenseDao(), accountRepo, database)
        recovery = HistoricalBalanceRecoveryManager(database.expenseDao(), database.accountBalanceDao(), accountRepo)
    }

    @After
    fun tearDown() {
        StartupBalanceRecoveryCheckpoint.clear(context)
        database.close()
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

    private fun bank(id: String, name: String, suffix: String, source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    @Test
    fun d3_01_representativeMigratedDatabaseRecoveryIdempotentAcross3RunsAndReopen() = runBlocking {
        val dbName = tempDb("batch3_rep_recovery.db")
        val db1 = openDiskDb(dbName)
        val repo1 = KnownFinancialAccountRepository(db1.knownFinancialAccountDao(), db1.rejectedFinancialAccountDao())
        val rec1 = HistoricalBalanceRecoveryManager(db1.expenseDao(), db1.accountBalanceDao(), repo1)

        // 5 financial instruments: 3 legit banks + 1 inferred bank + 1 unconfirmed wallet
        val sbi = bank("sbi", "SBI", "1234")
        val ippb = bank("ippb", "IPPB", "5678")
        val apgb = bank("apgb", "APGBank", "4321")
        val inferredHdfc = bank("hdfc", "HDFC Bank", "1234", source = AccountSource.HISTORICAL_SMS)
        val wallet = KnownFinancialAccount.create("phonepe", "PhonePe Wallet", "", InstrumentType.WALLET, IdentityConfidence.MEDIUM, AccountSource.HISTORICAL_SMS)
        listOf(sbi, ippb, apgb, inferredHdfc, wallet).forEach { repo1.upsert(it) }

        val txDefs = listOf(
            // 6 recoverable bank tx across Oct/Nov/Dec
            Triple(sbi, octMillis, "SBI A/c XX1234 debited Rs.500.00. Avl Bal Rs.10,000.00."),
            Triple(sbi, novMillis, "SBI A/c XX1234 debited Rs.200.00. Avl Bal Rs.9,800.00."),
            Triple(sbi, decMillis, "SBI A/c XX1234 credited Rs.1,000.00. Avl Bal Rs.10,800.00."),
            Triple(ippb, octMillis + 1000, "IPPB A/c XX5678 credited Rs.250.00. Available balance INR 1,250.00."),
            Triple(ippb, decMillis + 1000, "IPPB A/c XX5678 debited Rs.100.00. Avl Bal Rs.1,150.00."),
            Triple(apgb, decMillis + 2000, "APGB A/c XX4321 debited Rs.100.00. Avl Bal Rs.2,500.00."),
            // 1 verified zero balance on apgb
            Triple(apgb, octMillis + 2000, "APGB A/c XX4321 debited Rs.50.00. Avl Bal Rs.0.00."),
            // 1 conflicting bank SMS linked mistakenly to SBI (must be blocked!)
            Triple(sbi, decMillis + 3000, "HDFC Bank A/c XX1234 debited Rs.400. Avl Bal Rs.99,999.00."),
            // 1 wallet SMS with non-bank balance (still valid if wallet)
            Triple(wallet, decMillis + 4000, "Rs.100 debited from PhonePe Wallet. Avl Bal Rs.400.00."),
            // 12 transactions without recoverable balances (invalid/missing/failed/non-bank)
            Triple(sbi, decMillis + 5000, "SBI A/c XX1234 debited Rs.150. Balance unavailable."),
            Triple(sbi, decMillis + 6000, "SBI A/c XX1234 payment Rs.300 failed. Avl Bal Rs.9,500."),
            Triple(ippb, decMillis + 7000, "IPPB A/c XX5678 debited Rs.75. UPI Lite balance Rs.200."),
            Triple(apgb, decMillis + 8000, "APGB A/c XX4321 debited Rs.100. Reward points balance 450."),
            Triple(inferredHdfc, decMillis + 9000, "HDFC A/c XX1234 debited Rs.500. No balance."),
            Triple(sbi, decMillis + 10000, "SBI A/c XX1234 debited Rs.120."),
            Triple(ippb, decMillis + 11000, "IPPB A/c XX5678 debited Rs.60."),
            Triple(apgb, decMillis + 12000, "APGB A/c XX4321 debited Rs.80."),
            Triple(sbi, decMillis + 13000, "SBI A/c XX1234 debited Rs.90."),
            Triple(ippb, decMillis + 14000, "IPPB A/c XX5678 debited Rs.110."),
            Triple(apgb, decMillis + 15000, "APGB A/c XX4321 debited Rs.130."),
            Triple(sbi, decMillis + 16000, "SBI A/c XX1234 debited Rs.140.")
        )
        assertEquals(21, txDefs.size)

        var firstExpId = 0
        txDefs.forEachIndexed { idx, (acct, ts, txt) ->
            val id = db1.expenseDao().insert(
                Expense(
                    amount = 100.0 + idx, merchant = "SynthM$idx",
                    type = if (txt.contains("credited")) "Credit" else "Debit",
                    dateMillis = ts, notificationKey = "sms_rep_$idx",
                    accountId = acct.id, accountSuffix = acct.accountSuffix,
                    source = "SMS_HISTORY", rawText = txt, timestampPrecision = "EXPLICIT_DATE_TIME"
                )
            ).toInt()
            if (idx == 0) firstExpId = id
            db1.expenseDao().saveEvidence(
                TransactionEvidence(
                    expenseId = id, sourceType = "SMS_HISTORY", sourceKey = "sms_rep_$idx",
                    provider = "SMS", receivedAt = ts, transactionAt = ts,
                    timestampSource = "SMS_BODY", status = "SUCCESS", currency = "INR",
                    paymentRail = "UPI", referenceId = null, utr = null, rrn = null,
                    upiTransactionId = null, upiId = null, bank = acct.institutionName,
                    cardSuffix = acct.accountSuffix.takeIf { it.isNotBlank() }, parserVersion = 2
                )
            )
        }
        // 22nd duplicate evidence row
        db1.expenseDao().saveEvidence(
            TransactionEvidence(
                expenseId = firstExpId, sourceType = "NOTIFICATION", sourceKey = "notif_dup_0",
                provider = "GPay", receivedAt = octMillis + 500, transactionAt = octMillis,
                timestampSource = "NOTIF", status = "SUCCESS", currency = "INR",
                paymentRail = "UPI", referenceId = null, utr = null, rrn = null,
                upiTransactionId = null, upiId = null, bank = "SBI",
                cardSuffix = "1234", parserVersion = 2
            )
        )
        assertEquals(0, db1.accountBalanceDao().getAllObservations().size)
        assertEquals(0, db1.accountBalanceDao().getAllMetadata().size)

        val r1 = rec1.recoverAll()
        val r2 = rec1.recoverAll()
        val r3 = rec1.recoverAll()
        assertEquals(21, r1.expensesExamined)
        assertEquals(8, r1.newObservationsRecovered) // 7 bank (incl. Rs 0.00) + 1 wallet
        assertEquals(1, r1.ownershipConflict)
        assertEquals(0, r2.newObservationsRecovered)
        assertEquals(0, r3.newObservationsRecovered)
        val countAfter3 = db1.accountBalanceDao().getAllObservations().size
        assertEquals(8, countAfter3)
        assertEquals(21, db1.expenseDao().getCount())
        assertEquals(5, repo1.getCount())
        db1.close()

        val db2 = openDiskDb(dbName)
        assertEquals(8, db2.accountBalanceDao().getAllObservations().size)
        val sbiBal = HybridAccountBalanceEngine.computeAccountBalance(
            sbi, db2.accountBalanceDao().getAllObservations(), db2.expenseDao().getAllExpensesList()
        )
        assertTrue(sbiBal.isKnown)
        assertEquals(decMillis, sbiBal.asOfMillis)
        assertNotNull(sbiBal.balancePaise)
        db2.close()
    }

    @Test
    fun d3_02_sqliteStartupCheckpointSkipsUnchangedAndDetectsNewWork() = runBlocking {
        val dbName = tempDb("batch3_checkpoint.db")
        val db = openDiskDb(dbName)
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val acct = bank("hdfc", "HDFC Bank", "1234")
        repo.upsert(acct)
        db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "C1", type = "Debit", dateMillis = decMillis, notificationKey = "cp1", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.5,000.00.")
        )

        val first = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
        assertNotNull(first)
        assertEquals(1, first!!.newObservationsRecovered)

        // Second run with unchanged state returns null (skipped via checkpoint!)
        val second = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
        assertNull("Unchanged startup recovery must skip via checkpoint", second)

        // Inserting a new expense + invalidating recovery generation triggers next bounded pass.
        db.expenseDao().insert(
            Expense(amount = 200.0, merchant = "C2", type = "Debit", dateMillis = decMillis + 1000, notificationKey = "cp2", accountId = acct.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.200. Avl Bal Rs.4,800.00.")
        )
        StartupBalanceRecoveryCheckpoint.markDirty(context)
        val third = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(context, db)
        assertNotNull(third)
        assertEquals(1, third!!.newObservationsRecovered)
        assertEquals(2, db.accountBalanceDao().getAllObservations().size)
        db.close()
    }

    @Test
    fun d3_03_sqliteReassignDeletesOnlyNonManualAndPreservesManualReconciliation() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val ippb = bank("ippb", "IPPB", "1234")
        accountRepo.upsert(hdfc)
        accountRepo.upsert(ippb)
        val txId = database.expenseDao().insert(
            Expense(amount = 300.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "sr1", accountId = hdfc.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.300. Avl Bal Rs.7,500.00.")
        ).toInt()
        recovery.recoverAll()
        database.accountBalanceDao().upsertObservation(
            AccountBalanceObservation(
                id = "manual_keep", accountId = hdfc.id, amountMinor = 800_000L,
                balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "USER_MANUAL",
                transactionId = txId, effectiveAtMillis = janMillis, observedAtMillis = janMillis,
                reconciliationState = BalanceReconciliationState.RECONCILED.name
            )
        )
        assertTrue(recon.reassignAccount(txId, ippb.id).isSuccess)
        val hObs = database.accountBalanceDao().getObservationsForAccount(hdfc.id)
        assertEquals(1, hObs.size)
        assertEquals("manual_keep", hObs.single().id)
        assertTrue(database.accountBalanceDao().getObservationsForAccount(ippb.id).isEmpty())
    }

    @Test
    fun d3_04_rcs011_sqliteLegacyAccountReusedPreservingExpensesObservationsAndMetadata() = runBlocking {
        val dbName = tempDb("batch3_legacy_room.db")
        val db1 = openDiskDb(dbName)
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234", institutionId = "hdfc_bank", institutionName = "HDFC Bank",
            accountSuffix = "1234", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.USER_CONFIRMED
        )
        db1.knownFinancialAccountDao().insert(legacy)
        db1.accountBalanceDao().upsertMetadata(AccountMetadata(accountId = legacy.id, displayName = "Primary Legacy HDFC"))
        db1.expenseDao().insert(
            Expense(amount = 400.0, merchant = "LegacyShop", type = "Debit", dateMillis = decMillis, notificationKey = "leg1", accountId = legacy.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "HDFC A/c XX1234 debited Rs.400. Avl Bal Rs.20,000.00.")
        )
        val rec1 = HistoricalBalanceRecoveryManager(db1.expenseDao(), db1.accountBalanceDao(), KnownFinancialAccountRepository(db1.knownFinancialAccountDao(), db1.rejectedFinancialAccountDao()))
        assertEquals(1, rec1.recoverAll().newObservationsRecovered)
        db1.close()

        val db2 = openDiskDb(dbName)
        val repo2 = KnownFinancialAccountRepository(db2.knownFinancialAccountDao(), db2.rejectedFinancialAccountDao())
        val saved = repo2.upsert(bank("hdfc", "HDFC Bank", "1234", source = AccountSource.HISTORICAL_SMS))
        assertEquals(legacy.id, saved.id)
        assertEquals(1, repo2.getCount())
        assertEquals(1, db2.expenseDao().getExpensesByAccountId(legacy.id).size)
        assertEquals(1, db2.accountBalanceDao().getObservationsForAccount(legacy.id).size)
        assertNotNull(db2.accountBalanceDao().getMetadata(legacy.id))
        db2.close()
    }

    @Test
    fun d3_05_concurrentRecoveryAndRejectionCompleteCleanlyWithoutDeadlock() = runBlocking {
        val dbName = tempDb("batch3_concurrency.db")
        val db = openDiskDb(dbName)
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val ippb = bank("ippb", "IPPB", "5678")
        repo.upsert(hdfc)
        repo.upsert(ippb)
        repeat(10) { idx ->
            db.expenseDao().insert(
                Expense(amount = 100.0, merchant = "C$idx", type = "Debit", dateMillis = decMillis + idx, notificationKey = "cc_$idx", accountId = if (idx % 2 == 0) hdfc.id else ippb.id, accountSuffix = if (idx % 2 == 0) "1234" else "5678", source = "SMS_HISTORY", rawText = if (idx % 2 == 0) "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.5000." else "IPPB A/c XX5678 debited Rs.100. Avl Bal Rs.2000.")
            )
        }
        val latch = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) {
            latch.await()
            HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()
        }
        val j2 = async(Dispatchers.IO) {
            latch.await()
            HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo).recoverAll()
        }
        val j3 = async(Dispatchers.IO) {
            latch.await()
            AccountReconciliationManager(db.expenseDao(), repo, db).rejectAccount(hdfc.id)
        }
        latch.countDown()
        listOf(j1, j2, j3).awaitAll()
        assertTrue(repo.isRejected(hdfc.id))
        assertTrue("No observation may remain for rejected HDFC account", db.accountBalanceDao().getObservationsForAccount(hdfc.id).isEmpty())
        db.close()
    }

    @Test
    fun d3_06_sqliteRejectedAccountExcludedFromRecoveryAfterReopen() = runBlocking {
        val dbName = tempDb("batch3_rej_reopen.db")
        val db1 = openDiskDb(dbName)
        val repo1 = KnownFinancialAccountRepository(db1.knownFinancialAccountDao(), db1.rejectedFinancialAccountDao())
        val hdfc = bank("hdfc", "HDFC Bank", "1234")
        val ippb = bank("ippb", "IPPB", "1234")
        repo1.upsert(hdfc)
        repo1.upsert(ippb)
        db1.expenseDao().insert(
            Expense(amount = 200.0, merchant = "Post", type = "Debit", dateMillis = decMillis, notificationKey = "ro_ip", accountId = ippb.id, accountSuffix = "1234", source = "SMS_HISTORY", rawText = "IPPB A/c XX1234 debited Rs.200. Avl Bal Rs.1,500.00.")
        )
        AccountReconciliationManager(db1.expenseDao(), repo1, db1).rejectAccount(hdfc.id)
        db1.close()

        val db2 = openDiskDb(dbName)
        val repo2 = KnownFinancialAccountRepository(db2.knownFinancialAccountDao(), db2.rejectedFinancialAccountDao())
        val r = HistoricalBalanceRecoveryManager(db2.expenseDao(), db2.accountBalanceDao(), repo2).recoverAll()
        assertEquals(1, r.newObservationsRecovered)
        assertTrue(db2.accountBalanceDao().getObservationsForAccount(hdfc.id).isEmpty())
        assertEquals(1, db2.accountBalanceDao().getObservationsForAccount(ippb.id).size)
        db2.close()
    }

    @Test
    fun d3_07_syntheticBenchmarks100_1000_5000Expenses() = runBlocking {
        for (size in listOf(100, 1000, 5000)) {
            val dbName = tempDb("batch3_bench_$size.db")
            val db = openDiskDb(dbName)
            val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
            val acct = bank("hdfc", "HDFC Bank", "1234")
            repo.upsert(acct)
            val batch = List(size) { idx ->
                Expense(
                    amount = 100.0,
                    merchant = "Bench$idx",
                    type = "Debit",
                    dateMillis = decMillis + idx * 1000L,
                    notificationKey = "bench_${size}_$idx",
                    accountId = acct.id,
                    accountSuffix = "1234",
                    source = "SMS_HISTORY",
                    rawText = if (idx % 3 == 0) "HDFC A/c XX1234 debited Rs.100. Avl Bal Rs.${10000 + idx}.00." else "HDFC A/c XX1234 debited Rs.100."
                )
            }
            db.expenseDao().insertAll(batch)
            val mgr = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo)
            val r1 = mgr.recoverAll(batchSize = 100, maxExpenses = size + 10)
            val r2 = mgr.recoverAll(batchSize = 100, maxExpenses = size + 10)
            Log.i("Batch3Bench", "size=$size run1_ms=${r1.durationMs} recovered=${r1.newObservationsRecovered} run2_ms=${r2.durationMs} skipped=${r2.existingObservationsSkipped}")
            assertEquals(size, r1.expensesExamined)
            assertEquals((size + 2) / 3, r1.newObservationsRecovered)
            assertEquals(0, r2.newObservationsRecovered)
            db.close()
        }
    }

    @Test
    fun d3_08_rcs011_dualLegacyAndCanonicalRowsPreservedWithoutBlindMerge() = runBlocking {
        val dbName = tempDb("batch3_dual_legacy.db")
        val db = openDiskDb(dbName)
        val legacy = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_9191", institutionId = "hdfc_bank", institutionName = "HDFC Bank",
            accountSuffix = "9191", instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH, source = AccountSource.USER_CONFIRMED
        )
        val canonical = bank("hdfc", "HDFC Bank", "9191", source = AccountSource.HISTORICAL_SMS)
        db.knownFinancialAccountDao().insert(legacy)
        db.knownFinancialAccountDao().insert(canonical)

        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        var threw = false
        try {
            repo.upsert(canonical.copy(id = "hdfc_temp_alias_9191"))
        } catch (_: com.subhashrelangi.arctrackr.data.AccountIdentityConflictException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(2, repo.getCount())
        assertNotNull(repo.getById(legacy.id))
        assertNotNull(repo.getById(canonical.id))
        db.close()
    }

    @Test
    fun d3_09_backfillRecoversObservationsOnlyAfterVerifiedLink() = runBlocking {
        val hdfc = bank("hdfc", "HDFC Bank", "2468")
        accountRepo.upsert(hdfc)
        database.expenseDao().insert(
            Expense(
                amount = 350.0, merchant = "Bakery", type = "Debit", dateMillis = decMillis,
                notificationKey = "bf_bal_1", accountId = null, accountSuffix = "2468",
                source = "SMS_HISTORY", note = "Bank: HDFC Bank",
                rawText = "HDFC Bank A/c XX2468 debited Rs.350.00. Avl Bal Rs.14,650.00."
            )
        )
        val backfiller = AccountReconciliationBackfiller(
            database.expenseDao(), accountRepo, KnownFinancialAccountMatcher(accountRepo), database.accountBalanceDao()
        )
        val res = backfiller.backfill()
        assertEquals(1, res.reconciledCount)
        val obs = database.accountBalanceDao().getObservationsForAccount(hdfc.id)
        assertEquals(1, obs.size)
        assertEquals(1_465_000L, obs.single().amountMinor)
    }

    @Test
    fun d3_10_startupCheckpointDoesNotAdvanceWhenHasMoreIsTrue() = runBlocking {
        val dbName = tempDb("batch3_ckpt_partial.db")
        val db = openDiskDb(dbName)
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val acct = bank("sbi", "SBI", "3579")
        repo.upsert(acct)
        repeat(4) { idx ->
            db.expenseDao().insert(
                Expense(
                    amount = 100.0, merchant = "P$idx", type = "Debit", dateMillis = decMillis + idx,
                    notificationKey = "part_$idx", accountId = acct.id, accountSuffix = "3579",
                    source = "SMS_HISTORY", rawText = "SBI A/c XX3579 debited Rs.100. Avl Bal Rs.${4000 + idx}.00."
                )
            )
        }
        val partial = HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(
            context = context, database = db, batchSize = 2, maxExpenses = 2
        )
        assertNotNull(partial)
        assertTrue(partial!!.hasMore)
        val state = StartupBalanceRecoveryCheckpoint.read(context)
        assertNotNull("Partial pass must persist resumable cursor state", state)
        assertFalse("Checkpoint must NOT mark completed after partial bounded pass", state!!.isCompletedForCurrentGeneration)
        assertEquals(partial.lastSafeCursorId, state.resumeCursorId())
        db.close()
    }

    @Test
    fun d3_11_sqliteDeduplicatesByAccountSourceKeyBalanceTypeAllowingMultipleTypesPerSms() = runBlocking {
        val card = KnownFinancialAccount.create("hdfc", "HDFC Bank", "9876", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(card)
        database.expenseDao().insert(
            Expense(
                amount = 500.0, merchant = "Mall", type = "Debit", dateMillis = decMillis,
                notificationKey = "card_multi_obs", accountId = card.id, accountSuffix = "9876",
                source = "SMS_HISTORY",
                rawText = "HDFC Credit Card XX9876 charged Rs.500. Total credit limit Rs.50,000. Available credit Rs.42,500."
            )
        )
        val r1 = recovery.recoverAll()
        val r2 = recovery.recoverAll()
        assertEquals(2, r1.newObservationsRecovered)
        assertEquals(0, r2.newObservationsRecovered)
        val types = database.accountBalanceDao().getObservationsForAccount(card.id).map { it.balanceType }.toSet()
        assertEquals(setOf(BalanceObservationType.CREDIT_LIMIT.name, BalanceObservationType.AVAILABLE_CREDIT.name), types)
    }
}
