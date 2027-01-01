package com.subhashrelangi.arctrackr.engine.account

import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.finance.DateBounds

/**
 * Derived account ownership state model (Phase 1.10.3 Batch 1 — Room v14, zero schema change).
 *
 * Strictly distinguishes explicit user ownership from extraction confidence:
 * HIGH extraction confidence does NOT imply [USER_CONFIRMED].
 */
enum class AccountOwnershipState {
    /** Explicitly confirmed by the user (`AccountSource.USER_CONFIRMED`). */
    USER_CONFIRMED,

    /** Automatically detected from SMS or notifications and awaiting explicit confirmation. */
    DETECTED_UNCONFIRMED,

    /** Explicitly identified by the user as not belonging to them (`rejected_financial_accounts`). */
    REJECTED,

    /** Competing or contradictory identity evidence (e.g., active + rejected canonical alias, multiple legacy rows). */
    CONFLICTED,

    /** Insufficient identity information to establish account ownership. */
    UNRESOLVED
}

/**
 * Strongly typed backend error classifications for the Phase 1.10.3 Batch 2 UI.
 */
enum class AccountManagementErrorCode {
    ACCOUNT_NOT_FOUND,
    ACCOUNT_REJECTED,
    IDENTITY_CONFLICT,
    AMBIGUOUS_OWNERSHIP,
    STALE_PREVIEW,
    INVALID_ACCOUNT,
    REASSIGNMENT_BLOCKED,
    MANUAL_DATA_REQUIRES_CONFIRMATION,
    DATABASE_FAILURE
}

/**
 * Typed exception carrying an [AccountManagementErrorCode] inside `Result.failure(...)`.
 */
class AccountManagementException(
    val code: AccountManagementErrorCode,
    override val message: String,
    override val cause: Throwable? = null
) : IllegalStateException(message, cause)

/**
 * Deterministic account ownership / identity conflict categories.
 */
enum class AccountConflictKind {
    SHARED_SUFFIX_DIFFERENT_BANKS,
    SHARED_SUFFIX_DIFFERENT_INSTRUMENTS,
    LEGACY_CANONICAL_EQUIVALENTS,
    ACTIVE_VS_REJECTED_EQUIVALENT,
    CONFIRMED_VS_INFERRED_CONFLICT,
    PAYMENT_APP_UNCONFIRMED_WALLET,
    LOW_CONFIDENCE_INSTITUTION
}

/**
 * Explainable conflict entry suitable for user-facing presentation in Batch 2 UI.
 */
data class AccountConflictItem(
    val kind: AccountConflictKind,
    val primaryAccountId: String,
    val relatedAccountIds: List<String>,
    val sharedSuffix: String?,
    val requiresUserDecision: Boolean,
    val explanation: String
)

/**
 * Exact immutable snapshot captured during [AccountOwnershipService.previewRejectionImpact]
 * and structurally revalidated inside Room `withTransaction` before execution (F103-005).
 */
data class RejectionPreviewSnapshot(
    val account: KnownFinancialAccount,
    val metadata: AccountMetadata?,
    val linkedExpenses: List<ExpenseSnapshot>,
    val observations: List<ObservationSnapshot>,
    val isRejected: Boolean
)

/**
 * Exact immutable snapshot captured during [AccountOwnershipService.previewIdentityCorrection]
 * and structurally revalidated inside Room `withTransaction` before execution (F103-005, F103-006).
 */
data class IdentityCorrectionPreviewSnapshot(
    val sourceAccount: KnownFinancialAccount,
    val proposedAccountId: String,
    val metadata: AccountMetadata?,
    val linkedExpenses: List<ExpenseSnapshot>,
    val manualObservations: List<ObservationSnapshot>,
    val canonicalEquivalentIds: List<String>,
    val isProposedRejected: Boolean
)

/**
 * Exact immutable snapshot captured during [AccountOwnershipService.previewBulkReassignment]
 * and structurally revalidated inside Room `withTransaction` before execution
 * (F103-004, F103-005, UI-SAFE-001).
 */
