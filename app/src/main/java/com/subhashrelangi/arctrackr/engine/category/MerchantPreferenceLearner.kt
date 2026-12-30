package com.subhashrelangi.arctrackr.engine.category

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionCategoryDao
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.UserCategoryRule
import com.subhashrelangi.arctrackr.data.UserCategoryRuleDao
import com.subhashrelangi.arctrackr.data.UserRuleMatchType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Deterministic, user-approved merchant preference learning manager (Phase 1, Stages 8 & 12).
 *
 * Reuses existing [UserCategoryRule], [CategoryRuleManager], [MerchantIdentity], and
 * [CategoryKnowledgeCache] — zero parallel classification engine and zero new Room tables.
 *
 * Invariants:
 * - Never learns permanently without explicit user approval ("Always remember").
 * - Never rewrites historical transactions (applies only to future eligible transactions).
 * - Never overrides protected accounting semantics (income, transfer, card repayment, cash withdrawal).
 * - Undo restores prior preference state safely without clobbering newer edits.
 * - Clearing learned preferences preserves manually created rules and unrelated aliases.
 */
class MerchantPreferenceLearner(
    private val ruleDao: UserCategoryRuleDao,
    private val categoryDao: TransactionCategoryDao,
    private val ruleManager: CategoryRuleManager = CategoryRuleManager(ruleDao, categoryDao)
) {
    private val mutex = Mutex()

    data class UndoSnapshot(
        val ruleId: String,
        val merchantLabel: String,
        val previousRule: UserCategoryRule?,
        val appliedUpdatedAt: Long,
        val appliedCategoryId: String
    )

    sealed class RememberResult {
        data class Saved(
            val rule: UserCategoryRule,
            val undoSnapshot: UndoSnapshot,
            val replacedExisting: Boolean
        ) : RememberResult()

        data class Rejected(val reason: String) : RememberResult()
    }

    sealed class UndoResult {
        data class Restored(val ruleId: String, val restoredPrevious: Boolean) : UndoResult()
        data class SkippedNewerEdit(val reason: String) : UndoResult()
        data class Failed(val reason: String) : UndoResult()
    }

    /**
     * Returns true when ArcTrackr should offer "Remember <merchant> as <category>?"
     * after a manual transaction correction.
     */
    fun shouldOfferToRemember(expense: Expense, newCategoryId: String?): Boolean {
        if (newCategoryId.isNullOrBlank()) return false
        if (!MerchantIdentity.isSafeToLearn(expense.merchant)) return false
        if (TransactionRelationshipType.isInternal(expense.relationshipType)) return false
        if (TransactionRelationshipType.isReturn(expense.relationshipType)) return false
        if (expense.type.equals("Transfer", ignoreCase = true)) return false
        if (newCategoryId in PROTECTED_CATEGORY_IDS) return false
        return true
    }

    /**
     * Explicitly remembers [rawMerchant] -> [categoryId] for future transactions.
     * Serialized via [mutex] so concurrent approvals never create duplicate preferences.
     */
    suspend fun rememberPreference(
        rawMerchant: String,
        categoryId: String,
        nowMillis: Long = System.currentTimeMillis()
    ): RememberResult = mutex.withLock {
        if (!MerchantIdentity.isSafeToLearn(rawMerchant)) {
            return@withLock RememberResult.Rejected(
                "Merchant '$rawMerchant' is too generic, ambiguous, or a payment channel to remember globally."
            )
        }
        val category = categoryDao.getById(categoryId)
            ?: return@withLock RememberResult.Rejected("Selected category no longer exists.")
        if (category.isArchived) {
            return@withLock RememberResult.Rejected("Cannot remember a preference for archived category '${category.name}'.")
        }

        val canonicalKey = MerchantIdentity.preferenceKey(rawMerchant)
        val normPattern = MerchantNormalizer.normalize(canonicalKey, stripPrefixes = false)
            .ifBlank { canonicalKey }
        val displayName = MerchantIdentity.displayLabel(rawMerchant)

        val existing = ruleDao.getAll().find {
            it.matchType == UserRuleMatchType.MERCHANT_EXACT && it.normalizedPattern == normPattern
        }

        val timestamp = maxOf(nowMillis, (existing?.updatedAt ?: 0L) + 1L)
        val savedRule = if (existing != null) {
            // Preserve manually authored rule names so "Clear learned preferences" won't delete them.
            val updated = existing.copy(
                categoryId = category.id,
                isEnabled = true,
                updatedAt = timestamp
            )
            val result = ruleManager.upsertRule(updated, preserveUpdatedAt = true)
            if (result.isFailure) {
                return@withLock RememberResult.Rejected(
                    result.exceptionOrNull()?.message ?: "Failed to update merchant preference"
                )
            }
            result.getOrThrow()
        } else {
            val newRule = UserCategoryRule(
                id = UUID.randomUUID().toString(),
                name = "${MerchantIdentity.LEARNED_RULE_NAME_PREFIX}: $displayName",
                matchType = UserRuleMatchType.MERCHANT_EXACT,
                pattern = canonicalKey,
                normalizedPattern = normPattern,
                categoryId = category.id,
                priority = DEFAULT_LEARNED_PRIORITY,
                isEnabled = true,
                createdAt = timestamp,
                updatedAt = timestamp
            )
            val result = ruleManager.upsertRule(newRule, preserveUpdatedAt = true)
            if (result.isFailure) {
                return@withLock RememberResult.Rejected(
                    result.exceptionOrNull()?.message ?: "Failed to save merchant preference"
                )
            }
            result.getOrThrow()
        }

        val snapshot = UndoSnapshot(
            ruleId = savedRule.id,
            merchantLabel = displayName,
            previousRule = existing?.copy(),
            appliedUpdatedAt = savedRule.updatedAt,
            appliedCategoryId = savedRule.categoryId
        )
        RememberResult.Saved(
            rule = savedRule,
            undoSnapshot = snapshot,
            replacedExisting = existing != null
        )
    }

    /**
     * Safely undoes a remembered preference without overwriting newer edits.
     * Leaves the user's explicit transaction-level USER_ASSIGNED edit intact.
     */
    suspend fun undoPreference(snapshot: UndoSnapshot): UndoResult = mutex.withLock {
        val current = ruleDao.getById(snapshot.ruleId)
            ?: return@withLock UndoResult.SkippedNewerEdit("Preference was already removed or replaced.")

        // Guard against stale Undo overwriting a newer preference update
        if (current.updatedAt != snapshot.appliedUpdatedAt ||
            current.categoryId != snapshot.appliedCategoryId
        ) {
            return@withLock UndoResult.SkippedNewerEdit(
                "A newer edit exists for '${snapshot.merchantLabel}'; preserved the newer preference."
            )
        }

        return@withLock if (snapshot.previousRule == null) {
            val res = ruleManager.deleteRule(snapshot.ruleId)
            if (res.isSuccess) UndoResult.Restored(snapshot.ruleId, restoredPrevious = false)
            else UndoResult.Failed(res.exceptionOrNull()?.message ?: "Unable to delete preference")
        } else {
            val res = ruleManager.upsertRule(snapshot.previousRule, allowArchived = true)
            if (res.isSuccess) UndoResult.Restored(snapshot.ruleId, restoredPrevious = true)
            else UndoResult.Failed(res.exceptionOrNull()?.message ?: "Unable to restore previous preference")
        }
    }

    fun getRememberedPreferencesFlow(): Flow<List<UserCategoryRule>> =
        ruleDao.getAllFlow().map { rules -> rules.filter(MerchantIdentity::isLearnedPreference) }

    suspend fun getRememberedPreferences(): List<UserCategoryRule> =
        ruleDao.getAll().filter(MerchantIdentity::isLearnedPreference)

    suspend fun searchPreferences(query: String): List<UserCategoryRule> {
        val all = getRememberedPreferences()
        val q = query.trim().lowercase(java.util.Locale.ENGLISH)
        if (q.isEmpty()) return all
        return all.filter {
            it.pattern.lowercase(java.util.Locale.ENGLISH).contains(q) ||
                (it.name?.lowercase(java.util.Locale.ENGLISH)?.contains(q) == true)
        }
    }

    suspend fun updatePreferenceCategory(ruleId: String, categoryId: String): Result<UserCategoryRule> = mutex.withLock {
        val existing = ruleDao.getById(ruleId)
            ?: return@withLock Result.failure(IllegalArgumentException("Preference not found"))
        val cat = categoryDao.getById(categoryId)
            ?: return@withLock Result.failure(IllegalArgumentException("Category not found"))
        if (cat.isArchived) {
            return@withLock Result.failure(IllegalArgumentException("Cannot assign archived category '${cat.name}'"))
        }
        val nextTimestamp = maxOf(System.currentTimeMillis(), existing.updatedAt + 1L)
        val updated = existing.copy(categoryId = cat.id, updatedAt = nextTimestamp)
        ruleDao.insert(updated)
        ruleManager.invalidateCache()
        Result.success(updated)
    }

    suspend fun setPreferenceEnabled(ruleId: String, enabled: Boolean): Result<Unit> =
        ruleManager.setRuleEnabled(ruleId, enabled)

    suspend fun removePreference(ruleId: String): Result<Unit> =
        ruleManager.deleteRule(ruleId)

    /**
     * Removes ONLY learned preferences (marked with [MerchantIdentity.LEARNED_RULE_NAME_PREFIX]).
     * Manually created rules, unrelated aliases, and historical transactions remain untouched.
     */
    suspend fun clearLearnedPreferences(): Int = mutex.withLock {
        val learned = ruleDao.getAll().filter(MerchantIdentity::isLearnedPreference)
        for (rule in learned) {
            ruleDao.deleteById(rule.id)
        }
        if (learned.isNotEmpty()) {
            ruleManager.invalidateCache()
        }
        learned.size
    }

    companion object {
        const val DEFAULT_LEARNED_PRIORITY = 120
        private val PROTECTED_CATEGORY_IDS = setOf("income", "transfer", "cash_withdrawal")
    }
}
