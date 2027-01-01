package com.subhashrelangi.arctrackr.engine.budget

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.subhashrelangi.arctrackr.MainActivity
import com.subhashrelangi.arctrackr.R
import com.subhashrelangi.arctrackr.data.Budget
import com.subhashrelangi.arctrackr.data.BudgetProgress
import com.subhashrelangi.arctrackr.engine.notification.NotificationChannelManager
import com.subhashrelangi.arctrackr.engine.notification.NotificationDeliveryHelper
import java.text.NumberFormat
import java.util.Locale

/**
 * Interface abstraction for delivering budget alert notifications.
 * Allows pure, zero-dependency testing in JVM environments.
 */
interface BudgetAlertNotifier {
    fun sendWarningAlert(budget: Budget, progress: BudgetProgress): Boolean
    fun sendExceededAlert(budget: Budget, progress: BudgetProgress): Boolean
}

/**
 * Android system notification delivery implementation for Budget Alerts.
 *
 * Guarantees:
 * - Creates and manages dedicated "budget_alerts" notification channel.
 * - Safely handles missing POST_NOTIFICATIONS permission without crashing.
 * - Respects system notifications disabled state.
 * - Deep links directly to the Budgets dashboard upon tap.
 * - Completely decoupled from live transaction listener.
 */
class AndroidBudgetAlertNotifier(
    private val context: Context
) : BudgetAlertNotifier {

    companion object {
        const val CHANNEL_ID = NotificationChannelManager.CHANNEL_BUDGET_ALERTS
        const val CHANNEL_NAME = "Budget Alerts"
        const val CHANNEL_DESC = "Notifications when your spending approaches or exceeds your configured budget limits."
    }

    private val currencyFormatter by lazy {
        NumberFormat.getCurrencyInstance(Locale("en", "IN")).apply {
            maximumFractionDigits = 0
            minimumFractionDigits = 0
        }
    }

    init {
        NotificationChannelManager.createAllChannels(context)
    }

    private fun hasNotificationPermission(): Boolean {
        return NotificationDeliveryHelper.hasNotificationPermission(context)
    }

    override fun sendWarningAlert(budget: Budget, progress: BudgetProgress): Boolean {
        if (NotificationDeliveryHelper.checkDeliveryStatus(context, CHANNEL_ID) !=
            com.subhashrelangi.arctrackr.engine.notification.NotificationDeliveryStatus.POSTED
        ) return false

        try {
            val isLimitReached = progress.limitState == com.subhashrelangi.arctrackr.data.BudgetLimitState.LIMIT_REACHED
            val title = if (isLimitReached) "Budget Reached: ${budget.name}" else "Budget Warning: ${budget.name}"
            val spentFmt = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(progress.spentPaise)
            val limitFmt = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(progress.limitPaise)
            val text = if (isLimitReached) {
                "You've reached your budget limit of $limitFmt (Spent: $spentFmt, Remaining: ₹0, Overspent: ₹0)."
            } else {
                "You've spent $spentFmt of $limitFmt (${String.format(Locale.US, "%.0f", progress.percentageUsed)}%)."
            }

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_NAVIGATE_TO, "Budgets")
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                budget.id.hashCode(),
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            return NotificationDeliveryHelper.postNotification(context, budget.id.hashCode(), notification)
        } catch (e: Exception) {
            return false
        }
    }

    override fun sendExceededAlert(budget: Budget, progress: BudgetProgress): Boolean {
        if (NotificationDeliveryHelper.checkDeliveryStatus(context, CHANNEL_ID) !=
            com.subhashrelangi.arctrackr.engine.notification.NotificationDeliveryStatus.POSTED
        ) return false

        try {
            val title = if (progress.overspentPaise > 0L) "Budget Exceeded: ${budget.name}" else "Budget Reached: ${budget.name}"
            val spentFmt = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(progress.spentPaise)
            val limitFmt = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(progress.limitPaise)
            val overFmt = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(progress.overspentPaise)
            val text = if (progress.overspentPaise > 0L) {
                "Alert! Over budget by $overFmt (Spent: $spentFmt of $limitFmt)."
            } else {
                "Alert! You've reached your budget limit of $limitFmt (Spent: $spentFmt)."
            }

            val tapIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_NAVIGATE_TO, "Budgets")
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                budget.id.hashCode() + 1,
                tapIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .build()

            return NotificationDeliveryHelper.postNotification(context, budget.id.hashCode() + 1, notification)
        } catch (e: Exception) {
            return false
        }
    }
}
