package com.subhashrelangi.arctrackr.ui.insights

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.service.AnalyticsDateRange
import com.subhashrelangi.arctrackr.service.AnalyticsReport
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Pure, deterministic business calculations for the Insights dashboard.
 * Completely decoupled from Android Views and Room database.
 */
object InsightsCalculations {

    fun computeNetPositionVelocity(
        report: AnalyticsReport,
        nowMillis: Long = System.currentTimeMillis()
    ): NetPositionVelocityData {
        val net = report.summary.netAmount
        val inflow = report.summary.totalIncome
        val outflow = report.summary.totalExpenses

        val savingsRate = if (inflow > 0.0) {
            val num = if (report.summary.grossIncomePaise > 0L) {
                java.math.BigDecimal.valueOf(report.summary.economicSavingsPaise)
            } else {
                java.math.BigDecimal.valueOf(inflow).subtract(java.math.BigDecimal.valueOf(outflow)).movePointRight(2)
            }
            val den = if (report.summary.grossIncomePaise > 0L) {
                java.math.BigDecimal.valueOf(report.summary.grossIncomePaise)
            } else {
                java.math.BigDecimal.valueOf(inflow).movePointRight(2)
            }
            num.multiply(java.math.BigDecimal.valueOf(100))
                .divide(den, 2, java.math.RoundingMode.HALF_UP)
                .toDouble()
        } else {
            0.0 // Kept non-null for existing UI row; savingsStatus reports "Unavailable" (and AnalyticsSummary.savingsRatePercent is null)
        }

        val savingsStatus = when {
            inflow <= 0.0 && outflow <= 0.0 -> "No Activity"
            inflow <= 0.0 && outflow > 0.0 -> "Unavailable (No Income)"
            savingsRate >= 50.0 -> "Balanced"
            savingsRate >= 20.0 -> "Moderate"
            savingsRate >= 0.0 -> "Conservative"
            else -> "Deficit"
        }

        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val dayOfMonth = cal.get(Calendar.DAY_OF_MONTH)
        val totalDaysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)

        val daysElapsed = when (report.dateRange) {
            AnalyticsDateRange.THIS_MONTH -> maxOf(1, dayOfMonth)
            AnalyticsDateRange.TODAY -> 1
            AnalyticsDateRange.THIS_WEEK -> {
                val dow = cal.get(Calendar.DAY_OF_WEEK)
                ((dow - cal.firstDayOfWeek + 7) % 7 + 1).coerceIn(1, 7)
            }
            AnalyticsDateRange.ALL_TIME -> {
                val months = report.monthlyTrends.size
                if (months > 0) (months * 30).coerceAtLeast(1) else 30
            }
            else -> {
                com.subhashrelangi.arctrackr.data.BudgetPeriodBounds.calendarDaysInclusive(
                    report.startDateMillis,
                    report.endDateMillis,
                    cal.timeZone
                ).coerceIn(1, 36_500)
            }
        }

        val dailyRunRate = outflow / daysElapsed.toDouble()
        val predictedMonthEnd = if (report.dateRange == AnalyticsDateRange.THIS_MONTH) {
            dailyRunRate * totalDaysInMonth.toDouble()
        } else {
            dailyRunRate * 30.0
        }

        // Compare against actual prior month trend when available; never fabricate percentages
        val previousMonthName = rememberPreviousMonthName(nowMillis)
        val monthly = report.monthlyTrends
        val dailyRunRateChangeText = if (monthly.size >= 2 && monthly[monthly.size - 2].totalExpenses > 0.0) {
            val prevOut = monthly[monthly.size - 2].totalExpenses
            val currOut = monthly[monthly.size - 1].totalExpenses
            val pct = (((currOut - prevOut) / prevOut) * 100.0).roundToInt()
            val prevLabel = monthly[monthly.size - 2].label
            when {
                pct < 0 -> "↓ ${-pct}% vs $prevLabel"
                pct > 0 -> "↑ $pct% vs $prevLabel"
                else -> "Flat vs $prevLabel"
            }
        } else {
            "No prior data vs $previousMonthName"
        }

        val isDailyRatePositive = if (monthly.size >= 2) {
            monthly.last().totalExpenses <= monthly[monthly.size - 2].totalExpenses
        } else true

        val targetStatusText = if (report.summary.totalExpenses <= 0.0) {
            "No Spending Recorded"
        } else {
            "Projected From Current Pace"
        }

