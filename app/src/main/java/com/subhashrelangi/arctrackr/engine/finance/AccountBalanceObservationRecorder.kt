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
 * Extracts and persists verified balance / limit observations from parsed [StructuredTransactionCandidate]s
 * (Phase 1.9.4, FIN-044 / Phase 1.10.2 Batch 3, AID-008).
 *
 * Guarantees:
 * - Strictly ignores FAILED / DECLINED / CANCELLED transactions so rejected payments never pollute balances.
 * - Distinguishes `AVAILABLE_BALANCE`, `LEDGER_BALANCE`, `CLOSING_BALANCE`, and `OPENING_BALANCE`.
 * - Preserves verified zero balances (`amountMinor = 0L`), distinct from unknown (`null`).
 * - Excludes non-bank/non-card balances (UPI Lite, reward points, loan outstanding, FD/RD balances).
 * - Verifies account existence, non-rejection, and non-conflicting institution/suffix evidence during recovery.
 * - Deduplicates observations by `(accountId, sourceKey, balanceType)`.
 */
object AccountBalanceObservationRecorder {

    private val EXCLUDED_BALANCE_CONTEXT = Regex(
        """(?i)\b(?:upi\s+lite|reward|points?|fixed\s+deposit|recurring\s+deposit|fd\s+bal|rd\s+bal|loan\s+outstanding)\b"""
    )

    private val CANCELLED_TX_REGEX = Regex(
        """(?i)\b(?:cancelled|canceled)\b"""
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
                rawLabel.contains("opening") -> BalanceObservationType.OPENING_BALANCE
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

    fun extractObservations(
        candidate: StructuredTransactionCandidate,
        accountId: String,
        transactionId: Int?,
        source: String,
        isCreditCard: Boolean
    ): List<AccountBalanceObservation> {
        if (candidate.status == TransactionStatus.FAILED ||
            candidate.status == TransactionStatus.DECLINED ||
            CANCELLED_TX_REGEX.containsMatchIn(candidate.rawContent.orEmpty())
        ) {
            return emptyList()
        }
        val sourceKey = candidate.sourceNotificationKey.takeIf { it.isNotBlank() }
        val result = mutableListOf<AccountBalanceObservation>()
        for (secondary in candidate.secondaryAmounts) {
            if (!secondary.amount.isFinite() || secondary.amount < 0.0) continue
            val obsType = resolveBalanceObservationType(secondary, isCreditCard) ?: continue
            val amountMinor = try {
                FinancialMoney.toRoundedPaise(secondary.amount)
            } catch (_: ArithmeticException) {
                continue
            }
            result.add(
                AccountBalanceObservation(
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
            )
        }
        return result
    }

    suspend fun recordFromCandidate(
        dao: AccountBalanceDao,
        candidate: StructuredTransactionCandidate,
        accountId: String,
        transactionId: Int?,
        source: String,
        isCreditCard: Boolean
    ): Int {
        val observations = extractObservations(candidate, accountId, transactionId, source, isCreditCard)
        var inserted = 0
        for (obs in observations) {
            if (dao.insertObservationIgnore(obs) > 0L) inserted++
        }
        return inserted
    }

    /**
     * Recovers skipped balance/limit observations from an already-persisted [expense] once its
     * [account] is registered or linked (Phase 1.9.7 / Phase 1.10.2 Batch 3).
     *
     * Guarantees:
     * - Reuses existing `expense.rawText` via [StructuredTransactionExtractor] (no SMS rescan).
     * - Strictly idempotent via `(accountId, sourceKey, balanceType)` unique index.
     * - Skips pending, Unknown direction, failed/declined/cancelled, blank rawText, mismatched accountId,
     *   deleted/rejected accounts (when [accountRepository] provided), and conflicting bank/suffix text.
     * - Links `transactionId = expense.id` so the originating transaction is never double-applied.
     * - Never stores raw text in `account_balance_observations`.
     */
    suspend fun recoverFromExpense(
        dao: AccountBalanceDao,
        account: KnownFinancialAccount,
        expense: Expense,
        accountRepository: KnownFinancialAccountRepository? = null
    ): Int {
        if (expense.isPending || expense.type.equals("Unknown", ignoreCase = true)) return 0
        if (expense.accountId != account.id) return 0
        if (account.instrumentType == InstrumentType.UNKNOWN) return 0
        if (accountRepository != null) {
            if (accountRepository.isRejected(account.id)) return 0
            if (accountRepository.findMatchingRejection(account) != null) return 0
            if (accountRepository.getById(account.id) == null) return 0
        }
        val raw = expense.rawText?.takeIf { it.isNotBlank() } ?: return 0
        val direction = when {
            expense.type.equals("Credit", ignoreCase = true) -> TransactionDirection.CREDIT
            expense.type.equals("Debit", ignoreCase = true) -> TransactionDirection.DEBIT
            else -> TransactionDirection.UNKNOWN
        }
        if (hasConflictingAccountEvidence(raw, account, direction)) return 0

        val key = expense.notificationKey.takeIf { it.isNotBlank() } ?: "exp_${expense.id}"
        val candidate = try {
            val captured = com.subhashrelangi.arctrackr.engine.pipeline.CapturedNotificationInfo(
                packageName = expense.source,
                notificationKey = key,
                postTime = expense.dateMillis,
                text = raw
            )
            val normalized = com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer.normalize(captured)
                ?: return 0
            StructuredTransactionExtractor.extractDirect(normalized)
        } catch (_: Exception) {
            return 0
        }
        if (candidate.secondaryAmounts.isEmpty()) return 0
        val aligned = candidate.copy(
            transactionTimestamp = expense.dateMillis,
            timestampPrecision = com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision.fromName(expense.timestampPrecision)
        )
        return recordFromCandidate(
            dao = dao,
            candidate = aligned,
            accountId = account.id,
            transactionId = expense.id,
            source = expense.source.ifBlank { "SMS_HISTORY" },
            isCreditCard = account.instrumentType == InstrumentType.CARD
        )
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
