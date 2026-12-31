package com.subhashrelangi.arctrackr.engine.persistence

import com.subhashrelangi.arctrackr.data.*
import com.subhashrelangi.arctrackr.engine.pipeline.PaymentReturn
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDeduplicator
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionRecord
import java.util.Calendar
import java.util.UUID

/** Called inside withLedgerTransaction. Only structured references can identify an original debit. */
internal object PaymentReturnLinker {
    fun references(candidate: StructuredTransactionCandidate) =
        TransactionDeduplicator.extractReferenceSet(candidate).filter { it.length >= 9 && it.any(Char::isDigit) }

    fun original(
        candidate: StructuredTransactionCandidate,
        expenses: List<Expense>,
        records: List<TransactionRecord>
    ): Expense? {
        val refs = references(candidate)
        if (refs.isEmpty()) return null
        val matchingIds = records.flatMap { it.evidence }.filter { event ->
            listOfNotNull(event.referenceId, event.upiTransactionId, event.utr, event.rrn).any { it in refs }
        }.mapTo(mutableSetOf()) { it.expenseId }
        val purchase = expenses.singleOrNull {
            it.id in matchingIds && !it.isPending && it.type.equals("Debit", true) && it.source != "MANUAL" &&
                (it.relationshipType == null || it.relationshipType == TransactionRelationshipType.PURCHASE)
        } ?: return null
        val bank = records.firstOrNull { row -> row.evidence.any { it.expenseId == purchase.id } }?.bank
        if (bank != null && candidate.bank != null && !bank.equals(candidate.bank, ignoreCase = true)) return null
        return purchase
    }

    private fun startOfDayMillis(millis: Long): Long =
        Calendar.getInstance().apply {
            timeInMillis = millis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    suspend fun link(credit: Expense, purchase: Expense?, candidate: StructuredTransactionCandidate, dao: ExpenseDao): Expense {
        val review = credit.copy(isPending = true)
        if (purchase == null || credit.isPending || !PaymentReturn.posted(candidate.rawContent.orEmpty())) return review
        // A date-only refund SMS on the same day as a timed purchase has inferred 00:00:00;
        // compare calendar days when either side lacks an explicit clock time (TSD-006).
        val eitherDateOnly = credit.timestampPrecision == TimestampPrecision.EXPLICIT_DATE_ONLY.name ||
            purchase.timestampPrecision == TimestampPrecision.EXPLICIT_DATE_ONLY.name
        val orderInvalid = if (eitherDateOnly) {
            startOfDayMillis(purchase.dateMillis) > startOfDayMillis(credit.dateMillis)
        } else {
            purchase.dateMillis > credit.dateMillis
        }
        if (orderInvalid) return review
        if (purchase.accountId != null && credit.accountId != null && purchase.accountId != credit.accountId) return review
        if (purchase.accountSuffix != null && credit.accountSuffix != null &&
            purchase.accountSuffix != credit.accountSuffix) return review
        val group = purchase.relationshipId ?: UUID.randomUUID().toString()
        val remaining = purchase.decimalAmount() - dao.getExpensesByRelationshipId(group)
            .filter { it.isPaymentReturn && !it.isPending }.sumOf { it.decimalAmount() }
        if (credit.decimalAmount() > remaining) return review

        if (purchase.relationshipId == null) {
            check(dao.update(purchase.copy(
                relationshipType = TransactionRelationshipType.PURCHASE,
                relationshipId = group
            )) == 1)
        }
        return credit.copy(
            relationshipId = group,
            merchant = purchase.merchant,
            categoryId = purchase.categoryId,
            categorySource = purchase.categorySource,
            tag = purchase.tag,
            accountId = purchase.accountId ?: credit.accountId,
            accountSuffix = purchase.accountSuffix ?: credit.accountSuffix
        )
    }
}
