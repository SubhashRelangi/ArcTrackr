package com.subhashrelangi.arctrackr

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.KnownFinancialAccountMatcher
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsAccountRegistrySynchronizer
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalSmsImportManager
import com.subhashrelangi.arctrackr.engine.ingestion.SmsReadResult
import com.subhashrelangi.arctrackr.engine.ingestion.SmsReader
import com.subhashrelangi.arctrackr.engine.ingestion.SmsRecord
import com.subhashrelangi.arctrackr.engine.ingestion.SmsScanResult
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Isolated Android Room v13 integration tests for Phase 1.10.1.1 (Findings A through E).
 * Uses exclusively synthetic SMS/notification payloads and in-memory Room v13.
 */
@RunWith(AndroidJUnit4::class)
class Phase11011AccountConsistencyDeviceTest {

    private lateinit var db: AppDatabase
    private lateinit var repository: KnownFinancialAccountRepository
    private lateinit var matcher: KnownFinancialAccountMatcher
    private lateinit var synchronizer: HistoricalSmsAccountRegistrySynchronizer

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = KnownFinancialAccountRepository(db.knownFinancialAccountDao())
        matcher = KnownFinancialAccountMatcher(repository)
        synchronizer = HistoricalSmsAccountRegistrySynchronizer(repository, db.expenseDao())
        TransactionPersistenceManager.matcher = matcher
    }

    @After
    fun tearDown() {
        TransactionPersistenceManager.matcher = null
        db.close()
    }

    private class SyntheticSmsReader(private val records: List<SmsRecord>) : SmsReader {
        override fun readSms(
            startTimeMillis: Long,
            endTimeMillis: Long,
            onRecord: (SmsRecord) -> Boolean
        ): SmsReadResult {
            val filtered = records.filter { it.dateMillis in startTimeMillis..endTimeMillis }
            var count = 0
            for (r in filtered) {
                count++
                if (!onRecord(r)) return SmsReadResult.Success(count)
            }
            return SmsReadResult.Success(count)
        }
    }

    @Test
    fun findingA_endToEndHistoricalLiveAndBackfillAgreeOnOwnerSuffix() = runBlocking {
        val body = "Rs.1000 transferred to beneficiary A/c XX9999 from your A/c XX1234 Ref 1234567890"
        val sender = "AD-IPPB"
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "9999", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "1234", InstrumentType.BANK_ACCOUNT))

        val manager = HistoricalSmsImportManager(
            SyntheticSmsReader(listOf(SmsRecord(1L, sender, body, 1766600000000L))),
            db.expenseDao(),
            TransactionPersistenceManager,
            synchronizer
        )
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals("1234", scan.scannedItems.single().accountIdentity.accountSuffix)
        manager.importTransactions(scan)

        val histSaved = db.expenseDao().getAllExpensesList().single()
        assertEquals("ippb_bank_account_1234", histSaved.accountId)
        assertEquals("1234", histSaved.accountSuffix)

        // Repeat import stays idempotent
        val rescan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        manager.importTransactions(rescan)
        assertEquals(1, db.expenseDao().getCount())

        // Live notification agrees
        val liveRes = TransactionPersistenceManager.processCapturedNotificationAll(
            CapturedNotificationInfo(sender, "live_11011_a", 1766600005000L, sender, body.replace("1234567890", "2234567890"), category = "sms"),
            db.expenseDao()
        )
        val liveInserted = liveRes.single() as ExpensePersistenceResult.Inserted
        assertEquals("ippb_bank_account_1234", liveInserted.expense.accountId)
        assertEquals("1234", liveInserted.expense.accountSuffix)

        // Backfiller agrees
        val uId = db.expenseDao().insert(
            Expense(
                amount = 1000.0,
                merchant = "Beneficiary",
                type = "Debit",
                dateMillis = 1766600010000L,
                rawText = body,
                note = "Bank: IPPB",
                accountId = null,
                accountSuffix = null
            )
        ).toInt()
        val backfiller = AccountReconciliationBackfiller(db.expenseDao(), repository, matcher)
        assertEquals(AccountReconciliationBackfiller.Outcome.RECONCILED, backfiller.backfillSingleExpense(db.expenseDao().getExpenseById(uId)!!))
        val reconciled = db.expenseDao().getExpenseById(uId)!!
        assertEquals("ippb_bank_account_1234", reconciled.accountId)
        assertEquals("1234", reconciled.accountSuffix)
    }

    @Test
    fun findingB_counterpartyOnlySmsPreservesTxWithoutLinkingOrRegistering() = runBlocking {
        repository.upsert(KnownFinancialAccount.create("ippb", "IPPB", "9876", InstrumentType.BANK_ACCOUNT))
        val body = "Rs.500 transferred to beneficiary A/c XX9876 Ref 555666777888"
        val manager = HistoricalSmsImportManager(
            SyntheticSmsReader(listOf(SmsRecord(2L, "AD-IPPB", body, 1766600000000L))),
            db.expenseDao(),
            TransactionPersistenceManager,
            synchronizer
        )
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertNull(scan.scannedItems.single().accountIdentity.accountSuffix)
        manager.importTransactions(scan)

        val saved = db.expenseDao().getAllExpensesList().single()
        assertNull(saved.accountId)
        assertNull(saved.accountSuffix)
        assertEquals(1, repository.getCount()) // No extra account created
    }

    @Test
    fun findingC_contradictoryCardRepaymentDoesNotLinkWrongBank() = runBlocking {
        repository.upsert(KnownFinancialAccount.create("sbi", "SBI", "4321", InstrumentType.BANK_ACCOUNT))
        repository.upsert(KnownFinancialAccount.create("hdfc", "HDFC Bank", "4321", InstrumentType.BANK_ACCOUNT))

        val captured = CapturedNotificationInfo(
            packageName = "AD-HDFCBK",
            notificationKey = "live_11011_c",
            postTime = 1766600000000L,
            title = "AD-HDFCBK",
            text = "Rs.5000.00 debited from your SBI A/c XX4321 towards your HDFC credit card XX9999 payment",
            category = "sms"
        )
        val res = TransactionPersistenceManager.processCapturedNotificationAll(captured, db.expenseDao())
        val inserted = res.single() as ExpensePersistenceResult.Inserted
        assertNull("Contradictory card repayment must stay unlinked in Room", inserted.expense.accountId)
    }

    @Test
    fun findingD_unconfirmedWalletDoesNotCreateAccountOrDanglingLink() = runBlocking {
        val body = "Rs.500 debited from your PhonePe Wallet at Store Ref 888999000111"
        val manager = HistoricalSmsImportManager(
            SyntheticSmsReader(listOf(SmsRecord(3L, "VM-PHONEPE", body, 1766600000000L))),
            db.expenseDao(),
            TransactionPersistenceManager,
            synchronizer
        )
        val scan = manager.scan(0L, Long.MAX_VALUE) as SmsScanResult.Success
        assertEquals(IdentityConfidence.MEDIUM, scan.scannedItems.single().accountIdentity.confidence)
        manager.importTransactions(scan)

        assertEquals(0, repository.getCount())
        val saved = db.expenseDao().getAllExpensesList().single()
        assertNull("Must not persist dangling unregistered phonepe_wallet accountId", saved.accountId)
    }

    @Test
    fun findingD_userConfirmedWalletMatchesGenuineWalletClauseButNotSeparateClause() = runBlocking {
        repository.upsert(WalletProviderRegistry.createWalletAccount("phonepe", source = AccountSource.USER_CONFIRMED))

        val genuine = TransactionPersistenceManager.processCapturedNotificationAll(
            CapturedNotificationInfo(
                "VM-PHONEPE", "live_w_ok", 1766600000000L, "VM-PHONEPE",
                "Rs.250 debited from your PhonePe Wallet at Cafe Ref 111222333444", category = "sms"
            ),
            db.expenseDao()
        )
        val okExpense = (genuine.single() as ExpensePersistenceResult.Inserted).expense
        assertEquals("phonepe_wallet", okExpense.accountId)

        val unrelated = TransactionPersistenceManager.processCapturedNotificationAll(
            CapturedNotificationInfo(
                "VM-PHONEPE", "live_w_bad", 1766600010000L, "VM-PHONEPE",
                "You paid Rs.500 through UPI. Your PhonePe wallet balance is Rs.100.", category = "sms"
            ),
            db.expenseDao()
        )
        val badExpense = (unrelated.single() as ExpensePersistenceResult.Inserted).expense
        assertNull("Unrelated clause must NOT link to registered PhonePe Wallet", badExpense.accountId)
    }
}
