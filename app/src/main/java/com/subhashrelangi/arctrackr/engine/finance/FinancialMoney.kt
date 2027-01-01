package com.subhashrelangi.arctrackr.engine.finance

import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.decimalAmount
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/**
 * Authoritative INR monetary precision and shared formatting utilities (Phase 1.9.3, FIN-029, FIN-031).
 *
 * Policy:
 * - 1 INR = 100 paise (exact integer minor units where representable).
 * - Preserves `amountMinor` when consistent with `amount`, else falls back to `BigDecimal.valueOf(amount)`.
 * - Always formats with Indian digit grouping (`en_IN`).
 * - Always preserves paise whenever non-zero (`₹0.01`, `₹0.10`, `₹0.99`, `₹1.01`, `₹85.75`, `₹1,409.50`).
 * - Never uses `.substringBefore(".")` truncation or `roundToInt()` Int overflow.
 */
object FinancialMoney {
    private val IN_LOCALE = Locale("en", "IN")

    /**
     * Converts an [Expense] to exact integer paise if finite and representable with <= 2 decimals,
     * otherwise returns `null` (caller may use [decimalAmount]).
     */
    fun toPaiseOrNull(expense: Expense): Long? {
        val minor = expense.amountMinor
        if (minor != null) return minor
        if (!expense.amount.isFinite()) return null
        return try {
            BigDecimal.valueOf(expense.amount).movePointRight(2).longValueExact()
        } catch (_: ArithmeticException) {
            null
        }
    }

    /**
     * Returns exact integer paise using `BigDecimal` rounding ONLY when legacy sub-paise rows exist.
     * Prefer [BigDecimal] accumulation via [expense.decimalAmount()] when summing mixed legacy rows.
     */
    fun toRoundedPaise(amount: Double): Long {
        if (!amount.isFinite()) return 0L
        return BigDecimal.valueOf(amount)
            .movePointRight(2)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
    }

    fun formatPaise(
        paise: Long,
        showPlusSign: Boolean = false,
        alwaysShowPaise: Boolean = false
    ): String {
        val decimal = BigDecimal.valueOf(paise, 2)
        return formatDecimal(decimal, showPlusSign = showPlusSign, alwaysShowPaise = alwaysShowPaise)
    }

    fun formatAmount(
        amount: Double,
        showPlusSign: Boolean = false,
        alwaysShowPaise: Boolean = false
    ): String {
        if (!amount.isFinite()) return "₹0"
        return formatDecimal(BigDecimal.valueOf(amount), showPlusSign = showPlusSign, alwaysShowPaise = alwaysShowPaise)
    }

    fun formatDecimal(
        value: BigDecimal,
        showPlusSign: Boolean = false,
        alwaysShowPaise: Boolean = false
    ): String {
        val normalized = value.setScale(2, RoundingMode.HALF_UP)
        val isNegative = normalized.signum() < 0
        val isPositive = normalized.signum() > 0
        val absValue = normalized.abs()
        val hasPaise = absValue.remainder(BigDecimal.ONE).signum() != 0
        val fractionDigits = if (alwaysShowPaise || hasPaise) 2 else 0

        val plain = absValue.toPlainString()
        val dotIndex = plain.indexOf('.')
        val rawInt = if (dotIndex >= 0) plain.substring(0, dotIndex) else plain
        val rawFrac = if (dotIndex >= 0) plain.substring(dotIndex + 1) else ""
        val groupedInt = formatIndianInteger(rawInt)
        val formatted = if (fractionDigits > 0) {
            val frac = rawFrac.padEnd(fractionDigits, '0').take(fractionDigits)
            "$groupedInt.$frac"
        } else {
            groupedInt
        }
        val sign = when {
            isNegative -> "-"
            isPositive && showPlusSign -> "+"
            else -> ""
        }
        return "${sign}₹$formatted"
    }

    /**
     * Deterministic Indian digit grouping (3 digits at right, then groups of 2).
     * Avoids OpenJDK/Android `Locale("en", "IN")` falling back to 3-3-3 US grouping.
     */
    private fun formatIndianInteger(digits: String): String {
        if (digits.length <= 3) return digits
        val lastThree = digits.takeLast(3)
        val rest = digits.dropLast(3)
        val sb = StringBuilder()
        var count = 0
        for (i in rest.length - 1 downTo 0) {
            if (count > 0 && count % 2 == 0) sb.append(',')
            sb.append(rest[i])
            count++
        }
        return "${sb.reverse()},$lastThree"
    }

    /**
     * Approved Policy C: preserves signed net spending internally while presenting
     * negative net spending clearly as `"Net refund ₹X"` instead of clamping to zero.
     */
    fun formatNetSpendingLabel(netSpendingPaise: Long, alwaysShowPaise: Boolean = false): String =
        if (netSpendingPaise < 0L) {
            "Net refund ${formatPaise(-netSpendingPaise, showPlusSign = false, alwaysShowPaise = alwaysShowPaise)}"
        } else {
            formatPaise(netSpendingPaise, showPlusSign = false, alwaysShowPaise = alwaysShowPaise)
        }
}
