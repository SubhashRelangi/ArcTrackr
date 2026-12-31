package com.subhashrelangi.arctrackr.engine.pipeline

import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.data.TransactionEvidence
import com.subhashrelangi.arctrackr.data.TransactionRelationshipType
import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import java.math.BigDecimal
import java.util.Calendar
import kotlin.math.abs

/**
 * Pure, deterministic deduplication and cross-source correlation engine (Step 7).
 *
 * Evaluates [ValidatedTransactionCandidate] against existing transaction records to determine:
 * - NEW_TRANSACTION
 * - DUPLICATE
 * - CORRELATED
 * - UPDATE_EXISTING
 * - NEEDS_REVIEW
 *
 * Does NOT write, update, or delete in Room database (persistence is strictly Step 8).
 */
object TransactionDeduplicator {

    // Time window constants
    /** Live notification updates with the same notificationKey (e.g. processing -> successful). */
    const val NOTIFICATION_UPDATE_WINDOW_MS = 10 * 60 * 1000L // 10 minutes

    /** Cross-source correlation via explicit reference ID (UTR, RRN, UPI Ref) accounting for delayed SMS delivery. */
    const val REFERENCE_ID_CORRELATION_WINDOW_MS = 48 * 60 * 60 * 1000L // 48 hours

    /** Attribute fingerprint correlation (amount + direction + merchant + account/UPI) without explicit ID. */
    const val FINGERPRINT_CORRELATION_WINDOW_MS = 15 * 60 * 1000L // 15 minutes

    private const val REPEAT_WINDOW_MS = 60_000L
    private const val CROSS_CHANNEL_INSTANT_WINDOW_MS = 5_000L

    private fun amountsEqual(a: Double, b: Double): Boolean {
        val paiseA = a.toPaiseOrNull()
        val paiseB = b.toPaiseOrNull()
        if (paiseA != null && paiseB != null) return paiseA == paiseB
        if (!a.isFinite() || !b.isFinite()) return false
        return BigDecimal.valueOf(a).compareTo(BigDecimal.valueOf(b)) == 0
    }

    // Higher tiers win independently of database ordering. Never break a tie by row order.
    private enum class Strength {
        WEAK_CONFLICT, FINGERPRINT, CORROBORATED_FINGERPRINT, FULL_FINGERPRINT,
        REFERENCE_CONFLICT, COMPATIBLE_UPDATE, TRANSFER, REFERENCE, SOURCE_EVENT
    }

