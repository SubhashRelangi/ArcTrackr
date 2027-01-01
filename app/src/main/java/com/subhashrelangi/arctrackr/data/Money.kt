package com.subhashrelangi.arctrackr.data

import java.math.BigDecimal

/** Leave legacy sub-paise and out-of-range values intact rather than rounding them. */
fun Double.toPaiseOrNull(): Long? {
    if (!isFinite()) return null
    return try {
        BigDecimal.valueOf(this).movePointRight(2).longValueExact()
    } catch (_: ArithmeticException) {
        null
    }
}

fun Expense.decimalAmount(): BigDecimal =
    amountMinor?.let { BigDecimal.valueOf(it, 2) } ?: BigDecimal.valueOf(amount)

fun Iterable<Expense>.totalAmount(): Double = sumOf { it.decimalAmount() }.toDouble()

fun Double.minusMoney(other: Double): Double =
    BigDecimal.valueOf(this).subtract(BigDecimal.valueOf(other)).toDouble()

val Expense.isPaymentReturn: Boolean
    get() = type.equals("Credit", true) && TransactionRelationshipType.isReturn(relationshipType)

/** Reporting only. Keep the ledger credit positive and recognize the offset on its posting date. */
fun Expense.forSpendingReport(): Expense =
    if (!isPending && isPaymentReturn) copy(type = "Debit", amount = -amount) else this

val Expense.isInternalMovement: Boolean
    get() = TransactionRelationshipType.isInternal(relationshipType) || type.equals("Transfer", ignoreCase = true)

fun Iterable<Expense>.externalActivity(): List<Expense> =
    filterNot { it.isInternalMovement }.map { it.forSpendingReport() }
