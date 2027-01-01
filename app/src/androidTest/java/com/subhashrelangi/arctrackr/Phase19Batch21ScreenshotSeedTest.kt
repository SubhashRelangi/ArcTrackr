package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.OffsetDateTime

/**
 * Phase 1.9 Batch 2.1 — Production-Mode Screenshot Seeder (FIX 8).
 *
 * Explicitly invoked ONLY on the isolated Pixel_9 emulator (never part of combined regression suite).
 * Seeds real production `AppDatabase` with demoMode = false and onboardingCompleted = true so
 * screenshots capture genuine production UI code paths (zero Demo Mode!).
 */
@RunWith(AndroidJUnit4::class)
class Phase19Batch21ScreenshotSeedTest {

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    private fun prepareProductionPrefs(context: Context) {
        val repo = MonitoringSettingsRepository.getInstance(context)
        repo.setDemoMode(false)
        repo.setSetupInProgress(false)
        repo.setInitialOnboardingCompleted(true)
        assertFalse(repo.isDemoMode())
        assertTrue(repo.isInitialOnboardingCompleted())
    }

    private suspend fun resetDb(db: AppDatabase) {
        db.clearAllTables()
        db.transactionCategoryDao().insertAll(BuiltInCategories.ALL)
    }

    @Test
    fun seedPartialProductionState(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prepareProductionPrefs(context)
        val db = AppDatabase.getDatabase(context)
        resetDb(db)

        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val sbi = KnownFinancialAccount.create("sbi", "SBI Bank", "5678", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val icici = KnownFinancialAccount.create("icici", "ICICI Card", "9999", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val kotak = KnownFinancialAccount.create("kotak", "Kotak Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        listOf(hdfc, sbi, icici, kotak).forEach { db.knownFinancialAccountDao().insert(it) }

        db.accountBalanceDao().upsertMetadata(AccountMetadata(accountId = icici.id, creditLimitMinor = 10000000L, billingCycleDay = 15, paymentDueDay = 5))

        db.accountBalanceDao().upsertObservations(listOf(
            AccountBalanceObservation("obs_hdfc_1", hdfc.id, 5000000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ms("2026-12-20T10:00:00+05:30"), observedAtMillis = ms("2026-12-20T10:00:00+05:30"), timestampPrecision = "EXPLICIT_DATE_TIME"),
            AccountBalanceObservation("obs_sbi_1", sbi.id, 2500000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ms("2026-12-10T10:00:00+05:30"), observedAtMillis = ms("2026-12-10T10:00:00+05:30"), timestampPrecision = "EXPLICIT_DATE_TIME"),
            AccountBalanceObservation("obs_sbi_man", sbi.id, 2700000L, "MANUAL_CORRECTION", "MANUAL", "USER_MANUAL", effectiveAtMillis = ms("2026-12-21T10:00:00+05:30"), observedAtMillis = ms("2026-12-21T10:00:00+05:30"), timestampPrecision = "EXPLICIT_DATE_TIME"),
            AccountBalanceObservation("obs_icici_1", icici.id, 1250000L, "CARD_OUTSTANDING", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ms("2026-12-22T10:00:00+05:30"), observedAtMillis = ms("2026-12-22T10:00:00+05:30"), timestampPrecision = "EXPLICIT_DATE_TIME")
        ))

        val dao = db.expenseDao()
        // Dec 2026: Gross spend = 4,600 (Swiggy 850 + Amazon 2,500 + Metro 1,250), Linked refund = 500 -> Net spend = 4,100
        // Income = 85,000, Self-transfer = 5,000 pair (excluded from spend & income!)
        dao.insert(Expense(amount = 85000.0, merchant = "Acme Salary Payroll", dateMillis = ms("2026-12-01T09:00:00+05:30"), type = "Credit", source = "SMS_HISTORY", notificationKey = "prod_sal_1", accountId = hdfc.id, accountSuffix = "1234", categoryId = "salary_income", categorySource = "USER_ASSIGNED", timestampPrecision = "EXPLICIT_DATE_TIME"))
        dao.insert(Expense(amount = 850.0, merchant = "Swiggy Food Order", dateMillis = ms("2026-12-12T13:15:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "prod_swg_1", accountId = hdfc.id, accountSuffix = "1234", categoryId = "food_dining", categorySource = "RULE", timestampPrecision = "EXPLICIT_DATE_TIME"))
        val amzId = dao.insert(Expense(amount = 2500.0, merchant = "Amazon Retail", dateMillis = ms("2026-12-14T16:40:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "prod_amz_1", accountId = icici.id, accountSuffix = "9999", categoryId = "shopping", categorySource = "RULE", relationshipType = "PURCHASE", relationshipId = "rel_amz_1", timestampPrecision = "EXPLICIT_DATE_TIME")).toInt()
        dao.insert(Expense(amount = 500.0, merchant = "Amazon Refund", dateMillis = ms("2026-12-18T11:20:00+05:30"), type = "Credit", source = "SMS_HISTORY", notificationKey = "prod_amz_ref", accountId = icici.id, accountSuffix = "9999", categoryId = "shopping", categorySource = "USER_ASSIGNED", relationshipType = "REFUND_LINKED", relationshipId = "rel_amz_1", note = "Partial refund for tx #$amzId", timestampPrecision = "EXPLICIT_DATE_TIME"))
        dao.insert(Expense(amount = 1250.0, merchant = "City Metro Pass", dateMillis = ms("2026-12-15T08:30:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "prod_met_1", accountId = sbi.id, accountSuffix = "5678", categoryId = "transport", categorySource = "RULE", timestampPrecision = "EXPLICIT_DATE_TIME"))
        dao.insert(Expense(amount = 5000.0, merchant = "Self Transfer to SBI", dateMillis = ms("2026-12-19T14:00:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "prod_xfer_out", accountId = hdfc.id, accountSuffix = "1234", relationshipType = "SELF_TRANSFER", relationshipId = "xfer_1", timestampPrecision = "EXPLICIT_DATE_TIME"))
        dao.insert(Expense(amount = 5000.0, merchant = "Self Transfer from HDFC", dateMillis = ms("2026-12-19T14:01:00+05:30"), type = "Credit", source = "SMS_HISTORY", notificationKey = "prod_xfer_in", accountId = sbi.id, accountSuffix = "5678", relationshipType = "SELF_TRANSFER", relationshipId = "xfer_1", timestampPrecision = "EXPLICIT_DATE_TIME"))
        // Pending Review item
        dao.insert(Expense(amount = 750.0, merchant = "Cafe Mocha Review", dateMillis = ms("2026-12-23T17:10:00+05:30"), type = "Debit", isPending = true, source = "NOTIFICATION", notificationKey = "prod_pend_1", accountId = hdfc.id, accountSuffix = "1234", timestampPrecision = "EXPLICIT_DATE_TIME"))
        // Nov 2026 & Oct 2026
        dao.insert(Expense(amount = 1800.0, merchant = "State Electricity Board", dateMillis = ms("2026-11-18T10:00:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "prod_nov_1", accountId = hdfc.id, accountSuffix = "1234", categoryId = "bills_utilities", categorySource = "RULE", timestampPrecision = "EXPLICIT_DATE_TIME"))
        dao.insert(Expense(amount = 3200.0, merchant = "FreshMart Groceries", dateMillis = ms("2026-10-22T19:00:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "prod_oct_1", accountId = sbi.id, accountSuffix = "5678", categoryId = "groceries", categorySource = "RULE", timestampPrecision = "EXPLICIT_DATE_TIME"))
    }

    @Test
    fun seedVerifiedCompleteProductionState(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prepareProductionPrefs(context)
        val db = AppDatabase.getDatabase(context)
        resetDb(db)

        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val icici = KnownFinancialAccount.create("icici", "ICICI Card", "9999", InstrumentType.CARD, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        listOf(hdfc, icici).forEach { db.knownFinancialAccountDao().insert(it) }
        db.accountBalanceDao().upsertObservations(listOf(
            AccountBalanceObservation("obs_v_hdfc", hdfc.id, 6250000L, "AVAILABLE_BALANCE", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ms("2026-12-28T10:00:00+05:30"), observedAtMillis = ms("2026-12-28T10:00:00+05:30"), timestampPrecision = "EXPLICIT_DATE_TIME"),
            AccountBalanceObservation("obs_v_icici", icici.id, 1250000L, "CARD_OUTSTANDING", "VERIFIED", "SMS_HISTORY", effectiveAtMillis = ms("2026-12-28T10:00:00+05:30"), observedAtMillis = ms("2026-12-28T10:00:00+05:30"), timestampPrecision = "EXPLICIT_DATE_TIME")
        ))
        db.expenseDao().insert(Expense(amount = 850.0, merchant = "Swiggy Food", dateMillis = ms("2026-12-27T13:00:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "v_1", accountId = hdfc.id, accountSuffix = "1234", categoryId = "food_dining", categorySource = "RULE", timestampPrecision = "EXPLICIT_DATE_TIME"))
    }

    @Test
    fun seedAllUnknownProductionState(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        prepareProductionPrefs(context)
        val db = AppDatabase.getDatabase(context)
        resetDb(db)

        val hdfc = KnownFinancialAccount.create("hdfc", "HDFC Bank", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        db.knownFinancialAccountDao().insert(hdfc)
        db.expenseDao().insert(Expense(amount = 420.0, merchant = "Bookstore", dateMillis = ms("2026-12-26T15:00:00+05:30"), type = "Debit", source = "SMS_HISTORY", notificationKey = "u_1", accountId = hdfc.id, accountSuffix = "1234", categoryId = "other", categorySource = "RULE", timestampPrecision = "EXPLICIT_DATE_TIME"))
    }

    @Test
    fun clearSeededState(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppDatabase.getDatabase(context).clearAllTables()
    }
}