    /**
     * Evaluates a validated transaction candidate against existing transaction records.
     *
     * @param candidate The validated candidate from Step 6.
     * @param existingRecords In-memory collection of previously captured/processed transactions.
     * @return [TransactionDeduplicationResult] with explainable decision, strategy, and signals.
     */
    fun evaluate(
        candidate: ValidatedTransactionCandidate,
        existingRecords: List<TransactionRecord>,
        claimedRecordIds: Set<String> = emptySet()
    ): TransactionDeduplicationResult {

        // ----------------------------------------------------
        // 0. Check Step 6 Validation State
        // ----------------------------------------------------
        if (candidate.isRejected) {
            return TransactionDeduplicationResult(
                candidate = candidate,
                decision = DedupDecision.NEEDS_REVIEW,
                strategy = MatchStrategy.REJECTED_INPUT,
                reason = "Candidate was rejected during Step 6 validation; excluded from active deduplication"
            )
        }

        val incoming = candidate.candidate
        val refs = extractReferenceSet(incoming)
        var best: TransactionDeduplicationResult? = null
        var bestRank = Strength.WEAK_CONFLICT
        var tied = false
        for (record in existingRecords) {
            val previous = if (refs.isEmpty()) emptySet() else extractReferenceSet(record)
            val shared = refs.firstOrNull { it in previous }
            // The debit is linked separately. An abbreviated bank credit can confirm a
            // return only with the same strong reference, never just a reused key or amount.
            if ((incoming.returnType != null) != TransactionRelationshipType.isReturn(record.relationshipType)) {
                if (incoming.direction != TransactionDirection.CREDIT || record.direction != TransactionDirection.CREDIT ||
                    shared == null || shared.length < 9 || shared.none(Char::isDigit) ||
                    TransactionRelationshipType.isInternal(record.relationshipType) ||
                    record.sourceType == TransactionSourceType.MANUAL) continue
            }
            val key = incoming.sourceNotificationKey
            val event = record.evidence.find { it.sourceKey == key }
            val sameSource = key.isNotBlank() && (key == record.sourceNotificationKey || event != null)
            val sameReceipt = event != null && incoming.postTime > 0 && event.receivedAt == incoming.postTime

            val result = when {
                // Inbox IDs are stable even if the user edited the amount or merchant.
                sameSource && key.startsWith("sms_") -> sourceMatch(candidate, record)
                refs.isNotEmpty() && previous.isNotEmpty() && shared == null -> continue
                shared != null && conflictingTypedReference(incoming, record) -> continue
                sameSource && compatibleUpdate(incoming, record, shared != null || sameReceipt) ->
                    sourceMatch(candidate, record)
                shared != null -> referenceMatch(candidate, record, shared)
                // One weak match per batch. A strong ID or source replay is still
                // conclusive even after another item has already matched this row.
                sameSource || record.id in claimedRecordIds -> continue
                else -> fingerprint(candidate, record) ?: continue
            }
            val rank = when (result.strategy) {
                MatchStrategy.SOURCE_EVENT_ID, MatchStrategy.NOTIFICATION_UPDATE ->
                    if (shared != null || sameReceipt || key.startsWith("sms_")) Strength.SOURCE_EVENT
                    else Strength.COMPATIBLE_UPDATE
                MatchStrategy.EXPLICIT_REFERENCE_ID -> Strength.REFERENCE
                MatchStrategy.SELF_TRANSFER -> Strength.TRANSFER
                MatchStrategy.IDENTITY_CONFLICT -> if (shared != null) Strength.REFERENCE_CONFLICT else Strength.WEAK_CONFLICT
                MatchStrategy.STRONG_FINGERPRINT -> when {
                    result.needsReview -> Strength.WEAK_CONFLICT
                    result.matchingSignals.size >= 6 -> Strength.FULL_FINGERPRINT
                    result.matchingSignals.size == 5 -> Strength.CORROBORATED_FINGERPRINT
                    else -> Strength.FINGERPRINT
                }
                else -> continue
            }
            if (best == null || rank > bestRank) {
                best = result
                bestRank = rank
                tied = false
            } else if (rank == bestRank && result.matchedRecordId != best.matchedRecordId) {
                tied = true
            }
        }
        if (tied) return TransactionDeduplicationResult(
            candidate, DedupDecision.NEEDS_REVIEW, MatchStrategy.IDENTITY_CONFLICT,
            conflictingSignals = listOf("MULTIPLE_COMPATIBLE_RECORDS"),
            reason = "Multiple ledger entries have equally strong matching evidence"
        )
        return best ?: TransactionDeduplicationResult(
            candidate, DedupDecision.NEW_TRANSACTION, MatchStrategy.NONE,
            reason = "No matching existing transaction or duplicate source event found"
        )
    }

    private fun conflictingTypedReference(
        incoming: StructuredTransactionCandidate, record: TransactionRecord
    ): Boolean {
        fun differs(left: String?, right: String?): Boolean =
            left != null && right != null && left.trim().length >= 4 && right.trim().length >= 4 &&
                left.trim() != right.trim()
        return differs(incoming.utr, record.utr) || differs(incoming.rrn, record.rrn) ||
            differs(incoming.upiTransactionId, record.upiTransactionId)
    }

    private fun conflictingAccount(incoming: StructuredTransactionCandidate, record: TransactionRecord): Boolean {
        val id = incoming.accountEnrichment?.accountId
        if (id != null && record.accountId != null && id != record.accountId) return true
        if (incoming.cardSuffix != null && record.cardSuffix != null && incoming.cardSuffix != record.cardSuffix) return true
        val suffix = if (incoming.direction == TransactionDirection.CREDIT && CardRepayment.identifies(incoming))
            incoming.cardSuffix else incoming.accountSuffix
        return suffix != null && record.accountSuffix != null && suffix != record.accountSuffix
    }

    private fun compatibleUpdate(
        incoming: StructuredTransactionCandidate, record: TransactionRecord, verifiedEvent: Boolean
    ): Boolean {
        if (incoming.amount != null && record.amount != null && !amountsEqual(incoming.amount, record.amount)) return false
        if (incoming.direction != TransactionDirection.UNKNOWN && record.direction != TransactionDirection.UNKNOWN &&
            incoming.direction != record.direction) return false
        if (conflictingAccount(incoming, record)) return false
        if (verifiedEvent) return true
        val elapsed = abs(incoming.transactionTimestamp - record.transactionTimestamp)
        if (elapsed > NOTIFICATION_UPDATE_WINDOW_MS) return false
        if (record.status == TransactionStatus.PENDING) return true
        if (incoming.merchant != null && record.merchant != null &&
            cleanMerchant(incoming.merchant) != cleanMerchant(record.merchant)) return false
        return elapsed <= REPEAT_WINDOW_MS
    }