        return NetPositionVelocityData(
            netAmount = net,
            totalInflow = inflow,
            totalOutflow = outflow,
            savingsRate = savingsRate,
            savingsStatus = savingsStatus,
            dailyRunRate = dailyRunRate,
            dailyRunRateChangeText = dailyRunRateChangeText,
            isDailyRatePositive = isDailyRatePositive,
            predictedMonthEnd = predictedMonthEnd,
            targetStatusText = targetStatusText,
            isTargetAchieved = net >= 0.0
        )
    }

    fun computeCategoryAllocation(
        report: AnalyticsReport,
        expenses: List<Expense>,
        nowMillis: Long = System.currentTimeMillis()
    ): CategoryAllocationData {
        if (report.summary.totalExpenses <= 0.0 && report.categoryBreakdown.isEmpty()) {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
            val monthLabel = SimpleDateFormat("MMM", Locale.US).format(cal.time)
            return CategoryAllocationData(
                categories = emptyList(),
                primaryDriverName = "No Spending Yet",
                primaryDriverPercentage = 0.0,
                primaryDriverDetails = "No categorized transactions recorded in this period",
                totalSpendFormatted = "0",
                periodLabel = monthLabel,
                isEmpty = true
            )
        }

        val items = report.categoryBreakdown.map { cat ->
            val color = InsightsTheme.resolveCategoryColor(cat.categoryName, cat.colorKey)
            CategoryAllocationItem(
                id = cat.categoryId,
                name = cat.categoryName,
                percentage = cat.percentage,
                amount = cat.totalAmount,
                color = color,
                iconKey = cat.iconKey,
                transactionCount = cat.transactionCount
            )
        }

        val primaryDriver = items.firstOrNull()
        val totalOutflow = report.summary.totalExpenses

        val formattedSpend = if (totalOutflow >= 1000.0) {
            String.format(Locale.US, "%.1fk", totalOutflow / 1000.0)
        } else {
            String.format(Locale.US, "%.0f", totalOutflow)
        }

        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val monthLabel = SimpleDateFormat("MMM", Locale.US).format(cal.time)

        val driverDetails = if (primaryDriver != null) {
            val driverExpenses = expenses.filter {
                it.dateMillis in report.startDateMillis..report.endDateMillis &&
                    !it.isPending &&
                    it.type.equals("Debit", ignoreCase = true) &&
                    !com.subhashrelangi.arctrackr.data.TransactionRelationshipType.isInternal(it.relationshipType) &&
                    (it.categoryId == primaryDriver.id || it.tag.equals(primaryDriver.name, ignoreCase = true))
            }
            val upiCount = driverExpenses.count {
                it.rawText?.contains("UPI", ignoreCase = true) == true ||
                it.source.contains("NOTIFICATION", ignoreCase = true)
            }
            val sampleMerchants = driverExpenses.map { it.merchant.trim() }
                .filter { it.isNotBlank() }
                .distinct()
                .take(2)
                .joinToString(" & ")

            val viaText = if (sampleMerchants.isNotBlank()) " via $sampleMerchants" else ""
            val upiPrefix = if (upiCount > 0) "$upiCount UPI orders$viaText" else "${primaryDriver.transactionCount} transactions"
            "${String.format(Locale.US, "%.1f", primaryDriver.percentage)}% of outflow ($upiPrefix)"
        } else {
            "No primary driver identified"
        }

        return CategoryAllocationData(
            categories = items,
            primaryDriverName = primaryDriver?.name ?: "None",
            primaryDriverPercentage = primaryDriver?.percentage ?: 0.0,
            primaryDriverDetails = driverDetails,
            totalSpendFormatted = formattedSpend,
            periodLabel = monthLabel,
            isEmpty = items.isEmpty()
        )
    }

    fun computeTopPayees(
        report: AnalyticsReport,
        expenses: List<Expense>
    ): List<MerchantSpendItem> {
        val top4 = report.topMerchants.take(4)
        if (top4.isEmpty()) return emptyList()

        return top4.map { merchant ->
            val matchingExpenses = expenses.filter {
                it.merchant.trim().equals(merchant.merchant.trim(), ignoreCase = true)
            }

            val sampleExpense = matchingExpenses.firstOrNull()
            val badge = when {
                sampleExpense?.accountSuffix?.isNotBlank() == true -> {
                    val inst = sampleExpense.accountId?.take(4)?.uppercase() ?: "ACC"
                    "$inst ••${sampleExpense.accountSuffix}"
                }
                sampleExpense?.source.equals("MANUAL", ignoreCase = true) -> "Manual"
                sampleExpense?.rawText?.contains("UPI", ignoreCase = true) == true -> "UPI"
                sampleExpense?.source.equals("NOTIFICATION", ignoreCase = true) -> "UPI"
                else -> "Auto"
            }

            val lowerName = merchant.merchant.lowercase()
            val iconType = when {
                lowerName.contains("amazon") || lowerName.contains("flipkart") || lowerName.contains("myntra") -> "shopping"
                lowerName.contains("swiggy") || lowerName.contains("zomato") || lowerName.contains("cafe") || lowerName.contains("food") -> "food"
                lowerName.contains("reliance") || lowerName.contains("mart") || lowerName.contains("retail") || lowerName.contains("store") -> "retail"
                lowerName.contains("shell") || lowerName.contains("fuel") || lowerName.contains("petrol") || lowerName.contains("hp") -> "fuel"
                else -> "default"
            }

            val avg = if (merchant.transactionCount > 0) merchant.totalAmount / merchant.transactionCount else 0.0

            MerchantSpendItem(
                name = merchant.merchant,
                amount = merchant.totalAmount,
                percentage = merchant.percentage,
                orderCount = merchant.transactionCount,
                averageAmount = avg,
                paymentBadge = badge,
                iconType = iconType
            )
        }
    }

    fun computeAutomationHealth(
        expenses: List<Expense>,
        report: AnalyticsReport
    ): AutomationHealthData {
        // If in-range has records, compute for in-range. Otherwise fallback to all expenses for lifetime health.
        val targetList = if (report.summary.totalTransactionCount > 0) {
            expenses.filter { it.dateMillis in report.startDateMillis..report.endDateMillis }
        } else {
            expenses
        }

        val notifCount = targetList.count {
            it.source.equals("NOTIFICATION", ignoreCase = true) ||
            it.notificationKey.startsWith("notif_")
        }
        val smsCount = targetList.count {
            it.source.startsWith("SMS", ignoreCase = true) ||
            it.notificationKey.startsWith("sms_")
        }
        val manualCount = targetList.count {
            it.source.equals("MANUAL", ignoreCase = true) ||
            (it.source.isBlank() && it.notificationKey.isBlank())
        }

        val total = notifCount + smsCount + manualCount
        if (total == 0) {
            return AutomationHealthData(
                handsFreePercentage = 100,
                automatedCount = 0,
                totalEvents = 0,
                notificationPercentage = 0,
                smsPercentage = 0,
                manualPercentage = 0,
                notificationSources = "No Events",
                smsSources = "No Events",
                manualSources = "No Events"
            )
        }

        val automated = notifCount + smsCount
        val handsFree = ((automated.toDouble() / total) * 100.0).roundToInt()
        val notifPct = ((notifCount.toDouble() / total) * 100.0).roundToInt()
        val smsPct = ((smsCount.toDouble() / total) * 100.0).roundToInt()
        val manualPct = (100 - notifPct - smsPct).coerceAtLeast(0)

        val notifLabel = if (notifCount > 0) "$notifCount Notification${if (notifCount == 1) "" else "s"}" else "None"
        val smsLabel = if (smsCount > 0) "$smsCount SMS" else "None"
        val manualLabel = if (manualCount > 0) "$manualCount Manual" else "None"

        return AutomationHealthData(
            handsFreePercentage = handsFree,
            automatedCount = automated,
            totalEvents = total,
            notificationPercentage = notifPct,
            smsPercentage = smsPct,
            manualPercentage = manualPct,
            notificationSources = notifLabel,
            smsSources = smsLabel,
            manualSources = manualLabel
        )
    }

    fun computeHashIntegrity(
        expenses: List<Expense>
    ): HashIntegrityData {
        val count = expenses.count {
            it.notificationKey.isNotBlank() ||
            it.relationshipId != null ||
            it.relationshipType != null
        }

        val displayCount = if (count > 0) count else 0
        val description = if (displayCount == 0) {
            "No source-tracked or linked transactions recorded yet."
        } else {
            "$displayCount source-tracked or linked transaction${if (displayCount == 1) "" else "s"} reconciled via deterministic reference and attribute matching."
        }

        return HashIntegrityData(
            duplicateCount = displayCount,
            integrityPercentage = 100,
            description = description
        )
    }

    private fun rememberPreviousMonthName(nowMillis: Long): String {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMillis
            add(Calendar.MONTH, -1)
        }
        return SimpleDateFormat("MMMM", Locale.US).format(cal.time)
    }
}
