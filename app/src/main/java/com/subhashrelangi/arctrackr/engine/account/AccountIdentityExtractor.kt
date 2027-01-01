package com.subhashrelangi.arctrackr.engine.account
import com.subhashrelangi.arctrackr.engine.pipeline.*

import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.ValidatedTransactionCandidate

/**
 * Pure, deterministic extractor for financial institution and account/instrument identity (Step 3).
 *
 * Guarantees:
 * 1. Extraction happens strictly AFTER candidate validation.
 * 2. Missing bank or missing account NEVER invalidates a transaction.
 * 3. Never retains full account or card numbers (normalized to safe suffixes).
 * 4. Cards are explicitly distinguished from bank accounts.
 * 5. Deterministic identity generation without guessing.
 */
object AccountIdentityExtractor {

    internal val BANK_DEFINITIONS: List<CanonicalInstitutionRegistry.InstitutionDefinition>
        get() = CanonicalInstitutionRegistry.DEFINITIONS

    // Regex for card suffix in raw SMS body
    private val CARD_PATTERN = Regex(
        """(?i)\b(?:card)\s*(?:no\.?|num(?:ber)?\.?)?\s*(?:ending\s*(?:with|in)?)?\s*[:\-#]?\s*([xX*\u2022\u25CF.]*\s*\d{3,20})\b"""
    )

    // Regex for bank account suffix in raw SMS body
    private val ACCOUNT_PATTERN = Regex(
        """(?i)\b(?:a/c\.?|account|acct)\s*(?:no\.?|num(?:ber)?\.?)?\s*(?:ending\s*(?:with|in)?)?\s*[:\-#]?\s*([xX*\u2022\u25CF.]*\s*\d{3,20})\b"""
    )

    // Masked standalone account pattern e.g. "XX4381", "**1234", "XXXXXX1234" (works after whitespace!)
    private val MASKED_ACCOUNT_PATTERN = Regex(
        """(?i)(?:^|[\s:(\-])([xX*\u2022\u25CF]{2,}\s*\d{3,6})(?=\b|$)"""
    )

    // EXT-013: Prevent non-account masked identifiers (Ref XX1234, OTP XX1234, Mobile ******8713) becoming accounts
    private val NON_ACCOUNT_MASK_PREFIX = Regex(
        """(?i)\b(?:ref\s*(?:no\.?|num(?:ber)?\.?)?|refno\.?|reference\s*(?:no\.?|num(?:ber)?\.?)?|txn\s*(?:id)?|transaction\s*(?:id)?|utr|rrn|otp|pin|code|order\s*(?:id|no\.?)?|inv(?:oice)?\s*(?:id|no\.?)?|receipt\s*(?:no\.?)?|mobile\s*(?:no\.?)?|mob\s*(?:no\.?)?|phone\s*(?:no\.?)?|upi\s*(?:id)?|vpa|bill\s*(?:no\.?)?|loan\s*(?:no\.?)?|policy\s*(?:no\.?)?|folio\s*(?:no\.?)?)\s*[:\-#]?\s*$"""
    )

