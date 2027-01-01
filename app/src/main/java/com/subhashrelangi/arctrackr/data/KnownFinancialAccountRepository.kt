package com.subhashrelangi.arctrackr.data

import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType

/**
 * Repository providing persistent management and deterministic merging
 * for known financial accounts (Milestone 2).
 */
class KnownFinancialAccountRepository(
    private val dao: KnownFinancialAccountDao
) {

    private val writeLock = Any()

    /**
     * Upserts a known financial account.
     *
     * Thread-safe and atomic for concurrent ingestion paths.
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
    fun upsert(incoming: KnownFinancialAccount): KnownFinancialAccount = synchronized(writeLock) {
        val existing = dao.getById(incoming.id)
        if (existing == null) {
            dao.insert(incoming)
            return@synchronized incoming
        }

        // Never let inferred evidence overwrite, downgrade, or mutate a USER_CONFIRMED account.
        if (existing.source == AccountSource.USER_CONFIRMED && incoming.source != AccountSource.USER_CONFIRMED) {
            return@synchronized existing
        }

        val merged = mergeAccounts(existing, incoming)
        dao.update(merged)
        merged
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
}
