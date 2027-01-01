package com.subhashrelangi.arctrackr.engine.finance

import java.util.Calendar
import java.util.TimeZone

/**
 * Shared accounting period definitions for ArcTrackr.
 *
 * Uses half-open bounds [startMillis, endMillisExclusive) so midnight boundaries
 * (`00:00:00.000` vs `23:59:59.999`) are unambiguous across all consumers.
 */
enum class FinancialPeriod {
    TODAY,
    YESTERDAY,
    CURRENT_WEEK,
    PREVIOUS_WEEK,
    CURRENT_MONTH,
    PREVIOUS_MONTH,
    SELECTED_MONTH,
    LAST_7_DAYS,
    LAST_30_DAYS,
    LAST_3_MONTHS,
    CURRENT_YEAR,
    CUSTOM,
    ALL_TIME
}

/**
 * Half-open instant interval [startMillis, endMillisExclusive).
 * For Room SQL `BETWEEN`, use [endInclusiveMillis].
 */
data class DateBounds(
    val startMillis: Long,
    val endMillisExclusive: Long,
    val timeZoneId: String = FinancialPeriodEngine.DEFAULT_TIMEZONE_ID
) {
    val endInclusiveMillis: Long
        get() = if (endMillisExclusive == Long.MAX_VALUE) Long.MAX_VALUE else endMillisExclusive - 1L

    fun contains(timestampMillis: Long): Boolean =
        timestampMillis >= startMillis &&
            (endMillisExclusive == Long.MAX_VALUE || timestampMillis < endMillisExclusive)
}

object FinancialPeriodEngine {
    const val DEFAULT_TIMEZONE_ID: String = "Asia/Kolkata"

    fun defaultTimeZone(): TimeZone = TimeZone.getTimeZone(DEFAULT_TIMEZONE_ID)

    private fun calendarAt(millis: Long, timeZone: TimeZone, firstDayOfWeek: Int = Calendar.MONDAY): Calendar =
        Calendar.getInstance(timeZone).apply {
            this.firstDayOfWeek = firstDayOfWeek
            timeInMillis = millis
        }

