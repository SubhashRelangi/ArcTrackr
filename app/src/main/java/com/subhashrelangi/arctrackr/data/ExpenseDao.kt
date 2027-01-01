package com.subhashrelangi.arctrackr.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import com.subhashrelangi.arctrackr.engine.persistence.ExpensePersistenceResult

fun interface LedgerWrite {
    suspend fun execute(): ExpensePersistenceResult
}

/**
 * Data Access Object for [Expense] entities in the ArcTrackr Room database.
 */
@Dao
interface ExpenseDao {

    /** Serialize the match and write against the same Room snapshot. */
    @Transaction
    suspend fun withLedgerTransaction(block: LedgerWrite): ExpensePersistenceResult = block.execute()

    // Include keys allocated for later payments in a reused notification container.
    // A bounded prefix range uses the existing notificationKey index.
    @Query("""
        SELECT * FROM expenses WHERE notificationKey = :key OR
            (notificationKey >= :key || '#arc:' AND notificationKey < :key || '#arc;')
    """)
    suspend fun findSourcePayments(key: String): List<Expense>

    @Query("""
        SELECT * FROM expenses WHERE id IN (
            SELECT expenseId FROM transaction_evidence
            WHERE referenceId IN (:refs) OR upiTransactionId IN (:refs)
               OR utr IN (:refs) OR rrn IN (:refs)
        )
    """)
    suspend fun paymentsByReference(refs: List<String>): List<Expense>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(expense: Expense): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(expenses: List<Expense>): List<Long>

    @Update
    suspend fun update(expense: Expense): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveEvidence(evidence: TransactionEvidence)

    @Query("SELECT * FROM transaction_evidence WHERE expenseId IN (:ids) ORDER BY receivedAt DESC, sourceKey")
    suspend fun evidenceFor(ids: List<Int>): List<TransactionEvidence>

    suspend fun evidenceByExpense(ids: List<Int>): Map<Int, List<TransactionEvidence>> =
        ids.chunked(900).flatMap { evidenceFor(it) }.groupBy { it.expenseId }

    @Transaction
    suspend fun insertCaptured(
        expense: Expense, evidence: TransactionEvidence, counterpartId: String? = null
    ): Expense {
        val saved = if (counterpartId != null && expense.relationshipType != null) {
            insertSelfTransferPair(
                expense,
                counterpartId,
                requireNotNull(expense.relationshipType),
                expense.relationshipId ?: java.util.UUID.randomUUID().toString()
            )
        } else {
            expense.copy(id = insert(expense).toInt())
        }
        saveEvidence(evidence.copy(expenseId = saved.id))
        return saved
    }

    @Transaction
    suspend fun updateCaptured(expense: Expense, evidence: TransactionEvidence) {
        check(update(expense) == 1) { "Missing transaction during evidence update" }
        val previous = evidenceFor(listOf(expense.id)).find {
            it.sourceKey == evidence.sourceKey && it.sourceType == evidence.sourceType
        }
        val event = evidence.copy(expenseId = expense.id)
        saveEvidence(if (previous == null) event else event.retainingDetailsFrom(previous))
    }

    @Delete
    suspend fun delete(expense: Expense): Int

    @Query("SELECT * FROM expenses ORDER BY dateMillis DESC, id DESC")
    fun getAllExpenses(): Flow<List<Expense>>

    @Query("SELECT * FROM expenses ORDER BY dateMillis DESC, id DESC")
    suspend fun getAllExpensesList(): List<Expense>

    @Query("SELECT * FROM expenses WHERE isPending = 1 ORDER BY dateMillis DESC, id DESC")
    fun getPendingExpenses(): Flow<List<Expense>>

    @Query("SELECT * FROM expenses WHERE isPending = 1 ORDER BY dateMillis DESC, id DESC")
    suspend fun getPendingExpensesList(): List<Expense>

    @Query("SELECT * FROM expenses WHERE id IN (:ids)")
    suspend fun getExpensesByIds(ids: List<Int>): List<Expense>

    @Query("UPDATE expenses SET isPending = 0 WHERE isPending = 1 AND type IN ('Debit', 'Credit') AND id IN (:ids)")
    suspend fun updatePendingStatusByIds(ids: List<Int>): Int

