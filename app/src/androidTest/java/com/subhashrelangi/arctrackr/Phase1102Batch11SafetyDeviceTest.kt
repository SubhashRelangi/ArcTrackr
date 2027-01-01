package com.subhashrelangi.arctrackr

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountEnrichment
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
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1.10.2 Batch 1.1 — Real Room v13 instrumentation tests verifying RCS-001..RCS-004:
 * - No unsafe bulk historical reassignment or source account deletion
 * - SQLite transaction rollback semantics on failures & cancellation
 * - Fail-closed dangling-account protection across all persistence paths
 * - Multi-instance concurrent repository/synchronizer/ingestion consistency with exact assertions
 */
@RunWith(AndroidJUnit4::class)
class Phase1102Batch11SafetyDeviceTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private val baseTime = 1767260000000L

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        database = AppDatabase.createInMemoryDatabase(context)
        accountRepo = KnownFinancialAccountRepository(database.knownFinancialAccountDao())
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, database.expenseDao())
        TransactionPersistenceManager.ensureInitialized(database)
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.reset()
        database.close()
    }

    private fun seedUnknown(suffix: String, count: Int): List<Int> = runBlocking {
        val unknown = KnownFinancialAccount.create(null, null, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.LOW, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(unknown)
        (0 until count).map { i ->
            database.expenseDao().insert(
                Expense(
                    amount = 100.0 + i,
                    merchant = "Hist$i",
                    type = "Debit",
                    dateMillis = baseTime - 86_400_000L * (i + 1),
                    source = "SMS_HISTORY",
                    notificationKey = "sms_hist_${suffix}_$i",
                    accountId = unknown.id,
                    accountSuffix = suffix
                )
            ).toInt()
        }
    }

    @Test
    fun d01_rcs001_room15UnknownExpensesPreservedOnNewSbiSms() = runBlocking {
        val histIds = seedUnknown("1234", 15)
        val mgr = HistoricalSmsImportManager(
            InMemorySmsReader(records = listOf(SmsRecord(101L, "AD-SBIINB", "Rs.500.00 debited from your SBI A/c XX1234 at Store Ref 111122223331", baseTime))),
            database.expenseDao(), TransactionPersistenceManager, synchronizer
        )
        mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertEquals(2, database.knownFinancialAccountDao().getCount())
        assertNotNull(database.knownFinancialAccountDao().getById("unknown_bank_account_1234"))
        assertNotNull(database.knownFinancialAccountDao().getById("sbi_bank_account_1234"))
        for (id in histIds) {
            assertEquals("unknown_bank_account_1234", database.expenseDao().getExpenseById(id)!!.accountId)
        }
        val newTx = database.expenseDao().getAllExpensesList().single { it.notificationKey == "sms_101" }
        assertEquals("sbi_bank_account_1234", newTx.accountId)
    }

    @Test
    fun d02_rcs001_roomOrderIndependenceSbiFirstVsHdfcFirst() = runBlocking {
        val sbi = SmsRecord(201L, "AD-SBIINB", "Rs.300.00 debited from your SBI A/c XX1234 at A Ref 222233334441", baseTime)
        val hdfc = SmsRecord(202L, "AD-HDFCBK", "Rs.400.00 debited from your HDFC A/c XX1234 at B Ref 222233334442", baseTime + 60_000L)

        suspend fun runCase(list: List<SmsRecord>): Map<String, String?> {
            val db = AppDatabase.createInMemoryDatabase(context)
            try {
                TransactionPersistenceManager.ensureInitialized(db)
                val repo = KnownFinancialAccountRepository(db.knownFinancialAccountDao())
                val sync = HistoricalSmsAccountRegistrySynchronizer(repo, db.expenseDao())
                val unknown = KnownFinancialAccount.create(null, null, "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.LOW, AccountSource.HISTORICAL_SMS)
                repo.upsert(unknown)
                val hIds = (0 until 5).map { i ->
                    db.expenseDao().insert(Expense(amount = 50.0 + i, merchant = "H$i", type = "Debit", dateMillis = baseTime - 10_000L * (i + 1), accountId = unknown.id, accountSuffix = "1234")).toInt()
                }
                val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = list), db.expenseDao(), TransactionPersistenceManager, sync)
                mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
                assertEquals(3, db.knownFinancialAccountDao().getCount())
                return (hIds.map { "hist_$it" to db.expenseDao().getExpenseById(it)!!.accountId } +
                    listOf("sbi" to db.expenseDao().getAllExpensesList().single { it.notificationKey == "sms_201" }.accountId,
                        "hdfc" to db.expenseDao().getAllExpensesList().single { it.notificationKey == "sms_202" }.accountId)).toMap()
            } finally {
                TransactionPersistenceManager.reset()
                db.close()
            }
        }

        val r1 = runCase(listOf(sbi, hdfc))
        val r2 = runCase(listOf(hdfc, sbi))
        assertEquals(r1, r2)
        assertTrue(r1.filterKeys { it.startsWith("hist_") }.values.all { it == "unknown_bank_account_1234" })
        assertEquals("sbi_bank_account_1234", r1["sbi"])
        assertEquals("hdfc_bank_account_1234", r1["hdfc"])
        TransactionPersistenceManager.ensureInitialized(database)
    }

    @Test
    fun d03_rcs001_roomUserConfirmedIppbAndCardSeparationPreserved() = runBlocking {
        val ippb = KnownFinancialAccount.create("ippb", "IPPB Primary", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(ippb)
        val ippbTx = database.expenseDao().insert(Expense(amount = 200.0, merchant = "Post", type = "Debit", dateMillis = baseTime - 5000L, accountId = ippb.id, accountSuffix = "4321")).toInt()

        val mgr = HistoricalSmsImportManager(
            InMemorySmsReader(
                records = listOf(
                    SmsRecord(301L, "AD-HDFCBK", "Rs.700.00 debited from your HDFC A/c XX4321 at Store Ref 333344445551", baseTime),
                    SmsRecord(302L, "AD-HDFCBK", "Rs.900.00 spent on your HDFC credit card XX4321 at Mall Ref 333344445552", baseTime + 1000L)
                )
            ),
            database.expenseDao(), TransactionPersistenceManager, synchronizer
        )
        mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertEquals(3, database.knownFinancialAccountDao().getCount())
        assertEquals("IPPB Primary", database.knownFinancialAccountDao().getById("ippb_bank_account_4321")!!.institutionName)
        assertEquals(AccountSource.USER_CONFIRMED, database.knownFinancialAccountDao().getById("ippb_bank_account_4321")!!.source)
        assertEquals("ippb_bank_account_4321", database.expenseDao().getExpenseById(ippbTx)!!.accountId)
        assertNotNull(database.knownFinancialAccountDao().getById("hdfc_bank_account_4321"))
        assertNotNull(database.knownFinancialAccountDao().getById("hdfc_card_4321"))
    }

    @Test
    fun d04_rollback_failedAccountInsertLeavesSourceAccountAndHistoricalExpensesIntact() = runBlocking {
        val histIds = seedUnknown("1234", 4)
        val realDao = database.knownFinancialAccountDao()
        val failInsertDao = object : KnownFinancialAccountDao by realDao {
            override fun insert(account: KnownFinancialAccount): Long {
                throw IllegalStateException("Injected Room insert failure")
            }
        }
        val failingSync = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(failInsertDao), database.expenseDao())
        val mgr = HistoricalSmsImportManager(
            InMemorySmsReader(records = listOf(SmsRecord(401L, "AD-SBIINB", "Rs.600.00 debited from your SBI A/c XX1234 at Store Ref 444455556661", baseTime))),
            database.expenseDao(), TransactionPersistenceManager, failingSync
        )
        mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertEquals(1, realDao.getCount())
        assertNotNull(realDao.getById("unknown_bank_account_1234"))
        assertNull(realDao.getById("sbi_bank_account_1234"))
        for (id in histIds) {
            assertEquals("unknown_bank_account_1234", database.expenseDao().getExpenseById(id)!!.accountId)
        }
        val newTx = database.expenseDao().getAllExpensesList().single { it.notificationKey == "sms_401" }
        assertEquals(600.0, newTx.amount, 0.001)
        assertNull(newTx.accountId)
    }

    @Test
    fun d05_rollback_deleteAccountFailureRollsBackExpenseUnlink() = runBlocking {
        val acct = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)
        val txId = database.expenseDao().insert(Expense(amount = 300.0, merchant = "Shop", type = "Debit", dateMillis = baseTime, accountId = acct.id, accountSuffix = "4321")).toInt()

        val realDao = database.knownFinancialAccountDao()
        val failDeleteDao = object : KnownFinancialAccountDao by realDao {
            override fun deleteById(id: String): Int {
                throw IllegalStateException("Injected delete failure")
            }
        }
        val recon = AccountReconciliationManager(database.expenseDao(), KnownFinancialAccountRepository(failDeleteDao), database)
        var failed = false
        try {
            recon.deleteAccount(acct.id)
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertNotNull("Account must remain after rolled-back delete", realDao.getById(acct.id))
        assertEquals("Expense accountId must roll back after failed delete", acct.id, database.expenseDao().getExpenseById(txId)!!.accountId)
    }

    @Test
    fun d06_rollback_cancellationDuringSyncRollsBackNewExpenseAtomically() = runBlocking {
        val realDao = database.knownFinancialAccountDao()
        val cancelDao = object : KnownFinancialAccountDao by realDao {
            override fun insert(account: KnownFinancialAccount): Long {
                throw CancellationException("Injected cancellation during account sync")
            }
        }
        val cancelSync = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(cancelDao), database.expenseDao())
        val mgr = HistoricalSmsImportManager(
            InMemorySmsReader(records = listOf(SmsRecord(601L, "AD-HDFCBK", "Rs.550.00 debited from your HDFC A/c XX4321 at Store Ref 666677778881", baseTime))),
            database.expenseDao(), TransactionPersistenceManager, cancelSync
        )
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        var cancelled = false
        try {
            mgr.importTransactions(scan)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertEquals("Cancelled inside Room transaction must roll back account", 0, realDao.getCount())
        assertEquals("Cancelled inside Room transaction must roll back expense", 0, database.expenseDao().getCount())
    }

    @Test
    fun d07_rcs003_roomStaleAndNullRepoFailClosed() = runBlocking {
        // Stale matched result for deleted account
        val deleted = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_d07_stale",
            packageName = "AD-HDFCBK",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 420.0,
            merchant = "Store",
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            accountEnrichment = AccountEnrichment(deleted.id, "hdfc", "HDFC Bank", InstrumentType.BANK_ACCOUNT),
            accountMatchResult = KnownFinancialAccountMatchResult.Matched(deleted)
        )
        val res = TransactionPersistenceManager.processValidatedCandidate(
            ValidatedTransactionCandidate(cand, ValidationState.ACCEPTABLE, EvidenceLevel.STRONG, true),
            database.expenseDao()
        ) as ExpensePersistenceResult.Inserted
        assertNull(database.expenseDao().getExpenseById(res.expense.id)!!.accountId)

        // Null repository & null matcher
        TransactionPersistenceManager.reset()
        val cand2 = cand.copy(sourceNotificationKey = "sms_d07_null")
        val res2 = TransactionPersistenceManager.processValidatedCandidate(
            ValidatedTransactionCandidate(cand2, ValidationState.ACCEPTABLE, EvidenceLevel.STRONG, true),
            database.expenseDao()
        ) as ExpensePersistenceResult.Inserted
        assertNull(database.expenseDao().getExpenseById(res2.expense.id)!!.accountId)
        TransactionPersistenceManager.ensureInitialized(database)
    }

    @Test
    fun d08_rcs004_roomSeparateRepositoryAndSynchronizerInstancesConcurrent() = runBlocking {
        val dao = database.knownFinancialAccountDao()
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val errors = AtomicInteger(0)
        val futures = (0 until threads).map {
            pool.submit {
                val repo = KnownFinancialAccountRepository(dao)
                start.await(5, TimeUnit.SECONDS)
                try {
                    repo.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.HISTORICAL_SMS))
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(0, errors.get())
        assertEquals(1, dao.getCount())
        val acct = dao.getById("hdfc_bank_account_4321")!!
        assertEquals("hdfc", acct.institutionId)
        assertEquals("4321", acct.accountSuffix)
        assertEquals(AccountSource.HISTORICAL_SMS, acct.source)
    }

    @Test
    fun d09_rcs004_roomConcurrentSmsAndLiveExactAssertions() = runBlocking {
        val body = "Rs.650.00 debited from your HDFC A/c XX4321 at Store Ref 999900001111"
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(SmsRecord(901L, "AD-HDFCBK", body, baseTime))), database.expenseDao(), TransactionPersistenceManager, synchronizer)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        val live = CapturedNotificationInfo("com.google.android.apps.messaging", "live_d09", baseTime + 500L, "AD-HDFCBK", body, category = "sms")

        val gate = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) { gate.await(); mgr.importTransactions(scan) }
        val j2 = async(Dispatchers.IO) { gate.await(); TransactionPersistenceManager.processCapturedNotification(live, database.expenseDao(), matcher) }
        val j3 = async(Dispatchers.IO) { gate.await(); mgr.importTransactions(scan) }
        gate.countDown()
        awaitAll(j1, j2, j3)

        assertEquals(1, database.expenseDao().getCount())
        assertEquals(1, database.knownFinancialAccountDao().getCount())
        val saved = database.expenseDao().getAllExpensesList().single()
        assertEquals("hdfc_bank_account_4321", saved.accountId)
        assertEquals("4321", saved.accountSuffix)
        val acct = database.knownFinancialAccountDao().getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.HISTORICAL_SMS, acct.source)
        assertEquals(IdentityConfidence.HIGH, acct.confidence)
    }

    @Test
    fun d10_diskBackedDatabaseReopenPreservesExactSafeReconciliationState() = runBlocking {
        val dbName = "test_phase1102_batch11_reopen.db"
        context.deleteDatabase(dbName)
        var diskDb = androidx.room.Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        try {
            TransactionPersistenceManager.ensureInitialized(diskDb)
            val repo = KnownFinancialAccountRepository(diskDb.knownFinancialAccountDao())
            val sync = HistoricalSmsAccountRegistrySynchronizer(repo, diskDb.expenseDao())
            val unknown = KnownFinancialAccount.create(null, null, "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.LOW, AccountSource.HISTORICAL_SMS)
            repo.upsert(unknown)
            val histId = diskDb.expenseDao().insert(
                Expense(amount = 250.0, merchant = "OldTx", type = "Debit", dateMillis = baseTime - 50_000L, accountId = unknown.id, accountSuffix = "1234")
            ).toInt()
            val mgr = HistoricalSmsImportManager(
                InMemorySmsReader(records = listOf(SmsRecord(1001L, "AD-SBIINB", "Rs.500.00 debited from your SBI A/c XX1234 at Store Ref 101020203030", baseTime))),
                diskDb.expenseDao(), TransactionPersistenceManager, sync
            )
            mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
            diskDb.close()
            TransactionPersistenceManager.reset()

            diskDb = androidx.room.Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            assertEquals(2, diskDb.knownFinancialAccountDao().getCount())
            assertNotNull(diskDb.knownFinancialAccountDao().getById("unknown_bank_account_1234"))
            assertNotNull(diskDb.knownFinancialAccountDao().getById("sbi_bank_account_1234"))
            assertEquals("unknown_bank_account_1234", diskDb.expenseDao().getExpenseById(histId)!!.accountId)
            val newTx = diskDb.expenseDao().getAllExpensesList().single { it.notificationKey == "sms_1001" }
            assertEquals("sbi_bank_account_1234", newTx.accountId)
        } finally {
            TransactionPersistenceManager.reset()
            diskDb.close()
            context.deleteDatabase(dbName)
            TransactionPersistenceManager.ensureInitialized(database)
        }
    }
}
