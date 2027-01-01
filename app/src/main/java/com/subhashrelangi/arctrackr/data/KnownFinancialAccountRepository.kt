package com.subhashrelangi.arctrackr.data

import android.database.sqlite.SQLiteConstraintException
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType

/**
 * Thrown when attempting to create or upsert a financial account whose canonical identity
 * is explicitly rejected (Phase 1.10.2 Batch 2.1 / RCS-008).
 * Callers must perform explicit user-authorized restoration instead of bypassing via upsert.
 */
class AccountRejectedException(
    val rejectionId: String,
    message: String = "Cannot create or modify rejected account $rejectionId; explicit restoration required"
) : IllegalStateException(message)

/**
 * Thrown when multiple competing legacy/canonical financial account rows share the same
 * canonical identity and cannot be automatically merged without risking ownership loss
 * (Phase 1.10.2 Batch 3 / RCS-011).
 */
class AccountIdentityConflictException(
    message: String
) : IllegalStateException(message)

/**
 * Repository providing persistent management and deterministic merging
 * for known financial accounts (Milestone 2 / Phase 1.10.2 Batch 1.1 / Batch 2.1).
 */
class KnownFinancialAccountRepository(
    private val dao: KnownFinancialAccountDao,
    private val rejectedAccountDao: RejectedFinancialAccountDao? = null
) {

    /**
     * Upserts a known financial account.
     *
     * Thread-safe and atomic across ALL repository instances in the process (RCS-004).
     * Never allows ANY account (including [AccountSource.USER_CONFIRMED]) to be created or
     * mutated while an exact or canonically equivalent rejection exists (RCS-008).
     * Explicit restoration MUST go through `AccountReconciliationManager.restoreRejectedAccount`.
     */
    fun upsert(incoming: KnownFinancialAccount): KnownFinancialAccount = synchronized(PROCESS_WRITE_LOCK) {
        upsertInTransaction(incoming)
    }

    /**
     * Performs the rejection-checked upsert without acquiring [PROCESS_WRITE_LOCK].
     * MUST only be called when already inside a Room SQLite transaction (which provides
     * cross-thread/cross-instance serialization via SQLite's write lock), preventing AB-BA
     * lock-order inversion between [PROCESS_WRITE_LOCK] and SQLite `withTransaction`.
     */
    internal fun upsertInTransaction(incoming: KnownFinancialAccount): KnownFinancialAccount {
        // AID-006 / RCS-008: Never allow active + rejected records for the same canonical identity.
        val activeRejection = findMatchingRejectionLocked(
            id = incoming.id,
            institutionId = incoming.institutionId,
            instrumentType = incoming.instrumentType,
            accountSuffix = incoming.accountSuffix
        )
        if (activeRejection != null) {
            throw AccountRejectedException(activeRejection.id)
        }
        val existing = dao.getById(incoming.id)
        if (existing == null) {
            // RCS-011: Check for pre-existing legacy noncanonical rows sharing the same canonical identity.
            // If exactly one exists, reuse its stable persisted ID instead of creating a duplicate!
            // If multiple competing rows already exist, fail recoverably rather than blindly merging.
            val equivalents = findCanonicalEquivalentsLocked(
                institutionId = incoming.institutionId,
                instrumentType = incoming.instrumentType,
                accountSuffix = incoming.accountSuffix
            )
            if (equivalents.size > 1) {
                throw AccountIdentityConflictException(
                    "Multiple conflicting account records share this canonical identity"
                )
            }
            if (equivalents.size == 1) {
                val legacy = equivalents.single()
                if (legacy.source == AccountSource.USER_CONFIRMED && incoming.source != AccountSource.USER_CONFIRMED) {
                    return legacy
                }
                val merged = mergeAccounts(legacy, incoming)
                dao.update(merged)
                return merged
            }
            return try {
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
            return existing
        }

        val merged = mergeAccounts(existing, incoming)
        dao.update(merged)
        return merged
    }

    /**
     * Inserts a strictly NEW account inside an active Room transaction without ever merging into
     * an existing canonical or legacy equivalent row (Phase 1.10.3 Batch 1.1 / F103-006).
     */
    internal fun insertNewStrictInTransaction(incoming: KnownFinancialAccount): KnownFinancialAccount {
        val activeRejection = findMatchingRejectionLocked(
            id = incoming.id,
            institutionId = incoming.institutionId,
            instrumentType = incoming.instrumentType,
            accountSuffix = incoming.accountSuffix
        )
        if (activeRejection != null) {
            throw AccountRejectedException(activeRejection.id)
        }
        if (dao.getById(incoming.id) != null) {
            throw AccountIdentityConflictException("Account ${incoming.id} already exists")
        }
        val equivalents = findCanonicalEquivalentsLocked(
            institutionId = incoming.institutionId,
            instrumentType = incoming.instrumentType,
            accountSuffix = incoming.accountSuffix
        )
        if (equivalents.isNotEmpty()) {
            throw AccountIdentityConflictException(
                "Proposed identity collides with existing canonical/legacy account record(s)"
            )
        }
        dao.insert(incoming)
        return incoming
    }

    companion object {
        // RCS-004: Process-wide lock shared across all repository instances.
        private val PROCESS_WRITE_LOCK = Any()
        private const val SQLITE_MAX_PARAMS = 900

        /**
         * Canonical identity tuple used for alias-safe equality across banks, cards, wallets, and cash.
         */
        fun canonicalIdentityKey(
            institutionId: String?,
            instrumentType: InstrumentType,
            accountSuffix: String
        ): Triple<String, InstrumentType, String> {
            val inst = CanonicalInstitutionRegistry.canonicalStorageId(institutionId, instrumentType).orEmpty()
            val safeSuffix = when (instrumentType) {
                InstrumentType.CASH -> ""
                InstrumentType.WALLET -> accountSuffix.filter { it.isDigit() }.takeLast(4)
                else -> AccountIdentityExtractor.safeSuffix(accountSuffix)
                    ?: accountSuffix.filter { it.isDigit() }.takeLast(4)
            }
            return Triple(inst, instrumentType, safeSuffix)
        }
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

    /**
     * Batch-scoped PK lookup obeying SQLite's parameter limit (BR-005).
     */
    fun getByIds(ids: Collection<String>): List<KnownFinancialAccount> {
        if (ids.isEmpty()) return emptyList()
        return ids.distinct().chunked(SQLITE_MAX_PARAMS).flatMap { chunk -> dao.getByIds(chunk) }
    }

    /**
     * Batch-scoped rejection PK lookup obeying SQLite's parameter limit (BR-005).
     */
    fun getRejectedIdsFor(ids: Collection<String>): Set<String> {
        val rejDao = rejectedAccountDao ?: return emptySet()
        if (ids.isEmpty()) return emptySet()
        val found = mutableSetOf<String>()
        for (chunk in ids.distinct().chunked(SQLITE_MAX_PARAMS)) {
            found.addAll(rejDao.getByIds(chunk).map { it.id })
        }
        return found
    }

    fun findByExact(
        institutionId: String?,
        instrumentType: InstrumentType,
        suffix: String
    ): KnownFinancialAccount? {
        val safe = AccountIdentityExtractor.safeSuffix(suffix) ?: suffix.filter { it.isDigit() }
        val id = KnownFinancialAccount.generateId(institutionId, instrumentType, safe)
        dao.getById(id)?.let { return it }
        // RCS-011: Fall back to a unique canonical-equivalent legacy row when exact ID is absent.
        val equivalents = findCanonicalEquivalentsLocked(institutionId, instrumentType, safe)
        return equivalents.singleOrNull()
    }

    internal fun findCanonicalEquivalents(
        institutionId: String?,
        instrumentType: InstrumentType,
        accountSuffix: String
    ): List<KnownFinancialAccount> = synchronized(PROCESS_WRITE_LOCK) {
        findCanonicalEquivalentsLocked(institutionId, instrumentType, accountSuffix)
    }

    internal fun findCanonicalEquivalentsLocked(
        institutionId: String?,
        instrumentType: InstrumentType,
        accountSuffix: String
    ): List<KnownFinancialAccount> {
        val targetKey = canonicalIdentityKey(institutionId, instrumentType, accountSuffix)
        if (targetKey.first.isBlank()) return emptyList()
        val candidates = when (instrumentType) {
            InstrumentType.CASH, InstrumentType.WALLET -> dao.findByInstrumentType(instrumentType)
            else -> {
                val safe = AccountIdentityExtractor.safeSuffix(accountSuffix) ?: accountSuffix.filter { it.isDigit() }
                if (safe.isBlank()) emptyList() else dao.findBySuffix(safe)
            }
        }
        return candidates.filter { acct ->
            canonicalIdentityKey(acct.institutionId, acct.instrumentType, acct.accountSuffix) == targetKey
        }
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

    fun findRejectedBySuffix(suffix: String): List<RejectedFinancialAccount> {
        val safe = AccountIdentityExtractor.safeSuffix(suffix) ?: suffix.filter { it.isDigit() }
        if (safe.isBlank()) return emptyList()
        return rejectedAccountDao?.findBySuffix(safe).orEmpty()
    }

    fun findMatchingRejection(account: KnownFinancialAccount): RejectedFinancialAccount? = synchronized(PROCESS_WRITE_LOCK) {
        findMatchingRejectionLocked(
            id = account.id,
            institutionId = account.institutionId,
            instrumentType = account.instrumentType,
            accountSuffix = account.accountSuffix
        )
    }

    private fun findMatchingRejectionLocked(
        id: String,
        institutionId: String?,
        instrumentType: InstrumentType,
        accountSuffix: String
    ): RejectedFinancialAccount? {
        val rejDao = rejectedAccountDao ?: return null
        rejDao.getById(id)?.let { return it }

        val canonicalId = if (instrumentType == InstrumentType.CASH) {
            "cash_liquid"
        } else if (!institutionId.isNullOrBlank()) {
            KnownFinancialAccount.generateId(institutionId, instrumentType, accountSuffix)
        } else null
        if (canonicalId != null && canonicalId != id) {
            rejDao.getById(canonicalId)?.let { return it }
        }

        val targetKey = canonicalIdentityKey(institutionId, instrumentType, accountSuffix)
        if (targetKey.first.isBlank()) return null
        val candidates = if (accountSuffix.isNotBlank()) {
            val safe = AccountIdentityExtractor.safeSuffix(accountSuffix) ?: accountSuffix.filter { it.isDigit() }
            rejDao.findBySuffix(safe)
        } else {
            rejDao.getAll()
        }
        return candidates.firstOrNull { rej ->
            canonicalIdentityKey(rej.institutionId, rej.instrumentType, rej.accountSuffix) == targetKey
        }
    }

    fun isIdentityRejected(
        institutionId: String?,
        instrumentType: InstrumentType,
        suffix: String
    ): Boolean {
        val rejDao = rejectedAccountDao ?: return false
        val id = KnownFinancialAccount.generateId(institutionId, instrumentType, suffix)
        if (rejDao.isRejected(id)) return true
        return findMatchingRejectionLocked(id, institutionId, instrumentType, suffix) != null
    }

    fun getRejectedById(id: String): RejectedFinancialAccount? = rejectedAccountDao?.getById(id)

    fun getAllRejected(): List<RejectedFinancialAccount> = rejectedAccountDao?.getAll().orEmpty()

    fun getAllRejectedFlow(): kotlinx.coroutines.flow.Flow<List<RejectedFinancialAccount>> =
        rejectedAccountDao?.getAllFlow() ?: kotlinx.coroutines.flow.flowOf(emptyList())

    fun getRejectedIds(): Set<String> = rejectedAccountDao?.getAllIds()?.toSet().orEmpty()

    fun getRejectedCount(): Int = rejectedAccountDao?.getCount() ?: 0

    fun recordRejection(rejection: RejectedFinancialAccount): RejectedFinancialAccount = synchronized(PROCESS_WRITE_LOCK) {
        recordRejectionInTransaction(rejection)
    }

    internal fun recordRejectionInTransaction(rejection: RejectedFinancialAccount): RejectedFinancialAccount {
        val dao = rejectedAccountDao
            ?: throw IllegalStateException("RejectedFinancialAccountDao is required to record persistent account rejection")
        dao.upsert(rejection)
        return rejection
    }

    fun recordRejectionIfAbsent(rejection: RejectedFinancialAccount): Boolean = synchronized(PROCESS_WRITE_LOCK) {
        val dao = rejectedAccountDao ?: return@synchronized false
        dao.insertIgnore(rejection) != -1L
    }

    fun removeRejection(id: String): Boolean = synchronized(PROCESS_WRITE_LOCK) {
        removeRejectionInTransaction(id)
    }

    internal fun removeRejectionInTransaction(id: String): Boolean {
        val dao = rejectedAccountDao ?: return false
        return dao.deleteById(id) > 0
    }

    fun deleteAllRejections(): Int = synchronized(PROCESS_WRITE_LOCK) {
        rejectedAccountDao?.deleteAll() ?: 0
    }
}
