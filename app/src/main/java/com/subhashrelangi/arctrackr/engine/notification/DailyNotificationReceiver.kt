package com.subhashrelangi.arctrackr.engine.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.subhashrelangi.arctrackr.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles incoming scheduled alarms (Daily, Cash, Weekly), evaluates financial state, and posts local notifications.
 */
class DailyNotificationReceiver : BroadcastReceiver() {

    companion object {
        const val EXTRA_NAVIGATE_TO = "extra_navigate_to"
        const val EXTRA_OPEN_ADD_EXPENSE_CASH = "extra_open_add_expense_cash"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return

        // Ensure notification channels exist before posting
        NotificationChannelManager.createAllChannels(context)

        when (action) {
            DailyNotificationScheduler.ACTION_DAILY_DIGEST -> handleDailyDigest(context)
            DailyNotificationScheduler.ACTION_CASH_REMINDER -> handleCashReminder(context)
            DailyNotificationScheduler.ACTION_WEEKLY_SUMMARY -> handleWeeklySummary(context)
        }
    }

    private fun handleDailyDigest(context: Context) {
        val repo = NotificationSettingsRepository.getInstance(context)
        val prefs = repo.getPreferences()

        // Reschedule for tomorrow
        if (prefs.isNotificationsMasterEnabled && prefs.isDailyDigestEnabled) {
            DailyNotificationScheduler.scheduleDailyDigest(context, prefs.dailyDigestHour, prefs.dailyDigestMinute)
        }

        if (!prefs.isNotificationsMasterEnabled || !prefs.isDailyDigestEnabled || !NotificationDeliveryHelper.hasNotificationPermission(context)) {
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val db = AppDatabase.getDatabase(context)
                val expenses = db.expenseDao().getAllExpensesList()
                val categories = db.transactionCategoryDao().getAll()

                val summary = DailyDigestEvaluator.evaluateDailySummary(
                    expenses = expenses,
                    categories = categories,
                    dailyLimitAmount = prefs.dailySpendLimit
                )

                val todayKey = com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.yearMonthKey(System.currentTimeMillis()) +
                    "-" + java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_MONTH)
                val alertPrefs = context.getSharedPreferences(BudgetAlertTrigger.PREFS_ALERTS_NAME, Context.MODE_PRIVATE)
                if (alertPrefs.getString("last_daily_digest_date", null) != todayKey) {
                    val payload = DailyDigestEvaluator.buildDailyDigestPayload(summary)
                    if (NotificationDeliveryHelper.deliverNotification(context, payload)) {
                        alertPrefs.edit().putString("last_daily_digest_date", todayKey).apply()
                    }
                }

                // Dispatch Pending Review Digest if unreviewed transactions exist
                if (prefs.isReviewReminderEnabled) {
                    val pendingCount = db.expenseDao().getPendingExpensesList().size
                    if (pendingCount > 0) {
                        val reviewPayload = SmartPromptEvaluator.buildPendingReviewDigest(pendingCount)
                        if (reviewPayload != null) {
                            NotificationDeliveryHelper.deliverNotification(context, reviewPayload)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun handleCashReminder(context: Context) {
        val repo = NotificationSettingsRepository.getInstance(context)
        val prefs = repo.getPreferences()

        // Reschedule for tomorrow
        if (prefs.isNotificationsMasterEnabled && prefs.isCashReminderEnabled) {
            DailyNotificationScheduler.scheduleCashReminder(context, prefs.cashReminderHour, prefs.cashReminderMinute)
        }

        if (!prefs.isNotificationsMasterEnabled || !prefs.isCashReminderEnabled || !NotificationDeliveryHelper.hasNotificationPermission(context)) {
            return
        }

        val payload = DailyDigestEvaluator.buildCashReminderPayload()
        NotificationDeliveryHelper.deliverNotification(context, payload)
    }

    private fun handleWeeklySummary(context: Context) {
        val repo = NotificationSettingsRepository.getInstance(context)
        val prefs = repo.getPreferences()

        // Reschedule for next week
        if (prefs.isNotificationsMasterEnabled && prefs.isWeeklySummaryEnabled) {
            DailyNotificationScheduler.scheduleWeeklySummary(context, prefs.weeklySummaryDay, prefs.weeklySummaryHour, prefs.weeklySummaryMinute)
        }

        if (!prefs.isNotificationsMasterEnabled || !prefs.isWeeklySummaryEnabled || !NotificationDeliveryHelper.hasNotificationPermission(context)) {
            return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val db = AppDatabase.getDatabase(context)
                val expenses = db.expenseDao().getAllExpensesList()
                val categories = db.transactionCategoryDao().getAll()

                val now = System.currentTimeMillis()
                val weekBounds = com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.boundsFor(
                    com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod.CURRENT_WEEK,
                    now,
                    java.util.TimeZone.getDefault()
                )
                val weekKey = "week_${weekBounds.startMillis}"
                val alertPrefs = context.getSharedPreferences(BudgetAlertTrigger.PREFS_ALERTS_NAME, Context.MODE_PRIVATE)
                if (alertPrefs.getString("last_weekly_summary_week", null) != weekKey) {
                    val summary = WeeklySummaryEvaluator.evaluateWeeklySummary(
                        expenses = expenses,
                        categories = categories,
                        referenceTimeMillis = now
                    )
                    val payload = WeeklySummaryEvaluator.buildWeeklySummaryPayload(summary)
                    if (NotificationDeliveryHelper.deliverNotification(context, payload)) {
                        alertPrefs.edit().putString("last_weekly_summary_week", weekKey).apply()
                    }
                }
            } catch (_: Exception) {
            } finally {
                pendingResult.finish()
            }
        }
    }
}
