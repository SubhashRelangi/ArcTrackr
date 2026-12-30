package com.subhashrelangi.arctrackr.engine.pipeline

/** Evaluate only the text of the individual payment, never the other payments in its group. */
internal object PaymentFailure {
    val declined = Regex("""(?i)\bdeclined\b""")
    val failed = Regex(
        """(?i)\b(?:(?:payment|transaction) failed|failed|unsuccessful|not\s+(?:successful|(?:been\s+)?(?:debited|credited))|no\s+(?:money|amount|funds)\s+(?:(?:was|were|has been|have been)\s+)?debited)\b"""
    )

    // A failed transfer can still be followed by a real account posting or refund.
    // Keep conflicting reports for review, without treating a hypothetical debit as a posting.
    private val posting = Regex(
        """(?i)\b(?:debited|credited|refunded|refund\s+(?:received|processed)|(?:payment|transaction)\s+successful)\b"""
    )
    private val hypothetical = Regex("""(?i)\b(?:if|may|might|will|would|could|should|to be)\b[^.!?;]{0,80}$""")

    fun hasConflictingPosting(text: String): Boolean {
        val remaining = failed.replace(text, " ")
        return posting.findAll(remaining).any {
            val prefix = remaining.substring(maxOf(0, it.range.first - 90), it.range.first)
            !hypothetical.containsMatchIn(prefix)
        }
    }
}
