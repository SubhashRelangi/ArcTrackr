package com.subhashrelangi.arctrackr.engine.finance

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.engine.pipeline.SecondaryAmountType
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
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
                SecondaryAmountType.LIMIT -> BalanceObservationType.CREDIT_LIMIT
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
}
