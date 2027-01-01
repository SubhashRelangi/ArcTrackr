package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.DeletedTransactionTombstone
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.data.forSpendingReport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import java.util.concurrent.atomic.AtomicInteger

/**
 * In-memory thread-safe implementation of [ExpenseDao] for unit testing.
 */
open class FakeExpenseDao : ExpenseDao {

    private val lock = Any()
    private val evidence = mutableListOf<TransactionEvidence>()

    override suspend fun saveEvidence(evidence: TransactionEvidence) {
        synchronized(lock) {
            this.evidence.removeAll { it.expenseId == evidence.expenseId &&
                it.sourceType == evidence.sourceType && it.sourceKey == evidence.sourceKey }
            this.evidence.add(evidence)
        }
    }

    override suspend fun evidenceFor(ids: List<Int>) = synchronized(lock) {
        evidence.filter { it.expenseId in ids }.sortedByDescending { it.receivedAt }
    }

    private val idCounter = AtomicInteger(1)
    private val expenses = mutableListOf<Expense>()
    private val expensesFlow = MutableStateFlow<List<Expense>>(emptyList())
    private val tombstones = mutableSetOf<DeletedTransactionTombstone>()

    var failOnInsert: Boolean = false
    var failOnUpdate: Boolean = false
    var failOnDelete: Boolean = false
    var failOnInsertTombstone: Boolean = false
    var failOnBatchUpdate: Boolean = false

    private fun notifyFlow() {
        expensesFlow.value = expenses.toList()
    }

    override suspend fun insert(expense: Expense): Long = synchronized(lock) {
        if (failOnInsert) {
            throw RuntimeException("Simulated SQLite disk/constraint failure on insert")
        }
        val assignedId = if (expense.id <= 0) {
            idCounter.getAndIncrement()
        } else {
            val existing = expenses.find { it.id == expense.id }
            if (existing != null) {
                throw IllegalStateException("UNIQUE constraint failed: expenses.id ${expense.id} already exists. Use update() instead.")
            }
            if (expense.id >= idCounter.get()) {
                idCounter.set(expense.id + 1)
            }
            expense.id
        }
        val copy = expense.copy(id = assignedId)
        expenses.add(0, copy)
        notifyFlow()
        assignedId.toLong()
    }

    override suspend fun insertAll(expenses: List<Expense>): List<Long> {
        return expenses.map { insert(it) }
    }

    override suspend fun update(expense: Expense): Int = synchronized(lock) {
        if (failOnUpdate) {
            throw RuntimeException("Simulated SQLite update failure")
        }
        val idx = expenses.indexOfFirst { it.id == expense.id }
        if (idx >= 0) {
            expenses[idx] = expense
            notifyFlow()
            1
        } else {
            0
        }
    }

    override suspend fun insertSelfTransferPair(
        newExpense: Expense,
        counterpartRecordId: String,
        relationshipType: String,
        relationshipId: String
    ): Expense {
        val snapshotExpenses = synchronized(lock) { expenses.map { it.copy() }.toMutableList() }
        val snapshotCounter = idCounter.get()
        try {
            return super.insertSelfTransferPair(newExpense, counterpartRecordId, relationshipType, relationshipId)
        } catch (t: Throwable) {
            synchronized(lock) {
                expenses.clear()
                expenses.addAll(snapshotExpenses)
                idCounter.set(snapshotCounter)
                notifyFlow()
            }
            throw t
        }
    }

    override suspend fun delete(expense: Expense): Int = synchronized(lock) {
        if (failOnDelete) {
            throw RuntimeException("Simulated SQLite delete failure")
        }
        val removed = expenses.removeIf { it.id == expense.id }
        if (removed) evidence.removeAll { it.expenseId == expense.id }
        if (removed) notifyFlow()
        if (removed) 1 else 0
    }

