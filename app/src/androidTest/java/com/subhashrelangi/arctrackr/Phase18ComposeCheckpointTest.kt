package com.subhashrelangi.arctrackr

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.*
import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.ui.HistoricalImportSummaryView
import com.subhashrelangi.arctrackr.ui.SettingsScreen
import com.subhashrelangi.arctrackr.ui.review.ReviewPage
import com.subhashrelangi.arctrackr.ui.theme.ArcTrackrTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import java.io.ByteArrayOutputStream

/** Synthetic rows in an isolated Room instance. Only the app's production composables handle clicks. */
class Phase18ComposeCheckpointTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    private fun nodes(root: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> {
        if (root == null) return emptyList()
        return listOf(root) + (0 until root.childCount).flatMap { nodes(root.getChild(it)) }
    }

    private fun waitFor(label: String): AccessibilityNodeInfo {
        val until = SystemClock.elapsedRealtime() + 12000
        while (SystemClock.elapsedRealtime() < until) {
            val visible = nodes(automation.rootInActiveWindow)
            visible.firstOrNull { it.isVisibleToUser && it.text?.contains(label) == true }?.let { return it }
            SystemClock.sleep(300)
            if (SystemClock.elapsedRealtime() > until - 8500) {
                visible.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
        }
        error("Missing Compose action $label")
    }

    private fun tap(label: String) {
        var node = waitFor(label)
        while (!node.isClickable) node = requireNotNull(node.parent)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun capture(name: String) {
        SystemClock.sleep(750)
        check(automation.rootInActiveWindow.packageName == app.packageName)
        val bitmap = requireNotNull(automation.takeScreenshot())
        app.openFileOutput("checkpoint-$name.png", Context.MODE_PRIVATE).use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    private fun ActivityScenario<MainActivity>.show(content: @Composable () -> Unit) {
        onActivity { activity ->
            activity.setContent {
                ArcTrackrTheme {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.systemBarsPadding().padding(12.dp)) { content() }
                    }
                }
            }
        }
        SystemClock.sleep(600)
    }

    @Test fun completedImportAndSettings() {
        val now = System.currentTimeMillis()
        val session = HistoricalImportSession("checkpoint", now, now, now - 86400000, now,
            "ONBOARDING", HistoricalImportState.COMPLETED.name, 156, insertedCount = 148,
            enrichedCount = 2, pendingReviewCount = 6, unprocessedCount = 0,
            discoveryMessagesScanned = 258, discoveryFinancialMessages = 198)
        val summary = ScanTransparencySummary(now, session.startTimeMillis, now, 258, 198, 0, 60,
            186, 156, 148, 0, 2, 0, 6, 0, 0, 0,
            mapOf(DiagnosticReasonCode.OTP_ONLY to 30, DiagnosticReasonCode.INFORMATIONAL to 30,
                DiagnosticReasonCode.FAILED_TRANSACTION to 15),
            previewDuplicateCount = 2, exactRepeatCount = 2, previewRejectedCount = 15)
        ScanSummaryStore.save(app, summary)
        ScanSummaryStore.clear()
        assertEquals(summary, ScanSummaryStore.load(app))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.show { HistoricalImportSummaryView(HistoricalImportSnapshot(session), {}, {}, onDone = {}) }
            waitFor("Import Complete")
            capture("01-completed")
            tap("Detailed Breakdown")
            waitFor("OTP / verification")
            capture("02-expanded")
            scenario.show { SettingsScreen(searchQuery = "Historical SMS") }
            waitFor("Last SMS Scan Summary")
            capture("03-settings")
            tap("Last SMS Scan Summary")
            waitFor("Evidence enriched")
            capture("04-last-scan")
        }
    }

    @Test fun restoredReviewActions(): Unit = runBlocking {
        val field = AppDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        val previous = field.get(null)
        val db = AppDatabase.createInMemoryDatabase(app)
        val dao = db.expenseDao()
        val manager = BackupManager(db, dao, db.transactionCategoryDao(), db.knownFinancialAccountDao(),
            db.userCategoryRuleDao(), db.merchantAliasDao(), db.budgetDao())
        val bank = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4821", InstrumentType.BANK_ACCOUNT)
        val rows = listOf("Harbour Cafe", "Central Books", "Metro Kiosk").mapIndexed { i, merchant ->
            Expense(id = 1 + i, merchant = merchant, amount = 300.0 + i * 150, dateMillis = 1798648440123L + i,
                type = "Unknown", isPending = true, notificationKey = "sms_check_$i", source = "SMS_HISTORY",
                accountId = if (i == 2) null else bank.id, accountSuffix = if (i == 2) null else "4821")
        }
        try {
            field.set(null, db)
            manager.performImport(ArcTrackrBackupPayload(BackupMetadata(),
                accounts = listOf(AccountBackupDto.fromAccount(bank)),
                transactions = rows.map { ExpenseBackupDto.fromExpense(it) }), ImportMode.FULL_RESTORE).getOrThrow()
            val restored = dao.getPendingExpensesList().sortedBy { it.id }
            assertEquals(3, restored.size)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.show { ReviewPage(expenses = restored, isSetupCompleted = true) }
                listOf("Mark Debit", "Mark Credit", "Dismiss").forEachIndexed { i, label ->
                    waitFor(label)
                    if (i > 0) SystemClock.sleep(1900)
                    capture("0${5+i}-${label.replace(' ', '-')}")
                    tap(label)
                    val id = restored[i].id
                    for (attempt in 1..50) {
                        if (dao.getExpenseById(id)?.isPending != true) break
                        SystemClock.sleep(100)
                    }
                    val saved = dao.getExpenseById(id)
                    if (i == 2) {
                        assertNull(saved)
                        assertTrue(dao.isSourceKeyTombstoned(restored[i].notificationKey))
                    } else {
                        assertEquals(label.removePrefix("Mark "), saved?.type)
                        assertFalse(requireNotNull(saved).isPending)
                    }
                }
                SystemClock.sleep(1900)
                capture("08-after-review")
            }
            val output = ByteArrayOutputStream()
            manager.exportFullBackup(output).getOrThrow()
            assertEquals(setOf("Debit", "Credit"), manager.parsePayload(output.toString("UTF-8")).getOrThrow()
                .transactions.map { it.type }.toSet())
        } finally {
            field.set(null, previous)
            db.close()
        }
    }
}
