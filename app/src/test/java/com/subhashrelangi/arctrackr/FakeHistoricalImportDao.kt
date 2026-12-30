package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.HistoricalImportDao
import com.subhashrelangi.arctrackr.data.HistoricalImportItem
import com.subhashrelangi.arctrackr.data.HistoricalImportOutcomeCounts
import com.subhashrelangi.arctrackr.data.HistoricalImportSession
import com.subhashrelangi.arctrackr.data.HistoricalImportTotals
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * In-memory fake implementation of [HistoricalImportDao] for deterministic Phase 1.6 unit tests.
 */
class FakeHistoricalImportDao(
    private val expenseDao: FakeExpenseDao? = null
) : HistoricalImportDao {
    private val sessions = LinkedHashMap<String, HistoricalImportSession>()
    private val items = LinkedHashMap<Pair<String, String>, HistoricalImportItem>()
    private val stateFlow = MutableStateFlow<List<HistoricalImportSession>>(emptyList())

    var failOnCandidateKey: String? = null
    var failThrowable: Throwable = IllegalStateException("Injected DB failure")

    private fun emit() {
        stateFlow.value = sessions.values.toList()
    }

    override suspend fun insertSession(session: HistoricalImportSession) {
        check(session.sessionId !in sessions) { "Duplicate sessionId: ${session.sessionId}" }
        sessions[session.sessionId] = session
        emit()
    }

    override suspend fun insertItems(items: List<HistoricalImportItem>) {
        for (item in items) {
            this.items[item.sessionId to item.candidateKey] = item
        }
    }

    override suspend fun updateSession(session: HistoricalImportSession) {
        sessions[session.sessionId] = session
        emit()
    }

    override suspend fun getSession(sessionId: String): HistoricalImportSession? = sessions[sessionId]

    override suspend fun getLatestSession(): HistoricalImportSession? =
        sessions.values.maxByOrNull { it.createdAt }

    override fun observeLatestSession(): Flow<HistoricalImportSession?> =
        stateFlow.map { list -> list.maxByOrNull { it.createdAt } }

    override suspend fun getActiveSession(): HistoricalImportSession? =
        sessions.values.filter { it.state in setOf("QUEUED", "IMPORTING", "RECOVERING") }
            .maxByOrNull { it.updatedAt }

    override suspend fun getResumableSession(): HistoricalImportSession? =
        sessions.values.filter { it.state in setOf("QUEUED", "IMPORTING", "RECOVERING", "PARTIAL") }
            .maxByOrNull { it.updatedAt }

    override suspend fun getItemsForSession(sessionId: String): List<HistoricalImportItem> =
        items.values.filter { it.sessionId == sessionId }.sortedBy { it.ordinal }

    override suspend fun getUnprocessedItems(sessionId: String): List<HistoricalImportItem> =
        items.values.filter { it.sessionId == sessionId && it.outcome == "UNPROCESSED" }
            .sortedBy { it.ordinal }

    override suspend fun getFailedItems(sessionId: String): List<HistoricalImportItem> =
        items.values.filter { it.sessionId == sessionId && it.outcome == "FAILED" }
            .sortedBy { it.ordinal }

    override suspend fun getItem(sessionId: String, candidateKey: String): HistoricalImportItem? =
        items[sessionId to candidateKey]

    override suspend fun updateItemOutcome(
        sessionId: String,
        candidateKey: String,
        outcome: String,
        expenseId: Int?,
        errorCategory: String?,
        updatedAt: Long
    ): Int {
        if (failOnCandidateKey == candidateKey) {
            throw failThrowable
        }
        val existing = items[sessionId to candidateKey] ?: return 0
        items[sessionId to candidateKey] = existing.copy(
            outcome = outcome,
            expenseId = expenseId,
            errorCategory = errorCategory,
            updatedAt = updatedAt
        )
        return 1
    }

    override suspend fun resetFailedItemsForRetry(sessionId: String, updatedAt: Long): Int {
        var count = 0
        for ((k, v) in items.entries.toList()) {
            if (k.first == sessionId && v.outcome == "FAILED") {
                items[k] = v.copy(outcome = "UNPROCESSED", errorCategory = null, updatedAt = updatedAt)
                count++
            }
        }
        return count
    }

    override suspend fun getOutcomeCounts(sessionId: String): HistoricalImportOutcomeCounts {
        val list = items.values.filter { it.sessionId == sessionId }
        return HistoricalImportOutcomeCounts(
            insertedCount = list.count { it.outcome == "INSERTED" },
            updatedCount = list.count { it.outcome == "UPDATED" },
            enrichedCount = list.count { it.outcome == "ENRICHED" },
            duplicateCount = list.count { it.outcome == "DUPLICATE" },
            pendingReviewCount = list.count { it.outcome == "PENDING_REVIEW" },
            rejectedCount = list.count { it.outcome == "REJECTED" },
            failedCount = list.count { it.outcome == "FAILED" },
            unprocessedCount = list.count { it.outcome == "UNPROCESSED" }
        )
    }

    override suspend fun getImportedTotals(sessionId: String): HistoricalImportTotals {
        val expDao = expenseDao ?: return HistoricalImportTotals(0.0, 0.0)
        val expenses = expDao.getAllExpensesList().associateBy { it.id }
        val relevant = items.values.filter {
            it.sessionId == sessionId && it.outcome in setOf("INSERTED", "PENDING_REVIEW")
        }
        var debit = 0.0
        var credit = 0.0
        for (item in relevant) {
            val e = item.expenseId?.let { expenses[it] } ?: continue
            val isInternal = e.relationshipType in setOf("SELF_TRANSFER", "CARD_REPAYMENT")
            if (isInternal) continue
            val amt = e.amountMinor?.let { it / 100.0 } ?: e.amount
            if (e.type.equals("Credit", ignoreCase = true)) {
                if (e.relationshipType !in setOf("REFUND", "REVERSAL")) credit += amt
            } else {
                debit += amt
            }
        }
        return HistoricalImportTotals(debit, credit)
    }

    override suspend fun updateSessionSnapshot(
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
    ) {
        val current = sessions[sessionId] ?: return
        sessions[sessionId] = current.copy(
            state = state,
            insertedCount = insertedCount,
            updatedCount = updatedCount,
            enrichedCount = enrichedCount,
            duplicateCount = duplicateCount,
            pendingReviewCount = pendingReviewCount,
            rejectedCount = rejectedCount,
            failedCount = failedCount,
            unprocessedCount = unprocessedCount,
            totalAmountImported = debitTotal,
            totalIncomeImported = creditTotal,
            lastErrorCategory = lastErrorCategory,
            cancellationReason = cancellationReason,
            updatedAt = updatedAt,
            completedAt = completedAt
        )
        emit()
    }

    override suspend fun deleteSession(sessionId: String) {
        sessions.remove(sessionId)
        items.keys.removeAll { it.first == sessionId }
        emit()
    }

    override suspend fun pruneOldSessions(olderThanMillis: Long): Int {
        val toRemove = sessions.values.filter {
            it.state in setOf("COMPLETED", "CANCELLED") && it.updatedAt < olderThanMillis
        }.map { it.sessionId }
        toRemove.forEach { deleteSession(it) }
        return toRemove.size
    }
}
