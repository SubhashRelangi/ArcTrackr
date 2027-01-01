package com.subhashrelangi.arctrackr.engine.account

import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult

/**
 * Persistence lifecycle outcome governing whether an account identity may be registered,
 * enriched, matched only, or denied (Phase 1.10.2 Batch 1 / AID-005).
 */
enum class AccountRegistrationLifecycleOutcome {
    PREVIEW_ONLY,
    INSERTED_CONFIRMED,
    INSERTED_PENDING,
    UPDATED,
    ENRICHED,
    REVIEW_PENDING,
    DUPLICATE,
    REJECTED,
    FAILED,
    CANCELLED,
    IGNORED_NON_FINANCIAL,
    USER_CONFIRMED;

    val isValidTransaction: Boolean
        get() = when (this) {
            INSERTED_CONFIRMED,
            INSERTED_PENDING,
            UPDATED,
            ENRICHED,
            REVIEW_PENDING,
            DUPLICATE,
            USER_CONFIRMED -> true
            PREVIEW_ONLY,
            REJECTED,
            FAILED,
            CANCELLED,
            IGNORED_NON_FINANCIAL -> false
        }

    val allowsNewAutoRegistration: Boolean
        get() = when (this) {
            INSERTED_CONFIRMED,
            UPDATED,
            ENRICHED,
            USER_CONFIRMED -> true
            PREVIEW_ONLY,
            INSERTED_PENDING,
            REVIEW_PENDING,
            DUPLICATE,
            REJECTED,
            FAILED,
            CANCELLED,
            IGNORED_NON_FINANCIAL -> false
        }

    companion object {
        fun fromPersistenceResult(result: ExpensePersistenceResult): AccountRegistrationLifecycleOutcome =
            when (result) {
                is ExpensePersistenceResult.Inserted ->
                    if (result.isPending) INSERTED_PENDING else INSERTED_CONFIRMED
                is ExpensePersistenceResult.Updated ->
                    if (result.updatedExpense.isPending) REVIEW_PENDING else UPDATED
                is ExpensePersistenceResult.Enriched ->
                    if (result.enrichedExpense.isPending) REVIEW_PENDING else ENRICHED
                is ExpensePersistenceResult.ReviewPending -> REVIEW_PENDING
                is ExpensePersistenceResult.SkippedDuplicate -> DUPLICATE
                is ExpensePersistenceResult.Rejected -> REJECTED
                is ExpensePersistenceResult.IgnoredNonFinancial -> IGNORED_NON_FINANCIAL
                is ExpensePersistenceResult.Error -> FAILED
            }
    }
}

/**
 * Separated ownership evidence classification (independent from transaction validity).
 */
enum class OwnershipEvidenceLevel {
    CONFIRMED_OWNER,
    STRONG_OWNER,
    WEAK_OR_NEUTRAL,
    COUNTERPARTY_ONLY,
    AMBIGUOUS_SUFFIX,
    CONFLICTING_INSTITUTION,
    INSUFFICIENT
}

/**
 * Separated decision for matching an existing persisted account.
 */
sealed class ExistingAccountMatchDecision {
    data class Matched(val account: KnownFinancialAccount) : ExistingAccountMatchDecision()
    data object Ambiguous : ExistingAccountMatchDecision()
    data object Conflict : ExistingAccountMatchDecision()
    data object None : ExistingAccountMatchDecision()
}

/**
 * Separated decision for registering or mutating a [KnownFinancialAccount] record.
 */
enum class RegistrationDecision {
    REGISTER_NEW,
    ENRICH_EXISTING,
    MATCH_EXISTING_ONLY,
    DENY
}

/**
 * Strongly typed reason codes explaining [AccountRegistrationEvaluation] outcomes.
 */
