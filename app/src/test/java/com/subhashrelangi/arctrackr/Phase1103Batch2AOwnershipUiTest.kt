package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountManagementErrorCode
import com.subhashrelangi.arctrackr.engine.account.AccountManagementException
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.DateBounds
import com.subhashrelangi.arctrackr.ui.accounts.AccountOwnershipDisplay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM regression suite for Phase 1.10.3 Batch 2A:
 * - UI-SAFE-001: evidence conflict override & eligibleOnly bound to preview snapshot
 * - UI-SAFE-002: mandatory preview snapshot validation
 * - Ownership labels & extraction confidence separation
 * - Unknown vs confirmed zero balance display semantics
 * - Home card truthful hero titles (U-07)
 * - Direct accountId linkage consistency (shared suffix never cross-contaminates)
 * - Period-scoped vs all-time linked transaction counts
 */
class Phase1103Batch2AOwnershipUiTest {

    private val decMillis = 1_765_500_000_000L

    private fun buildService(): Triple<AccountOwnershipService, FakeExpenseDao, KnownFinancialAccountRepository> {
        val expenseDao = FakeExpenseDao()
        val acctDao = FakeKnownFinancialAccountDao()
        val rejDao = FakeRejectedFinancialAccountDao()
        val balDao = FakeAccountBalanceDao()
        expenseDao.linkedAccountDaoForConditionalChecks = acctDao
        expenseDao.linkedRejectedDaoForConditionalChecks = rejDao
        balDao.linkedExpenseDaoForConditionalChecks = expenseDao
        balDao.linkedAccountDaoForConditionalChecks = acctDao
        balDao.linkedRejectedDaoForConditionalChecks = rejDao
        val repo = KnownFinancialAccountRepository(acctDao, rejDao)
        val recon = AccountReconciliationManager(expenseDao, repo, accountBalanceDao = balDao)
        val service = AccountOwnershipService(expenseDao, repo, recon, balDao)
        return Triple(service, expenseDao, repo)
    }

    private fun bank(id: String, name: String, suffix: String, source: AccountSource = AccountSource.HISTORICAL_SMS) =
        KnownFinancialAccount.create(id, name, suffix, InstrumentType.BANK_ACCOUNT, IdentityConfidence.HIGH, source)

    @Test
    fun uiSafe001_flippingEvidenceOverrideOrEligibleOnlyRejectsStalePreview() = runBlocking {
        val (service, expenseDao, repo) = buildService()
        val sbi = bank("sbi", "SBI", "1111")
        val ippb = bank("ippb", "IPPB", "2222")
        repo.upsert(sbi)
        repo.upsert(ippb)

        val conflictTx = expenseDao.insert(
            Expense(
                amount = 250.0,
                merchant = "Store",
                type = "Debit",
                dateMillis = decMillis,
                notificationKey = "ui_safe_001",
                accountId = sbi.id,
                accountSuffix = "1111",
                source = "SMS_HISTORY",
                rawText = "SBI A/c XX1111 debited Rs.250. Avl Bal Rs.5,000.00."
            )
        ).toInt()

        val previewNoOverride = service.previewBulkReassignment(
            expenseIds = listOf(conflictTx),
            destinationAccountId = ippb.id,
            allowEvidenceConflictOverride = false,
            eligibleOnly = false
        ).getOrThrow()
        assertEquals(0, previewNoOverride.eligibleCount)
        assertEquals(1, previewNoOverride.blockedCount)
        assertEquals(1, previewNoOverride.conflictCount)

        // Flipping override to true using old preview MUST fail with STALE_PREVIEW!
        val sneaky = service.bulkReassignTransactions(
            expenseIds = listOf(conflictTx),
            destinationAccountId = ippb.id,
            expectedPreview = previewNoOverride,
            eligibleOnly = false,
            allowEvidenceConflictOverride = true
        )
        assertTrue(sneaky.isFailure)
        assertEquals(
            AccountManagementErrorCode.STALE_PREVIEW,
            (sneaky.exceptionOrNull() as AccountManagementException).code
        )
        assertEquals(sbi.id, expenseDao.getExpenseById(conflictTx)!!.accountId)

        // Flipping eligibleOnly using old preview MUST also fail with STALE_PREVIEW!
        val sneakyEligible = service.bulkReassignTransactions(
            expenseIds = listOf(conflictTx),
            destinationAccountId = ippb.id,
            expectedPreview = previewNoOverride,
            eligibleOnly = true,
            allowEvidenceConflictOverride = false
        )
        assertTrue(sneakyEligible.isFailure)
        assertEquals(
            AccountManagementErrorCode.STALE_PREVIEW,
            (sneakyEligible.exceptionOrNull() as AccountManagementException).code
        )

        // Fresh preview with explicit override succeeds!
        val refreshed = service.previewBulkReassignment(
            expenseIds = listOf(conflictTx),
            destinationAccountId = ippb.id,
            allowEvidenceConflictOverride = true,
            eligibleOnly = false
        ).getOrThrow()
        assertEquals(1, refreshed.eligibleCount)
        assertEquals(0, refreshed.blockedCount)
        val ok = service.bulkReassignTransactions(
            expenseIds = listOf(conflictTx),
            destinationAccountId = ippb.id,
            expectedPreview = refreshed,
            eligibleOnly = false,
            allowEvidenceConflictOverride = true
        )
        assertEquals(1, ok.getOrThrow())
        assertEquals(ippb.id, expenseDao.getExpenseById(conflictTx)!!.accountId)
    }

