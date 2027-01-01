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

    suspend fun assignAccount(expenseId: Int, accountId: String): Result<Expense> = runTransaction {
        val expense = expenseDao.getExpenseById(expenseId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Expense with id $expenseId not found"))
        val account = knownAccountRepo.getById(accountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Account with id $accountId not found"))

        val rowsUpdated = expenseDao.updateAccountId(expenseId, account.id)
        if (rowsUpdated <= 0) {
            return@runTransaction Result.failure(IllegalStateException("Failed to update expense accountId in database"))
        }

        try {
            upsertRepo(
                account.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SecureLogger.w(TAG, "Account confirmation upgrade skipped: ${e.javaClass.simpleName}")
        }

        val assigned = expense.copy(accountId = account.id)
        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        // AID-008 / BR-004: Recover eligible missing balance observations; log sanitized warning and keep retryable on transient failure.
        balanceDao()?.let { balDao ->
            try {
                AccountBalanceObservationRecorder.recoverFromExpense(
                    dao = balDao,
                    account = account,
                    expense = assigned,
                    accountRepository = knownAccountRepo
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SecureLogger.w(TAG, "Post-assign balance recovery deferred: ${e.javaClass.simpleName}")
                StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
            }
        }

        Result.success(assigned)
    }

    suspend fun reassignAccount(expenseId: Int, newAccountId: String): Result<Expense> = runTransaction {
        val expense = expenseDao.getExpenseById(expenseId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Expense with id $expenseId not found"))
        val newAccount = knownAccountRepo.getById(newAccountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Account with id $newAccountId not found"))

        // BR-004: Mandatory observation invalidation MUST succeed or the reassignment rolls back!
        balanceDao()?.let { balDao ->
            try {
                balDao.deleteNonManualObservationsForTransaction(expenseId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SecureLogger.w(TAG, "Reassign aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                return@runTransaction Result.failure(e)
            }
        }

        val rowsUpdated = expenseDao.updateAccountId(expenseId, newAccount.id)
        if (rowsUpdated <= 0) {
            return@runTransaction Result.failure(IllegalStateException("Failed to update expense accountId in database"))
        }

        try {
            upsertRepo(
                newAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SecureLogger.w(TAG, "Account confirmation upgrade skipped: ${e.javaClass.simpleName}")
        }

        val reassigned = expense.copy(accountId = newAccount.id)
        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        // Optional recovery onto newAccount ONLY if underlying evidence independently matches newAccount.
        balanceDao()?.let { balDao ->
            try {
                AccountBalanceObservationRecorder.recoverFromExpense(
                    dao = balDao,
                    account = newAccount,
                    expense = reassigned,
                    accountRepository = knownAccountRepo
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SecureLogger.w(TAG, "Post-reassign balance recovery deferred: ${e.javaClass.simpleName}")
                StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
            }
        }

        Result.success(reassigned)
    }

    suspend fun unlinkAccount(expenseId: Int): Result<Expense> = runTransaction {
        val expense = expenseDao.getExpenseById(expenseId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Expense with id $expenseId not found"))

        // BR-004: Mandatory observation invalidation MUST succeed or unlink rolls back!
        balanceDao()?.let { balDao ->
            try {
                balDao.deleteNonManualObservationsForTransaction(expenseId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SecureLogger.w(TAG, "Unlink aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                return@runTransaction Result.failure(e)
            }
        }

        val rowsUpdated = expenseDao.updateAccountId(expenseId, null)
        if (rowsUpdated <= 0) {
            return@runTransaction Result.failure(IllegalStateException("Failed to unlink expense accountId in database"))
        }

        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        Result.success(expense.copy(accountId = null))
    }

    // --- Bulk Manual Transaction Reconciliation (Milestone 7) ---

    suspend fun bulkAssign(expenseIds: List<Int>, targetAccountId: String): Result<Int> = runTransaction {
        if (expenseIds.isEmpty()) return@runTransaction Result.success(0)
        val targetAccount = knownAccountRepo.getById(targetAccountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Target account with id $targetAccountId not found"))

        val count = expenseDao.bulkUpdateAccountId(expenseIds, targetAccountId)

        try {
            upsertRepo(
                targetAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SecureLogger.w(TAG, "Bulk assign account upgrade skipped: ${e.javaClass.simpleName}")
        }

        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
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

        Result.success(count)
    }

    suspend fun bulkReassign(expenseIds: List<Int>, newAccountId: String): Result<Int> = runTransaction {
        if (expenseIds.isEmpty()) return@runTransaction Result.success(0)
        val newAccount = knownAccountRepo.getById(newAccountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Target account with id $newAccountId not found"))

        // BR-004: Mandatory observation invalidation MUST succeed or bulk reassignment rolls back!
        balanceDao()?.let { balDao ->
            try {
                balDao.deleteNonManualObservationsForTransactions(expenseIds)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SecureLogger.w(TAG, "Bulk reassign aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                return@runTransaction Result.failure(e)
            }
        }

        val count = expenseDao.bulkUpdateAccountId(expenseIds, newAccountId)

        try {
            upsertRepo(
                newAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SecureLogger.w(TAG, "Bulk reassign account upgrade skipped: ${e.javaClass.simpleName}")
        }

        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        balanceDao()?.let { balDao ->
            try {
                for (id in expenseIds) {
                    val exp = expenseDao.getExpenseById(id) ?: continue
                    AccountBalanceObservationRecorder.recoverFromExpense(
                        dao = balDao,
                        account = newAccount,
                        expense = exp.copy(accountId = newAccount.id),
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

        Result.success(count)
    }

    suspend fun bulkUnlink(expenseIds: List<Int>): Result<Int> = runTransaction {
        if (expenseIds.isEmpty()) return@runTransaction Result.success(0)
        // BR-004: Mandatory observation invalidation MUST succeed or bulk unlink rolls back!
        balanceDao()?.let { balDao ->
            try {
                balDao.deleteNonManualObservationsForTransactions(expenseIds)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                SecureLogger.w(TAG, "Bulk unlink aborted: failed to invalidate prior observations (${e.javaClass.simpleName})")
                return@runTransaction Result.failure(e)
            }
        }
        val count = expenseDao.bulkUpdateAccountId(expenseIds, null)
        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        Result.success(count)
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
    suspend fun deleteAccount(accountId: String): Result<Int> = runTransaction {
        val account = knownAccountRepo.getById(accountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Account with id $accountId not found"))

        // 1. Clear accountId on referencing expenses
        val unlinkedCount = expenseDao.clearAccountIdForAccount(accountId)

        // 2. Delete account from registry
        val deleted = knownAccountRepo.deleteById(accountId)
        if (!deleted) {
            throw IllegalStateException("Failed to delete account $accountId from repository")
        }

        Result.success(unlinkedCount)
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
    ): Result<Int> = runTransaction {
        val account = knownAccountRepo.getById(accountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Account with id $accountId not found"))

        val rejection = try {
            RejectedFinancialAccount.fromAccount(account, reason = reason)
        } catch (e: IllegalArgumentException) {
            return@runTransaction Result.failure(e)
        }

        // 1. Unlink referencing expenses (preserves all transactions, suffixes, notes, evidence)
        val unlinkedCount = expenseDao.clearAccountIdForAccount(accountId)

        // 2. Record persistent rejection tombstone (idempotent)
        recordRejectionRepo(rejection)

        // 3. Remove active account record
        val deleted = knownAccountRepo.deleteById(accountId)
        if (!deleted) {
            throw IllegalStateException("Failed to delete rejected account $accountId from repository")
        }

        Result.success(unlinkedCount)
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
    ): Result<RejectedFinancialAccount> = runTransaction {
        val rejection = try {
            RejectedFinancialAccount.create(
                institutionId = institutionId,
                instrumentType = instrumentType,
                accountSuffix = accountSuffix,
                reason = reason,
                displayLabel = displayLabel
            )
        } catch (e: IllegalArgumentException) {
            return@runTransaction Result.failure(e)
        }

        val existingActive = knownAccountRepo.getById(rejection.id)
        if (existingActive != null) {
            expenseDao.clearAccountIdForAccount(existingActive.id)
            knownAccountRepo.deleteById(existingActive.id)
        }
        recordRejectionRepo(rejection)
        Result.success(rejection)
    }

    /**
     * Explicitly restores a previously rejected financial account identity as [AccountSource.USER_CONFIRMED].
     *
     * Atomically inside a Room transaction:
     * 1. Verifies the exact rejection record exists.
     * 2. Removes ONLY that exact rejection record (preserving all others).
     * 3. Creates/restores the canonical [KnownFinancialAccount] with HIGH / USER_CONFIRMED.
     * 4. Never automatically reassigns historical expenses.
     */
    suspend fun restoreRejectedAccount(
        rejectionId: String,
        customInstitutionName: String? = null
    ): Result<KnownFinancialAccount> = runTransaction {
        val rejection = knownAccountRepo.getRejectedById(rejectionId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Rejected account $rejectionId not found"))

        val removed = removeRejectionRepo(rejection.id)
        if (!removed) {
            return@runTransaction Result.failure(IllegalStateException("Failed to remove rejection for $rejectionId"))
        }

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
        val saved = try {
            upsertRepo(restored)
        } catch (e: com.subhashrelangi.arctrackr.data.AccountIdentityConflictException) {
            return@runTransaction Result.failure(e)
        }
        Result.success(saved)
    }

    /**
     * Clears a rejection record without immediately recreating an active account record.
     */
    suspend fun unrejectOnly(rejectionId: String): Result<Boolean> = runTransaction {
        Result.success(removeRejectionRepo(rejectionId))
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
    suspend fun mergeAccounts(sourceAccountId: String, targetAccountId: String): Result<Int> = runTransaction {
        if (sourceAccountId == targetAccountId) {
            return@runTransaction Result.failure(IllegalArgumentException("Cannot merge an account into itself"))
        }
        val sourceAccount = knownAccountRepo.getById(sourceAccountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Source account not found"))
        val targetAccount = knownAccountRepo.getById(targetAccountId)
            ?: return@runTransaction Result.failure(IllegalArgumentException("Target account not found"))

        val validation = validateMergeCompatibility(sourceAccount, targetAccount)
        if (!validation.isCompatible) {
            return@runTransaction Result.failure(IllegalStateException(validation.reason ?: "Incompatible accounts"))
        }

        // 1. Reassign all expenses from source to target
        val reassignedCount = expenseDao.reassignAccountId(sourceAccountId, targetAccountId)

        // 2. Remove source account from repository
        val deleted = knownAccountRepo.deleteById(sourceAccountId)
        if (!deleted) {
            throw IllegalStateException("Failed to delete source account $sourceAccountId during merge")
        }

        // 3. Upgrade target account to USER_CONFIRMED
        try {
            upsertRepo(
                targetAccount.copy(
                    source = AccountSource.USER_CONFIRMED,
                    confidence = IdentityConfidence.HIGH,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            SecureLogger.w(TAG, "Merge target upgrade skipped: ${e.javaClass.simpleName}")
        }

        StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
        Result.success(reassignedCount)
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
