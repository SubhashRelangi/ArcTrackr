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
 * into the persistent [KnownFinancialAccount] registry (Milestone 3 / Phase 1.10.2 Batch 1).
 *
 * Guarantees:
 * 1. Single eligibility gate: ALL registrations pass through [AccountRegistrationPolicy].
 * 2. Only registers after an eligible committed transaction outcome (never on preview, scan,
 *    ReviewPending, Inserted(isPending=true), Duplicate, Rejected, Failed, or Cancelled).
 * 3. Rejects weak/neutral (`BODY_EXPLICIT`), counterparty-only, ambiguous-suffix, conflicting,
 *    unknown-institution, and SMS-inferred wallet identities.
 * 4. Never stores or logs full account numbers, full card numbers, or credentials.
 * 5. Deterministic, serialized upsert: concurrent ingestion never creates duplicate records.
 * 6. Protects [AccountSource.USER_CONFIRMED] accounts from overwrite or downgrade.
 * 7. Unknown -> Known reconciliation: safely upgrades an existing provisional unknown record
 *    only when unambiguous across competing known institutions.
 * 8. Same suffix across different institutions or instrument types remain strictly separate.
 */
class HistoricalSmsAccountRegistrySynchronizer(
    internal val repository: KnownFinancialAccountRepository?,
    private val expenseDao: ExpenseDao? = null
) {

    private val syncMutex = Mutex()

    /**
     * Evaluates and synchronizes a single [FinancialAccountIdentity] according to
     * [AccountRegistrationPolicy] and the committed [lifecycleOutcome].
     *
     * @return The persisted/matched [KnownFinancialAccount], or null if denied or unavailable.
     */
    suspend fun synchronize(
        identity: FinancialAccountIdentity,
        suppressedReconciliationSuffixes: Set<String> = emptySet(),
        lifecycleOutcome: AccountRegistrationLifecycleOutcome = AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
    ): KnownFinancialAccount? = syncMutex.withLock {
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
    ): Pair<AccountRegistrationEvaluation, KnownFinancialAccount?> = syncMutex.withLock {
        val repo = repository
        val evaluation = AccountRegistrationPolicy.evaluate(identity, lifecycleOutcome, repo)
        if (repo == null) return@withLock evaluation to null
        val account = applyEvaluation(repo, identity, evaluation, suppressedReconciliationSuffixes)
        evaluation to account
    }

    private suspend fun applyEvaluation(
        repo: KnownFinancialAccountRepository,
        identity: FinancialAccountIdentity,
        evaluation: AccountRegistrationEvaluation,
        suppressedReconciliationSuffixes: Set<String>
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
                        val acct = KnownFinancialAccount.create(
                            institutionId = identity.institutionId,
                            institutionName = identity.institutionName,
                            accountSuffix = safeSuffix,
                            instrumentType = effectiveInstrument,
                            confidence = identity.confidence,
                            source = AccountSource.HISTORICAL_SMS
                        )
                        if (acct.institutionId != null) {
                            reconcileUnknownIfApplicable(repo, acct, suppressedReconciliationSuffixes)
                        }
                        acct
                    }
                }
                repo.upsert(candidate)
            }
        }
    }

    /**
     * Synchronizes a collection of distinct [FinancialAccountIdentity] items for a given
     * [lifecycleOutcome].
     */
    suspend fun synchronizeAll(
        identities: Collection<FinancialAccountIdentity>,
        lifecycleOutcome: AccountRegistrationLifecycleOutcome = AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED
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
            val synced = synchronize(identity, ambiguousBatchSuffixes, lifecycleOutcome)
            if (synced != null) {
                results.add(synced)
            }
        }
        return results
    }

    /**
     * Reconciles a pre-existing provisional "unknown" record (e.g. "unknown_bank_account_9020")
     * into a definitively identified known account (e.g. "hdfc_bank_account_9020").
     *
     * Safe Ambiguity Rule:
     * Reconciliation is ONLY performed if there are NO OTHER known institutions in the registry
     * sharing this account suffix. If multiple known institutions exist with this suffix,
     * merging the unknown record would be ambiguous and is intentionally NOT performed.
     */
    private suspend fun reconcileUnknownIfApplicable(
        repo: KnownFinancialAccountRepository,
        incoming: KnownFinancialAccount,
        suppressedSuffixes: Set<String> = emptySet()
    ) {
        if (suppressedSuffixes.contains(incoming.accountSuffix)) {
            return
        }

        val unknownId = KnownFinancialAccount.generateId(null, incoming.instrumentType, incoming.accountSuffix)
        repo.getById(unknownId) ?: return

        val existingWithSuffix = repo.findBySuffix(incoming.accountSuffix)
        val competingKnownInstitutions = existingWithSuffix.filter {
            it.institutionId != null && !it.institutionId.equals(incoming.institutionId, ignoreCase = true)
        }

        if (competingKnownInstitutions.isNotEmpty()) {
            return
        }

        expenseDao?.reassignAccountId(unknownId, incoming.id)
        repo.deleteById(unknownId)
    }
}
