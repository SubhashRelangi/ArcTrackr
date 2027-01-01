package com.subhashrelangi.arctrackr.engine.account


/**
 * Types of financial instruments identified from SMS messages (Step 3).
 */
enum class InstrumentType {
    BANK_ACCOUNT,
    CARD,
    WALLET,
    CASH,
    UNKNOWN
}

/**
 * Qualitative confidence level for account/institution identification (Step 3).
 *
 * Explicitly separate from transaction confidence.
 */
enum class IdentityConfidence {
    HIGH,
    MEDIUM,
    LOW,
    UNKNOWN
}

/**
 * Strongly typed provenance for institution/bank resolution (Phase 1.10.2 Batch 1).
 * In-memory only — no Room schema impact.
 */
enum class BankEvidenceKind {
    NONE,
    BODY_AND_SENDER,
    BODY_SIGNATURE,
    BODY_OWNER_CLAUSE,
    SENDER_HEADER,
    CANDIDATE_BANK,
    CANDIDATE_BANK_CUSTOM,
    BODY_EXPLICIT,
    CONFLICT_BODY,
    CONFLICT_BODY_SENDER,
    CONFLICT_AMBIGUOUS,
    WALLET_BODY_INFERRED,
    USER_CONFIRMED;

    val isStrongOwnerEvidence: Boolean
        get() = this == BODY_AND_SENDER ||
            this == BODY_SIGNATURE ||
            this == BODY_OWNER_CLAUSE ||
            this == SENDER_HEADER ||
            this == CANDIDATE_BANK ||
            this == CANDIDATE_BANK_CUSTOM ||
            this == USER_CONFIRMED

    val isConflict: Boolean
        get() = this == CONFLICT_BODY ||
            this == CONFLICT_BODY_SENDER ||
            this == CONFLICT_AMBIGUOUS

    companion object {
        fun fromSourceToken(token: String?): BankEvidenceKind = when (token?.trim()?.uppercase()) {
            "BODY_AND_SENDER" -> BODY_AND_SENDER
            "BODY_SIGNATURE" -> BODY_SIGNATURE
            "BODY_OWNER_CLAUSE" -> BODY_OWNER_CLAUSE
            "SENDER_HEADER" -> SENDER_HEADER
            "CANDIDATE_BANK" -> CANDIDATE_BANK
            "CANDIDATE_BANK_CUSTOM" -> CANDIDATE_BANK_CUSTOM
            "BODY_EXPLICIT" -> BODY_EXPLICIT
            "CONFLICT_BODY" -> CONFLICT_BODY
            "CONFLICT_BODY_SENDER" -> CONFLICT_BODY_SENDER
            "CONFLICT_AMBIGUOUS" -> CONFLICT_AMBIGUOUS
            "USER_CONFIRMED" -> USER_CONFIRMED
            else -> NONE
        }
    }
}

/**
 * Strongly typed provenance for account/card suffix resolution (Phase 1.10.2 Batch 1).
 * In-memory only — no Room schema impact.
 */
enum class SuffixEvidenceKind {
    NONE,
    CARD_PAYMENT_FUNDING_ACCOUNT,
    CANDIDATE_CARD,
    BODY_CARD,
    OWNER_ACCOUNT_CLAUSE,
    BODY_ACCOUNT,
    CANDIDATE_ACCOUNT,
    BODY_MASKED_ACCOUNT,
    SUFFIX_AMBIGUOUS,
    COUNTERPARTY_ONLY,
    UNIDENTIFIED_REVIEW;

    val isUnsafe: Boolean
        get() = this == SUFFIX_AMBIGUOUS || this == COUNTERPARTY_ONLY

    companion object {
        fun fromSourceToken(token: String?): SuffixEvidenceKind = when (token?.trim()?.uppercase()) {
            "CARD_PAYMENT_FUNDING_ACCOUNT" -> CARD_PAYMENT_FUNDING_ACCOUNT
            "CANDIDATE_CARD" -> CANDIDATE_CARD
            "BODY_CARD" -> BODY_CARD
            "OWNER_ACCOUNT_CLAUSE" -> OWNER_ACCOUNT_CLAUSE
            "BODY_ACCOUNT" -> BODY_ACCOUNT
            "CANDIDATE_ACCOUNT" -> CANDIDATE_ACCOUNT
            "BODY_MASKED_ACCOUNT" -> BODY_MASKED_ACCOUNT
            "SUFFIX_AMBIGUOUS" -> SUFFIX_AMBIGUOUS
            "COUNTERPARTY_ONLY" -> COUNTERPARTY_ONLY
            "UNIDENTIFIED_REVIEW" -> UNIDENTIFIED_REVIEW
            else -> NONE
        }
    }
}

/**
 * Represents the extracted bank/institution and account/instrument identity (Step 3).
 *
 * This is non-destructive metadata attached to a validated transaction candidate.
 * It is NEVER a strict requirement for transaction validity: unknown bank and/or unknown
 * account transactions remain fully valid. Full account numbers are never retained.
 */