    private fun sourceMatch(
        candidate: ValidatedTransactionCandidate, record: TransactionRecord
    ): TransactionDeduplicationResult {
        val incoming = candidate.candidate
        val elapsed = abs(incoming.transactionTimestamp - record.transactionTimestamp)
        val update = !incoming.sourceNotificationKey.startsWith("sms_") &&
            elapsed <= NOTIFICATION_UPDATE_WINDOW_MS && (
                (incoming.isUpdate && incoming.rawContent != record.rawText) ||
                (incoming.status != null && record.status == TransactionStatus.PENDING && incoming.status != record.status) ||
                (incoming.referenceId != null && record.referenceId == null) ||
                (incoming.merchant != null && record.merchant == null)
            )
        return TransactionDeduplicationResult(
            candidate,
            if (update) DedupDecision.UPDATE_EXISTING else DedupDecision.DUPLICATE,
            if (update) MatchStrategy.NOTIFICATION_UPDATE else MatchStrategy.SOURCE_EVENT_ID,
            record.id, record,
            matchingSignals = if (update) listOf("SAME_NOTIFICATION_KEY", "PAYLOAD_UPDATE")
                else listOf("EXACT_NOTIFICATION_KEY"),
            timeDifferenceMillis = elapsed,
            reason = if (update) "Updated payload for a compatible payment" else "Source event already processed"
        )
    }

    private fun distinctAccounts(
        incoming: StructuredTransactionCandidate, existing: TransactionRecord, repayment: Boolean
    ): Boolean {
        val accountId = incoming.accountEnrichment?.accountId
        if (accountId != null && accountId == existing.accountId) return false
        if (incoming.accountMatchResult?.isAmbiguous == true) return false
        if (repayment) {
            // A purchase made with a card is not a payment of that card's balance.
            val debitAccount = if (incoming.direction == TransactionDirection.DEBIT)
                incoming.accountSuffix else existing.accountSuffix
            val targetCard = if (incoming.direction == TransactionDirection.DEBIT)
                incoming.cardSuffix else existing.cardSuffix
            val receivingCard = if (incoming.direction == TransactionDirection.CREDIT)
                incoming.cardSuffix else existing.cardSuffix
            return debitAccount != null && receivingCard != null &&
                (targetCard == null || targetCard == receivingCard)
        }
        if (incoming.cardSuffix != null || existing.cardSuffix != null) return false
        val from = incoming.accountSuffix ?: return false
        val to = existing.accountSuffix ?: return false
        if (from != to) return true
        val first = AccountIdentityExtractor.extractBankFromText(incoming.bank ?: incoming.rawContent)
        val second = AccountIdentityExtractor.extractBankFromText(existing.bank ?: existing.rawText)
        return first != null && second != null && !first.equals(second, ignoreCase = true)
    }

