package com.subhashrelangi.arctrackr.engine.finance

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.pipeline.SecondaryAmount
import com.subhashrelangi.arctrackr.engine.pipeline.SecondaryAmountType
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import java.util.UUID

/**
 * Structured balance extraction output separating unambiguous observations from
 * contradictory same-type balance conflicts (Phase 1.10.2 Batch 3.1 / BR-006).
 */
data class BalanceExtractionResult(
    val observations: List<AccountBalanceObservation>,
    val ambiguousTypes: Set<BalanceObservationType> = emptySet(),
    val counterpartySkippedCount: Int = 0
)

/**
 * Typed outcome for targeted single-expense balance recovery (Phase 1.10.3 / F103-002).
 *
 * Explicitly separates legitimate no-op outcomes from retryable transient failures so callers
 * only fall back to global recovery invalidation when a genuine retryable failure occurs.
 */
sealed class BalanceRecoveryOutcome {
    data class Recovered(val insertedCount: Int) : BalanceRecoveryOutcome()
    data class NoChange(val reason: NoChangeReason) : BalanceRecoveryOutcome()
    data class RetryableFailure(val reason: RetryableFailureReason, val cause: Throwable? = null) : BalanceRecoveryOutcome()

    enum class NoChangeReason {
        INELIGIBLE_EXPENSE,
        MISSING_ACCOUNT,
        REJECTED_ACCOUNT,
        UNSUPPORTED_INSTRUMENT,
        NO_BALANCE_EVIDENCE,
        OWNERSHIP_CONFLICT,
        AMBIGUOUS_BALANCE,
        ALREADY_CURRENT,
        STALE_SNAPSHOT
    }

    enum class RetryableFailureReason {
        PARSER_FAILURE,
        DATABASE_FAILURE
    }
}

/**
 * Extracts and persists verified balance / limit observations from parsed [StructuredTransactionCandidate]s
 * (Phase 1.9.4, FIN-044 / Phase 1.10.2 Batch 3 & 3.1, AID-008, BR-002, BR-006).
 *
 * Guarantees:
 * - Strictly ignores FAILED / DECLINED / CANCELLED transactions so rejected payments never pollute balances.
 * - Distinguishes `AVAILABLE_BALANCE`, `LEDGER_BALANCE`, `CLOSING_BALANCE`, and `OPENING_BALANCE`.
 * - Maps `previous`/`prev`/`prior`/`old` balance to `OPENING_BALANCE` so `Previous ... Current ...`
 *   never causes false ambiguity.
 * - Excludes counterparty/beneficiary balance clauses regardless of sentence order.
 * - Detects contradictory values for the same balance type and withholds them instead of letting
 *   a unique constraint pick arbitrarily.
 * - Preserves verified zero balances (`amountMinor = 0L`), distinct from unknown (`null`).
 * - Excludes non-bank/non-card balances (UPI Lite, reward points, loan outstanding, FD/RD balances).
 */
object AccountBalanceObservationRecorder {

    private val EXCLUDED_BALANCE_CONTEXT = Regex(
        """(?i)\b(?:upi\s+lite|reward|points?|fixed\s+deposit|recurring\s+deposit|fd\s+bal|rd\s+bal|loan\s+outstanding)\b"""
    )

    private val CANCELLED_TX_REGEX = Regex(
        """(?i)\b(?:cancelled|canceled)\b"""
    )

    private val PREVIOUS_BALANCE_LABEL = Regex(
        """(?i)\b(?:previous|prev\.?|prior|old|opening)\s+bal"""
    )

    private val COUNTERPARTY_BALANCE_CLAUSE = Regex(
        """(?i)\b(?:beneficiary|payee|recipient|remitter|counterparty|sender)\b[^.;\n]*\bbal(?:ance)?\b"""
    )

    private fun resolveBalanceObservationType(
        secondary: SecondaryAmount,
        isCreditCard: Boolean
    ): BalanceObservationType? {
        val rawLabel = secondary.rawText.lowercase()
        if (EXCLUDED_BALANCE_CONTEXT.containsMatchIn(rawLabel)) {
            return null
        }
        return when (secondary.type) {
            SecondaryAmountType.BALANCE -> when {
                isCreditCard -> BalanceObservationType.AVAILABLE_CREDIT
                rawLabel.contains("ledger") -> BalanceObservationType.LEDGER_BALANCE
                rawLabel.contains("closing") -> BalanceObservationType.CLOSING_BALANCE
                PREVIOUS_BALANCE_LABEL.containsMatchIn(rawLabel) || rawLabel.contains("opening") ->
                    BalanceObservationType.OPENING_BALANCE
                else -> BalanceObservationType.AVAILABLE_BALANCE
            }
            SecondaryAmountType.AVAILABLE_CREDIT -> BalanceObservationType.AVAILABLE_CREDIT
            SecondaryAmountType.LIMIT -> BalanceObservationType.CREDIT_LIMIT
            SecondaryAmountType.CARD_OUTSTANDING -> BalanceObservationType.CARD_OUTSTANDING
            SecondaryAmountType.STATEMENT_AMOUNT -> BalanceObservationType.STATEMENT_AMOUNT
            SecondaryAmountType.MINIMUM_DUE -> BalanceObservationType.MINIMUM_DUE
            SecondaryAmountType.TOTAL_DUE -> BalanceObservationType.TOTAL_DUE
            else -> null
        }
    }

