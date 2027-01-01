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