    override suspend fun deleteSelfTransferAware(expenseId: Int): Int {
        val snapshotExpenses = synchronized(lock) { expenses.map { it.copy() }.toMutableList() }
        val snapshotTombstones = synchronized(lock) { tombstones.map { it.copy() }.toMutableSet() }
        val snapshotCounter = idCounter.get()
        try {
            return super.deleteSelfTransferAware(expenseId)
        } catch (t: Throwable) {
            synchronized(lock) {
                expenses.clear()
                expenses.addAll(snapshotExpenses)
                tombstones.clear()
                tombstones.addAll(snapshotTombstones)
                idCounter.set(snapshotCounter)
                notifyFlow()
            }
            throw t
        }
    }

    override suspend fun getExpensesByIds(ids: List<Int>): List<Expense> = synchronized(lock) {
        val selected = ids.toSet()
        expenses.filter { it.id in selected }
    }

    override suspend fun updatePendingStatusByIds(ids: List<Int>): Int = synchronized(lock) {
        if (failOnBatchUpdate || failOnUpdate) {
            throw RuntimeException("Simulated SQLite batch update failure")
        }
        if (ids.isEmpty()) return 0
        var updatedCount = 0
        val targetIds = ids.toSet()
        for (i in 0 until expenses.size) {
            val item = expenses[i]
            if (item.id in targetIds && item.isPending &&
                (item.type.equals("Debit", true) || item.type.equals("Credit", true))
            ) {
                expenses[i] = item.copy(isPending = false)
                updatedCount++
            }
        }
        if (updatedCount > 0) {
            notifyFlow()
        }
        updatedCount
    }

    override suspend fun approvePendingTransactions(ids: List<Int>): Int {
        val snapshotExpenses = synchronized(lock) { expenses.map { it.copy() }.toMutableList() }
        try {
            return super.approvePendingTransactions(ids)
        } catch (t: Throwable) {
            synchronized(lock) {
                expenses.clear()
                expenses.addAll(snapshotExpenses)
                notifyFlow()
            }
            throw t
        }
    }

    override suspend fun insertTombstone(tombstone: DeletedTransactionTombstone): Unit = synchronized(lock) {
        if (failOnInsertTombstone) {
            throw RuntimeException("Simulated SQLite failure on inserting tombstone")
        }
        tombstones.removeIf { it.sourceKey == tombstone.sourceKey }
        tombstones.add(tombstone)
        Unit
    }

    override suspend fun isSourceKeyTombstoned(sourceKey: String): Boolean = synchronized(lock) {
        tombstones.any { it.sourceKey == sourceKey }
    }

    override suspend fun getAllTombstonedSmsSourceKeys(): List<String> = synchronized(lock) {
        tombstones.filter { it.sourceType == "SMS_HISTORY" }.map { it.sourceKey }
    }

    override fun getAllExpenses(): Flow<List<Expense>> {
        return expensesFlow.asStateFlow()
    }

    override suspend fun getAllExpensesList(): List<Expense> = synchronized(lock) {
        expenses.sortedByDescending { it.dateMillis }.toList()
    }

    override fun getPendingExpenses(): Flow<List<Expense>> {
        return expensesFlow.map { list -> list.filter { it.isPending }.sortedByDescending { it.dateMillis } }
    }

    override suspend fun getPendingExpensesList(): List<Expense> = synchronized(lock) {
        expenses.filter { it.isPending }.sortedByDescending { it.dateMillis }
    }

    override suspend fun getExpenseById(id: Int): Expense? = synchronized(lock) {
        expenses.find { it.id == id }
    }

    override suspend fun getExpenseByNotificationKey(key: String): Expense? = synchronized(lock) {
        if (key.isBlank()) null else expenses.find { it.notificationKey == key }
    }

    override suspend fun findSourcePayments(key: String): List<Expense> = synchronized(lock) {
        expenses.filter { it.notificationKey == key || it.notificationKey.startsWith("$key#arc:") }
    }

    override suspend fun findByNotificationKey(key: String): List<Expense> = synchronized(lock) {
        if (key.isBlank()) emptyList() else expenses.filter { it.notificationKey == key }
    }

