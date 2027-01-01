package com.subhashrelangi.arctrackr.engine.ingestion

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationEvaluation
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationLifecycleOutcome
import com.subhashrelangi.arctrackr.engine.account.AccountRegistrationPolicy
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.RegistrationDecision
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Synchronizes eligible financial account identities discovered from committed transactions
 * into the persistent [KnownFinancialAccount] registry (Milestone 3 / Phase 1.10.2 Batch 1.1).
 *
 * Guarantees:
 * 1. Single eligibility gate: ALL registrations pass through [AccountRegistrationPolicy].
 * 2. Explicit authorization required (RCS-002): callers MUST supply [AccountRegistrationLifecycleOutcome];
 *    there is no implicit INSERTED_CONFIRMED default.
 * 3. Only registers after an eligible committed transaction outcome (never on preview, scan,
 *    ReviewPending, Inserted(isPending=true), Duplicate, Rejected, Failed, or Cancelled).
 * 4. No unsafe bulk historical reassignment (RCS-001): a newly observed known institution sharing
 *    an account suffix with a pre-existing `unknown_bank_account_<suffix>` record NEVER bulk-moves
 *    historical expenses or deletes the unknown account. Each account owns only transactions
 *    backed by independent ownership evidence or explicit user confirmation.
 * 5. Rejects weak/neutral (`BODY_EXPLICIT`), counterparty-only, ambiguous-suffix, conflicting,
 *    unknown-institution, and SMS-inferred wallet identities.
 * 6. Never stores or logs full account numbers, full card numbers, or credentials.
 * 7. Process-wide serialized upsert (RCS-004): safe across separate synchronizer/repository instances.
 * 8. Protects [AccountSource.USER_CONFIRMED] accounts from overwrite or downgrade.
 * 9. Same suffix across different institutions or instrument types remain strictly separate.
 */