    private fun Calendar.truncateToStartOfDay(): Calendar = apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    /**
     * Parses a `"yyyy-MM"` key (e.g., `"2026-12"`) into half-open month bounds in [timeZone].
     * Returns null if [yearMonthKey] is malformed.
     */
    fun monthBounds(
        yearMonthKey: String,
        timeZone: TimeZone = defaultTimeZone()
    ): DateBounds? {
        val parts = yearMonthKey.split("-")
        if (parts.size != 2) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        if (month !in 1..12) return null
        val cal = Calendar.getInstance(timeZone).apply {
            clear()
            set(year, month - 1, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        return DateBounds(start, cal.timeInMillis, timeZone.id)
    }

    /**
     * Computes `"yyyy-MM"` accounting month key for [timestampMillis] in [timeZone].
     */
    fun yearMonthKey(timestampMillis: Long, timeZone: TimeZone = defaultTimeZone()): String {
        val cal = calendarAt(timestampMillis, timeZone)
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        return String.format(java.util.Locale.US, "%04d-%02d", y, m)
    }

    /**
     * Computes unambiguous half-open [DateBounds] for [period].
     *
     * Note: Preserves explicit `firstDayOfWeek` on the Calendar instance before setting
     * `DAY_OF_WEEK`, avoiding the `en_US` Sunday forward-jump bug (FIN-025).
     */
    fun boundsFor(
        period: FinancialPeriod,
        referenceTimeMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = defaultTimeZone(),
        selectedMonthKey: String? = null,
        customStartMillis: Long? = null,
        customEndMillis: Long? = null,
        firstDayOfWeek: Int = Calendar.MONDAY
    ): DateBounds {
        return when (period) {
            FinancialPeriod.ALL_TIME -> DateBounds(0L, Long.MAX_VALUE, timeZone.id)
            FinancialPeriod.TODAY -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).truncateToStartOfDay()
                val start = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, 1)
                DateBounds(start, cal.timeInMillis, timeZone.id)
            }
            FinancialPeriod.YESTERDAY -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).truncateToStartOfDay()
                val end = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, -1)
                DateBounds(cal.timeInMillis, end, timeZone.id)
            }
            FinancialPeriod.CURRENT_WEEK -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).truncateToStartOfDay()
                val dow = cal.get(Calendar.DAY_OF_WEEK)
                val diff = (dow - firstDayOfWeek + 7) % 7
                cal.add(Calendar.DAY_OF_YEAR, -diff)
                val start = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, 7)
                DateBounds(start, cal.timeInMillis, timeZone.id)
            }
            FinancialPeriod.PREVIOUS_WEEK -> {
                val cur = boundsFor(FinancialPeriod.CURRENT_WEEK, referenceTimeMillis, timeZone, firstDayOfWeek = firstDayOfWeek)
                val cal = calendarAt(cur.startMillis, timeZone, firstDayOfWeek)
                cal.add(Calendar.DAY_OF_YEAR, -7)
                DateBounds(cal.timeInMillis, cur.startMillis, timeZone.id)
            }
            FinancialPeriod.CURRENT_MONTH -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).apply {
                    set(Calendar.DAY_OF_MONTH, 1)
                }.truncateToStartOfDay()
                val start = cal.timeInMillis
                cal.add(Calendar.MONTH, 1)
                DateBounds(start, cal.timeInMillis, timeZone.id)
            }
            FinancialPeriod.PREVIOUS_MONTH -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).apply {
                    set(Calendar.DAY_OF_MONTH, 1)
                }.truncateToStartOfDay()
                val end = cal.timeInMillis
                cal.add(Calendar.MONTH, -1)
                DateBounds(cal.timeInMillis, end, timeZone.id)
            }
            FinancialPeriod.SELECTED_MONTH -> {
                if (!selectedMonthKey.isNullOrBlank()) {
                    monthBounds(selectedMonthKey, timeZone)
                        ?: boundsFor(FinancialPeriod.CURRENT_MONTH, referenceTimeMillis, timeZone, firstDayOfWeek = firstDayOfWeek)
                } else {
                    boundsFor(FinancialPeriod.CURRENT_MONTH, referenceTimeMillis, timeZone, firstDayOfWeek = firstDayOfWeek)
                }
            }
            FinancialPeriod.LAST_7_DAYS -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).truncateToStartOfDay()
                cal.add(Calendar.DAY_OF_YEAR, 1)
                val end = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, -7)
                DateBounds(cal.timeInMillis, end, timeZone.id)
            }
            FinancialPeriod.LAST_30_DAYS -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).truncateToStartOfDay()
                cal.add(Calendar.DAY_OF_YEAR, 1)
                val end = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, -30)
                DateBounds(cal.timeInMillis, end, timeZone.id)
            }
            FinancialPeriod.LAST_3_MONTHS -> {
                val endCal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).apply {
                    set(Calendar.DAY_OF_MONTH, 1)
                }.truncateToStartOfDay()
                endCal.add(Calendar.MONTH, 1)
                val end = endCal.timeInMillis
                val startCal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).apply {
                    set(Calendar.DAY_OF_MONTH, 1)
                    add(Calendar.MONTH, -2)
                }.truncateToStartOfDay()
                DateBounds(startCal.timeInMillis, end, timeZone.id)
            }
            FinancialPeriod.CURRENT_YEAR -> {
                val cal = calendarAt(referenceTimeMillis, timeZone, firstDayOfWeek).apply {
                    set(Calendar.MONTH, Calendar.JANUARY)
                    set(Calendar.DAY_OF_MONTH, 1)
                }.truncateToStartOfDay()
                val start = cal.timeInMillis
                cal.add(Calendar.YEAR, 1)
                DateBounds(start, cal.timeInMillis, timeZone.id)
            }
            FinancialPeriod.CUSTOM -> {
                val rawStart = customStartMillis ?: 0L
                val rawEnd = customEndMillis ?: Long.MAX_VALUE
                val low = minOf(rawStart, rawEnd)
                val high = maxOf(rawStart, rawEnd)
                val start = if (low <= 0L) 0L else calendarAt(low, timeZone, firstDayOfWeek).truncateToStartOfDay().timeInMillis
                val endExclusive = if (high == Long.MAX_VALUE) {
                    Long.MAX_VALUE
                } else {
                    calendarAt(high, timeZone, firstDayOfWeek).truncateToStartOfDay().apply {
                        add(Calendar.DAY_OF_YEAR, 1)
                    }.timeInMillis
                }
                DateBounds(start, endExclusive, timeZone.id)
            }
        }
    }

    /**
     * Future-compatible April–March Indian Financial Year bounds (UI deferred).
     */
    fun financialYearBounds(
        referenceTimeMillis: Long = System.currentTimeMillis(),
        timeZone: TimeZone = defaultTimeZone()
    ): DateBounds {
        val cal = calendarAt(referenceTimeMillis, timeZone)
        val startYear = if (cal.get(Calendar.MONTH) >= Calendar.APRIL) cal.get(Calendar.YEAR) else cal.get(Calendar.YEAR) - 1
        val startCal = Calendar.getInstance(timeZone).apply {
            clear()
            set(startYear, Calendar.APRIL, 1, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val start = startCal.timeInMillis
        startCal.add(Calendar.YEAR, 1)
        return DateBounds(start, startCal.timeInMillis, timeZone.id)
    }
}
