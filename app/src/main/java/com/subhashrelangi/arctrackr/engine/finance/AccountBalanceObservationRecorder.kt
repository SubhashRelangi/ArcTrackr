package com.subhashrelangi.arctrackr.engine.finance

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.pipeline.SecondaryAmountType
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionExtractor
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionStatus
import java.util.UUID

/**
 * Extracts and persists verified balance / limit observations from parsed [StructuredTransactionCandidate]s
 * (Phase 1.9.4, FIN-044).
 *
 * Strictly ignores FAILED / DECLINED transactions so rejected payments never pollute account balances (Scenario O).
 * Deduplicates observations by `(accountId, sourceKey, balanceType)`.
 */
object AccountBalanceObservationRecorder {

    fun extractObservations(
        candidate: StructuredTransactionCandidate,
        accountId: String,
        transactionId: Int?,
        source: String,
        isCreditCard: Boolean
    ): List<AccountBalanceObservation> {
        if (candidate.status == TransactionStatus.FAILED || candidate.status == TransactionStatus.DECLINED) {
            return emptyList()
        }
        val sourceKey = candidate.sourceNotificationKey.takeIf { it.isNotBlank() }
        val result = mutableListOf<AccountBalanceObservation>()
        for (secondary in candidate.secondaryAmounts) {
            if (!secondary.amount.isFinite()) continue
            val obsType = when (secondary.type) {
                SecondaryAmountType.BALANCE ->
                    if (isCreditCard) BalanceObservationType.AVAILABLE_CREDIT
                    else BalanceObservationType.AVAILABLE_BALANCE
                SecondaryAmountType.AVAILABLE_CREDIT -> BalanceObservationType.AVAILABLE_CREDIT
                SecondaryAmountType.LIMIT -> BalanceObservationType.CREDIT_LIMIT
                SecondaryAmountType.CARD_OUTSTANDING -> BalanceObservationType.CARD_OUTSTANDING
                SecondaryAmountType.STATEMENT_AMOUNT -> BalanceObservationType.STATEMENT_AMOUNT
                SecondaryAmountType.MINIMUM_DUE -> BalanceObservationType.MINIMUM_DUE
                SecondaryAmountType.TOTAL_DUE -> BalanceObservationType.TOTAL_DUE
                else -> continue
            }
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
     * [account] is registered or linked (Phase 1.9.7).
     *
     * Guarantees:
     * - Reuses existing `expense.rawText` via [StructuredTransactionExtractor] (no SMS rescan).
     * - Strictly idempotent via `(accountId, sourceKey, balanceType)` unique index.
     * - Skips pending, failed/declined, blank rawText, and mismatched account rows.
     * - Links `transactionId = expense.id` so the originating transaction is never double-applied.
     * - Never stores raw text in `account_balance_observations`.
     */
    suspend fun recoverFromExpense(
        dao: AccountBalanceDao,
        account: KnownFinancialAccount,
        expense: Expense
    ): Int {
        if (expense.isPending) return 0
        if (expense.accountId != account.id) return 0
        val raw = expense.rawText?.takeIf { it.isNotBlank() } ?: return 0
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
        expenses: List<Expense>
    ): Int {
        var total = 0
        for (exp in expenses) {
            total += recoverFromExpense(dao, account, exp)
        }
        return total
    }
}