    /**
     * Checks whether a candidate secondary amount appears inside a counterparty/beneficiary
     * balance clause (e.g., "Beneficiary HDFC balance Rs.9,000.").
     */
    private fun isCounterpartyBalanceClause(rawContent: String?, secondary: SecondaryAmount): Boolean {
        if (rawContent.isNullOrBlank()) return false
        if (COUNTERPARTY_BALANCE_CLAUSE.containsMatchIn(secondary.evidence)) return true
        val idx = rawContent.indexOf(secondary.rawText)
        if (idx < 0) return false
        val clauseStart = rawContent.lastIndexOfAny(charArrayOf('.', ';', '\n', '!', '?'), startIndex = (idx - 1).coerceAtLeast(0)) + 1
        val clauseEndRaw = rawContent.indexOfAny(charArrayOf('.', ';', '\n', '!', '?'), startIndex = idx)
        val clauseEnd = if (clauseEndRaw < 0) rawContent.length else clauseEndRaw
        val clause = rawContent.substring(clauseStart, clauseEnd)
        return COUNTERPARTY_BALANCE_CLAUSE.containsMatchIn(clause)
    }

    /**
     * Checks whether [rawText] contains strong institution or owner-suffix evidence that conflicts
     * with [account], preventing cross-bank or cross-suffix balance contamination.
     */
    fun hasConflictingAccountEvidence(rawText: String, account: KnownFinancialAccount, direction: TransactionDirection): Boolean {
        val instRes = CanonicalInstitutionRegistry.resolve(text = rawText, sender = null, direction = direction)
        if (instRes.hasConflict) return true
        val acctCanonical = CanonicalInstitutionRegistry.canonicalStorageId(account.institutionId, account.instrumentType)
            ?: CanonicalInstitutionRegistry.canonicalStorageId(account.institutionName, account.instrumentType)
        if (instRes.institutionId != null &&
            instRes.evidenceSource != "BODY_EXPLICIT" &&
            !acctCanonical.isNullOrBlank() &&
            !instRes.institutionId.equals(acctCanonical, ignoreCase = true)
        ) {
            return true
        }
        if ((account.instrumentType == InstrumentType.BANK_ACCOUNT || account.instrumentType == InstrumentType.CARD) &&
            account.accountSuffix.isNotBlank()
        ) {
            val ownerSuffix = AccountIdentityExtractor.resolveOwnerAccountSuffix(rawText, direction)
            if (ownerSuffix.isAmbiguous) return true
            if (ownerSuffix.suffix != null && ownerSuffix.suffix != account.accountSuffix) {
                return true
            }
        }
        return false
    }

