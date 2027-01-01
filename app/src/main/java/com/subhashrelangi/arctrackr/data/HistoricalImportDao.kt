package com.subhashrelangi.arctrackr.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Outcome count projection recomputed directly from SQLite rows so session counters never drift.
 */
data class HistoricalImportOutcomeCounts(
    val insertedCount: Int,
    val updatedCount: Int,
    val enrichedCount: Int,
    val duplicateCount: Int,
    val pendingReviewCount: Int,
    val rejectedCount: Int,
    val failedCount: Int,
    val unprocessedCount: Int
)

/**
 * Data Access Object for durable historical SMS import sessions and candidate checkpoints (Phase 1.6).
 */
@Dao
interface HistoricalImportDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertSession(session: HistoricalImportSession)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItems(items: List<HistoricalImportItem>)

    @Update
    suspend fun updateSession(session: HistoricalImportSession)

    @Query("SELECT * FROM historical_import_sessions WHERE sessionId = :sessionId LIMIT 1")
    suspend fun getSession(sessionId: String): HistoricalImportSession?

    @Query("SELECT * FROM historical_import_sessions ORDER BY createdAt DESC LIMIT 1")
    suspend fun getLatestSession(): HistoricalImportSession?

    @Query("SELECT * FROM historical_import_sessions ORDER BY createdAt DESC LIMIT 1")
    fun observeLatestSession(): Flow<HistoricalImportSession?>

    @Query("""
        SELECT * FROM historical_import_sessions
        WHERE state IN ('QUEUED', 'IMPORTING', 'RECOVERING')
        ORDER BY updatedAt DESC
        LIMIT 1
    """)
    suspend fun getActiveSession(): HistoricalImportSession?

    @Query("""
        SELECT * FROM historical_import_sessions
        WHERE state IN ('QUEUED', 'IMPORTING', 'RECOVERING', 'PARTIAL')
        ORDER BY updatedAt DESC
        LIMIT 1
    """)
    suspend fun getResumableSession(): HistoricalImportSession?

    @Query("SELECT * FROM historical_import_items WHERE sessionId = :sessionId ORDER BY ordinal ASC")
    suspend fun getItemsForSession(sessionId: String): List<HistoricalImportItem>

    @Query("""
        SELECT * FROM historical_import_items
        WHERE sessionId = :sessionId AND outcome = 'UNPROCESSED'
        ORDER BY ordinal ASC
    """)
    suspend fun getUnprocessedItems(sessionId: String): List<HistoricalImportItem>

    @Query("""
        SELECT * FROM historical_import_items
        WHERE sessionId = :sessionId AND outcome = 'FAILED'
        ORDER BY ordinal ASC
    """)
    suspend fun getFailedItems(sessionId: String): List<HistoricalImportItem>

    @Query("""
        SELECT * FROM historical_import_items
        WHERE sessionId = :sessionId AND candidateKey = :candidateKey
        LIMIT 1
    """)
    suspend fun getItem(sessionId: String, candidateKey: String): HistoricalImportItem?

    @Query("""
        UPDATE historical_import_items
        SET outcome = :outcome, expenseId = :expenseId, errorCategory = :errorCategory, updatedAt = :updatedAt
        WHERE sessionId = :sessionId AND candidateKey = :candidateKey
    """)
    suspend fun updateItemOutcome(
        sessionId: String,
        candidateKey: String,
        outcome: String,
        expenseId: Int?,
        errorCategory: String?,
        updatedAt: Long
    ): Int

    @Query("""
        UPDATE historical_import_items
        SET outcome = 'UNPROCESSED', errorCategory = NULL, updatedAt = :updatedAt
        WHERE sessionId = :sessionId AND outcome = 'FAILED'
    """)
    suspend fun resetFailedItemsForRetry(sessionId: String, updatedAt: Long): Int

    @Query("""
        SELECT
            COALESCE(SUM(CASE WHEN outcome = 'INSERTED' THEN 1 ELSE 0 END), 0) AS insertedCount,
            COALESCE(SUM(CASE WHEN outcome = 'UPDATED' THEN 1 ELSE 0 END), 0) AS updatedCount,
            COALESCE(SUM(CASE WHEN outcome = 'ENRICHED' THEN 1 ELSE 0 END), 0) AS enrichedCount,
            COALESCE(SUM(CASE WHEN outcome = 'DUPLICATE' THEN 1 ELSE 0 END), 0) AS duplicateCount,
            COALESCE(SUM(CASE WHEN outcome = 'PENDING_REVIEW' THEN 1 ELSE 0 END), 0) AS pendingReviewCount,
            COALESCE(SUM(CASE WHEN outcome = 'REJECTED' THEN 1 ELSE 0 END), 0) AS rejectedCount,
            COALESCE(SUM(CASE WHEN outcome = 'FAILED' THEN 1 ELSE 0 END), 0) AS failedCount,
            COALESCE(SUM(CASE WHEN outcome = 'UNPROCESSED' THEN 1 ELSE 0 END), 0) AS unprocessedCount
        FROM historical_import_items
        WHERE sessionId = :sessionId
    """)
    suspend fun getOutcomeCounts(sessionId: String): HistoricalImportOutcomeCounts

    @Query("""
        SELECT
            COALESCE(SUM(CASE
                WHEN UPPER(e.type) = 'DEBIT' AND e.isPending = 0
                    AND (e.relationshipType IS NULL OR e.relationshipType NOT IN ('SELF_TRANSFER', 'CARD_REPAYMENT'))
                    THEN COALESCE(e.amountMinor, CAST(ROUND(e.amount * 100) AS INTEGER))
                WHEN UPPER(e.type) = 'CREDIT' AND e.isPending = 0
                    AND e.relationshipType IN ('REFUND', 'REVERSAL')
                    THEN -COALESCE(e.amountMinor, CAST(ROUND(e.amount * 100) AS INTEGER))
                ELSE 0
            END), 0) / 100.0 AS debitTotal,
            COALESCE(SUM(CASE
                WHEN UPPER(e.type) = 'CREDIT' AND e.isPending = 0
                    AND (e.relationshipType IS NULL OR e.relationshipType NOT IN ('SELF_TRANSFER', 'CARD_REPAYMENT', 'REFUND', 'REVERSAL', 'CASHBACK_LINKED'))
                    THEN COALESCE(e.amountMinor, CAST(ROUND(e.amount * 100) AS INTEGER))
                ELSE 0
            END), 0) / 100.0 AS creditTotal
        FROM historical_import_items i
        INNER JOIN expenses e ON e.id = i.expenseId
        WHERE i.sessionId = :sessionId AND i.outcome = 'INSERTED'
    """)
    suspend fun getImportedTotals(sessionId: String): HistoricalImportTotals

    @Query("""
        UPDATE historical_import_sessions
        SET state = :state,
            insertedCount = :insertedCount,
            updatedCount = :updatedCount,
            enrichedCount = :enrichedCount,
            duplicateCount = :duplicateCount,
            pendingReviewCount = :pendingReviewCount,
            rejectedCount = :rejectedCount,
            failedCount = :failedCount,
            unprocessedCount = :unprocessedCount,
            totalAmountImported = :debitTotal,
            totalIncomeImported = :creditTotal,
            lastErrorCategory = :lastErrorCategory,
            cancellationReason = :cancellationReason,
            updatedAt = :updatedAt,
            completedAt = :completedAt
        WHERE sessionId = :sessionId
    """)
    suspend fun updateSessionSnapshot(
        sessionId: String,
        state: String,
        insertedCount: Int,
        updatedCount: Int,
        enrichedCount: Int,
        duplicateCount: Int,
        pendingReviewCount: Int,
        rejectedCount: Int,
        failedCount: Int,
        unprocessedCount: Int,
        debitTotal: Double,
        creditTotal: Double,
        lastErrorCategory: String?,
        cancellationReason: String?,
        updatedAt: Long,
        completedAt: Long?
    )

    @Transaction
    suspend fun createSessionWithItems(
        session: HistoricalImportSession,
        items: List<HistoricalImportItem>
    ) {
        insertSession(session)
        items.chunked(500).forEach { insertItems(it) }
    }

    @Transaction
    suspend fun recordItemAndRecompute(
        sessionId: String,
        candidateKey: String,
        outcome: HistoricalImportItemOutcome,
        expenseId: Int?,
        errorCategory: String?,
        nowMillis: Long,
        nextState: HistoricalImportState? = null,
        lastErrorCategory: String? = null
    ): HistoricalImportSession? {
        updateItemOutcome(
            sessionId = sessionId,
            candidateKey = candidateKey,
            outcome = outcome.name,
            expenseId = expenseId,
            errorCategory = errorCategory,
            updatedAt = nowMillis
        )
        return recomputeSession(
            sessionId = sessionId,
            nowMillis = nowMillis,
            explicitState = nextState,
            lastErrorCategory = lastErrorCategory,
            cancellationReason = null
        )
    }

    @Transaction
    suspend fun recomputeSession(
        sessionId: String,
        nowMillis: Long,
        explicitState: HistoricalImportState? = null,
        lastErrorCategory: String? = null,
        cancellationReason: String? = null
    ): HistoricalImportSession? {
        val current = getSession(sessionId) ?: return null
        val counts = getOutcomeCounts(sessionId)
        val totals = getImportedTotals(sessionId)
        val targetState = explicitState ?: current.stateEnum
        val completedAt = if (targetState.isTerminal) (current.completedAt ?: nowMillis) else null
        updateSessionSnapshot(
            sessionId = sessionId,
            state = targetState.name,
            insertedCount = counts.insertedCount,
            updatedCount = counts.updatedCount,
            enrichedCount = counts.enrichedCount,
            duplicateCount = counts.duplicateCount,
            pendingReviewCount = counts.pendingReviewCount,
            rejectedCount = counts.rejectedCount,
            failedCount = counts.failedCount,
            unprocessedCount = counts.unprocessedCount,
            debitTotal = totals.debitTotal,
            creditTotal = totals.creditTotal,
            lastErrorCategory = lastErrorCategory ?: current.lastErrorCategory,
            cancellationReason = cancellationReason ?: current.cancellationReason,
            updatedAt = nowMillis,
            completedAt = completedAt
        )
        return getSession(sessionId)
    }

    @Query("DELETE FROM historical_import_sessions WHERE sessionId = :sessionId")
    suspend fun deleteSession(sessionId: String)

    @Query("DELETE FROM historical_import_sessions WHERE state IN ('COMPLETED', 'CANCELLED') AND updatedAt < :olderThanMillis")
    suspend fun pruneOldSessions(olderThanMillis: Long): Int
}

data class HistoricalImportTotals(
    val debitTotal: Double,
    val creditTotal: Double
)