data class FinancialAccountIdentity(
    val institutionId: String? = null,
    val institutionName: String? = null,
    val accountSuffix: String? = null,
    val cardSuffix: String? = null,
    val instrumentType: InstrumentType = InstrumentType.UNKNOWN,
    val confidence: IdentityConfidence = IdentityConfidence.UNKNOWN,
    val evidenceSource: String? = null,
    val bankEvidence: BankEvidenceKind = BankEvidenceKind.NONE,
    val suffixEvidence: SuffixEvidenceKind = SuffixEvidenceKind.NONE,
    val hasInstitutionConflict: Boolean = false,
    val hasSuffixAmbiguity: Boolean = false,
    val isCounterpartyOnly: Boolean = false,
    val isSmsInferredWallet: Boolean = false
) {
    val isComplete: Boolean
        get() = when (instrumentType) {
            InstrumentType.WALLET -> !institutionName.isNullOrBlank() || !institutionId.isNullOrBlank()
            InstrumentType.CASH -> true
            else -> !institutionName.isNullOrBlank() && (!accountSuffix.isNullOrBlank() || !cardSuffix.isNullOrBlank())
        }

    val isPartiallyIdentified: Boolean
        get() = when (instrumentType) {
            InstrumentType.WALLET -> !institutionName.isNullOrBlank() || !institutionId.isNullOrBlank()
            InstrumentType.CASH -> true
            else -> !institutionName.isNullOrBlank() || !accountSuffix.isNullOrBlank() || !cardSuffix.isNullOrBlank()
        }

    /**
     * Resolves strongly typed [BankEvidenceKind], falling back to parsing legacy [evidenceSource]
     * strictly when constructed without explicit typed provenance.
     */
    fun effectiveBankEvidence(): BankEvidenceKind {
        if (bankEvidence != BankEvidenceKind.NONE) return bankEvidence
        val src = evidenceSource ?: return BankEvidenceKind.NONE
        if (src.contains("body_tx_inferred")) return BankEvidenceKind.WALLET_BODY_INFERRED
        val bankToken = src.split(';').firstOrNull { it.startsWith("bank=") }?.substringAfter("bank=")
        return when {
            bankToken != null -> BankEvidenceKind.fromSourceToken(bankToken)
            src.contains("CONFLICT") -> BankEvidenceKind.CONFLICT_AMBIGUOUS
            else -> BankEvidenceKind.NONE
        }
    }

    /**
     * Resolves strongly typed [SuffixEvidenceKind], falling back to parsing legacy [evidenceSource]
     * strictly when constructed without explicit typed provenance.
     */
    fun effectiveSuffixEvidence(): SuffixEvidenceKind {
        if (suffixEvidence != SuffixEvidenceKind.NONE) return suffixEvidence
        val src = evidenceSource ?: return SuffixEvidenceKind.NONE
        val suffixToken = src.split(';').firstOrNull { it.startsWith("suffix=") }?.substringAfter("suffix=")
        return SuffixEvidenceKind.fromSourceToken(suffixToken)
    }

    fun hasConflictFlag(): Boolean =
        hasInstitutionConflict || effectiveBankEvidence().isConflict

    fun hasAmbiguousSuffixFlag(): Boolean =
        hasSuffixAmbiguity || effectiveSuffixEvidence() == SuffixEvidenceKind.SUFFIX_AMBIGUOUS

    fun hasCounterpartyOnlyFlag(): Boolean =
        isCounterpartyOnly || effectiveSuffixEvidence() == SuffixEvidenceKind.COUNTERPARTY_ONLY

    fun hasUnconfirmedWalletFlag(): Boolean =
        instrumentType == InstrumentType.WALLET &&
            (isSmsInferredWallet ||
                effectiveBankEvidence() == BankEvidenceKind.WALLET_BODY_INFERRED ||
                confidence != IdentityConfidence.HIGH)

    /**
     * User-facing display label.
     *
     * Examples:
     * - "HDFC Bank ••••4381"
     * - "HDFC Bank Card ••••1234"
     * - "PhonePe Wallet"
     * - "Liquid Cash"
     * - "HDFC Bank (Account: Unknown)"
     * - "Unknown Bank ••••4381"
     * - "Unidentified Account"
     */
    fun getDisplayName(): String {
        return when (instrumentType) {
            InstrumentType.WALLET -> institutionName ?: "Digital Wallet"
            InstrumentType.CASH -> institutionName ?: "Liquid Cash"
            else -> {
                val inst = institutionName
                val suffix = when {
                    !accountSuffix.isNullOrBlank() -> "••••$accountSuffix"
                    !cardSuffix.isNullOrBlank() -> "Card ••••$cardSuffix"
                    else -> null
                }

                when {
                    inst != null && suffix != null -> "$inst $suffix"
                    inst != null -> "$inst (Account: Unknown)"
                    suffix != null -> "Unknown Bank $suffix"
                    else -> "Unidentified Account"
                }
            }
        }
    }
}

/**
 * In-memory representation of a stable group of transactions belonging to a single
 * financial account or instrument (Step 4).
 *
 * Created only during the scan phase; strictly in-memory with ZERO Room database persistence.
 */
data class FinancialAccountGroup(
    val groupId: String,
    val identity: FinancialAccountIdentity,
    val transactions: List<ScannedTransactionItem>,
    val transactionCount: Int,
    val totalDebit: Double,
    val totalCredit: Double
)
