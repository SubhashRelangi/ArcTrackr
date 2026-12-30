package com.subhashrelangi.arctrackr.engine.pipeline

import com.subhashrelangi.arctrackr.data.TransactionRelationshipType

internal val StructuredTransactionCandidate.returnType: String?
    get() = if (direction != TransactionDirection.CREDIT) null else when (status) {
        TransactionStatus.REFUNDED -> TransactionRelationshipType.REFUND
        TransactionStatus.REVERSED -> TransactionRelationshipType.REVERSAL
        else -> null
    }

internal object PaymentReturn {
    private val credit = Regex("""(?i)\b(?:credited|refunded|received)\b""")
    private val uncertain = Regex(
        """(?i)\b(?:if|will|would|may|expected|initiated|requested|pending|processing|within|not yet|to be|failed|declined)\b"""
    )
    private val reversalCredit = Regex(
        """(?i)\bcredited\s+(?:back\s+)?(?:to|in|into)\s+(?:your\s+)?(?:a/c|account|card|wallet)\b"""
    )

    fun posted(text: String): Boolean {
        val movement = credit.find(text) ?: return false
        // A fraud-reporting footer such as "If not you, call..." follows many posted credits.
        return !uncertain.containsMatchIn(text.substring(0, movement.range.first))
    }
    fun creditedReversal(text: String) = posted(text) && reversalCredit.containsMatchIn(text)
}
