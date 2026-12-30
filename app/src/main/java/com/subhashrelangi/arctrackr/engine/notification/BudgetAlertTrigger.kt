package com.subhashrelangi.arctrackr.engine.notification

import com.subhashrelangi.arctrackr.data.externalActivity
import com.subhashrelangi.arctrackr.data.ExpenseDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.subhashrelangi.arctrackr.data.totalAmount
import android.content.Context
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.engine.budget.AndroidBudgetAlertNotifier
import com.subhashrelangi.arctrackr.engine.budget.BudgetAlertNotifier
import com.subhashrelangi.arctrackr.engine.budget.BudgetManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Real-time event trigger that reacts when financial transactions are committed to the database.
 * Evaluates budget envelope limits and instant daily spending thresholds.
 *
 * Guarantees:
 * - Thread-safe execution on background dispatcher.
 * - Non-blocking: failures or permission blocks never abort the transaction insert.
 * - Ignores non-debit, pending, and self-transfer transactions.
 * - Transition-based spam suppression (at most 1 instant daily limit alert per day, and
 *   transition-only alerts for budget warning/exceeded).
 */
object BudgetAlertTrigger {

    const val PREFS_ALERTS_NAME = "arctrackr_notification_alerts"
    const val KEY_LAST_DAILY_LIMIT_ALERT_DATE = "last_daily_limit_alert_date"

    /**
     * Entry point invoked immediately after an expense is inserted or confirmed in the database.
     */
    suspend fun onTransactionCommitted(
        context: Context,
        expense: Expense,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        customNotifier: BudgetAlertNotifier? = null
    ) = onTransactionsCommitted(context, listOf(expense), dispatcher, customNotifier)

    private val alertMutex = Mutex()

    suspend fun onTransactionsCommitted(
        context: Context,
        expenses: List<Expense>,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        customNotifier: BudgetAlertNotifier? = null
    ) = withContext(dispatcher) {
        if (expenses.none(::isEligibleForBudgetEvaluation)) return@withContext
        // Serialize threshold checks and the successful-delivery marker in this process.
        alertMutex.withLock {
            try {
                evaluateBatch(context, expenses, customNotifier)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Notification failures must never undo a committed transaction.
            }
        }
    }

    private suspend fun evaluateBatch(
        context: Context, expenses: List<Expense>, customNotifier: BudgetAlertNotifier?
    ) {
        val db = AppDatabase.getDatabase(context)
        val settingsRepo = NotificationSettingsRepository.getInstance(context)
        val prefs = settingsRepo.getPreferences()
        if (!prefs.isNotificationsMasterEnabled) return

        // A later message in the same capture can have linked an earlier row as a transfer.
        val committed = if (expenses.size == 1) expenses else expenses.map { it.id }
            .distinct().chunked(900).flatMap { db.expenseDao().getExpensesByIds(it) }
        val debits = committed.filter(::isEligibleForBudgetEvaluation)
        if (debits.isEmpty()) return
        val now = System.currentTimeMillis()
        val notifier = customNotifier ?: AndroidBudgetAlertNotifier(context)
        val budgetManager = BudgetManager(
            budgetDao = db.budgetDao(),
            expenseDao = db.expenseDao(),
            categoryDao = db.transactionCategoryDao(),
            alertNotifier = notifier
        )

        // 1. Evaluate Budget Envelopes & Overall Budgets
        if (prefs.isBudgetAlertsEnabled) {
            budgetManager.evaluateAllBudgets(now)
        }

        // 2. Evaluate Instant Daily Spend Limit
        val dailyLimit = prefs.dailySpendLimit
        if (dailyLimit != null && dailyLimit > 0.0) {
            checkInstantDailyLimit(context, db.expenseDao(), committed, dailyLimit, now)
        }

        // Each prompt type has one notification ID. Avoid repeated buzzes during Complete All.
        if (prefs.isAtmFollowUpEnabled) {
            debits.filter(SmartPromptEvaluator::isAtmWithdrawal).maxByOrNull { it.dateMillis }?.let {
                NotificationDeliveryHelper.deliverNotification(context, SmartPromptEvaluator.buildAtmCashPrompt(it))
            }
        }
        if (prefs.isHighValueAlertEnabled) {
            debits.maxByOrNull { it.amount }?.takeIf {
                SmartPromptEvaluator.isHighValueSpend(it, prefs.highValueThreshold)
            }?.let {
                NotificationDeliveryHelper.deliverNotification(context, SmartPromptEvaluator.buildHighValueSpendPrompt(it))
            }
        }
    }

    /**
     * Determines whether a transaction contributes to spending limits.
     * Only settled (non-pending) Debit transactions that are not internal self-transfers qualify.
     */
    fun isEligibleForBudgetEvaluation(expense: Expense): Boolean {
        if (expense.isPending) return false
        if (!expense.type.equals("Debit", ignoreCase = true)) return false
        if (TransactionRelationshipType.isInternal(expense.relationshipType)) return false
        return true
    }

    /** Compute both sides from one ledger snapshot, including any refunds approved in the batch. */
    internal suspend fun dailyLimitAlert(
        dao: ExpenseDao, committed: List<Expense>, dailyLimit: Double, now: Long
    ): DailyDigestEvaluator.NotificationPayload? {
        val (start, end) = DailyDigestEvaluator.calculateDayBounds(now)
        if (committed.none { it.dateMillis in start..end && isEligibleForBudgetEvaluation(it) }) return null

        val ids = committed.mapTo(mutableSetOf()) { it.id }
        val spending = dao.getExpensesBetween(start, end).externalActivity().filter(::isEligibleForBudgetEvaluation)
        return DailyDigestEvaluator.buildInstantDailyLimitAlert(
            totalSpentBefore = spending.filterNot { it.id in ids }.totalAmount(),
            totalSpentNow = spending.totalAmount(),
            dailyLimitAmount = dailyLimit
        )
    }

    private suspend fun checkInstantDailyLimit(
        context: Context, dao: ExpenseDao, committed: List<Expense>, dailyLimit: Double, now: Long
    ) {
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        val sp = context.getSharedPreferences(PREFS_ALERTS_NAME, Context.MODE_PRIVATE)
        if (sp.getString(KEY_LAST_DAILY_LIMIT_ALERT_DATE, null) == date) return
        val payload = dailyLimitAlert(dao, committed, dailyLimit, now) ?: return
        if (NotificationDeliveryHelper.deliverNotification(context, payload)) {
            sp.edit().putString(KEY_LAST_DAILY_LIMIT_ALERT_DATE, date).apply()
        }
    }
}
