package com.subhashrelangi.arctrackr.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountBalanceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertObservationIgnore(observation: AccountBalanceObservation): Long

    /**
     * Atomic write-boundary conditional insert for historical balance recovery
     * (Phase 1.10.2 Batch 3.1 / BR-002, Batch 3.2 / B32-005).
     *
     * Verifies inside SQLite at commit time (without holding a write lock during regex parsing):
     * - Expense still exists, is not pending, is not Unknown direction, matches [expectedType],
     *   [expectedDateMillis], [expectedNotificationKey], [expectedRawText], and still belongs to [accountId].
     * - Destination account still exists with matching [expectedInstrumentType], [expectedInstitutionId],
     *   and [expectedAccountSuffix].
     * - Destination account is NOT explicitly rejected (neither by exact ID nor by canonical
     *   `(institutionId, instrumentType, accountSuffix)` equivalence for legacy IDs).
     * - Uniqueness constraint `(accountId, sourceKey, balanceType)` deduplicates safely.
     */
    @Query("""
        INSERT OR IGNORE INTO account_balance_observations (
            id, accountId, amountMinor, balanceType, reliability, source,
            sourceKey, transactionId, effectiveAtMillis, observedAtMillis,
            timestampPrecision, reconciliationState, discrepancyMinor, note
        )
        SELECT
            :id, :accountId, :amountMinor, :balanceType, :reliability, :source,
            :sourceKey, :transactionId, :effectiveAtMillis, :observedAtMillis,
            :timestampPrecision, :reconciliationState, :discrepancyMinor, :note
        WHERE EXISTS (
            SELECT 1 FROM expenses e
            WHERE e.id = :transactionId
              AND e.isPending = 0
              AND e.type = :expectedType
              AND e.type != 'Unknown'
              AND e.accountId = :accountId
              AND e.dateMillis = :expectedDateMillis
              AND e.notificationKey IS :expectedNotificationKey
              AND e.rawText IS :expectedRawText
        )
          AND EXISTS (
            SELECT 1 FROM known_financial_accounts a
            WHERE a.id = :accountId
              AND a.instrumentType = :expectedInstrumentType
              AND a.institutionId IS :expectedInstitutionId
              AND a.accountSuffix = :expectedAccountSuffix
        )
          AND NOT EXISTS (
            SELECT 1 FROM rejected_financial_accounts r
            WHERE r.id = :accountId
               OR (
                   r.instrumentType = :expectedInstrumentType
                   AND r.accountSuffix = :expectedAccountSuffix
                   AND r.institutionId IS NOT NULL
                   AND r.institutionId != ''
                   AND LOWER(r.institutionId) = LOWER(:expectedCanonicalInstitutionId)
               )
        )
    """)
    suspend fun insertObservationIfEligible(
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
        expectedCanonicalInstitutionId: String?
    ): Long

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM expenses e
            WHERE e.id = :transactionId
              AND e.isPending = 0
              AND e.type = :expectedType
              AND e.type != 'Unknown'
              AND e.accountId = :accountId
              AND e.dateMillis = :expectedDateMillis
              AND e.notificationKey IS :expectedNotificationKey
              AND e.rawText IS :expectedRawText
        )
          AND EXISTS (
            SELECT 1 FROM known_financial_accounts a
            WHERE a.id = :accountId
              AND a.instrumentType = :expectedInstrumentType
              AND a.institutionId IS :expectedInstitutionId
              AND a.accountSuffix = :expectedAccountSuffix
        )
          AND NOT EXISTS (
            SELECT 1 FROM rejected_financial_accounts r
            WHERE r.id = :accountId
               OR (
                   r.instrumentType = :expectedInstrumentType
                   AND r.accountSuffix = :expectedAccountSuffix
                   AND r.institutionId IS NOT NULL
                   AND r.institutionId != ''
                   AND LOWER(r.institutionId) = LOWER(:expectedCanonicalInstitutionId)
               )
        )
    """)
    suspend fun isObservationStillEligible(
        transactionId: Int,
        accountId: String,
        expectedRawText: String,
        expectedInstrumentType: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?,
        expectedInstitutionId: String?,
        expectedAccountSuffix: String,
        expectedCanonicalInstitutionId: String?
    ): Boolean

    @Query("""
        SELECT COUNT(*) FROM account_balance_observations
        WHERE accountId = :accountId
          AND sourceKey IS :sourceKey
          AND balanceType = :balanceType
    """)
    suspend fun countObservationForKey(
        accountId: String,
        sourceKey: String?,
        balanceType: String
    ): Int

    @Query("""
        DELETE FROM account_balance_observations
        WHERE transactionId = :transactionId
          AND accountId = :accountId
          AND sourceKey IS :sourceKey
          AND balanceType = :balanceType
          AND balanceType NOT IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
    """)
    suspend fun deleteNonManualObservationByKey(
        transactionId: Int,
        accountId: String,
        sourceKey: String?,
        balanceType: String
    ): Int

    /**
     * Removes non-manual observations for [transactionId] & [accountId] & [sourceKey] ONLY if the
     * underlying expense still matches the exact snapshot that proved the evidence invalid/removed.
     */
    @Query("""
        DELETE FROM account_balance_observations
        WHERE transactionId = :transactionId
          AND accountId = :accountId
          AND sourceKey IS :sourceKey
          AND balanceType NOT IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
          AND EXISTS (
              SELECT 1 FROM expenses e
              WHERE e.id = :transactionId
                AND e.accountId = :accountId
                AND e.type = :expectedType
                AND e.dateMillis = :expectedDateMillis
                AND e.notificationKey IS :expectedNotificationKey
                AND e.rawText IS :expectedRawText
          )
    """)
    suspend fun deleteNonManualObservationsForTxIfMatches(
        transactionId: Int,
        accountId: String,
        sourceKey: String?,
        expectedRawText: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?
    ): Int

    @Query("""
        DELETE FROM account_balance_observations
        WHERE transactionId = :transactionId
          AND accountId = :accountId
          AND sourceKey IS :sourceKey
          AND balanceType = :balanceType
          AND balanceType NOT IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
          AND EXISTS (
              SELECT 1 FROM expenses e
              WHERE e.id = :transactionId
                AND e.accountId = :accountId
                AND e.type = :expectedType
                AND e.dateMillis = :expectedDateMillis
                AND e.notificationKey IS :expectedNotificationKey
                AND e.rawText IS :expectedRawText
          )
    """)
    suspend fun deleteNonManualObservationByKeyIfMatches(
        transactionId: Int,
        accountId: String,
        sourceKey: String?,
        balanceType: String,
        expectedRawText: String,
        expectedType: String,
        expectedDateMillis: Long,
        expectedNotificationKey: String?
    ): Int

    /**
     * Atomically replaces a stale non-manual transaction-derived observation ONLY if the expense
     * and account still match the exact snapshot verified during extraction (B32-001, B32-005).
     * Never deletes or overwrites `MANUAL_OPENING` or `MANUAL_CORRECTION`.
     */
    @Transaction
    suspend fun replaceNonManualObservationIfEligible(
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
        expectedCanonicalInstitutionId: String?
    ): Long {
        if (balanceType == BalanceObservationType.MANUAL_OPENING.name ||
            balanceType == BalanceObservationType.MANUAL_CORRECTION.name
        ) {
            return 0L
        }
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
            expectedCanonicalInstitutionId = expectedCanonicalInstitutionId
        )
        if (!eligible) return 0L
        deleteNonManualObservationByKey(transactionId, accountId, sourceKey, balanceType)
        return insertObservationIfEligible(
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
            note = note,
            expectedRawText = expectedRawText,
            expectedInstrumentType = expectedInstrumentType,
            expectedType = expectedType,
            expectedDateMillis = expectedDateMillis,
            expectedNotificationKey = expectedNotificationKey,
            expectedInstitutionId = expectedInstitutionId,
            expectedAccountSuffix = expectedAccountSuffix,
            expectedCanonicalInstitutionId = expectedCanonicalInstitutionId
        )
    }

    @Query("SELECT * FROM account_balance_observations WHERE transactionId IN (:transactionIds)")
    suspend fun getObservationsForTransactions(transactionIds: List<Int>): List<AccountBalanceObservation>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertObservation(observation: AccountBalanceObservation)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertObservations(observations: List<AccountBalanceObservation>)

    @Update
    suspend fun updateObservation(observation: AccountBalanceObservation): Int

    @Query("SELECT * FROM account_balance_observations ORDER BY effectiveAtMillis DESC, observedAtMillis DESC")
    fun getAllObservationsFlow(): Flow<List<AccountBalanceObservation>>

    @Query("SELECT * FROM account_balance_observations ORDER BY effectiveAtMillis DESC, observedAtMillis DESC")
    suspend fun getAllObservations(): List<AccountBalanceObservation>

    @Query("SELECT * FROM account_balance_observations WHERE accountId = :accountId ORDER BY effectiveAtMillis DESC, observedAtMillis DESC")
    suspend fun getObservationsForAccount(accountId: String): List<AccountBalanceObservation>

    @Query("DELETE FROM account_balance_observations WHERE id = :id")
    suspend fun deleteObservationById(id: String): Int

    /**
     * Removes ONLY non-manual transaction-derived observations linked to [transactionId],
     * preserving all explicit manual reconciliations (`MANUAL_OPENING`, `MANUAL_CORRECTION`).
     */
    @Query("""
        DELETE FROM account_balance_observations
        WHERE transactionId = :transactionId
          AND balanceType NOT IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
    """)
    suspend fun deleteNonManualObservationsForTransaction(transactionId: Int): Int

    @Query("""
        DELETE FROM account_balance_observations
        WHERE transactionId IN (:transactionIds)
          AND balanceType NOT IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
    """)
    suspend fun deleteNonManualObservationsForTransactions(transactionIds: List<Int>): Int

    @Query("DELETE FROM account_balance_observations WHERE accountId = :accountId")
    suspend fun deleteObservationsForAccount(accountId: String): Int

    @Query("DELETE FROM account_balance_observations")
    suspend fun clearAllObservations()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMetadata(metadata: AccountMetadata)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAllMetadata(metadata: List<AccountMetadata>)

    @Query("SELECT * FROM account_metadata")
    fun getAllMetadataFlow(): Flow<List<AccountMetadata>>

    @Query("SELECT * FROM account_metadata")
    suspend fun getAllMetadata(): List<AccountMetadata>

    @Query("SELECT * FROM account_metadata WHERE accountId = :accountId LIMIT 1")
    suspend fun getMetadata(accountId: String): AccountMetadata?

    @Query("DELETE FROM account_metadata WHERE accountId = :accountId")
    suspend fun deleteMetadata(accountId: String): Int

    @Query("DELETE FROM account_metadata")
    suspend fun clearAllMetadata()
}
