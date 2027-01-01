package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountConflictKind
import com.subhashrelangi.arctrackr.engine.account.AccountManagementErrorCode
import com.subhashrelangi.arctrackr.engine.account.AccountManagementException
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.ReconciliationReason
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.finance.BalanceRecoveryOutcome
import com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
import com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase 1.10.3 Batch 1 — Comprehensive JVM unit tests for:
 * - F103-001 (whitespace-only evidence cleanup)
 * - F103-002 (typed BalanceRecoveryOutcome classification)
 * - Account ownership confirmation, rejection preview/gate, restoration, rename, identity correction
 * - Conflict detection, transaction reconciliation classification, bulk reassignment previews
 * - Account-level exact paise summaries (zero linked != zero balance, unknown != confirmed zero)
 */
class Phase1103Batch1OwnershipTest {

    private lateinit var expenseDao: FakeExpenseDao
    private lateinit var accountDao: FakeKnownFinancialAccountDao
    private lateinit var rejectedDao: FakeRejectedFinancialAccountDao
    private lateinit var balDao: FakeAccountBalanceDao
    private lateinit var accountRepo: KnownFinancialAccountRepository
    private lateinit var reconMgr: AccountReconciliationManager
    private lateinit var service: AccountOwnershipService

    private val decMillis = 1765500000000L

    @Before
    fun setUp() {
        expenseDao = FakeExpenseDao()
        accountDao = FakeKnownFinancialAccountDao()
        rejectedDao = FakeRejectedFinancialAccountDao()
        balDao = FakeAccountBalanceDao()
        expenseDao.linkedAccountDaoForConditionalChecks = accountDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        balDao.linkedExpenseDaoForConditionalChecks = expenseDao
        balDao.linkedAccountDaoForConditionalChecks = accountDao
        balDao.linkedRejectedDaoForConditionalChecks = rejectedDao
        accountRepo = KnownFinancialAccountRepository(accountDao, rejectedDao)
        reconMgr = AccountReconciliationManager(expenseDao, accountRepo, accountBalanceDao = balDao)
        service = AccountOwnershipService(expenseDao, accountRepo, reconMgr, balDao)
    }

    private fun bank(id: String, name: String, suffix: String, source: AccountSource = AccountSource.HISTORICAL_SMS) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    // --- F103-001: Whitespace-only rawText ---

    @Test
    fun f103001_whitespaceVariantsCleanedUpAndManualPreserved() = runBlocking {
        val acct = bank("sbi", "SBI", "1111", AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)
        val blanks = listOf("", "   ", "\t\t", "\n\r\n", " \t \n ", "\u00A0\u2003")
        val ids = blanks.mapIndexed { idx, _ ->
            expenseDao.insert(
                Expense(amount = 100.0, merchant = "W$idx", type = "Debit", dateMillis = decMillis + idx,
                    notificationKey = "ws_$idx", accountId = acct.id, accountSuffix = "1111",
                    source = "SMS_HISTORY", rawText = "SBI A/c XX1111 debited Rs.100. Avl Bal Rs.${2000 + idx}.00.")
            ).toInt()
        }
        balDao.insertObservationIgnore(
            AccountBalanceObservation(
                id = "manual_ws", accountId = acct.id, amountMinor = 400_000L,
                balanceType = BalanceObservationType.MANUAL_CORRECTION.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "mws", transactionId = ids[0],
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )
        val mgr = HistoricalBalanceRecoveryManager(expenseDao, balDao, accountRepo)
        assertEquals(blanks.size, mgr.recoverAll().newObservationsRecovered)

        blanks.forEachIndexed { idx, ws ->
            expenseDao.update(expenseDao.getExpenseById(ids[idx])!!.copy(rawText = ws))
        }
        mgr.recoverAll()
        val surviving = balDao.getObservationsForAccount(acct.id)
        assertEquals("Only manual observation must survive whitespace rawText", 1, surviving.size)
        assertEquals("manual_ws", surviving.single().id)
    }

    // --- F103-002: Typed BalanceRecoveryOutcome ---

    @Test
    fun f103002_typedRecoveryOutcomeDistinguishesNoOpFromRetryableFailure() = runBlocking {
        val acct = bank("ippb", "IPPB", "2222", AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)

        val noBalTx = expenseDao.insert(
            Expense(amount = 50.0, merchant = "Tea", type = "Debit", dateMillis = decMillis,
                notificationKey = "t_nb", accountId = acct.id, accountSuffix = "2222",
                source = "SMS_HISTORY", rawText = "IPPB A/c XX2222 debited Rs.50 at Tea.")
        ).toInt()
        val oNoBal = AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
            balDao, acct, expenseDao.getExpenseById(noBalTx)!!, accountRepo
        )
        assertEquals(BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.NO_BALANCE_EVIDENCE), oNoBal)

