package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.backup.AccountBackupDto
import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.BackupSerializer
import com.subhashrelangi.arctrackr.backup.CURRENT_BACKUP_FORMAT_VERSION
import com.subhashrelangi.arctrackr.backup.ExpenseBackupDto
import com.subhashrelangi.arctrackr.backup.ImportMode
import com.subhashrelangi.arctrackr.data.BuiltInCategories
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.category.CategorySource
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.security.BackupEncryptionManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * Phase 1.7.4 — All 20 mandatory Backup & Restoration Identity tests (TSD-005 & TSD-014).
 */
class Phase17Batch2BackupIdentityTest {

    private val ist = TimeZone.getTimeZone("Asia/Kolkata")
    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var categoryDao: FakeTransactionCategoryDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var ruleDao: FakeUserCategoryRuleDao
    private lateinit var aliasDao: FakeMerchantAliasDao
    private lateinit var budgetDao: FakeBudgetDao
    private lateinit var manager: BackupManager

    private val dateOct27Midnight = Calendar.getInstance(ist).apply {
        set(2026, Calendar.OCTOBER, 27, 0, 0, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        categoryDao = FakeTransactionCategoryDao()
        accountDao = FakeKnownFinancialAccountDao()
        ruleDao = FakeUserCategoryRuleDao()
        aliasDao = FakeMerchantAliasDao()
        budgetDao = FakeBudgetDao()
        runBlocking { categoryDao.insertAll(BuiltInCategories.ALL) }
        manager = BackupManager(
            database = null,
            expenseDao = expenseDao,
            categoryDao = categoryDao,
            accountDao = accountDao,
            ruleDao = ruleDao,
            aliasDao = aliasDao,
            budgetDao = budgetDao
        )
    }

    private fun payload(txs: List<ExpenseBackupDto>, accounts: List<AccountBackupDto> = emptyList()) =
        ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 12),
            accounts = accounts,
            transactions = txs
        )

    private fun dto(
        id: Int,
        amount: Double,
        merchant: String,
        dateMillis: Long = dateOct27Midnight,
        type: String = "Debit",
        key: String = "",
        suffix: String? = "2959",
        accountId: String? = null,
        catId: String? = "transport",
        catSrc: String = CategorySource.INFERRED,
        prec: String? = TimestampPrecision.EXPLICIT_DATE_ONLY.name,
        src: String = "SMS_HISTORY",
        relType: String? = null,
        relId: String? = null,
        note: String? = null,
        evidence: List<TransactionEvidence>? = null
    ) = ExpenseBackupDto(
        id = id, amount = amount, merchant = merchant, dateMillis = dateMillis,
        type = type, notificationKey = key, source = src, accountSuffix = suffix,
        accountId = accountId, categoryId = catId, categorySource = catSrc,
        timestampSource = if (prec == TimestampPrecision.EXPLICIT_DATE_ONLY.name) "CONTENT" else null,
        timestampPrecision = prec, relationshipType = relType, relationshipId = relId,
        note = note, evidence = evidence
    )

    private fun ev(
        expId: Int,
        key: String,
        ref: String? = null,
        utr: String? = null,
        prec: String = "EXPLICIT_DATE_ONLY",
        sourceType: String = "SMS_HISTORY"
    ) =
        TransactionEvidence(
            expenseId = expId, sourceType = sourceType, sourceKey = key, provider = if (sourceType == "SMS_HISTORY") "AD-IPPB" else "com.phonepe.app",
            receivedAt = dateOct27Midnight + 3600_000L, transactionAt = dateOct27Midnight,
            timestampSource = "CONTENT", status = "SUCCESS", currency = "INR", paymentRail = "UPI",
            referenceId = ref, utr = utr, rrn = null, upiTransactionId = null, upiId = null,
            bank = "IPPB", cardSuffix = null, parserVersion = 1, timestampPrecision = prec
        )

    @Test
    fun b01_twoIdenticalApsrtcDateOnlyNoRef_bothPreserved() = runBlocking {
        val p = payload(listOf(
            dto(1, 20.0, "APSRTC", key = "sms_1", evidence = listOf(ev(1, "sms_1"))),
            dto(2, 20.0, "APSRTC", key = "sms_2", evidence = listOf(ev(2, "sms_2")))
        ))
        val res = manager.performImport(p, ImportMode.MERGE).getOrThrow()
        assertEquals(2, res.importedTransactions)
        assertEquals(2, expenseDao.getCount())
        assertEquals(40.0, expenseDao.getAllExpensesList().totalAmount(), 0.001)
        assertEquals(2, expenseDao.evidenceFor(expenseDao.getAllExpensesList().map { it.id }).size)
    }

    @Test
    fun b02_tenIdentical50PurchasesSameDate_multiplicityPreservedAndPartialOverlap() = runBlocking {
        val p10 = payload((1..10).map { i -> dto(i, 50.0, "TeaShop", key = "", suffix = "1234") })
        val first = manager.performImport(p10, ImportMode.MERGE).getOrThrow()
        assertEquals(10, first.importedTransactions)
        assertEquals(10, expenseDao.getCount())
        assertEquals(500.0, expenseDao.getAllExpensesList().totalAmount(), 0.001)

        // Restore same 10 again -> all 10 preserved, 0 added!
        val second = manager.performImport(p10, ImportMode.MERGE).getOrThrow()
        assertEquals(0, second.importedTransactions)
        assertEquals(10, second.preservedTransactions)
        assertEquals(10, expenseDao.getCount())

        // Seed only 3 existing, import 10 -> 3 preserved + 7 inserted = 10 total!
        expenseDao.clearAll()
        manager.performImport(payload((1..3).map { i -> dto(i, 50.0, "TeaShop", key = "", suffix = "1234") }), ImportMode.MERGE).getOrThrow()
        val overlap = manager.performImport(p10, ImportMode.MERGE).getOrThrow()
        assertEquals(3, overlap.preservedTransactions)
        assertEquals(7, overlap.importedTransactions)
        assertEquals(10, expenseDao.getCount())
    }

    @Test
    fun b03_identicalDetailsDifferentUtrs_bothPreserved() = runBlocking {
        val p = payload(listOf(
            dto(1, 100.0, "Store", key = "", evidence = listOf(ev(1, "sms_1", ref = "UTR111000111", utr = "UTR111000111"))),
            dto(2, 100.0, "Store", key = "", evidence = listOf(ev(2, "sms_2", ref = "UTR111000222", utr = "UTR111000222")))
        ))
        val res = manager.performImport(p, ImportMode.MERGE).getOrThrow()
        assertEquals(2, res.importedTransactions)
        assertEquals(2, expenseDao.getCount())
        assertEquals(200.0, expenseDao.getAllExpensesList().totalAmount(), 0.001)
    }

    @Test
    fun b04_b05_sameBackupRestoredTwice_andOverlappingBackups() = runBlocking {
        val pA = payload(listOf(dto(1, 100.0, "A", key = "sms_1"), dto(2, 200.0, "B", key = "sms_2")))
        val pB = payload(listOf(dto(2, 200.0, "B", key = "sms_2"), dto(3, 300.0, "C", key = "sms_3")))
        assertEquals(2, manager.performImport(pA, ImportMode.MERGE).getOrThrow().importedTransactions)
        assertEquals(0, manager.performImport(pA, ImportMode.MERGE).getOrThrow().importedTransactions)
        val overlap = manager.performImport(pB, ImportMode.MERGE).getOrThrow()
        assertEquals(1, overlap.preservedTransactions)
        assertEquals(1, overlap.importedTransactions)
        assertEquals(3, expenseDao.getCount())
        assertEquals(600.0, expenseDao.getAllExpensesList().totalAmount(), 0.001)
    }

    @Test
    fun b06_b07_b08_explicitMidnight_dateOnly_andLegacyPreV12Backup() = runBlocking {
        val legacyJson = """
            {"metadata":{"formatVersion":1,"databaseSchemaVersion":10,"exportedAt":1790000000000},
             "transactions":[
               {"id":1,"amount":100.0,"merchant":"LegacyRow","dateMillis":$dateOct27Midnight,"type":"Debit","notificationKey":"sms_leg","source":"SMS_HISTORY"},
               {"id":2,"amount":200.0,"merchant":"ExplicitMidnight","dateMillis":$dateOct27Midnight,"type":"Debit","notificationKey":"sms_mid","source":"SMS_HISTORY","timestampPrecision":"EXPLICIT_DATE_TIME","timestampSource":"CONTENT"},
               {"id":3,"amount":20.0,"merchant":"DateOnlyBus","dateMillis":$dateOct27Midnight,"type":"Debit","notificationKey":"sms_do","source":"SMS_HISTORY","timestampPrecision":"EXPLICIT_DATE_ONLY","timestampSource":"CONTENT"}
             ]}
        """.trimIndent()
        val parsed = BackupSerializer.fromJsonString(legacyJson)
        manager.performImport(parsed, ImportMode.MERGE).getOrThrow()
        assertEquals(TimestampPrecision.UNKNOWN_LEGACY.name, expenseDao.getExpenseByNotificationKey("sms_leg")!!.timestampPrecision)
        assertEquals(TimestampPrecision.EXPLICIT_DATE_TIME.name, expenseDao.getExpenseByNotificationKey("sms_mid")!!.timestampPrecision)
        assertEquals(TimestampPrecision.EXPLICIT_DATE_ONLY.name, expenseDao.getExpenseByNotificationKey("sms_do")!!.timestampPrecision)
    }

    @Test
    fun b09_differentAccountsSharingSameSuffix_notCollapsed() = runBlocking {
        val acc1 = AccountBackupDto("hdfc_bank_1234", "hdfc", "HDFC", "1234", "BANK_ACCOUNT", "HIGH", "SMS")
        val acc2 = AccountBackupDto("icici_card_1234", "icici", "ICICI", "1234", "CARD", "HIGH", "SMS")
        val p = payload(
            accounts = listOf(acc1, acc2),
            txs = listOf(
                dto(1, 500.0, "Amazon", key = "", suffix = "1234", accountId = "hdfc_bank_1234"),
                dto(2, 500.0, "Amazon", key = "", suffix = "1234", accountId = "icici_card_1234")
            )
        )
        val res = manager.performImport(p, ImportMode.MERGE).getOrThrow()
        assertEquals(2, res.importedTransactions)
        assertEquals(2, expenseDao.getCount())
        val rows = expenseDao.getAllExpensesList()
        assertEquals(setOf("hdfc_bank_1234", "icici_card_1234"), rows.mapNotNull { it.accountId }.toSet())
    }

    @Test
    fun b10_b11_b12_manualAndAuto_refundAndPurchase_selfTransfer() = runBlocking {
        val p = payload(listOf(
            dto(1, 300.0, "Cafe", key = "man-1", src = "MANUAL", suffix = null),
            dto(2, 300.0, "Cafe", key = "sms_2", src = "SMS_HISTORY", suffix = "2959"),
            dto(3, 1000.0, "Amazon", key = "sms_3", relType = TransactionRelationshipType.PURCHASE, relId = "rel-1"),
            dto(4, 1000.0, "Amazon", key = "sms_4", type = "Credit", relType = TransactionRelationshipType.REFUND, relId = "rel-1"),
            dto(5, 2000.0, "Transfer", key = "sms_5", relType = TransactionRelationshipType.SELF_TRANSFER, relId = "tr-1"),
            dto(6, 2000.0, "Transfer", key = "sms_6", type = "Credit", relType = TransactionRelationshipType.SELF_TRANSFER, relId = "tr-1")
        ))
        val res = manager.performImport(p, ImportMode.MERGE).getOrThrow()
        assertEquals(6, res.importedTransactions)
        assertEquals(6, expenseDao.getCount())
        assertEquals(2, expenseDao.getExpensesByRelationshipId("rel-1").size)
        assertEquals(2, expenseDao.getExpensesByRelationshipId("tr-1").size)
    }

    @Test
    fun b13_b14_manualCategoryPreserved_andMultipleEvidenceAttached() = runBlocking {
        expenseDao.insert(Expense(id = 1, amount = 500.0, merchant = "Swiggy", dateMillis = dateOct27Midnight,
            type = "Debit", notificationKey = "sms_sw", categoryId = "entertainment", tag = "Entertainment",
            categorySource = CategorySource.USER_ASSIGNED, timestampSource = "USER_MANUAL",
            timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME.name))
        val p = payload(listOf(
            dto(1, 500.0, "Swiggy", key = "sms_sw", catId = "food_dining", catSrc = CategorySource.INFERRED,
                dateMillis = dateOct27Midnight + 60_000L,
                evidence = listOf(ev(1, "sms_sw", ref = "431908123456"), ev(1, "pp_sw", ref = "431908123456", sourceType = "NOTIFICATION")))
        ))
        manager.performImport(p, ImportMode.MERGE).getOrThrow()
        val updated = expenseDao.getExpenseByNotificationKey("sms_sw")!!
        assertEquals("entertainment", updated.categoryId)
        assertEquals(CategorySource.USER_ASSIGNED, updated.categorySource)
        assertEquals(dateOct27Midnight, updated.dateMillis) // USER_MANUAL preserved!
        assertEquals(2, expenseDao.evidenceFor(listOf(updated.id)).size)
    }

    @Test
    fun b15_b16_corruptedBackupAndWrongPassword_noChanges() = runBlocking {
        expenseDao.insert(Expense(id = 1, amount = 100.0, merchant = "Safe", dateMillis = dateOct27Midnight, type = "Debit", notificationKey = "k1"))
        val bad = manager.generateImportPreview(ByteArrayInputStream("{broken json".toByteArray()), ImportMode.MERGE)
        assertTrue(bad.isFailure)
        val out = ByteArrayOutputStream()
        manager.exportEncryptedFullBackup(out, "CorrectPass#123".toCharArray()).getOrThrow()
        val wrong = manager.parsePayload(out.toString("UTF-8"), "WrongPass".toCharArray())
        assertTrue(wrong.isFailure)
        assertEquals(1, expenseDao.getCount())
    }

    @Test
    fun b18_b19_b20_duplicateSourceIdsWithDiffDbIds_emptyAndPopulatedRestore() = runBlocking {
        val p = payload(listOf(
            dto(10, 85.75, "Bakery", key = "sms_10"),
            dto(99, 85.75, "Bakery", key = "sms_10")
        ))
        val preview = manager.generateImportPreview(
            ByteArrayInputStream(BackupSerializer.toJsonString(p).toByteArray()), ImportMode.MERGE
        ).getOrThrow()
        assertEquals(1, preview.newTransactions)
        assertEquals(1, preview.existingTransactions)

        val actual = manager.performImport(p, ImportMode.MERGE).getOrThrow()
        assertEquals(1, actual.importedTransactions)
        assertEquals(1, actual.preservedTransactions)
        assertEquals(1, expenseDao.getCount())

        // FULL_RESTORE replaces cleanly on populated DB
        val p2 = payload(listOf(dto(1, 1409.50, "Flight", key = "sms_f")))
        val replaced = manager.performImport(p2, ImportMode.FULL_RESTORE).getOrThrow()
        assertEquals(1, replaced.importedTransactions)
        assertEquals(1, expenseDao.getCount())
        assertEquals(1409.50, expenseDao.getAllExpensesList().single().amount, 0.001)
    }

    @Test
    fun b17_interruptedRestoreFailure_propagatesFailureResult() = runBlocking {
        expenseDao.failOnInsert = true
        val res = manager.performImport(payload(listOf(dto(1, 100.0, "Fail", key = "sms_fail"))), ImportMode.MERGE)
        assertTrue(res.isFailure)
        expenseDao.failOnInsert = false
        assertEquals(0, expenseDao.getCount())
    }
}
