package com.subhashrelangi.arctrackr.engine.pipeline

import com.subhashrelangi.arctrackr.data.TransactionRelationshipType

internal val StructuredTransactionCandidate.returnType: String?
    get() = if (direction != TransactionDirection.CREDIT) null else when (status) {
        TransactionStatus.REFUNDED -> TransactionRelationshipType.REFUND
        TransactionStatus.REVERSED -> TransactionRelationshipType.REVERSAL
        else -> null
    }

internal object PaymentReturn {
    private val credit = Regex("""(?i)\b(?:credited|refunded|received|processed)\b""")
    private val futureRefund = Regex(
        """(?i)\b(?:will\s+be\s+(?:refunded|credited|reversed)|would\s+be\s+(?:refunded|credited|reversed)|refund\s+(?:is\s+)?(?:expected|initiated|under\s+process|pending|processing|in\s+progress)|refund\s+(?:of\s+[^.!?;]{0,30})?will\s+be\s+(?:credited|processed|refunded)|may\s+take\s+\d+(?:-\d+)?\s*(?:working\s+|business\s+)?days|expected\s+within\s+\d+|initiated\s+by\s+merchant)\b"""
    )
    private val localUncertainBeforeVerb = Regex(
        """(?i)\b(?:will|would|may|might|expected|initiated|pending|processing|within|not yet|to be)\b"""
    )
    private val reversalCredit = Regex(
        """(?i)\bcredited\s+(?:back\s+)?(?:to|in|into)\s+(?:your\s+)?(?:a/c|account|card|wallet)\b"""
    )

    fun isFutureOrInitiated(text: String): Boolean = futureRefund.containsMatchIn(text)

    fun posted(text: String): Boolean {
        if (futureRefund.containsMatchIn(text)) return false
        val movement = credit.find(text) ?: return false
        // Only inspect the immediate local window before the movement verb (skip comma-separated conditional intros
        // like "If you had a failed txn, Rs.500 has been refunded" and adjectives like "requested refund").
        val rawPrefix = text.substring(0, movement.range.first)
        val localClause = rawPrefix.substringAfterLast(',').substringAfterLast('.').substringAfterLast(';')
        val cleaned = localClause.replace(Regex("""(?i)\brequested\s+refund\b"""), "refund")
        return !localUncertainBeforeVerb.containsMatchIn(cleaned)
    }

    fun creditedReversal(text: String) = posted(text) && reversalCredit.containsMatchIn(text)
}