    /**
     * Atomically marks a list of transaction IDs as approved (isPending = 0).
     * Never approves unresolved 'Unknown' direction items without explicit user Debit/Credit choice.
     */
    @Transaction
    suspend fun approvePendingTransactions(ids: List<Int>): Int {
        if (ids.isEmpty()) return 0
        return ids.distinct().chunked(900).sumOf { updatePendingStatusByIds(it) }
    }

    /** Return only rows that actually changed, even when the review screen is stale. */
    @Transaction
    suspend fun approvePendingAndReturn(ids: List<Int>): List<Expense> {
        val pending = ids.distinct().chunked(900).flatMap { getExpensesByIds(it) }
            .filter { it.isPending && (it.type.equals("Debit", true) || it.type.equals("Credit", true)) }
        check(approvePendingTransactions(pending.map { it.id }) == pending.size)
        return pending.map { it.copy(isPending = false) }
    }

    @Query("SELECT * FROM expenses WHERE id = :id LIMIT 1")
    suspend fun getExpenseById(id: Int): Expense?

    @Query("SELECT * FROM expenses WHERE notificationKey = :key LIMIT 1")
    suspend fun getExpenseByNotificationKey(key: String): Expense?

    @Query("SELECT * FROM expenses WHERE notificationKey = :key AND notificationKey != ''")
    suspend fun findByNotificationKey(key: String): List<Expense>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTombstone(tombstone: DeletedTransactionTombstone)

    @Query("SELECT EXISTS(SELECT 1 FROM deleted_transaction_tombstones WHERE sourceKey = :sourceKey LIMIT 1)")
    suspend fun isSourceKeyTombstoned(sourceKey: String): Boolean

    @Query("SELECT sourceKey FROM deleted_transaction_tombstones WHERE sourceType = 'SMS_HISTORY'")
    suspend fun getAllTombstonedSmsSourceKeys(): List<String>

    @Query("SELECT * FROM expenses WHERE dateMillis BETWEEN :startMillis AND :endMillis ORDER BY dateMillis DESC, id DESC")
    suspend fun getExpensesBetween(startMillis: Long, endMillis: Long): List<Expense>

    @Query("SELECT * FROM expenses WHERE dateMillis BETWEEN :startMillis AND :endMillis ORDER BY dateMillis DESC, id DESC")
    fun getExpensesBetweenFlow(startMillis: Long, endMillis: Long): Flow<List<Expense>>

    @Query("""
        SELECT COALESCE(SUM(sign * amountMinor), 0) / 100.0 +
            COALESCE(SUM(CASE WHEN amountMinor IS NULL THEN sign * amount END), 0.0)
        FROM (
            SELECT amountMinor, amount,
                CASE WHEN UPPER(type) = 'CREDIT' AND relationshipType IN ('REFUND', 'REVERSAL') THEN -1 ELSE 1 END AS sign
            FROM expenses WHERE dateMillis BETWEEN :startMillis AND :endMillis AND isPending = 0
                AND UPPER(type) IN ('DEBIT', 'CREDIT')
                AND (relationshipType IS NULL OR relationshipType NOT IN ('SELF_TRANSFER', 'CARD_REPAYMENT', 'CASHBACK_LINKED'))
                AND CASE WHEN UPPER(type) = 'CREDIT' AND relationshipType IN ('REFUND', 'REVERSAL')
                    THEN 'DEBIT' ELSE UPPER(type) END = UPPER(:type)
        )
    """)
    suspend fun getTotalAmountBetween(startMillis: Long, endMillis: Long, type: String): Double

    @Query("SELECT * FROM expenses WHERE relationshipId = :relationshipId")
    suspend fun getExpensesByRelationshipId(relationshipId: String): List<Expense>

