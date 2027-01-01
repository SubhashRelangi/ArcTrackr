package com.subhashrelangi.arctrackr.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Thrown internally inside [AccountBalanceDao.replaceNonManualObservationIfEligible] when the
 * replacement insert returns `<= 0L`, forcing Room's `@Transaction` to roll back the preceding
 * delete so the previous observation is never destroyed on a failed replacement (B33-002).
 */
class ObservationReplaceAbortedException(
    message: String = "Observation replacement aborted; previous observation preserved"
) : RuntimeException(message)

@Dao
interface AccountBalanceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertObservationIgnore(observation: AccountBalanceObservation): Long

    /**
     * Atomic write-boundary conditional insert for historical balance recovery
     * (Phase 1.10.2 Batch 3.1 / BR-002, Batch 3.2 / B32-005, Batch 3.3 / B33-002).
     *
     * Verifies inside SQLite at commit time (without holding a write lock during regex parsing):
     * - Expense still exists, is not pending, is not Unknown direction, matches [expectedType],
     *   [expectedDateMillis], [expectedNotificationKey], [expectedExpenseAccountSuffix],
     *   [expectedTimestampPrecision], [expectedSource], [expectedRawText], and still belongs to [accountId].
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
              AND e.accountSuffix IS :expectedExpenseAccountSuffix
              AND e.dateMillis = :expectedDateMillis
              AND e.timestampPrecision IS :expectedTimestampPrecision
              AND e.source IS :expectedSource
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
        expectedCanonicalInstitutionId: String?,
        expectedExpenseAccountSuffix: String? = null,
        expectedTimestampPrecision: String? = timestampPrecision,
        expectedSource: String? = source
    ): Long

    @Query("""
        SELECT EXISTS(
            SELECT 1 FROM expenses e
            WHERE e.id = :transactionId
              AND e.isPending = 0
              AND e.type = :expectedType
              AND e.type != 'Unknown'
              AND e.accountId = :accountId
              AND e.accountSuffix IS :expectedExpenseAccountSuffix
              AND e.dateMillis = :expectedDateMillis
              AND e.timestampPrecision IS :expectedTimestampPrecision
              AND e.source IS :expectedSource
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
        expectedCanonicalInstitutionId: String?,
        expectedExpenseAccountSuffix: String?,
        expectedTimestampPrecision: String?,
        expectedSource: String?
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
                AND e.accountSuffix IS :expectedExpenseAccountSuffix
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
        expectedNotificationKey: String?,
        expectedExpenseAccountSuffix: String?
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
                AND e.accountSuffix IS :expectedExpenseAccountSuffix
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
        expectedNotificationKey: String?,
        expectedExpenseAccountSuffix: String?
    ): Int

    /**
     * Cleans up orphaned/ineligible non-manual transaction-derived observations whose source expense
     * became deleted, pending, Unknown-direction, unlinked, reassigned, evidence-cleared (`rawText`
     * null/empty), key-changed, or whose account is rejected (Phase 1.10.2 Batch 3.3 / B33-005).
     *
     * Strictly preserves:
     * - `MANUAL_OPENING` and `MANUAL_CORRECTION` reconciliations.
     * - Independent account-level observations (`transactionId IS NULL`).
     */
    @Query("""
        DELETE FROM account_balance_observations
        WHERE transactionId IS NOT NULL
          AND balanceType NOT IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
          AND (
              NOT EXISTS (
                  SELECT 1 FROM expenses e
                  WHERE e.id = account_balance_observations.transactionId
                    AND e.isPending = 0
                    AND e.type != 'Unknown'
                    AND e.accountId = account_balance_observations.accountId
                    AND e.rawText IS NOT NULL
                    AND TRIM(e.rawText, ' ' || char(9) || char(10) || char(13)) != ''
                    AND (
                        account_balance_observations.sourceKey IS NULL
                        OR account_balance_observations.sourceKey = CASE
                            WHEN e.notificationKey IS NOT NULL AND e.notificationKey != ''
                            THEN e.notificationKey
                            ELSE 'exp_' || e.id
                        END
                    )
              )
              OR EXISTS (
                  SELECT 1 FROM rejected_financial_accounts r
                  WHERE r.id = account_balance_observations.accountId
              )
          )
    """)
    suspend fun deleteOrphanedNonManualObservations(): Int

    /**
     * Atomically replaces a stale non-manual transaction-derived observation ONLY if the expense
     * and account still match the exact snapshot verified during extraction (B32-001, B32-005, B33-002).
     * Never deletes or overwrites `MANUAL_OPENING` or `MANUAL_CORRECTION`.
     * Throws [ObservationReplaceAbortedException] if the subsequent insert writes 0 rows so Room rolls
     * back the delete and preserves the previous observation intact.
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
        expectedCanonicalInstitutionId: String?,
        expectedExpenseAccountSuffix: String?,
        expectedTimestampPrecision: String?,
        expectedSource: String?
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
            expectedCanonicalInstitutionId = expectedCanonicalInstitutionId,
            expectedExpenseAccountSuffix = expectedExpenseAccountSuffix,
            expectedTimestampPrecision = expectedTimestampPrecision,
            expectedSource = expectedSource
        )
        if (!eligible) return 0L
        deleteNonManualObservationByKey(transactionId, accountId, sourceKey, balanceType)
        val insertedRowId = insertObservationIfEligible(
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
            expectedCanonicalInstitutionId = expectedCanonicalInstitutionId,
            expectedExpenseAccountSuffix = expectedExpenseAccountSuffix,
            expectedTimestampPrecision = expectedTimestampPrecision,
            expectedSource = expectedSource
        )
        if (insertedRowId <= 0L) {
            // Force Room @Transaction rollback so the preceding delete never destroys the prior observation!
            throw ObservationReplaceAbortedException()
        }
        return insertedRowId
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

    /**
     * Atomically migrates ONLY explicit manual balance observations (`MANUAL_OPENING`,
     * `MANUAL_CORRECTION`) from [fromAccountId] to [toAccountId] while preserving every primary key
     * `id`, exact `amountMinor`, timestamps, notes, and reconciliation states (F103-003).
     */
    @Query("""
        UPDATE account_balance_observations
        SET accountId = :toAccountId
        WHERE accountId = :fromAccountId
          AND balanceType IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
    """)
    suspend fun reassignManualObservations(fromAccountId: String, toAccountId: String): Int

    @Query("""
        SELECT COUNT(*) FROM account_balance_observations
        WHERE accountId = :accountId
          AND balanceType IN ('MANUAL_OPENING', 'MANUAL_CORRECTION')
    """)
    suspend fun countManualObservationsForAccount(accountId: String): Int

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