    override suspend fun getExpensesBetween(startMillis: Long, endMillis: Long): List<Expense> = synchronized(lock) {
        expenses.filter { it.dateMillis in startMillis..endMillis }.sortedByDescending { it.dateMillis }
    }

    override fun getExpensesBetweenFlow(startMillis: Long, endMillis: Long): Flow<List<Expense>> {
        return expensesFlow.map { list ->
            list.filter { it.dateMillis in startMillis..endMillis }.sortedByDescending { it.dateMillis }
        }
    }

    override suspend fun paymentsByReference(refs: List<String>): List<Expense> = synchronized(lock) {
        val ids = evidence.filter { event ->
            listOfNotNull(event.referenceId, event.upiTransactionId, event.utr, event.rrn).any { it in refs }
        }.map { it.expenseId }.toSet()
        expenses.filter { it.id in ids }
    }

    override suspend fun getTotalAmountBetween(startMillis: Long, endMillis: Long, type: String): Double = synchronized(lock) {
        expenses.map { it.forSpendingReport() }.filter {
            it.dateMillis in startMillis..endMillis &&
                it.type.equals(type, ignoreCase = true) &&
                !it.isPending &&
                !com.subhashrelangi.arctrackr.data.TransactionRelationshipType.isInternal(it.relationshipType)
        }.totalAmount()
    }

    override suspend fun getExpensesByRelationshipId(relationshipId: String): List<Expense> = synchronized(lock) {
        if (relationshipId.isBlank()) emptyList() else expenses.filter { it.relationshipId == relationshipId }
    }

    override suspend fun updateAccountId(id: Int, accountId: String?): Int = synchronized(lock) {
        val idx = expenses.indexOfFirst { it.id == id }
        if (idx >= 0) {
            expenses[idx] = expenses[idx].copy(accountId = accountId)
            notifyFlow()
            1
        } else {
            0
        }
    }

    override suspend fun updateAccountMetadata(id: Int, accountId: String?, accountSuffix: String?): Int = synchronized(lock) {
        val idx = expenses.indexOfFirst { it.id == id }
        if (idx >= 0) {
            expenses[idx] = expenses[idx].copy(accountId = accountId, accountSuffix = accountSuffix)
            notifyFlow()
            1
        } else {
            0
        }
    }

    var linkedAccountDaoForConditionalChecks: com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao? = null
    var linkedRejectedDaoForConditionalChecks: com.subhashrelangi.arctrackr.data.RejectedFinancialAccountDao? = null

    override suspend fun linkAccountIfUnassignedAndEligible(
        id: Int,
        accountId: String,
        accountSuffix: String?,
        expectedPreviousSuffix: String?
    ): Int = synchronized(lock) {
        val idx = expenses.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized 0
        if (expenses[idx].accountId != null) return@synchronized 0
        if (expenses[idx].accountSuffix != expectedPreviousSuffix) return@synchronized 0
        val acctDao = linkedAccountDaoForConditionalChecks
        if (acctDao != null && acctDao.getById(accountId) == null) return@synchronized 0
        val rejDao = linkedRejectedDaoForConditionalChecks
        if (rejDao != null && rejDao.isRejected(accountId)) return@synchronized 0
        expenses[idx] = expenses[idx].copy(accountId = accountId, accountSuffix = accountSuffix)
        notifyFlow()
        1
    }

    override suspend fun updateAccountSuffixIfUnassigned(
        id: Int,
        accountSuffix: String
    ): Int = synchronized(lock) {
        val idx = expenses.indexOfFirst { it.id == id }
        if (idx < 0) return@synchronized 0
        if (expenses[idx].accountId != null || expenses[idx].accountSuffix != null) return@synchronized 0
        expenses[idx] = expenses[idx].copy(accountSuffix = accountSuffix)
        notifyFlow()
        1
    }