    private fun referenceMatch(
        candidate: ValidatedTransactionCandidate, existing: TransactionRecord, matchedRef: String
    ): TransactionDeduplicationResult {
        val candStruct = candidate.candidate
        val timeDiff = abs(candStruct.transactionTimestamp - existing.transactionTimestamp)
        val arrivalDiff = if (candStruct.postTime > 0 && existing.timestamp > 0) abs(candStruct.postTime - existing.timestamp) else timeDiff
        val effectiveTimeDiff = minOf(timeDiff, arrivalDiff)

        // Conflict Check 1: Incompatible Amounts
        val amountsDiffer = candStruct.amount != null && existing.amount != null && !amountsEqual(candStruct.amount, existing.amount)
        if (amountsDiffer) {
            return TransactionDeduplicationResult(
                candidate = candidate,
                decision = DedupDecision.NEEDS_REVIEW,
                strategy = MatchStrategy.IDENTITY_CONFLICT,
                matchedRecordId = existing.id,
                matchedRecord = existing,
                matchingSignals = listOf("REFERENCE_ID_MATCH"),
                conflictingSignals = listOf("AMOUNT_MISMATCH"),
                timeDifferenceMillis = effectiveTimeDiff,
                reason = "Matching reference ID but conflicting amounts"
            )
        }

        // Check Direction Relationship: Opposite directions could be a self-transfer across different accounts!
        val isOppositeDirections = (candStruct.direction == TransactionDirection.DEBIT && existing.direction == TransactionDirection.CREDIT) ||
                (candStruct.direction == TransactionDirection.CREDIT && existing.direction == TransactionDirection.DEBIT)

        if (isOppositeDirections) {
            val repayment = CardRepayment.identifies(candStruct) ||
                existing.relationshipType == TransactionRelationshipType.CARD_REPAYMENT
            val eligible = candidate.isAcceptable && !existing.isPending &&
                existing.sourceType != TransactionSourceType.MANUAL &&
                existing.relationshipId == null &&
                (existing.relationshipType == null || existing.relationshipType == TransactionRelationshipType.NONE ||
                    existing.relationshipType == TransactionRelationshipType.CARD_REPAYMENT) &&
                (existing.status == null || existing.status == TransactionStatus.SUCCESS) &&
                (candStruct.status == null || candStruct.status == TransactionStatus.SUCCESS) &&
                matchedRef.length >= 9 && matchedRef.any(Char::isDigit) &&
                candStruct.amount != null && existing.amount != null &&
                effectiveTimeDiff <= REFERENCE_ID_CORRELATION_WINDOW_MS

            if (eligible && distinctAccounts(candStruct, existing, repayment)) {
                val type = if (repayment) TransactionRelationshipType.CARD_REPAYMENT
                    else TransactionRelationshipType.SELF_TRANSFER
                val relId = "${type}_$matchedRef"
                return TransactionDeduplicationResult(
                    candidate = candidate,
                    decision = DedupDecision.NEW_TRANSACTION,
                    strategy = MatchStrategy.SELF_TRANSFER,
                    matchedRecordId = existing.id,
                    matchedRecord = existing,
                    matchingSignals = listOf(
                        "REFERENCE_ID_MATCH",
                        "AMOUNT_MATCH",
                        "SELF_TRANSFER_CORRELATED: ${candStruct.direction} vs ${existing.direction}"
                    ),
                    conflictingSignals = emptyList(),
                    timeDifferenceMillis = effectiveTimeDiff,
                    reason = "Self-transfer identified across distinct accounts with reference match",
                    relationshipType = type,
                    relationshipId = relId
                )
            } else {
                // Opposite directions on same account or without account differentiation -> Conflict / Needs Review
                return TransactionDeduplicationResult(
                    candidate = candidate,
                    decision = DedupDecision.NEEDS_REVIEW,
                    strategy = MatchStrategy.IDENTITY_CONFLICT,
                    matchedRecordId = existing.id,
                    matchedRecord = existing,
                    matchingSignals = listOf("REFERENCE_ID_MATCH"),
                    conflictingSignals = listOf("DIRECTION_MISMATCH: candidate=${candStruct.direction}, existing=${existing.direction}"),
                    timeDifferenceMillis = effectiveTimeDiff,
                    reason = "Matching reference ID but conflicting directions: ${candStruct.direction} vs ${existing.direction}"
                )
            }
        }

        if (conflictingAccount(candStruct, existing)) {
            return TransactionDeduplicationResult(
                candidate, DedupDecision.NEEDS_REVIEW, MatchStrategy.IDENTITY_CONFLICT,
                existing.id, existing, matchingSignals = listOf("REFERENCE_ID_MATCH"),
                conflictingSignals = listOf("ACCOUNT_SUFFIX_MISMATCH"),
                reason = "Matching reference but conflicting debit or credit accounts"
            )
        }

        // Time window validation for reference matching
        if (effectiveTimeDiff > REFERENCE_ID_CORRELATION_WINDOW_MS) {
            return TransactionDeduplicationResult(
                candidate = candidate,
                decision = DedupDecision.NEEDS_REVIEW,
                strategy = MatchStrategy.IDENTITY_CONFLICT,
                matchedRecordId = existing.id,
                matchedRecord = existing,
                matchingSignals = listOf("REFERENCE_ID_MATCH"),
                conflictingSignals = listOf("TIME_WINDOW_EXCEEDED: ${effectiveTimeDiff / (1000 * 3600)}h > 48h"),
                timeDifferenceMillis = effectiveTimeDiff,
                reason = "Matching reference ID but time difference exceeds correlation window"
            )
        }

        // Status update correlation (e.g. PENDING -> SUCCESS)
        val isStatusUpdate = existing.status == TransactionStatus.PENDING &&
                (candStruct.status == TransactionStatus.SUCCESS || candStruct.status == null)

        val decision = if (isStatusUpdate) DedupDecision.UPDATE_EXISTING else DedupDecision.CORRELATED
        val signals = mutableListOf("REFERENCE_ID_MATCH")
        if (candStruct.amount != null && existing.amount != null) signals.add("AMOUNT_MATCH")
        if (candStruct.direction == existing.direction) signals.add("DIRECTION_MATCH: ${candStruct.direction}")

        return TransactionDeduplicationResult(
            candidate = candidate,
            decision = decision,
            strategy = MatchStrategy.EXPLICIT_REFERENCE_ID,
            matchedRecordId = existing.id,
            matchedRecord = existing,
            matchingSignals = signals,
            correlationEvidence = "Common explicit reference ID across sources (${candStruct.packageName} <-> ${existing.sourceType})",
            timeDifferenceMillis = effectiveTimeDiff,
            reason = "Strong reference identifier matches existing record with compatible context"
        )

    }

