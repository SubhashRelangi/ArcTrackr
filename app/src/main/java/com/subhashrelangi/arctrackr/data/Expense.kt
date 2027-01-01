package com.subhashrelangi.arctrackr.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "expenses",
    indices = [
        Index(value = ["notificationKey"]),
        Index(value = ["dateMillis"]),
        Index(value = ["isPending"]),
        Index(value = ["relationshipId"]),
        Index(value = ["accountId"]),
        Index(value = ["accountSuffix"]),
        Index(value = ["categoryId"])
    ]
)
data class Expense(
    @PrimaryKey(autoGenerate = true)
    var id: Int = 0,
    var amount: Double,
    var merchant: String,
    var dateMillis: Long,
    var type: String = "Debit", // "Debit" or "Credit"
    var notificationKey: String = "",
    var isPending: Boolean = false,
    var rawText: String? = null,
    var tag: String? = null,
    var note: String? = null,
    var source: String = "MANUAL",
    var relationshipType: String? = null,
    var relationshipId: String? = null,
    var accountId: String? = null,
    var accountSuffix: String? = null,
    var categoryId: String? = null,
    var categorySource: String = "NONE",
    var timestampSource: String? = null,
    @ColumnInfo(defaultValue = "UNKNOWN_LEGACY")
    var timestampPrecision: String = "UNKNOWN_LEGACY"
) {
    // A data-class copy (including an amount edit) recomputes the Room column.
    var amountMinor: Long? = amount.toPaiseOrNull()
        get() = field?.takeIf { it / 100.0 == amount } ?: amount.toPaiseOrNull()

    /**
     * Backward-compatible property accessing the category identifier/name.
     * In M9, [categoryId] is the canonical relational source of truth.
     */
    var category: String?
        @androidx.room.Ignore get() = tag ?: categoryId
        set(value) {
            tag = value
            val mapping = BuiltInCategories.findLegacyMapping(value)
            if (mapping != null) {
                categoryId = mapping.id
                tag = mapping.name
            } else if (value.isNullOrBlank()) {
                categoryId = null
                tag = null
            } else {
                categoryId = value
            }
        }
}

object TransactionRelationshipType {
    const val NONE = "NONE"
    const val PURCHASE = "PURCHASE"
    const val REFUND = "REFUND"
    const val REVERSAL = "REVERSAL"
    const val CASHBACK_LINKED = "CASHBACK_LINKED"
    const val REWARD_INCOME = "REWARD_INCOME"
    const val FEE = "FEE"

    fun isReturn(type: String?) = type == REFUND || type == REVERSAL
    const val SELF_TRANSFER = "SELF_TRANSFER"
    const val CARD_REPAYMENT = "CARD_REPAYMENT"

    fun isInternal(type: String?) = type == SELF_TRANSFER || type == CARD_REPAYMENT

    val ALL_VALID: Set<String> = setOf(
        NONE, PURCHASE, REFUND, REVERSAL, SELF_TRANSFER, CARD_REPAYMENT,
        CASHBACK_LINKED, REWARD_INCOME, FEE
    )

    fun isValid(type: String?): Boolean = type == null || type in ALL_VALID
}
