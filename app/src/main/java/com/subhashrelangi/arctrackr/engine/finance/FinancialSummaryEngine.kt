package com.subhashrelangi.arctrackr.engine.finance

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.decimalAmount
import java.math.BigDecimal

/**
 * Authoritative financial classification for every ledger row (Phase 1.9.3).
 *
 * Rules:
 * - Never coerces non-Credit rows into expenses.
 * - Never coerces non-Debit rows into income.
 * - Unknown or unsupported types never contribute silently to confirmed totals.
 */
enum class FinancialClassification {
    ORDINARY_DEBIT,
    ORDINARY_CREDIT,
    REFUND_OFFSET,
    CASHBACK_LINKED,
    INTERNAL_OUT,
    INTERNAL_IN,
    INTERNAL_TRANSFER_UNLINKED,
    PENDING_DEBIT,
    PENDING_CREDIT,
    PENDING_UNKNOWN,
    UNKNOWN_UNRESOLVED,
    UNSUPPORTED_TYPE
}

/**
 * Batch 2 compatibility contract for Hybrid Account Balances (Policy A).
 * Batch 1 strictly reports recorded movement deltas and never fabricates bank balances.
 */
enum class BalanceReliability {
    MOVEMENT_ONLY,
    OPENING_ESTIMATED,
    BANK_REPORTED,
    UNKNOWN
}

data class AccountMovementSummary(
    val accountId: String,
    val netMovementPaise: Long,
    val externalInPaise: Long,
    val externalOutPaise: Long,
    val internalInPaise: Long,
    val internalOutPaise: Long,
    val verifiedBalancePaise: Long? = null,
    val reliability: BalanceReliability = BalanceReliability.MOVEMENT_ONLY
)

data class ReviewCounts(
    val pendingCount: Int,
    val unknownCount: Int,
    val unlinkedAccountCount: Int,
    val totalReviewCount: Int
)

/**
 * Unified, exact integer-paise financial summary contract (Phase 1.9.3).
 */
data class FinancialSummary(
    val grossIncomePaise: Long,
    val grossExpensesPaise: Long,
    val refundsPaise: Long,
    val netSpendingPaise: Long,
    val externalCashFlowPaise: Long,
    val internalInPaise: Long,
    val internalOutPaise: Long,
    val internalNetPaise: Long,
    val confirmedDebitCount: Int,
    val confirmedCreditCount: Int,
    val refundCount: Int,
    val internalCount: Int,
    val pendingCount: Int,
    val unknownCount: Int,
    val totalCount: Int,
    val bounds: DateBounds? = null,
    val accountScope: String? = null,
    val categoryScope: String? = null
) {
    val grossIncome: Double get() = BigDecimal.valueOf(grossIncomePaise, 2).toDouble()
    val grossExpenses: Double get() = BigDecimal.valueOf(grossExpensesPaise, 2).toDouble()
    val refunds: Double get() = BigDecimal.valueOf(refundsPaise, 2).toDouble()
    val netSpending: Double get() = BigDecimal.valueOf(netSpendingPaise, 2).toDouble()
    val externalCashFlow: Double get() = BigDecimal.valueOf(externalCashFlowPaise, 2).toDouble()
    val internalIn: Double get() = BigDecimal.valueOf(internalInPaise, 2).toDouble()
    val internalOut: Double get() = BigDecimal.valueOf(internalOutPaise, 2).toDouble()
}

object FinancialSummaryEngine {