enum class AccountRegistrationReason {
    ELIGIBLE_OWNER_ACCOUNT,
    USER_CONFIRMED_ACTION,
    EXISTING_ACCOUNT_MATCHED,
    EXISTING_USER_CONFIRMED_PROTECTED,
    PREVIEW_OR_SCAN_ONLY,
    TRANSACTION_NOT_COMMITTED,
    TRANSACTION_PENDING_REVIEW,
    TRANSACTION_DUPLICATE,
    TRANSACTION_REJECTED,
    TRANSACTION_FAILED,
    TRANSACTION_CANCELLED,
    UNSUPPORTED_INSTRUMENT_TYPE,
    MISSING_SAFE_SUFFIX,
    INVALID_SUFFIX,
    UNRELIABLE_INSTITUTION_EVIDENCE,
    MISSING_INSTITUTION_IDENTITY,
    INSTITUTION_CONFLICT,
    SUFFIX_AMBIGUOUS,
    COUNTERPARTY_ONLY_EVIDENCE,
    UNCONFIRMED_WALLET,
    LOW_CONFIDENCE_IDENTITY,
    EXISTING_IDENTITY_CONFLICT,
    USER_REJECTED_ACCOUNT
}

/**
 * Result of evaluating all five independent account lifecycle decisions:
 * 1. [isValidTransaction] — Is this a valid financial transaction?
 * 2. [ownershipLevel] — Is there sufficient evidence of account ownership?
 * 3. [existingAccountMatch] — Can this transaction match an existing account?
 * 4. [registrationDecision] — May a new account be registered or updated?
 * 5. [requiresUserReview] — Does the transaction require user review?
 */
data class AccountRegistrationEvaluation(
    val isValidTransaction: Boolean,
    val ownershipLevel: OwnershipEvidenceLevel,
    val existingAccountMatch: ExistingAccountMatchDecision,
    val registrationDecision: RegistrationDecision,
    val reasons: List<AccountRegistrationReason>,
    val requiresUserReview: Boolean,
    val candidateAccountId: String? = null,
    val normalizedSuffix: String? = null
) {
    val mayAutoRegister: Boolean
        get() = registrationDecision == RegistrationDecision.REGISTER_NEW

    val mayMutateExisting: Boolean
        get() = registrationDecision == RegistrationDecision.ENRICH_EXISTING

    val existingMatchedAccount: KnownFinancialAccount?
        get() = (existingAccountMatch as? ExistingAccountMatchDecision.Matched)?.account
}

/**
 * Centralized, deterministic account registration eligibility policy (Phase 1.10.2 Batch 1).
 *
 * Strictly separates transaction validity, account ownership evidence, existing account matching,
 * new account registration eligibility, and user review requirements.
 *
 * Guarantees:
 * - Never discards a valid transaction because its account cannot be identified.
 * - Never allows preview/scan/pending/duplicate/rejected/failed/cancelled outcomes to create accounts.
 * - Never allows neutral/incidental (`BODY_EXPLICIT`), counterparty-only, ambiguous, conflicting,
 *   unknown-institution, or SMS-inferred wallet evidence to auto-register an owned account.
 * - Protects existing [AccountSource.USER_CONFIRMED] accounts from overwrite or downgrade.
 */
object AccountRegistrationPolicy {

    /**
     * Evaluates an extracted [FinancialAccountIdentity] against a [lifecycleOutcome] and optional
     * existing registry state.
     */
    fun evaluate(
        identity: FinancialAccountIdentity,
        lifecycleOutcome: AccountRegistrationLifecycleOutcome,
        repository: KnownFinancialAccountRepository? = null
    ): AccountRegistrationEvaluation {
        val existingAll = repository?.getAll()
        val rejectedIds = repository?.getRejectedIds().orEmpty()
        return evaluateWithSnapshot(identity, lifecycleOutcome, existingAll, rejectedIds)
    }