data class BulkReassignmentPreviewSnapshot(
    val destinationAccount: KnownFinancialAccount?,
    val isDestinationRejected: Boolean,
    val selectedExpenses: List<ExpenseSnapshot>,
    val nonManualObservationIds: List<String>,
    val destinationAccountId: String = destinationAccount?.id ?: "",
    val selectedExpenseIds: List<Int> = emptyList(),
    val eligibleExpenseIds: List<Int> = emptyList(),
    val blockedExpenseIds: List<Int> = emptyList(),
    val conflictingExpenseIds: List<Int> = emptyList(),
    val relationshipImpactIds: List<Int> = emptyList(),
    val allowEvidenceConflictOverride: Boolean = false,
    val eligibleOnly: Boolean = false
)

data class ExpenseSnapshot(
    val id: Int,
    val accountId: String?,
    val accountSuffix: String?,
    val type: String,
    val amountMinor: Long?,
    val dateMillis: Long,
    val isPending: Boolean,
    val rawText: String?,
    val relationshipType: String?,
    val relationshipId: String?
)

data class ObservationSnapshot(
    val id: String,
    val accountId: String,
    val amountMinor: Long,
    val balanceType: String,
    val effectiveAtMillis: Long,
    val observedAtMillis: Long,
    val reconciliationState: String,
    val note: String?
)

/**
 * Impact preview shown before rejecting an account ("This account does not belong to me").
 *
 * Carries an exact [snapshot] revalidated atomically inside `database.withTransaction` so
 * same-count mutations (e.g., edited manual balance or renamed metadata) trigger [AccountManagementErrorCode.STALE_PREVIEW].
 */
data class AccountRejectionImpactPreview(
    val accountId: String,
    val displayName: String,
    val linkedTransactionCount: Int,
    val pendingTransactionCount: Int,
    val affectedBalanceObservationCount: Int,
    val affectedManualBalanceCount: Int,
    val hasAccountMetadata: Boolean,
    val affectedRelationshipCount: Int,
    val linkedExpenseIds: List<Int>,
    val requiresManualDataConfirmation: Boolean,
    val previewFingerprint: Int,
    val snapshot: RejectionPreviewSnapshot? = null
)

/**
 * Impact preview before correcting an account's identity fields.
 */
data class AccountIdentityCorrectionPreview(
    val sourceAccountId: String,
    val proposedAccountId: String,
    val affectedExpenseCount: Int,
    val affectedBalanceObservationCount: Int,
    val affectedManualBalanceCount: Int,
    val hasCollisionWithExisting: Boolean,
    val collidesWithRejection: Boolean,
    val isBlocked: Boolean,
    val blockReason: String?,
    val errorCode: AccountManagementErrorCode?,
    val snapshot: IdentityCorrectionPreviewSnapshot? = null
)

/**
 * Classifications explaining why a transaction needs account reconciliation.
 * Accounting status (`isPending`) remains strictly independent from linkage status.
 */
enum class ReconciliationReason {
    MISSING_ACCOUNT_ID,
    ORPHAN_ACCOUNT_ID,
    MISSING_ACCOUNT_SUFFIX,
    AMBIGUOUS_ACCOUNT_SUFFIX,
    ACCOUNT_IDENTITY_CONFLICT,
    REJECTED_IDENTITY,
    ACCOUNT_EVIDENCE_MISMATCH,
    INCORRECTLY_INFERRED_WALLET,
    MULTIPLE_CANDIDATE_ACCOUNTS,
    INSUFFICIENT_OWNERSHIP_EVIDENCE
}

/**
 * Certainty rating for reconciliation candidate suggestions.
 */
enum class ReconciliationCertainty {
    HIGH,
    MEDIUM,
    LOW,
    AMBIGUOUS
}

/**
 * Candidate destination account paired with non-PII supporting evidence.
 */
data class ReconciliationCandidate(
    val account: KnownFinancialAccount,
    val reasons: List<String>,
    val certainty: ReconciliationCertainty
)

/**
 * Backend reconciliation entry for a transaction needing user review of its account association.
 * Never exposes raw SMS text through diagnostic logs.
 */
