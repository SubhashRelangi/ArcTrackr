package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.engine.account.AccountManagementErrorCode
import com.subhashrelangi.arctrackr.engine.account.AccountManagementException
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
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
 * Phase 1.10.3 Batch 1.1 — Comprehensive real Room v14 integrity, rollback,
 * stale-preview, canonical collision, and E2E synthetic scenario suite.
 */
@RunWith(AndroidJUnit4::class)
class Phase1103Batch11IntegrityDeviceTest {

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

    private fun bank(id: String, name: String, suffix: String, source: AccountSource = AccountSource.HISTORICAL_SMS) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    // --- F103-003: Manual Balance Migration & Rollback ---

    @Test
    fun d11_01_f103003_manualBalanceMigrationCountMismatchRollsBackAtomically() = runBlocking {
        val dbName = tempDb("b11_mig_rb.db")
        val db = openDiskDb(dbName)
        val src = bank("apgb", "APGBank", "4040")
        db.knownFinancialAccountDao().insert(src)
        db.accountBalanceDao().upsertMetadata(AccountMetadata(src.id, displayName = "Keep Meta"))
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "m_rb_1", accountId = src.id, amountMinor = 1_234_500L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "m_rb_1", transactionId = null,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME", note = "Keep Note"
            )
        )
        val badBalDao = object : AccountBalanceDao by db.accountBalanceDao() {
            override suspend fun reassignManualObservations(fromAccountId: String, toAccountId: String): Int = 0
        }
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val recon = AccountReconciliationManager(db.expenseDao(), repo, database = db, accountBalanceDao = badBalDao)
        val service = AccountOwnershipService(db.expenseDao(), repo, recon, badBalDao, db)

        val corrPreview = service.previewIdentityCorrection(src.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "5050").getOrThrow()
        val res = service.correctAccountIdentity(
            src.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "5050",
            confirmManualDataImpact = true,
            expectedPreview = corrPreview
        )
        assertTrue(res.isFailure)
        db.close()

        val reopened = openDiskDb(dbName)
        assertNotNull("Source account must survive rolled-back correction", reopened.knownFinancialAccountDao().getById(src.id))
        assertNull(reopened.knownFinancialAccountDao().getById("apgb_bank_account_5050"))
        assertEquals(1, reopened.accountBalanceDao().getObservationsForAccount(src.id).size)
        assertEquals("Keep Meta", reopened.accountBalanceDao().getMetadata(src.id)?.displayName)
        reopened.close()
    }

    @Test
    fun d11_02_f103003_sourceDeleteFailureRollsBackIdentityCorrection() = runBlocking {
        val dbName = tempDb("b11_del_rb.db")
        val db = openDiskDb(dbName)
        val src = bank("apgb", "APGBank", "4040")
        db.knownFinancialAccountDao().insert(src)
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "m_del_1", accountId = src.id, amountMinor = 500_000L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "md1", transactionId = null,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        val failDeleteDao = object : KnownFinancialAccountDao by db.knownFinancialAccountDao() {
            override fun deleteById(id: String): Int = 0
        }
        val repo = KnownFinancialAccountRepository(failDeleteDao, db.rejectedFinancialAccountDao())
        val recon = AccountReconciliationManager(db.expenseDao(), repo, database = db, accountBalanceDao = db.accountBalanceDao())
        val service = AccountOwnershipService(db.expenseDao(), repo, recon, db.accountBalanceDao(), db)

        val corrPreview = service.previewIdentityCorrection(src.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "6060").getOrThrow()
        val res = service.correctAccountIdentity(
            src.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "6060",
            confirmManualDataImpact = true,
            expectedPreview = corrPreview
        )
        assertTrue(res.isFailure)
        db.close()

        val reopened = openDiskDb(dbName)
        assertNotNull(reopened.knownFinancialAccountDao().getById(src.id))
        assertNull(reopened.knownFinancialAccountDao().getById("apgb_bank_account_6060"))
        assertEquals("m_del_1", reopened.accountBalanceDao().getObservationsForAccount(src.id).single().id)
        reopened.close()
    }

    // --- F103-004: Bulk Reassignment Eligibility, Zero-Eligible & Row-Count Rollback ---

    @Test
    fun d11_03_f103004_eligibleOnlyAndZeroEligibleAndRowMismatchRollback() = runBlocking {
        val dbName = tempDb("b11_bulk.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)
        val a1 = bank("sbi", "SBI", "1111", AccountSource.HISTORICAL_SMS)
        val a2 = bank("ippb", "IPPB", "2222", AccountSource.HISTORICAL_SMS)
        repo.upsert(a1)
        repo.upsert(a2)
        val txOk = db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "OK", type = "Debit", dateMillis = decMillis,
                notificationKey = "k_ok", accountId = a1.id, accountSuffix = "1111", source = "SMS_HISTORY")
        ).toInt()
        val txConflict = db.expenseDao().insert(
            Expense(amount = 200.0, merchant = "Conf", type = "Debit", dateMillis = decMillis + 1000L,
                notificationKey = "k_cf", accountId = a1.id, accountSuffix = "1111", source = "SMS_HISTORY",
                rawText = "SBI A/c XX1111 debited Rs.200. Avl Bal Rs.5,000.00.")
        ).toInt()
        val txAlready = db.expenseDao().insert(
            Expense(amount = 50.0, merchant = "Al", type = "Debit", dateMillis = decMillis + 2000L,
                notificationKey = "k_al", accountId = a2.id, accountSuffix = "2222", source = "SMS_HISTORY")
        ).toInt()

        // Zero eligible selection must NOT upgrade a2 to USER_CONFIRMED!
        val zeroPrev = service.previewBulkReassignment(listOf(txAlready), a2.id, eligibleOnly = true).getOrThrow()
        val zeroRes = service.bulkReassignTransactions(listOf(txAlready), a2.id, expectedPreview = zeroPrev, eligibleOnly = true)
        assertEquals(0, zeroRes.getOrThrow())
        assertEquals(AccountSource.HISTORICAL_SMS, repo.getById(a2.id)!!.source)

        // Default all-or-nothing rejects mixed (txOk + txConflict + txAlready)
        val prevMixed = service.previewBulkReassignment(listOf(txOk, txConflict, txAlready), a2.id, eligibleOnly = false).getOrThrow()
        assertEquals(listOf(txOk), prevMixed.eligibleExpenseIds)
        assertTrue(txConflict in prevMixed.conflictingExpenseIds)
        assertTrue(service.bulkReassignTransactions(listOf(txOk, txConflict, txAlready), a2.id, prevMixed, eligibleOnly = false).isFailure)
        assertEquals(a1.id, db.expenseDao().getExpenseById(txOk)!!.accountId)

        // UI-SAFE-001: Switching eligibleOnly from false -> true without a fresh preview MUST fail with STALE_PREVIEW!
        val policyMismatch = service.bulkReassignTransactions(listOf(txOk, txConflict, txAlready), a2.id, prevMixed, eligibleOnly = true)
        assertTrue(policyMismatch.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (policyMismatch.exceptionOrNull() as AccountManagementException).code)

        // Explicit refreshed preview with eligibleOnly = true moves ONLY txOk and leaves txConflict untouched!
        val prevEligibleOnly = service.previewBulkReassignment(listOf(txOk, txConflict, txAlready), a2.id, eligibleOnly = true).getOrThrow()
        val okPartial = service.bulkReassignTransactions(listOf(txOk, txConflict, txAlready), a2.id, prevEligibleOnly, eligibleOnly = true)
        assertEquals(1, okPartial.getOrThrow())
        assertEquals(a2.id, db.expenseDao().getExpenseById(txOk)!!.accountId)
        assertEquals(a1.id, db.expenseDao().getExpenseById(txConflict)!!.accountId)

        // Row count mismatch rolls back completely!
        val badExpDao = object : ExpenseDao by db.expenseDao() {
            override suspend fun bulkUpdateAccountId(expenseIds: List<Int>, accountId: String?): Int = 0
        }
        val badRecon = AccountReconciliationManager(badExpDao, repo, database = db, accountBalanceDao = db.accountBalanceDao())
        val badSvc = AccountOwnershipService(badExpDao, repo, badRecon, db.accountBalanceDao(), db)
        val txExtra = db.expenseDao().insert(
            Expense(amount = 75.0, merchant = "Ex", type = "Debit", dateMillis = decMillis + 3000L,
                notificationKey = "k_ex", accountId = a1.id, accountSuffix = "1111", source = "SMS_HISTORY")
        ).toInt()
        val extraPrev = badSvc.previewBulkReassignment(listOf(txExtra), a2.id).getOrThrow()
        assertTrue(badSvc.bulkReassignTransactions(listOf(txExtra), a2.id, expectedPreview = extraPrev).isFailure)
        assertEquals(a1.id, db.expenseDao().getExpenseById(txExtra)!!.accountId)
        db.close()
    }

    // --- F103-005: Exact Atomic Preview Validation ---

    @Test
    fun d11_04_f103005_stalePreviewsRejectedForMetadataRenameAndTxChange() = runBlocking {
        val dbName = tempDb("b11_stale.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)
        val a1 = bank("hdfc", "HDFC Bank", "9020")
        val a2 = bank("ippb", "IPPB", "3333")
        repo.upsert(a1)
        repo.upsert(a2)
        db.accountBalanceDao().upsertMetadata(AccountMetadata(a1.id, displayName = "Old Name"))
        val tx1 = db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "M", type = "Debit", dateMillis = decMillis,
                notificationKey = "st_1", accountId = a1.id, accountSuffix = "9020", source = "SMS_HISTORY")
        ).toInt()

        // Rename metadata invalidates rejection preview!
        val rejPrev = service.previewRejectionImpact(a1.id).getOrThrow()
        assertTrue(service.renameAccount(a1.id, "New Name").isSuccess)
        val rejRes = service.rejectAccountWithPreview(a1.id, rejPrev, confirmManualDataRemoval = true)
        assertTrue(rejRes.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (rejRes.exceptionOrNull() as AccountManagementException).code)

        // Pending status flip invalidates bulk reassignment preview!
        val bulkPrev = service.previewBulkReassignment(listOf(tx1), a2.id).getOrThrow()
        db.expenseDao().update(db.expenseDao().getExpenseById(tx1)!!.copy(isPending = true))
        val bulkRes = service.bulkReassignTransactions(listOf(tx1), a2.id, bulkPrev)
        assertTrue(bulkRes.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (bulkRes.exceptionOrNull() as AccountManagementException).code)

        // Competing legacy account added invalidates identity correction preview!
        val corrPrev = service.previewIdentityCorrection(a1.id, "axis", "Axis Bank", InstrumentType.BANK_ACCOUNT, "8888").getOrThrow()
        assertFalse(corrPrev.isBlocked)
        db.knownFinancialAccountDao().insert(
            KnownFinancialAccount("axis_bank_bank_account_8888", "axis bank", "Axis Bank", "8888", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        )
        val corrRes = service.correctAccountIdentity(a1.id, "axis", "Axis Bank", InstrumentType.BANK_ACCOUNT, "8888", expectedPreview = corrPrev)
        assertTrue(corrRes.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (corrRes.exceptionOrNull() as AccountManagementException).code)
        assertNotNull(repo.getById(a1.id))
        assertNotNull(repo.getById("axis_bank_bank_account_8888"))
        db.close()
    }

    // --- Realistic End-to-End Synthetic Scenario ---

    @Test
    fun d11_05_endToEndSyntheticScenarioWithManualBalancesAndReopen() = runBlocking {
        val dbName = tempDb("b11_e2e.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)

        val apgb = bank("apgb", "APGBank", "9020")
        val ippb = bank("ippb", "IPPB", "3333")
        val sbi = bank("sbi", "SBI", "7777")
        val hdfcWrong = bank("hdfc", "HDFC Bank", "9020")
        val phonepeWrong = KnownFinancialAccount.create("phonepe", "PhonePe", "", InstrumentType.WALLET, IdentityConfidence.LOW, AccountSource.LIVE_NOTIFICATION)
        listOf(apgb, ippb, sbi, hdfcWrong, phonepeWrong).forEach { repo.upsert(it) }

        val pool = listOf(apgb.id, ippb.id, hdfcWrong.id, phonepeWrong.id)
        for (i in 1..21) {
            val acctId = pool[(i - 1) % pool.size]
            val expId = db.expenseDao().insert(
                Expense(amount = 100.0 + i * 5.0, merchant = "S$i", type = "Debit",
                    dateMillis = decMillis + i * 1000L, notificationKey = "e2e_$i",
                    accountId = acctId, accountSuffix = if (acctId == phonepeWrong.id) null else "9020",
                    source = "SMS_HISTORY")
            ).toInt()
            db.expenseDao().saveEvidence(
                TransactionEvidence(expId, "SMS_HISTORY", "e2e_$i", "AD-SYN", decMillis, decMillis + i * 1000L,
                    "CONTENT", "SUCCESS", "INR", "UPI", "R$i", null, null, null, null, null, null, 1)
            )
            if (i == 1) {
                db.expenseDao().saveEvidence(
                    TransactionEvidence(expId, "NOTIFICATION", "e2e_n_1", "com.syn", decMillis, decMillis + 1000L,
                        "CONTENT", "SUCCESS", "INR", "UPI", "R1", null, null, null, null, null, null, 1)
                )
            }
        }
        // Manual opening + correction + metadata on APGBank
        db.accountBalanceDao().upsertMetadata(AccountMetadata(apgb.id, displayName = "APG Savings"))
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation("e2e_mo", apgb.id, 5_000_000L, BalanceObservationType.MANUAL_OPENING.name,
                BalanceReliabilityState.MANUAL.name, "MANUAL", "emo", null, decMillis, decMillis, "EXPLICIT_DATE_TIME", note = "Init")
        )
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation("e2e_mc", apgb.id, 4_950_000L, BalanceObservationType.MANUAL_CORRECTION.name,
                BalanceReliabilityState.MANUAL.name, "MANUAL", "emc", null, decMillis + 500L, decMillis + 500L, "EXPLICIT_DATE_TIME", note = "Adj")
        )
        val totalBefore = FinancialSummaryEngine.summarize(db.expenseDao().getAllExpensesList()).netSpendingPaise

        // Confirm genuine accounts & rename SBI
        assertTrue(service.confirmAccountOwnership(apgb.id).isSuccess)
        assertTrue(service.confirmAccountOwnership(ippb.id).isSuccess)
        assertTrue(service.confirmAccountOwnership(sbi.id).isSuccess)
        assertTrue(service.renameAccount(sbi.id, "Primary Account").isSuccess)

        // Correct APGBank identity -> verify both manuals & metadata survive!
        val corrPrev = service.previewIdentityCorrection(apgb.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "9191").getOrThrow()
        val corrected = service.correctAccountIdentity(apgb.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "9191", confirmManualDataImpact = true, expectedPreview = corrPrev).getOrThrow()
        val migratedManuals = db.accountBalanceDao().getObservationsForAccount(corrected.id)
        assertEquals(2, migratedManuals.size)
        assertEquals("APG Savings", db.accountBalanceDao().getMetadata(corrected.id)?.displayName)

        // Stale rejection check on HDFC 9020
        val hdfcPrev = service.previewRejectionImpact(hdfcWrong.id).getOrThrow()
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation("h_m_new", hdfcWrong.id, 100_000L, BalanceObservationType.MANUAL_CORRECTION.name,
                BalanceReliabilityState.MANUAL.name, "MANUAL", "hmn", null, decMillis, decMillis, "EXPLICIT_DATE_TIME")
        )
        assertTrue(service.rejectAccountWithPreview(hdfcWrong.id, hdfcPrev, confirmManualDataRemoval = false).isFailure)
        val freshHdfcPrev = service.previewRejectionImpact(hdfcWrong.id).getOrThrow()
        assertTrue(service.rejectAccountWithPreview(hdfcWrong.id, freshHdfcPrev, confirmManualDataRemoval = true).isSuccess)

        // Reject PhonePe wallet
        val ppPrev = service.previewRejectionImpact(phonepeWrong.id).getOrThrow()
        assertTrue(service.rejectAccountWithPreview(phonepeWrong.id, ppPrev).isSuccess)

        assertEquals(totalBefore, FinancialSummaryEngine.summarize(db.expenseDao().getAllExpensesList()).netSpendingPaise)
        assertEquals(21, db.expenseDao().getCount())
        db.close()

        // Reopen & rescan historical SMS referencing rejected HDFC 9020
        val reopened = openDiskDb(dbName)
        val (_, reopenRepo) = buildService(reopened)
        assertEquals(3, reopenRepo.getCount())
        assertEquals(2, reopenRepo.getRejectedCount())
        assertEquals(2, reopened.accountBalanceDao().getObservationsForAccount(corrected.id).size)
        val sync = HistoricalSmsAccountRegistrySynchronizer(reopenRepo, reopened.expenseDao())
        val mgr = HistoricalSmsImportManager(
            InMemorySmsReader(records = listOf(SmsRecord(1L, "AD-HDFCBK", "Rs.500 debited from HDFC A/c XX9020 Ref 999888777666", decMillis + 50_000L))),
            reopened.expenseDao(), TransactionPersistenceManager, sync
        )
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        mgr.importTransactions(scan)
        assertEquals(3, reopenRepo.getCount())
        assertTrue(reopenRepo.isRejected(hdfcWrong.id))
        reopened.close()
    }
}