    /**
     * Evaluates an extracted [FinancialAccountIdentity] against a pre-fetched registry snapshot
     * and optional rejected identity IDs (pure, deterministic, side-effect free).
     */
    fun evaluateWithSnapshot(
        identity: FinancialAccountIdentity,
        lifecycleOutcome: AccountRegistrationLifecycleOutcome,
        existingAccounts: List<KnownFinancialAccount>?,
        rejectedAccountIds: Set<String> = emptySet()
    ): AccountRegistrationEvaluation {
        val isValidTx = lifecycleOutcome.isValidTransaction
        val bankEv = identity.effectiveBankEvidence()
        val hasConflict = identity.hasConflictFlag()
        val hasAmbiguousSuffix = identity.hasAmbiguousSuffixFlag()
        val isCounterpartyOnly = identity.hasCounterpartyOnlyFlag()
        val isUnconfirmedWallet = identity.hasUnconfirmedWalletFlag()

        val effectiveInstrument = when {
            identity.instrumentType != InstrumentType.UNKNOWN -> identity.instrumentType
            !identity.cardSuffix.isNullOrBlank() -> InstrumentType.CARD
            !identity.accountSuffix.isNullOrBlank() -> InstrumentType.BANK_ACCOUNT
            else -> InstrumentType.UNKNOWN
        }

        val rawSuffix = identity.accountSuffix ?: identity.cardSuffix
        val safeSuffix = when (effectiveInstrument) {
            InstrumentType.WALLET, InstrumentType.CASH -> ""
            else -> rawSuffix?.let {
                AccountIdentityExtractor.safeSuffix(it)
                    ?: it.filter { ch -> ch.isDigit() }.takeIf { digits -> digits.length >= 3 }
            }
        }

        val normalizedInstId = CanonicalInstitutionRegistry.canonicalStorageId(identity.institutionId, effectiveInstrument)
            ?: identity.institutionId?.trim()?.lowercase()?.takeUnless { it.isBlank() }
        val normalizedInstName = identity.institutionName?.trim()?.takeUnless { it.isBlank() }

        // Decision 2: Evaluate ownership evidence level independently of transaction outcome.
        val ownershipReasons = mutableListOf<AccountRegistrationReason>()
        val ownershipLevel = when {
            lifecycleOutcome == AccountRegistrationLifecycleOutcome.USER_CONFIRMED ||
                bankEv == BankEvidenceKind.USER_CONFIRMED -> {
                OwnershipEvidenceLevel.CONFIRMED_OWNER
            }
            hasConflict -> {
                ownershipReasons.add(AccountRegistrationReason.INSTITUTION_CONFLICT)
                OwnershipEvidenceLevel.CONFLICTING_INSTITUTION
            }
            hasAmbiguousSuffix -> {
                ownershipReasons.add(AccountRegistrationReason.SUFFIX_AMBIGUOUS)
                OwnershipEvidenceLevel.AMBIGUOUS_SUFFIX
            }
            isCounterpartyOnly -> {
                ownershipReasons.add(AccountRegistrationReason.COUNTERPARTY_ONLY_EVIDENCE)
                OwnershipEvidenceLevel.COUNTERPARTY_ONLY
            }
            effectiveInstrument == InstrumentType.WALLET && isUnconfirmedWallet -> {
                ownershipReasons.add(AccountRegistrationReason.UNCONFIRMED_WALLET)
                OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
            }
            effectiveInstrument == InstrumentType.WALLET -> {
                if (normalizedInstId == null) {
                    ownershipReasons.add(AccountRegistrationReason.MISSING_INSTITUTION_IDENTITY)
                    OwnershipEvidenceLevel.INSUFFICIENT
                } else if (identity.confidence != IdentityConfidence.HIGH) {
                    ownershipReasons.add(AccountRegistrationReason.LOW_CONFIDENCE_IDENTITY)
                    OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
                } else {
                    OwnershipEvidenceLevel.STRONG_OWNER
                }
            }
            effectiveInstrument == InstrumentType.CASH -> {
                if (identity.confidence == IdentityConfidence.HIGH && bankEv != BankEvidenceKind.BODY_EXPLICIT) {
                    OwnershipEvidenceLevel.STRONG_OWNER
                } else {
                    ownershipReasons.add(AccountRegistrationReason.LOW_CONFIDENCE_IDENTITY)
                    OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
                }
            }
            effectiveInstrument != InstrumentType.BANK_ACCOUNT && effectiveInstrument != InstrumentType.CARD -> {
                ownershipReasons.add(AccountRegistrationReason.UNSUPPORTED_INSTRUMENT_TYPE)
                OwnershipEvidenceLevel.INSUFFICIENT
            }
            safeSuffix.isNullOrBlank() -> {
                ownershipReasons.add(
                    if (rawSuffix.isNullOrBlank()) AccountRegistrationReason.MISSING_SAFE_SUFFIX
                    else AccountRegistrationReason.INVALID_SUFFIX
                )
                OwnershipEvidenceLevel.INSUFFICIENT
            }
            bankEv == BankEvidenceKind.BODY_EXPLICIT -> {
                ownershipReasons.add(AccountRegistrationReason.UNRELIABLE_INSTITUTION_EVIDENCE)
                if (identity.confidence != IdentityConfidence.HIGH) {
                    ownershipReasons.add(AccountRegistrationReason.LOW_CONFIDENCE_IDENTITY)
                }
                OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
            }
            normalizedInstId == null || normalizedInstName == null -> {
                ownershipReasons.add(AccountRegistrationReason.MISSING_INSTITUTION_IDENTITY)
                OwnershipEvidenceLevel.INSUFFICIENT
            }
            bankEv == BankEvidenceKind.NONE -> {
                ownershipReasons.add(AccountRegistrationReason.UNRELIABLE_INSTITUTION_EVIDENCE)
                if (identity.confidence != IdentityConfidence.HIGH) {
                    ownershipReasons.add(AccountRegistrationReason.LOW_CONFIDENCE_IDENTITY)
                }
                OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
            }
            !bankEv.isStrongOwnerEvidence -> {
                ownershipReasons.add(AccountRegistrationReason.UNRELIABLE_INSTITUTION_EVIDENCE)
                OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
            }
            identity.confidence != IdentityConfidence.HIGH -> {
                ownershipReasons.add(AccountRegistrationReason.LOW_CONFIDENCE_IDENTITY)
                OwnershipEvidenceLevel.WEAK_OR_NEUTRAL
            }
            else -> OwnershipEvidenceLevel.STRONG_OWNER
        }

        // Canonical ID candidate (only synthesized when instrument + required key material are valid).
        val candidateAccountId = when (effectiveInstrument) {
            InstrumentType.WALLET -> normalizedInstId?.let { "${it}_wallet" }
            InstrumentType.CASH -> "cash_liquid"
            InstrumentType.BANK_ACCOUNT, InstrumentType.CARD -> {
                if (!safeSuffix.isNullOrBlank() && normalizedInstId != null) {
                    KnownFinancialAccount.generateId(normalizedInstId, effectiveInstrument, safeSuffix)
                } else null
            }
            InstrumentType.UNKNOWN -> null
        }

        // AID-006: Persistent explicit user rejection overrides ALL automatic/inferred lifecycle outcomes.
        // Only an explicit USER_CONFIRMED action may restore a rejected identity.
        val isExplicitlyRejected = lifecycleOutcome != AccountRegistrationLifecycleOutcome.USER_CONFIRMED &&
            candidateAccountId != null &&
            candidateAccountId in rejectedAccountIds
        if (isExplicitlyRejected) {
            return AccountRegistrationEvaluation(
                isValidTransaction = isValidTx,
                ownershipLevel = ownershipLevel,
                existingAccountMatch = ExistingAccountMatchDecision.None,
                registrationDecision = RegistrationDecision.DENY,
                reasons = listOf(AccountRegistrationReason.USER_REJECTED_ACCOUNT),
                requiresUserReview = isValidTx,
                candidateAccountId = null,
                normalizedSuffix = safeSuffix?.takeIf { it.isNotBlank() }
            )
        }

        // Decision 3: Evaluate existing account match independently.
        val existingMatch: ExistingAccountMatchDecision = resolveExistingMatch(
            existingAccounts = existingAccounts?.filterNot { it.id in rejectedAccountIds },
            rejectedAccountIds = rejectedAccountIds,
            candidateAccountId = candidateAccountId,
            effectiveInstrument = effectiveInstrument,
            normalizedInstId = normalizedInstId,
            safeSuffix = safeSuffix,
            hasConflict = hasConflict,
            hasAmbiguousSuffix = hasAmbiguousSuffix,
            isCounterpartyOnly = isCounterpartyOnly
        )

        // Decision 4: Registration eligibility combines lifecycle outcome + ownership + existing match.
        val reasons = mutableListOf<AccountRegistrationReason>()
        val decision: RegistrationDecision = when (lifecycleOutcome) {
            AccountRegistrationLifecycleOutcome.PREVIEW_ONLY -> {
                reasons.add(AccountRegistrationReason.PREVIEW_OR_SCAN_ONLY)
                RegistrationDecision.DENY
            }
            AccountRegistrationLifecycleOutcome.REJECTED -> {
                reasons.add(AccountRegistrationReason.TRANSACTION_REJECTED)
                RegistrationDecision.DENY
            }
            AccountRegistrationLifecycleOutcome.FAILED -> {
                reasons.add(AccountRegistrationReason.TRANSACTION_FAILED)
                RegistrationDecision.DENY
            }
            AccountRegistrationLifecycleOutcome.CANCELLED -> {
                reasons.add(AccountRegistrationReason.TRANSACTION_CANCELLED)
                RegistrationDecision.DENY
            }
            AccountRegistrationLifecycleOutcome.IGNORED_NON_FINANCIAL -> {
                reasons.add(AccountRegistrationReason.TRANSACTION_NOT_COMMITTED)
                RegistrationDecision.DENY
            }
            AccountRegistrationLifecycleOutcome.REVIEW_PENDING,
            AccountRegistrationLifecycleOutcome.INSERTED_PENDING -> {
                reasons.add(AccountRegistrationReason.TRANSACTION_PENDING_REVIEW)
                if (existingMatch is ExistingAccountMatchDecision.Matched &&
                    (ownershipLevel == OwnershipEvidenceLevel.STRONG_OWNER ||
                        ownershipLevel == OwnershipEvidenceLevel.CONFIRMED_OWNER)
                ) {
                    reasons.add(AccountRegistrationReason.EXISTING_ACCOUNT_MATCHED)
                    RegistrationDecision.MATCH_EXISTING_ONLY
                } else {
                    reasons.addAll(ownershipReasons)
                    RegistrationDecision.DENY
                }
            }
            AccountRegistrationLifecycleOutcome.DUPLICATE -> {
                reasons.add(AccountRegistrationReason.TRANSACTION_DUPLICATE)
                if (existingMatch is ExistingAccountMatchDecision.Matched) {
                    if (existingMatch.account.source == AccountSource.USER_CONFIRMED) {
                        reasons.add(AccountRegistrationReason.EXISTING_USER_CONFIRMED_PROTECTED)
                    } else {
                        reasons.add(AccountRegistrationReason.EXISTING_ACCOUNT_MATCHED)
                    }
                    RegistrationDecision.MATCH_EXISTING_ONLY
                } else {
                    RegistrationDecision.DENY
                }
            }
            AccountRegistrationLifecycleOutcome.USER_CONFIRMED -> {
                when {
                    effectiveInstrument != InstrumentType.WALLET &&
                        effectiveInstrument != InstrumentType.CASH &&
                        safeSuffix.isNullOrBlank() -> {
                        reasons.add(AccountRegistrationReason.MISSING_SAFE_SUFFIX)
                        RegistrationDecision.DENY
                    }
                    effectiveInstrument == InstrumentType.WALLET && normalizedInstId == null -> {
                        reasons.add(AccountRegistrationReason.MISSING_INSTITUTION_IDENTITY)
                        RegistrationDecision.DENY
                    }
                    existingMatch is ExistingAccountMatchDecision.Matched -> {
                        reasons.add(AccountRegistrationReason.USER_CONFIRMED_ACTION)
                        RegistrationDecision.ENRICH_EXISTING
                    }
                    else -> {
                        reasons.add(AccountRegistrationReason.USER_CONFIRMED_ACTION)
                        RegistrationDecision.REGISTER_NEW
                    }
                }
            }
            AccountRegistrationLifecycleOutcome.INSERTED_CONFIRMED,
            AccountRegistrationLifecycleOutcome.UPDATED,
            AccountRegistrationLifecycleOutcome.ENRICHED -> {
                when {
                    existingMatch is ExistingAccountMatchDecision.Conflict -> {
                        reasons.add(AccountRegistrationReason.EXISTING_IDENTITY_CONFLICT)
                        RegistrationDecision.DENY
                    }
                    ownershipLevel != OwnershipEvidenceLevel.STRONG_OWNER &&
                        ownershipLevel != OwnershipEvidenceLevel.CONFIRMED_OWNER -> {
                        reasons.addAll(ownershipReasons)
                        RegistrationDecision.DENY
                    }
                    existingMatch is ExistingAccountMatchDecision.Matched -> {
                        if (existingMatch.account.source == AccountSource.USER_CONFIRMED) {
                            reasons.add(AccountRegistrationReason.EXISTING_USER_CONFIRMED_PROTECTED)
                            RegistrationDecision.MATCH_EXISTING_ONLY
                        } else {
                            reasons.add(AccountRegistrationReason.EXISTING_ACCOUNT_MATCHED)
                            RegistrationDecision.ENRICH_EXISTING
                        }
                    }
                    else -> {
                        reasons.add(AccountRegistrationReason.ELIGIBLE_OWNER_ACCOUNT)
                        RegistrationDecision.REGISTER_NEW
                    }
                }
            }
        }

        // Decision 5: Does the transaction require user review?
        val requiresUserReview = when {
            !isValidTx -> false
            lifecycleOutcome == AccountRegistrationLifecycleOutcome.REVIEW_PENDING ||
                lifecycleOutcome == AccountRegistrationLifecycleOutcome.INSERTED_PENDING -> true
            existingMatch is ExistingAccountMatchDecision.Ambiguous ||
                existingMatch is ExistingAccountMatchDecision.Conflict -> true
            ownershipLevel == OwnershipEvidenceLevel.CONFLICTING_INSTITUTION ||
                ownershipLevel == OwnershipEvidenceLevel.AMBIGUOUS_SUFFIX ||
                ownershipLevel == OwnershipEvidenceLevel.COUNTERPARTY_ONLY ||
                ownershipLevel == OwnershipEvidenceLevel.WEAK_OR_NEUTRAL ||
                ownershipLevel == OwnershipEvidenceLevel.INSUFFICIENT -> {
                existingMatch !is ExistingAccountMatchDecision.Matched
            }
            else -> false
        }

        return AccountRegistrationEvaluation(
            isValidTransaction = isValidTx,
            ownershipLevel = ownershipLevel,
            existingAccountMatch = existingMatch,
            registrationDecision = decision,
            reasons = reasons.distinct(),
            requiresUserReview = requiresUserReview,
            candidateAccountId = if (decision == RegistrationDecision.REGISTER_NEW ||
                decision == RegistrationDecision.ENRICH_EXISTING ||
                decision == RegistrationDecision.MATCH_EXISTING_ONLY
            ) {
                (existingMatch as? ExistingAccountMatchDecision.Matched)?.account?.id ?: candidateAccountId
            } else {
                null
            },
            normalizedSuffix = safeSuffix?.takeIf { it.isNotBlank() }
        )
    }