    /**
     * Atomically persists a self-transfer candidate and updates its matched counterpart in a single Room transaction.
     *
     * Invariants:
     * - The counterpart record must exist (by notificationKey or integer id).
     * - The new transfer expense is inserted.
     * - The counterpart is linked with the provided [relationshipType] and [relationshipId].
     * - If counterpart retrieval, candidate insert, or counterpart update fails, the entire transaction rolls back.
     */
    @Transaction
    suspend fun insertSelfTransferPair(
        newExpense: Expense,
        counterpartRecordId: String,
        relationshipType: String,
        relationshipId: String
    ): Expense {
        val existing = getExpenseByNotificationKey(counterpartRecordId)
            ?: counterpartRecordId.toIntOrNull()?.let { getExpenseById(it) }
            ?: throw IllegalStateException("Self-transfer counterpart record not found: $counterpartRecordId")

        if (existing.relationshipType != null && existing.relationshipId != null &&
            existing.relationshipType != relationshipType) {
            throw IllegalStateException(
                "Counterpart $counterpartRecordId already belongs to relationship ${existing.relationshipType}"
            )
        }

        val newId = insert(newExpense)
        val saved = newExpense.copy(id = newId.toInt())

        if (existing.relationshipType == null || existing.relationshipId == null) {
            val updatedExisting = existing.copy(
                relationshipType = relationshipType,
                relationshipId = relationshipId
            )
            val updatedRows = update(updatedExisting)
            if (updatedRows <= 0) {
                throw IllegalStateException("Failed to update self-transfer counterpart record: $counterpartRecordId")
            }
        }

        return saved
    }

    /**
     * Atomically deletes an expense and disassociates its self-transfer counterpart if present.
     *
     * Invariants:
     * - If [expenseId] does not exist, returns 0.
     * - Unlink the surviving leg. A confirmed card repayment remains a repayment even
     *   without its counterpart. A bank transfer needs both legs to remain internal.
     * - If counterpart is missing, deletes the requested record safely.
     * - Preserves all other transaction fields on the surviving record.
     * - Executes inside a single Room database transaction; rolls back completely on any failure.
     */
    @Transaction
    suspend fun deleteSelfTransferAware(expenseId: Int): Int {
        val existing = getExpenseById(expenseId) ?: return 0

        val relType = existing.relationshipType
        val relId = existing.relationshipId

        if (TransactionRelationshipType.isInternal(relType) && !relId.isNullOrBlank()) {
            val candidateCounterparts = getExpensesByRelationshipId(relId).filter { it.id != expenseId }
            val targetCounterpart = if (candidateCounterparts.size <= 1) {
                candidateCounterparts.firstOrNull()
            } else {
                val existingMinor = existing.amountMinor
                candidateCounterparts.find {
                    if (it.type.equals(existing.type, ignoreCase = true)) return@find false
                    val candMinor = it.amountMinor
                    if (existingMinor != null && candMinor != null) {
                        existingMinor == candMinor
                    } else {
                        java.math.BigDecimal.valueOf(it.amount).compareTo(java.math.BigDecimal.valueOf(existing.amount)) == 0
                    }
                } ?: candidateCounterparts.firstOrNull()
            }

            if (targetCounterpart != null && targetCounterpart.relationshipType == relType) {
                val cleared = targetCounterpart.copy(
                    relationshipType = relType.takeIf { it == TransactionRelationshipType.CARD_REPAYMENT },
                    relationshipId = null
                )
                val updated = update(cleared)
                if (updated <= 0) {
                    throw IllegalStateException("Failed to disassociate self-transfer counterpart id=${targetCounterpart.id}")
                }
            }
        } else if (relType == TransactionRelationshipType.PURCHASE && !relId.isNullOrBlank()) {
            // Unlink orphaned REFUND/REVERSAL/CASHBACK_LINKED rows so no dangling relationshipId remains (FIN-015).
            val linkedChildren = getExpensesByRelationshipId(relId).filter { it.id != expenseId }
            for (child in linkedChildren) {
                if (TransactionRelationshipType.isReturn(child.relationshipType) ||
                    child.relationshipType == TransactionRelationshipType.CASHBACK_LINKED
                ) {
                    update(child.copy(relationshipId = null))
                }
            }
        } else if ((TransactionRelationshipType.isReturn(relType) || relType == TransactionRelationshipType.CASHBACK_LINKED) && !relId.isNullOrBlank()) {
            // Clear stale PURCHASE relationshipType when its last linked return/cashback is deleted (FIN-015).
            val remaining = getExpensesByRelationshipId(relId).filter { it.id != expenseId }
            val hasOtherReturns = remaining.any {
                TransactionRelationshipType.isReturn(it.relationshipType) ||
                    it.relationshipType == TransactionRelationshipType.CASHBACK_LINKED
            }
            if (!hasOtherReturns) {
                for (parent in remaining) {
                    if (parent.relationshipType == TransactionRelationshipType.PURCHASE) {
                        update(parent.copy(relationshipType = null, relationshipId = null))
                    }
                }
            }
        }

        // Milestone P2 Step 4: Record tombstone for SMS and notification sources to prevent resurrection on replay
        val isSmsSource = existing.source == "SMS_HISTORY" || existing.notificationKey.startsWith("sms_")
        val isNotifSource = existing.source == "NOTIFICATION"
        if (isSmsSource || isNotifSource) {
            val key = existing.notificationKey
            if (key.isNotBlank()) {
                insertTombstone(
                    DeletedTransactionTombstone(
                        sourceKey = key,
                        sourceType = if (isSmsSource) "SMS_HISTORY" else "NOTIFICATION",
                        deletedAtMillis = System.currentTimeMillis()
                    )
                )
            }
        }

        for (event in evidenceFor(listOf(expenseId))) {
            if ((event.sourceType == "SMS_HISTORY" || event.sourceType == "NOTIFICATION") &&
                event.sourceKey.isNotBlank() &&
                event.sourceKey != existing.notificationKey) {
                insertTombstone(DeletedTransactionTombstone(event.sourceKey, event.sourceType, System.currentTimeMillis()))
            }
        }

        val deletedRows = delete(existing)
        if (deletedRows <= 0) {
            throw IllegalStateException("Failed to delete expense id=$expenseId")
        }
        return deletedRows
    }