        val validTx = expenseDao.insert(
            Expense(amount = 50.0, merchant = "Mart", type = "Debit", dateMillis = decMillis + 1000L,
                notificationKey = "t_ok", accountId = acct.id, accountSuffix = "2222",
                source = "SMS_HISTORY", rawText = "IPPB A/c XX2222 debited Rs.50. Avl Bal Rs.1,500.00.")
        ).toInt()
        val oRec = AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
            balDao, acct, expenseDao.getExpenseById(validTx)!!, accountRepo
        )
        assertEquals(BalanceRecoveryOutcome.Recovered(1), oRec)

        val oDup = AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
            balDao, acct, expenseDao.getExpenseById(validTx)!!, accountRepo
        )
        assertEquals(BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.ALREADY_CURRENT), oDup)

        val failingDao = object : AccountBalanceDao by balDao {
            override suspend fun insertObservationIfEligible(
                id: String, accountId: String, amountMinor: Long, balanceType: String,
                reliability: String, source: String, sourceKey: String?, transactionId: Int,
                effectiveAtMillis: Long, observedAtMillis: Long, timestampPrecision: String,
                reconciliationState: String, discrepancyMinor: Long?, note: String?,
                expectedRawText: String, expectedInstrumentType: String,
                expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
                expectedInstitutionId: String?, expectedAccountSuffix: String,
                expectedCanonicalInstitutionId: String?, expectedExpenseAccountSuffix: String?,
                expectedTimestampPrecision: String?, expectedSource: String?
            ): Long = throw RuntimeException("Transient IO")
        }
        val txFail = expenseDao.insert(
            Expense(amount = 50.0, merchant = "Fail", type = "Debit", dateMillis = decMillis + 2000L,
                notificationKey = "t_fail", accountId = acct.id, accountSuffix = "2222",
                source = "SMS_HISTORY", rawText = "IPPB A/c XX2222 debited Rs.50. Avl Bal Rs.1,400.00.")
        ).toInt()
        val oFail = AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
            failingDao, acct, expenseDao.getExpenseById(txFail)!!, accountRepo
        )
        assertTrue(oFail is BalanceRecoveryOutcome.RetryableFailure)
        assertEquals(BalanceRecoveryOutcome.RetryableFailureReason.DATABASE_FAILURE, (oFail as BalanceRecoveryOutcome.RetryableFailure).reason)
    }

    @Test(expected = CancellationException::class)
    fun f103002_cancellationPropagatesFromDetailedRecovery(): Unit = runBlocking {
        val acct = bank("ippb", "IPPB", "2222", AccountSource.USER_CONFIRMED)
        accountRepo.upsert(acct)
        val txId = expenseDao.insert(
            Expense(amount = 50.0, merchant = "Cancel", type = "Debit", dateMillis = decMillis,
                notificationKey = "t_can", accountId = acct.id, accountSuffix = "2222",
                source = "SMS_HISTORY", rawText = "IPPB A/c XX2222 debited Rs.50. Avl Bal Rs.1,400.00.")
        ).toInt()
        val cancellingDao = object : AccountBalanceDao by balDao {
            override suspend fun insertObservationIfEligible(
                id: String, accountId: String, amountMinor: Long, balanceType: String,
                reliability: String, source: String, sourceKey: String?, transactionId: Int,
                effectiveAtMillis: Long, observedAtMillis: Long, timestampPrecision: String,
                reconciliationState: String, discrepancyMinor: Long?, note: String?,
                expectedRawText: String, expectedInstrumentType: String,
                expectedType: String, expectedDateMillis: Long, expectedNotificationKey: String?,
                expectedInstitutionId: String?, expectedAccountSuffix: String,
                expectedCanonicalInstitutionId: String?, expectedExpenseAccountSuffix: String?,
                expectedTimestampPrecision: String?, expectedSource: String?
            ): Long = throw CancellationException("cancelled")
        }
        AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
            cancellingDao, acct, expenseDao.getExpenseById(txId)!!, accountRepo
        )
    }

    // --- A. Ownership Confirmation, Rejection Gate, Rename, Restoration ---

    @Test
    fun ownership_confirmIsIdempotentAndProtectedAgainstDowngrade() = runBlocking {
        val detected = bank("apgb", "APGBank", "9020", AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(detected)
        val c1 = service.confirmAccountOwnership(detected.id)
        assertTrue(c1.isSuccess)
        assertEquals(AccountSource.USER_CONFIRMED, c1.getOrThrow().source)
        val ts1 = c1.getOrThrow().updatedAt

        val c2 = service.confirmAccountOwnership(detected.id)
        assertTrue(c2.isSuccess)
        assertEquals(ts1, c2.getOrThrow().updatedAt)

        // Inferred upsert cannot downgrade confirmed account.
        val afterInferred = accountRepo.upsert(detected.copy(confidence = IdentityConfidence.LOW, source = AccountSource.LIVE_NOTIFICATION))
        assertEquals(AccountSource.USER_CONFIRMED, afterInferred.source)
        assertEquals(IdentityConfidence.HIGH, afterInferred.confidence)
    }

    @Test
    fun ownership_rejectRequiresManualDataConfirmationAndDetectsStalePreview() = runBlocking {
        val acct = bank("hdfc", "HDFC Bank", "9020", AccountSource.HISTORICAL_SMS)
        accountRepo.upsert(acct)
        expenseDao.insert(
            Expense(amount = 500.0, merchant = "Shop", type = "Debit", dateMillis = decMillis,
                notificationKey = "rj_1", accountId = acct.id, accountSuffix = "9020", source = "SMS_HISTORY")
        )
        balDao.insertObservationIgnore(
            AccountBalanceObservation(
                id = "m_rj", accountId = acct.id, amountMinor = 1_000_000L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name, source = "MANUAL",
                sourceKey = "m_rj", transactionId = null,
                effectiveAtMillis = decMillis, observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )

        val preview = service.previewRejectionImpact(acct.id).getOrThrow()
        assertEquals(1, preview.linkedTransactionCount)
        assertEquals(1, preview.affectedManualBalanceCount)
        assertTrue(preview.requiresManualDataConfirmation)

        // Blocked without explicit manual confirmation
        val blocked = service.rejectAccountWithPreview(acct.id, expectedPreview = preview, confirmManualDataRemoval = false)
        assertTrue(blocked.isFailure)
        assertEquals(AccountManagementErrorCode.MANUAL_DATA_REQUIRES_CONFIRMATION, (blocked.exceptionOrNull() as AccountManagementException).code)

        // Stale preview blocked after new expense added
        expenseDao.insert(
            Expense(amount = 200.0, merchant = "Cafe", type = "Debit", dateMillis = decMillis + 1000L,
                notificationKey = "rj_2", accountId = acct.id, accountSuffix = "9020", source = "SMS_HISTORY")
        )
        val stale = service.rejectAccountWithPreview(acct.id, expectedPreview = preview, confirmManualDataRemoval = true)
        assertTrue(stale.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (stale.exceptionOrNull() as AccountManagementException).code)

        // Fresh preview + explicit confirmation succeeds and preserves all transactions!
        val fresh = service.previewRejectionImpact(acct.id).getOrThrow()
        val ok = service.rejectAccountWithPreview(acct.id, expectedPreview = fresh, confirmManualDataRemoval = true)
        assertTrue(ok.isSuccess)
        assertEquals(2, ok.getOrThrow())
        assertEquals(2, expenseDao.getCount())
        assertTrue(accountRepo.isRejected(acct.id))
    }

    @Test
    fun ownership_renamePreservesCanonicalIdentityAndValidatesInput() = runBlocking {
        val sbi = bank("sbi", "SBI", "1234", AccountSource.USER_CONFIRMED)
        accountRepo.upsert(sbi)

        val blankErr = service.renameAccount(sbi.id, "   ")
        assertEquals(AccountManagementErrorCode.INVALID_ACCOUNT, (blankErr.exceptionOrNull() as AccountManagementException).code)

        val longErr = service.renameAccount(sbi.id, "A".repeat(61))
        assertEquals(AccountManagementErrorCode.INVALID_ACCOUNT, (longErr.exceptionOrNull() as AccountManagementException).code)

        val renamed = service.renameAccount(sbi.id, "Primary Account")
        assertTrue(renamed.isSuccess)
        assertEquals("Primary Account", renamed.getOrThrow().displayName)
        assertEquals("SBI", accountRepo.getById(sbi.id)!!.institutionName)
        assertEquals(sbi.id, accountRepo.getById(sbi.id)!!.id)
    }

    @Test
    fun ownership_identityCorrectionDetectsCollisionsAndUpdatesSafely() = runBlocking {
        val src = bank("apgb", "APGBank", "4040", AccountSource.HISTORICAL_SMS)
        val existing = bank("sbi", "SBI", "4040", AccountSource.USER_CONFIRMED)
        accountRepo.upsert(src)
        accountRepo.upsert(existing)
        val txId = expenseDao.insert(
            Expense(amount = 300.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "ic_1", accountId = src.id, accountSuffix = "4040", source = "SMS_HISTORY")
        ).toInt()

        // Collides with existing SBI 4040 -> blocked!
        val collPreview = service.previewIdentityCorrection(src.id, "sbi", "SBI", InstrumentType.BANK_ACCOUNT, "4040").getOrThrow()
        assertTrue(collPreview.isBlocked)
        assertEquals(AccountManagementErrorCode.IDENTITY_CONFLICT, collPreview.errorCode)

        // Non-colliding correction succeeds and moves expense link cleanly (UI-SAFE-002: mandatory preview).
        val okPreview = service.previewIdentityCorrection(src.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "5050").getOrThrow()
        val ok = service.correctAccountIdentity(
            src.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "5050",
            expectedPreview = okPreview
        )
        assertTrue(ok.isSuccess)
        assertEquals(ok.getOrThrow().id, expenseDao.getExpenseById(txId)!!.accountId)
        assertNull(accountRepo.getById(src.id))
    }

    // --- B. Conflicts, Reconciliation, Bulk Preview & Zero-tx != Zero-balance ---

    @Test
    fun conflicts_reconciliation_and_summaries_workEndToEnd() = runBlocking {
        val apgb = bank("apgb", "APGBank", "9020", AccountSource.USER_CONFIRMED)
        val hdfc = bank("hdfc", "HDFC Bank", "9020", AccountSource.HISTORICAL_SMS)
        val ippb = bank("ippb", "IPPB", "3333", AccountSource.USER_CONFIRMED)
        val phonepe = KnownFinancialAccount.create("phonepe", "PhonePe", "", InstrumentType.WALLET, IdentityConfidence.LOW, AccountSource.LIVE_NOTIFICATION)
        listOf(apgb, hdfc, ippb, phonepe).forEach { accountRepo.upsert(it) }

        val e1 = expenseDao.insert(
            Expense(amount = 500.0, merchant = "Store", type = "Debit", dateMillis = decMillis,
                notificationKey = "s_1", accountId = apgb.id, accountSuffix = "9020", source = "SMS_HISTORY")
        ).toInt()
        val eUnlinked = expenseDao.insert(
            Expense(amount = 200.0, merchant = "Cafe", type = "Debit", dateMillis = decMillis + 1000L,
                notificationKey = "s_2", accountId = null, accountSuffix = "9020", source = "SMS_HISTORY")
        ).toInt()
        val eCompletedTotalBefore = FinancialSummaryEngine.summarize(expenseDao.getAllExpensesList()).netSpendingPaise

        val conflicts = AccountOwnershipService.detectConflicts(accountRepo.getAll(), accountRepo.getAllRejected())
        assertTrue(conflicts.any { it.kind == AccountConflictKind.SHARED_SUFFIX_DIFFERENT_BANKS })
        assertTrue(conflicts.any { it.kind == AccountConflictKind.PAYMENT_APP_UNCONFIRMED_WALLET })

        val recItems = AccountOwnershipService.classifyReconciliationItems(expenseDao.getAllExpensesList(), accountRepo.getAll(), accountRepo.getAllRejected())
        val unlinkedItem = recItems.single { it.expenseId == eUnlinked }
        assertTrue(ReconciliationReason.AMBIGUOUS_ACCOUNT_SUFFIX in unlinkedItem.reasons)
        assertFalse("Unresolved account must NOT convert completed tx to pending", unlinkedItem.isPendingTransaction)

        // Bulk preview & stale check
        val bulkPreview = service.previewBulkReassignment(listOf(e1, eUnlinked), ippb.id).getOrThrow()
        assertEquals(2, bulkPreview.eligibleCount)
        assertTrue(service.bulkReassignTransactions(listOf(e1, eUnlinked), ippb.id, bulkPreview).isSuccess)

        // Summaries: apgb now has 0 linked tx and UNKNOWN balance (NOT 0!)
        val summaries = AccountOwnershipService.buildAccountSummaries(
            accounts = accountRepo.getAll(),
            rejected = accountRepo.getAllRejected(),
            metadataByAccountId = mapOf(apgb.id to AccountMetadata(apgb.id, displayName = "Savings")),
            expenses = expenseDao.getAllExpensesList(),
            observations = balDao.getAllObservations()
        )
        val apgbSum = summaries.single { it.account.id == apgb.id }
        assertEquals("Savings", apgbSum.displayName)
        assertEquals(AccountOwnershipState.USER_CONFIRMED, apgbSum.ownershipState)
        assertTrue(apgbSum.hasZeroLinkedTransactions)
        assertFalse("Zero transactions must NOT imply known zero balance", apgbSum.isBalanceKnown)
        assertNull(apgbSum.latestBalancePaise)

        // Overall eligible accounting total unchanged after reassignment!
        assertEquals(eCompletedTotalBefore, FinancialSummaryEngine.summarize(expenseDao.getAllExpensesList()).netSpendingPaise)

        // Unlink creates no tombstone
        assertTrue(service.unlinkTransaction(e1).isSuccess)
        assertFalse(expenseDao.isSourceKeyTombstoned("s_1"))
    }

    @Test
    fun reassignToRejectedAccountIsBlocked() = runBlocking {
        val rej = RejectedFinancialAccount.create("hdfc", InstrumentType.BANK_ACCOUNT, "9020")
        rejectedDao.upsert(rej)
        val txId = expenseDao.insert(
            Expense(amount = 100.0, merchant = "M", type = "Debit", dateMillis = decMillis, notificationKey = "r_blk")
        ).toInt()
        val res = service.reassignTransaction(txId, rej.id)
        assertTrue(res.isFailure)
        assertEquals(AccountManagementErrorCode.ACCOUNT_NOT_FOUND, (res.exceptionOrNull() as AccountManagementException).code)
        assertNotNull(expenseDao.getExpenseById(txId))
    }
}
