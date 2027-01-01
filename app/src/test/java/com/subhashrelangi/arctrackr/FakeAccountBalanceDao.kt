package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Reusable in-memory fake [AccountBalanceDao] for JVM unit tests (Phase 1.10.2 Batch 3).
 */
class FakeAccountBalanceDao : AccountBalanceDao {
    private val lock = Any()
    private val obs = mutableListOf<AccountBalanceObservation>()
    private val meta = mutableMapOf<String, AccountMetadata>()
    private val obsFlow = MutableStateFlow<List<AccountBalanceObservation>>(emptyList())
    private val metaFlow = MutableStateFlow<List<AccountMetadata>>(emptyList())

    var failOnInsert: Boolean = false
    var linkedExpenseDaoForConditionalChecks: com.subhashrelangi.arctrackr.data.ExpenseDao? = null
    var linkedAccountDaoForConditionalChecks: com.subhashrelangi.arctrackr.data.KnownFinancialAccountDao? = null
    var linkedRejectedDaoForConditionalChecks: com.subhashrelangi.arctrackr.data.RejectedFinancialAccountDao? = null

    private fun emitObs() {
        obsFlow.value = obs.sortedWith(
            compareByDescending<AccountBalanceObservation> { it.effectiveAtMillis }
                .thenByDescending { it.observedAtMillis }
        )
    }

    private fun emitMeta() {
        metaFlow.value = meta.values.toList()
    }

    override suspend fun insertObservationIgnore(observation: AccountBalanceObservation): Long = synchronized(lock) {
        if (failOnInsert) throw RuntimeException("Simulated balance observation insert failure")
        val dup = obs.any {
            it.accountId == observation.accountId &&
                observation.sourceKey != null &&
                it.sourceKey == observation.sourceKey &&
                it.balanceType == observation.balanceType
        }
        if (dup) return@synchronized -1L
        obs.add(observation)
        emitObs()
        1L
    }

    override suspend fun insertObservationIfEligible(
        id: String,
        accountId: String,
        amountMinor: Long,
        balanceType: String,
        reliability: String,
        source: String,
        sourceKey: String?,
        transactionId: Int,
        effectiveAtMillis: Long,
        observedAtMillis: Long,
        timestampPrecision: String,
        reconciliationState: String,
        discrepancyMinor: Long?,
        note: String?,
        expectedRawText: String,
        expectedInstrumentType: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?,
        expectedInstitutionId: String?,
        expectedAccountSuffix: String,
        expectedCanonicalInstitutionId: String?,
        expectedExpenseAccountSuffix: String?,
        expectedTimestampPrecision: String?,
        expectedSource: String?
    ): Long {
        val eligible = isObservationStillEligible(
            transactionId = transactionId,
            accountId = accountId,
            expectedRawText = expectedRawText,
            expectedInstrumentType = expectedInstrumentType,
            expectedType = expectedType,
            expectedDateMillis = expectedDateMillis,
            expectedNotificationKey = expectedNotificationKey,
            expectedInstitutionId = expectedInstitutionId,
            expectedAccountSuffix = expectedAccountSuffix,
            expectedCanonicalInstitutionId = expectedCanonicalInstitutionId,
            expectedExpenseAccountSuffix = expectedExpenseAccountSuffix,
            expectedTimestampPrecision = expectedTimestampPrecision,
            expectedSource = expectedSource
        )
        if (!eligible) return 0L

        return insertObservationIgnore(
            AccountBalanceObservation(
                id = id,
                accountId = accountId,
                amountMinor = amountMinor,
                balanceType = balanceType,
                reliability = reliability,
                source = source,
                sourceKey = sourceKey,
                transactionId = transactionId,
                effectiveAtMillis = effectiveAtMillis,
                observedAtMillis = observedAtMillis,
                timestampPrecision = timestampPrecision,
                reconciliationState = reconciliationState,
                discrepancyMinor = discrepancyMinor,
                note = note
            )
        )
    }

    override suspend fun isObservationStillEligible(
        transactionId: Int,
        accountId: String,
        expectedRawText: String,
        expectedInstrumentType: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?,
        expectedInstitutionId: String?,
        expectedAccountSuffix: String,
        expectedCanonicalInstitutionId: String?,
        expectedExpenseAccountSuffix: String?,
        expectedTimestampPrecision: String?,
        expectedSource: String?
    ): Boolean {
        val expDao = linkedExpenseDaoForConditionalChecks
        if (expDao != null) {
            val exp = expDao.getExpenseById(transactionId) ?: return false
            if (exp.isPending ||
                exp.type.equals("Unknown", ignoreCase = true) ||
                exp.type != expectedType ||
                exp.accountId != accountId ||
                exp.accountSuffix != expectedExpenseAccountSuffix ||
                exp.dateMillis != expectedDateMillis ||
                exp.timestampPrecision != expectedTimestampPrecision ||
                exp.source != expectedSource ||
                exp.notificationKey != expectedNotificationKey ||
                exp.rawText != expectedRawText
            ) {
                return false
            }
        }
        val acctDao = linkedAccountDaoForConditionalChecks
        if (acctDao != null) {
            val acct = acctDao.getById(accountId) ?: return false
            if (acct.instrumentType.name != expectedInstrumentType ||
                acct.institutionId != expectedInstitutionId ||
                acct.accountSuffix != expectedAccountSuffix
            ) {
                return false
            }
        }
        val rejDao = linkedRejectedDaoForConditionalChecks
        if (rejDao != null) {
            if (rejDao.isRejected(accountId)) return false
            if (!expectedCanonicalInstitutionId.isNullOrBlank()) {
                val canonicalRejected = rejDao.getAll().any { r ->
                    r.instrumentType.name == expectedInstrumentType &&
                        r.accountSuffix == expectedAccountSuffix &&
                        !r.institutionId.isNullOrBlank() &&
                        r.institutionId.equals(expectedCanonicalInstitutionId, ignoreCase = true)
                }
                if (canonicalRejected) return false
            }
        }
        return true
    }