class HistoricalSmsAccountRegistrySynchronizer(
    internal val repository: KnownFinancialAccountRepository?,
    @Suppress("UNUSED_PARAMETER") private val expenseDao: ExpenseDao? = null
) {

    /**
     * Evaluates and synchronizes a single [FinancialAccountIdentity] according to
     * [AccountRegistrationPolicy] and the explicitly provided [lifecycleOutcome].
     *
     * @return The persisted/matched [KnownFinancialAccount], or null if denied or unavailable.
     */
    suspend fun synchronize(
        identity: FinancialAccountIdentity,
        lifecycleOutcome: AccountRegistrationLifecycleOutcome,
        suppressedReconciliationSuffixes: Set<String> = emptySet()
    ): KnownFinancialAccount? = PROCESS_SYNC_MUTEX.withLock {
        val repo = repository ?: return@withLock null
        val evaluation = AccountRegistrationPolicy.evaluate(identity, lifecycleOutcome, repo)
        applyEvaluation(repo, identity, evaluation, suppressedReconciliationSuffixes)
    }

    /**
     * Evaluates without mutating state and applies eligible changes, returning both the
     * policy evaluation and resulting persisted/matched account (if any).
     */
    suspend fun evaluateAndSynchronize(
        identity: FinancialAccountIdentity,
        lifecycleOutcome: AccountRegistrationLifecycleOutcome,
        suppressedReconciliationSuffixes: Set<String> = emptySet()
    ): Pair<AccountRegistrationEvaluation, KnownFinancialAccount?> = PROCESS_SYNC_MUTEX.withLock {
        val repo = repository
        val evaluation = AccountRegistrationPolicy.evaluate(identity, lifecycleOutcome, repo)
        if (repo == null) return@withLock evaluation to null
        val account = applyEvaluation(repo, identity, evaluation, suppressedReconciliationSuffixes)
        evaluation to account
    }

    private fun applyEvaluation(
        repo: KnownFinancialAccountRepository,
        identity: FinancialAccountIdentity,
        evaluation: AccountRegistrationEvaluation,
        @Suppress("UNUSED_PARAMETER") suppressedReconciliationSuffixes: Set<String>
    ): KnownFinancialAccount? {
        return when (evaluation.registrationDecision) {
            RegistrationDecision.DENY -> null
            RegistrationDecision.MATCH_EXISTING_ONLY -> evaluation.existingMatchedAccount
            RegistrationDecision.REGISTER_NEW,
            RegistrationDecision.ENRICH_EXISTING -> {
                val effectiveInstrument = when {
                    identity.instrumentType != InstrumentType.UNKNOWN -> identity.instrumentType
                    !identity.cardSuffix.isNullOrBlank() -> InstrumentType.CARD
                    else -> InstrumentType.BANK_ACCOUNT
                }
                val candidate = when (effectiveInstrument) {
                    InstrumentType.WALLET -> {
                        val instId = identity.institutionId?.trim()?.lowercase()
                            ?.takeUnless { it.isBlank() } ?: return null
                        KnownFinancialAccount.create(
                            institutionId = instId,
                            institutionName = identity.institutionName ?: "Digital Wallet",
                            accountSuffix = "",
                            instrumentType = InstrumentType.WALLET,
                            confidence = identity.confidence,
                            source = AccountSource.HISTORICAL_SMS
                        )
                    }
                    InstrumentType.CASH -> {
                        KnownFinancialAccount.create(
                            institutionId = "cash",
                            institutionName = identity.institutionName ?: "Liquid Cash",
                            accountSuffix = "",
                            instrumentType = InstrumentType.CASH,
                            confidence = identity.confidence,
                            source = AccountSource.HISTORICAL_SMS
                        )
                    }
                    else -> {
                        val rawSuffix = identity.accountSuffix ?: identity.cardSuffix ?: return null
                        val safeSuffix = AccountIdentityExtractor.safeSuffix(rawSuffix)
                            ?: rawSuffix.filter { it.isDigit() }.takeIf { it.length >= 3 }
                            ?: return null
                        KnownFinancialAccount.create(
                            institutionId = identity.institutionId,
                            institutionName = identity.institutionName,
                            accountSuffix = safeSuffix,
                            instrumentType = effectiveInstrument,
                            confidence = identity.confidence,
                            source = AccountSource.HISTORICAL_SMS
                        )
                    }
                }
                // AID-006: Defense-in-depth rejection check under global lock.
                if (repo.isRejected(candidate.id)) {
                    return null
                }
                // RCS-001: Strictly create/update the destination account ONLY.
                // Never bulk-reassign historical expenses from unknown_bank_account_<suffix>
                // and never delete any existing account that may still own historical transactions.
                repo.upsert(candidate)
            }
        }
    }

    /**
     * Synchronizes a collection of distinct [FinancialAccountIdentity] items for an explicitly
     * provided [lifecycleOutcome].
     */
    suspend fun synchronizeAll(
        identities: Collection<FinancialAccountIdentity>,
        lifecycleOutcome: AccountRegistrationLifecycleOutcome
    ): List<KnownFinancialAccount> {
        val ambiguousBatchSuffixes = identities
            .filter { !it.institutionId.isNullOrBlank() }
            .groupBy { it.accountSuffix ?: it.cardSuffix }
            .filter { (_, group) ->
                group.mapNotNull { it.institutionId?.lowercase() }.distinct().size > 1
            }
            .keys
            .filterNotNull()
            .toSet()

        val results = mutableListOf<KnownFinancialAccount>()
        for (identity in identities) {
            val synced = synchronize(identity, lifecycleOutcome, ambiguousBatchSuffixes)
            if (synced != null) {
                results.add(synced)
            }
        }
        return results
    }

    companion object {
        // RCS-004: Process-wide mutex shared across all synchronizer instances.
        private val PROCESS_SYNC_MUTEX = Mutex()
    }
}
