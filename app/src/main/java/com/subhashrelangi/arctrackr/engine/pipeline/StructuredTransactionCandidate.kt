package com.subhashrelangi.arctrackr.engine.pipeline

import com.subhashrelangi.arctrackr.engine.account.*

/**
 * Direction candidate for a structured transaction (Step 5).
 */
enum class TransactionDirection {
    DEBIT,
    CREDIT,
    UNKNOWN
}

/**
 * Textual transaction status extracted from notification content (Step 5).
 */
enum class TransactionStatus {
    SUCCESS,
    FAILED,
    PENDING,
    REVERSED,
    REFUNDED,
    DECLINED
}

/**
 * Category for secondary monetary values identified in the notification (e.g. balance, fee, cashback).
 */
enum class SecondaryAmountType {
    BALANCE,
    FEE,
    CASHBACK,
    TAX_OR_GST,
    DISCOUNT,
    TOTAL,
    LIMIT,
    AVAILABLE_CREDIT,
    CARD_OUTSTANDING,
    STATEMENT_AMOUNT,
    MINIMUM_DUE,
    TOTAL_DUE,
    OTHER
}

/**
 * Provenance / source of the extracted transaction timestamp (Step 10.1).
 */
enum class TimestampSource {
    CONTENT,
    NOTIFICATION_POST_TIME,
    SMS_RECEIVE_TIME,
    FALLBACK
}

/**
 * Semantic precision of a transaction timestamp (Phase 1.7.2).
 *
 * Ensures inferred midnight (date-only) can NEVER be confused with an explicit 00:00 transaction
 * or a receipt timestamp fallback, both in memory and after Room persistence.
 */
enum class TimestampPrecision(val rank: Int) {
    EXPLICIT_DATE_TIME(4),
    EXPLICIT_TIME_ONLY(3),
    EXPLICIT_DATE_ONLY(2),
    RECEIPT_FALLBACK(1),
    UNKNOWN_LEGACY(0);

    val hasExplicitTime: Boolean
        get() = this == EXPLICIT_DATE_TIME || this == EXPLICIT_TIME_ONLY

    val isDateOnly: Boolean
        get() = this == EXPLICIT_DATE_ONLY

    companion object {
        fun fromName(name: String?): TimestampPrecision =
            entries.firstOrNull { it.name == name } ?: UNKNOWN_LEGACY
    }
}

/**
 * Represents a secondary monetary value detected in notification context.
 * Kept separate from the primary transaction amount.
 */
data class SecondaryAmount(
    val type: SecondaryAmountType,
    val amount: Double,
    val rawText: String,
    val evidence: String
)

/**
 * Explains where an extracted field came from and what evidence supports it.
 */
data class FieldEvidence(
    val fieldName: String,
    val extractedValue: String,
    val sourceSnippet: String,
    val ruleOrPattern: String? = null
)

/**
 * Structured transaction candidate produced from a single classified notification (Step 5).
 *
 * All financial fields are nullable when evidence is absent.
 * Missing values are never filled with placeholders like "Unknown" or 0.
 * Traceable back to the source notification via metadata.
 */
data class StructuredTransactionCandidate(
    val sourceNotificationKey: String,
    val packageName: String,
    val postTime: Long,
    val transactionTimestamp: Long = postTime,
    val transactionTimestampSource: TimestampSource = TimestampSource.NOTIFICATION_POST_TIME,
    val timestampPrecision: TimestampPrecision = when (transactionTimestampSource) {
        TimestampSource.CONTENT -> TimestampPrecision.EXPLICIT_DATE_TIME
        else -> TimestampPrecision.RECEIPT_FALLBACK
    },
    val amount: Double? = null,
    val currency: String? = null,
    val merchant: String? = null,
    val counterparty: String? = null,
    val direction: TransactionDirection = TransactionDirection.UNKNOWN,
    val status: TransactionStatus? = null,
    val referenceId: String? = null,
    val utr: String? = null,
    val rrn: String? = null,
    val upiTransactionId: String? = null,
    val upiId: String? = null,
    val accountSuffix: String? = null,
    val cardSuffix: String? = null,
    val secondaryAmounts: List<SecondaryAmount> = emptyList(),
    val evidence: Map<String, FieldEvidence> = emptyMap(),
    val isUpdate: Boolean = false,
    val groupKey: String? = null,
    val isGroup: Boolean = false,
    val isGroupSummary: Boolean = false,
    val rawContent: String? = null,
    val bank: String? = null,
    val paymentRail: String? = null,
    val transactionDateString: String? = null,
    val transactionTimeString: String? = null,
    val temporalEvidence: TemporalTransactionEvidence? = null,
    val eventAssessment: TransactionEventAssessment? = null,
    val accountEnrichment: AccountEnrichment? = null,
    val accountMatchResult: KnownFinancialAccountMatchResult? = null,
    val confidenceProfile: TransactionConfidenceProfile? = null
) {
    /**
     * Retrieves the evidence object for a specific field if present.
     */
    fun getEvidence(fieldName: String): FieldEvidence? = evidence[fieldName]

    val transactionDate: String?
        get() = transactionDateString

    val transactionTime: String
        get() = transactionTimeString ?: "UNKNOWN"

    val balance: Double?
        get() = secondaryAmounts.firstOrNull { it.type == SecondaryAmountType.BALANCE }?.amount
}