    /**
     * Approved Policy D linked-transfer deletion inside a single atomic Room transaction.
     * - [deleteBoth] = true: tombstones and deletes both linked legs.
     * - [deleteBoth] = false: tombstones and deletes only [expenseId], and moves the surviving
     *   internal leg to pending Review (`isPending = true`, `relationshipId = null`) so an orphan
     *   transfer is never silently converted into ordinary income or consumer spending.
     */
    @Transaction
    suspend fun deleteTransferLeg(expenseId: Int, deleteBoth: Boolean): Int {
        val existing = getExpenseById(expenseId) ?: return 0
        val relType = existing.relationshipType
        val relId = existing.relationshipId

        suspend fun recordTombstones(target: Expense) {
            val isSmsSource = target.source == "SMS_HISTORY" || target.notificationKey.startsWith("sms_")
            val isNotifSource = target.source == "NOTIFICATION"
            if ((isSmsSource || isNotifSource) && target.notificationKey.isNotBlank()) {
                insertTombstone(
                    DeletedTransactionTombstone(
                        sourceKey = target.notificationKey,
                        sourceType = if (isSmsSource) "SMS_HISTORY" else "NOTIFICATION",
                        deletedAtMillis = System.currentTimeMillis()
                    )
                )
            }
            for (event in evidenceFor(listOf(target.id))) {
                if ((event.sourceType == "SMS_HISTORY" || event.sourceType == "NOTIFICATION") &&
                    event.sourceKey.isNotBlank() &&
                    event.sourceKey != target.notificationKey
                ) {
                    insertTombstone(
                        DeletedTransactionTombstone(event.sourceKey, event.sourceType, System.currentTimeMillis())
                    )
                }
            }
        }

        var deletedCount = 0
        if (TransactionRelationshipType.isInternal(relType) && !relId.isNullOrBlank()) {
            val counterparts = getExpensesByRelationshipId(relId).filter { it.id != expenseId }
            val partner = if (counterparts.size <= 1) {
                counterparts.firstOrNull()
            } else {
                val existingMinor = existing.amountMinor
                counterparts.find {
                    if (it.type.equals(existing.type, ignoreCase = true)) return@find false
                    val candMinor = it.amountMinor
                    if (existingMinor != null && candMinor != null) existingMinor == candMinor
                    else java.math.BigDecimal.valueOf(it.amount).compareTo(java.math.BigDecimal.valueOf(existing.amount)) == 0
                } ?: counterparts.firstOrNull()
            }
            if (partner != null && partner.relationshipType == relType) {
                if (deleteBoth) {
                    recordTombstones(partner)
                    deletedCount += delete(partner)
                } else {
                    val unresolvedNote = listOfNotNull(
                        partner.note?.takeIf { it.isNotBlank() },
                        "[Counterpart deleted — needs review]"
                    ).joinToString(" ")
                    val movedToReview = partner.copy(
                        relationshipId = null,
                        isPending = true,
                        note = unresolvedNote
                    )
                    if (update(movedToReview) <= 0) {
                        throw IllegalStateException("Failed to move surviving transfer leg id=${partner.id} to Review")
                    }
                }
            }
        }

        recordTombstones(existing)
        val mainDeleted = delete(existing)
        if (mainDeleted <= 0) {
            throw IllegalStateException("Failed to delete expense id=$expenseId")
        }
        return deletedCount + mainDeleted
    }