    override suspend fun reassignAccountId(oldAccountId: String, newAccountId: String): Int = synchronized(lock) {
        var count = 0
        for (i in 0 until expenses.size) {
            if (expenses[i].accountId == oldAccountId) {
                expenses[i] = expenses[i].copy(accountId = newAccountId)
                count++
            }
        }
        if (count > 0) notifyFlow()
        count
    }

    override suspend fun clearAccountIdForAccount(accountId: String): Int = synchronized(lock) {
        var count = 0
        for (i in 0 until expenses.size) {
            if (expenses[i].accountId == accountId) {
                expenses[i] = expenses[i].copy(accountId = null)
                count++
            }
        }
        if (count > 0) notifyFlow()
        count
    }

    override suspend fun bulkUpdateAccountId(expenseIds: List<Int>, accountId: String?): Int = synchronized(lock) {
        var count = 0
        val idSet = expenseIds.toSet()
        for (i in 0 until expenses.size) {
            if (expenses[i].id in idSet) {
                expenses[i] = expenses[i].copy(accountId = accountId)
                count++
            }
        }
        if (count > 0) notifyFlow()
        count
    }

    override suspend fun countByAccountId(accountId: String): Int = synchronized(lock) {
        expenses.count { it.accountId == accountId }
    }

    override suspend fun getExpensesWithoutAccount(): List<Expense> = synchronized(lock) {
        expenses.filter { it.accountId == null }.sortedByDescending { it.dateMillis }
    }

    override fun getExpensesWithoutAccountFlow(): Flow<List<Expense>> {
        return expensesFlow.map { list -> list.filter { it.accountId == null }.sortedByDescending { it.dateMillis } }
    }

    override suspend fun getExpensesByAccountId(accountId: String): List<Expense> = synchronized(lock) {
        expenses.filter { it.accountId == accountId }.sortedByDescending { it.dateMillis }
    }

    override fun getExpensesByAccountIdFlow(accountId: String): Flow<List<Expense>> {
        return expensesFlow.map { list -> list.filter { it.accountId == accountId }.sortedByDescending { it.dateMillis } }
    }

    override suspend fun getExpensesByAccountSuffix(suffix: String): List<Expense> = synchronized(lock) {
        expenses.filter { it.accountSuffix == suffix }.sortedByDescending { it.dateMillis }
    }

    override suspend fun getExpensesByCategory(category: String): List<Expense> = synchronized(lock) {
        expenses.filter { it.tag == category }.sortedByDescending { it.dateMillis }
    }

    override fun getExpensesByCategoryFlow(category: String): Flow<List<Expense>> {
        return expensesFlow.map { list -> list.filter { it.tag == category }.sortedByDescending { it.dateMillis } }
    }

    override suspend fun searchExpensesList(query: String): List<Expense> = synchronized(lock) {
        if (query.isBlank()) return@synchronized expenses.sortedByDescending { it.dateMillis }.toList()
        val q = query.trim().lowercase()
        expenses.filter {
            it.merchant.lowercase().contains(q) || (it.note?.lowercase()?.contains(q) == true)
        }.sortedByDescending { it.dateMillis }
    }

    override fun searchExpensesFlow(query: String): Flow<List<Expense>> {
        if (query.isBlank()) return getAllExpenses()
        val q = query.trim().lowercase()
        return expensesFlow.map { list ->
            list.filter {
                it.merchant.lowercase().contains(q) || (it.note?.lowercase()?.contains(q) == true)
            }.sortedByDescending { it.dateMillis }
        }
    }

    override suspend fun updateCategoryMetadata(id: Int, categoryId: String?, categoryName: String?, categorySource: String): Int = synchronized(lock) {
        val idx = expenses.indexOfFirst { it.id == id }
        if (idx >= 0) {
            expenses[idx] = expenses[idx].copy(categoryId = categoryId, tag = categoryName, categorySource = categorySource)
            notifyFlow()
            1
        } else {
            0
        }
    }

