package com.subhashrelangi.arctrackr.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Supported financial balance & secondary amount observation types (Phase 1.9.4).
 *
 * Only liquid anchor types (`AVAILABLE_BALANCE`, `LEDGER_BALANCE`, `CLOSING_BALANCE`,
 * `OPENING_BALANCE`, `MANUAL_OPENING`, `MANUAL_CORRECTION`) anchor bank/wallet/cash balances.
 * `CARD_OUTSTANDING` anchors credit card liabilities.
 * `CREDIT_LIMIT`, `AVAILABLE_CREDIT`, `STATEMENT_AMOUNT`, `MINIMUM_DUE`, and `TOTAL_DUE`
 * are NEVER treated as liquid cash!
 */
enum class BalanceObservationType {
    AVAILABLE_BALANCE,
    LEDGER_BALANCE,
    CLOSING_BALANCE,
    OPENING_BALANCE,
    CARD_OUTSTANDING,
    AVAILABLE_CREDIT,
    CREDIT_LIMIT,
    STATEMENT_AMOUNT,
    MINIMUM_DUE,
    TOTAL_DUE,
    MANUAL_OPENING,
    MANUAL_CORRECTION;

    val isLiquidAnchor: Boolean
        get() = this == AVAILABLE_BALANCE ||
            this == LEDGER_BALANCE ||
            this == CLOSING_BALANCE ||
            this == OPENING_BALANCE ||
            this == MANUAL_OPENING ||
            this == MANUAL_CORRECTION

    val isLiabilityAnchor: Boolean
        get() = this == CARD_OUTSTANDING

    val isManual: Boolean
        get() = this == MANUAL_OPENING || this == MANUAL_CORRECTION

    companion object {
        fun fromNameOrNull(name: String?): BalanceObservationType? =
            entries.firstOrNull { it.name == name }
    }
}

enum class BalanceReliabilityState {
    VERIFIED,
    ESTIMATED,
    MANUAL,
    UNKNOWN;

    companion object {
        fun fromNameOrNull(name: String?): BalanceReliabilityState? =
            entries.firstOrNull { it.name == name }
    }
}

enum class BalanceReconciliationState {
    NONE,
    DISCREPANCY,
    RECONCILED,
    AMBIGUOUS_ORDER
}

/**
 * Room v13 entity storing observed, manual, and secondary balance snapshots per account.
 *
 * Strictly uses exact signed integer paise (`amountMinor`).
 * Never stores raw SMS bodies, credentials, or full account numbers.
 */
@Entity(
    tableName = "account_balance_observations",
    foreignKeys = [
        ForeignKey(
            entity = KnownFinancialAccount::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["accountId"]),
        Index(value = ["effectiveAtMillis"]),
        Index(value = ["accountId", "effectiveAtMillis"]),
        Index(value = ["accountId", "sourceKey", "balanceType"], unique = true)
    ]
)
data class AccountBalanceObservation(
    @PrimaryKey
    val id: String,
    val accountId: String,
    val amountMinor: Long,
    val balanceType: String,
    val reliability: String,
    val source: String,
    val sourceKey: String? = null,
    val transactionId: Int? = null,
    val effectiveAtMillis: Long,
    val observedAtMillis: Long,
    val timestampPrecision: String = "UNKNOWN_LEGACY",
    val reconciliationState: String = BalanceReconciliationState.NONE.name,
    val discrepancyMinor: Long? = null,
    val note: String? = null
)

/**
 * Additive Room v13 account metadata table (avoids breaking v12 known_financial_accounts FKs/tests).
 */
@Entity(
    tableName = "account_metadata",
    foreignKeys = [
        ForeignKey(
            entity = KnownFinancialAccount::class,
            parentColumns = ["id"],
            childColumns = ["accountId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class AccountMetadata(
    @PrimaryKey
    val accountId: String,
    val displayName: String? = null,
    val accountSubtype: String? = null,
    val isArchived: Boolean = false,
    val isTracked: Boolean = true,
    val creditLimitMinor: Long? = null,
    val billingCycleDay: Int? = null,
    val statementDay: Int? = null,
    val paymentDueDay: Int? = null,
    val updatedAt: Long = System.currentTimeMillis()
)