    @Test
    fun uiSafe002_missingSnapshotAlwaysFailsStalePreview() = runBlocking {
        val (service, _, repo) = buildService()
        val acct = bank("apgb", "APGBank", "9020")
        repo.upsert(acct)

        val rejPreview = service.previewRejectionImpact(acct.id).getOrThrow().copy(snapshot = null)
        val rejRes = service.rejectAccountWithPreview(acct.id, rejPreview)
        assertTrue(rejRes.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (rejRes.exceptionOrNull() as AccountManagementException).code)

        val corrPreview = service.previewIdentityCorrection(acct.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "9191").getOrThrow().copy(snapshot = null)
        val corrRes = service.correctAccountIdentity(acct.id, "apgb", "APGBank", InstrumentType.BANK_ACCOUNT, "9191", expectedPreview = corrPreview)
        assertTrue(corrRes.isFailure)
        assertEquals(AccountManagementErrorCode.STALE_PREVIEW, (corrRes.exceptionOrNull() as AccountManagementException).code)
    }

    @Test
    fun ownershipLabels_unknownVsConfirmedZero_andHeroTitlesAreTruthful() {
        assertEquals("Confirmed", AccountOwnershipDisplay.ownershipLabel(AccountOwnershipState.USER_CONFIRMED))
        assertEquals("Detected", AccountOwnershipDisplay.ownershipLabel(AccountOwnershipState.DETECTED_UNCONFIRMED))
        assertEquals("Needs review", AccountOwnershipDisplay.ownershipLabel(AccountOwnershipState.CONFLICTED))
        assertEquals("Unresolved", AccountOwnershipDisplay.ownershipLabel(AccountOwnershipState.UNRESOLVED))
        assertEquals("Rejected", AccountOwnershipDisplay.ownershipLabel(AccountOwnershipState.REJECTED))

        assertEquals("Balance unavailable", AccountOwnershipDisplay.balanceDisplayText(null, false))
        assertEquals("Balance unavailable", AccountOwnershipDisplay.balanceDisplayText(0L, false))
        assertEquals("₹0.00", AccountOwnershipDisplay.balanceDisplayText(0L, true))
        assertEquals("₹12,345.67", AccountOwnershipDisplay.balanceDisplayText(1_234_567L, true))

        // U-07: Never label reliable balance as NET MOVEMENT
        assertEquals(
            "APGBANK • ACCOUNT BALANCE",
            AccountOwnershipDisplay.homeCardHeroTitle("APGBank", true, BalanceReliabilityState.VERIFIED, false)
        )
        assertEquals(
            "APGBANK • MANUAL BALANCE",
            AccountOwnershipDisplay.homeCardHeroTitle("APGBank", true, BalanceReliabilityState.MANUAL, false)
        )
        assertEquals(
            "APGBANK • ESTIMATED BALANCE",
            AccountOwnershipDisplay.homeCardHeroTitle("APGBank", true, BalanceReliabilityState.ESTIMATED, false)
        )
        assertEquals(
            "SBI • Balance unavailable",
            AccountOwnershipDisplay.homeCardHeroTitle("SBI", false, BalanceReliabilityState.UNKNOWN, false)
        )
        assertEquals(
            "HDFC CARD • OUTSTANDING BALANCE",
            AccountOwnershipDisplay.homeCardHeroTitle("HDFC Card", true, BalanceReliabilityState.VERIFIED, true)
        )

        // Extraction confidence HIGH never equals USER_CONFIRMED ownership!
        val detectedHigh = bank("sbi", "SBI", "7777", AccountSource.HISTORICAL_SMS)
        assertEquals(
            AccountOwnershipState.DETECTED_UNCONFIRMED,
            AccountOwnershipService.deriveOwnershipState(detectedHigh, emptyList())
        )
    }

