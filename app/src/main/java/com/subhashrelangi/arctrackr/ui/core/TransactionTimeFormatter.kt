package com.subhashrelangi.arctrackr.ui.core

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Shared timestamp presentation policy (Phase 1.7.5 / TSD-002).
 *
 * Ensures inferred midnight (date-only) is NEVER displayed as a confirmed transaction clock time,
 * while genuine explicit 00:00 midnight transactions remain visibly displayed.
 */
object TransactionTimeFormatter {

    private fun isExactMidnight(millis: Long): Boolean {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        return cal.get(Calendar.HOUR_OF_DAY) == 0 &&
            cal.get(Calendar.MINUTE) == 0 &&
            cal.get(Calendar.SECOND) == 0 &&
            cal.get(Calendar.MILLISECOND) == 0
    }

    /**
     * Compact 24h time label for Ledger rows (omits bogus 00:00 for date-only or legacy midnight).
     */
    fun compactTimeOrNull(
        dateMillis: Long,
        precisionName: String?,
        locale: Locale = Locale.US
    ): String? {
        if (dateMillis <= 0L) return null
        val prec = TimestampPrecision.fromName(precisionName)
        return when (prec) {
            TimestampPrecision.EXPLICIT_DATE_TIME ->
                SimpleDateFormat("HH:mm", locale).format(Date(dateMillis))
            TimestampPrecision.EXPLICIT_DATE_ONLY -> null
            TimestampPrecision.EXPLICIT_TIME_ONLY ->
                SimpleDateFormat("HH:mm", locale).format(Date(dateMillis))
            TimestampPrecision.RECEIPT_FALLBACK ->
                "~" + SimpleDateFormat("HH:mm", locale).format(Date(dateMillis))
            TimestampPrecision.UNKNOWN_LEGACY ->
                if (isExactMidnight(dateMillis)) null
                else SimpleDateFormat("HH:mm", locale).format(Date(dateMillis))
        }
    }

    /**
     * Date + time label for Review cards (never fabricates "12:00 AM" for date-only rows).
     */
    fun formatReviewDateTime(
        dateMillis: Long,
        precisionName: String?,
        locale: Locale = Locale.US
    ): String {
        if (dateMillis <= 0L) return ""
        val date = Date(dateMillis)
        val today = Calendar.getInstance()
        val target = Calendar.getInstance().apply { timeInMillis = dateMillis }
        val isToday = today.get(Calendar.YEAR) == target.get(Calendar.YEAR) &&
            today.get(Calendar.DAY_OF_YEAR) == target.get(Calendar.DAY_OF_YEAR)
        val datePart = if (isToday) "Today" else SimpleDateFormat("dd MMM", locale).format(date)
        val prec = TimestampPrecision.fromName(precisionName)
        return when (prec) {
            TimestampPrecision.EXPLICIT_DATE_TIME ->
                "$datePart, ${SimpleDateFormat("h:mm a", locale).format(date)}"
            TimestampPrecision.EXPLICIT_DATE_ONLY ->
                datePart
            TimestampPrecision.EXPLICIT_TIME_ONLY ->
                "$datePart (est.), ${SimpleDateFormat("h:mm a", locale).format(date)}"
            TimestampPrecision.RECEIPT_FALLBACK ->
                "$datePart, ${SimpleDateFormat("h:mm a", locale).format(date)} (rcpt)"
            TimestampPrecision.UNKNOWN_LEGACY ->
                if (isExactMidnight(dateMillis)) datePart
                else "$datePart, ${SimpleDateFormat("h:mm a", locale).format(date)}"
        }
    }

    /**
     * Hero header date/time for TransactionDetailDialog & TransactionActionSheet.
     */
    fun formatDetailDateTime(
        dateMillis: Long,
        precisionName: String?,
        includeWeekday: Boolean = true,
        includeSeconds: Boolean = false,
        locale: Locale = Locale.US
    ): String {
        if (dateMillis <= 0L) return "-"
        val date = Date(dateMillis)
        val datePattern = if (includeWeekday) "EEEE, MMM dd, yyyy" else "MMM dd, yyyy"
        val timePattern = if (includeSeconds) "hh:mm:ss a" else "hh:mm a"
        val dateStr = SimpleDateFormat(datePattern, locale).format(date)
        val prec = TimestampPrecision.fromName(precisionName)
        return when (prec) {
            TimestampPrecision.EXPLICIT_DATE_TIME ->
                "$dateStr • ${SimpleDateFormat(timePattern, locale).format(date)}"
            TimestampPrecision.EXPLICIT_DATE_ONLY ->
                "$dateStr • Time not provided"
            TimestampPrecision.EXPLICIT_TIME_ONLY ->
                "$dateStr (est.) • ${SimpleDateFormat(timePattern, locale).format(date)}"
            TimestampPrecision.RECEIPT_FALLBACK ->
                "$dateStr • ${SimpleDateFormat(timePattern, locale).format(date)} (receipt)"
            TimestampPrecision.UNKNOWN_LEGACY ->
                if (isExactMidnight(dateMillis)) "$dateStr • Time unknown"
                else "$dateStr • ${SimpleDateFormat(timePattern, locale).format(date)}"
        }
    }

    fun formatSubtitle(expense: Expense, categoryName: String, accountBadge: String): String {
        val time = compactTimeOrNull(expense.dateMillis, expense.timestampPrecision)
        return if (time != null) "$categoryName • $time • $accountBadge"
        else "$categoryName • $accountBadge"
    }
}