    fun classify(expense: Expense): FinancialClassification {
        val type = expense.type.trim()
        val rel = expense.relationshipType

        if (type.equals("Unknown", ignoreCase = true)) {
            return if (expense.isPending) FinancialClassification.PENDING_UNKNOWN
            else FinancialClassification.UNKNOWN_UNRESOLVED
        }

        if (expense.isPending) {
            return when {
                type.equals("Debit", ignoreCase = true) -> FinancialClassification.PENDING_DEBIT
                type.equals("Credit", ignoreCase = true) -> FinancialClassification.PENDING_CREDIT
                else -> FinancialClassification.UNKNOWN_UNRESOLVED
            }
        }

        val isInternal = TransactionRelationshipType.isInternal(rel) || type.equals("Transfer", ignoreCase = true)
        if (isInternal) {
            return when {
                type.equals("Credit", ignoreCase = true) -> FinancialClassification.INTERNAL_IN
                type.equals("Debit", ignoreCase = true) -> FinancialClassification.INTERNAL_OUT
                else -> FinancialClassification.INTERNAL_TRANSFER_UNLINKED
            }
        }

        if (type.equals("Credit", ignoreCase = true) && TransactionRelationshipType.isReturn(rel)) {
            return FinancialClassification.REFUND_OFFSET
        }

        if (type.equals("Credit", ignoreCase = true) && rel == TransactionRelationshipType.CASHBACK_LINKED) {
            return FinancialClassification.CASHBACK_LINKED
        }

        return when {
            type.equals("Debit", ignoreCase = true) -> FinancialClassification.ORDINARY_DEBIT
            type.equals("Credit", ignoreCase = true) -> FinancialClassification.ORDINARY_CREDIT
            else -> FinancialClassification.UNSUPPORTED_TYPE
        }
    }

    /**
     * Authoritative integer-paise aggregation across all reporting surfaces.
     * Uses exact [BigDecimal] intermediate accumulation so legacy sub-paise rows never drift.
     */
    fun summarize(
        expenses: List<Expense>,
        bounds: DateBounds? = null,
        accountScope: String? = null,
        categoryScope: String? = null,
        uniqueSuffixToAccountId: Map<String, String> = emptyMap()
    ): FinancialSummary {
        var grossIncome = BigDecimal.ZERO
        var grossExpenses = BigDecimal.ZERO
        var refunds = BigDecimal.ZERO
        var internalIn = BigDecimal.ZERO
        var internalOut = BigDecimal.ZERO

        var debitCount = 0
        var creditCount = 0
        var refundCount = 0
        var internalCount = 0
        var pendingCount = 0
        var unknownCount = 0
        var totalCount = 0

        for (expense in expenses) {
            if (bounds != null && !bounds.contains(expense.dateMillis)) continue
            if (accountScope != null) {
                val matchesAccount = if (!expense.accountId.isNullOrBlank()) {
                    expense.accountId == accountScope
                } else {
                    val suffix = expense.accountSuffix?.trim()
                    !suffix.isNullOrBlank() && uniqueSuffixToAccountId[suffix] == accountScope
                }
                if (!matchesAccount) continue
            }
            if (categoryScope != null && expense.categoryId != categoryScope) continue

            totalCount++
            val amt = expense.decimalAmount()
            if (!expense.amount.isFinite() || expense.amount <= 0.0) continue

            when (classify(expense)) {
                FinancialClassification.ORDINARY_DEBIT -> {
                    grossExpenses = grossExpenses.add(amt)
                    debitCount++
                }
                FinancialClassification.ORDINARY_CREDIT -> {
                    grossIncome = grossIncome.add(amt)
                    creditCount++
                }
                FinancialClassification.REFUND_OFFSET -> {
                    refunds = refunds.add(amt)
                    refundCount++
                }
                FinancialClassification.CASHBACK_LINKED -> {
                    // Purchase-linked reward is tracked separately from earned income & gross spending (Policy F).
                    internalCount++
                }
                FinancialClassification.INTERNAL_OUT -> {
                    internalOut = internalOut.add(amt)
                    internalCount++
                }
                FinancialClassification.INTERNAL_IN -> {
                    internalIn = internalIn.add(amt)
                    internalCount++
                }
                FinancialClassification.INTERNAL_TRANSFER_UNLINKED -> {
                    internalCount++
                }
                FinancialClassification.PENDING_DEBIT,
                FinancialClassification.PENDING_CREDIT -> {
                    pendingCount++
                }
                FinancialClassification.PENDING_UNKNOWN -> {
                    pendingCount++
                    unknownCount++
                }
                FinancialClassification.UNKNOWN_UNRESOLVED -> {
                    unknownCount++
                }
                FinancialClassification.UNSUPPORTED_TYPE -> {
                    // Explicitly excluded from confirmed totals.
                }
            }
        }

        val grossIncomePaise = grossIncome.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
        val grossExpensesPaise = grossExpenses.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
        val refundsPaise = refunds.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
        val netSpendingPaise = grossExpensesPaise - refundsPaise
        val externalCashFlowPaise = grossIncomePaise - netSpendingPaise
        val internalInPaise = internalIn.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
        val internalOutPaise = internalOut.movePointRight(2).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()

        return FinancialSummary(
            grossIncomePaise = grossIncomePaise,
            grossExpensesPaise = grossExpensesPaise,
            refundsPaise = refundsPaise,
            netSpendingPaise = netSpendingPaise,
            externalCashFlowPaise = externalCashFlowPaise,
            internalInPaise = internalInPaise,
            internalOutPaise = internalOutPaise,
            internalNetPaise = internalInPaise - internalOutPaise,
            confirmedDebitCount = debitCount,
            confirmedCreditCount = creditCount,
            refundCount = refundCount,
            internalCount = internalCount,
            pendingCount = pendingCount,
            unknownCount = unknownCount,
            totalCount = totalCount,
            bounds = bounds,
            accountScope = accountScope,
            categoryScope = categoryScope
        )
    }

