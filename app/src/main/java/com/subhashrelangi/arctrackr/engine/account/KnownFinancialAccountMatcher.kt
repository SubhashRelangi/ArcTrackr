package com.subhashrelangi.arctrackr.engine.account
import com.subhashrelangi.arctrackr.engine.pipeline.*

import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate

/**
 * Pure, deterministic account matcher connecting extracted live notification account metadata
 * to the persistent [KnownFinancialAccount] registry (Milestone 4).
 *
 * Guarantees:
 * 1. Safe enrichment only: Never alters transaction validity or existence.
 * 2. Deterministic: No guessing (never uses first(), confidence ranking, or arbitrary defaults).
 * 3. Ambiguity preservation: Returns [KnownFinancialAccountMatchResult.Ambiguous] when multiple accounts qualify.
 * 4. Read-only: Never creates or alters registry accounts from live notifications.
 * 5. No bank inference from UPI apps: Package names (Google Pay, PhonePe, Paytm) are NEVER mapped to banks.
 * 6. Instrument distinction: Cards vs bank accounts are strictly distinguished when evidence exists.
 */
class KnownFinancialAccountMatcher(
    internal val repository: KnownFinancialAccountRepository?
) {

    /**
     * Matches raw suffix, instrument type, and optional institution against the known financial account registry.
     *
     * @param suffix Extracted account or card suffix (e.g. "9020", "XXXX9020").
     * @param instrumentType The instrument type if known (e.g. [InstrumentType.CARD], [InstrumentType.BANK_ACCOUNT], or [InstrumentType.UNKNOWN]).
     * @param institutionId Optional canonical institution ID if explicitly identified in notification text (e.g. "hdfc", "sbi").
     * @return [KnownFinancialAccountMatchResult] representing the exact matching state.
     */
    fun match(
        suffix: String?,
        instrumentType: InstrumentType = InstrumentType.UNKNOWN,
        institutionId: String? = null
    ): KnownFinancialAccountMatchResult {
        val repo = repository ?: return KnownFinancialAccountMatchResult.NoAccountData

        // 1. Digital Wallet Matching (Zero Suffix required)
        if (instrumentType == InstrumentType.WALLET) {
            val allWallets = repo.findByInstrumentType(InstrumentType.WALLET)
                .filterNot { repo.isRejected(it.id) }
            val candidates = if (!institutionId.isNullOrBlank()) {
                val clean = institutionId.trim().lowercase()
                allWallets.filter { it.institutionId != null && it.institutionId.equals(clean, ignoreCase = true) }
            } else {
                allWallets
            }
            return when (candidates.size) {
                0 -> KnownFinancialAccountMatchResult.Unmatched
                1 -> KnownFinancialAccountMatchResult.Matched(candidates.first())
                else -> KnownFinancialAccountMatchResult.Ambiguous(candidates)
            }
        }

        // 2. Liquid Cash Matching (Zero Suffix required)
        if (instrumentType == InstrumentType.CASH) {
            val allCash = repo.findByInstrumentType(InstrumentType.CASH)
                .filterNot { repo.isRejected(it.id) }
            return when (allCash.size) {
                0 -> KnownFinancialAccountMatchResult.Unmatched
                1 -> KnownFinancialAccountMatchResult.Matched(allCash.first())
                else -> KnownFinancialAccountMatchResult.Ambiguous(allCash)
            }
        }

        if (suffix.isNullOrBlank()) {
            return KnownFinancialAccountMatchResult.NoAccountData
        }

        val safeSuffix = AccountIdentityExtractor.safeSuffix(suffix)
            ?: suffix.filter { it.isDigit() }.takeIf { it.length >= 3 }
            ?: return KnownFinancialAccountMatchResult.NoAccountData

        // Query repository for all active (non-rejected) accounts matching this suffix
        val allWithSuffix = repo.findBySuffix(safeSuffix)
            .filterNot { repo.isRejected(it.id) }
        if (allWithSuffix.isEmpty()) {
            return KnownFinancialAccountMatchResult.Unmatched
        }

        // 1. Filter by instrument type if explicitly specified (not UNKNOWN)
        val instrumentFiltered = if (instrumentType != InstrumentType.UNKNOWN) {
            allWithSuffix.filter { it.instrumentType == instrumentType }
        } else {
            allWithSuffix
        }

        if (instrumentFiltered.isEmpty()) {
            // e.g. input was CARD 9020, but registry only contained BANK_ACCOUNT 9020
            return KnownFinancialAccountMatchResult.Unmatched
        }

        // 2. Filter by institutionId if explicitly provided
        val hasExplicitInstitution = !institutionId.isNullOrBlank()
        val finalCandidates = if (hasExplicitInstitution) {
            val cleanInst = CanonicalInstitutionRegistry.canonicalStorageId(institutionId, instrumentType)
                ?: institutionId!!.trim().lowercase()
            instrumentFiltered.filter { account ->
                val acctCanonical = CanonicalInstitutionRegistry.canonicalStorageId(account.institutionId, account.instrumentType)
                    ?: account.institutionId?.trim()?.lowercase()
                acctCanonical != null && acctCanonical.equals(cleanInst, ignoreCase = true)
            }
        } else {
            instrumentFiltered
        }

        if (finalCandidates.isEmpty()) {
            // Suffix exists, but conflicting institution was explicitly identified
            // Rule 10: Do not fall back to suffix-only matching when conflicting institution is specified
            return KnownFinancialAccountMatchResult.Unmatched
        }

        // RCS-010: When institution evidence is absent, rejecting account A sharing this suffix
        // must NEVER turn surviving sibling account B into the unambiguous default match.
        if (!hasExplicitInstitution) {
            val hasRejectedSibling = repo.findRejectedBySuffix(safeSuffix).any { rej ->
                instrumentType == InstrumentType.UNKNOWN ||
                    rej.instrumentType == InstrumentType.UNKNOWN ||
                    rej.instrumentType == instrumentType
            }
            if (hasRejectedSibling) {
                return KnownFinancialAccountMatchResult.Ambiguous(finalCandidates)
            }
        }

        // 3. Evaluate candidate count
        return when (finalCandidates.size) {
            1 -> KnownFinancialAccountMatchResult.Matched(finalCandidates.first())
            else -> KnownFinancialAccountMatchResult.Ambiguous(finalCandidates)
        }
    }

    /**
     * Matches a structured transaction candidate against the registry.
     *
     * Extracts suffix, instrument type, and reliable institution from candidate content.
     * Strictly ignores package names to prevent inferring banks from UPI applications.
     */
    fun match(candidate: StructuredTransactionCandidate): KnownFinancialAccountMatchResult {
        // 0. Check for explicit confirmed digital wallet transaction references first (AID-003)
        val raw = candidate.rawContent ?: ""
        val walletProvider = WalletProviderRegistry.findConfirmedWalletTransaction(raw, candidate.packageName)
        if (walletProvider != null && candidate.cardSuffix.isNullOrBlank() && candidate.accountSuffix.isNullOrBlank()) {
            return match(
                suffix = null,
                instrumentType = InstrumentType.WALLET,
                institutionId = walletProvider.id
            )
        }

        if (CardRepayment.fundingAccount(candidate)) {
            // Finding C: Resolve strictly against the funding clause + sender header and honor conflict guard!
            // Never fall back to candidate.bank (which may contain the destination card issuer).
            val fundingText = CardRepayment.fundingText(raw)
            val fundingResolution = CanonicalInstitutionRegistry.resolve(
                text = fundingText,
                sender = candidate.packageName,
                direction = TransactionDirection.DEBIT
            )
            if (fundingResolution.hasConflict) {
                return KnownFinancialAccountMatchResult.Unmatched
            }
            val ownerSuffix = if (raw.isNotBlank()) {
                val res = AccountIdentityExtractor.resolveOwnerAccountSuffix(fundingText, TransactionDirection.DEBIT)
                when {
                    res.isCounterpartyOnly || res.isAmbiguous -> null
                    res.suffix != null -> res.suffix
                    else -> candidate.accountSuffix
                }
            } else {
                candidate.accountSuffix
            }
            return match(
                suffix = ownerSuffix,
                instrumentType = InstrumentType.BANK_ACCOUNT,
                institutionId = fundingResolution.institutionId
            )
        }

        // 1. Determine suffix and instrument type (Findings A & B: prefer shared owner-side resolver)
        val (suffix, instrumentType) = when {
            !candidate.cardSuffix.isNullOrBlank() -> {
                candidate.cardSuffix to InstrumentType.CARD
            }
            raw.isNotBlank() -> {
                val ownerRes = AccountIdentityExtractor.resolveOwnerAccountSuffix(raw, candidate.direction)
                when {
                    ownerRes.isCounterpartyOnly || ownerRes.isAmbiguous -> null to InstrumentType.UNKNOWN
                    ownerRes.suffix != null -> ownerRes.suffix to InstrumentType.BANK_ACCOUNT
                    !candidate.accountSuffix.isNullOrBlank() -> {
                        val isExplicitAccount = candidate.getEvidence("accountSuffix")?.ruleOrPattern == "EXPLICIT_ACCOUNT_PATTERN" ||
                            candidate.getEvidence("accountSuffix")?.ruleOrPattern == "OWNER_ACCOUNT_CLAUSE" ||
                            raw.contains(Regex("""(?i)\b(?:a/c|account|acct)\b"""))
                        val type = if (isExplicitAccount) InstrumentType.BANK_ACCOUNT else InstrumentType.UNKNOWN
                        candidate.accountSuffix to type
                    }
                    else -> null to InstrumentType.UNKNOWN
                }
            }
            !candidate.accountSuffix.isNullOrBlank() -> {
                val isExplicitAccount = candidate.getEvidence("accountSuffix")?.ruleOrPattern == "EXPLICIT_ACCOUNT_PATTERN" ||
                    candidate.getEvidence("accountSuffix")?.ruleOrPattern == "OWNER_ACCOUNT_CLAUSE"
                val type = if (isExplicitAccount) InstrumentType.BANK_ACCOUNT else InstrumentType.UNKNOWN
                candidate.accountSuffix to type
            }
            else -> null to InstrumentType.UNKNOWN
        }

        if (suffix.isNullOrBlank()) {
            return KnownFinancialAccountMatchResult.NoAccountData
        }

        // 2. Extract reliable explicit institution (text + TRAI sender header; never from packageName)
        val resolution = CanonicalInstitutionRegistry.resolve(
            text = if (CardRepayment.fundingAccount(candidate)) CardRepayment.fundingText(raw) else raw,
            sender = candidate.packageName,
            direction = candidate.direction
        )
        if (resolution.hasConflict) {
            // AID-004: Never guess an account when institution evidence is contradictory
            return KnownFinancialAccountMatchResult.Unmatched
        }

        val institutionId = when {
            resolution.evidenceSource == "BODY_EXPLICIT" -> null
            resolution.institutionId != null -> resolution.institutionId
            else -> extractExplicitInstitutionId(candidate)
        }

        return match(
            suffix = suffix,
            instrumentType = instrumentType,
            institutionId = institutionId
        )
    }

    /**
     * Extracts canonical institution ID only from explicit notification text or candidate bank.
     * NEVER uses package name (e.g. Google Pay, PhonePe, Paytm).
     */
    private fun extractExplicitInstitutionId(candidate: StructuredTransactionCandidate): String? {
        // Priority 1: Check candidate.bank only if not originating from a weak BODY_EXPLICIT mention
        if (!candidate.bank.isNullOrBlank()) {
            val bodyOnly = CanonicalInstitutionRegistry.resolve(text = candidate.rawContent, sender = null)
            val isWeakBodyOnly = bodyOnly.evidenceSource == "BODY_EXPLICIT" &&
                bodyOnly.institutionName.equals(candidate.bank.trim(), ignoreCase = true)
            if (isWeakBodyOnly) return null
            val bankClean = candidate.bank.trim()
            val canonical = CanonicalInstitutionRegistry.normalizeToId(bankClean)
            if (canonical != null) {
                return canonical
            }
            return bankClean.lowercase().filter { it.isLetterOrDigit() }
        }

        // Priority 2: Role-scoped resolution from raw content + TRAI sender (ignores package names)
        val res = CanonicalInstitutionRegistry.resolve(
            text = candidate.rawContent,
            sender = candidate.packageName,
            direction = candidate.direction
        )
        return if (res.evidenceSource == "BODY_EXPLICIT") null else res.institutionId
    }
}
