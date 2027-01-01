package com.subhashrelangi.arctrackr

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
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
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.settings.AppThemeMode
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import com.subhashrelangi.arctrackr.ui.AccountTransactionsScreen
import com.subhashrelangi.arctrackr.ui.FinancialAccountsScreen
import com.subhashrelangi.arctrackr.ui.HomeScreenRedesign
import com.subhashrelangi.arctrackr.ui.accounts.AccountDetailsScreen
import com.subhashrelangi.arctrackr.ui.theme.ArcColors
import com.subhashrelangi.arctrackr.ui.theme.ArcTrackrTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Phase 1.10.3 Batch 2A real-Room + real-Compose emulator verification suite:
 * - UI-SAFE-001 & UI-SAFE-002 real Room v14 checks
 * - Realistic synthetic 5-instrument / 21-expense / 22-evidence UI scenario
 * - All 11 required Compose screenshots (saved to app-private files for host pull)
 * - 100 / 1,000 / 5,000 / 10,000 summary & period-switch performance benchmarks
 */
@RunWith(AndroidJUnit4::class)
class Phase1103Batch2AOwnershipUiDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation
    private val nowMillis = System.currentTimeMillis()

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.contains("generic") ||
            Build.FINGERPRINT.contains("sdk_gphone") ||
            Build.MODEL.contains("Emulator") ||
            Build.MODEL.contains("Android SDK built for")

    private fun nodes(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        if (root == null) return emptyList()
        return listOf(root) + (0 until root.childCount).flatMap { nodes(root.getChild(it)) }
    }

    private fun assertTextVisible(substring: String, timeoutMs: Long = 10_000L, scrollIfNeeded: Boolean = false) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < until) {
            val all = nodes(automation.rootInActiveWindow)
            val match = all.any {
                it.isVisibleToUser && (
                    it.text?.toString()?.contains(substring, ignoreCase = true) == true ||
                        it.contentDescription?.toString()?.contains(substring, ignoreCase = true) == true
                    )
            }
            if (match) return
            if (scrollIfNeeded) {
                all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            SystemClock.sleep(250)
        }
        error("Expected visible text containing '$substring'")
    }

    private fun captureScreenshot(name: String) {
        SystemClock.sleep(850)
        val bitmap = requireNotNull(automation.takeScreenshot()) { "takeScreenshot() returned null for $name" }
        val outFile = File(app.filesDir, "b2a_shots/$name")
        outFile.parentFile?.mkdirs()
        outFile.outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    private fun ActivityScenario<MainActivity>.render(
        dark: Boolean,
        fontScale: Float = 1.0f,
        content: @Composable () -> Unit
    ) {
        onActivity { activity ->
            activity.setContent {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(baseDensity.density, fontScale = fontScale)
                ) {
                    ArcTrackrTheme(themeMode = if (dark) AppThemeMode.DARK else AppThemeMode.LIGHT) {
                        Surface(
                            modifier = Modifier.fillMaxSize(),
                            color = ArcColors.Background
                        ) {
                            content()
                        }
                    }
                }
            }
        }
        SystemClock.sleep(700)
    }

    private fun clearAppDb(db: AppDatabase) {
        db.openHelper.writableDatabase.execSQL("DELETE FROM account_balance_observations")
        db.openHelper.writableDatabase.execSQL("DELETE FROM account_metadata")
        db.openHelper.writableDatabase.execSQL("DELETE FROM transaction_evidence")
        db.openHelper.writableDatabase.execSQL("DELETE FROM expenses")
        db.openHelper.writableDatabase.execSQL("DELETE FROM known_financial_accounts")
        db.openHelper.writableDatabase.execSQL("DELETE FROM rejected_financial_accounts")
    }

    @Test
    fun d2a_01_uiSafe001And002_realRoomEnforcement() = runBlocking {
        val dbName = "b2a_safeguards.db"
        app.deleteDatabase(dbName)
        val db = Room.databaseBuilder(app, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
        try {
            val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
            val recon = AccountReconciliationManager(db.expenseDao(), repo, db, db.accountBalanceDao())
            val service = AccountOwnershipService(db.expenseDao(), repo, recon, db.accountBalanceDao(), db)

            val sbi = KnownFinancialAccount.create("sbi", "SBI", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
            val ippb = KnownFinancialAccount.create("ippb", "IPPB", "2222", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
            repo.upsert(sbi)
            repo.upsert(ippb)
            val txId = db.expenseDao().insert(
                Expense(
                    amount = 300.0, merchant = "Shop", type = "Debit", dateMillis = nowMillis,
                    notificationKey = "b2a_s1", accountId = sbi.id, accountSuffix = "1111",
                    source = "SMS_HISTORY",
                    rawText = "SBI A/c XX1111 debited Rs.300. Avl Bal Rs.9,000.00."
                )
            ).toInt()

            val prev = service.previewBulkReassignment(listOf(txId), ippb.id, allowEvidenceConflictOverride = false).getOrThrow()
            assertEquals(1, prev.blockedCount)
            val bad = service.bulkReassignTransactions(listOf(txId), ippb.id, expectedPreview = prev, allowEvidenceConflictOverride = true)
            assertTrue(bad.isFailure)
            assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (bad.exceptionOrNull() as AccountManagementException).code)
            assertEquals(sbi.id, db.expenseDao().getExpenseById(txId)!!.accountId)

            val refreshed = service.previewBulkReassignment(listOf(txId), ippb.id, allowEvidenceConflictOverride = true).getOrThrow()
            assertEquals(1, refreshed.eligibleCount)
            assertEquals(1, service.bulkReassignTransactions(listOf(txId), ippb.id, refreshed, allowEvidenceConflictOverride = true).getOrThrow())
            assertEquals(ippb.id, db.expenseDao().getExpenseById(txId)!!.accountId)
        } finally {
            db.close()
            app.deleteDatabase(dbName)
        }
    }

    @Test
    fun d2a_02_captureAll11RealisticUiScreenshotsAndVerifySemantics() = runBlocking {
        check(isEmulator()) { "Screenshot test must run strictly on an emulator!" }
        val settings = MonitoringSettingsRepository.getInstance(app)
        val prevOnboarding = settings.isInitialOnboardingCompleted()
        val prevDemo = settings.isDemoMode()
        settings.setInitialOnboardingCompleted(true)
        settings.setDemoMode(false)

        val db = AppDatabase.getDatabase(app)
        val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
        val recon = AccountReconciliationManager(db.expenseDao(), repo, db, db.accountBalanceDao())
        val service = AccountOwnershipService(db.expenseDao(), repo, recon, db.accountBalanceDao(), db)

        try {
            clearAppDb(db)

            // 1. Seed Empty Accounts screenshot first
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.render(dark = true) {
                    FinancialAccountsScreen(
                        onNavigateBack = {},
                        onNavigateToUnresolved = {},
                        onNavigateToSmsImport = {},
                        ownershipService = service,
                        manager = recon
                    )
                }
                assertTextVisible("Manage Accounts")
                assertTextVisible("No Discovered Accounts")
                captureScreenshot("11_empty_accounts.png")

                // 2. Seed realistic 5-instrument / 21-expense / 22-evidence synthetic scenario
                // Deterministic updatedAt order ensures Primary Salary Account is always the front card in Home deck.
                val apgb = KnownFinancialAccount.create("apgb", "APGBank", "9020", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED).copy(updatedAt = nowMillis)
                val ippb = KnownFinancialAccount.create("ippb", "IPPB", "3333", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED).copy(updatedAt = nowMillis - 10_000L)
                val sbi = KnownFinancialAccount.create("sbi", "SBI", "7777", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED).copy(updatedAt = nowMillis - 20_000L)
                val hdfcWrong = KnownFinancialAccount.create("hdfc", "HDFC Bank", "9020", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS).copy(updatedAt = nowMillis - 30_000L)
                val phonepeWrong = KnownFinancialAccount.create("phonepe", "PhonePe Wallet", "", InstrumentType.WALLET, IdentityConfidence.LOW, AccountSource.LIVE_NOTIFICATION).copy(updatedAt = nowMillis - 40_000L)
                listOf(apgb, ippb, sbi, hdfcWrong, phonepeWrong).forEach { repo.upsert(it) }

                // Custom display name for APGBank
                db.accountBalanceDao().upsertMetadata(
                    AccountMetadata(accountId = apgb.id, displayName = "Primary Salary Account")
                )

                // Manual opening + correction on APGBank (reliable manual balance)
                db.accountBalanceDao().insertObservationIgnore(
                    AccountBalanceObservation(
                        id = "obs_apgb_open",
                        accountId = apgb.id,
                        amountMinor = 4_500_000L, // ₹45,000.00
                        balanceType = BalanceObservationType.MANUAL_OPENING.name,
                        reliability = BalanceReliabilityState.MANUAL.name,
                        source = "USER_MANUAL",
                        sourceKey = "apgb_open",
                        transactionId = null,
                        effectiveAtMillis = nowMillis - 10L * 86_400_000L,
                        observedAtMillis = nowMillis - 10L * 86_400_000L,
                        timestampPrecision = "EXPLICIT_DATE_TIME"
                    )
                )
                db.accountBalanceDao().insertObservationIgnore(
                    AccountBalanceObservation(
                        id = "obs_apgb_corr",
                        accountId = apgb.id,
                        amountMinor = 4_250_000L, // ₹42,500.00
                        balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                        reliability = BalanceReliabilityState.MANUAL.name,
                        source = "USER_MANUAL",
                        sourceKey = "apgb_corr",
                        transactionId = null,
                        effectiveAtMillis = nowMillis - 2L * 86_400_000L,
                        observedAtMillis = nowMillis - 2L * 86_400_000L,
                        timestampPrecision = "EXPLICIT_DATE_TIME",
                        note = "Reconciled with passbook"
                    )
                )

                // Bank-reported balance on HDFC (detected conflict)
                db.accountBalanceDao().insertObservationIgnore(
                    AccountBalanceObservation(
                        id = "obs_hdfc_bank",
                        accountId = hdfcWrong.id,
                        amountMinor = 1_890_050L,
                        balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
                        reliability = BalanceReliabilityState.VERIFIED.name,
                        source = "SMS",
                        sourceKey = "hdfc_bal",
                        transactionId = null,
                        effectiveAtMillis = nowMillis - 86_400_000L,
                        observedAtMillis = nowMillis - 86_400_000L,
                        timestampPrecision = "EXPLICIT_DATE_TIME"
                    )
                )

                // Seed 21 expenses (12 APGBank, 6 IPPB [unknown bal], 2 unlinked shared suffix 9020, 1 pending HDFC) & 22 evidence rows
                var lastExpId = 0
                for (i in 1..12) {
                    val isCredit = (i == 1)
                    val id = db.expenseDao().insert(
                        Expense(
                            amount = if (isCredit) 50_000.0 else (150.0 + i * 25.0),
                            merchant = if (isCredit) "Employer Payroll" else "Merchant #$i",
                            type = if (isCredit) "Credit" else "Debit",
                            dateMillis = nowMillis - (i * 3_600_000L),
                            notificationKey = "b2a_apgb_$i",
                            accountId = apgb.id,
                            accountSuffix = "9020",
                            tag = if (isCredit) "Income" else "Groceries",
                            isPending = (i == 12),
                            source = "SMS_HISTORY"
                        )
                    ).toInt()
                    lastExpId = id
                    db.expenseDao().saveEvidence(
                        TransactionEvidence(
                            expenseId = id, sourceType = "SMS_HISTORY", sourceKey = "ev_apgb_$i",
                            provider = "AD-SYN", receivedAt = nowMillis, transactionAt = nowMillis - (i * 3_600_000L),
                            timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
                            referenceId = "APGB$i", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                            bank = null, cardSuffix = "9020", parserVersion = 1
                        )
                    )
                }
                for (i in 1..6) {
                    val id = db.expenseDao().insert(
                        Expense(
                            amount = 200.0 * i, merchant = "IPPB Transfer $i", type = "Debit",
                            dateMillis = nowMillis - (i * 7_200_000L), notificationKey = "b2a_ippb_$i",
                            accountId = ippb.id, accountSuffix = "3333", tag = "Bills",
                            source = "SMS_HISTORY"
                        )
                    ).toInt()
                    db.expenseDao().saveEvidence(
                        TransactionEvidence(
                            expenseId = id, sourceType = "SMS_HISTORY", sourceKey = "ev_ippb_$i",
                            provider = "AD-SYN", receivedAt = nowMillis, transactionAt = nowMillis - (i * 7_200_000L),
                            timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
                            referenceId = "IPPB$i", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                            bank = null, cardSuffix = "3333", parserVersion = 1
                        )
                    )
                }
                for (i in 1..2) {
                    val id = db.expenseDao().insert(
                        Expense(
                            amount = 420.0 + i * 10, merchant = "Shared Suffix Tx $i", type = "Debit",
                            dateMillis = nowMillis - (i * 10_000_000L), notificationKey = "b2a_unl_$i",
                            accountId = null, accountSuffix = "9020", source = "SMS_HISTORY"
                        )
                    ).toInt()
                    db.expenseDao().saveEvidence(
                        TransactionEvidence(
                            expenseId = id, sourceType = "SMS_HISTORY", sourceKey = "ev_unl_$i",
                            provider = "AD-SYN", receivedAt = nowMillis, transactionAt = nowMillis - (i * 10_000_000L),
                            timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
                            referenceId = "UNL$i", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                            bank = null, cardSuffix = "9020", parserVersion = 1
                        )
                    )
                }
                val hdfcTx = db.expenseDao().insert(
                    Expense(
                        amount = 899.0, merchant = "Online Store", type = "Debit",
                        dateMillis = nowMillis - 5_000_000L, notificationKey = "b2a_hdfc_1",
                        accountId = hdfcWrong.id, accountSuffix = "9020", isPending = true,
                        source = "SMS_HISTORY"
                    )
                ).toInt()
                db.expenseDao().saveEvidence(
                    TransactionEvidence(
                        expenseId = hdfcTx, sourceType = "SMS_HISTORY", sourceKey = "ev_hdfc_1",
                        provider = "AD-SYN", receivedAt = nowMillis, transactionAt = nowMillis - 5_000_000L,
                        timestampSource = "CONTENT", status = "PENDING", currency = "INR", paymentRail = "UPI",
                        referenceId = "HDFC1", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                        bank = null, cardSuffix = "9020", parserVersion = 1
                    )
                )
                // 22nd evidence row attached to lastExpId (duplicate alert correlation)
                db.expenseDao().saveEvidence(
                    TransactionEvidence(
                        expenseId = lastExpId, sourceType = "NOTIFICATION", sourceKey = "ev_dup_22",
                        provider = "com.syn.upi", receivedAt = nowMillis, transactionAt = nowMillis - 43_000_000L,
                        timestampSource = "CONTENT", status = "PENDING", currency = "INR", paymentRail = "UPI",
                        referenceId = "APGB12", utr = null, rrn = null, upiTransactionId = null, upiId = null,
                        bank = null, cardSuffix = "9020", parserVersion = 1
                    )
                )

                // Shots 01 & 02: Manage Accounts (Dark & Light)
                scenario.render(dark = true) {
                    FinancialAccountsScreen(
                        onNavigateBack = {}, onNavigateToUnresolved = {}, onNavigateToSmsImport = {},
                        ownershipService = service, manager = recon
                    )
                }
                assertTextVisible("Manage Accounts")
                assertTextVisible("Primary Salary Account")
                captureScreenshot("01_manage_accounts_dark.png")

                scenario.render(dark = false) {
                    FinancialAccountsScreen(
                        onNavigateBack = {}, onNavigateToUnresolved = {}, onNavigateToSmsImport = {},
                        ownershipService = service, manager = recon
                    )
                }
                assertTextVisible("Manage Accounts")
                captureScreenshot("02_manage_accounts_light.png")

                // Shots 03 & 04: Account Details (Dark & Light) for APGBank
                scenario.render(dark = true) {
                    AccountDetailsScreen(
                        accountId = apgb.id, onNavigateBack = {}, onViewAllTransactions = {},
                        ownershipService = service, nowMillis = nowMillis
                    )
                }
                assertTextVisible("Primary Salary Account")
                // ₹42,500.00 manual anchor + ₹50,000 salary credit - ₹3,125 completed debits = ₹89,375.00 (Estimated)
                assertTextVisible("89,375.00")
                captureScreenshot("03_account_details_dark.png")
                // Verify linked all-time count matches AccountTransactionsScreen (below the fold -> scroll to check!)
                assertTextVisible("View All Transactions (12)", scrollIfNeeded = true)

                scenario.render(dark = false) {
                    AccountDetailsScreen(
                        accountId = apgb.id, onNavigateBack = {}, onViewAllTransactions = {},
                        ownershipService = service, nowMillis = nowMillis
                    )
                }
                assertTextVisible("Primary Salary Account")
                captureScreenshot("04_account_details_light.png")

                // Shot 05: Account Unknown Balance (IPPB has 6 txns, NO balance anchor)
                scenario.render(dark = true) {
                    AccountDetailsScreen(
                        accountId = ippb.id, onNavigateBack = {}, onViewAllTransactions = {},
                        ownershipService = service, nowMillis = nowMillis
                    )
                }
                assertTextVisible("Balance unavailable")
                captureScreenshot("05_account_unknown_balance.png")

                // Shot 06: Zero Transactions Genuine Account (SBI has 0 txns, unknown balance)
                scenario.render(dark = true) {
                    AccountDetailsScreen(
                        accountId = sbi.id, onNavigateBack = {}, onViewAllTransactions = {},
                        ownershipService = service, nowMillis = nowMillis
                    )
                }
                assertTextVisible("Balance unavailable")
                captureScreenshot("06_account_zero_transactions.png")
                assertTextVisible("No linked transactions yet", scrollIfNeeded = true)

                // Shot 07: Conflicted Account (HDFC shares suffix 9020 with confirmed APGBank)
                scenario.render(dark = true) {
                    AccountDetailsScreen(
                        accountId = hdfcWrong.id, onNavigateBack = {}, onViewAllTransactions = {},
                        ownershipService = service, nowMillis = nowMillis
                    )
                }
                assertTextVisible("Detected")
                captureScreenshot("07_account_conflict.png")
                assertTextVisible("Account Health", scrollIfNeeded = true)

                // Shot 08: Account Transaction History (APGBank 12 linked txns)
                scenario.render(dark = true) {
                    AccountTransactionsScreen(
                        accountId = apgb.id, onNavigateBack = {},
                        manager = recon, ownershipService = service
                    )
                }
                assertTextVisible("12 records")
                captureScreenshot("08_account_transaction_history.png")

                // Shot 09: Home screen reflecting manual balances & accounts
                val allExps = db.expenseDao().getAllExpensesList()
                val allAccts = db.knownFinancialAccountDao().getAll()
                val allRej = db.rejectedFinancialAccountDao().getAll()
                val allObs = db.accountBalanceDao().getAllObservations()
                val allMeta = db.accountBalanceDao().getAllMetadata()
                scenario.render(dark = true) {
                    HomeScreenRedesign(
                        expenses = allExps,
                        isDemoMode = false,
                        knownAccounts = allAccts,
                        rejectedAccounts = allRej,
                        balanceObservations = allObs,
                        accountMetadata = allMeta
                    )
                }
                assertTextVisible("WALLET CARDS (5)")
                assertTextVisible("LIQUID ASSETS")
                captureScreenshot("09_home_account_balance.png")

                // Shot 10: Large font scaling (1.6x) on Account Details
                scenario.render(dark = true, fontScale = 1.6f) {
                    AccountDetailsScreen(
                        accountId = apgb.id, onNavigateBack = {}, onViewAllTransactions = {},
                        ownershipService = service, nowMillis = nowMillis
                    )
                }
                assertTextVisible("Primary Salary Account")
                captureScreenshot("10_large_font_account_details.png")
            }
        } finally {
            clearAppDb(db)
            settings.setInitialOnboardingCompleted(prevOnboarding)
            settings.setDemoMode(prevDemo)
        }
    }

    @Test
    fun d2a_03_benchmarks_summaryAndPeriodSwitch() = runBlocking {
        for (size in listOf(100, 1_000, 5_000, 10_000)) {
            val dbName = "b2a_bench_$size.db"
            app.deleteDatabase(dbName)
            val db = Room.databaseBuilder(app, AppDatabase::class.java, dbName).allowMainThreadQueries().build()
            try {
                val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
                val a1 = KnownFinancialAccount.create("sbi", "SBI", "1111", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
                val a2 = KnownFinancialAccount.create("ippb", "IPPB", "2222", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
                val a3 = KnownFinancialAccount.create("apgb", "APGBank", "3333", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS)
                listOf(a1, a2, a3).forEach { repo.upsert(it) }

                val accts = listOf(a1, a2, a3)
                val batch = (1..size).map { i ->
                    Expense(
                        amount = 50.0 + (i % 200),
                        merchant = "M$i",
                        type = if (i % 5 == 0) "Credit" else "Debit",
                        dateMillis = nowMillis - (i * 60_000L),
                        notificationKey = "b2a_b_${size}_$i",
                        accountId = accts[i % accts.size].id,
                        accountSuffix = accts[i % accts.size].accountSuffix,
                        source = "SMS_HISTORY"
                    )
                }
                batch.chunked(500).forEach { chunk ->
                    chunk.forEach { db.expenseDao().insert(it) }
                }

                val expenses = db.expenseDao().getAllExpensesList()
                val accounts = db.knownFinancialAccountDao().getAll()
                val rejected = db.rejectedFinancialAccountDao().getAll()
                val obs = db.accountBalanceDao().getAllObservations()
                val meta = db.accountBalanceDao().getAllMetadata().associateBy { it.accountId }

                val t0 = SystemClock.elapsedRealtime()
                val allTime = AccountOwnershipService.buildAccountSummaries(accounts, rejected, meta, expenses, obs, null, nowMillis)
                val allTimeMs = SystemClock.elapsedRealtime() - t0

                val monthBounds = com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.boundsFor(
                    com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod.CURRENT_MONTH
                )
                val t1 = SystemClock.elapsedRealtime()
                val monthOnly = AccountOwnershipService.buildAccountSummaries(accounts, rejected, meta, expenses, obs, monthBounds, nowMillis)
                val monthMs = SystemClock.elapsedRealtime() - t1

                assertEquals(size, allTime.sumOf { it.allTimeLinkedTransactionCount })
                assertEquals(size, monthOnly.sumOf { it.allTimeLinkedTransactionCount })
                Log.i("BATCH2A_BENCH", "size=$size allTimeSummaryMs=$allTimeMs monthSummaryMs=$monthMs")
            } finally {
                db.close()
                app.deleteDatabase(dbName)
            }
        }
    }
}