    /**
     * Extracts candidate observations WITH explicit ambiguity detection and counterparty filtering
     * BEFORE any database unique constraint is consulted (BR-006).
     */
    fun extractObservationsWithAmbiguity(
        candidate: StructuredTransactionCandidate,
        accountId: String,
        transactionId: Int?,
        source: String,
        isCreditCard: Boolean
    ): BalanceExtractionResult {
        if (candidate.status == TransactionStatus.FAILED ||
            candidate.status == TransactionStatus.DECLINED ||
            CANCELLED_TX_REGEX.containsMatchIn(candidate.rawContent.orEmpty())
        ) {
            return BalanceExtractionResult(emptyList())
        }

        val sourceKey = candidate.sourceNotificationKey.takeIf { it.isNotBlank() }
        val groupedByType = linkedMapOf<BalanceObservationType, MutableList<Pair<Long, AccountBalanceObservation>>>()
        var counterpartySkipped = 0

        // Also scan rawContent for explicit "previous/prev/prior/old balance" amounts that the base
        // extractor's INLINE_SECONDARY_AMOUNT_PATTERN may have matched as generic "balance".
        val rawContent = candidate.rawContent.orEmpty()
        for (secondary in candidate.secondaryAmounts) {
            if (!secondary.amount.isFinite() || secondary.amount < 0.0) continue
            if (isCounterpartyBalanceClause(rawContent, secondary)) {
                counterpartySkipped++
                continue
            }
            var obsType = resolveBalanceObservationType(secondary, isCreditCard) ?: continue
            if (obsType == BalanceObservationType.AVAILABLE_BALANCE && !isCreditCard) {
                val idx = rawContent.indexOf(secondary.rawText)
                if (idx > 0) {
                    val prefix = rawContent.substring(maxOf(0, idx - 24), idx).lowercase()
                    if (Regex("""\b(?:previous|prev\.?|prior|old)\s+$""").containsMatchIn(prefix)) {
                        obsType = BalanceObservationType.OPENING_BALANCE
                    }
                }
            }
            val amountMinor = try {
                FinancialMoney.toRoundedPaise(secondary.amount)
            } catch (_: ArithmeticException) {
                continue
            }
            val obs = AccountBalanceObservation(
                id = UUID.randomUUID().toString(),
                accountId = accountId,
                amountMinor = amountMinor,
                balanceType = obsType.name,
                reliability = BalanceReliabilityState.VERIFIED.name,
                source = source,
                sourceKey = sourceKey,
                transactionId = transactionId,
                effectiveAtMillis = candidate.transactionTimestamp,
                observedAtMillis = candidate.postTime,
                timestampPrecision = candidate.timestampPrecision.name
            )
            groupedByType.getOrPut(obsType) { mutableListOf() }.add(amountMinor to obs)
        }

        val finalObservations = mutableListOf<AccountBalanceObservation>()
        val ambiguousTypes = linkedSetOf<BalanceObservationType>()
        for ((obsType, entries) in groupedByType) {
            val distinctAmounts = entries.map { it.first }.toSet()
            if (distinctAmounts.size > 1) {
                // Contradictory values for the exact same balance type -> withhold & report ambiguity!
                ambiguousTypes.add(obsType)
            } else {
                // Equivalent duplicate values (e.g. Rs.5,000 and Rs.5,000.00) collapse cleanly.
                finalObservations.add(entries.first().second)
            }
        }

        return BalanceExtractionResult(
            observations = finalObservations,
            ambiguousTypes = ambiguousTypes,
            counterpartySkippedCount = counterpartySkipped
        )
    }

    fun extractObservations(
        candidate: StructuredTransactionCandidate,
        accountId: String,
        transactionId: Int?,
        source: String,
        isCreditCard: Boolean
    ): List<AccountBalanceObservation> =
        extractObservationsWithAmbiguity(candidate, accountId, transactionId, source, isCreditCard).observations

    suspend fun recordFromCandidate(
        dao: AccountBalanceDao,
        candidate: StructuredTransactionCandidate,
        accountId: String,
        transactionId: Int?,
        source: String,
        isCreditCard: Boolean
    ): Int {
        val extraction = extractObservationsWithAmbiguity(candidate, accountId, transactionId, source, isCreditCard)
        var inserted = 0
        for (obs in extraction.observations) {
            if (dao.insertObservationIgnore(obs) > 0L) inserted++
        }
        return inserted
    }