    /**
     * Exact signed external cash-flow net for a day group (`income - grossSpend + refunds`).
     * Excludes pending, internal transfers, `Unknown`, and unlinked `Transfer` rows (FIN-007).
     */
    fun dailyNetPaise(dayExpenses: List<Expense>): Long =
        summarize(dayExpenses).externalCashFlowPaise

    /**
     * Per-account recorded movement summary (Batch 2 hybrid balance foundation).
     */
    fun accountMovement(
        expenses: List<Expense>,
        accountId: String,
        bounds: DateBounds? = null,
        uniqueSuffixToAccountId: Map<String, String> = emptyMap()
    ): AccountMovementSummary {
        val summary = summarize(
            expenses = expenses,
            bounds = bounds,
            accountScope = accountId,
            uniqueSuffixToAccountId = uniqueSuffixToAccountId
        )
        return AccountMovementSummary(
            accountId = accountId,
            netMovementPaise = summary.externalCashFlowPaise + summary.internalNetPaise,
            externalInPaise = summary.grossIncomePaise + summary.refundsPaise,
            externalOutPaise = summary.grossExpensesPaise,
            internalInPaise = summary.internalInPaise,
            internalOutPaise = summary.internalOutPaise
        )
    }

    /**
     * Unified, deduplicated Review queue counts (FIN-026).
     */
    fun reviewCounts(expenses: List<Expense>): ReviewCounts {
        val pendingIds = mutableSetOf<Int>()
        val unknownIds = mutableSetOf<Int>()
        val unlinkedIds = mutableSetOf<Int>()

        for (e in expenses) {
            if (e.isPending) pendingIds.add(e.id)
            if (e.type.equals("Unknown", ignoreCase = true)) unknownIds.add(e.id)
            val isUnlinked = e.accountId.isNullOrBlank() &&
                e.accountSuffix.isNullOrBlank() &&
                !e.type.equals("Credit", ignoreCase = true) &&
                e.source != "MANUAL" &&
                e.note?.contains("[Account review ignored]") != true
            if (isUnlinked) unlinkedIds.add(e.id)
        }

        val uniqueReviewIds = pendingIds + unknownIds + unlinkedIds
        return ReviewCounts(
            pendingCount = pendingIds.size,
            unknownCount = unknownIds.size,
            unlinkedAccountCount = unlinkedIds.size,
            totalReviewCount = uniqueReviewIds.size
        )
    }
}