    /**
     * Returns true ONLY when the extracted identity carries reliable, non-conflicting,
     * non-weak institution ownership evidence suitable for attaching `Bank: <name>` to notes.
     */
    fun isReliableInstitutionForNote(identity: FinancialAccountIdentity): Boolean {
        if (identity.institutionName.isNullOrBlank()) return false
        if (identity.hasConflictFlag()) return false
        if (identity.hasUnconfirmedWalletFlag()) return false
        val bankEv = identity.effectiveBankEvidence()
        return bankEv.isStrongOwnerEvidence
    }

    private fun resolveExistingMatch(
        existingAccounts: List<KnownFinancialAccount>?,
        rejectedAccountIds: Set<String>,
        candidateAccountId: String?,
        effectiveInstrument: InstrumentType,
        normalizedInstId: String?,
        safeSuffix: String?,
        hasConflict: Boolean,
        hasAmbiguousSuffix: Boolean,
        isCounterpartyOnly: Boolean
    ): ExistingAccountMatchDecision {
        if (existingAccounts.isNullOrEmpty()) return ExistingAccountMatchDecision.None
        if (hasConflict || hasAmbiguousSuffix || isCounterpartyOnly) {
            return ExistingAccountMatchDecision.Conflict
        }

        // RCS-011: Detect competing legacy/canonical rows sharing the same canonical identity
        // BEFORE short-circuiting on an exact candidateAccountId match.
        if (normalizedInstId != null &&
            (effectiveInstrument == InstrumentType.BANK_ACCOUNT || effectiveInstrument == InstrumentType.CARD) &&
            !safeSuffix.isNullOrBlank()
        ) {
            val canonicalMatches = existingAccounts.filter { acct ->
                acct.instrumentType == effectiveInstrument &&
                    acct.accountSuffix == safeSuffix &&
                    (CanonicalInstitutionRegistry.canonicalStorageId(acct.institutionId, acct.instrumentType)
                        ?: acct.institutionId?.trim()?.lowercase())
                        .equals(normalizedInstId, ignoreCase = true)
            }
            if (canonicalMatches.size > 1) {
                return ExistingAccountMatchDecision.Conflict
            }
        }

        if (candidateAccountId != null) {
            val exact = existingAccounts.firstOrNull { it.id == candidateAccountId }
            if (exact != null) {
                return if (exact.instrumentType == effectiveInstrument) {
                    ExistingAccountMatchDecision.Matched(exact)
                } else {
                    ExistingAccountMatchDecision.Conflict
                }
            }
        }

        if (effectiveInstrument == InstrumentType.WALLET || effectiveInstrument == InstrumentType.CASH) {
            val candidates = existingAccounts.filter { acct ->
                acct.instrumentType == effectiveInstrument &&
                    (normalizedInstId == null || acct.institutionId.equals(normalizedInstId, ignoreCase = true))
            }
            return when (candidates.size) {
                0 -> ExistingAccountMatchDecision.None
                1 -> ExistingAccountMatchDecision.Matched(candidates.first())
                else -> ExistingAccountMatchDecision.Ambiguous
            }
        }

        if (safeSuffix.isNullOrBlank()) return ExistingAccountMatchDecision.None

        val bySuffixAndType = existingAccounts.filter { acct ->
            acct.accountSuffix == safeSuffix &&
                (effectiveInstrument == InstrumentType.UNKNOWN || acct.instrumentType == effectiveInstrument)
        }
        if (bySuffixAndType.isEmpty()) return ExistingAccountMatchDecision.None

        val filtered = if (normalizedInstId != null) {
            bySuffixAndType.filter { acct ->
                val acctCanonical = CanonicalInstitutionRegistry.canonicalStorageId(acct.institutionId, acct.instrumentType)
                    ?: acct.institutionId?.trim()?.lowercase()
                acctCanonical != null && acctCanonical.equals(normalizedInstId, ignoreCase = true)
            }
        } else {
            // RCS-010: Do not unambiguously match a lone surviving account sharing this suffix
            // when another compatible account with the same suffix has been explicitly rejected.
            val hasRejectedSibling = rejectedAccountIds.any { rejId ->
                rejId.endsWith("_$safeSuffix") && when (effectiveInstrument) {
                    InstrumentType.BANK_ACCOUNT -> rejId.contains("_bank_account_")
                    InstrumentType.CARD -> rejId.contains("_card_")
                    InstrumentType.UNKNOWN -> true
                    else -> false
                }
            }
            if (hasRejectedSibling) {
                return ExistingAccountMatchDecision.Ambiguous
            }
            bySuffixAndType
        }

        return when {
            filtered.isEmpty() -> ExistingAccountMatchDecision.None
            filtered.size == 1 -> ExistingAccountMatchDecision.Matched(filtered.first())
            // RCS-011: Multiple competing legacy/canonical rows sharing the same canonical identity
            // must be surfaced as a Conflict so callers preserve existing records without guessing.
            normalizedInstId != null -> ExistingAccountMatchDecision.Conflict
            else -> ExistingAccountMatchDecision.Ambiguous
        }
    }
}