    /**
     * Recovers skipped balance/limit observations from an already-persisted [expense] once its
     * [account] is registered or linked (Phase 1.9.7 / Phase 1.10.2 Batch 3 & 3.1).
     *
     * Uses atomic conditional SQLite insert (`insertObservationIfEligible`) when recovering
     * persisted expenses so concurrent reassignment/rejection/editing cannot attach stale observations.
     */
    /**
     * Typed variant of [recoverFromExpense] distinguishing retryable transient failures from
     * legitimate no-op outcomes (Phase 1.10.3 / F103-002).
     * Always propagates [kotlinx.coroutines.CancellationException].
     */
    suspend fun recoverFromExpenseDetailed(
        dao: AccountBalanceDao,
        account: KnownFinancialAccount,
        expense: Expense,
        accountRepository: KnownFinancialAccountRepository? = null
    ): BalanceRecoveryOutcome {
        if (expense.isPending || expense.type.equals("Unknown", ignoreCase = true)) {
            return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.INELIGIBLE_EXPENSE)
        }
        if (expense.accountId != account.id) {
            return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.INELIGIBLE_EXPENSE)
        }
        if (account.instrumentType == InstrumentType.UNKNOWN) {
            return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.UNSUPPORTED_INSTRUMENT)
        }
        if (accountRepository != null) {
            try {
                if (accountRepository.isRejected(account.id) || accountRepository.findMatchingRejection(account) != null) {
                    return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.REJECTED_ACCOUNT)
                }
                if (accountRepository.getById(account.id) == null) {
                    return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.MISSING_ACCOUNT)
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                return BalanceRecoveryOutcome.RetryableFailure(BalanceRecoveryOutcome.RetryableFailureReason.DATABASE_FAILURE, e)
            }
        }
        val raw = expense.rawText?.takeIf { it.isNotBlank() }
            ?: return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.NO_BALANCE_EVIDENCE)
        val direction = when {
            expense.type.equals("Credit", ignoreCase = true) -> TransactionDirection.CREDIT
            expense.type.equals("Debit", ignoreCase = true) -> TransactionDirection.DEBIT
            else -> TransactionDirection.UNKNOWN
        }
        if (hasConflictingAccountEvidence(raw, account, direction)) {
            return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.OWNERSHIP_CONFLICT)
        }

        val key = expense.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${expense.id}"
        val candidate = try {
            val captured = com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo(
                packageName = expense.source,
                notificationKey = key,
                postTime = expense.dateMillis,
                text = raw
            )
            val normalized = com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer.normalize(captured)
                ?: return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.NO_BALANCE_EVIDENCE)
            StructuredTransactionExtractor.extractDirect(normalized)
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (e: Exception) {
            return BalanceRecoveryOutcome.RetryableFailure(BalanceRecoveryOutcome.RetryableFailureReason.PARSER_FAILURE, e)
        }
        if (candidate.secondaryAmounts.isEmpty()) {
            return BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.NO_BALANCE_EVIDENCE)
        }
        val aligned = candidate.copy(
            transactionTimestamp = expense.dateMillis,
            timestampPrecision = com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision.fromName(expense.timestampPrecision)
        )
        val extraction = extractObservationsWithAmbiguity(
            candidate = aligned,
            accountId = account.id,
            transactionId = expense.id,
            source = expense.source.ifBlank { "SMS_HISTORY" },
            isCreditCard = account.instrumentType == InstrumentType.CARD
        )
        if (extraction.observations.isEmpty()) {
            return if (extraction.ambiguousTypes.isNotEmpty()) {
                BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.AMBIGUOUS_BALANCE)
            } else {
                BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.NO_BALANCE_EVIDENCE)
            }
        }
        val canonicalInst = CanonicalInstitutionRegistry.canonicalStorageId(account.institutionId, account.instrumentType)
        var inserted = 0
        var dupCount = 0
        var staleCount = 0
        for (obs in extraction.observations) {
            try {
                val rowId = dao.insertObservationIfEligible(
                    id = obs.id,
                    accountId = obs.accountId,
                    amountMinor = obs.amountMinor,
                    balanceType = obs.balanceType,
                    reliability = obs.reliability,
                    source = obs.source,
                    sourceKey = obs.sourceKey,
                    transactionId = expense.id,
                    effectiveAtMillis = obs.effectiveAtMillis,
                    observedAtMillis = obs.observedAtMillis,
                    timestampPrecision = obs.timestampPrecision,
                    reconciliationState = obs.reconciliationState,
                    discrepancyMinor = obs.discrepancyMinor,
                    note = obs.note,
                    expectedRawText = raw,
                    expectedInstrumentType = account.instrumentType.name,
                    expectedType = expense.type,
                    expectedDateMillis = expense.dateMillis,
                    expectedNotificationKey = expense.notificationKey,
                    expectedInstitutionId = account.institutionId,
                    expectedAccountSuffix = account.accountSuffix,
                    expectedCanonicalInstitutionId = canonicalInst,
                    expectedExpenseAccountSuffix = expense.accountSuffix,
                    expectedTimestampPrecision = expense.timestampPrecision,
                    expectedSource = expense.source
                )
                if (rowId > 0L) {
                    inserted++
                } else {
                    val exists = dao.countObservationForKey(obs.accountId, obs.sourceKey, obs.balanceType) > 0
                    if (exists) dupCount++ else staleCount++
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: Exception) {
                return BalanceRecoveryOutcome.RetryableFailure(BalanceRecoveryOutcome.RetryableFailureReason.DATABASE_FAILURE, e)
            }
        }
        return when {
            inserted > 0 -> BalanceRecoveryOutcome.Recovered(inserted)
            staleCount > 0 -> BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.STALE_SNAPSHOT)
            dupCount > 0 -> BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.ALREADY_CURRENT)
            else -> BalanceRecoveryOutcome.NoChange(BalanceRecoveryOutcome.NoChangeReason.NO_BALANCE_EVIDENCE)
        }
    }

    suspend fun recoverFromExpense(
        dao: AccountBalanceDao,
        account: KnownFinancialAccount,
        expense: Expense,
        accountRepository: KnownFinancialAccountRepository? = null
    ): Int = when (val outcome = recoverFromExpenseDetailed(dao, account, expense, accountRepository)) {
        is BalanceRecoveryOutcome.Recovered -> outcome.insertedCount
        else -> 0
    }

    suspend fun recoverFromExpenses(
        dao: AccountBalanceDao,
        account: KnownFinancialAccount,
        expenses: List<Expense>,
        accountRepository: KnownFinancialAccountRepository? = null
    ): Int {
        var total = 0
        for (exp in expenses) {
            total += recoverFromExpense(dao, account, exp, accountRepository)
        }
        return total
    }
}
