package com.subhashrelangi.arctrackr

import android.content.Context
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
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase 1.10.3 Batch 1.1 — Genuine RED reproduction tests targeting unmodified HEAD `c7ba541`
 * on real isolated Room v14 databases (emulator-only).
 */
@RunWith(AndroidJUnit4::class)
class Phase1103Batch11RedEvidenceDeviceTest {

    private lateinit var context: Context
    private val cleanupDbs = mutableListOf<String>()
    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @After
    fun tearDown() {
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
    fun red11_01_f103003_identityCorrectionMustPreserveBothManualObservations() = runBlocking {
        val dbName = tempDb("red11_f103003.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)

        val src = KnownFinancialAccount.create("apgb", "APGBank", "4040", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        repo.upsert(src)
        db.accountBalanceDao().upsertMetadata(AccountMetadata(src.id, displayName = "Main Savings"))

        val tx1 = db.expenseDao().insert(
            Expense(amount = 200.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "r11_t1", accountId = src.id, accountSuffix = "4040", source = "SMS_HISTORY")
        ).toInt()
        db.expenseDao().saveEvidence(
            TransactionEvidence(tx1, "SMS_HISTORY", "r11_t1", "AD-APGB", decMillis, decMillis, "CONTENT",
                "SUCCESS", "INR", "UPI", "REF1", null, null, null, null, "APGB", null, 1)
        )
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_open_1", accountId = src.id, amountMinor = 1_500_000L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "m_open", transactionId = null,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME", note = "Opening"
            )
        )
        db.accountBalanceDao().insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_corr_1", accountId = src.id, amountMinor = 1_480_000L,
                balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "m_corr", transactionId = tx1,
                effectiveAtMillis = decMillis + 1000L, observedAtMillis = decMillis + 1000L,
                timestampPrecision = "EXPLICIT_DATE_TIME", note = "Correction"
            )
        )

        val corrPreview = service.previewIdentityCorrection(
            sourceAccountId = src.id,
            newInstitutionId = "apgb",
            newInstitutionName = "APGBank",
            newInstrumentType = InstrumentType.BANK_ACCOUNT,
            newAccountSuffix = "5050"
        ).getOrThrow()
        val res = service.correctAccountIdentity(
            sourceAccountId = src.id,
            newInstitutionId = "apgb",
            newInstitutionName = "APGBank",
            newInstrumentType = InstrumentType.BANK_ACCOUNT,
            newAccountSuffix = "5050",
            confirmManualDataImpact = true,
            expectedPreview = corrPreview
        )
        assertTrue(res.isSuccess)
        val correctedId = res.getOrThrow().id
        db.close()

        val reopened = openDiskDb(dbName)
        val obs = reopened.accountBalanceDao().getObservationsForAccount(correctedId)
        assertEquals(
            "CRITICAL F103-003: BOTH manual observations MUST survive identity correction (actual=${obs.size})",
            2,
            obs.size
        )
        assertNotNull(obs.find { it.id == "manual_open_1" })
        assertNotNull(obs.find { it.id == "manual_corr_1" })
        reopened.close()
    }

    @Test
    fun red11_02_f103004_mixedBulkSelectionMustNotMutateBlockedTransactions() = runBlocking {
        val dbName = tempDb("red11_f103004.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)
        val a1 = KnownFinancialAccount.create("sbi", "SBI", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val a2 = KnownFinancialAccount.create("ippb", "IPPB", "2222", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        repo.upsert(a1)
        repo.upsert(a2)
        val txOk = db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "OK", type = "Debit", dateMillis = decMillis,
                notificationKey = "b11_ok", accountId = a1.id, accountSuffix = "1111", source = "SMS_HISTORY")
        ).toInt()
        val txAlready = db.expenseDao().insert(
            Expense(amount = 100.0, merchant = "Already", type = "Debit", dateMillis = decMillis + 1,
                notificationKey = "b11_al", accountId = a2.id, accountSuffix = "2222", source = "SMS_HISTORY")
        ).toInt()
        val preview = service.previewBulkReassignment(listOf(txOk, txAlready, 999999), a2.id).getOrThrow()
        assertEquals(1, preview.eligibleCount)
        assertEquals(2, preview.blockedCount)

        val res = service.bulkReassignTransactions(listOf(txOk, txAlready, 999999), a2.id, preview)
        assertTrue("F103-004: Default bulk reassignment with blocked IDs must fail instead of silently mutating", res.isFailure)
        assertEquals(a1.id, db.expenseDao().getExpenseById(txOk)!!.accountId)
        db.close()
    }

    @Test
    fun red11_03_f103005_sameCountManualBalanceEditMustInvalidateRejectionPreview() = runBlocking {
        val dbName = tempDb("red11_f103005.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "9020", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        repo.upsert(acct)
        val orig = AccountBalanceObservation(
            id = "m_same_cnt", accountId = acct.id, amountMinor = 100_000L,
            balanceType = BalanceObservationType.MANUAL_OPENING.name,
            reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
            sourceKey = "msc", transactionId = null,
            effectiveAtMillis = decMillis, observedAtMillis = decMillis,
            timestampPrecision = "EXPLICIT_DATE_TIME"
        )
        db.accountBalanceDao().insertObservationIgnore(orig)

        val preview = service.previewRejectionImpact(acct.id).getOrThrow()
        // Same ID, same count, modified amount!
        db.accountBalanceDao().updateObservation(orig.copy(amountMinor = 999_900L))

        val res = service.rejectAccountWithPreview(acct.id, preview, confirmManualDataRemoval = true)
        assertTrue("F103-005: Same-count manual balance modification MUST trigger STALE_PREVIEW", res.isFailure)
        assertNotNull(repo.getById(acct.id))
        db.close()
    }

    @Test
    fun red11_04_f103006_legacyCanonicalCollisionMustBeBlockedNotMerged() = runBlocking {
        val dbName = tempDb("red11_f103006.db")
        val db = openDiskDb(dbName)
        val (service, repo) = buildService(db)
        val src = KnownFinancialAccount.create("apgb", "APGBank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
        val legacyHdfc = KnownFinancialAccount(
            id = "hdfc_bank_bank_account_1234",
            institutionId = "hdfc bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        repo.upsert(src)
        db.knownFinancialAccountDao().insert(legacyHdfc)
        db.accountBalanceDao().upsertMetadata(AccountMetadata(legacyHdfc.id, displayName = "DO NOT OVERWRITE"))

        val preview = service.previewIdentityCorrection(src.id, "hdfc", "HDFC Bank", InstrumentType.BANK_ACCOUNT, "1234").getOrThrow()
        assertTrue("F103-006: Legacy canonical equivalent MUST block identity correction preview", preview.isBlocked)
        assertNotNull(repo.getById(src.id))
        assertEquals("DO NOT OVERWRITE", db.accountBalanceDao().getMetadata(legacyHdfc.id)?.displayName)
        db.close()
    }
}