    /**
     * Extracts [FinancialAccountIdentity] from a validated transaction candidate and raw SMS info.
     *
     * @param candidate The validated transaction candidate from Step 6.
     * @param rawBody The original body of the SMS.
     * @param sender The sender address (e.g. "AD-HDFCBK" or phone number).
     */
    fun extractIdentity(
        candidate: ValidatedTransactionCandidate,
        rawBody: String,
        sender: String?
    ): FinancialAccountIdentity {
        val struct = candidate.candidate

        // 0. Priority Zero: Digital Wallet Identification (Zero Suffix).
        // AID-003: Require confirmed stored-value wallet transaction evidence and never assign
        // auto-HIGH confidence from SMS text alone (must stay MEDIUM until user-confirmed).
        // EXT-018: Never misclassify payments banks (PAYTMB, AIRTELPB, IPPB, JIOPAY) as wallets.
        val walletProvider = WalletProviderRegistry.findConfirmedWalletTransaction(rawBody, sender)
        if (walletProvider != null && struct.cardSuffix.isNullOrBlank() && struct.accountSuffix.isNullOrBlank()) {
            val hasCardOrAccPattern = CARD_PATTERN.containsMatchIn(rawBody) || ACCOUNT_PATTERN.containsMatchIn(rawBody)
            if (!hasCardOrAccPattern) {
                return FinancialAccountIdentity(
                    institutionId = walletProvider.id,
                    institutionName = walletProvider.canonicalName,
                    accountSuffix = null,
                    cardSuffix = null,
                    instrumentType = InstrumentType.WALLET,
                    confidence = IdentityConfidence.MEDIUM,
                    evidenceSource = "wallet=${walletProvider.id};body_tx_inferred",
                    bankEvidence = BankEvidenceKind.WALLET_BODY_INFERRED,
                    suffixEvidence = SuffixEvidenceKind.NONE,
                    isSmsInferredWallet = true
                )
            }
        }

        // 1. Instrument Type & Suffix Extraction
        var instrumentType = InstrumentType.UNKNOWN
        var accountSuffix: String? = null
        var cardSuffix: String? = null
        var suffixSource = "NONE"

        val funding = CardRepayment.fundingAccount(struct)
        if (funding) {
            instrumentType = InstrumentType.BANK_ACCOUNT
            accountSuffix = struct.accountSuffix?.let { safeSuffix(it) }
            suffixSource = "CARD_PAYMENT_FUNDING_ACCOUNT"
        } else if (!struct.cardSuffix.isNullOrBlank()) {
            instrumentType = InstrumentType.CARD
            cardSuffix = safeSuffix(struct.cardSuffix)
            suffixSource = "CANDIDATE_CARD"
        }
        // Priority B: Body explicitly indicates a card
        else {
            val cardMatch = CARD_PATTERN.find(rawBody)
            if (cardMatch != null) {
                val rawSuffix = cardMatch.groupValues[1]
                val safe = safeSuffix(rawSuffix)
                if (safe != null) {
                    instrumentType = InstrumentType.CARD
                    cardSuffix = safe
                    suffixSource = "BODY_CARD"
                }
            }
        }

        // If not a card, check for bank account (AID-004 + Phase 1.10.1.1 A/B: unified owner-side suffix binding)
        var isSuffixAmbiguous = false
        var isCounterpartyOnly = false
        if (instrumentType == InstrumentType.UNKNOWN) {
            val resolvedOwnerSuffix = resolveOwnerAccountSuffix(rawBody, struct.direction)
            when {
                resolvedOwnerSuffix.isAmbiguous -> {
                    instrumentType = InstrumentType.BANK_ACCOUNT
                    accountSuffix = null
                    suffixSource = "SUFFIX_AMBIGUOUS"
                    isSuffixAmbiguous = true
                }
                resolvedOwnerSuffix.isCounterpartyOnly -> {
                    accountSuffix = null
                    suffixSource = "COUNTERPARTY_ONLY"
                    isCounterpartyOnly = true
                }
                resolvedOwnerSuffix.suffix != null && resolvedOwnerSuffix.fromMultiSuffixClause -> {
                    instrumentType = InstrumentType.BANK_ACCOUNT
                    accountSuffix = resolvedOwnerSuffix.suffix
                    suffixSource = "OWNER_ACCOUNT_CLAUSE"
                }
                resolvedOwnerSuffix.suffix != null -> {
                    instrumentType = InstrumentType.BANK_ACCOUNT
                    accountSuffix = resolvedOwnerSuffix.suffix
                    suffixSource = "BODY_ACCOUNT"
                }
                !struct.accountSuffix.isNullOrBlank() -> {
                    instrumentType = InstrumentType.BANK_ACCOUNT
                    accountSuffix = safeSuffix(struct.accountSuffix)
                    suffixSource = "CANDIDATE_ACCOUNT"
                }
                else -> {
                    val maskedMatch = MASKED_ACCOUNT_PATTERN.findAll(rawBody).firstOrNull { m ->
                        val prefix = rawBody.substring(maxOf(0, m.range.first - 25), m.range.first + 1)
                        !NON_ACCOUNT_MASK_PREFIX.containsMatchIn(prefix) &&
                            !isCounterpartySuffixClause(rawBody, m.range.first, struct.direction)
                    }
                    if (maskedMatch != null) {
                        val safe = safeSuffix(maskedMatch.groupValues[1])
                        if (safe != null) {
                            instrumentType = InstrumentType.BANK_ACCOUNT
                            accountSuffix = safe
                            suffixSource = "BODY_MASKED_ACCOUNT"
                        }
                    }
                }
            }
        }

        // 2. Institution / Bank Extraction (AID-001, AID-002: unified, role-scoped, order-independent)
        val institutionText = if (funding) CardRepayment.fundingText(struct.rawContent ?: rawBody) else rawBody
        val resolution = CanonicalInstitutionRegistry.resolve(
            text = institutionText,
            sender = sender,
            direction = struct.direction
        )

        var institutionId: String? = resolution.institutionId
        var institutionName: String? = resolution.institutionName
        var bankSource: String = resolution.evidenceSource
        val hasConflict = resolution.hasConflict

        // Fallback to candidate.bank ONLY when no conflict, NOT card repayment funding (Finding C:
        // candidate.bank may come from the destination card issuer), and canonical resolver found nothing.
        // Also guard against promoting a weak BODY_EXPLICIT resolution from StructuredTransactionExtractor.extractBank.
        if (!funding && !hasConflict && institutionName == null && !struct.bank.isNullOrBlank()) {
            val bodyOnlyCheck = CanonicalInstitutionRegistry.resolve(text = institutionText, sender = null)
            val isWeakBodyExplicit = bodyOnlyCheck.evidenceSource == "BODY_EXPLICIT" &&
                bodyOnlyCheck.institutionName.equals(struct.bank, ignoreCase = true)
            if (isWeakBodyExplicit) {
                institutionId = bodyOnlyCheck.institutionId
                institutionName = bodyOnlyCheck.institutionName
                bankSource = "BODY_EXPLICIT"
            } else {
                val matchedBank = CanonicalInstitutionRegistry.findByNameOrToken(struct.bank)
                if (matchedBank != null) {
                    institutionId = matchedBank.id
                    institutionName = matchedBank.canonicalName
                    bankSource = "CANDIDATE_BANK"
                } else {
                    institutionId = struct.bank.lowercase().filter { it.isLetterOrDigit() }
                    institutionName = struct.bank
                    bankSource = "CANDIDATE_BANK_CUSTOM"
                }
            }
        }

        // 3. Identity Confidence Assessment
        // Finding E: Weak/incidental neutral mentions (BODY_EXPLICIT) can NEVER produce HIGH ownership confidence.
        val typedBankEvidence = BankEvidenceKind.fromSourceToken(bankSource)
        val typedSuffixEvidence = SuffixEvidenceKind.fromSourceToken(suffixSource)
        val hasInst = !institutionName.isNullOrBlank()
        val hasSuffix = !accountSuffix.isNullOrBlank() || !cardSuffix.isNullOrBlank()
        val isStrongBankSource = typedBankEvidence.isStrongOwnerEvidence

        val confidence = when {
            hasConflict || isSuffixAmbiguous -> IdentityConfidence.LOW
            isCounterpartyOnly && !hasInst -> IdentityConfidence.UNKNOWN
            hasInst && hasSuffix && isStrongBankSource -> IdentityConfidence.HIGH
            hasInst || hasSuffix -> IdentityConfidence.MEDIUM
            else -> IdentityConfidence.UNKNOWN
        }

        val evidenceSource = "bank=$bankSource;suffix=$suffixSource"

        return FinancialAccountIdentity(
            institutionId = institutionId,
            institutionName = institutionName,
            accountSuffix = accountSuffix,
            cardSuffix = cardSuffix,
            instrumentType = instrumentType,
            confidence = confidence,
            evidenceSource = evidenceSource,
            bankEvidence = typedBankEvidence,
            suffixEvidence = typedSuffixEvidence,
            hasInstitutionConflict = hasConflict,
            hasSuffixAmbiguity = isSuffixAmbiguous,
            isCounterpartyOnly = isCounterpartyOnly
        )
    }