    override suspend fun countObservationForKey(
        accountId: String,
        sourceKey: String?,
        balanceType: String
    ): Int = synchronized(lock) {
        obs.count {
            it.accountId == accountId && it.sourceKey == sourceKey && it.balanceType == balanceType
        }
    }

    override suspend fun deleteNonManualObservationByKey(
        transactionId: Int,
        accountId: String,
        sourceKey: String?,
        balanceType: String
    ): Int = synchronized(lock) {
        if (BalanceObservationType.fromNameOrNull(balanceType)?.isManual == true) return@synchronized 0
        val n = obs.count {
            it.transactionId == transactionId &&
                it.accountId == accountId &&
                it.sourceKey == sourceKey &&
                it.balanceType == balanceType
        }
        obs.removeAll {
            it.transactionId == transactionId &&
                it.accountId == accountId &&
                it.sourceKey == sourceKey &&
                it.balanceType == balanceType
        }
        if (n > 0) emitObs()
        n
    }

    override suspend fun deleteNonManualObservationsForTxIfMatches(
        transactionId: Int,
        accountId: String,
        sourceKey: String?,
        expectedRawText: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?,
        expectedExpenseAccountSuffix: String?
    ): Int {
        val expDao = linkedExpenseDaoForConditionalChecks
        if (expDao != null) {
            val exp = expDao.getExpenseById(transactionId) ?: return 0
            if (exp.accountId != accountId ||
                exp.accountSuffix != expectedExpenseAccountSuffix ||
                exp.type != expectedType ||
                exp.dateMillis != expectedDateMillis ||
                exp.notificationKey != expectedNotificationKey ||
                exp.rawText != expectedRawText
            ) return 0
        }
        return synchronized(lock) {
            val n = obs.count {
                it.transactionId == transactionId &&
                    it.accountId == accountId &&
                    it.sourceKey == sourceKey &&
                    BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
            }
            obs.removeAll {
                it.transactionId == transactionId &&
                    it.accountId == accountId &&
                    it.sourceKey == sourceKey &&
                    BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
            }
            if (n > 0) emitObs()
            n
        }
    }

    override suspend fun deleteNonManualObservationByKeyIfMatches(
        transactionId: Int,
        accountId: String,
        sourceKey: String?,
        balanceType: String,
        expectedRawText: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?,
        expectedExpenseAccountSuffix: String?
    ): Int {
        val expDao = linkedExpenseDaoForConditionalChecks
        if (expDao != null) {
            val exp = expDao.getExpenseById(transactionId) ?: return 0
            if (exp.accountId != accountId ||
                exp.accountSuffix != expectedExpenseAccountSuffix ||
                exp.type != expectedType ||
                exp.dateMillis != expectedDateMillis ||
                exp.notificationKey != expectedNotificationKey ||
                exp.rawText != expectedRawText
            ) return 0
        }
        return deleteNonManualObservationByKey(transactionId, accountId, sourceKey, balanceType)
    }

    override suspend fun deleteOrphanedNonManualObservations(): Int {
        val expDao = linkedExpenseDaoForConditionalChecks ?: return 0
        val rejDao = linkedRejectedDaoForConditionalChecks
        val snapshot = synchronized(lock) { obs.toList() }
        val toRemove = mutableSetOf<String>()
        for (o in snapshot) {
            val txId = o.transactionId ?: continue
            if (BalanceObservationType.fromNameOrNull(o.balanceType)?.isManual == true) continue
            val exp = expDao.getExpenseById(txId)
            val expectedKey = if (exp != null) {
                exp.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${exp.id}"
            } else null
            val ineligible = exp == null ||
                exp.isPending ||
                exp.type.equals("Unknown", ignoreCase = true) ||
                exp.accountId != o.accountId ||
                exp.rawText.isNullOrBlank() ||
                (o.sourceKey != null && o.sourceKey != expectedKey) ||
                (rejDao?.isRejected(o.accountId) == true)
            if (ineligible) toRemove.add(o.id)
        }
        return synchronized(lock) {
            val n = obs.count { it.id in toRemove }
            obs.removeAll { it.id in toRemove }
            if (n > 0) emitObs()
            n
        }
    }