    @Query("UPDATE expenses SET accountId = :accountId WHERE id = :id")
    suspend fun updateAccountId(id: Int, accountId: String?): Int

    @Query("UPDATE expenses SET accountId = :accountId, accountSuffix = :accountSuffix WHERE id = :id")
    suspend fun updateAccountMetadata(id: Int, accountId: String?, accountSuffix: String?): Int

    /**
     * Atomic conditional backfill link (Phase 1.10.2 Batch 2 / RCS-005, Batch 2.1 / RCS-006).
     * Never overwrites an intervening manual assignment, never overwrites a changed accountSuffix
     * (null-safe `IS` comparison), never links a nonexistent account, and never links an explicitly
     * rejected account.
     */
    @Query("""
        UPDATE expenses
        SET accountId = :accountId,
            accountSuffix = :accountSuffix
        WHERE id = :id
          AND accountId IS NULL
          AND accountSuffix IS :expectedPreviousSuffix
          AND EXISTS (
              SELECT 1
              FROM known_financial_accounts
              WHERE id = :accountId
          )
          AND NOT EXISTS (
              SELECT 1
              FROM rejected_financial_accounts
              WHERE id = :accountId
          )
    """)
    suspend fun linkAccountIfUnassignedAndEligible(
        id: Int,
        accountId: String,
        accountSuffix: String?,
        expectedPreviousSuffix: String?
    ): Int

    /**
     * Atomic conditional suffix-only metadata backfill (Phase 1.10.2 Batch 2 / RCS-005).
     * Never clears an intervening manual account assignment or overwrites a newer suffix.
     */
    @Query("""
        UPDATE expenses
        SET accountSuffix = :accountSuffix
        WHERE id = :id
          AND accountId IS NULL
          AND accountSuffix IS NULL
    """)
    suspend fun updateAccountSuffixIfUnassigned(
        id: Int,
        accountSuffix: String
    ): Int

    @Query("UPDATE expenses SET accountId = :newAccountId WHERE accountId = :oldAccountId")
    suspend fun reassignAccountId(oldAccountId: String, newAccountId: String): Int

    @Query("UPDATE expenses SET accountId = NULL WHERE accountId = :accountId")
    suspend fun clearAccountIdForAccount(accountId: String): Int

    @Query("UPDATE expenses SET accountId = :accountId WHERE id IN (:expenseIds)")
    suspend fun bulkUpdateAccountId(expenseIds: List<Int>, accountId: String?): Int

    @Query("SELECT COUNT(*) FROM expenses WHERE accountId = :accountId")
    suspend fun countByAccountId(accountId: String): Int

    @Query("SELECT * FROM expenses WHERE accountId IS NULL ORDER BY dateMillis DESC")
    suspend fun getExpensesWithoutAccount(): List<Expense>

    @Query("SELECT * FROM expenses WHERE accountId IS NULL ORDER BY dateMillis DESC")
    fun getExpensesWithoutAccountFlow(): Flow<List<Expense>>

    @Query("SELECT * FROM expenses WHERE accountId = :accountId ORDER BY dateMillis DESC")
    suspend fun getExpensesByAccountId(accountId: String): List<Expense>

    @Query("SELECT * FROM expenses WHERE accountId = :accountId ORDER BY dateMillis DESC")
    fun getExpensesByAccountIdFlow(accountId: String): Flow<List<Expense>>

    @Query("SELECT * FROM expenses WHERE accountSuffix = :suffix ORDER BY dateMillis DESC")
    suspend fun getExpensesByAccountSuffix(suffix: String): List<Expense>

    @Query("SELECT * FROM expenses WHERE tag = :category ORDER BY dateMillis DESC")
    suspend fun getExpensesByCategory(category: String): List<Expense>

    @Query("SELECT * FROM expenses WHERE tag = :category ORDER BY dateMillis DESC")
    fun getExpensesByCategoryFlow(category: String): Flow<List<Expense>>