    /**
     * Reduces any extracted account/card number representation to a safe trailing suffix (e.g. 4 digits).
     *
     * Never retains full account numbers or sensitive credentials.
     */
    fun safeSuffix(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length >= 4 -> digits.takeLast(4)
            digits.length == 3 -> digits
            else -> null
        }
    }

    internal data class OwnerSuffixResolution(
        val suffix: String? = null,
        val isAmbiguous: Boolean = false,
        val isCounterpartyOnly: Boolean = false,
        val fromMultiSuffixClause: Boolean = false
    )

    private val SUFFIX_ROLE_PIVOT = Regex(
        """(?i)\b(?:beneficiary|payee|recipient|remitter|sender|debited\s+towards?|towards?|transferred\s+to|sent\s+to|paid\s+to|payment\s+(?:completed\s+|made\s+|sent\s+)?to|credited\s+to\s+(?:beneficiary|payee|recipient|merchant)|credited\s+from|received\s+from|credited\s+to|from\s+your|into\s+your|to\s+your|in\s+your|debited\s+from|withdrawn\s+from|deducted\s+from|using|via|through|from|to|between)\b"""
    )

    /**
     * Checks whether the account/masked number at [matchStart] sits in a counterparty
     * (beneficiary, payee, recipient, remitter, sender, payment-to, or credit-from) clause.
     */
    internal fun isCounterpartySuffixClause(
        rawBody: String,
        matchStart: Int,
        direction: TransactionDirection
    ): Boolean {
        val rawBefore = rawBody.substring(maxOf(0, matchStart - 75), matchStart)
        val rawAfter = rawBody.substring(matchStart, minOf(rawBody.length, matchStart + 45))
        val boundary = rawBefore.indexOfLast { it == '.' || it == '\n' || it == ';' || it == '!' || it == '?' }
        val clause = if (boundary >= 0) rawBefore.substring(boundary + 1) else rawBefore
        val roleCue = SUFFIX_ROLE_PIVOT.findAll(clause).lastOrNull()?.value?.lowercase()
            ?.replace(Regex("""\s+"""), " ")
            ?: return false

        // "using/via/through A/c XX1234" always identifies the payer's funding instrument (owner).
        if (roleCue == "using" || roleCue == "via" || roleCue == "through") {
            return false
        }

        // In an incoming CREDIT alert, "Beneficiary A/c XX1234 credited..." names the credited owner account.
        if (direction == TransactionDirection.CREDIT && roleCue == "beneficiary" &&
            Regex("""(?i)\b(?:credited|deposited)\b""").containsMatchIn(rawAfter)
        ) {
            return false
        }

        if (roleCue == "beneficiary" || roleCue == "payee" || roleCue == "recipient" ||
            roleCue == "remitter" || roleCue == "sender" || roleCue == "debited towards" ||
            roleCue == "towards" || roleCue == "transferred to" || roleCue == "sent to" ||
            roleCue == "paid to" || roleCue.startsWith("payment ") ||
            roleCue == "received from" || roleCue == "credited from" ||
            roleCue.startsWith("credited to beneficiary") ||
            roleCue.startsWith("credited to payee") ||
            roleCue.startsWith("credited to recipient") ||
            roleCue.startsWith("credited to merchant")
        ) {
            return true
        }

        // Also handle "towards beneficiary A/c XX1234" or "to <Bank> A/c XX4455"
        return when (direction) {
            TransactionDirection.DEBIT, TransactionDirection.UNKNOWN -> roleCue == "to"
            TransactionDirection.CREDIT -> roleCue == "from"
        }
    }

    /**
     * Single shared owner-side account suffix resolver used across StructuredTransactionExtractor,
     * AccountIdentityExtractor, KnownFinancialAccountMatcher, and AccountReconciliationBackfiller
     * (Phase 1.10.1.1 Findings A & B).
     */
    internal fun resolveOwnerAccountSuffix(
        rawBody: String,
        direction: TransactionDirection
    ): OwnerSuffixResolution {
        data class FoundSuffix(val suffix: String, val start: Int, val isCounterparty: Boolean, val isExplicitOwner: Boolean)
        val matches = ACCOUNT_PATTERN.findAll(rawBody).mapNotNull { m ->
            val prefix = rawBody.substring(maxOf(0, m.range.first - 25), m.range.first)
            if (NON_ACCOUNT_MASK_PREFIX.containsMatchIn(prefix)) return@mapNotNull null
            val safe = safeSuffix(m.groupValues[1]) ?: return@mapNotNull null

            val rawBefore = rawBody.substring(maxOf(0, m.range.first - 75), m.range.first)
            val rawAfter = rawBody.substring(m.range.first, minOf(rawBody.length, m.range.first + 45))
            val boundary = rawBefore.indexOfLast { it == '.' || it == '\n' || it == ';' || it == '!' || it == '?' }
            val clause = if (boundary >= 0) rawBefore.substring(boundary + 1) else rawBefore
            val roleCue = SUFFIX_ROLE_PIVOT.findAll(clause).lastOrNull()?.value?.lowercase()
                ?.replace(Regex("""\s+"""), " ")
                ?: ""

            val counterparty = isCounterpartySuffixClause(rawBody, m.range.first, direction)
            val explicitOwner = !counterparty && when (direction) {
                TransactionDirection.DEBIT -> {
                    val prefixOwner = roleCue == "from your" || roleCue == "debited from" ||
                        roleCue == "withdrawn from" || roleCue == "deducted from" || roleCue == "from"
                    val subjectOwner = roleCue.isEmpty() &&
                        Regex("""(?i)\b(?:debited|withdrawn|deducted|charged|spent|paid)\b""").containsMatchIn(rawAfter)
                    val yourSubject = roleCue.isEmpty() && Regex("""(?i)\byour\s+(?:[a-z]+\s+){0,2}$""").containsMatchIn(clause)
                    prefixOwner || subjectOwner || yourSubject
                }
                TransactionDirection.CREDIT -> {
                    val prefixOwner = roleCue == "credited to" || roleCue == "into your" ||
                        roleCue == "to your" || roleCue == "in your"
                    val subjectOwner = roleCue.isEmpty() &&
                        Regex("""(?i)\b(?:credited|deposited|received)\b""").containsMatchIn(rawAfter)
                    val yourSubject = roleCue.isEmpty() && Regex("""(?i)\byour\s+(?:[a-z]+\s+){0,2}$""").containsMatchIn(clause)
                    prefixOwner || subjectOwner || yourSubject
                }
                TransactionDirection.UNKNOWN -> false
            }

            FoundSuffix(safe, m.range.first, counterparty, explicitOwner)
        }.toList()

        if (matches.isEmpty()) return OwnerSuffixResolution()

        // Finding B: Filter out counterparty-role suffixes EVEN when only 1 suffix exists!
        val nonCounterparty = matches.filter { !it.isCounterparty }
        if (nonCounterparty.isEmpty()) {
            return OwnerSuffixResolution(suffix = null, isCounterpartyOnly = true)
        }

        val distinctAll = matches.map { it.suffix }.distinct()
        val distinctNonCounterparty = nonCounterparty.map { it.suffix }.distinct()

        if (distinctAll.size == 1) {
            return OwnerSuffixResolution(suffix = distinctNonCounterparty.first())
        }

        // Finding A: Multiple distinct account suffixes — bind strictly to owner-side clause
        val ownerDistinct = nonCounterparty.filter { it.isExplicitOwner }.map { it.suffix }.distinct()
        return when {
            ownerDistinct.size == 1 -> OwnerSuffixResolution(suffix = ownerDistinct.first(), fromMultiSuffixClause = true)
            distinctNonCounterparty.size == 1 && matches.any { it.isCounterparty } ->
                OwnerSuffixResolution(suffix = distinctNonCounterparty.first(), fromMultiSuffixClause = true)
            else -> OwnerSuffixResolution(suffix = null, isAmbiguous = true, fromMultiSuffixClause = true)
        }
    }

    /**
     * Deterministically resolves canonical institution name from free-form text using role-scoped
     * evidence via [CanonicalInstitutionRegistry].
     */
    fun extractBankFromText(vararg texts: String?): String? {
        val combined = texts.filterNotNull().joinToString(" ")
        if (combined.isBlank()) return null
        return CanonicalInstitutionRegistry.resolve(combined, sender = null).institutionName
    }

    /**
     * Exposes order-independent canonical resolution for verification and diagnostics.
     */
    internal fun resolveInstitutionFromText(
        text: String?,
        sender: String? = null,
        reverseRegistry: Boolean = false
    ): InstitutionResolution {
        val defs = if (reverseRegistry) CanonicalInstitutionRegistry.DEFINITIONS.reversed()
        else CanonicalInstitutionRegistry.DEFINITIONS
        return CanonicalInstitutionRegistry.resolve(text, sender, definitions = defs)
    }

    const val UNIDENTIFIED_GROUP_ID = "unidentified_account"

    /**
     * Generates a stable, deterministic group identifier from an account identity (Step 4).
     */
    fun generateGroupId(identity: FinancialAccountIdentity): String {
        val inst = identity.institutionId?.trim()?.lowercase() ?: "unknown"
        val instrument = identity.instrumentType.name.lowercase()
        return when (identity.instrumentType) {
            InstrumentType.WALLET -> "${inst}_wallet"
            InstrumentType.CASH -> "cash_liquid"
            else -> {
                val suffix = identity.accountSuffix ?: identity.cardSuffix
                if (suffix.isNullOrBlank()) UNIDENTIFIED_GROUP_ID else "${inst}_${instrument}_${suffix}"
            }
        }
    }
}

