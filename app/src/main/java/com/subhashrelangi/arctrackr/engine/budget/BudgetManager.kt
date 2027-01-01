package com.subhashrelangi.arctrackr.engine.budget

import com.subhashrelangi.arctrackr.data.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil

/**
 * Production-quality, read-only-over-transactions Budgeting Engine (Milestone 14).
 *
 * Guarantees:
 * - Downstream only: Consumes persisted transactions; NEVER alters or creates expenses.
 * - Calendar-aware recurring periods: Weekly, Monthly, Yearly with custom anchor handling.
 * - Self-transfer safe: Excludes [TransactionRelationshipType.SELF_TRANSFER] from spending.
 * - Strict category isolation: Does NOT infer or guess uncategorized transactions into category budgets.
 * - Alert suppression: State-persisted, transition-based alert delivery preventing spam.
 * - Clean category lifecycle safety: Gracefully detects archived or deleted categories.
 */
class BudgetManager(
    private val budgetDao: BudgetDao,
    private val expenseDao: ExpenseDao,
    private val categoryDao: TransactionCategoryDao? = null,
    private val alertNotifier: BudgetAlertNotifier? = null
) {

    companion object {
        // Process-wide per-(budgetId, periodStart) locks serialize alert evaluation across
        // multiple BudgetManager instances without holding a DB transaction open during notify().
        private val alertLocks = ConcurrentHashMap<String, Mutex>()

        private fun lockFor(stateId: String): Mutex =
            alertLocks.getOrPut(stateId) { Mutex() }
    }

    /**
     * Creates a new budget configuration.
     */
    suspend fun createBudget(
        name: String,
        amountLimit: Double,
        categoryId: String? = null,
        periodType: BudgetPeriodType = BudgetPeriodType.MONTHLY,
        periodAnchor: Int = 1,
        warningThreshold: Double = 80.0,
        exceededThreshold: Double = 100.0
    ): Result<Budget> {
        val trimmedName = name.trim()
        if (trimmedName.isBlank()) {
            return Result.failure(IllegalArgumentException("Budget name cannot be empty"))
        }
        if (amountLimit <= 0.0 || amountLimit.isNaN() || amountLimit.isInfinite()) {
            return Result.failure(IllegalArgumentException("Budget amount limit must be greater than zero"))
        }
        if (warningThreshold <= 0.0 || warningThreshold > exceededThreshold) {
            return Result.failure(IllegalArgumentException("Warning threshold must be positive and not exceed exceeded threshold"))
        }
        if (exceededThreshold < warningThreshold) {
            return Result.failure(IllegalArgumentException("Exceeded threshold must be greater than or equal to warning threshold"))
        }

        val cleanCategoryId = categoryId?.trim()?.ifBlank { null }
        if (cleanCategoryId != null) {
            val cat = categoryDao?.getById(cleanCategoryId)
            if (cat == null && BuiltInCategories.findLegacyMapping(cleanCategoryId) == null) {
                return Result.failure(IllegalArgumentException("Referenced category does not exist"))
            }
        }

        val budget = Budget(
            id = UUID.randomUUID().toString(),
            name = trimmedName,
            amountLimit = amountLimit,
            categoryId = cleanCategoryId,
            periodType = periodType.name,
            periodAnchor = periodAnchor.coerceIn(1, 31),
            warningThreshold = warningThreshold,
            exceededThreshold = exceededThreshold,
            isEnabled = true,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis()
        )

        budgetDao.insert(budget)
        return Result.success(budget)
    }

    /**
     * Updates an existing budget configuration.
     */
    suspend fun updateBudget(budget: Budget): Result<Budget> {
        val existing = budgetDao.getById(budget.id)
            ?: return Result.failure(IllegalArgumentException("Budget with id ${budget.id} not found"))

        val trimmedName = budget.name.trim()
        if (trimmedName.isBlank()) {
            return Result.failure(IllegalArgumentException("Budget name cannot be empty"))
        }
        if (budget.amountLimit <= 0.0 || budget.amountLimit.isNaN() || budget.amountLimit.isInfinite()) {
            return Result.failure(IllegalArgumentException("Budget amount limit must be greater than zero"))
        }
        if (budget.warningThreshold <= 0.0 || budget.warningThreshold > budget.exceededThreshold) {
            return Result.failure(IllegalArgumentException("Warning threshold must be positive and not exceed exceeded threshold"))
        }
        if (budget.exceededThreshold < budget.warningThreshold) {
            return Result.failure(IllegalArgumentException("Exceeded threshold must be greater than or equal to warning threshold"))
        }

        val cleanCategoryId = budget.categoryId?.trim()?.ifBlank { null }
        if (cleanCategoryId != null) {
            val cat = categoryDao?.getById(cleanCategoryId)
            if (cat == null && BuiltInCategories.findLegacyMapping(cleanCategoryId) == null) {
                return Result.failure(IllegalArgumentException("Referenced category does not exist"))
            }
        }

        val updated = budget.copy(
            name = trimmedName,
            categoryId = cleanCategoryId,
            periodAnchor = budget.periodAnchor.coerceIn(1, 31),
            updatedAt = System.currentTimeMillis()
        )

        budgetDao.update(updated)
        return Result.success(updated)
    }

    /**
     * Toggles the active/paused state of a budget.
     */
    suspend fun setBudgetEnabled(id: String, isEnabled: Boolean): Result<Boolean> {
        val count = budgetDao.setBudgetEnabled(id, isEnabled)
        return if (count > 0) Result.success(true)
        else Result.failure(IllegalArgumentException("Budget with id $id not found"))
    }

    /**
     * Deletes a budget and clears its alert history.
     * Guaranteed: Transactions are NEVER deleted or mutated.
     */
    suspend fun deleteBudget(id: String): Result<Boolean> {
        budgetDao.deleteAlertStatesForBudget(id)
        val count = budgetDao.deleteById(id)
        return if (count > 0) Result.success(true)
        else Result.failure(IllegalArgumentException("Budget with id $id not found"))
    }

    /**
     * Evaluates all budgets for the current period and dispatches alerts if thresholds are crossed.
     */
    suspend fun evaluateAllBudgets(referenceTimeMillis: Long = System.currentTimeMillis()): List<BudgetProgress> {
        val budgets = budgetDao.getAll()
        val expenses = expenseDao.getAllExpensesList()
        val categories = categoryDao?.getAll() ?: emptyList()

        return budgets.map { budget ->
            val progress = calculateBudgetProgress(budget, expenses, categories, referenceTimeMillis)
            if (budget.isEnabled) {
                evaluateAndDispatchAlert(budget, progress)
            }
            progress
        }
    }

    /**
     * Calculates deterministic [BudgetProgress] from persisted transactions.
     */
    fun calculateBudgetProgress(
        budget: Budget,
        expenses: List<Expense>,
        categories: List<TransactionCategory>,
        referenceTimeMillis: Long = System.currentTimeMillis()
    ): BudgetProgress {
        val bounds = BudgetPeriodBounds.calculate(
            periodType = budget.parsedPeriodType,
            anchor = budget.periodAnchor,
            referenceTimeMillis = referenceTimeMillis
        )
        val dateBounds = com.subhashrelangi.arctrackr.engine.finance.DateBounds(
            startMillis = bounds.startMillis,
            endMillisExclusive = bounds.endMillisExclusive
        )

        val categoriesMap = (categories + BuiltInCategories.ALL).associateBy { it.id }
        val category = budget.categoryId?.let { categoriesMap[it] }

        val isCategoryDeleted = budget.categoryId != null && category == null
        val isCategoryArchived = category?.isArchived ?: false

        // Canonical half-open period + category filter using FinancialSummaryEngine (Phase 1.9.8).
        val matchingExpenses = expenses.filter { exp ->
            if (!dateBounds.contains(exp.dateMillis)) return@filter false
            if (budget.isOverallBudget) return@filter true
            val resolvedCatId = exp.categoryId?.takeIf { it.isNotBlank() }
                ?: BuiltInCategories.findLegacyMapping(exp.tag)?.id
            resolvedCatId == budget.categoryId
        }

        val summary = com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine.summarize(matchingExpenses)

        val limitPaise = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.toRoundedPaise(budget.amountLimit)
        val grossSpentPaise = summary.grossExpensesPaise
        val refundsPaise = summary.refundsPaise
        // Signed net spending preserved (may be negative when refunds exceed spending!)
        val spentPaise = summary.netSpendingPaise
        val remainingPaise = limitPaise - spentPaise
        val overspentPaise = maxOf(0L, spentPaise - limitPaise)

        val limitState = when {
            spentPaise > limitPaise -> BudgetLimitState.OVER_LIMIT
            spentPaise == limitPaise -> BudgetLimitState.LIMIT_REACHED
            else -> BudgetLimitState.WITHIN_LIMIT
        }

        val pendingSpentPaise = matchingExpenses
            .filter {
                val cls = com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine.classify(it)
                cls == com.subhashrelangi.arctrackr.engine.finance.FinancialClassification.PENDING_DEBIT
            }
            .fold(java.math.BigDecimal.ZERO) { acc, e -> acc.add(e.decimalAmount()) }
            .movePointRight(2)
            .setScale(0, java.math.RoundingMode.HALF_UP)
            .toLong()

        val spent = java.math.BigDecimal.valueOf(spentPaise, 2).toDouble()
        val pendingSpent = java.math.BigDecimal.valueOf(pendingSpentPaise, 2).toDouble()
        val remaining = java.math.BigDecimal.valueOf(maxOf(0L, remainingPaise), 2).toDouble()

        val percentageExact = if (limitPaise > 0L) {
            java.math.BigDecimal.valueOf(spentPaise)
                .multiply(java.math.BigDecimal.valueOf(100))
                .divide(java.math.BigDecimal.valueOf(limitPaise), 4, java.math.RoundingMode.HALF_UP)
        } else java.math.BigDecimal.ZERO
        val percentageUsed = percentageExact.toDouble()

        val warningBd = java.math.BigDecimal.valueOf(budget.warningThreshold)
        val exceededBd = java.math.BigDecimal.valueOf(budget.exceededThreshold)
        val status = when {
            limitPaise <= 0L -> BudgetStatus.UNDER_BUDGET
            budget.exceededThreshold == 100.0 -> when {
                spentPaise > limitPaise -> BudgetStatus.EXCEEDED
                percentageExact >= warningBd -> BudgetStatus.WARNING
                else -> BudgetStatus.UNDER_BUDGET
            }
            percentageExact >= exceededBd -> BudgetStatus.EXCEEDED
            percentageExact >= warningBd -> BudgetStatus.WARNING
            else -> BudgetStatus.UNDER_BUDGET
        }

        // Calendar-aware daily average & remaining allowance (zero division-by-zero / NaN / Infinity).
        val daysElapsed = bounds.daysElapsed.coerceAtLeast(1)
        val avgDailySpendPaise = spentPaise / daysElapsed
        val dailyAllowancePaise = if (bounds.daysRemaining > 0 && remainingPaise > 0L) {
            remainingPaise / bounds.daysRemaining
        } else 0L
        val projectedSpent = java.math.BigDecimal.valueOf(spentPaise + (avgDailySpendPaise * maxOf(0, bounds.daysRemaining - 1)), 2).toDouble()

        return BudgetProgress(
            budget = budget,
            categoryName = category?.name ?: if (budget.isOverallBudget) "All Expenses" else (budget.categoryId ?: "Unknown"),
            categoryIconKey = category?.iconKey ?: if (budget.isOverallBudget) "account_balance_wallet" else "category",
            categoryColorKey = category?.colorKey ?: "default",
            limit = budget.amountLimit,
            spent = spent,
            remaining = remaining,
            percentageUsed = percentageUsed,
            status = status,
            currentPeriodStart = bounds.startMillis,
            currentPeriodEnd = bounds.endMillis,
            daysRemaining = bounds.daysRemaining,
            eligibleTransactionCount = summary.confirmedDebitCount,
            pendingSpent = pendingSpent,
            projectedSpent = projectedSpent,
            warningThreshold = budget.warningThreshold,
            exceededThreshold = budget.exceededThreshold,
            isCategoryArchived = isCategoryArchived,
            isCategoryDeleted = isCategoryDeleted,
            limitPaise = limitPaise,
            grossSpentPaise = grossSpentPaise,
            refundsPaise = refundsPaise,
            spentPaise = spentPaise,
            remainingPaise = remainingPaise,
            overspentPaise = overspentPaise,
            limitState = limitState,
            daysElapsed = daysElapsed,
            averageDailySpendPaise = avgDailySpendPaise,
            dailyAllowancePaise = dailyAllowancePaise
        )
    }

    /**
     * Checks alert thresholds and dispatches notifications if crossing a transition boundary.
     *
     * Phase 1.9.10 (FIN-010 fix):
     * - ONLY marks `warningSent` / `exceededSent` as true when the notifier returns `true` (posted to Android).
     *   Failed posts or permission denials remain retry-eligible instead of silently suppressing future alerts.
     * - Deterministic re-arming: if spending drops below the warning threshold (e.g. refund or increased budget limit),
     *   resets sent flags so recrossing fires again once without duplicate alert spam.
     */
    suspend fun evaluateAndDispatchAlert(budget: Budget, progress: BudgetProgress): Boolean {
        if (!budget.isEnabled) return false

        val periodStart = progress.currentPeriodStart
        val stateId = BudgetAlertState.createId(budget.id, periodStart)
        return lockFor(stateId).withLock {
            val existingState = budgetDao.getAlertState(budget.id, periodStart)

            var warningSent = existingState?.warningSent ?: false
            var exceededSent = existingState?.exceededSent ?: false
            var alertTriggered = false
            var stateChanged = false

            when {
                progress.isExceeded -> {
                    if (!exceededSent) {
                        val posted = alertNotifier?.sendExceededAlert(budget, progress) ?: false
                        if (posted) {
                            exceededSent = true
                            warningSent = true // Exceeded implies warning threshold was also passed
                            alertTriggered = true
                            stateChanged = true
                        }
                    }
                }
                progress.isWarning -> {
                    if (exceededSent) {
                        // Spending dropped back from EXCEEDED to WARNING (e.g., refund / limit edit): re-arm exceeded only.
                        exceededSent = false
                        stateChanged = true
                    }
                    if (!warningSent) {
                        val posted = alertNotifier?.sendWarningAlert(budget, progress) ?: false
                        if (posted) {
                            warningSent = true
                            alertTriggered = true
                            stateChanged = true
                        }
                    }
                }
                else -> {
                    // Spending is below warning threshold: re-arm flags deterministically so recrossing alerts again.
                    if (warningSent || exceededSent) {
                        warningSent = false
                        exceededSent = false
                        stateChanged = true
                    }
                }
            }

            if (stateChanged || existingState == null) {
                val newState = BudgetAlertState(
                    id = stateId,
                    budgetId = budget.id,
                    periodStart = periodStart,
                    warningSent = warningSent,
                    exceededSent = exceededSent,
                    updatedAt = System.currentTimeMillis()
                )
                budgetDao.upsertAlertState(newState)
            }

            alertTriggered
        }
    }

    /**
     * Retrieves all settled transactions that contributed to a budget during the current period.
     */
    suspend fun getContributingTransactions(
        budget: Budget,
        referenceTimeMillis: Long = System.currentTimeMillis()
    ): List<Expense> {
        val bounds = BudgetPeriodBounds.calculate(
            periodType = budget.parsedPeriodType,
            anchor = budget.periodAnchor,
            referenceTimeMillis = referenceTimeMillis
        )

        val inPeriodExpenses = expenseDao.getExpensesBetween(bounds.startMillis, bounds.endMillis)
            .filter { exp ->
                (exp.type.equals("Debit", ignoreCase = true) || exp.isPaymentReturn) &&
                    !TransactionRelationshipType.isInternal(exp.relationshipType) &&
                    !exp.isPending
            }

        return if (budget.isOverallBudget) {
            inPeriodExpenses
        } else {
            inPeriodExpenses.filter { exp ->
                val resolvedCatId = exp.categoryId?.takeIf { it.isNotBlank() }
                    ?: BuiltInCategories.findLegacyMapping(exp.tag)?.id
                resolvedCatId == budget.categoryId
            }
        }
    }

    /**
     * Observes reactive updates of all budgets and their progress.
     */
    fun observeAllBudgetsProgress(
        referenceTimeMillis: Long = System.currentTimeMillis()
    ): Flow<List<BudgetProgress>> {
        val budgetsFlow = budgetDao.getAllFlow()
        val expensesFlow = expenseDao.getAllExpenses()
        val categoriesFlow = categoryDao?.getAllFlow()

        return if (categoriesFlow != null) {
            combine(budgetsFlow, expensesFlow, categoriesFlow) { budgets, expenses, categories ->
                budgets.map { budget ->
                    calculateBudgetProgress(budget, expenses, categories, referenceTimeMillis)
                }
            }
        } else {
            combine(budgetsFlow, expensesFlow) { budgets, expenses ->
                budgets.map { budget ->
                    calculateBudgetProgress(budget, expenses, emptyList(), referenceTimeMillis)
                }
            }
        }
    }
}
