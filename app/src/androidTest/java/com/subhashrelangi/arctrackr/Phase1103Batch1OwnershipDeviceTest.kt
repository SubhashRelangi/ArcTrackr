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
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.engine.account.AccountManagementErrorCode
import com.subhashrelangi.arctrackr.engine.account.AccountManagementException
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import kotlinx.coroutines.flow.first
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
 * Phase 1.10.3 Batch 1 — Real Room v14 instrumentation tests covering:
 * - F103-001: Whitespace-only rawText SQLite cleanup (spaces, tabs, newlines, empty)
 * - Realistic synthetic scenario (5 instruments, 3 owned banks, 2 wrongly inferred incl. shared suffix
 *   & payment-app wallet, 21 expenses, 22 evidence rows, 1 zero-tx owned bank, manual + derived obs)
 * - Rejection suppression across reopen + repeated historical SMS scan
 * - Observable Flow contracts for Batch 2 UI
 * - Summary & conflict detection benchmarks at 100, 1,000, 5,000, and 10,000 transactions
 */
@RunWith(AndroidJUnit4::class)
class Phase1103Batch1OwnershipDeviceTest {

    private lateinit var context: Context
    private val cleanupDbs = mutableListOf<String>()
    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        TransactionPersistenceManager.reset()
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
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
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13,
                AppDatabase.MIGRATION_13_14
            )
            .build()

    private fun buildService(db: AppDatabase): Pair<AccountOwnershipService, KnownFinancialAccountRepository> {
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val recon = AccountReconciliationManager(db.expenseDao(), repo, database = db, accountBalanceDao = db.accountBalanceDao())
        return AccountOwnershipService(db.expenseDao(), repo, recon, db.accountBalanceDao(), db) to repo
    }

    @Test
    fun d103_01_f103001_sqliteWhitespaceCleanupRemovesObsoleteAndKeepsManual() = runBlocking {
        val dbName = tempDb("b103_ws.db")
        val db = openDiskDb(dbName)
        val sbi = KnownFinancialAccount.create("sbi", "SBI", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        db.knownFinancialAccountDao().insert(sbi)
        val blanks = listOf("", "   ", "\t\t", "\n\r", " \t\n ")
        val ids = blanks.mapIndexed { idx, _ ->
            db.expenseDao().insert(
                Expense(amount = 100.0, merchant = "WS$idx", type = "Debit", dateMillis = decMillis + idx,
                    notificationKey = "dws_$idx", accountId = sbi.id, accountSuffix = "1111",
                    source = "SMS_HISTORY", rawText = "SBI A/c XX1111 debited Rs.100. Avl Bal Rs.${3000 + idx}.00.")
            ).toInt()
        }
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_keep_d", accountId = sbi.id, amountMinor = 700_000L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "mkd", transactionId = ids[0],
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        val (_, repo) = buildService(db)
        val mgr = HistoricalBalanceRecoveryManager(db.expenseDao(), db.accountBalanceDao(), repo)
        assertEquals(blanks.size, mgr.recoverAll().newObservationsRecovered)

        blanks.forEachIndexed { idx, ws ->
            db.expenseDao().update(db.expenseDao().getExpenseById(ids[idx])!!.copy(rawText = ws))
        }
        mgr.recoverAll()
        val surviving = db.accountBalanceDao().getObservationsForAccount(sbi.id)
        assertEquals(1, surviving.size)
        assertEquals("manual_keep_d", surviving.single().id)
        db.close()
    }

    @Test
    fun d103_02_realisticSyntheticScenario_confirm3_reject2_reopen_rescan() = runBlocking {
        val dbName = tempDb("b103_realistic.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)

        // 5 synthetic instruments: 3 owned (APGBank, IPPB, SBI), 2 wrongly inferred (HDFC sharing 9020, PhonePe wallet)
        val apgb = KnownFinancialAccount.create("apgb", "APGBank", "9020", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        val ippb = KnownFinancialAccount.create("ippb", "IPPB", "3333", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        val sbi = KnownFinancialAccount.create("sbi", "SBI", "7777", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        val hdfcWrong = KnownFinancialAccount.create("hdfc", "HDFC Bank", "9020", InstrumentType.BANK_ACCOUNT, IdentityConfidence.MEDIUM, AccountSource.HISTORICAL_SMS)
        val phonepeWrong = KnownFinancialAccount.create("phonepe", "PhonePe", "", InstrumentType.WALLET, IdentityConfidence.LOW, AccountSource.LIVE_NOTIFICATION)
        listOf(apgb, ippb, sbi, hdfcWrong, phonepeWrong).forEach { repo.upsert(it) }

        // 21 expenses (sbi intentionally has 0 linked transactions!), 22 evidence rows
        val activePool = listOf(apgb.id, ippb.id, hdfcWrong.id, phonepeWrong.id)
        for (i in 1..21) {
            val acctId = activePool[(i - 1) % activePool.size]
            val sfx = when (acctId) { ippb.id -> "3333"; phonepeWrong.id -> null; else -> "9020" }
            val expId = db.expenseDao().insert(
                Expense(
                    amount = 100.0 + i * 10.0, merchant = "Synth$i", type = if (i % 6 == 0) "Credit" else "Debit",
                    dateMillis = decMillis + i * 1000L, notificationKey = "r_sms_$i",
                    accountId = acctId, accountSuffix = sfx, categoryId = "food_dining",
                    categorySource = "USER_ASSIGNED", note = "User note $i", source = "SMS_HISTORY"
                )
            ).toInt()
            db.expenseDao().saveEvidence(
                TransactionEvidence(
                    expenseId = expId, sourceType = "SMS_HISTORY", sourceKey = "r_sms_$i",
                    provider = "AD-SYN", receivedAt = decMillis, transactionAt = decMillis + i * 1000L,
                    timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
                    referenceId = "REF$i", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                    bank = null, cardSuffix = null, parserVersion = 1
                )
            )
            if (i == 1) {
                // 22nd evidence row
                db.expenseDao().saveEvidence(
                    TransactionEvidence(
                        expenseId = expId, sourceType = "NOTIFICATION", sourceKey = "r_notif_1",
                        provider = "com.syn.upi", receivedAt = decMillis, transactionAt = decMillis + 1000L,
                        timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
                        referenceId = "REF1", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                        bank = null, cardSuffix = null, parserVersion = 1
                    )
                )
            }
        }
        // Manual opening balance on APGBank
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "apgb_manual", accountId = apgb.id, amountMinor = 2_500_000L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "apgb_m", transactionId = null,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )

        val totalNetBefore = FinancialSummaryEngine.summarize(db.expenseDao().getAllExpensesList()).netSpendingPaise

        // Confirm 3 owned accounts & rename SBI
        assertTrue(service.confirmAccountOwnership(apgb.id).isSuccess)
        assertTrue(service.confirmAccountOwnership(ippb.id).isSuccess)
        assertTrue(service.confirmAccountOwnership(sbi.id).isSuccess)
        assertTrue(service.renameAccount(sbi.id, "Primary Account").isSuccess)

        // Reject 2 wrongly inferred instruments via previews
        val hdfcPrev = service.previewRejectionImpact(hdfcWrong.id).getOrThrow()
        assertTrue(service.rejectAccountWithPreview(hdfcWrong.id, expectedPreview = hdfcPrev).isSuccess)
        val ppPrev = service.previewRejectionImpact(phonepeWrong.id).getOrThrow()
        assertTrue(service.rejectAccountWithPreview(phonepeWrong.id, expectedPreview = ppPrev).isSuccess)

        // Verify observable Flows
        val summaries = service.observeAccountSummaries().first()
        assertEquals(3, summaries.size)
        assertTrue(summaries.all { it.ownershipState == AccountOwnershipState.USER_CONFIRMED })
        val sbiSum = summaries.single { it.account.id == sbi.id }
        assertEquals("Primary Account", sbiSum.displayName)
        assertEquals(0, sbiSum.linkedTransactionCount)
        assertFalse("Zero-tx SBI account must NOT fabricate zero balance", sbiSum.isBalanceKnown)
        // Manual opening Rs.25,000.00 at decMillis minus APGBank debits (i=1,5,9,13,17,21 = 110+150+190+230+270+310 = Rs.1,260.00)
        assertEquals(2_374_000L, summaries.single { it.account.id == apgb.id }.latestBalancePaise)

        // Overall accounting totals unchanged!
        assertEquals(totalNetBefore, FinancialSummaryEngine.summarize(db.expenseDao().getAllExpensesList()).netSpendingPaise)
        // All 21 expenses and 22 evidence rows preserved!
        val allExps = db.expenseDao().getAllExpensesList()
        assertEquals(21, allExps.size)
        assertEquals(22, db.expenseDao().evidenceByExpense(allExps.map { it.id }).values.sumOf { it.size })
        db.close()

        // Reopen & rescan historical SMS referencing rejected HDFC 9020 -> must NOT recreate!
        val reopened = openDiskDb(dbName)
        val (_, reopenRepo) = buildService(reopened)
        assertEquals(3, reopenRepo.getCount())
        assertEquals(2, reopenRepo.getRejectedCount())
        val sync = HistoricalSmsAccountRegistrySynchronizer(reopenRepo, reopened.expenseDao())
        val sms = SmsRecord(999L, "AD-HDFCBK", "Rs.500.00 debited from HDFC A/c XX9020 Ref 123456789012", decMillis + 90_000L)
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sms)), reopened.expenseDao(), TransactionPersistenceManager, sync)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        mgr.importTransactions(scan)

        assertEquals("Rejected HDFC 9020 must NEVER reappear", 3, reopenRepo.getCount())
        assertTrue(reopenRepo.isRejected(hdfcWrong.id))
        assertNull(reopenRepo.getById(hdfcWrong.id))
        reopened.close()
    }

    @Test
    fun d103_03_benchmarks_summaryAndConflicts_100_1000_5000_10000() = runBlocking {
        for (size in listOf(100, 1000, 5000, 10000)) {
            val dbName = tempDb("b103_bench_$size.db")
            val db = openDiskDb(dbName)
            val (service, repo) = buildService(db)
            val a1 = KnownFinancialAccount.create("sbi", "SBI", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            val a2 = KnownFinancialAccount.create("ippb", "IPPB", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
            repo.upsert(a1)
            repo.upsert(a2)
            List(size) { idx ->
                Expense(
                    amount = 100.0 + (idx % 50), merchant = "M$idx", type = if (idx % 5 == 0) "Credit" else "Debit",
                    dateMillis = decMillis + idx * 1000L, notificationKey = "b103_${size}_$idx",
                    accountId = if (idx % 2 == 0) a1.id else a2.id, accountSuffix = "1111", source = "SMS_HISTORY"
                )
            }.chunked(500).forEach { db.expenseDao().insertAll(it) }

            val allExp = db.expenseDao().getAllExpensesList()
            val allAcct = repo.getAll()
            val allRej = repo.getAllRejected()
            val allObs = db.accountBalanceDao().getAllObservations()
            val meta = mapOf(a1.id to AccountMetadata(a1.id, displayName = "Primary"))

            val tSum0 = System.nanoTime()
            val summaries = AccountOwnershipService.buildAccountSummaries(allAcct, allRej, meta, allExp, allObs)
            val sumMs = (System.nanoTime() - tSum0) / 1_000_000L
            assertEquals(2, summaries.size)

            val tConf0 = System.nanoTime()
            val conflicts = AccountOwnershipService.detectConflicts(allAcct, allRej, allExp)
            val confMs = (System.nanoTime() - tConf0) / 1_000_000L
            assertTrue(conflicts.isNotEmpty())

            // Previews + single & bulk reassignment benchmark (20 genuinely eligible rows from a1 -> a2)
            val tRejPrev0 = System.nanoTime()
            assertTrue(service.previewRejectionImpact(a1.id).isSuccess)
            val rejPrevMs = (System.nanoTime() - tRejPrev0) / 1_000_000L

            val tCorrPrev0 = System.nanoTime()
            assertTrue(service.previewIdentityCorrection(a1.id, "sbi", "SBI", InstrumentType.BANK_ACCOUNT, "9999").isSuccess)
            val corrPrevMs = (System.nanoTime() - tCorrPrev0) / 1_000_000L

            val a1Ids = allExp.filter { it.accountId == a1.id }.map { it.id }
            val subset20 = a1Ids.take(20)
            val subset100 = a1Ids.drop(20).take(minOf(100, a1Ids.size - 20))

            val tBulkPrev0 = System.nanoTime()
            val prev20 = service.previewBulkReassignment(subset20, a2.id).getOrThrow()
            val bulkPrevMs = (System.nanoTime() - tBulkPrev0) / 1_000_000L

            val tBulk20 = System.nanoTime()
            assertTrue(service.bulkReassignTransactions(subset20, a2.id, expectedPreview = prev20).isSuccess)
            val bulk20Ms = (System.nanoTime() - tBulk20) / 1_000_000L

            val bulk100Ms = if (subset100.isNotEmpty()) {
                val prev100 = service.previewBulkReassignment(subset100, a2.id).getOrThrow()
                val t0 = System.nanoTime()
                assertTrue(service.bulkReassignTransactions(subset100, a2.id, expectedPreview = prev100).isSuccess)
                (System.nanoTime() - t0) / 1_000_000L
            } else 0L

            Log.i(
                "BATCH103_BENCH",
                "size=$size summaryMs=$sumMs conflictMs=$confMs rejPrevMs=$rejPrevMs corrPrevMs=$corrPrevMs bulkPrevMs=$bulkPrevMs bulk20ReassignMs=$bulk20Ms bulk100ReassignMs=$bulk100Ms"
            )
            db.close()
        }
    }
}