    @Test
    fun summaries_useDirectAccountIdOnly_andSeparatePeriodVsAllTimeCounts() {
        val apgb = bank("apgb", "APGBank", "9020", AccountSource.USER_CONFIRMED)
        val hdfc = bank("hdfc", "HDFC Bank", "9020", AccountSource.HISTORICAL_SMS)
        val sbiZero = bank("sbi", "SBI", "7777", AccountSource.USER_CONFIRMED)

        val insideBounds = DateBounds(decMillis - 86_400_000L, decMillis + 86_400_000L)
        val expenses = listOf(
            Expense(id = 1, amount = 500.0, merchant = "A1", type = "Debit", dateMillis = decMillis,
                notificationKey = "n1", accountId = apgb.id, accountSuffix = "9020"),
            Expense(id = 2, amount = 300.0, merchant = "A2", type = "Debit", dateMillis = decMillis - 10 * 86_400_000L,
                notificationKey = "n2", accountId = apgb.id, accountSuffix = "9020"),
            // Unlinked expense sharing suffix 9020 MUST NOT inflate APGBank or HDFC linked counts!
            Expense(id = 3, amount = 900.0, merchant = "Unlinked", type = "Debit", dateMillis = decMillis,
                notificationKey = "n3", accountId = null, accountSuffix = "9020")
        )
        val meta = mapOf(apgb.id to AccountMetadata(accountId = apgb.id, displayName = "Salary Account"))
        val obs = listOf(
            AccountBalanceObservation(
                id = "m_zero",
                accountId = sbiZero.id,
                amountMinor = 0L,
                balanceType = BalanceObservationType.MANUAL_OPENING.name,
                reliability = BalanceReliabilityState.MANUAL.name,
                source = "USER_MANUAL",
                sourceKey = "mz",
                transactionId = null,
                effectiveAtMillis = decMillis,
                observedAtMillis = decMillis,
                timestampPrecision = "EXPLICIT_DATE_TIME"
            )
        )

        val summaries = AccountOwnershipService.buildAccountSummaries(
            accounts = listOf(apgb, hdfc, sbiZero),
            rejected = emptyList(),
            metadataByAccountId = meta,
            expenses = expenses,
            observations = obs,
            periodBounds = insideBounds,
            nowMillis = decMillis
        ).associateBy { it.account.id }

        val sApgb = summaries[apgb.id]!!
        assertEquals("Salary Account", sApgb.displayName)
        assertEquals(1, sApgb.linkedTransactionCount)
        assertEquals(2, sApgb.allTimeLinkedTransactionCount)
        assertFalse(sApgb.isBalanceKnown)
        assertNull(sApgb.latestBalancePaise)

        val sHdfc = summaries[hdfc.id]!!
        assertEquals(0, sHdfc.allTimeLinkedTransactionCount)

        val sSbi = summaries[sbiZero.id]!!
        assertTrue(sSbi.hasZeroLinkedTransactions)
        assertTrue(sSbi.isConfirmedZeroBalance)
        assertEquals("₹0.00", AccountOwnershipDisplay.balanceDisplayText(sSbi))
    }
}
