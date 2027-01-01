package com.subhashrelangi.arctrackr.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountBalanceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertObservationIgnore(observation: AccountBalanceObservation): Long

    /**
     * Atomic write-boundary conditional insert for historical balance recovery
     * (Phase 1.10.2 Batch 3.1 / BR-002).
     *
     * Verifies inside SQLite at commit time (without holding a write lock during regex parsing):
     * - Expense still exists, is not pending, is not Unknown direction, and still belongs to [accountId].
     * - Expense rawText still equals [expectedRawText] (null-safe `IS`).
     * - Destination account still exists with matching [expectedInstrumentType].
     * - Destination account is NOT explicitly rejected.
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
              AND e.type != 'Unknown'
              AND e.accountId = :accountId
              AND e.rawText IS :expectedRawText
        )
          AND EXISTS (
            SELECT 1 FROM known_financial_accounts a
            WHERE a.id = :accountId
              AND a.instrumentType = :expectedInstrumentType
        )
          AND NOT EXISTS (
            SELECT 1 FROM rejected_financial_accounts r
            WHERE r.id = :accountId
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
        expectedInstrumentType: String
    ): Long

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