    private fun fingerprint(
        candidate: ValidatedTransactionCandidate, existing: TransactionRecord
    ): TransactionDeduplicationResult? {
        val candStruct = candidate.candidate
        val notifKey = candStruct.sourceNotificationKey
        if (candStruct.amount == null || candStruct.direction == TransactionDirection.UNKNOWN) return null
        // Rule 14: Never automatically merge manual transactions without explicit reference ID
        if (existing.sourceType == TransactionSourceType.MANUAL) {
            return null
        }

        // Sibling transactions from the same multi-transaction notification are independent
        val existKey = existing.sourceNotificationKey
        if (!existKey.isNullOrBlank() && notifKey.isNotBlank()) {
            val existParent = existKey.substringBefore("#")
            val candParent = notifKey.substringBefore("#")
            if (existParent == candParent && existKey != notifKey) {
                return null
            }
        }

        // Check amount match
        if (existing.amount == null || !amountsEqual(candStruct.amount, existing.amount)) {
            return null
        }

        // Check direction match
        if (existing.direction == TransactionDirection.UNKNOWN || candStruct.direction != existing.direction) {
            return null
        }

        // Check time compatibility using timestamp precision (TSD-001, TSD-004, TSD-008)
        val candPrec = candStruct.temporalEvidence?.timestampPrecision ?: candStruct.timestampPrecision
        val existPrec = existing.timestampPrecision
        val candDateOnly = candPrec == TimestampPrecision.EXPLICIT_DATE_ONLY
        val existDateOnly = existPrec == TimestampPrecision.EXPLICIT_DATE_ONLY
        val anyDateOnly = candDateOnly || existDateOnly
        val bothDateOnly = candDateOnly && existDateOnly

        val timeDiff = abs(candStruct.transactionTimestamp - existing.transactionTimestamp)
        val arrivalDiff = if (candStruct.postTime > 0 && existing.timestamp > 0) {
            abs(candStruct.postTime - existing.timestamp)
        } else {
            timeDiff
        }

        val candSourceType = if (candStruct.sourceNotificationKey.startsWith("sms_")) {
            TransactionSourceType.SMS_HISTORY
        } else {
            TransactionSourceType.NOTIFICATION
        }
        val candProvider = TransactionEvidence.sanitizeProvider(
            candStruct.packageName,
            candSourceType == TransactionSourceType.SMS_HISTORY
        )
        val sameProvider = existing.provider == candProvider ||
            existing.provider == candStruct.packageName ||
            existing.evidence.any { it.provider == candProvider || it.provider == candStruct.packageName }
        val isCrossSource = existing.sourceType != candSourceType
        val sameChannelAndProvider = sameProvider && !isCrossSource

        // Same channel & provider without a reliable shared reference must never silently merge two separate
        // payments (e.g., two ₹20 APSRTC SMS, two ₹15 ChaiPoint SMS, or two blank-merchant debits).
        if (sameChannelAndProvider) {
            return null
        }

        val sameDay = sameCalendarDay(candStruct.transactionTimestamp, existing.transactionTimestamp)
        val effectiveTimeDiff = if (anyDateOnly) {
            if (!sameDay && arrivalDiff > FINGERPRINT_CORRELATION_WINDOW_MS) return null
            // Never treat two inferred midnight timestamps (timeDiff == 0L) as simultaneous!
            arrivalDiff
        } else {
            timeDiff
        }

        if (effectiveTimeDiff > FINGERPRINT_CORRELATION_WINDOW_MS) {
            return null
        }

        // Check for explicit conflicting attributes — keep bank accounts and cards strictly separate (TSD-011).
        val candAccount = candStruct.accountSuffix
        val existAccount = existing.accountSuffix
        val candCard = candStruct.cardSuffix
        val existCard = existing.cardSuffix

        val hasAccountSuffixConflict = candAccount != null && existAccount != null && candAccount != existAccount
        val hasCardSuffixConflict = candCard != null && existCard != null && candCard != existCard

        // A bank account ending in XX1234 and a card ending in XX1234 are distinct instruments unless
        // a shared reference ties them together.
        val crossInstrumentTypeMismatch = (candAccount != null && candCard == null && existCard != null && existAccount == null) ||
            (candCard != null && candAccount == null && existAccount != null && existCard == null)

        val candUpi = candStruct.upiId
        val existUpi = existing.upiId
        val hasUpiConflict = candUpi != null && existUpi != null && candUpi.lowercase() != existUpi.lowercase()

        val candMerchantNorm = cleanMerchant(candStruct.merchant)
        val existMerchantNorm = cleanMerchant(existing.merchant)
        val hasMerchantConflict = candMerchantNorm != null && existMerchantNorm != null && candMerchantNorm != existMerchantNorm

        if (hasUpiConflict || hasMerchantConflict) return null

        // Distinct explicit accounts/cards without a shared reference represent separate transactions.
        if (hasAccountSuffixConflict || hasCardSuffixConflict || crossInstrumentTypeMismatch) {
            return null
        }

        // Corroborating attributes
        val sameMerchant = candMerchantNorm != null && existMerchantNorm != null && candMerchantNorm == existMerchantNorm
        val sameAccountSuffix = candAccount != null && existAccount != null && candAccount == existAccount
        val sameCardSuffix = candCard != null && existCard != null && candCard == existCard
        val sameInstrument = sameAccountSuffix || sameCardSuffix
        val sameUpiId = candUpi != null && existUpi != null && candUpi.lowercase() == existUpi.lowercase()

        // Evaluate Fingerprint Strength (cross-provider only; sameProvider already returned null above):
        val hasExplicitContentTimeDiff = (candPrec.hasExplicitTime || existPrec.hasExplicitTime) &&
            !anyDateOnly && timeDiff > 0L

        if (sameMerchant && !sameInstrument && !sameUpiId && hasExplicitContentTimeDiff && timeDiff <= REPEAT_WINDOW_MS) {
            // Close time difference with merchant match but missing instrument / UPI corroboration
            return TransactionDeduplicationResult(
                candidate = candidate,
                decision = DedupDecision.NEEDS_REVIEW,
                strategy = MatchStrategy.STRONG_FINGERPRINT,
                matchedRecordId = existing.id,
                matchedRecord = existing,
                matchingSignals = listOf(
                    "AMOUNT_MATCH",
                    "DIRECTION_MATCH: ${candStruct.direction}",
                    "MERCHANT_MATCH",
                    "CLOSE_TIME: ${timeDiff / 1000}s"
                ),
                conflictingSignals = listOf("INSUFFICIENT_IDENTITY_EVIDENCE: lacking instrument suffix or UPI ID with differing timestamps"),
                timeDifferenceMillis = timeDiff,
                reason = "Matching amount, direction, and merchant with close timestamps but lacking corroborating instrument or reference identity"
            )
        }

        val hasAnyCorroboratingIdentity = candAccount != null || existAccount != null ||
            candCard != null || existCard != null ||
            candUpi != null || existUpi != null ||
            !candStruct.referenceId.isNullOrBlank() || !existing.referenceId.isNullOrBlank() ||
            !candStruct.utr.isNullOrBlank() || !existing.utr.isNullOrBlank() ||
            !candStruct.rrn.isNullOrBlank() || !existing.rrn.isNullOrBlank() ||
            !candStruct.upiTransactionId.isNullOrBlank() || !existing.upiTransactionId.isNullOrBlank()

        val isStrongFingerprint = when {
            bothDateOnly -> false // Never auto-merge two date-only records without a reliable reference!
            sameMerchant && (sameInstrument || sameUpiId) -> true
            // Date-only SMS + timed live notification (cross-source/provider, same merchant, arrival within 15m)
            anyDateOnly && sameMerchant && arrivalDiff <= FINGERPRINT_CORRELATION_WINDOW_MS -> true
            // Cross-provider missing-merchant correlation requires matching instrument type (not sameChannelAndProvider!)
            sameInstrument && (candStruct.merchant == null || existing.merchant == null) && effectiveTimeDiff <= FINGERPRINT_CORRELATION_WINDOW_MS -> true
            sameUpiId -> true
            // Simultaneous cross-provider/cross-source push + bank alert (<=5s) requires at least one
            // corroborating identity field (account/card/UPI/ref); proximity alone never auto-merges!
            sameMerchant && !anyDateOnly && hasAnyCorroboratingIdentity &&
                (!sameProvider || isCrossSource) && timeDiff <= CROSS_CHANNEL_INSTANT_WINDOW_MS -> true
            // Exact simultaneous explicit date+time across distinct providers requires corroborating identity.
            sameMerchant && !anyDateOnly && hasAnyCorroboratingIdentity &&
                candPrec == TimestampPrecision.EXPLICIT_DATE_TIME &&
                existPrec == TimestampPrecision.EXPLICIT_DATE_TIME &&
                timeDiff == 0L -> true
            else -> false
        }

        if (isStrongFingerprint) {
            val matchingSignals = mutableListOf(
                "AMOUNT_MATCH",
                "DIRECTION_MATCH: ${candStruct.direction}",
                "TIME_COMPATIBLE: ${effectiveTimeDiff / 1000}s <= ${FINGERPRINT_CORRELATION_WINDOW_MS / 1000}s"
            )
            if (sameMerchant) matchingSignals.add("MERCHANT_MATCH")
            if (sameInstrument) matchingSignals.add("INSTRUMENT_SUFFIX_MATCH")
            if (sameUpiId) matchingSignals.add("UPI_ID_MATCH")

            return TransactionDeduplicationResult(
                candidate = candidate,
                decision = DedupDecision.CORRELATED,
                strategy = MatchStrategy.STRONG_FINGERPRINT,
                matchedRecordId = existing.id,
                matchedRecord = existing,
                matchingSignals = matchingSignals,
                correlationEvidence = "Multi-attribute fingerprint match across sources (${candStruct.packageName} <-> ${existing.sourceType})",
                timeDifferenceMillis = effectiveTimeDiff,
                reason = "Strong multi-attribute fingerprint match with compatible timing"
            )
        }

        return null
    }