    override suspend fun getObservationsForTransactions(transactionIds: List<Int>): List<AccountBalanceObservation> = synchronized(lock) {
        val set = transactionIds.toSet()
        obs.filter { it.transactionId != null && it.transactionId in set }
    }

    override suspend fun upsertObservation(observation: AccountBalanceObservation) = synchronized(lock) {
        if (failOnInsert) throw RuntimeException("Simulated balance observation upsert failure")
        obs.removeAll { it.id == observation.id }
        obs.add(observation)
        emitObs()
    }

    override suspend fun upsertObservations(observations: List<AccountBalanceObservation>) = synchronized(lock) {
        observations.forEach { obs.removeAll { e -> e.id == it.id }; obs.add(it) }
        emitObs()
    }

    override suspend fun updateObservation(observation: AccountBalanceObservation): Int = synchronized(lock) {
        val idx = obs.indexOfFirst { it.id == observation.id }
        if (idx < 0) return@synchronized 0
        obs[idx] = observation
        emitObs()
        1
    }

    override fun getAllObservationsFlow(): Flow<List<AccountBalanceObservation>> = obsFlow

    override suspend fun getAllObservations(): List<AccountBalanceObservation> = synchronized(lock) {
        obs.sortedWith(
            compareByDescending<AccountBalanceObservation> { it.effectiveAtMillis }
                .thenByDescending { it.observedAtMillis }
        )
    }

    override suspend fun getObservationsForAccount(accountId: String): List<AccountBalanceObservation> = synchronized(lock) {
        obs.filter { it.accountId == accountId }.sortedWith(
            compareByDescending<AccountBalanceObservation> { it.effectiveAtMillis }
                .thenByDescending { it.observedAtMillis }
        )
    }

    override suspend fun reassignManualObservations(fromAccountId: String, toAccountId: String): Int = synchronized(lock) {
        var moved = 0
        for (i in obs.indices) {
            val cur = obs[i]
            if (cur.accountId == fromAccountId &&
                BalanceObservationType.fromNameOrNull(cur.balanceType)?.isManual == true
            ) {
                obs[i] = cur.copy(accountId = toAccountId)
                moved++
            }
        }
        if (moved > 0) emitObs()
        moved
    }

    override suspend fun countManualObservationsForAccount(accountId: String): Int = synchronized(lock) {
        obs.count {
            it.accountId == accountId &&
                BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual == true
        }
    }

    override suspend fun deleteObservationById(id: String): Int = synchronized(lock) {
        val removed = if (obs.removeAll { it.id == id }) 1 else 0
        if (removed > 0) emitObs()
        removed
    }

    override suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int =
        deleteNonManualLocal(transactionId)

    override suspend fun deleteNonManualObservationsForTransactions(transactionIds: List<Int>): Int = synchronized(lock) {
        val targets = transactionIds.toSet()
        val n = obs.count {
            it.transactionId != null && it.transactionId in targets &&
                BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
        }
        obs.removeAll {
            it.transactionId != null && it.transactionId in targets &&
                BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
        }
        if (n > 0) emitObs()
        n
    }

    override suspend fun deleteObservationsForAccount(accountId: String): Int = synchronized(lock) {
        val n = obs.count { it.accountId == accountId }
        obs.removeAll { it.accountId == accountId }
        if (n > 0) emitObs()
        n
    }

    override suspend fun clearAllObservations() = synchronized(lock) {
        obs.clear()
        emitObs()
    }

    override suspend fun upsertMetadata(metadata: AccountMetadata) = synchronized(lock) {
        meta[metadata.accountId] = metadata
        emitMeta()
    }

    override suspend fun upsertAllMetadata(metadata: List<AccountMetadata>) = synchronized(lock) {
        metadata.forEach { meta[it.accountId] = it }
        emitMeta()
    }

    override fun getAllMetadataFlow(): Flow<List<AccountMetadata>> = metaFlow

    override suspend fun getAllMetadata(): List<AccountMetadata> = synchronized(lock) {
        meta.values.toList()
    }

    override suspend fun getMetadata(accountId: String): AccountMetadata? = synchronized(lock) {
        meta[accountId]
    }

    override suspend fun deleteMetadata(accountId: String): Int = synchronized(lock) {
        val removed = if (meta.remove(accountId) != null) 1 else 0
        if (removed > 0) emitMeta()
        removed
    }

    override suspend fun clearAllMetadata() = synchronized(lock) {
        meta.clear()
        emitMeta()
    }

    // Helper for Batch 3 deleteNonManual tests (will become override after DAO method is added)
    fun deleteNonManualLocal(transactionId: Int): Int = synchronized(lock) {
        val n = obs.count {
            it.transactionId == transactionId &&
                BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
        }
        obs.removeAll {
            it.transactionId == transactionId &&
                BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual != true
        }
        if (n > 0) emitObs()
        n
    }
}