    @Query("SELECT * FROM expenses WHERE merchant LIKE '%' || :query || '%' OR note LIKE '%' || :query || '%' ORDER BY dateMillis DESC")
    suspend fun searchExpensesList(query: String): List<Expense>

    @Query("SELECT * FROM expenses WHERE merchant LIKE '%' || :query || '%' OR note LIKE '%' || :query || '%' ORDER BY dateMillis DESC")
    fun searchExpensesFlow(query: String): Flow<List<Expense>>

    @Query("UPDATE expenses SET categoryId = :categoryId, tag = :categoryName, categorySource = :categorySource WHERE id = :id")
    suspend fun updateCategoryMetadata(id: Int, categoryId: String?, categoryName: String?, categorySource: String = "USER_ASSIGNED"): Int

    @Query("UPDATE expenses SET categoryId = :categoryId, tag = :categoryName, categorySource = :categorySource WHERE id = :id AND categorySource NOT IN ('USER_ASSIGNED', 'USER_MANUAL')")
    suspend fun updateCategoryMetadataIfNotUserAssigned(id: Int, categoryId: String?, categoryName: String?, categorySource: String = "INFERRED"): Int

    // Pass null during taxonomy migrations to preserve how the original category was assigned.
    @Query("UPDATE expenses SET categoryId = :newCategoryId, tag = :newCategoryName, categorySource = COALESCE(:categorySource, categorySource) WHERE categoryId = :oldCategoryId")
    suspend fun reassignCategoryId(oldCategoryId: String, newCategoryId: String, newCategoryName: String, categorySource: String? = "USER_ASSIGNED"): Int

    @Query("UPDATE expenses SET categoryId = NULL, tag = NULL, categorySource = 'NONE' WHERE categoryId = :categoryId")
    suspend fun clearCategoryId(categoryId: String): Int

    @Query("UPDATE expenses SET categoryId = :categoryId, tag = :categoryName, categorySource = :categorySource WHERE id IN (:expenseIds)")
    suspend fun bulkUpdateCategoryId(expenseIds: List<Int>, categoryId: String?, categoryName: String?, categorySource: String = "USER_ASSIGNED"): Int

    @Query("SELECT COUNT(*) FROM expenses WHERE categoryId = :categoryId")
    suspend fun countByCategoryId(categoryId: String): Int

    @Query("SELECT * FROM expenses WHERE categoryId = :categoryId ORDER BY dateMillis DESC")
    suspend fun getExpensesByCategoryId(categoryId: String): List<Expense>

    @Query("SELECT * FROM expenses WHERE categoryId = :categoryId ORDER BY dateMillis DESC")
    fun getExpensesByCategoryIdFlow(categoryId: String): Flow<List<Expense>>

    @Query("SELECT * FROM expenses WHERE categoryId IS NULL OR categoryId = '' ORDER BY dateMillis DESC")
    suspend fun getUncategorizedExpenses(): List<Expense>

    @Query("SELECT * FROM expenses WHERE categoryId IS NULL OR categoryId = '' ORDER BY dateMillis DESC")
    fun getUncategorizedExpensesFlow(): Flow<List<Expense>>

    @Query("SELECT COUNT(*) FROM expenses")
    suspend fun getCount(): Int

    /**
     * Bounded cursor-based pagination query for historical balance observation recovery
     * (Phase 1.10.2 Batch 3 / AID-008). Uses primary key index (`id > :afterId`).
     */
    @Query("""
        SELECT * FROM expenses
        WHERE id > :afterId
          AND accountId IS NOT NULL
          AND isPending = 0
          AND rawText IS NOT NULL
          AND TRIM(rawText, ' ' || char(9) || char(10) || char(13)) != ''
        ORDER BY id ASC
        LIMIT :limit
    """)
    suspend fun getBalanceRecoveryBatch(afterId: Int, limit: Int): List<Expense>

    @Query("SELECT MAX(id) FROM expenses")
    suspend fun getMaxExpenseId(): Int?

    @Query("""
        SELECT COUNT(*) FROM expenses
        WHERE accountId IS NOT NULL
          AND isPending = 0
          AND rawText IS NOT NULL
          AND TRIM(rawText, ' ' || char(9) || char(10) || char(13)) != ''
    """)
    suspend fun getRecoverableExpenseCount(): Int

    @Query("DELETE FROM expenses")
    suspend fun clearAll(): Int
}
