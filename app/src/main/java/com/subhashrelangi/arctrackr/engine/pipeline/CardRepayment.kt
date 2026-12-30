package com.subhashrelangi.arctrackr.engine.pipeline

/** Account suffix and card suffix can occur together. The card is the destination of a bill payment. */
internal object CardRepayment {
    private val destination = Regex(
        """(?i)\b(?:towards?|for|to|against)\s+your\s+(?:[a-z]+\s+){0,4}credit\s+card\b"""
    )
    private val payment = Regex("""(?i)\b(?:payment|repayment|bill|dues)\b""")
    private val received = Regex("""(?i)\b(?:received|credited)\b""")
    private val paid = Regex("""(?i)\b(?:debited|paid|transferred)\b""")
    private val excluded = Regex(
        """(?i)\b(?:refund(?:ed)?|reversal|reversed|cashback|reward|purchase|spent|withdrawn|scheduled|will be|due on|reminder|minimum due|failed|declined|pending)\b"""
    )

    fun identifies(candidate: StructuredTransactionCandidate): Boolean {
        val text = candidate.rawContent ?: return false
        if (candidate.cardSuffix.isNullOrBlank() ||
            (candidate.status != null && candidate.status != TransactionStatus.SUCCESS) ||
            !destination.containsMatchIn(text) || !payment.containsMatchIn(text) ||
            excluded.containsMatchIn(text)) return false
        return when (candidate.direction) {
            TransactionDirection.DEBIT -> !candidate.accountSuffix.isNullOrBlank() && paid.containsMatchIn(text)
            TransactionDirection.CREDIT -> received.containsMatchIn(text)
            else -> false
        }
    }

    fun ledgerSuffix(candidate: StructuredTransactionCandidate): String? =
        if (candidate.direction == TransactionDirection.CREDIT && identifies(candidate)) candidate.cardSuffix
        else candidate.accountSuffix ?: candidate.cardSuffix

    fun fundingAccount(candidate: StructuredTransactionCandidate) =
        candidate.direction == TransactionDirection.DEBIT && identifies(candidate)

    fun fundingText(text: String) = destination.find(text)?.let { text.take(it.range.first) } ?: text
}
