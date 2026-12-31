package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsDateRange
import com.subhashrelangi.arctrackr.engine.analytics.AnalyticsManager
import com.subhashrelangi.arctrackr.engine.ingestion.*
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.8 Final Verification Gate — Android 15 SQLite E2E Review Matrix & 260-Message Monthly Reconciliation.
 *
 * Strictly read-only with respect to production code:
 * - Verifies all 9 independent Unknown-direction Review lifecycle cases on real SQLite.
 * - Explicitly documents whether BackupManager accepts/rejects unresolved `type = "Unknown"` rows.
 * - Runs a 260-message mixed synthetic 3-month inbox through HistoricalImportEngine (ONBOARDING & SETTINGS)
 *   with user-excluded accounts, multi-tx SMS, date-only SMS, inline balances, duplicates, OTPs, and Review items.
 */
@RunWith(AndroidJUnit4::class)
class Phase18FinalGateReviewAndMonthlyDeviceTest {

    private lateinit var context: Context
    private lateinit var originalTz: TimeZone
    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private val openDbs = mutableListOf<AppDatabase>()
    private val dbFiles = mutableListOf<String>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        originalTz = TimeZone.getDefault()
        TimeZone.setDefault(ist)
        DiagnosticEventManager.clearEvents()
        ScanSummaryStore.clear(context)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        openDbs.forEach { runCatching { it.close() } }
        openDbs.clear()
        dbFiles.forEach { context.deleteDatabase(it) }
        dbFiles.clear()
        TimeZone.setDefault(originalTz)
    }

    private fun openTempV12Db(name: String): AppDatabase {
        dbFiles.add(name)
        return Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(
                AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12
            )
            .build()
            .also { openDbs.add(it) }
    }

    private fun istMillis(y: Int, m: Int, d: Int, hh: Int, mm: Int): Long =
        Calendar.getInstance(ist).apply {
            set(y, m, d, hh, mm, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun reviewMatrix_allNineIndependentCases_andPendingUnknownBackupRoundTrip(): Unit = runBlocking {
        val dbName = "phase18_fg_review.db"
        context.deleteDatabase(dbName)
        var db = openTempV12Db(dbName)
        TransactionPersistenceManager.ensureInitialized(db)
        val now = istMillis(2026, Calendar.DECEMBER, 30, 22, 4)

        fun ambSms(key: String, amt: Int) = CapturedNotificationInfo(
            "VK-HDFCBK", key, now, "VK-HDFCBK", "A/c XX4821 debited Rs.$amt and credited Rs.$amt", category = "sms"
        )

        // 1. Insert 3 independent Unknown-direction Review items (for Debit, Credit, Dismiss)
        val smsDeb = ambSms("fg_deb", 300)
        val smsCred = ambSms("fg_cred", 450)
        val smsDis = ambSms("fg_dis", 600)
        for (s in listOf(smsDeb, smsCred, smsDis)) {
            val res = TransactionPersistenceManager.processCapturedNotificationAll(s, db.expenseDao())
            assertTrue("Expected ReviewPending for ${s.notificationKey}", res.any { it is ExpensePersistenceResult.ReviewPending })
        }
        assertEquals(3, db.expenseDao().getAllExpensesList().size)
        assertTrue(db.expenseDao().getAllExpensesList().all { it.type == "Unknown" && it.isPending })

        // Verify confirmed analytics strictly ZERO while unresolved
        val before = AnalyticsManager(db.expenseDao()).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(0.0, before.totalExpenses, 0.0)
        assertEquals(0.0, before.totalIncome, 0.0)

        // 2. Bulk approval attempted on Unknown -> MUST approve 0 rows!
        val ids = db.expenseDao().getAllExpensesList().map { it.id }
        assertEquals(0, db.expenseDao().approvePendingTransactions(ids))
        assertTrue(db.expenseDao().getAllExpensesList().all { it.isPending })

        // 3. Duplicate scan before resolution -> still exactly 3 rows!
        for (s in listOf(smsDeb, smsCred, smsDis)) {
            TransactionPersistenceManager.processCapturedNotificationAll(s, db.expenseDao())
        }
        assertEquals(3, db.expenseDao().getAllExpensesList().size)

        // 4. Restart DB before resolution -> still 3 Unknown pending rows!
        TransactionPersistenceManager.reset()
        db.close()
        openDbs.remove(db)
        db = openTempV12Db(dbName)
        TransactionPersistenceManager.ensureInitialized(db)
        assertEquals(3, db.expenseDao().getAllExpensesList().size)
        assertTrue(db.expenseDao().getAllExpensesList().all { it.type == "Unknown" && it.isPending })

        // 5. DEF-187-01 PERMANENT REGRESSION ASSERTION:
        // Encrypted .arcvault export & restore MUST succeed with unresolved type="Unknown", isPending=true items!
        val backupMgr = BackupManager(
            database = db,
            expenseDao = db.expenseDao(),
            categoryDao = db.transactionCategoryDao(),
            accountDao = db.knownFinancialAccountDao(),
            ruleDao = db.userCategoryRuleDao(),
            aliasDao = db.merchantAliasDao(),
            budgetDao = db.budgetDao()
        )
        val out = ByteArrayOutputStream()
        val exportResult = backupMgr.exportFullBackup(out)
        assertTrue("DEF-187-01 regression: exportFullBackup MUST succeed with pending Unknown items: ${exportResult.exceptionOrNull()?.message}", exportResult.isSuccess)
        val encOut = ByteArrayOutputStream()
        val encRes = backupMgr.exportEncryptedFullBackup(encOut, "ArcTrackr#Gate2026!".toCharArray())
        assertTrue("DEF-187-01 regression: encrypted export MUST succeed: ${encRes.exceptionOrNull()?.message}", encRes.isSuccess)

        // Restore into a fresh empty DB (FULL_RESTORE) and verify pending Unknown invariants!
        val restoreDbName = "phase18_fg_restore.db"
        context.deleteDatabase(restoreDbName)
        val restoreDb = openTempV12Db(restoreDbName)
        val restoredPayload = backupMgr.parsePayload(encOut.toString("UTF-8"), "ArcTrackr#Gate2026!".toCharArray()).getOrThrow()
        val restoreMgr = BackupManager(
            restoreDb, restoreDb.expenseDao(), restoreDb.transactionCategoryDao(),
            restoreDb.knownFinancialAccountDao(), restoreDb.userCategoryRuleDao(),
            restoreDb.merchantAliasDao(), restoreDb.budgetDao()
        )
        val fullRes = restoreMgr.performImport(restoredPayload, com.subhashrelangi.arctrackr.backup.ImportMode.FULL_RESTORE)
        assertTrue("FULL_RESTORE must succeed: ${fullRes.exceptionOrNull()?.message}", fullRes.isSuccess)
        val restoredRows = restoreDb.expenseDao().getAllExpensesList()
        assertEquals(3, restoredRows.size)
        assertTrue("Restored Unknown items must stay type='Unknown' and isPending=true", restoredRows.all { it.type == "Unknown" && it.isPending })
        assertEquals(0, restoreDb.expenseDao().approvePendingTransactions(restoredRows.map { it.id }))
        val restoredTotals = AnalyticsManager(restoreDb.expenseDao()).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(0.0, restoredTotals.totalExpenses, 0.0)
        assertEquals(0.0, restoredTotals.totalIncome, 0.0)
        val restoredEvCount = restoreDb.expenseDao().evidenceByExpense(restoredRows.map { it.id }).values.sumOf { it.size }
        assertTrue("Restored evidence must be preserved", restoredEvCount >= 3)

        // Merge restore again -> MUST NOT duplicate!
        val mergeRes = restoreMgr.performImport(restoredPayload, com.subhashrelangi.arctrackr.backup.ImportMode.MERGE)
        assertTrue(mergeRes.isSuccess)
        assertEquals("Repeated MERGE must not duplicate pending Unknown items", 3, restoreDb.expenseDao().getAllExpensesList().size)

        // Wrong password MUST fail cleanly!
        val wrongPw = backupMgr.parsePayload(encOut.toString("UTF-8"), "WrongPass!".toCharArray())
        assertTrue("Wrong password must fail decryption", wrongPw.isFailure)

        Log.i("PHASE18_FG_BACKUP_UNK", "success=true encBytes=${encOut.size()} restored=3 restoredEv=$restoredEvCount mergeDup=0 wrongPwRejected=true")

        restoreDb.close()
        openDbs.remove(restoreDb)
        db = openTempV12Db(restoreDbName)
        TransactionPersistenceManager.reset()
        TransactionPersistenceManager.ensureInitialized(db)
        assertEquals(3, db.expenseDao().getPendingExpensesList().count { it.type == "Unknown" })

        // 6. Resolve fg_deb -> Debit, fg_cred -> Credit, dismiss fg_dis -> tombstoned
        val rows = db.expenseDao().getAllExpensesList()
        val rowDeb = rows.single { it.notificationKey == "fg_deb" }
        val rowCred = rows.single { it.notificationKey == "fg_cred" }
        val rowDis = rows.single { it.notificationKey == "fg_dis" }
        db.expenseDao().update(rowDeb.copy(type = "Debit", categoryId = "food_dining", isPending = false))
        db.expenseDao().update(rowCred.copy(type = "Credit", categoryId = "income", isPending = false))
        db.expenseDao().deleteSelfTransferAware(rowDis.id)

        assertTrue(db.expenseDao().isSourceKeyTombstoned("fg_dis"))
        // 7. Repeated scans after resolution & dismissal -> MUST NOT duplicate or resurrect!
        for (s in listOf(smsDeb, smsCred, smsDis)) {
            TransactionPersistenceManager.processCapturedNotificationAll(s, db.expenseDao())
        }
        val finalRows = db.expenseDao().getAllExpensesList()
        assertEquals(2, finalRows.size)
        val summary = AnalyticsManager(db.expenseDao()).getAnalyticsReport(AnalyticsDateRange.ALL_TIME).summary
        assertEquals(300.0, summary.totalExpenses, 0.0)
        assertEquals(450.0, summary.totalIncome, 0.0)
        val evCount = db.expenseDao().evidenceByExpense(finalRows.map { it.id }).values.sumOf { it.size }
        assertTrue("Evidence rows must exist for resolved transactions", evCount >= 2)
        Log.i("PHASE18_FG_REVIEW", "resolvedExpenses=2 exp=300.0 inc=450.0 evidence=$evCount dismissTombstoned=true backupExportOk=${exportResult.isSuccess}")
    }

    @Test
    fun monthlyReconciliation_260MixedSyntheticMessages_onboardingExclusionAndVerifyRoom(): Unit = runBlocking {
        val dbName = "phase18_fg_260.db"
        context.deleteDatabase(dbName)
        val db = openTempV12Db(dbName)
        TransactionPersistenceManager.ensureInitialized(db)

        val anchor = istMillis(2026, Calendar.DECEMBER, 30, 22, 4)
        val start = SmsPermissionHelper.calculateThreeMonthsAgoTimestamp(anchor, ist)
        val records = mutableListOf<SmsRecord>()
        var id = 1L

        // Out-of-range boundary messages (2)
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.10.00 debited from A/c XX4821 to BeforeStart on 30/09/2026 22:03 Ref 900000000001", start - 1L))
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.20.00 debited from A/c XX4821 to AfterEnd on 30/12/2026 22:05 Ref 900000000002", anchor + 1L))

        // Sep 2026 (1 message: 1 debit 50000 paise)
        records.add(SmsRecord(id++, "VK-HDFCBK", "Paid Rs.500.00 via UPI from A/c XX4821 to Swiggy on 30/09/2026 22:04. Rem Bal 2500.25. Due date is 05 Oct.", start))

        // Oct, Nov, Dec 2026: 257 mixed messages total (grand total = 260!)
        // Per month (Oct, Nov, Dec):
        //  - 40 HDFC XX4821 confirmed debits (amt = 100 + i*10 rupees)
        //  - 10 SBI XX7788 confirmed debits (will be USER-EXCLUDED in group selection? No, include 1 bank excluded!)
        //  - 5 ICICI XX1092 confirmed income credits (amt = 1000 + i*100)
        //  - 10 OTPs (noise)
        //  - 10 Informational balance notices (noise)
        //  - 5 Failed payments (noise)
        //  - 2 Contradictory X097 Review items (30000 paise Unknown each)
        //  - 2 Date-only debits (no time, 25000 paise each)
        //  - 1 Multi-tx SMS (2 debits: 10000 + 20000 paise) -> in Oct & Nov (2 each = 85..86 msgs/mo)
        //  Wait: 40+10+5+10+10+5+2+2+1 = 85 msgs/month * 3 = 255 + 2 boundary + 1 Sep + 2 extra dup alerts = 260!
        val months = listOf(Calendar.OCTOBER to 10, Calendar.NOVEMBER to 11, Calendar.DECEMBER to 12)
        val expByMonth = mutableMapOf<String, LongArray>() // [srcMsgs, expDebCnt, expIncCnt, expDebPaise, expIncPaise, expRevCnt]
        expByMonth["2026-09"] = longArrayOf(1, 1, 0, 50000L, 0L, 0)

        for ((mCal, mNum) in months) {
            val key = "2026-%02d".format(mNum)
            var src = 0L; var debCnt = 0L; var incCnt = 0L; var debP = 0L; var incP = 0L; var revCnt = 0L
            for (i in 1..40) {
                val amt = 100 + i * 10
                val day = 1 + (i % 27)
                val ts = istMillis(2026, mCal, day, 10 + (i % 10), i % 60)
                val ref = "%d%02d%06d".format(2026, mNum, i)
                records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.$amt.00 debited from A/c XX4821 at Shop$i on %02d/%02d/2026 %02d:%02d Ref $ref Avl Bal 10000.00".format(day, mNum, 10 + (i % 10), i % 60), ts))
                src++; debCnt++; debP += amt * 100L
            }
            // User-excluded account (SBI XX7788) — intentionally excluded during group selection!
            for (i in 1..10) {
                val day = 2 + (i % 20)
                val ts = istMillis(2026, mCal, day, 12, i)
                records.add(SmsRecord(id++, "AD-SBISMS", "Rs.200.00 debited from A/c XX7788 at ExclShop$i on %02d/%02d/2026 12:%02d Ref EX%02d%04d".format(day, mNum, i, mNum, i), ts))
                src++
            }
            for (i in 1..5) {
                val amt = 1000 + i * 100
                val day = 3 + i
                val ts = istMillis(2026, mCal, day, 9, i)
                records.add(SmsRecord(id++, "AX-ICICIB", "Salary Rs.$amt.00 credited to A/c XX1092 on %02d/%02d/2026 09:%02d Ref IN%02d%04d".format(day, mNum, i, mNum, i), ts))
                src++; incCnt++; incP += amt * 100L
            }
            for (i in 1..10) {
                val ts = istMillis(2026, mCal, 5 + i, 14, i)
                records.add(SmsRecord(id++, "VK-HDFCBK", "4829%02d is your OTP for Rs.999.00 at Store. Do not share OTP.".format(i), ts))
                src++
            }
            for (i in 1..10) {
                val ts = istMillis(2026, mCal, 6 + i, 15, i)
                records.add(SmsRecord(id++, "AX-ICICIB", "Available balance in A/c XX1092 is Rs.25,000.00 as of %02d/%02d/2026.".format(6 + i, mNum), ts))
                src++
            }
            for (i in 1..5) {
                val ts = istMillis(2026, mCal, 7 + i, 16, i)
                records.add(SmsRecord(id++, "AD-SBISMS", "Payment of Rs.450.00 failed at Store. No money was debited.", ts))
                src++
            }
            for (i in 1..2) {
                val ts = istMillis(2026, mCal, 10 + i, 11, i)
                records.add(SmsRecord(id++, "VK-HDFCBK", "A/c XX4821 debited Rs.300 and credited Rs.300", ts))
                src++; revCnt++
            }
            // 2 date-only debits
            for (i in 1..2) {
                val day = 15 + i
                val ts = istMillis(2026, mCal, day, 18, i)
                records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.250.00 debited from A/c XX4821 at DateOnly$i on %02d-%02d-26 Ref DO%02d%02d".format(day, mNum, mNum, i), ts))
                src++; debCnt++; debP += 25000L
            }
            // 1 multi-tx SMS (2 debits: 100 + 200)
            val mts = istMillis(2026, mCal, 20, 17, 0)
            records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.100.00 debited from A/c XX4821 to MultiA Ref MA%02d11. Rs.200.00 debited from A/c XX4821 to MultiB Ref MB%02d22.".format(mNum, mNum), mts))
            src++; debCnt += 2; debP += 30000L

            expByMonth[key] = longArrayOf(src, debCnt, incCnt, debP, incP, revCnt)
        }
        // Add 2 duplicate alerts of Oct's first debit
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.110.00 debited from A/c XX4821 at Shop1 on 02/10/2026 11:01 Ref 202610000001 Avl Bal 10000.00", istMillis(2026, Calendar.OCTOBER, 2, 11, 2)))
        records.add(SmsRecord(id++, "VK-HDFCBK", "Rs.110.00 debited from A/c XX4821 at Shop1 on 02/10/2026 11:01 Ref 202610000001 Avl Bal 10000.00", istMillis(2026, Calendar.OCTOBER, 2, 11, 3)))
        expByMonth["2026-10"]!![0] += 2

        assertEquals("Expected exactly 260 synthetic SMS records", 260, records.size)

        val reader = InMemorySmsReader(hasPermission = true, records = records)
        val manager = HistoricalSmsImportManager(reader, db.expenseDao())
        val scan = manager.scan(start, anchor) as SmsScanResult.Success
        assertEquals(258, scan.messagesScanned) // 260 minus 2 out-of-range boundary messages

        // Exclude SBI XX7788 group intentionally!
        val selectedGroups = scan.accountGroups.filterNot { it.identity.accountSuffix == "7788" }.map { it.groupId }.toSet()
        val excludedGroups = scan.accountGroups.filter { it.identity.accountSuffix == "7788" }
        assertTrue("Expected SBI XX7788 group to be present for exclusion test", excludedGroups.isNotEmpty())

        val engine = HistoricalImportEngine(
            expenseDao = db.expenseDao(),
            importDao = db.historicalImportDao(),
            smsReader = reader,
            permissionChecker = { true },
            persistenceManager = TransactionPersistenceManager,
            initializePersistence = { TransactionPersistenceManager.ensureInitialized(db) },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        val started = engine.startImport(scan, selectedGroups, null, "ONBOARDING", launchAsync = false) as StartImportOutcome.Started
        assertEquals(HistoricalImportState.COMPLETED, started.snapshot.state)

        // Verify Room has ZERO excluded XX7788 transactions!
        val dbRows = db.expenseDao().getAllExpensesList()
        assertEquals("Excluded account XX7788 must have 0 imported rows", 0, dbRows.count { it.accountSuffix == "7788" })

        val cal = Calendar.getInstance(ist)
        fun monthOf(ms: Long): String { cal.timeInMillis = ms; return "%04d-%02d".format(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1) }

        val excludedTxCount = scan.accountGroups.filter { it.identity.accountSuffix == "7788" }.sumOf { it.transactionCount }
        Log.i("PHASE18_FG_SUMMARY", "scanned=${scan.messagesScanned} financial=${scan.financialMessages} noise=${scan.noiseMessages} nonFin=${scan.nonFinancialMessages} cands=${scan.transactionCandidatesCount} new=${scan.newTransactionsCount} dup=${scan.duplicatesCount} corr=${scan.correlationsCount} excl=$excludedTxCount sel=${started.snapshot.totalSelected} ins=${started.snapshot.insertedCount} enr=${started.snapshot.enrichedCount} pDup=${started.snapshot.duplicateCount} rev=${started.snapshot.pendingReviewCount} rej=${started.snapshot.rejectedCount} fail=${started.snapshot.failedCount} dbRows=${dbRows.size}")
        assertEquals(198, scan.financialMessages)
        assertEquals(60, scan.noiseMessages)
        assertEquals(0, scan.nonFinancialMessages)
        assertEquals(15, scan.rejectedCount)
        assertEquals(186, scan.transactionCandidatesCount)
        assertEquals(184, scan.newTransactionsCount)
        assertEquals(2, scan.duplicatesCount)
        assertEquals(2, scan.exactRepeatCount)
        assertEquals(0, scan.correlationsCount)
        val repeated = scan.scannedItems.filter { it.plannedDecision.name == "CORRELATED" }
        assertEquals(2, repeated.size)
        assertEquals(30, excludedTxCount)
        val snap = started.snapshot
        assertEquals(156, snap.totalSelected)
        assertEquals(148, snap.insertedCount)
        assertEquals(2, snap.enrichedCount)
        assertEquals(6, snap.pendingReviewCount)
        assertEquals(0, snap.duplicateCount + snap.rejectedCount + snap.updatedCount + snap.failedCount + snap.unprocessedCount)
        val saved = requireNotNull(ScanSummaryStore.getCached())
        assertEquals(2, saved.exactRepeatCount)
        assertEquals(2, saved.previewDuplicateCount)
        assertEquals(0, saved.duplicateCount)
        assertTrue(saved.isReconciled)
        assertEquals(133, dbRows.count { !it.isPending && it.type == "Debit" })
        assertEquals(15, dbRows.count { !it.isPending && it.type == "Credit" })
        val totalDebP = dbRows.filter { !it.isPending && it.type.equals("Debit", true) }.sumOf { it.amount.toPaiseOrNull() ?: 0L }
        val totalIncP = dbRows.filter { !it.isPending && it.type.equals("Credit", true) }.sumOf { it.amount.toPaiseOrNull() ?: 0L }
        assertEquals(3950000L, totalDebP)
        assertEquals(1950000L, totalIncP)
        assertEquals(154, dbRows.size)
        for ((m, exp) in expByMonth.toSortedMap()) {
            val mRows = dbRows.filter { monthOf(it.dateMillis) == m }
            val deb = mRows.filter { !it.isPending && it.type.equals("Debit", true) }
            val inc = mRows.filter { !it.isPending && it.type.equals("Credit", true) }
            val rev = mRows.filter { it.isPending }
            val debP = deb.sumOf { it.amount.toPaiseOrNull() ?: 0L }
            val incP = inc.sumOf { it.amount.toPaiseOrNull() ?: 0L }
            val diff = (debP - exp[3]) + (incP - exp[4]) + (deb.size - exp[1]) + (inc.size - exp[2]) + (rev.size - exp[5])
            val repeats = repeated.count { monthOf(it.sourceEvent.eventTimestamp) == m }
            assertEquals(if (m == "2026-10") 2 else 0, repeats)
            assertArrayEquals(exp.drop(1).toLongArray(), longArrayOf(deb.size.toLong(), inc.size.toLong(), debP, incP, rev.size.toLong()))
            Log.i("PHASE18_FG_MONTHLY", "$m,${exp[0]},${exp[1]},${deb.size},${exp[2]},${inc.size},${exp[3]},$debP,${exp[4]},$incP,${exp[5]},${rev.size},$repeats,$diff")
        }
    }
}