/**
 * Pure in-memory grouper for validated & deduplicated transaction candidates (Step 4).
 *
 * Guarantees:
 * 1. Zero Room database writes.
 * 2. Deterministic group IDs across repeated scans.
 * 3. Separate groups for different accounts and banks.
 * 4. Card and bank-account identities are never merged.
 * 5. Consolidates all unidentified/missing-suffix transactions into a single review category.
 */
object FinancialAccountGrouper {

    /**
     * Groups scanned transaction candidates into stable [FinancialAccountGroup]s.
     * All scanned transaction items are grouped into their corresponding account groups.
     */
    fun groupTransactions(
        scannedItems: List<ScannedTransactionItem>
    ): List<FinancialAccountGroup> {
        if (scannedItems.isEmpty()) return emptyList()

        val groupMap = linkedMapOf<String, MutableList<ScannedTransactionItem>>()
        val identityMap = mutableMapOf<String, FinancialAccountIdentity>()

        for (item in scannedItems) {
            val identity = item.accountIdentity
            val groupId = AccountIdentityExtractor.generateGroupId(identity)
            groupMap.getOrPut(groupId) { mutableListOf() }.add(item)
            if (!identityMap.containsKey(groupId)) {
                identityMap[groupId] = if (groupId == AccountIdentityExtractor.UNIDENTIFIED_GROUP_ID) {
                    FinancialAccountIdentity(
                        institutionId = null,
                        institutionName = null,
                        accountSuffix = null,
                        cardSuffix = null,
                        instrumentType = InstrumentType.UNKNOWN,
                        confidence = IdentityConfidence.UNKNOWN,
                        evidenceSource = "UNIDENTIFIED_REVIEW"
                    )
                } else {
                    identity
                }
            }
        }

        return groupMap.map { (groupId, items) ->
            val identity = identityMap[groupId] ?: FinancialAccountIdentity()
            val totalDebit = items
                .filter { it.candidate.candidate.direction == TransactionDirection.DEBIT }
                .sumOf { (it.candidate.candidate.amount ?: 0.0).toBigDecimal() }.toDouble()
            val totalCredit = items
                .filter { it.candidate.candidate.direction == TransactionDirection.CREDIT }
                .sumOf { (it.candidate.candidate.amount ?: 0.0).toBigDecimal() }.toDouble()

            FinancialAccountGroup(
                groupId = groupId,
                identity = identity,
                transactions = items,
                transactionCount = items.size,
                totalDebit = totalDebit,
                totalCredit = totalCredit
            )
        }.sortedWith(
            compareBy(
                { it.groupId == AccountIdentityExtractor.UNIDENTIFIED_GROUP_ID },
                { it.groupId }
            )
        )
    }
}