    override suspend fun updateCategoryMetadataIfNotUserAssigned(id: Int, categoryId: String?, categoryName: String?, categorySource: String): Int = synchronized(lock) {
        val idx = expenses.indexOfFirst { it.id == id }
        if (idx >= 0 && !com.subhashrelangi.arctrackr.service.CategorySource.isUserAssigned(expenses[idx].categorySource)) {
            expenses[idx] = expenses[idx].copy(categoryId = categoryId, tag = categoryName, categorySource = categorySource)
            notifyFlow()
            1
        } else {
            0
        }
    }

    override suspend fun reassignCategoryId(oldCategoryId: String, newCategoryId: String, newCategoryName: String, categorySource: String?): Int = synchronized(lock) {
        var count = 0
        for (i in 0 until expenses.size) {
            if (expenses[i].categoryId == oldCategoryId) {
                expenses[i] = expenses[i].copy(categoryId = newCategoryId, tag = newCategoryName, categorySource = categorySource ?: expenses[i].categorySource)
                count++
            }
        }
        if (count > 0) notifyFlow()
        count
    }

    override suspend fun clearCategoryId(categoryId: String): Int = synchronized(lock) {
        var count = 0
        for (i in 0 until expenses.size) {
            if (expenses[i].categoryId == categoryId) {
                expenses[i] = expenses[i].copy(categoryId = null, tag = null, categorySource = "NONE")
                count++
            }
        }
        if (count > 0) notifyFlow()
        count
    }

    override suspend fun bulkUpdateCategoryId(expenseIds: List<Int>, categoryId: String?, categoryName: String?, categorySource: String): Int = synchronized(lock) {
        val idSet = expenseIds.toSet()
        var count = 0
        for (i in 0 until expenses.size) {
            if (expenses[i].id in idSet) {
                expenses[i] = expenses[i].copy(categoryId = categoryId, tag = categoryName, categorySource = categorySource)
                count++
            }
        }
        if (count > 0) notifyFlow()
        count
    }

    override suspend fun countByCategoryId(categoryId: String): Int = synchronized(lock) {
        expenses.count { it.categoryId == categoryId }
    }

    override suspend fun getExpensesByCategoryId(categoryId: String): List<Expense> = synchronized(lock) {
        expenses.filter { it.categoryId == categoryId }.sortedByDescending { it.dateMillis }
    }

    override fun getExpensesByCategoryIdFlow(categoryId: String): Flow<List<Expense>> {
        return expensesFlow.map { list -> list.filter { it.categoryId == categoryId }.sortedByDescending { it.dateMillis } }
    }

    override suspend fun getUncategorizedExpenses(): List<Expense> = synchronized(lock) {
        expenses.filter { it.categoryId.isNullOrBlank() }.sortedByDescending { it.dateMillis }
    }

    override fun getUncategorizedExpensesFlow(): Flow<List<Expense>> {
        return expensesFlow.map { list -> list.filter { it.categoryId.isNullOrBlank() }.sortedByDescending { it.dateMillis } }
    }

    override suspend fun getCount(): Int = synchronized(lock) {
        expenses.size
    }

    override suspend fun getBalanceRecoveryBatch(afterId: Int, limit: Int): List<Expense> = synchronized(lock) {
        expenses
            .filter { it.id > afterId && it.accountId != null && !it.isPending && !it.rawText.isNullOrBlank() }
            .sortedBy { it.id }
            .take(limit)
    }

    override suspend fun getMaxExpenseId(): Int? = synchronized(lock) {
        expenses.maxOfOrNull { it.id }
    }

    override suspend fun getRecoverableExpenseCount(): Int = synchronized(lock) {
        expenses.count { it.accountId != null && !it.isPending && !it.rawText.isNullOrBlank() }
    }

    override suspend fun clearAll(): Int = synchronized(lock) {
        val count = expenses.size
        evidence.clear()
        expenses.clear()
        notifyFlow()
        count
    }
}
