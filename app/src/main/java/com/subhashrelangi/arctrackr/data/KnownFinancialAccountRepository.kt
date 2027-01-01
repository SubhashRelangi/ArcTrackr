package com.subhashrelangi.arctrackr.data

import android.database.sqlite.SQLiteConstraintException
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType

/**
 * Repository providing persistent management and deterministic merging
 * for known financial accounts (Milestone 2 / Phase 1.10.2 Batch 1.1).
 */
class KnownFinancialAccountRepository(
    private val dao: KnownFinancialAccountDao,
    private val rejectedAccountDao: RejectedFinancialAccountDao? = null
) {

    /**
     * Upserts a known financial account.
     *
     * Thread-safe and atomic across ALL repository instances in the process (RCS-004).
     * If an account with the same canonical ID exists:
     * - Preserves stable ID.
     * - Preserves createdAt timestamp.
     * - Updates updatedAt timestamp.
     * - NEVER overwrites or downgrades an existing [AccountSource.USER_CONFIRMED] account with inferred metadata.
     * - Upgrades institution information ONLY if incoming provides it and existing was null/blank.
     * - Upgrades confidence if incoming confidence is higher quality.
     * - Does NOT overwrite good metadata with null/unknown.
     * - Preserves instrument type (never converts BANK_ACCOUNT to CARD or vice versa).
     */
    fun upsert(incoming: KnownFinancialAccount): KnownFinancialAccount = synchronized(PROCESS_WRITE_LOCK) {
        // AID-006: Never allow automatic/inferred ingestion to recreate an explicitly rejected account.
        if (incoming.source != AccountSource.USER_CONFIRMED && rejectedAccountDao?.isRejected(incoming.id) == true) {
            throw IllegalStateException("Cannot automatically register explicitly rejected account ${incoming.id}")
        }
        val existing = dao.getById(incoming.id)
        if (existing == null) {
            return@synchronized try {
                dao.insert(incoming)
                incoming
            } catch (_: SQLiteConstraintException) {
                // Concurrent cross-process or direct DAO insert beat us: re-read and merge safely.
                val raced = dao.getById(incoming.id) ?: throw IllegalStateException("Concurrent constraint conflict without existing row for ${incoming.id}")
                if (raced.source == AccountSource.USER_CONFIRMED && incoming.source != AccountSource.USER_CONFIRMED) {
                    raced
                } else {
                    val merged = mergeAccounts(raced, incoming)
                    dao.update(merged)
                    merged
                }
            }
        }

        // Never let inferred evidence overwrite, downgrade, or mutate a USER_CONFIRMED account.
        if (existing.source == AccountSource.USER_CONFIRMED && incoming.source != AccountSource.USER_CONFIRMED) {
            return@synchronized existing
        }

        val merged = mergeAccounts(existing, incoming)
        dao.update(merged)
        merged
    }

    companion object {
        // RCS-004: Process-wide lock shared across all repository instances.
        private val PROCESS_WRITE_LOCK = Any()
    }

    private fun mergeAccounts(
        existing: KnownFinancialAccount,
        incoming: KnownFinancialAccount
    ): KnownFinancialAccount {
        val id = existing.id
        val createdAt = existing.createdAt
        val updatedAt = maxOf(incoming.updatedAt, System.currentTimeMillis())

        val isUserConfirmedUpgrade = incoming.source == AccountSource.USER_CONFIRMED
        val institutionId = if (isUserConfirmedUpgrade) {
            incoming.institutionId?.takeUnless { it.isBlank() } ?: existing.institutionId
        } else {
            existing.institutionId?.takeUnless { it.isBlank() } ?: incoming.institutionId
        }
        val institutionName = if (isUserConfirmedUpgrade) {
            incoming.institutionName?.takeUnless { it.isBlank() } ?: existing.institutionName
        } else {
            existing.institutionName?.takeUnless { it.isBlank() } ?: incoming.institutionName
        }
        val instrumentType = existing.instrumentType
        val accountSuffix = existing.accountSuffix

        val confidence = if (incoming.confidence.qualityScore() >= existing.confidence.qualityScore()) {
            incoming.confidence
        } else {
            existing.confidence
        }

        val source = when {
            existing.source == AccountSource.USER_CONFIRMED && incoming.source != AccountSource.USER_CONFIRMED -> existing.source
            incoming.source == AccountSource.USER_CONFIRMED -> incoming.source
            incoming.confidence.qualityScore() >= existing.confidence.qualityScore() -> incoming.source
            else -> existing.source
        }

        return KnownFinancialAccount(
            id = id,
            institutionId = institutionId,
            institutionName = institutionName,
            accountSuffix = accountSuffix,
            instrumentType = instrumentType,
            confidence = confidence,
            source = source,
            createdAt = createdAt,
            updatedAt = updatedAt
        )
    }

    fun getById(id: String): KnownFinancialAccount? = dao.getById(id)

    fun findByExact(
        institutionId: String?,
        instrumentType: InstrumentType,
        suffix: String
    ): KnownFinancialAccount? {
        val safe = AccountIdentityExtractor.safeSuffix(suffix) ?: suffix.filter { it.isDigit() }
        val id = KnownFinancialAccount.generateId(institutionId, instrumentType, safe)
        return dao.getById(id)
    }

    fun findBySuffix(suffix: String): List<KnownFinancialAccount> {
        val safe = AccountIdentityExtractor.safeSuffix(suffix) ?: suffix.filter { it.isDigit() }
        return dao.findBySuffix(safe)
    }

    fun findByInstitutionAndSuffix(
        institutionId: String,
        suffix: String
    ): List<KnownFinancialAccount> {
        val safe = AccountIdentityExtractor.safeSuffix(suffix) ?: suffix.filter { it.isDigit() }
        return dao.findByInstitutionAndSuffix(institutionId.trim().lowercase(), safe)
    }

    fun findByInstrumentType(instrumentType: InstrumentType): List<KnownFinancialAccount> =
        dao.findByInstrumentType(instrumentType)

    fun findByInstitutionAndType(
        institutionId: String?,
        instrumentType: InstrumentType
    ): KnownFinancialAccount? =
        dao.findByInstitutionAndType(institutionId?.trim()?.lowercase(), instrumentType)

    fun getAll(): List<KnownFinancialAccount> = dao.getAll()

    fun getAllFlow(): kotlinx.coroutines.flow.Flow<List<KnownFinancialAccount>> = dao.getAllFlow()

    fun getCount(): Int = dao.getCount()

    fun delete(account: KnownFinancialAccount): Boolean = dao.delete(account) > 0

    fun deleteById(id: String): Boolean = dao.deleteById(id) > 0

    fun deleteAll(): Int = dao.deleteAll()

    // --- Persistent Account Rejection Registry (Room v14 / AID-006) ---

    fun isRejected(id: String): Boolean = rejectedAccountDao?.isRejected(id) == true

    fun isIdentityRejected(
        institutionId: String?,
        instrumentType: InstrumentType,
        suffix: String
    ): Boolean {
        val dao = rejectedAccountDao ?: return false
        val id = KnownFinancialAccount.generateId(institutionId, instrumentType, suffix)
        return dao.isRejected(id)
    }

    fun getRejectedById(id: String): RejectedFinancialAccount? = rejectedAccountDao?.getById(id)

    fun getAllRejected(): List<RejectedFinancialAccount> = rejectedAccountDao?.getAll().orEmpty()

    fun getAllRejectedFlow(): kotlinx.coroutines.flow.Flow<List<RejectedFinancialAccount>> =
        rejectedAccountDao?.getAllFlow() ?: kotlinx.coroutines.flow.flowOf(emptyList())

    fun getRejectedIds(): Set<String> = rejectedAccountDao?.getAllIds()?.toSet().orEmpty()

    fun getRejectedCount(): Int = rejectedAccountDao?.getCount() ?: 0

    fun recordRejection(rejection: RejectedFinancialAccount): RejectedFinancialAccount = synchronized(PROCESS_WRITE_LOCK) {
        val dao = rejectedAccountDao
            ?: throw IllegalStateException("RejectedFinancialAccountDao is required to record persistent account rejection")
        dao.upsert(rejection)
        rejection
    }

    fun recordRejectionIfAbsent(rejection: RejectedFinancialAccount): Boolean = synchronized(PROCESS_WRITE_LOCK) {
        val dao = rejectedAccountDao ?: return@synchronized false
        dao.insertIgnore(rejection) != -1L
    }

    fun removeRejection(id: String): Boolean = synchronized(PROCESS_WRITE_LOCK) {
        val dao = rejectedAccountDao ?: return@synchronized false
        dao.deleteById(id) > 0
    }

    fun deleteAllRejections(): Int = synchronized(PROCESS_WRITE_LOCK) {
        rejectedAccountDao?.deleteAll() ?: 0
    }
}