    private fun sameCalendarDay(a: Long, b: Long): Boolean {
        val ca = Calendar.getInstance().apply { timeInMillis = a }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
            ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }

    /**
     * Extracts all candidate reference strings for reference-based matching.
     */
    internal fun extractReferenceSet(c: StructuredTransactionCandidate): Set<String> {
        val set = mutableSetOf<String>()
        c.referenceId?.trim()?.let { if (it.length >= 4) set.add(it) }
        c.upiTransactionId?.trim()?.let { if (it.length >= 4) set.add(it) }
        c.utr?.trim()?.let { if (it.length >= 4) set.add(it) }
        c.rrn?.trim()?.let { if (it.length >= 4) set.add(it) }
        return set
    }

    /**
     * Extracts all reference strings from a [TransactionRecord].
     */
    internal fun extractReferenceSet(r: TransactionRecord): Set<String> {
        val set = mutableSetOf<String>()
        for (event in r.evidence) {
            listOfNotNull(event.referenceId, event.utr, event.rrn, event.upiTransactionId)
                .map { it.trim() }.filterTo(set) { it.length >= 4 }
        }
        r.referenceId?.trim()?.let { if (it.length >= 4) set.add(it) }
        r.upiTransactionId?.trim()?.let { if (it.length >= 4) set.add(it) }
        r.utr?.trim()?.let { if (it.length >= 4) set.add(it) }
        r.rrn?.trim()?.let { if (it.length >= 4) set.add(it) }
        return set
    }

    /**
     * Normalizes a merchant string for deterministic comparison.
     * Trims whitespace, lowercases, and collapses internal spaces.
     */
    fun cleanMerchant(merchant: String?): String? {
        if (merchant.isNullOrBlank()) return null
        return merchant.trim().lowercase().replace(Regex("\\s+"), " ")
    }
}
