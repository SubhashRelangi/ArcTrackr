package com.subhashrelangi.arctrackr.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for [RejectedFinancialAccount] (Room v14 / Phase 1.10.2 Batch 2).
 */
@Dao
interface RejectedFinancialAccountDao {

    @Query("SELECT * FROM rejected_financial_accounts WHERE id = :id LIMIT 1")
    fun getById(id: String): RejectedFinancialAccount?

    @Query("SELECT * FROM rejected_financial_accounts WHERE id IN (:ids)")
    fun getByIds(ids: List<String>): List<RejectedFinancialAccount>

    @Query("SELECT EXISTS(SELECT 1 FROM rejected_financial_accounts WHERE id = :id)")
    fun isRejected(id: String): Boolean

    @Query("SELECT id FROM rejected_financial_accounts")
    fun getAllIds(): List<String>

    @Query("SELECT * FROM rejected_financial_accounts ORDER BY rejectedAtMillis DESC")
    fun getAll(): List<RejectedFinancialAccount>

    @Query("SELECT * FROM rejected_financial_accounts ORDER BY rejectedAtMillis DESC")
    fun getAllFlow(): Flow<List<RejectedFinancialAccount>>

    @Query("SELECT COUNT(*) FROM rejected_financial_accounts")
    fun getCount(): Int

    @Query("SELECT * FROM rejected_financial_accounts WHERE accountSuffix = :accountSuffix ORDER BY rejectedAtMillis DESC")
    fun findBySuffix(accountSuffix: String): List<RejectedFinancialAccount>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIgnore(rejection: RejectedFinancialAccount): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(rejection: RejectedFinancialAccount): Long

    @Query("DELETE FROM rejected_financial_accounts WHERE id = :id")
    fun deleteById(id: String): Int

    @Query("DELETE FROM rejected_financial_accounts")
    fun deleteAll(): Int
}
