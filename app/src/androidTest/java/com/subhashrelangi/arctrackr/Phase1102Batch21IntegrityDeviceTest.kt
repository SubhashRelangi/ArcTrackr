package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.backup.AccountBackupDto
import com.subhashrelangi.arctrackr.backup.AccountMetadataBackupDto
import com.subhashrelangi.arctrackr.backup.ArcTrackrBackupPayload
import com.subhashrelangi.arctrackr.backup.BackupManager
import com.subhashrelangi.arctrackr.backup.BackupMetadata
import com.subhashrelangi.arctrackr.backup.BackupSerializer
import com.subhashrelangi.arctrackr.backup.BalanceObservationBackupDto
import com.subhashrelangi.arctrackr.backup.CURRENT_BACKUP_FORMAT_VERSION
import com.subhashrelangi.arctrackr.backup.ExpenseBackupDto
import com.subhashrelangi.arctrackr.backup.ImportMode
import com.subhashrelangi.arctrackr.backup.RejectedAccountBackupDto
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.BankEvidenceKind
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatchResult
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.SuffixEvidenceKind
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phase 1.10.2 Batch 2.1 — Real Room v14 disk-backed instrumentation tests
 * covering RCS-006 through RCS-010, backup merge conflicts, atomic rollback,
 * same-suffix rejection across restart, and multi-instance concurrency.
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch21IntegrityDeviceTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var recon: AccountReconciliationManager
    private lateinit var backfiller: AccountReconciliationBackfiller
    private val cleanupDbs = mutableListOf<String>()
    private val baseTime = 1767300000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = AppDatabase.createInMemoryDatabase(context)
        accountRepo = KnownFinancialAccountRepository(
            database.knownFinancialAccountDao(),
            database.rejectedFinancialAccountDao()
        )
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, database.expenseDao())
        recon = AccountReconciliationManager(database.expenseDao(), accountRepo, database)
        backfiller = AccountReconciliationBackfiller(database.expenseDao(), accountRepo, matcher, database.accountBalanceDao())
        TransactionPersistenceManager.ensureInitialized(database)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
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

    private fun hdfc(suffix: String = "1234", source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(
            institutionId = "hdfc",
            institutionName = "HDFC Bank",
            accountSuffix = suffix,
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = source
        )

    private fun ippb(suffix: String = "1234", source: AccountSource = AccountSource.USER_CONFIRMED) =
        KnownFinancialAccount.create(
            institutionId = "ippb",
            institutionName = "IPPB",
            accountSuffix = suffix,
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = source
        )

    private fun backupManager(db: AppDatabase = database) = BackupManager(
        expenseDao = db.expenseDao(),
        categoryDao = db.transactionCategoryDao(),
        accountDao = db.knownFinancialAccountDao(),
        ruleDao = db.userCategoryRuleDao(),
        aliasDao = db.merchantAliasDao(),
        budgetDao = db.budgetDao(),
        database = db
    )

    private fun interceptingDao(
        delegate: ExpenseDao,
        beforeLink: suspend (Int, String, String?) -> Unit
    ): ExpenseDao = object : ExpenseDao by delegate {
        override suspend fun linkAccountIfUnassignedAndEligible(
            id: Int,
            accountId: String,
            accountSuffix: String?,
            expectedPreviousSuffix: String?
        ): Int {
            beforeLink(id, accountId, accountSuffix)
            return delegate.linkAccountIfUnassignedAndEligible(id, accountId, accountSuffix, expectedPreviousSuffix)
        }
    }

    // =========================================================================
    // RCS-006 — Real SQLite Stale Suffix Overwrite Protection
    // =========================================================================

    @Test
    fun d21_01_sqliteStaleSuffixRaceLeavesNewSuffixAndNoObservation() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = database.expenseDao().insert(
            Expense(
                amount = 1000.0,
                merchant = "Store",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = "1234",
                rawText = "Rs.1000 debited from HDFC A/c XX1234. Avl bal Rs.5000",
                note = "Bank: HDFC Bank"
            )
        ).toInt()
        val stale = database.expenseDao().getExpenseById(txId)!!

        val racingDao = interceptingDao(database.expenseDao()) { id, _, _ ->
            database.expenseDao().updateAccountMetadata(id, null, "5678")
        }
        val racingBackfiller = AccountReconciliationBackfiller(
            racingDao, accountRepo, matcher, database.accountBalanceDao()
        )

        val outcome = racingBackfiller.backfillSingleExpense(stale)
        val row = database.expenseDao().getExpenseById(txId)!!
        val obs = database.accountBalanceDao().getObservationsForAccount(acct.id)

        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, outcome)
        assertNull(row.accountId)
        assertEquals("5678", row.accountSuffix)
        assertTrue("No balance observation may be created on skipped conditional link", obs.isEmpty())
    }

    @Test
    fun d21_02_sqliteNullSuffixChangedBeforeLinkStaysProtected() = runBlocking {
        val acct = hdfc("1234")
        accountRepo.upsert(acct)
        val txId = database.expenseDao().insert(
            Expense(
                amount = 400.0,
                merchant = "Fuel",
                type = "Debit",
                dateMillis = baseTime,
                accountId = null,
                accountSuffix = null,
                rawText = "Rs.400 debited from HDFC A/c XX1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()
        val stale = database.expenseDao().getExpenseById(txId)!!

        val racingDao = interceptingDao(database.expenseDao()) { id, _, _ ->
            database.expenseDao().updateAccountMetadata(id, null, "5678")
        }
        val racingBackfiller = AccountReconciliationBackfiller(
            racingDao, accountRepo, matcher, database.accountBalanceDao()
        )

        val outcome = racingBackfiller.backfillSingleExpense(stale)
        val row = database.expenseDao().getExpenseById(txId)!!
        assertEquals(AccountReconciliationBackfiller.Outcome.SKIPPED, outcome)
        assertNull(row.accountId)
        assertEquals("5678", row.accountSuffix)
    }

    // =========================================================================
    // RCS-007 — Backup Merge Rejection Conflicts (Real Room v14)
    // =========================================================================

    @Test
    fun d21_03_mergeBackupWithRejectionMustNotCoexistWithLocalConfirmedAccount() = runBlocking {
        val h = hdfc("1234", source = AccountSource.USER_CONFIRMED)
        accountRepo.upsert(h)
        val txId = database.expenseDao().insert(
            Expense(
                amount = 750.0,
                merchant = "Cafe",
                type = "Debit",
                dateMillis = baseTime,
                accountId = h.id,
                accountSuffix = "1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()

        val incomingPayload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 14),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = h.id,
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime - 10_000L,
                    reason = RejectedFinancialAccount.REASON_USER_REJECTED,
                    displayLabel = "HDFC Bank"
                )
            )
        )

        val result = backupManager().performImport(incomingPayload, ImportMode.MERGE)
        assertTrue(result.isSuccess)

        val activeAfter = accountRepo.getById(h.id)
        val rejectedAfter = accountRepo.isRejected(h.id)
        assertFalse(
            "Canonical identity must NEVER exist simultaneously as both active and rejected",
            activeAfter != null && rejectedAfter
        )
        assertNotNull("Local USER_CONFIRMED account must be preserved on conflicting merge", activeAfter)
        assertEquals(h.id, database.expenseDao().getExpenseById(txId)!!.accountId)
    }

    @Test
    fun d21_04_mergeBackupWithExplicitRejectionOverridesLocalInferredAccount() = runBlocking {
        val inferred = hdfc("1234", source = AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(inferred)
        val txId = database.expenseDao().insert(
            Expense(
                amount = 520.0,
                merchant = "Books",
                type = "Debit",
                dateMillis = baseTime,
                accountId = inferred.id,
                accountSuffix = "1234",
                note = "Bank: HDFC Bank"
            )
        ).toInt()

        val incomingPayload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 14),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = inferred.id,
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime + 5_000L,
                    reason = RejectedFinancialAccount.REASON_USER_REJECTED,
                    displayLabel = "HDFC Bank"
                )
            )
        )

        val result = backupManager().performImport(incomingPayload, ImportMode.MERGE)
        assertTrue(result.isSuccess)

        val activeAfter = accountRepo.getById(inferred.id)
        val rejectedAfter = accountRepo.isRejected(inferred.id)
        assertFalse(
            "Canonical identity must NEVER exist simultaneously as both active and rejected",
            activeAfter != null && rejectedAfter
        )
        assertNull("Local inferred account should yield to explicit rejection during merge", activeAfter)
        assertTrue(rejectedAfter)
        val txAfter = database.expenseDao().getExpenseById(txId)!!
        assertNull("Expense must be cleanly unlinked (no dangling reference)", txAfter.accountId)
        assertEquals("1234", txAfter.accountSuffix)
    }

    @Test
    fun d21_05_mergeBackupLocalRejectedVsIncomingActiveKeepsRejectionAndNoSiblingFallback() = runBlocking {
        val p = ippb("1234", source = AccountSource.USER_CONFIRMED)
        accountRepo.upsert(p)
        val hRej = recon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "1234", "HDFC Bank").getOrThrow()

        val incoming = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 14),
            accounts = listOf(
                AccountBackupDto.fromAccount(hdfc("1234", source = AccountSource.USER_CONFIRMED))
            ),
            transactions = listOf(
                ExpenseBackupDto.fromExpense(
                    Expense(
                        id = 101,
                        amount = 1500.0,
                        merchant = "ElectricBill",
                        type = "Debit",
                        dateMillis = baseTime,
                        accountId = hRej.id,
                        accountSuffix = "1234",
                        note = "A/c: XX1234"
                    )
                ),
                ExpenseBackupDto.fromExpense(
                    Expense(
                        id = 102,
                        amount = 350.0,
                        merchant = "UnknownBank1234",
                        type = "Debit",
                        dateMillis = baseTime + 1000L,
                        accountId = null,
                        accountSuffix = "1234",
                        note = "A/c: XX1234"
                    )
                )
            ),
            balanceObservations = listOf(
                BalanceObservationBackupDto.fromEntity(
                    AccountBalanceObservation(
                        id = "obs_hdfc_1234",
                        accountId = hRej.id,
                        balanceType = BalanceObservationType.AVAILABLE_BALANCE.name,
                        amountMinor = 99900L,
                        reliability = BalanceReliabilityState.VERIFIED.name,
                        source = "SMS_HISTORY",
                        effectiveAtMillis = baseTime,
                        observedAtMillis = baseTime,
                        timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME.name
                    )
                )
            )
        )

        val out = ByteArrayOutputStream()
        BackupSerializer.writePayload(incoming, out)
        val preview = backupManager().generateImportPreview(ByteArrayInputStream(out.toByteArray()), ImportMode.MERGE).getOrThrow()
        assertEquals("Preview must not count locally rejected account as new", 0, preview.newAccounts)

        val result = backupManager().performImport(incoming, ImportMode.MERGE)
        assertTrue(result.isSuccess)
        assertTrue(accountRepo.isRejected(hRej.id))
        assertNull(accountRepo.getById(hRej.id))
        assertNotNull(accountRepo.getById(p.id))

        val txs = database.expenseDao().getAllExpensesList()
        val bill = txs.first { it.merchant == "ElectricBill" }
        val ambig = txs.first { it.merchant == "UnknownBank1234" }
        assertNull("Rejected HDFC tx must stay unlinked", bill.accountId)
        assertNull("Suffix-only tx must NOT fall back to surviving IPPB 1234", ambig.accountId)
        assertTrue(database.accountBalanceDao().getAllObservations().isEmpty())
    }

    @Test
    fun d21_06_fullRestoreResolvesIntraBackupConflictAndLegacyAliasToRejection() = runBlocking {
        val hAlias = KnownFinancialAccount(
            id = "hdfc_bank_1234",
            institutionId = "hdfc_bank",
            institutionName = "HDFC Bank",
            accountSuffix = "1234",
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.HIGH,
            source = AccountSource.USER_CONFIRMED
        )
        val p = ippb("1234")
        val payload = ArcTrackrBackupPayload(
            metadata = BackupMetadata(formatVersion = CURRENT_BACKUP_FORMAT_VERSION, databaseSchemaVersion = 14),
            accounts = listOf(AccountBackupDto.fromAccount(hAlias), AccountBackupDto.fromAccount(p)),
            rejectedAccounts = listOf(
                RejectedAccountBackupDto(
                    id = "hdfc_bank_account_1234",
                    institutionId = "hdfc",
                    instrumentType = "BANK_ACCOUNT",
                    accountSuffix = "1234",
                    rejectedAtMillis = baseTime,
                    displayLabel = "HDFC Bank"
                )
            ),
            transactions = listOf(
                ExpenseBackupDto.fromExpense(
                    Expense(
                        id = 1,
                        amount = 600.0,
                        merchant = "AliasedTx",
                        type = "Debit",
                        dateMillis = baseTime,
                        accountId = hAlias.id,
                        accountSuffix = "1234"
                    )
                )
            )
        )

        val result = backupManager().performImport(payload, ImportMode.FULL_RESTORE)
        assertTrue(result.isSuccess)
        assertTrue(accountRepo.isRejected("hdfc_bank_account_1234"))
        assertNull("Alias active account must be excluded when canonical identity is rejected", accountRepo.getById(hAlias.id))
        assertNotNull(accountRepo.getById(p.id))
        val tx = database.expenseDao().getAllExpensesList().single()
        assertNull("Transaction linked to rejected alias must NOT fall back to IPPB 1234", tx.accountId)
    }

    // =========================================================================
    // RCS-008 & RCS-009 — Manual Creation Consistency & Persistence Across Reopen
    // =========================================================================

    @Test
    fun d21_07_manualCreateRefusedWhileRejectedThenAtomicRestorePersistsAcrossReopen() = runBlocking {
        val dbName = tempDb("batch21_restore_reopen.db")
        val db1 = openDiskDb(dbName)
        val repo1 = KnownFinancialAccountRepository(db1.knownFinancialAccountDao(), db1.rejectedFinancialAccountDao())
        val recon1 = AccountReconciliationManager(db1.expenseDao(), repo1, db1)

        val rej = recon1.rejectAccountIdentity("HDFC Bank", InstrumentType.BANK_ACCOUNT, "4321", "HDFC Bank").getOrThrow()
        assertEquals("hdfc_bank_account_4321", rej.id)

        var threw = false
        try {
            recon1.registerAccount(hdfc("4321", source = AccountSource.USER_CONFIRMED))
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertNull(repo1.getById(rej.id))
        assertTrue(repo1.isRejected(rej.id))

        val restored = recon1.restoreRejectedAccount(rej.id).getOrThrow()
        assertEquals(AccountSource.USER_CONFIRMED, restored.source)
        db1.close()

        val db2 = openDiskDb(dbName)
        val repo2 = KnownFinancialAccountRepository(db2.knownFinancialAccountDao(), db2.rejectedFinancialAccountDao())
        assertFalse(repo2.isRejected("hdfc_bank_account_4321"))
        val loaded = repo2.getById("hdfc_bank_account_4321")
        assertNotNull(loaded)
        assertEquals(AccountSource.USER_CONFIRMED, loaded!!.source)
        assertEquals(0, repo2.getRejectedCount())
        db2.close()
    }

    // =========================================================================
    // RCS-010 — Same-Suffix Rejection Across Restart & Re-import
    // =========================================================================

    @Test
    fun d21_08_sameSuffixRejectionSurvivesRestartAndBlocksBackfillInheritance() = runBlocking {
        val dbName = tempDb("batch21_same_suffix_reopen.db")
        val db1 = openDiskDb(dbName)
        val repo1 = KnownFinancialAccountRepository(db1.knownFinancialAccountDao(), db1.rejectedFinancialAccountDao())
        val recon1 = AccountReconciliationManager(db1.expenseDao(), repo1, db1)

        val h = hdfc("1234")
        val p = ippb("1234")
        repo1.upsert(h)
        repo1.upsert(p)
        val txId = db1.expenseDao().insert(
            Expense(
                amount = 1100.0,
                merchant = "RentShare",
                type = "Debit",
                dateMillis = baseTime,
                accountId = h.id,
                accountSuffix = "1234",
                note = "A/c: XX1234"
            )
        ).toInt()
        assertTrue(recon1.rejectAccount(h.id).isSuccess)
        db1.close()

        val db2 = openDiskDb(dbName)
        val repo2 = KnownFinancialAccountRepository(db2.knownFinancialAccountDao(), db2.rejectedFinancialAccountDao())
        val bf2 = AccountReconciliationBackfiller(db2.expenseDao(), repo2, KnownFinancialAccountMatcher(repo2), db2.accountBalanceDao())
        val result = bf2.backfill()
        assertEquals(0, result.reconciledCount)
        val txAfter = db2.expenseDao().getExpenseById(txId)!!
        assertNull("IPPB 1234 must NOT inherit rejected HDFC 1234 tx after restart", txAfter.accountId)
        assertEquals("1234", txAfter.accountSuffix)
        db2.close()
    }

    // =========================================================================
    // Concurrency & Multi-Instance Atomicity
    // =========================================================================

    @Test
    fun d21_09_concurrentAliasRegistrationViaSeparateRepoAndSyncInstancesCreatesSingleCanonicalAccount() = runBlocking {
        val dbName = tempDb("batch21_alias_concurrency.db")
        val db = openDiskDb(dbName)
        val latch = CountDownLatch(1)
        val variants = listOf("HDFC", "HDFC Bank", "hdfc_bank", "hdfc")

        val jobs = variants.mapIndexed { idx, alias ->
            async(Dispatchers.IO) {
                val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
                val sync = HistoricalSmsAccountRegistrySynchronizer(repo, db.expenseDao())
                latch.await()
                sync.synchronize(
                    FinancialAccountIdentity(
                        institutionId = alias,
                        institutionName = "HDFC Bank",
                        accountSuffix = "7788",
                        instrumentType = InstrumentType.BANK_ACCOUNT,
                        confidence = IdentityConfidence.HIGH,
                        evidenceSource = "BODY_AND_SENDER",
                        bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
                        suffixEvidence = SuffixEvidenceKind.OWNER_ACCOUNT_CLAUSE
                    ),
                    lifecycleOutcome = AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
                )
            }
        }
        latch.countDown()
        val results = jobs.awaitAll()
        assertTrue(results.all { it != null })
        val all = db.knownFinancialAccountDao().getAll()
        assertEquals("Alias races must converge on exactly 1 canonical account", 1, all.size)
        assertEquals("hdfc_bank_account_7788", all.single().id)
        db.close()
    }

    @Test
    fun d21_10_concurrentRejectionAndManualCreateAcrossSeparateInstancesNeverCoexist() {
        val dbName = tempDb("batch21_reject_create_race.db")
        val db = openDiskDb(dbName)
        val pool = Executors.newFixedThreadPool(4)
        try {
            repeat(10) { i ->
                val suffix = (3100 + i).toString()
                val acct = hdfc(suffix)
                val seedRepo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
                seedRepo.upsert(acct)
                val start = CountDownLatch(1)
                val f1 = pool.submit {
                    val r = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
                    val m = AccountReconciliationManager(db.expenseDao(), r, db)
                    start.await()
                    runBlocking { m.rejectAccount(acct.id) }
                }
                val f2 = pool.submit {
                    val r = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
                    val m = AccountReconciliationManager(db.expenseDao(), r, db)
                    start.await()
                    try {
                        m.registerAccountBlocking(acct)
                    } catch (_: IllegalStateException) {
                        null
                    }
                }
                start.countDown()
                f1.get(5, TimeUnit.SECONDS)
                f2.get(5, TimeUnit.SECONDS)

                val checkRepo = KnownFinancialAccountRepository(db.knownFinancialAccountDao(), db.rejectedFinancialAccountDao())
                assertFalse(
                    "Active and rejected must never coexist for suffix $suffix",
                    checkRepo.getById(acct.id) != null && checkRepo.isRejected(acct.id)
                )
            }
        } finally {
            pool.shutdownNow()
            db.close()
        }
    }

    @Test
    fun d21_11_restoreFailureInRoomTransactionRollsBackAndPreservesRejection() = runBlocking {
        val dbName = tempDb("batch21_restore_rollback.db")
        val db1 = openDiskDb(dbName)
        val baseRepo = KnownFinancialAccountRepository(db1.knownFinancialAccountDao(), db1.rejectedFinancialAccountDao())
        val baseRecon = AccountReconciliationManager(db1.expenseDao(), baseRepo, db1)
        val rej = baseRecon.rejectAccountIdentity("hdfc", InstrumentType.BANK_ACCOUNT, "8899", "HDFC Bank").getOrThrow()

        val failingAccountDao = object : com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao by db1.knownFinancialAccountDao() {
            override fun insert(account: KnownFinancialAccount): Long {
                throw RuntimeException("Injected Room failure during restore insert")
            }
        }
        val failingRepo = KnownFinancialAccountRepository(failingAccountDao, db1.rejectedFinancialAccountDao())
        val failingRecon = AccountReconciliationManager(db1.expenseDao(), failingRepo, db1)

        var threw = false
        try {
            failingRecon.restoreRejectedAccount(rej.id)
        } catch (_: RuntimeException) {
            threw = true
        }
        assertTrue("Expected injected failure to propagate", threw)
        db1.close()

        val db2 = openDiskDb(dbName)
        val checkRepo = KnownFinancialAccountRepository(db2.knownFinancialAccountDao(), db2.rejectedFinancialAccountDao())
        assertTrue("Room rollback must preserve rejection record intact", checkRepo.isRejected(rej.id))
        assertNull("Room rollback must not leave partially created active account", checkRepo.getById(rej.id))
        assertEquals(1, checkRepo.getRejectedCount())
        db2.close()
    }
}
