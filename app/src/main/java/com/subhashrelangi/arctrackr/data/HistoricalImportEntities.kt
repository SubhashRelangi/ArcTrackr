package com.subhashrelangi.arctrackr.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Execution state of a durable historical SMS import session (Phase 1.6).
 */
enum class HistoricalImportState {
    QUEUED,
    IMPORTING,
    RECOVERING,
    COMPLETED,
    PARTIAL,
    FAILED,
    CANCELLED;

    val isActive: Boolean
        get() = this == QUEUED || this == IMPORTING || this == RECOVERING

    val isTerminal: Boolean
        get() = !isActive
}

/**
 * Mutually exclusive outcome recorded for each approved import candidate (Phase 1.6).
 */
enum class HistoricalImportItemOutcome {
    UNPROCESSED,
    INSERTED,
    UPDATED,
    ENRICHED,
    DUPLICATE,
    PENDING_REVIEW,
    REJECTED,
    FAILED;

    val isProcessed: Boolean
        get() = this != UNPROCESSED
}

/**
 * Non-sensitive persistent metadata for a historical SMS import session.
 * Never stores raw SMS text, merchants, amounts, account numbers, UPI IDs, or references.
 * Intentionally excluded from .arcvault backups.
 */
@Entity(
    tableName = "historical_import_sessions",
    indices = [
        Index(value = ["state"]),
        Index(value = ["updatedAt"])
    ]
)
data class HistoricalImportSession(
    @PrimaryKey
    val sessionId: String,
    val createdAt: Long,
    val updatedAt: Long,
    val startTimeMillis: Long,
    val endTimeMillis: Long,
    val origin: String,
    val state: String,
    val totalSelected: Int,
    val insertedCount: Int = 0,
    val updatedCount: Int = 0,
    val enrichedCount: Int = 0,
    val duplicateCount: Int = 0,
    val pendingReviewCount: Int = 0,
    val rejectedCount: Int = 0,
    val failedCount: Int = 0,
    val unprocessedCount: Int = totalSelected,
    val totalAmountImported: Double = 0.0,
    val totalIncomeImported: Double = 0.0,
    val discoveryMessagesScanned: Int = 0,
    val discoveryFinancialMessages: Int = 0,
    val lastErrorCategory: String? = null,
    val cancellationReason: String? = null,
    val completedAt: Long? = null
) {
    val processedCount: Int
        get() = insertedCount + updatedCount + enrichedCount + duplicateCount +
            pendingReviewCount + rejectedCount + failedCount

    /**
     * Verifies the Phase 1.6 mutually exclusive accounting invariant.
     */
    fun isReconciled(): Boolean = totalSelected == processedCount + unprocessedCount

    val stateEnum: HistoricalImportState
        get() = runCatching { HistoricalImportState.valueOf(state) }
            .getOrDefault(HistoricalImportState.FAILED)
}

/**
 * Per-candidate durable completion record scoped to a [HistoricalImportSession].
 * Tracks individual candidates (including multiple candidates originating from one SMS)
 * without storing any sensitive financial payload.
 */
@Entity(
    tableName = "historical_import_items",
    primaryKeys = ["sessionId", "candidateKey"],
    foreignKeys = [
        ForeignKey(
            entity = HistoricalImportSession::class,
            parentColumns = ["sessionId"],
            childColumns = ["sessionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["sessionId", "outcome"]),
        Index(value = ["sessionId", "ordinal"])
    ]
)
data class HistoricalImportItem(
    val sessionId: String,
    val candidateKey: String,
    val ordinal: Int,
    val smsId: String,
    val smsDateMillis: Long,
    val groupId: String,
    val isReturn: Boolean,
    val outcome: String = HistoricalImportItemOutcome.UNPROCESSED.name,
    val expenseId: Int? = null,
    val errorCategory: String? = null,
    val updatedAt: Long
) {
    val outcomeEnum: HistoricalImportItemOutcome
        get() = runCatching { HistoricalImportItemOutcome.valueOf(outcome) }
            .getOrDefault(HistoricalImportItemOutcome.UNPROCESSED)
}
