package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccountDao
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/**
 * In-memory fake [RejectedFinancialAccountDao] for JVM unit tests (Room v14 / Phase 1.10.2 Batch 2).
 */
class FakeRejectedFinancialAccountDao : RejectedFinancialAccountDao {
    private val lock = Any()
    private val items = linkedMapOf<String, RejectedFinancialAccount>()
    private val flow = MutableStateFlow<List<RejectedFinancialAccount>>(emptyList())

    private fun emit() {
        flow.value = items.values.sortedByDescending { it.rejectedAtMillis }
    }

    override fun getById(id: String): RejectedFinancialAccount? = synchronized(lock) { items[id] }

    override fun getByIds(ids: List<String>): List<RejectedFinancialAccount> = synchronized(lock) {
        ids.mapNotNull { items[it] }
    }

    override fun isRejected(id: String): Boolean = synchronized(lock) { items.containsKey(id) }

    override fun getAllIds(): List<String> = synchronized(lock) { items.keys.toList() }

    override fun getAll(): List<RejectedFinancialAccount> = synchronized(lock) {
        items.values.sortedByDescending { it.rejectedAtMillis }
    }

    override fun getAllFlow(): Flow<List<RejectedFinancialAccount>> = flow.map { it }

    override fun getCount(): Int = synchronized(lock) { items.size }

    override fun findBySuffix(accountSuffix: String): List<RejectedFinancialAccount> = synchronized(lock) {
        items.values.filter { it.accountSuffix == accountSuffix }.sortedByDescending { it.rejectedAtMillis }
    }

    override fun insertIgnore(rejection: RejectedFinancialAccount): Long = synchronized(lock) {
        if (items.containsKey(rejection.id)) return@synchronized -1L
        items[rejection.id] = rejection
        emit()
        1L
    }

    override fun upsert(rejection: RejectedFinancialAccount): Long = synchronized(lock) {
        items[rejection.id] = rejection
        emit()
        1L
    }

    override fun deleteById(id: String): Int = synchronized(lock) {
        val removed = if (items.remove(id) != null) 1 else 0
        if (removed > 0) emit()
        removed
    }

    override fun deleteAll(): Int = synchronized(lock) {
        val count = items.size
        items.clear()
        emit()
        count
    }
}
