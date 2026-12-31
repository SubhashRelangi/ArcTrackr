package com.subhashrelangi.arctrackr

import android.content.Context
import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.AccountBackupDto
import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.BackupSerializer
import com.subhashrelangi.arctrackr.backup.CURRENT_BACKUP_FORMAT_VERSION
import com.subhashrelangi.arctrackr.backup.ExpenseBackupDto
import com.subhashrelangi.arctrackr.backup.ImportMode
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BuiltInCategories
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.7 Batch 2 — Android 15 SQLite Runtime Verification:
 * - Atomic rollback on mid-restore SQLite failure
 * - EXPLAIN QUERY PLAN index verification for transaction_evidence reference lookups
 * - Collision-aware backup merge & preview parity + exact paise self-transfer deletion
 * - 250-candidate historical import benchmark (duration, DB/WAL size, heap delta)
 */
@RunWith(AndroidJUnit4::class)
class Phase17Batch2DeviceTest {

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
        context.deleteDatabase(name)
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
    fun realSqlite_backupAtomicRollback_onInterruptedRestore(): Unit = runBlocking {
        val db = openTempV12Db("phase17b2_rollback.db")
        db.transactionCategoryDao().insertAll(BuiltInCategories.ALL)
        db.knownFinancialAccountDao().insert(
            KnownFinancialAccount("hdfc_4821", "hdfc", "HDFC", "4821", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH)
        )
        db.expenseDao().insert(
            Expense(id = 10, amount = 450.0, merchant = "ExistingA", dateMillis = istMillis(2026, Calendar.OCTOBER, 27, 10, 0),
                type = "Debit", notificationKey = "sms_a", accountId = "hdfc_4821", accountSuffix = "4821")
        )
        db.expenseDao().insert(
            Expense(id = 11, amount = 750.0, merchant = "ExistingB", dateMillis = istMillis(2026, Calendar.OCTOBER, 28, 12, 0),
                type = "Debit", notificationKey = "sms_b", accountId = "hdfc_4821", accountSuffix = "4821")
        )

        // Real SQLite BEFORE INSERT trigger simulating mid-restore failure AFTER clearAll() & row 1 insert.
        db.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_mid_restore BEFORE INSERT ON expenses
            WHEN NEW.merchant = 'TRIGGER_FAIL'
            BEGIN
                SELECT RAISE(ABORT, 'simulated_mid_restore_failure');
            END;
            """.trimIndent()
        )

        val backupManager = BackupManager(
            database = db,
            expenseDao = db.expenseDao(),
            categoryDao = db.transactionCategoryDao(),
            accountDao = db.knownFinancialAccountDao(),
            ruleDao = db.userCategoryRuleDao(),
            aliasDao = db.merchantAliasDao(),
            budgetDao = db.budgetDao()
        )

        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 12),
            accounts = listOf(AccountBackupDto("icici_1092", "icici", "ICICI", "1092", "BANK_ACCOUNT", "HIGH", "SMS")),
            transactions = listOf(
                ExpenseBackupDto(id = 1, amount = 100.0, merchant = "FirstOk", dateMillis = istMillis(2026, Calendar.NOVEMBER, 1, 9, 0),
                    type = "Debit", notificationKey = "sms_new1", accountId = "icici_1092", accountSuffix = "1092"),
                ExpenseBackupDto(id = 2, amount = 200.0, merchant = "TRIGGER_FAIL", dateMillis = istMillis(2026, Calendar.NOVEMBER, 2, 9, 0),
                    type = "Debit", notificationKey = "sms_new2", accountId = "icici_1092", accountSuffix = "1092")
            )
        )

        val result = backupManager.performImport(payload, ImportMode.FULL_RESTORE)
        assertTrue("Expected failure from SQLite trigger, got $result", result.isFailure)

        // Verify complete atomic rollback: original 2 expenses & original account preserved intact!
        val remaining = db.expenseDao().getAllExpensesList()
        assertEquals(2, remaining.size)
        assertEquals(setOf("ExistingA", "ExistingB"), remaining.map { it.merchant }.toSet())
        assertEquals(1200.0, remaining.totalAmount(), 0.001)
        assertEquals(listOf("hdfc_4821"), db.knownFinancialAccountDao().getAll().map { it.id })
        Log.i("PHASE17B2_ROLLBACK", "rolledBack=true expenses=${remaining.size} total=${remaining.totalAmount()}")
    }

    @Test
    fun realSqlite_explainQueryPlan_usesEvidenceReferenceIndices(): Unit = runBlocking {
        val db = openTempV12Db("phase17b2_eqp.db")
        val sqlDb = db.openHelper.writableDatabase
        val now = istMillis(2026, Calendar.NOVEMBER, 10, 12, 0)
        // Seed 120 synthetic rows so SQLite planner considers real cardinality.
        for (i in 1..120) {
            val id = db.expenseDao().insert(
                Expense(amount = 100.0 + i, merchant = "M$i", dateMillis = now + i * 1000L,
                    type = "Debit", notificationKey = "sms_eqp_$i")
            ).toInt()
            db.expenseDao().saveEvidence(
                TransactionEvidence(
                    expenseId = id, sourceType = "SMS_HISTORY", sourceKey = "sms_eqp_$i",
                    provider = "VK-HDFCBK", receivedAt = now + i * 1000L, transactionAt = now + i * 1000L,
                    timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
                    referenceId = "REF00000$i", utr = "UTR00000$i", rrn = "RRN00000$i",
                    upiTransactionId = "UPI00000$i", upiId = null, bank = "HDFC", cardSuffix = null,
                    parserVersion = 1, timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME.name
                )
            )
        }

        val planLines = mutableListOf<String>()
        sqlDb.query(
            """
            EXPLAIN QUERY PLAN
            SELECT * FROM expenses WHERE id IN (
                SELECT expenseId FROM transaction_evidence
                WHERE referenceId IN ('REF0000050') OR upiTransactionId IN ('REF0000050')
                   OR utr IN ('REF0000050') OR rrn IN ('REF0000050')
            )
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                planLines.add("${c.getInt(0)}|${c.getInt(1)}|${c.getString(3)}")
            }
        }
        val joined = planLines.joinToString(" ;; ")
        Log.i("PHASE17B2_EQP", "plan=$joined")
        assertTrue("Expected index search on transaction_evidence, got: $joined",
            joined.contains("index_transaction_evidence_referenceId") &&
                joined.contains("index_transaction_evidence_upiTransactionId") &&
                joined.contains("index_transaction_evidence_utr") &&
                joined.contains("index_transaction_evidence_rrn"))
        // Also verify functional lookup returns exactly row 50
        val found = db.expenseDao().paymentsByReference(listOf("REF0000050"))
        assertEquals(1, found.size)
        assertEquals("M50", found.single().merchant)
    }

    @Test
    fun realSqlite_backupMergeParityAndExactPaiseSelfTransferDelete(): Unit = runBlocking {
        val db = openTempV12Db("phase17b2_parity.db")
        db.transactionCategoryDao().insertAll(BuiltInCategories.ALL)
        val manager = BackupManager(
            database = db,
            expenseDao = db.expenseDao(),
            categoryDao = db.transactionCategoryDao(),
            accountDao = db.knownFinancialAccountDao(),
            ruleDao = db.userCategoryRuleDao(),
            aliasDao = db.merchantAliasDao(),
            budgetDao = db.budgetDao()
        )
        val oct27 = istMillis(2026, Calendar.OCTOBER, 27, 0, 0)
        val p = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 12),
            accounts = listOf(
                AccountBackupDto("hdfc_bank_1234", "hdfc", "HDFC", "1234", "BANK_ACCOUNT", "HIGH", "SMS"),
                AccountBackupDto("icici_card_1234", "icici", "ICICI", "1234", "CARD", "HIGH", "SMS")
            ),
            transactions = listOf(
                ExpenseBackupDto(1, 20.0, "APSRTC", oct27, "Debit", "sms_1", source = "SMS_HISTORY", accountId = "hdfc_bank_1234", accountSuffix = "1234", timestampPrecision = "EXPLICIT_DATE_ONLY"),
                ExpenseBackupDto(2, 20.0, "APSRTC", oct27, "Debit", "sms_2", source = "SMS_HISTORY", accountId = "hdfc_bank_1234", accountSuffix = "1234", timestampPrecision = "EXPLICIT_DATE_ONLY"),
                ExpenseBackupDto(3, 500.0, "Amazon", oct27, "Debit", "", source = "SMS_HISTORY", accountId = "icici_card_1234", accountSuffix = "1234", timestampPrecision = "EXPLICIT_DATE_ONLY"),
                ExpenseBackupDto(10, 85.75, "Bakery", oct27, "Debit", "sms_10", source = "SMS_HISTORY", accountId = "hdfc_bank_1234", accountSuffix = "1234"),
                ExpenseBackupDto(99, 85.75, "Bakery", oct27, "Debit", "sms_10", source = "SMS_HISTORY", accountId = "hdfc_bank_1234", accountSuffix = "1234")
            )
        )
        val json = BackupSerializer.toJsonString(p)
        val preview = manager.generateImportPreview(ByteArrayInputStream(json.toByteArray()), ImportMode.MERGE).getOrThrow()
        assertEquals(4, preview.newTransactions)
        assertEquals(1, preview.existingTransactions)
        val summary = manager.performImport(p, ImportMode.MERGE).getOrThrow()
        assertEquals(preview.newTransactions, summary.importedTransactions)
        assertEquals(preview.existingTransactions, summary.preservedTransactions)
        assertEquals(4, db.expenseDao().getCount())

        // Exact minor-unit self-transfer delete check: ₹100.00 matches Credit ₹100.00, NOT Credit ₹100.01!
        val t = istMillis(2026, Calendar.NOVEMBER, 5, 10, 0)
        val dId = db.expenseDao().insert(
            Expense(amount = 100.00, merchant = "Self", dateMillis = t, type = "Debit", notificationKey = "st_d",
                relationshipType = TransactionRelationshipType.SELF_TRANSFER, relationshipId = "st_rel")
        ).toInt()
        db.expenseDao().insert(
            Expense(amount = 100.01, merchant = "Self", dateMillis = t, type = "Credit", notificationKey = "st_c_diff",
                relationshipType = TransactionRelationshipType.SELF_TRANSFER, relationshipId = "st_rel")
        )
        db.expenseDao().insert(
            Expense(amount = 100.00, merchant = "Self", dateMillis = t, type = "Credit", notificationKey = "st_c_exact",
                relationshipType = TransactionRelationshipType.SELF_TRANSFER, relationshipId = "st_rel")
        )
        db.expenseDao().deleteSelfTransferAware(dId)
        assertEquals(null, db.expenseDao().getExpenseByNotificationKey("st_d"))
        assertEquals(null, db.expenseDao().getExpenseByNotificationKey("st_c_exact")!!.relationshipId)
        assertEquals("st_rel", db.expenseDao().getExpenseByNotificationKey("st_c_diff")!!.relationshipId)
        Log.i("PHASE17B2_PARITY", "previewNew=${preview.newTransactions} actualNew=${summary.importedTransactions} stExactPaise=true")
    }

    @Test
    fun realSqlite_benchmark_250Candidates(): Unit = runBlocking {
        val db = openTempV12Db("phase17b2_bench250.db")
        TransactionPersistenceManager.ensureInitialized(db)
        val records = ArrayList<SmsRecord>(250)
        var id = 9001L
        records.add(SmsRecord(id++, "AD-IPPB", "A/C X2959 Debit Rs.100.00 for UPI to SepStart on 30/09/2026 00:00 Ref 510000000001", istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0)))
        for (i in 0 until 249) {
            val (month, mNum, addr, acct) = when (i % 3) {
                0 -> Quad(Calendar.OCTOBER, 10, "AD-IPPB", "X2959")
                1 -> Quad(Calendar.NOVEMBER, 11, "VK-HDFCBK", "XX4821")
                else -> Quad(Calendar.DECEMBER, 12, "AX-ICICIB", "XX1092")
            }
            val day = 1 + (i % 28)
            val hh = 8 + (i % 14)
            val mm = i % 60
            val ds = String.format("%02d/%02d/2026 %02d:%02d", day, mNum, hh, mm)
            val body = "A/C $acct Debit Rs.${150 + i}.00 for UPI to BenchM$i on $ds Ref ${610000000000L + i}"
            records.add(SmsRecord(id++, addr, body, istMillis(2026, month, day, hh, mm)))
        }
        val reader = InMemorySmsReader(true, records)
        val rt = Runtime.getRuntime()
        val heapBefore = (rt.totalMemory() - rt.freeMemory())
        val t0 = System.nanoTime()
        val scan = HistoricalSmsImportManager(reader, db.expenseDao(), TransactionPersistenceManager)
            .scan(istMillis(2026, Calendar.SEPTEMBER, 30, 0, 0), istMillis(2026, Calendar.DECEMBER, 30, 23, 59)) as SmsScanResult.Success
        val engine = HistoricalImportEngine(db.expenseDao(), db.historicalImportDao(), reader, { true }, scope = CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val out = engine.startImport(scan, null, null, launchAsync = false) as StartImportOutcome.Started
        val durationMs = (System.nanoTime() - t0) / 1_000_000L
        val heapAfter = (rt.totalMemory() - rt.freeMemory())
        val dbFile = context.getDatabasePath("phase17b2_bench250.db")
        val walFile = File("${dbFile.absolutePath}-wal")
        Log.i(
            "PHASE17B2_BENCH",
            "selected=${scan.scannedItems.size} inserted=${out.snapshot.insertedCount} state=${out.snapshot.state} " +
                "durationMs=$durationMs dbBytes=${dbFile.length()} walBytes=${if (walFile.exists()) walFile.length() else 0L} " +
                "heapDeltaBytes=${heapAfter - heapBefore}"
        )
        assertEquals(250, scan.scannedItems.size)
        assertEquals(HistoricalImportState.COMPLETED, out.snapshot.state)
        assertEquals(250, out.snapshot.insertedCount)
        assertEquals(0, out.snapshot.failedCount)
        assertEquals(250, db.expenseDao().getCount())
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