data class TransactionReconciliationItem(
    val expenseId: Int,
    val currentAccountId: String?,
    val accountSuffix: String?,
    val isPendingTransaction: Boolean,
    val reasons: List<ReconciliationReason>,
    val candidates: List<ReconciliationCandidate>,
    val certainty: ReconciliationCertainty,
    val requiresManualConfirmation: Boolean,
    val reassignmentPermitted: Boolean,
    val hasConflictingEvidence: Boolean
)

/**
 * Preview for a user-selected bulk reassignment operation.
 */
data class BulkReassignmentPreview(
    val selectedExpenseIds: List<Int>,
    val destinationAccountId: String,
    val selectedCount: Int,
    val eligibleCount: Int,
    val blockedCount: Int,
    val conflictCount: Int,
    val sourceAccountIds: Set<String>,
    val expectedObservationChanges: Int,
    val expectedRelationshipChanges: Int,
    val blockedReasons: Map<Int, AccountManagementErrorCode>,
    val previewFingerprint: Int,
    val eligibleExpenseIds: List<Int> = emptyList(),
    val blockedExpenseIds: List<Int> = emptyList(),
    val conflictingExpenseIds: List<Int> = emptyList(),
    val relationshipImpactIds: List<Int> = emptyList(),
    val snapshot: BulkReassignmentPreviewSnapshot? = null
)

/**
 * Unified account-level ownership + exact `Long` paise financial summary contract
 * (Phase 1.10.3 Batch 1 — reuses [com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine]
 * and [com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine]).
 *
 * Explicitly separates:
 * - Zero linked transactions vs unknown balance (`latestBalancePaise == null`).
 * - Confirmed zero balance (`latestBalancePaise == 0L && isBalanceKnown`).
 * - All-time vs selected-period metrics (`periodBounds`).
 */
data class AccountOwnershipSummary(
    val account: KnownFinancialAccount,
    val metadata: AccountMetadata?,
    val displayName: String,
    val ownershipState: AccountOwnershipState,
    val conflicts: List<AccountConflictItem>,
    val linkedTransactionCount: Int,
    val completedTransactionCount: Int,
    val pendingTransactionCount: Int,
    val creditCount: Int,
    val debitCount: Int,
    val totalInflowPaise: Long,
    val totalOutflowPaise: Long,
    val netMovementPaise: Long,
    val latestTransactionMillis: Long?,
    val latestBalancePaise: Long?,
    val balanceAsOfMillis: Long?,
    val balanceSource: String?,
    val balanceReliability: BalanceReliabilityState,
    val isBalanceKnown: Boolean,
    val isBalanceStale: Boolean,
    val hasConflictingBalance: Boolean,
    val unresolvedTransactionCount: Int,
    val requiresReconciliation: Boolean,
    val periodBounds: DateBounds? = null,
    val allTimeLinkedTransactionCount: Int = linkedTransactionCount,
    val refundsPaise: Long = 0L,
    val internalInPaise: Long = 0L,
    val internalOutPaise: Long = 0L,
    val isCreditCard: Boolean = false,
    val anchorObservationType: String? = null,
    val discrepancyPaise: Long? = null,
    val creditLimitPaise: Long? = null,
    val availableCreditPaise: Long? = null,
    val statementAmountPaise: Long? = null,
    val minimumDuePaise: Long? = null
) {
    val hasZeroLinkedTransactions: Boolean get() = linkedTransactionCount == 0
    val isConfirmedZeroBalance: Boolean get() = isBalanceKnown && latestBalancePaise == 0L
}

/**
 * Outcome of an explicit ownership action carrying typed details.
 */
sealed class AccountOwnershipOpResult<out T> {
    data class Success<T>(val value: T) : AccountOwnershipOpResult<T>()
    data class Failure(
        val code: AccountManagementErrorCode,
        val message: String,
        val cause: Throwable? = null
    ) : AccountOwnershipOpResult<Nothing>()
}

/**
 * Read-only snapshot bundle used by pure deterministic helper functions.
 */
internal data class AccountRegistrySnapshot(
    val accounts: List<KnownFinancialAccount>,
    val rejected: List<RejectedFinancialAccount>,
    val expenses: List<Expense>
)
