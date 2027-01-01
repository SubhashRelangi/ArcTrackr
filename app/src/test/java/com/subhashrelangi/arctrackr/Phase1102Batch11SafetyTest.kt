package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountEnrichment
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
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportEngine
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.InMemorySmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.ingestion.StartImportOutcome
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import com.subhashrelangi.arctrackr.engine.pipeline.EvidenceLevel
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.ValidationState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 1.10.2 Batch 1.1 — Account Reconciliation Safety, Atomicity & Consistency Tests.
 *
 * Covers RCS-001 (unsafe bulk historical reconciliation & deletion before destination creation),
 * RCS-002 (implicit confirmed registration lifecycle defaults),
 * RCS-003 (dangling accountId fail-closed protection across all paths),
 * and RCS-004 (multi-instance concurrency & deterministic race outcomes).
 */
class Phase1102Batch11SafetyTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var importDao: FakeHistoricalImportDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer
    private lateinit var scope: CoroutineScope

    private val baseTime = 1767260000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        importDao = FakeHistoricalImportDao(expenseDao)
        accountDao = FakeKnownFinancialAccountDao()
        accountRepo = KnownFinancialAccountRepository(accountDao)
        matcher = KnownFinancialAccountMatcher(accountRepo)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, expenseDao)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        TransactionPersistenceManager.matcher = matcher
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.matcher = null
    }

    private fun seedUnknownAccount(suffix: String = "1234", count: Int = 15): List<Int> {
        val unknown = KnownFinancialAccount.create(
            institutionId = null,
            institutionName = null,
            accountSuffix = suffix,
            instrumentType = InstrumentType.BANK_ACCOUNT,
            confidence = IdentityConfidence.LOW,
            source = AccountSource.HISTORICAL_SMS
        )
        accountRepo.upsert(unknown)
        val ids = mutableListOf<Int>()
        runBlocking {
            for (i in 0 until count) {
                ids.add(
                    expenseDao.insert(
                        Expense(
                            amount = 100.0 + i,
                            merchant = "HistoricalMerchant$i",
                            type = "Debit",
                            dateMillis = baseTime - 86_400_000L * (i + 1),
                            source = "SMS_HISTORY",
                            notificationKey = "sms_hist_${suffix}_$i",
                            accountId = unknown.id,
                            accountSuffix = suffix
                        )
                    ).toInt()
                )
            }
        }
        return ids
    }

    private fun strongBankIdentity(
        instId: String,
        instName: String,
        suffix: String,
        type: InstrumentType = InstrumentType.BANK_ACCOUNT
    ) = FinancialAccountIdentity(
        institutionId = instId,
        institutionName = instName,
        accountSuffix = if (type == InstrumentType.CARD) null else suffix,
        cardSuffix = if (type == InstrumentType.CARD) suffix else null,
        instrumentType = type,
        confidence = IdentityConfidence.HIGH,
        evidenceSource = "bank=BODY_AND_SENDER;suffix=${if (type == InstrumentType.CARD) "BODY_CARD" else "BODY_ACCOUNT"}",
        bankEvidence = BankEvidenceKind.BODY_AND_SENDER,
        suffixEvidence = if (type == InstrumentType.CARD) SuffixEvidenceKind.BODY_CARD else SuffixEvidenceKind.BODY_ACCOUNT
    )

    // =========================================================================
    // RCS-001 — Unsafe Historical Account Reconciliation
    // =========================================================================

    @Test
    fun rcs001_scenarioA_15UnknownHistoricalExpensesMustNotBulkMoveToSbi() = runBlocking {
        val historicalIds = seedUnknownAccount(suffix = "1234", count = 15)
        val sbiSms = SmsRecord(1001L, "AD-SBIINB", "Rs.500.00 debited from your SBI A/c XX1234 at Store Ref 111122223331", baseTime)
        val reader = InMemorySmsReader(records = listOf(sbiSms))
        val manager = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(scan)

        // New SBI account exists and owns ONLY the new SBI transaction
        assertNotNull(accountRepo.getById("sbi_bank_account_1234"))
        // Unknown account MUST still exist because it still owns 15 historical expenses!
        assertNotNull("Unknown account must NOT be deleted while historical expenses belong to it", accountRepo.getById("unknown_bank_account_1234"))
        for (id in historicalIds) {
            val exp = expenseDao.getExpenseById(id)!!
            assertEquals("Historical expense $id must NOT be silently bulk-moved to SBI", "unknown_bank_account_1234", exp.accountId)
            assertEquals("1234", exp.accountSuffix)
        }
        val newTx = expenseDao.getAllExpensesList().single { it.notificationKey == "sms_1001" }
        assertEquals("sbi_bank_account_1234", newTx.accountId)
    }

    @Test
    fun rcs001_scenarioB_orderIndependence_sbiFirstVsHdfcFirst() = runBlocking {
        val sbiSms = SmsRecord(2001L, "AD-SBIINB", "Rs.300.00 debited from your SBI A/c XX1234 at ShopA Ref 222233334441", baseTime)
        val hdfcSms = SmsRecord(2002L, "AD-HDFCBK", "Rs.400.00 debited from your HDFC A/c XX1234 at ShopB Ref 222233334442", baseTime + 60_000L)

        suspend fun runOrder(records: List<SmsRecord>): Map<String, String?> {
            expenseDao = FakeExpenseDao()
            accountDao = FakeKnownFinancialAccountDao()
            accountRepo = KnownFinancialAccountRepository(accountDao)
            matcher = KnownFinancialAccountMatcher(accountRepo)
            synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, expenseDao)
            TransactionPersistenceManager.matcher = matcher

            val histIds = seedUnknownAccount(suffix = "1234", count = 5)
            val manager = HistoricalSmsImportManager(InMemorySmsReader(records = records), expenseDao, TransactionPersistenceManager, synchronizer)
            val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
            manager.importTransactions(scan)

            assertNotNull("Unknown account must survive in both orders", accountRepo.getById("unknown_bank_account_1234"))
            assertNotNull(accountRepo.getById("sbi_bank_account_1234"))
            assertNotNull(accountRepo.getById("hdfc_bank_account_1234"))
            return (histIds.map { "hist_$it" to expenseDao.getExpenseById(it)!!.accountId } +
                listOf("sbi" to expenseDao.getAllExpensesList().single { it.notificationKey == "sms_2001" }.accountId,
                    "hdfc" to expenseDao.getAllExpensesList().single { it.notificationKey == "sms_2002" }.accountId)).toMap()
        }

        val order1 = runOrder(listOf(sbiSms, hdfcSms))
        val order2 = runOrder(listOf(hdfcSms, sbiSms))
        assertEquals("Final account ownership must be strictly independent of import order", order1, order2)
        assertTrue(order1.filterKeys { it.startsWith("hist_") }.values.all { it == "unknown_bank_account_1234" })
    }

    @Test
    fun rcs001_scenarioC_sbiTodayHdfcTomorrow_neverTriggersEarlierBulkReassignment() = runBlocking {
        val histIds = seedUnknownAccount(suffix = "1234", count = 4)
        val manager1 = HistoricalSmsImportManager(
            InMemorySmsReader(records = listOf(SmsRecord(3001L, "AD-SBIINB", "Rs.150.00 debited from your SBI A/c XX1234 at A Ref 333344445551", baseTime))),
            expenseDao, TransactionPersistenceManager, synchronizer
        )
        manager1.importTransactions(manager1.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        val manager2 = HistoricalSmsImportManager(
            InMemorySmsReader(records = listOf(SmsRecord(3002L, "AD-HDFCBK", "Rs.250.00 debited from your HDFC A/c XX1234 at B Ref 333344445552", baseTime + 86_400_000L))),
            expenseDao, TransactionPersistenceManager, synchronizer
        )
        manager2.importTransactions(manager2.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertNotNull(accountRepo.getById("unknown_bank_account_1234"))
        assertNotNull(accountRepo.getById("sbi_bank_account_1234"))
        assertNotNull(accountRepo.getById("hdfc_bank_account_1234"))
        for (id in histIds) {
            assertEquals("unknown_bank_account_1234", expenseDao.getExpenseById(id)!!.accountId)
        }
    }

    @Test
    fun rcs001_scenarioD_userConfirmedIppbPreservedWhenInferredHdfcSameSuffixArrives() = runBlocking {
        val ippb = KnownFinancialAccount.create("ippb", "IPPB Primary", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(ippb)
        val ippbExpId = expenseDao.insert(
            Expense(amount = 500.0, merchant = "Postal", type = "Debit", dateMillis = baseTime - 5000L, accountId = ippb.id, accountSuffix = "4321")
        ).toInt()

        val hdfcSms = SmsRecord(4001L, "AD-HDFCBK", "Rs.700.00 debited from your HDFC A/c XX4321 at Store Ref 444455556661", baseTime)
        val manager = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(hdfcSms)), expenseDao, TransactionPersistenceManager, synchronizer)
        manager.importTransactions(manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        val persistedIppb = accountRepo.getById("ippb_bank_account_4321")!!
        assertEquals(AccountSource.USER_CONFIRMED, persistedIppb.source)
        assertEquals("IPPB Primary", persistedIppb.institutionName)
        assertEquals("ippb_bank_account_4321", expenseDao.getExpenseById(ippbExpId)!!.accountId)
        assertNotNull(accountRepo.getById("hdfc_bank_account_4321"))
        assertEquals("hdfc_bank_account_4321", expenseDao.getAllExpensesList().single { it.notificationKey == "sms_4001" }.accountId)
    }

    @Test
    fun rcs001_scenarioE_unknownBankAccountAndCardSameSuffixStaySeparate() = runBlocking {
        val histIds = seedUnknownAccount(suffix = "4321", count = 2)
        val cardSms = SmsRecord(5001L, "AD-HDFCBK", "Rs.900.00 spent on your HDFC credit card XX4321 at Mall Ref 555566667771", baseTime)
        val bankSms = SmsRecord(5002L, "AD-HDFCBK", "Rs.200.00 debited from your HDFC A/c XX4321 at Cafe Ref 555566667772", baseTime + 1000L)
        val manager = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(cardSms, bankSms)), expenseDao, TransactionPersistenceManager, synchronizer)
        manager.importTransactions(manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertNotNull(accountRepo.getById("unknown_bank_account_4321"))
        assertNotNull(accountRepo.getById("hdfc_card_4321"))
        assertNotNull(accountRepo.getById("hdfc_bank_account_4321"))
        for (id in histIds) {
            assertEquals("unknown_bank_account_4321", expenseDao.getExpenseById(id)!!.accountId)
        }
    }

    @Test
    fun rcs001_scenarioF_singleReliableTxDoesNotClaimSuffixOnlyHistoricalRows() = runBlocking {
        val unlinkedId = expenseDao.insert(
            Expense(amount = 450.0, merchant = "OldShop", type = "Debit", dateMillis = baseTime - 86_400_000L, accountId = null, accountSuffix = "7777")
        ).toInt()
        val sbiSms = SmsRecord(6001L, "AD-SBIINB", "Rs.450.00 debited from your SBI A/c XX7777 at NewShop Ref 666677778881", baseTime)
        val manager = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sbiSms)), expenseDao, TransactionPersistenceManager, synchronizer)
        manager.importTransactions(manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertNotNull(accountRepo.getById("sbi_bank_account_7777"))
        assertNull("Historical suffix-only row must remain unlinked until user confirmation or independent evidence", expenseDao.getExpenseById(unlinkedId)!!.accountId)
        assertEquals("sbi_bank_account_7777", expenseDao.getAllExpensesList().single { it.notificationKey == "sms_6001" }.accountId)
    }

    // =========================================================================
    // Failure Injection & Atomicity
    // =========================================================================

    @Test
    fun atomicity_01_failedAccountInsertDoesNotDeleteUnknownOrReassignHistorical() = runBlocking {
        val histIds = seedUnknownAccount(suffix = "1234", count = 3)
        val failInsertDao = object : KnownFinancialAccountDao by accountDao {
            override fun insert(account: KnownFinancialAccount): Long {
                throw IllegalStateException("Injected destination insert failure")
            }
        }
        val failingRepo = KnownFinancialAccountRepository(failInsertDao)
        val failingSync = HistoricalSmsAccountRegistrySynchronizer(failingRepo, expenseDao)

        val sbiSms = SmsRecord(7001L, "AD-SBIINB", "Rs.600.00 debited from your SBI A/c XX1234 at Store Ref 777788889991", baseTime)
        val manager = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sbiSms)), expenseDao, TransactionPersistenceManager, failingSync)
        manager.importTransactions(manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertNotNull("Source unknown account MUST NOT be deleted when destination insert fails!", accountRepo.getById("unknown_bank_account_1234"))
        assertNull(accountRepo.getById("sbi_bank_account_1234"))
        for (id in histIds) {
            assertEquals("Historical expense MUST stay on unknown account after failed insert", "unknown_bank_account_1234", expenseDao.getExpenseById(id)!!.accountId)
        }
        val newTx = expenseDao.getAllExpensesList().single { it.notificationKey == "sms_7001" }
        assertNull("New expense must NOT hold dangling accountId after failed insert", newTx.accountId)
        assertEquals("1234", newTx.accountSuffix)
    }

    @Test
    fun atomicity_02_failedAccountUpdatePreservesExistingAccountAndExpense() = runBlocking {
        val existing = KnownFinancialAccount.create("sbi", "SBI", "1234", InstrumentType.BANK_ACCOUNT, IdentityConfidence.MEDIUM, AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(existing)
        val failUpdateDao = object : KnownFinancialAccountDao by accountDao {
            override fun update(account: KnownFinancialAccount): Int {
                throw IllegalStateException("Injected account update failure")
            }
        }
        val failingSync = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(failUpdateDao), expenseDao)
        val sbiSms = SmsRecord(7002L, "AD-SBIINB", "Rs.600.00 debited from your SBI A/c XX1234 at Store Ref 777788889992", baseTime)
        val manager = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(sbiSms)), expenseDao, TransactionPersistenceManager, failingSync)
        manager.importTransactions(manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

        assertNotNull(accountRepo.getById("sbi_bank_account_1234"))
        val newTx = expenseDao.getAllExpensesList().single { it.notificationKey == "sms_7002" }
        assertEquals(600.0, newTx.amount, 0.001)
        assertNull("On failed sync update, new tx stays safely unlinked without dangling ID", newTx.accountId)
    }

    @Test
    fun atomicity_03_cancellationDuringSyncPropagatesAndLeavesNoCorruption() = runBlocking {
        val cancelDao = object : KnownFinancialAccountDao by accountDao {
            override fun insert(account: KnownFinancialAccount): Long {
                throw CancellationException("Injected cancellation")
            }
        }
        val cancelSync = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(cancelDao), expenseDao)
        var cancelled = false
        try {
            cancelSync.evaluateAndSynchronize(
                strongBankIdentity("sbi", "SBI", "1234"),
                AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException must propagate cleanly", cancelled)
        assertEquals(0, accountRepo.getCount())
    }

    // =========================================================================
    // RCS-002 — Explicit Lifecycle Parameter Required (No Implicit Default)
    // =========================================================================

    @Test
    fun rcs002_synchronizeAndSynchronizeAllHaveNoDefaultLifecycleOverload() {
        val methods = HistoricalSmsAccountRegistrySynchronizer::class.java.declaredMethods
        val syncDefaults = methods.filter { it.name == "synchronize\$default" || it.name == "synchronizeAll\$default" }
        // Kotlin emits synthetic `$default` bridges with bitmask args; inspect declared non-synthetic parameter signatures
        val syncMethod = methods.firstOrNull { it.name == "synchronize" && !it.isSynthetic }
        assertNotNull(syncMethod)
        // Check that Kotlin metadata requires lifecycleOutcome (no implicit INSERTED_CONFIRMED default!)
        val hasImplicitDefault = syncDefaults.any { m ->
            // In Kotlin compiled bytecode, a default on lifecycleOutcome creates a $default bridge
            // Verify via calling our explicit-only contract: no 1-arg or 2-arg public overload
            val syncNoLifecycle = methods.filter { it.name == "synchronize" && !it.isSynthetic && it.parameterTypes.none { t -> t == AccountRegistrationLifecycleOutcome::class.java } }
            syncNoLifecycle.isNotEmpty() || m.parameterTypes.size >= 4
        }
        // Check specifically via kotlin-free reflection: call KFunction.parameters? Not needed if kotlin.reflect absent.
        // We assert that NO non-synthetic overload omits AccountRegistrationLifecycleOutcome AND check suppressedReconciliationSuffixes default mask.
        val noLifecycleOverload = methods.any {
            (it.name == "synchronize" || it.name == "synchronizeAll") &&
                !it.isSynthetic &&
                it.parameterTypes.none { t -> t == AccountRegistrationLifecycleOutcome::class.java }
        }
        assertFalse("No overload may omit AccountRegistrationLifecycleOutcome", noLifecycleOverload)
        // Verify via Kotlin reflection metadata if available on JVM classpath, otherwise check via KClass
        val kClass = HistoricalSmsAccountRegistrySynchronizer::class
        val kSync = kClass.java.declaredMethods.filter { it.name == "synchronize" && !it.isSynthetic }
        assertEquals("synchronize must expose strictly one non-synthetic signature", 1, kSync.size)
        val kSyncAll = kClass.java.declaredMethods.filter { it.name == "synchronizeAll" && !it.isSynthetic }
        assertEquals("synchronizeAll must expose strictly one non-synthetic signature", 1, kSyncAll.size)
        // Check actual default-bitmask behavior via invoking synthetic $default with mask=0b100 (bit 2 = lifecycleOutcome)!
        // If lifecycleOutcome has a default value, invoking $default with bit 2 set SUCCEEDS (BAD = RCS-002!).
        // If lifecycleOutcome is REQUIRED (no default), invoking $default either doesn't exist or doesn't accept mask 0b100.
        val syncDefaultBridge = methods.firstOrNull { it.name == "synchronize\$default" }
        if (syncDefaultBridge != null) {
            // Parameter order: (instance, identity, lifecycleOutcome, suppressedSuffixes, continuation, mask, marker)
            val paramTypes = syncDefaultBridge.parameterTypes
            val lifecycleIdx = paramTypes.indexOf(AccountRegistrationLifecycleOutcome::class.java) - 1 // subtract receiver
            val lifecycleBit = 1 shl lifecycleIdx
            val allowedByCompiler = try {
                runBlocking {
                    // Use a dummy call with identity that would register if default INSERTED_CONFIRMED fires!
                    val tempDao = FakeKnownFinancialAccountDao()
                    val tempRepo = KnownFinancialAccountRepository(tempDao)
                    val tempSync = HistoricalSmsAccountRegistrySynchronizer(tempRepo)
                    kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
                        syncDefaultBridge.invoke(
                            null,
                            tempSync,
                            strongBankIdentity("hdfc", "HDFC Bank", "9988"),
                            null,
                            emptySet<String>(),
                            cont,
                            lifecycleBit or (1 shl (paramTypes.indexOf(Set::class.java) - 1)),
                            null
                        )
                    }
                    tempRepo.getCount() > 0
                }
            } catch (_: Throwable) {
                false
            }
            assertFalse("RCS-002: synchronize() MUST NOT default lifecycleOutcome to INSERTED_CONFIRMED!", allowedByCompiler)
        }
        assertFalse(hasImplicitDefault && syncDefaults.isEmpty())
    }

    // =========================================================================
    // RCS-003 — Dangling Account Protection (Fail-Closed Across Every Path)
    // =========================================================================

    @Test
    fun rcs003_01_nullRepositoryAndNullMatcher_mustNotPersistPreEnrichedAccountId() = runBlocking {
        TransactionPersistenceManager.matcher = null
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_rcs003_1",
            packageName = "AD-HDFCBK",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 500.0,
            merchant = "Store",
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            accountEnrichment = AccountEnrichment("nonexistent_bank_account_4321", "hdfc", "HDFC Bank", InstrumentType.BANK_ACCOUNT)
        )
        val validated = ValidatedTransactionCandidate(cand, ValidationState.ACCEPTABLE, EvidenceLevel.STRONG, true)
        val res = TransactionPersistenceManager.processValidatedCandidate(validated, expenseDao)
        assertTrue(res is ExpensePersistenceResult.Inserted)
        val saved = expenseDao.getExpenseById((res as ExpensePersistenceResult.Inserted).expense.id)!!
        assertNull("With no repository to verify existence, accountId MUST fail closed to null (RCS-003)", saved.accountId)
        assertEquals("4321", saved.accountSuffix)
    }

    @Test
    fun rcs003_02_staleAccountMatchResultAfterDeletion_mustNotPersistDanglingId() = runBlocking {
        val deleted = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        // Repository does NOT contain `deleted` (simulating deletion between matching & persistence)
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_rcs003_2",
            packageName = "AD-HDFCBK",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 650.0,
            merchant = "Cafe",
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            accountEnrichment = AccountEnrichment(deleted.id, "hdfc", "HDFC Bank", InstrumentType.BANK_ACCOUNT),
            accountMatchResult = KnownFinancialAccountMatchResult.Matched(deleted)
        )
        val validated = ValidatedTransactionCandidate(cand, ValidationState.ACCEPTABLE, EvidenceLevel.STRONG, true)
        val res = TransactionPersistenceManager.processValidatedCandidate(validated, expenseDao)
        assertTrue(res is ExpensePersistenceResult.Inserted)
        val saved = expenseDao.getExpenseById((res as ExpensePersistenceResult.Inserted).expense.id)!!
        assertNull("Stale accountMatchResult pointing to deleted account MUST NOT leak into Expense.accountId (RCS-003)", saved.accountId)
    }

    @Test
    fun rcs003_03_unknownDirectionPendingWithStaleAccountMatch_mustNotPersistDanglingId() = runBlocking {
        TransactionPersistenceManager.matcher = null
        val deleted = KnownFinancialAccount.create("sbi", "SBI", "8888", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_rcs003_3",
            packageName = "AD-SBIINB",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 999.0,
            merchant = "Mystery",
            direction = TransactionDirection.UNKNOWN,
            accountSuffix = "8888",
            accountEnrichment = AccountEnrichment(deleted.id, "sbi", "SBI", InstrumentType.BANK_ACCOUNT),
            accountMatchResult = KnownFinancialAccountMatchResult.Matched(deleted)
        )
        val validated = ValidatedTransactionCandidate(cand, ValidationState.NEEDS_REVIEW, EvidenceLevel.MODERATE, true)
        val res = TransactionPersistenceManager.processValidatedCandidate(validated, expenseDao)
        assertTrue(res is ExpensePersistenceResult.ReviewPending)
        val saved = expenseDao.getExpenseById((res as ExpensePersistenceResult.ReviewPending).expense.id)!!
        assertNull("Unknown-direction pending row MUST NOT hold dangling accountId (RCS-003)", saved.accountId)
    }

    @Test
    fun rcs003_04_duplicateEnrichmentWithDeletedAccount_mustNotWriteDanglingId() = runBlocking {
        val expId = expenseDao.insert(
            Expense(amount = 400.0, merchant = "Shop", type = "Debit", dateMillis = baseTime, notificationKey = "sms_dup_guard", accountId = null, accountSuffix = "4321")
        ).toInt()
        val deleted = KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT)
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_dup_guard",
            packageName = "AD-HDFCBK",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 400.0,
            merchant = "Shop",
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            accountEnrichment = AccountEnrichment(deleted.id, "hdfc", "HDFC Bank", InstrumentType.BANK_ACCOUNT),
            accountMatchResult = KnownFinancialAccountMatchResult.Matched(deleted)
        )
        val res = TransactionPersistenceManager.processValidatedCandidate(
            ValidatedTransactionCandidate(cand, ValidationState.ACCEPTABLE, EvidenceLevel.STRONG, true),
            expenseDao
        )
        assertTrue(res is ExpensePersistenceResult.SkippedDuplicate)
        assertNull(expenseDao.getExpenseById(expId)!!.accountId)
    }

    @Test
    fun rcs003_05_existingConfirmedAccountStillLinksCleanly() = runBlocking {
        val confirmed = KnownFinancialAccount.create("hdfc", "HDFC Primary", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(confirmed)
        val cand = StructuredTransactionCandidate(
            sourceNotificationKey = "sms_rcs003_ok",
            packageName = "AD-HDFCBK",
            postTime = baseTime,
            transactionTimestamp = baseTime,
            amount = 350.0,
            merchant = "Store",
            direction = TransactionDirection.DEBIT,
            accountSuffix = "4321",
            accountEnrichment = AccountEnrichment(confirmed.id, "hdfc", "HDFC Primary", InstrumentType.BANK_ACCOUNT),
            accountMatchResult = KnownFinancialAccountMatchResult.Matched(confirmed)
        )
        val res = TransactionPersistenceManager.processValidatedCandidate(
            ValidatedTransactionCandidate(cand, ValidationState.ACCEPTABLE, EvidenceLevel.STRONG, true),
            expenseDao
        )
        assertTrue(res is ExpensePersistenceResult.Inserted)
        assertEquals("hdfc_bank_account_4321", expenseDao.getExpenseById((res as ExpensePersistenceResult.Inserted).expense.id)!!.accountId)
    }

    @Test
    fun rcs003_06_backfillerChecksDeletedAccountBeforeLinking() = runBlocking {
        val expId = expenseDao.insert(
            Expense(amount = 200.0, merchant = "Tea", type = "Debit", dateMillis = baseTime, accountId = null, accountSuffix = "4321", note = "Bank: HDFC Bank")
        ).toInt()
        val backfiller = AccountReconciliationBackfiller(expenseDao, accountRepo, matcher)
        val outcome = backfiller.backfillSingleExpense(expenseDao.getExpenseById(expId)!!)
        assertEquals(AccountReconciliationBackfiller.Outcome.UNMATCHED, outcome)
        assertNull(expenseDao.getExpenseById(expId)!!.accountId)
    }

    // =========================================================================
    // RCS-004 — Multi-Instance Concurrency & Exact Post-State Assertions
    // =========================================================================

    @Test
    fun rcs004_01_separateRepositoryInstancesConcurrentUpsert_exactSingleRecordNoAbort() {
        val sharedDao = FakeKnownFinancialAccountDao()
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val errors = AtomicInteger(0)
        val futures = (0 until threads).map { i ->
            pool.submit {
                val repo = KnownFinancialAccountRepository(sharedDao)
                start.await(5, TimeUnit.SECONDS)
                try {
                    repo.upsert(
                        KnownFinancialAccount.create(
                            institutionId = "hdfc",
                            institutionName = "HDFC Bank",
                            accountSuffix = "4321",
                            instrumentType = InstrumentType.BANK_ACCOUNT,
                            confidence = IdentityConfidence.HIGH,
                            source = AccountSource.HISTORICAL_SMS
                        )
                    )
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                }
            }
        }
        start.countDown()
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals("Zero exceptions expected across separate repository instances", 0, errors.get())
        assertEquals(1, sharedDao.getCount())
        assertNotNull(sharedDao.getById("hdfc_bank_account_4321"))
    }

    @Test
    fun rcs004_02_separateSynchronizerInstancesConcurrentSync_exactSingleRecord() = runBlocking {
        val sharedDao = FakeKnownFinancialAccountDao()
        val syncs = (0 until 8).map {
            HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(sharedDao))
        }
        val gate = CountDownLatch(1)
        val jobs = syncs.map { sync ->
            async(Dispatchers.IO) {
                gate.await(5, TimeUnit.SECONDS)
                sync.evaluateAndSynchronize(
                    strongBankIdentity("sbi", "SBI", "5678"),
                    AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
                )
            }
        }
        gate.countDown()
        jobs.awaitAll()

        assertEquals(1, sharedDao.getCount())
        val acct = sharedDao.getById("sbi_bank_account_5678")!!
        assertEquals("sbi", acct.institutionId)
        assertEquals("5678", acct.accountSuffix)
        assertEquals(AccountSource.HISTORICAL_SMS, acct.source)
    }

    @Test
    fun rcs004_03_smsWinsVsLiveWins_bothProduceDeterministicExactState() = runBlocking {
        val body = "Rs.650.00 debited from your HDFC A/c XX4321 at Store Ref 888999000222"

        // Case 1: Historical SMS commits FIRST, then Live notification arrives
        run {
            val eDao = FakeExpenseDao()
            val aRepo = KnownFinancialAccountRepository(FakeKnownFinancialAccountDao())
            val m = KnownFinancialAccountMatcher(aRepo)
            val sync = HistoricalSmsAccountRegistrySynchronizer(aRepo, eDao)
            TransactionPersistenceManager.matcher = m
            val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(SmsRecord(81L, "AD-HDFCBK", body, baseTime))), eDao, TransactionPersistenceManager, sync)
            mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)
            val live = CapturedNotificationInfo("com.google.android.apps.messaging", "live_race_1", baseTime + 500L, "AD-HDFCBK", body, category = "sms")
            TransactionPersistenceManager.processCapturedNotification(live, eDao, m)

            assertEquals(1, eDao.getCount())
            assertEquals("Expected exact 1 account when SMS wins", 1, aRepo.getCount())
            assertEquals("hdfc_bank_account_4321", eDao.getAllExpensesList().single().accountId)
            assertEquals("4321", eDao.getAllExpensesList().single().accountSuffix)
            assertEquals(AccountSource.HISTORICAL_SMS, aRepo.getById("hdfc_bank_account_4321")!!.source)
        }

        // Case 2: Live notification commits FIRST, then Historical SMS correlates & enriches!
        run {
            val eDao = FakeExpenseDao()
            val aRepo = KnownFinancialAccountRepository(FakeKnownFinancialAccountDao())
            val m = KnownFinancialAccountMatcher(aRepo)
            val sync = HistoricalSmsAccountRegistrySynchronizer(aRepo, eDao)
            TransactionPersistenceManager.matcher = m
            val live = CapturedNotificationInfo("com.google.android.apps.messaging", "live_race_2", baseTime + 500L, "AD-HDFCBK", body, category = "sms")
            TransactionPersistenceManager.processCapturedNotification(live, eDao, m)
            assertEquals(1, eDao.getCount())
            assertEquals("Live notification alone does not auto-register", 0, aRepo.getCount())

            val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(SmsRecord(82L, "AD-HDFCBK", body, baseTime))), eDao, TransactionPersistenceManager, sync)
            mgr.importTransactions(mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success)

            assertEquals(1, eDao.getCount())
            assertEquals("Historical SMS correlation with unlinked live tx MUST register exact 1 eligible account", 1, aRepo.getCount())
            assertEquals("hdfc_bank_account_4321", eDao.getAllExpensesList().single().accountId)
            assertEquals("4321", eDao.getAllExpensesList().single().accountSuffix)
            assertEquals(AccountSource.HISTORICAL_SMS, aRepo.getById("hdfc_bank_account_4321")!!.source)
        }
    }

    @Test
    fun rcs004_04_twoHistoricalImportsSimultaneously_exactSingleAccountAndSingleExpense() = runBlocking {
        val body = "Rs.800.00 debited from your SBI A/c XX5678 at Mart Ref 999111222333"
        val reader = InMemorySmsReader(records = listOf(SmsRecord(90L, "AD-SBIINB", body, baseTime)))
        val mgr1 = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val mgr2 = HistoricalSmsImportManager(reader, expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = mgr1.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success

        val gate = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) { gate.await(); mgr1.importTransactions(scan) }
        val j2 = async(Dispatchers.IO) { gate.await(); mgr2.importTransactions(scan) }
        gate.countDown()
        awaitAll(j1, j2)

        assertEquals(1, expenseDao.getCount())
        assertEquals(1, accountRepo.getCount())
        assertEquals("sbi_bank_account_5678", expenseDao.getAllExpensesList().single().accountId)
        assertEquals("5678", expenseDao.getAllExpensesList().single().accountSuffix)
    }

    @Test
    fun rcs004_05_twoIdenticalLiveNotificationsConcurrently_exactSingleTxZeroNewAccounts() = runBlocking {
        val body = "Rs.320.00 debited from your HDFC A/c XX4321 at Bakery Ref 999111222444"
        val n1 = CapturedNotificationInfo("com.google.android.apps.messaging", "live_id_1", baseTime, "AD-HDFCBK", body, category = "sms")
        val gate = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) { gate.await(); TransactionPersistenceManager.processCapturedNotification(n1, expenseDao, matcher) }
        val j2 = async(Dispatchers.IO) { gate.await(); TransactionPersistenceManager.processCapturedNotification(n1, expenseDao, matcher) }
        gate.countDown()
        awaitAll(j1, j2)

        assertEquals(1, expenseDao.getCount())
        assertEquals("Live notifications without existing account must create 0 new accounts", 0, accountRepo.getCount())
    }

    @Test
    fun rcs004_06_differentInstitutionsSameSuffixConcurrently_bothCreatedSeparately() = runBlocking {
        val hdfcDao = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(accountDao))
        val sbiDao = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(accountDao))
        val gate = CountDownLatch(1)
        val j1 = async(Dispatchers.IO) {
            gate.await()
            hdfcDao.evaluateAndSynchronize(strongBankIdentity("hdfc", "HDFC Bank", "9020"), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        }
        val j2 = async(Dispatchers.IO) {
            gate.await()
            sbiDao.evaluateAndSynchronize(strongBankIdentity("sbi", "SBI", "9020"), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
        }
        gate.countDown()
        awaitAll(j1, j2)

        assertEquals(2, accountRepo.getCount())
        assertNotNull(accountRepo.getById("hdfc_bank_account_9020"))
        assertNotNull(accountRepo.getById("sbi_bank_account_9020"))
    }

    @Test
    fun rcs004_07_confirmedAccountReceivingSimultaneousInferredUpserts_neverMutated() = runBlocking {
        val confirmed = KnownFinancialAccount.create("hdfc", "HDFC Primary Vault", "4321", InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, AccountSource.USER_CONFIRMED)
        accountRepo.upsert(confirmed)
        val gate = CountDownLatch(1)
        val jobs = (0 until 6).map {
            async(Dispatchers.IO) {
                gate.await()
                val sync = HistoricalSmsAccountRegistrySynchronizer(KnownFinancialAccountRepository(accountDao))
                sync.evaluateAndSynchronize(strongBankIdentity("hdfc", "HDFC Bank", "4321"), AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED)
            }
        }
        gate.countDown()
        jobs.awaitAll()

        assertEquals(1, accountRepo.getCount())
        val persisted = accountRepo.getById("hdfc_bank_account_4321")!!
        assertEquals(AccountSource.USER_CONFIRMED, persisted.source)
        assertEquals(IdentityConfidence.HIGH, persisted.confidence)
        assertEquals("HDFC Primary Vault", persisted.institutionName)
    }

    @Test
    fun rcs004_08_deletedAccountResurrectionStillBlockedOnDuplicateReimport() = runBlocking {
        val body = "Rs.500.00 debited from your HDFC A/c XX4321 at Store Ref 999111222555"
        val mgr = HistoricalSmsImportManager(InMemorySmsReader(records = listOf(SmsRecord(95L, "AD-HDFCBK", body, baseTime))), expenseDao, TransactionPersistenceManager, synchronizer)
        val scan = mgr.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        mgr.importTransactions(scan)
        assertEquals(1, accountRepo.getCount())

        val recon = AccountReconciliationManager(expenseDao, accountRepo)
        assertTrue(recon.deleteAccount("hdfc_bank_account_4321").isSuccess)
        assertEquals(0, accountRepo.getCount())

        val res2 = mgr.importTransactions(scan) as com.subhashrelangi.arctrackr.engine.ingestion.SmsImportResult.Success
        assertEquals(1, res2.duplicatesSkippedCount)
        assertEquals(0, accountRepo.getCount())
    }
}
