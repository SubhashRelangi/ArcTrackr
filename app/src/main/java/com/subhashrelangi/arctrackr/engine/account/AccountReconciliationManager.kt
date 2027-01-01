package com.subhashrelangi.arctrackr.engine.account

import androidx.room.withTransaction
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.data.RejectedFinancialAccount
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint
import com.subhashrelangi.arctrackr.security.SecureLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow

data class MergeValidationResult(
    val isCompatible: Boolean,
    val reason: String? = null
)

/**
 * Manager facilitating user-facing account management, manual transaction reconciliation,
 * reassignment, unlinking, account lifecycle management (delete/merge), and bulk reconciliation (Milestones 6 & 7).
 */
class AccountReconciliationManager(
    private val expenseDao: ExpenseDao,
    private val knownAccountRepo: KnownFinancialAccountRepository,
    private val database: AppDatabase? = null,
    private val accountBalanceDao: AccountBalanceDao? = null
) {

    private fun balanceDao(): AccountBalanceDao? = accountBalanceDao ?: database?.accountBalanceDao()

    private suspend fun <T> runTransaction(block: suspend () -> T): T {
        val db = database
        return if (db != null) {
            db.withTransaction { block() }
        } else {
            block()
        }
    }

    /**
     * Executes [block] inside a Room transaction where ANY failure throws to trigger true SQLite
     * rollback, converting the thrown exception to [Result.failure] ONLY OUTSIDE the transaction
     * (Phase 1.10.2 Batch 3.2 / B32-002). Always propagates [CancellationException].
     */
    private suspend fun <T> runResultTransaction(block: suspend () -> T): Result<T> {
        return try {
            Result.success(runTransaction(block))
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun upsertRepo(account: KnownFinancialAccount): KnownFinancialAccount =
        if (database != null) knownAccountRepo.upsertInTransaction(account) else knownAccountRepo.upsert(account)

    private fun recordRejectionRepo(rejection: RejectedFinancialAccount): RejectedFinancialAccount =
        if (database != null) knownAccountRepo.recordRejectionInTransaction(rejection) else knownAccountRepo.recordRejection(rejection)

    private fun removeRejectionRepo(id: String): Boolean =
        if (database != null) knownAccountRepo.removeRejectionInTransaction(id) else knownAccountRepo.removeRejection(id)

    // --- Querying Accounts ---

    fun getAllKnownAccounts(): List<KnownFinancialAccount> {
        return knownAccountRepo.getAll()
    }

    fun getAllKnownAccountsFlow(): Flow<List<KnownFinancialAccount>> {
        return knownAccountRepo.getAllFlow()
    }

    fun getKnownAccountCount(): Int {
        return knownAccountRepo.getCount()
    }

    fun getAccountById(id: String): KnownFinancialAccount? {
        return knownAccountRepo.getById(id)
    }

    suspend fun registerAccount(account: KnownFinancialAccount): KnownFinancialAccount = withContext(Dispatchers.IO) {
        registerAccountBlocking(account)
    }

    fun registerAccountBlocking(account: KnownFinancialAccount): KnownFinancialAccount {
        val db = database
        return if (db != null) {
            db.runInTransaction<KnownFinancialAccount> {
                knownAccountRepo.upsertInTransaction(account)
            }
        } else {
            knownAccountRepo.upsert(account)
        }
    }

    /**
     * Checks whether [account] matches an existing persistent rejection record (exact or canonical alias).
     * Used by manual creation UI to prompt explicit restoration confirmation instead of bypassing rejection.
     */
    fun findMatchingRejection(account: KnownFinancialAccount): RejectedFinancialAccount? {
        return knownAccountRepo.findMatchingRejection(account)
    }

    // --- Account Linked Transactions ---

    suspend fun getLinkedTransactionCount(accountId: String): Int {
        return expenseDao.countByAccountId(accountId)
    }

    suspend fun getLinkedTransactions(accountId: String): List<Expense> {
        return expenseDao.getExpensesByAccountId(accountId)
    }

    fun getLinkedTransactionsFlow(accountId: String): Flow<List<Expense>> {
        return expenseDao.getExpensesByAccountIdFlow(accountId)
    }

    // --- Unresolved Transactions ---

    suspend fun getUnresolvedTransactions(): List<Expense> {
        return expenseDao.getExpensesWithoutAccount()
    }

    fun getUnresolvedTransactionsFlow(): Flow<List<Expense>> {
        return expenseDao.getExpensesWithoutAccountFlow()
    }

    suspend fun getUnresolvedWithSuffix(): List<Expense> {
        return expenseDao.getExpensesWithoutAccount().filter { !it.accountSuffix.isNullOrBlank() }
    }

    suspend fun getUnresolvedWithoutSuffix(): List<Expense> {
        return expenseDao.getExpensesWithoutAccount().filter { it.accountSuffix.isNullOrBlank() }
    }

    // --- Compatibility / Picker Candidate Resolution ---

    fun getCompatibleAccounts(expense: Expense): List<KnownFinancialAccount> {
        val allAccounts = knownAccountRepo.getAll()
        val suffix = expense.accountSuffix?.trim()

        if (suffix.isNullOrBlank()) {
            return allAccounts
        }

        val matching = allAccounts.filter { it.accountSuffix == suffix }
        val others = allAccounts.filter { it.accountSuffix != suffix }
        return matching + others
    }

    // --- Single Transaction Manual Assignment, Reassignment, and Unlink ---

    suspend fun assignAccount(expenseId: Int, accountId: String): Result<Expense> {
        var committedAccount: KnownFinancialAccount? = null
        val txResult = runResultTransaction {
            val expense = expenseDao.getExpenseById(expenseId)
                ?: throw IllegalArgumentException("Expense with id $expenseId not found")
            val account = knownAccountRepo.getById(accountId)
                ?: throw IllegalArgumentException("Account with id $accountId not found")

            val rowsUpdated = expenseDao.updateAccountId(expenseId, account.id)
            if (rowsUpdated <= 0) {
                throw IllegalStateException("Failed to update expense accountId in database")
            }

            val savedAccount = upsertRepo(
                account.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
            committedAccount = savedAccount
            expense.copy(accountId = savedAccount.id)
        }
        if (txResult.isSuccess) {
            val assigned = txResult.getOrThrow()
            // B33-004: Targeted post-commit recovery for this single expense; only dirty globally on failure/unavailable DAO.
            val targetAccount = committedAccount
            val balDao = balanceDao()
            if (targetAccount != null && balDao != null) {
                try {
                    val outcome = AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
                        dao = balDao,
                        account = targetAccount,
                        expense = assigned,
                        accountRepository = knownAccountRepo
                    )
                    if (outcome is com.subhashrelangi.arctrackr.engine.finance.BalanceRecoveryOutcome.RetryableFailure) {
                        SecureLogger.w(TAG, "Post-assign balance recovery deferred: ${outcome.reason}")
                        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    SecureLogger.w(TAG, "Post-assign balance recovery deferred: ${e.javaClass.simpleName}")
                    StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                }
            } else {
                StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
            }
        }
        return txResult
    }

    suspend fun reassignAccount(expenseId: Int, newAccountId: String): Result<Expense> {
        var committedAccount: KnownFinancialAccount? = null
        val txResult = runResultTransaction {
            val expense = expenseDao.getExpenseById(expenseId)
                ?: throw IllegalArgumentException("Expense with id $expenseId not found")
            val newAccount = knownAccountRepo.getById(newAccountId)
                ?: throw IllegalArgumentException("Account with id $newAccountId not found")

            // BR-004 / B32-002: Mandatory observation invalidation MUST succeed or the reassignment rolls back!
            balanceDao()?.let { balDao ->
                try {
                    balDao.deleteNonManualObservationsForTransaction(expenseId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    SecureLogger.w(TAG, "Reassign aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                    throw e
                }
            }

            val rowsUpdated = expenseDao.updateAccountId(expenseId, newAccount.id)
            if (rowsUpdated <= 0) {
                throw IllegalStateException("Failed to update expense accountId in database")
            }

            val savedAccount = upsertRepo(
                newAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
            committedAccount = savedAccount
            expense.copy(accountId = savedAccount.id)
        }
        if (txResult.isSuccess) {
            val reassigned = txResult.getOrThrow()
            // B33-004: Prior non-manual observations already deleted atomically inside tx.
            // Targeted recovery onto newAccount ONLY if underlying evidence independently matches newAccount.
            val targetAccount = committedAccount
            val balDao = balanceDao()
            if (targetAccount != null && balDao != null) {
                try {
                    val outcome = AccountBalanceObservationRecorder.recoverFromExpenseDetailed(
                        dao = balDao,
                        account = targetAccount,
                        expense = reassigned,
                        accountRepository = knownAccountRepo
                    )
                    if (outcome is com.subhashrelangi.arctrackr.engine.finance.BalanceRecoveryOutcome.RetryableFailure) {
                        SecureLogger.w(TAG, "Post-reassign balance recovery deferred: ${outcome.reason}")
                        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    SecureLogger.w(TAG, "Post-reassign balance recovery deferred: ${e.javaClass.simpleName}")
                    StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                }
            } else {
                StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
            }
        }
        return txResult
    }

    suspend fun unlinkAccount(expenseId: Int): Result<Expense> {
        val txResult = runResultTransaction {
            val expense = expenseDao.getExpenseById(expenseId)
                ?: throw IllegalArgumentException("Expense with id $expenseId not found")

            // BR-004 / B32-002: Mandatory observation invalidation MUST succeed or unlink rolls back!
            balanceDao()?.let { balDao ->
                try {
                    balDao.deleteNonManualObservationsForTransaction(expenseId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    SecureLogger.w(TAG, "Unlink aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                    throw e
                }
            }

            val rowsUpdated = expenseDao.updateAccountId(expenseId, null)
            if (rowsUpdated <= 0) {
                throw IllegalStateException("Failed to unlink expense accountId in database")
            }

            expense.copy(accountId = null)
        }
        if (txResult.isSuccess && balanceDao() == null) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    // --- Bulk Manual Transaction Reconciliation (Milestone 7) ---

    suspend fun bulkAssign(expenseIds: List<Int>, targetAccountId: String): Result<Int> {
        if (expenseIds.isEmpty()) return Result.success(0)
        var committedAccount: KnownFinancialAccount? = null
        val txResult = runResultTransaction {
            val targetAccount = knownAccountRepo.getById(targetAccountId)
                ?: throw IllegalArgumentException("Target account with id $targetAccountId not found")

            val count = expenseDao.bulkUpdateAccountId(expenseIds, targetAccount.id)

            val savedAccount = upsertRepo(
                targetAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
            committedAccount = savedAccount
            count
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
            val targetAccount = committedAccount
            if (targetAccount != null) {
                balanceDao()?.let { balDao ->
                    try {
                        for (id in expenseIds) {
                            val exp = expenseDao.getExpenseById(id) ?: continue
                            AccountBalanceObservationRecorder.recoverFromExpense(
                                dao = balDao,
                                account = targetAccount,
                                expense = exp.copy(accountId = targetAccount.id),
                                accountRepository = knownAccountRepo
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        SecureLogger.w(TAG, "Post-bulk-assign balance recovery deferred: ${e.javaClass.simpleName}")
                        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                    }
                }
            }
        }
        return txResult
    }

    suspend fun bulkReassign(expenseIds: List<Int>, newAccountId: String): Result<Int> {
        if (expenseIds.isEmpty()) return Result.success(0)
        var committedAccount: KnownFinancialAccount? = null
        val txResult = runResultTransaction {
            val newAccount = knownAccountRepo.getById(newAccountId)
                ?: throw IllegalArgumentException("Target account with id $newAccountId not found")

            // BR-004 / B32-002: Mandatory observation invalidation MUST succeed or bulk reassignment rolls back!
            balanceDao()?.let { balDao ->
                try {
                    balDao.deleteNonManualObservationsForTransactions(expenseIds)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    SecureLogger.w(TAG, "Bulk reassign aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                    throw e
                }
            }

            val count = expenseDao.bulkUpdateAccountId(expenseIds.distinct(), newAccount.id)
            if (count != expenseIds.distinct().size) {
                throw IllegalStateException("Bulk reassign row count mismatch: expected ${expenseIds.distinct().size}, updated $count")
            }

            val savedAccount = upsertRepo(
                newAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
            committedAccount = savedAccount
            count
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
            val targetAccount = committedAccount
            if (targetAccount != null) {
                balanceDao()?.let { balDao ->
                    try {
                        for (id in expenseIds) {
                            val exp = expenseDao.getExpenseById(id) ?: continue
                            AccountBalanceObservationRecorder.recoverFromExpense(
                                dao = balDao,
                                account = targetAccount,
                                expense = exp.copy(accountId = targetAccount.id),
                                accountRepository = knownAccountRepo
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        SecureLogger.w(TAG, "Post-bulk-reassign balance recovery deferred: ${e.javaClass.simpleName}")
                        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                    }
                }
            }
        }
        return txResult
    }

    suspend fun bulkUnlink(expenseIds: List<Int>): Result<Int> {
        if (expenseIds.isEmpty()) return Result.success(0)
        val txResult = runResultTransaction {
            // BR-004 / B32-002: Mandatory observation invalidation MUST succeed or bulk unlink rolls back!
            balanceDao()?.let { balDao ->
                try {
                    balDao.deleteNonManualObservationsForTransactions(expenseIds)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    SecureLogger.w(TAG, "Bulk unlink aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                    throw e
                }
            }
            expenseDao.bulkUpdateAccountId(expenseIds, null)
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    // --- Safe Account Lifecycle Management: Delete & Merge (Milestone 7) ---

    /**
     * Safely deletes an account from the registry.
     *
     * Invariants:
     * - Disallows dangling references: Sets [Expense.accountId] to null on all referencing expenses first.
     * - Preserves [Expense.accountSuffix], amount, merchant, timestamp, type, notes, and relationship fields.
     * - Atomic execution inside transaction: expenses cleared -> account deleted.
     */
    suspend fun deleteAccount(accountId: String): Result<Int> {
        val txResult = runResultTransaction {
            knownAccountRepo.getById(accountId)
                ?: throw IllegalArgumentException("Account with id $accountId not found")

            // 1. Clear accountId on referencing expenses
            val unlinkedCount = expenseDao.clearAccountIdForAccount(accountId)

            // 2. Delete account from registry
            val deleted = knownAccountRepo.deleteById(accountId)
            if (!deleted) {
                throw IllegalStateException("Failed to delete account $accountId from repository")
            }

            unlinkedCount
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    // --- Persistent Account Rejection & Explicit Restoration (Room v14 / AID-006) ---

    fun getAllRejectedAccounts(): List<RejectedFinancialAccount> {
        return knownAccountRepo.getAllRejected()
    }

    fun getAllRejectedAccountsFlow(): Flow<List<RejectedFinancialAccount>> {
        return knownAccountRepo.getAllRejectedFlow()
    }

    /**
     * Explicitly rejects a financial account:
     * "I do not own this financial account. Do not automatically register or link this identity again."
     *
     * Atomically inside a Room transaction:
     * 1. Validates identity specificity (refuses broad suffix-only rejection of unknown institutions).
     * 2. Unlinks all referencing expenses while preserving transaction records, suffixes, and evidence.
     * 3. Records canonical [RejectedFinancialAccount] tombstone (idempotent).
     * 4. Deletes the account from `known_financial_accounts` (cascading observations/metadata per v13 FK).
     *
     * If any step fails, the entire transaction rolls back cleanly.
     */
    suspend fun rejectAccount(
        accountId: String,
        reason: String = RejectedFinancialAccount.REASON_USER_REJECTED
    ): Result<Int> {
        val txResult = runResultTransaction {
            val account = knownAccountRepo.getById(accountId)
                ?: throw IllegalArgumentException("Account with id $accountId not found")

            val rejection = RejectedFinancialAccount.fromAccount(account, reason = reason)

            // 1. Unlink referencing expenses (preserves all transactions, suffixes, notes, evidence)
            val unlinkedCount = expenseDao.clearAccountIdForAccount(accountId)

            // 2. Record persistent rejection tombstone (idempotent)
            recordRejectionRepo(rejection)

            // 3. Remove active account record
            val deleted = knownAccountRepo.deleteById(accountId)
            if (!deleted) {
                throw IllegalStateException("Failed to delete rejected account $accountId from repository")
            }

            unlinkedCount
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    /**
     * Records an explicit rejection for an identity even when not currently registered in the active table.
     */
    suspend fun rejectAccountIdentity(
        institutionId: String?,
        instrumentType: InstrumentType,
        accountSuffix: String,
        displayLabel: String? = null,
        reason: String = RejectedFinancialAccount.REASON_USER_REJECTED
    ): Result<RejectedFinancialAccount> {
        val txResult = runResultTransaction {
            val rejection = RejectedFinancialAccount.create(
                institutionId = institutionId,
                instrumentType = instrumentType,
                accountSuffix = accountSuffix,
                reason = reason,
                displayLabel = displayLabel
            )

            val existingActive = knownAccountRepo.getById(rejection.id)
            if (existingActive != null) {
                expenseDao.clearAccountIdForAccount(existingActive.id)
                if (!knownAccountRepo.deleteById(existingActive.id)) {
                    throw IllegalStateException("Failed to remove active account ${existingActive.id} while recording rejection")
                }
            }
            recordRejectionRepo(rejection)
            rejection
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    /**
     * Explicitly restores a previously rejected financial account identity as [AccountSource.USER_CONFIRMED].
     *
     * Atomically inside a Room transaction (B32-002):
     * 1. Verifies the exact rejection record exists.
     * 2. Pre-checks for competing canonical equivalents BEFORE deleting the rejection record.
     * 3. Removes ONLY that exact rejection record (preserving all others).
     * 4. Creates/restores the canonical [KnownFinancialAccount] with HIGH / USER_CONFIRMED.
     * 5. Any failure THROWS out of `withTransaction`, forcing complete SQLite rollback so the
     *    rejection record is NEVER lost on failed restoration.
     * 6. Never automatically reassigns historical expenses.
     */
    suspend fun restoreRejectedAccount(
        rejectionId: String,
        customInstitutionName: String? = null
    ): Result<KnownFinancialAccount> {
        val txResult = runResultTransaction {
            val rejection = knownAccountRepo.getRejectedById(rejectionId)
                ?: throw IllegalArgumentException("Rejected account $rejectionId not found")

            val resolvedName = customInstitutionName?.trim()?.takeUnless { it.isBlank() }
                ?: rejection.displayLabel?.takeUnless { it.isBlank() }
                ?: CanonicalInstitutionRegistry.getById(rejection.institutionId)?.canonicalName
                ?: WalletProviderRegistry.getProviderById(rejection.institutionId ?: "")?.canonicalName
                ?: rejection.institutionId?.replaceFirstChar { it.uppercase() }
                ?: "Account"

            val restored = KnownFinancialAccount.create(
                institutionId = rejection.institutionId,
                institutionName = resolvedName,
                accountSuffix = rejection.accountSuffix,
                instrumentType = rejection.instrumentType,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.USER_CONFIRMED
            )

            // Pre-check competing canonical equivalents BEFORE deleting rejection so even
            // non-transactional callers never leave the rejection removed on conflict.
            if (knownAccountRepo.getById(restored.id) == null) {
                val equivalents = if (database != null) {
                    knownAccountRepo.findCanonicalEquivalentsLocked(
                        institutionId = restored.institutionId,
                        instrumentType = restored.instrumentType,
                        accountSuffix = restored.accountSuffix
                    )
                } else {
                    knownAccountRepo.findCanonicalEquivalents(
                        institutionId = restored.institutionId,
                        instrumentType = restored.instrumentType,
                        accountSuffix = restored.accountSuffix
                    )
                }
                if (equivalents.size > 1) {
                    throw com.subhashrelangi.arctrackr.data.AccountIdentityConflictException(
                        "Multiple conflicting account records share this canonical identity"
                    )
                }
            }

            val removed = removeRejectionRepo(rejection.id)
            if (!removed) {
                throw IllegalStateException("Failed to remove rejection for $rejectionId")
            }

            // Let ANY exception (incl. AccountIdentityConflictException) propagate OUT of withTransaction!
            upsertRepo(restored)
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    /**
     * Clears a rejection record without immediately recreating an active account record.
     */
    suspend fun unrejectOnly(rejectionId: String): Result<Boolean> {
        val txResult = runResultTransaction {
            removeRejectionRepo(rejectionId)
        }
        if (txResult.isSuccess && txResult.getOrNull() == true) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    /**
     * Validates whether source account can be merged into target account.
     *
     * Preconditions (Parts 6 & 11):
     * - source.id != target.id
     * - source.instrumentType == target.instrumentType (or UNKNOWN) -> BANK_ACCOUNT != CARD
     * - source.accountSuffix == target.accountSuffix
     * - Conflicting known institution identities are blocked.
     */
    fun validateMergeCompatibility(source: KnownFinancialAccount, target: KnownFinancialAccount): MergeValidationResult {
        if (source.id == target.id) {
            return MergeValidationResult(false, "Cannot merge an account into itself.")
        }
        if (source.instrumentType != target.instrumentType &&
            source.instrumentType != InstrumentType.UNKNOWN &&
            target.instrumentType != InstrumentType.UNKNOWN
        ) {
            return MergeValidationResult(
                false,
                "Cannot merge different instrument types (${source.instrumentType} vs ${target.instrumentType})."
            )
        }
        if (source.accountSuffix != target.accountSuffix) {
            return MergeValidationResult(
                false,
                "Cannot merge accounts with different account suffixes (••••${source.accountSuffix} vs ••••${target.accountSuffix})."
            )
        }
        val sourceInst = source.institutionId?.trim()?.lowercase()
        val targetInst = target.institutionId?.trim()?.lowercase()
        if (!sourceInst.isNullOrBlank() && !targetInst.isNullOrBlank() &&
            sourceInst != targetInst &&
            sourceInst != "unknown" && targetInst != "unknown"
        ) {
            return MergeValidationResult(
                false,
                "These accounts have conflicting institution identities (${source.institutionName ?: sourceInst} vs ${target.institutionName ?: targetInst}). They should remain separate unless verified."
            )
        }
        return MergeValidationResult(true, null)
    }

    /**
     * Retrieves valid merge candidate targets for a given source account.
     */
    fun getMergeCandidates(sourceAccount: KnownFinancialAccount): List<KnownFinancialAccount> {
        val allAccounts = knownAccountRepo.getAll()
        return allAccounts.filter { candidate ->
            validateMergeCompatibility(sourceAccount, candidate).isCompatible
        }
    }

    /**
     * Merges a source account into a target account upon explicit user decision.
     *
     * Invariants (Parts 9 & 10):
     * - Validates merge compatibility.
     * - Reassigns all [Expense.accountId] from sourceAccountId to targetAccountId.
     * - Deletes source account.
     * - Preserves target account canonical identity; upgrades target source to [AccountSource.USER_CONFIRMED].
     * - Never deletes expenses or alters amount, merchant, timestamp, suffix, or relationships.
     * - Fully transactional: reassign -> delete source account.
     */
    suspend fun mergeAccounts(sourceAccountId: String, targetAccountId: String): Result<Int> {
        val txResult = runResultTransaction {
            if (sourceAccountId == targetAccountId) {
                throw IllegalArgumentException("Cannot merge an account into itself")
            }
            val sourceAccount = knownAccountRepo.getById(sourceAccountId)
                ?: throw IllegalArgumentException("Source account not found")
            val targetAccount = knownAccountRepo.getById(targetAccountId)
                ?: throw IllegalArgumentException("Target account not found")

            val validation = validateMergeCompatibility(sourceAccount, targetAccount)
            if (!validation.isCompatible) {
                throw IllegalStateException(validation.reason ?: "Incompatible accounts")
            }

            // 1. Reassign all expenses from source to target
            val reassignedCount = expenseDao.reassignAccountId(sourceAccountId, targetAccountId)

            // 2. Remove source account from repository (cascades source-linked observations)
            val deleted = knownAccountRepo.deleteById(sourceAccountId)
            if (!deleted) {
                throw IllegalStateException("Failed to delete source account $sourceAccountId during merge")
            }

            // 3. Upgrade target account to USER_CONFIRMED (must succeed or merge rolls back)
            upsertRepo(
                targetAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )

            reassignedCount
        }
        if (txResult.isSuccess) {
            StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        }
        return txResult
    }

    companion object {
        private const val TAG = "AccountReconciliationManager"
        fun formatMaskedSuffix(suffix: String): String = "••••$suffix"

        fun formatAccountType(instrumentType: InstrumentType, suffix: String): String {
            return when (instrumentType) {
                InstrumentType.BANK_ACCOUNT -> "Bank account ••••$suffix"
                InstrumentType.CARD -> "Card ••••$suffix"
                InstrumentType.WALLET -> if (suffix.isNotBlank()) "Wallet ••••$suffix" else "Digital Wallet"
                InstrumentType.CASH -> "Liquid Cash"
                InstrumentType.UNKNOWN -> if (suffix.isNotBlank()) "Account ••••$suffix" else "Account"
            }
        }

        fun formatAccountSource(source: AccountSource): String {
            return when (source) {
                AccountSource.HISTORICAL_SMS -> "Detected from SMS"
                AccountSource.LIVE_NOTIFICATION -> "Detected from notification"
                AccountSource.USER_CONFIRMED -> "Confirmed by you"
                AccountSource.OTHER -> "Other"
            }
        }
    }
}
