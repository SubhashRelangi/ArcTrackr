package com.subhashrelangi.arctrackr.engine.pipeline

/** Evaluate only the text of the individual payment, never the other payments in its group. */
internal object PaymentFailure {
    val declined = Regex("""(?i)\bdeclined\b""")
    val failed = Regex(
        """(?i)\b(?:(?:payment|transaction|txn)\s+(?:failed|cancelled|canceled|could\s+not\s+be\s+completed)|failed|unsuccessful|cancelled|canceled|could\s+not\s+be\s+completed|no\s+(?:money|amount|funds)\s+(?:(?:was|were|has been|have been)\s+)?(?:debited|deducted)|not\s+(?:successful|(?:been\s+)?(?:debited|credited|deducted)))\b"""
    )

    // Prior-attempt disclaimers (e.g. "previous attempt failed", "earlier attempt failed", "(previous attempt failed)")
    // describe an older attempt rather than contradicting a confirmed posting in the same message.
    private val priorAttemptFailure = Regex(
        """(?i)\b(?:(?:previous|earlier|prior|last)\s+(?:[A-Za-z0-9.₹,\s]{0,20})?(?:attempt|payment|transaction|txn)\s+failed|if\s+(?:you\s+)?had\s+a\s+failed\s+(?:attempt|payment|transaction|txn))\b"""
    )

    // A failed transfer can still be followed by a real account posting or refund.
    // Keep conflicting reports for review, without treating a hypothetical debit as a posting.
    private val posting = Regex(
        """(?i)\b(?:debited|credited|refunded|refund\s+(?:received|processed)|(?:payment|transaction)\s+successful)\b"""
    )
    private val hypothetical = Regex("""(?i)\b(?:if|may|might|will|would|could|should|to be)\b[^.!?;]{0,80}$""")

    fun isPriorAttemptOnly(text: String): Boolean {
        val stripped = priorAttemptFailure.replace(text, " ")
        return !failed.containsMatchIn(stripped) && !declined.containsMatchIn(stripped)
    }

    fun hasConflictingPosting(text: String): Boolean {
        val remaining = failed.replace(text, " ")
        return posting.findAll(remaining).any {
            val prefix = remaining.substring(maxOf(0, it.range.first - 90), it.range.first)
            !hypothetical.containsMatchIn(prefix)
        }
    }
}
