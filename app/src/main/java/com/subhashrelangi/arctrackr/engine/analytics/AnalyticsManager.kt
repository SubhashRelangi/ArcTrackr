package com.subhashrelangi.arctrackr.engine.analytics

import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.category.CategorySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.math.BigDecimal
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Read-Only Analytics Engine for ArcTrackr (Milestone 13).
 *
 * Guarantees:
 * - 100% READ-ONLY: Never creates, updates, deletes, or mutates transactions, accounts, rules, or categories.
 * - Deterministic: Pure mathematical aggregation over persisted records.
 * - Self-Transfer Safe: Never inflates spending, income, net, or merchant metrics with self-transfers.
 * - Category Inference Decoupled: Never re-runs inference or modifies categorySource.
 * - Reactive: Exposes Flow streams that automatically refresh when persisted transactions change.
 */
class AnalyticsManager(
    private val expenseDao: ExpenseDao,
    private val categoryDao: TransactionCategoryDao? = null,
    private val accountDao: KnownFinancialAccountDao? = null
) {

    /**
     * Queries and computes an [AnalyticsReport] for the specified date range.
     */
    suspend fun getAnalyticsReport(
        dateRange: AnalyticsDateRange = AnalyticsDateRange.THIS_MONTH,
        customStartMillis: Long? = null,
        customEndMillis: Long? = null,
        referenceTimeMillis: Long = System.currentTimeMillis()
    ): AnalyticsReport {
        val (startMillis, endMillis) = AnalyticsDateRange.calculateBounds(
            range = dateRange,
            referenceTimeMillis = referenceTimeMillis,
            customStartMillis = customStartMillis,
            customEndMillis = customEndMillis
        )

        val expenses = if (dateRange == AnalyticsDateRange.ALL_TIME) {
            expenseDao.getAllExpensesList()
        } else {
            expenseDao.getExpensesBetween(startMillis, endMillis)
        }

        val categories = categoryDao?.getAll() ?: emptyList()
        val accounts = accountDao?.getAll() ?: emptyList()

        return calculateAnalytics(
            expenses = expenses,
            categories = categories,
            accounts = accounts,
            dateRange = dateRange,
            startMillis = startMillis,
            endMillis = endMillis
        )
    }

    /**
     * Observes reactive [AnalyticsReport] updates for the specified date range.
     */
    fun getAnalyticsReportFlow(
        dateRange: AnalyticsDateRange = AnalyticsDateRange.THIS_MONTH,
        customStartMillis: Long? = null,
        customEndMillis: Long? = null,
        referenceTimeMillis: Long = System.currentTimeMillis()
    ): Flow<AnalyticsReport> {
        val (startMillis, endMillis) = AnalyticsDateRange.calculateBounds(
            range = dateRange,
            referenceTimeMillis = referenceTimeMillis,
            customStartMillis = customStartMillis,
            customEndMillis = customEndMillis
        )

        val flow = if (dateRange == AnalyticsDateRange.ALL_TIME) {
            expenseDao.getAllExpenses()
        } else {
            expenseDao.getExpensesBetweenFlow(startMillis, endMillis)
        }

        return flow.map { expenses ->
            val categories = categoryDao?.getAll() ?: emptyList()
            val accounts = accountDao?.getAll() ?: emptyList()
            calculateAnalytics(
                expenses = expenses,
                categories = categories,
                accounts = accounts,
                dateRange = dateRange,
                startMillis = startMillis,
                endMillis = endMillis
            )
        }.flowOn(Dispatchers.IO)
    }

    /**
     * Pure, deterministic in-memory calculation of [AnalyticsReport].
     * Can be tested completely independently of Room or SQLite.
     */
    fun calculateAnalytics(
        expenses: List<Expense>,
        categories: List<TransactionCategory>,
        accounts: List<KnownFinancialAccount>,
        dateRange: AnalyticsDateRange,
        startMillis: Long,
        endMillis: Long
    ): AnalyticsReport {
        // Canonical half-open interval [startMillis, endMillisExclusive) eliminates midnight leakage (Phase 1.9.9)
        val endExclusive = if (endMillis == Long.MAX_VALUE) Long.MAX_VALUE else endMillis + 1L
        val dateBounds = if (dateRange == AnalyticsDateRange.ALL_TIME) {
            null
        } else {
            com.subhashrelangi.arctrackr.engine.finance.DateBounds(startMillis, endExclusive)
        }
        val rawInRange = if (dateBounds == null) expenses else expenses.filter { dateBounds.contains(it.dateMillis) }
        val finSummary = com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine.summarize(rawInRange)
        val inRangeExpenses = rawInRange.map { it.forSpendingReport() }

        if (inRangeExpenses.isEmpty()) {
            return AnalyticsReport.empty(dateRange, startMillis, endMillis)
        }

        val categoriesMap = (categories + BuiltInCategories.ALL).associateBy { it.id }
        val accountsMap = accounts.associateBy { it.id }

        val validExpenses = mutableListOf<Expense>()
        val validIncomes = mutableListOf<Expense>()
        var pendingAmountExact = BigDecimal.ZERO
        var selfTransferAmountExact = BigDecimal.ZERO

        for (exp in inRangeExpenses) {
            val isSelfTransfer = TransactionRelationshipType.isInternal(exp.relationshipType)
            if (isSelfTransfer) {
                if (exp.type.equals("Debit", ignoreCase = true)) {
                    selfTransferAmountExact += exp.decimalAmount()
                }
                continue
            }
            if (exp.isPending) {
                pendingAmountExact += exp.decimalAmount()
                continue
            }
            if (exp.type.equals("Debit", ignoreCase = true)) {
                validExpenses.add(exp)
            } else if (exp.type.equals("Credit", ignoreCase = true)) {
                validIncomes.add(exp)
            }
        }

        val totalExpenses = finSummary.netSpending
        val totalIncome = finSummary.grossIncome
        val economicSavingsPaise = finSummary.grossIncomePaise - finSummary.netSpendingPaise
        val netAmount = BigDecimal.valueOf(economicSavingsPaise, 2).toDouble()
        val savingsRatePercent: Double? = if (finSummary.grossIncomePaise > 0L) {
            BigDecimal.valueOf(economicSavingsPaise)
                .multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(finSummary.grossIncomePaise), 2, java.math.RoundingMode.HALF_UP)
                .toDouble()
        } else {
            null // Unavailable when income <= 0 (never fabricate -100% or 0%)
        }

        val summary = AnalyticsSummary(
            totalExpenses = totalExpenses,
            totalIncome = totalIncome,
            netAmount = netAmount,
            totalTransactionCount = inRangeExpenses.size,
            expenseCount = finSummary.confirmedDebitCount,
            incomeCount = finSummary.confirmedCreditCount,
            pendingCount = finSummary.pendingCount,
            pendingAmount = pendingAmountExact.toDouble(),
            selfTransferCount = finSummary.internalCount,
            selfTransferAmount = selfTransferAmountExact.toDouble(),
            grossExpensesPaise = finSummary.grossExpensesPaise,
            grossIncomePaise = finSummary.grossIncomePaise,
            refundsPaise = finSummary.refundsPaise,
            netSpendingPaise = finSummary.netSpendingPaise,
            economicSavingsPaise = economicSavingsPaise,
            savingsRatePercent = savingsRatePercent
        )

        // ==========================================
        // 1. Category Analytics (Debits only)
        // ==========================================
        val categorizedGroups = mutableMapOf<String, MutableList<Expense>>()
        val uncategorizedExpenses = mutableListOf<Expense>()

        for (exp in validExpenses) {
            val resolvedCatId = exp.categoryId?.takeIf { it.isNotBlank() }
                ?: BuiltInCategories.findLegacyMapping(exp.tag)?.id

            if (resolvedCatId != null &&
                !resolvedCatId.equals("uncategorized", ignoreCase = true) &&
                !resolvedCatId.equals("none", ignoreCase = true)
            ) {
                categorizedGroups.getOrPut(resolvedCatId) { mutableListOf() }.add(exp)
            } else {
                uncategorizedExpenses.add(exp)
            }
        }

        val categoryBreakdown = categorizedGroups.map { (catId, exps) ->
            val cat = categoriesMap[catId]
            val catName = cat?.name
                ?: exps.firstOrNull()?.tag?.takeIf { it.isNotBlank() }
                ?: catId
            val iconKey = cat?.iconKey ?: "category"
            val colorKey = cat?.colorKey ?: "default"
            val catTotal = exps.totalAmount()
            val percentage = if (totalExpenses > 0.0) (catTotal / totalExpenses) * 100.0 else 0.0

            CategoryAnalytics(
                categoryId = catId,
                categoryName = catName,
                iconKey = iconKey,
                colorKey = colorKey,
                totalAmount = catTotal,
                transactionCount = exps.size,
                percentage = percentage,
                isSystem = cat?.isSystem ?: false,
                isArchived = cat?.isArchived ?: false
            )
        }.sortedByDescending { it.totalAmount }

        val uncategorizedTotal = uncategorizedExpenses.totalAmount()
        val uncategorizedPercentage = if (totalExpenses > 0.0) (uncategorizedTotal / totalExpenses) * 100.0 else 0.0
        val uncategorized = UncategorizedAnalytics(
            transactionCount = uncategorizedExpenses.size,
            totalAmount = uncategorizedTotal,
            percentage = uncategorizedPercentage
        )

        // ==========================================
        // 2. Monthly Trend Analytics
        // ==========================================
        val ymFormat = SimpleDateFormat("yyyy-MM", Locale.US)
        val monthLabelFormat = SimpleDateFormat("MMM yyyy", Locale.US)

        val monthlyGroups = inRangeExpenses
            .filter { !TransactionRelationshipType.isInternal(it.relationshipType) && !it.isPending }
            .groupBy { ymFormat.format(Date(it.dateMillis)) }

        val monthlyTrends = monthlyGroups.map { (ym, exps) ->
            val monthStartMillis = exps.minOfOrNull { it.dateMillis } ?: 0L
            val label = try {
                val date = ymFormat.parse(ym)
                if (date != null) monthLabelFormat.format(date) else ym
            } catch (e: Exception) {
                ym
            }

            val mExpenses = exps.filter { it.type.equals("Debit", ignoreCase = true) }.totalAmount()
            val mIncome = exps.filter { it.type.equals("Credit", ignoreCase = true) }.totalAmount()

            // Monthly category breakdown (Debits only)
            val monthCatGroups = exps.filter { it.type.equals("Debit", ignoreCase = true) }
                .groupBy { exp ->
                    exp.categoryId?.takeIf { it.isNotBlank() }
                        ?: BuiltInCategories.findLegacyMapping(exp.tag)?.id
                        ?: "uncategorized"
                }
            val monthCategoryTrends = monthCatGroups.map { (catId, cExps) ->
                val catName = categoriesMap[catId]?.name
                    ?: cExps.firstOrNull()?.tag?.takeIf { it.isNotBlank() }
                    ?: if (catId == "uncategorized") "Uncategorized" else catId
                MonthlyCategoryTrend(
                    categoryId = catId,
                    categoryName = catName,
                    amount = cExps.totalAmount(),
                    transactionCount = cExps.size
                )
            }.sortedByDescending { it.amount }

            MonthlyTrendAnalytics(
                yearMonth = ym,
                label = label,
                startMillis = monthStartMillis,
                totalExpenses = mExpenses,
                totalIncome = mIncome,
                netAmount = mIncome.minusMoney(mExpenses),
                transactionCount = exps.size,
                categoryTrends = monthCategoryTrends
            )
        }.sortedBy { it.yearMonth }

        // ==========================================
        // 3. Merchant Analytics (Top Merchants by Expense)
        // ==========================================
        val merchantGroups = validExpenses.groupBy { it.merchant.trim().ifEmpty { "Unknown Merchant" } }
        val topMerchants = merchantGroups.map { (merchant, exps) ->
            val mTotal = exps.totalAmount()
            val percentage = if (totalExpenses > 0.0) (mTotal / totalExpenses) * 100.0 else 0.0
            MerchantAnalytics(
                merchant = merchant,
                totalAmount = mTotal,
                transactionCount = exps.size,
                percentage = percentage
            )
        }.sortedByDescending { it.totalAmount }

        // ==========================================
        // 4. Category Source Analytics
        // ==========================================
        val sourceGroups = inRangeExpenses.groupBy {
            val src = it.categorySource.trim().uppercase()
            when (src) {
                CategorySource.USER_ASSIGNED, CategorySource.LEGACY_MANUAL -> CategorySource.USER_ASSIGNED
                CategorySource.INFERRED -> CategorySource.INFERRED
                CategorySource.SYSTEM_ASSIGNED -> CategorySource.SYSTEM_ASSIGNED
                else -> CategorySource.NONE
            }
        }

        val totalTxnCount = inRangeExpenses.size.toDouble()
        val categorySources = listOf(
            CategorySource.USER_ASSIGNED to "User Assigned",
            CategorySource.INFERRED to "Automatically Inferred",
            CategorySource.SYSTEM_ASSIGNED to "System Assigned",
            CategorySource.NONE to "Unassigned / None"
        ).mapNotNull { (sourceKey, displayName) ->
            val exps = sourceGroups[sourceKey]
            if (exps != null && exps.isNotEmpty()) {
                val count = exps.size
                val sTotal = exps.totalAmount()
                val percentage = if (totalTxnCount > 0.0) (count / totalTxnCount) * 100.0 else 0.0
                CategorySourceAnalytics(
                    source = sourceKey,
                    displayName = displayName,
                    transactionCount = count,
                    totalAmount = sTotal,
                    percentage = percentage
                )
            } else null
        }

        // ==========================================
        // 5. Automated Categorization / Rule Effectiveness
        // ==========================================
        val inferredExps = sourceGroups[CategorySource.INFERRED] ?: emptyList()
        val userAssignedExps = sourceGroups[CategorySource.USER_ASSIGNED] ?: emptyList()
        val uncategorizedSourceExps = sourceGroups[CategorySource.NONE] ?: emptyList()

        val categorizedCount = inferredExps.size + userAssignedExps.size
        val autoPercentage = if (categorizedCount > 0) {
            (inferredExps.size.toDouble() / categorizedCount) * 100.0
        } else 0.0

        val ruleEffectiveness = RuleAnalytics(
            inferredCount = inferredExps.size,
            inferredAmount = inferredExps.totalAmount(),
            userAssignedCount = userAssignedExps.size,
            userAssignedAmount = userAssignedExps.totalAmount(),
            uncategorizedCount = uncategorizedSourceExps.size,
            uncategorizedAmount = uncategorizedSourceExps.totalAmount(),
            autoCategorizedPercentage = autoPercentage
        )

        // ==========================================
        // 6. Account Analytics
        // ==========================================
        val accountGroups = inRangeExpenses
            .filter { !TransactionRelationshipType.isInternal(it.relationshipType) && !it.isPending }
            .groupBy { it.accountId }

        val accountBreakdown = accountGroups.map { (accId, exps) ->
            val acc = accId?.let { accountsMap[it] }
            val institutionName = acc?.institutionName?.takeIf { it.isNotBlank() }
                ?: if (accId == null) "Unresolved Account" else "Account $accId"

            val accountSuffix = acc?.accountSuffix
                ?: exps.firstOrNull { !it.accountSuffix.isNullOrBlank() }?.accountSuffix

            val instrumentType = acc?.instrumentType?.name

            val accExpenses = exps.filter { it.type.equals("Debit", ignoreCase = true) }.totalAmount()
            val accIncome = exps.filter { it.type.equals("Credit", ignoreCase = true) }.totalAmount()

            AccountAnalytics(
                accountId = accId,
                institutionName = institutionName,
                accountSuffix = accountSuffix,
                instrumentType = instrumentType,
                totalExpenses = accExpenses,
                totalIncome = accIncome,
                netAmount = accIncome.minusMoney(accExpenses),
                transactionCount = exps.size
            )
        }.sortedByDescending { it.totalExpenses }

        return AnalyticsReport(
            dateRange = dateRange,
            startDateMillis = startMillis,
            endDateMillis = endMillis,
            summary = summary,
            categoryBreakdown = categoryBreakdown,
            uncategorized = uncategorized,
            monthlyTrends = monthlyTrends,
            topMerchants = topMerchants,
            categorySources = categorySources,
            ruleEffectiveness = ruleEffectiveness,
            accountBreakdown = accountBreakdown
        )
    }
}
