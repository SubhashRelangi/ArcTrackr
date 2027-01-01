package com.subhashrelangi.arctrackr.engine.finance

import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.AccountMetadata
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReconciliationState
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import java.math.BigDecimal
import java.util.Calendar
import java.util.TimeZone

/**
 * Computed hybrid balance snapshot for a single financial account (Phase 1.9.4).
 *
 * Invariants:
 * - Never substitutes `0` for an unknown balance (`balancePaise == null` when `UNKNOWN`).
 * - Never treats `CREDIT_LIMIT`, `AVAILABLE_CREDIT`, `STATEMENT_AMOUNT`, `MINIMUM_DUE`, or
 *   `TOTAL_DUE` as liquid cash.
 * - Never double-applies the transaction that generated the anchor observation.
 * - Uses checked `Long` integer-paise arithmetic; downgrades safely on overflow.
 * - Older historical observations never regress a newer reliable anchor.
 */
data class ComputedAccountBalance(
    val accountId: String,
    val instrumentType: InstrumentType,
    val isCreditCard: Boolean,
    val balancePaise: Long?,
    val reliability: BalanceReliabilityState,
    val reconciliationState: BalanceReconciliationState,
    val discrepancyPaise: Long? = null,
    val anchorObservation: AccountBalanceObservation? = null,
    val asOfMillis: Long? = null,
    val creditLimitPaise: Long? = null,
    val availableCreditPaise: Long? = null,
    val statementAmountPaise: Long? = null,
    val minimumDuePaise: Long? = null,
    val totalDuePaise: Long? = null,
    val appliedMovementCount: Int = 0,
    val recordedMovementPaise: Long = 0L
) {
    val isKnown: Boolean get() = balancePaise != null && reliability != BalanceReliabilityState.UNKNOWN
    val isVerified: Boolean get() = reliability == BalanceReliabilityState.VERIFIED
    val isEstimated: Boolean get() = reliability == BalanceReliabilityState.ESTIMATED
    val isManual: Boolean get() = reliability == BalanceReliabilityState.MANUAL

    fun isStale(
        nowMillis: Long = System.currentTimeMillis(),
        thresholdMillis: Long = DEFAULT_STALE_THRESHOLD_MS
    ): Boolean {
        val ts = asOfMillis ?: return false
        return isKnown && (nowMillis - ts) > thresholdMillis
    }

    companion object {
        const val DEFAULT_STALE_THRESHOLD_MS: Long = 30L * 24L * 60L * 60L * 1000L
    }
}

/**
 * Portfolio-level hybrid balance aggregate separating liquid assets, liabilities,
 * credit limits, and recorded net movements (Policy A).
 */
data class PortfolioBalanceSummary(
    val accountBalances: List<ComputedAccountBalance>,
    val liquidAssetsPaise: Long?,
    val creditCardLiabilitiesPaise: Long?,
    val netWorthPaise: Long?,
    val totalCreditLimitPaise: Long?,
    val totalAvailableCreditPaise: Long?,
    val trackedLiquidAccountCount: Int,
    val knownLiquidAccountCount: Int,
    val unknownLiquidAccountCount: Int,
    val trackedCardCount: Int,
    val knownCardCount: Int,
    val unknownCardCount: Int = 0,
    val isPartialAssetCoverage: Boolean = false,
    val isPartialLiabilityCoverage: Boolean = false,
    val isPartialCoverage: Boolean
)

object HybridAccountBalanceEngine {

    private fun sameCalendarDay(t1: Long, t2: Long, tz: TimeZone): Boolean {
        val c1 = Calendar.getInstance(tz).apply { timeInMillis = t1 }
        val c2 = Calendar.getInstance(tz).apply { timeInMillis = t2 }
        return c1.get(Calendar.YEAR) == c2.get(Calendar.YEAR) &&
            c1.get(Calendar.DAY_OF_YEAR) == c2.get(Calendar.DAY_OF_YEAR)
    }

    private fun checkedAdd(a: Long, b: Long): Long? = try {
        Math.addExact(a, b)
    } catch (_: ArithmeticException) {
        null
    }

    private fun checkedSubtract(a: Long, b: Long): Long? = try {
        Math.subtractExact(a, b)
    } catch (_: ArithmeticException) {
        null
    }

    /**
     * Deduplicates observations by `(accountId, sourceKey, balanceType)` when `sourceKey` is set.
     */
    fun deduplicateObservations(observations: List<AccountBalanceObservation>): List<AccountBalanceObservation> {
        val seen = mutableSetOf<Triple<String, String, String>>()
        val result = mutableListOf<AccountBalanceObservation>()
        for (o in observations.sortedWith(
            compareByDescending<AccountBalanceObservation> { it.effectiveAtMillis }
                .thenByDescending { it.observedAtMillis }
                .thenByDescending { BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual == true }
        )) {
            val key = o.sourceKey?.takeIf { it.isNotBlank() }
            if (key != null) {
                val sig = Triple(o.accountId, key, o.balanceType)
                if (!seen.add(sig)) continue
            }
            result.add(o)
        }
        return result
    }

    private fun sortAnchorsChronological(anchors: List<AccountBalanceObservation>): List<AccountBalanceObservation> =
        anchors.sortedWith(
            compareBy<AccountBalanceObservation> { it.effectiveAtMillis }
                .thenBy { BalanceObservationType.fromNameOrNull(it.balanceType)?.isManual == true }
                .thenBy { it.observedAtMillis }
                .thenBy { it.id }
        )

    private fun latestSecondary(
        observations: List<AccountBalanceObservation>,
        type: BalanceObservationType
    ): Long? = observations
        .filter { it.balanceType == type.name }
        .maxWithOrNull(compareBy<AccountBalanceObservation> { it.effectiveAtMillis }.thenBy { it.observedAtMillis })
        ?.amountMinor

    private fun isEligibleSubsequentTx(
        tx: Expense,
        accountId: String,
        anchor: AccountBalanceObservation,
        uniqueSuffixToAccountId: Map<String, String>
    ): Boolean {
        if (anchor.transactionId != null && tx.id == anchor.transactionId) return false
        val matchesAccount = if (!tx.accountId.isNullOrBlank()) {
            tx.accountId == accountId
        } else {
            val suffix = tx.accountSuffix?.trim()
            !suffix.isNullOrBlank() && uniqueSuffixToAccountId[suffix] == accountId
        }
        if (!matchesAccount) return false
        if (tx.dateMillis <= anchor.effectiveAtMillis) return false
        return when (FinancialSummaryEngine.classify(tx)) {
            FinancialClassification.ORDINARY_DEBIT,
            FinancialClassification.ORDINARY_CREDIT,
            FinancialClassification.REFUND_OFFSET,
            FinancialClassification.INTERNAL_OUT,
            FinancialClassification.INTERNAL_IN -> tx.amount.isFinite() && tx.amount > 0.0
            else -> false
        }
    }

    private fun txDeltaPaise(tx: Expense, isCreditCard: Boolean): Long? {
        val paise = FinancialMoney.toPaiseOrNull(tx) ?: return null
        val cls = FinancialSummaryEngine.classify(tx)
        return if (isCreditCard) {
            // For credit card liability: purchases INCREASE outstanding; repayments/refunds DECREASE it.
            when (cls) {
                FinancialClassification.ORDINARY_DEBIT -> paise
                FinancialClassification.ORDINARY_CREDIT,
                FinancialClassification.REFUND_OFFSET,
                FinancialClassification.INTERNAL_IN -> -paise
                else -> 0L
            }
        } else {
            // For liquid accounts (bank/wallet/cash): inflows INCREASE balance; outflows DECREASE it.
            when (cls) {
                FinancialClassification.ORDINARY_CREDIT,
                FinancialClassification.REFUND_OFFSET,
                FinancialClassification.INTERNAL_IN -> paise
                FinancialClassification.ORDINARY_DEBIT,
                FinancialClassification.INTERNAL_OUT -> -paise
                else -> 0L
            }
        }
    }

    /**
     * Computes an authoritative [ComputedAccountBalance] for [account].
     */
    fun computeAccountBalance(
        account: KnownFinancialAccount,
        allObservations: List<AccountBalanceObservation>,
        allExpenses: List<Expense>,
        metadata: AccountMetadata? = null,
        uniqueSuffixToAccountId: Map<String, String> = emptyMap(),
        timeZone: TimeZone = FinancialPeriodEngine.defaultTimeZone()
    ): ComputedAccountBalance {
        val isCreditCard = account.instrumentType == InstrumentType.CARD &&
            metadata?.accountSubtype != "DEBIT_CARD"

        val acctObs = deduplicateObservations(allObservations.filter { it.accountId == account.id })

        val creditLimitPaise = metadata?.creditLimitMinor ?: latestSecondary(acctObs, BalanceObservationType.CREDIT_LIMIT)
        val availableCreditPaise = latestSecondary(acctObs, BalanceObservationType.AVAILABLE_CREDIT)
        val statementAmountPaise = latestSecondary(acctObs, BalanceObservationType.STATEMENT_AMOUNT)
        val minimumDuePaise = latestSecondary(acctObs, BalanceObservationType.MINIMUM_DUE)
        val totalDuePaise = latestSecondary(acctObs, BalanceObservationType.TOTAL_DUE)

        val recordedMovement = FinancialSummaryEngine.accountMovement(
            expenses = allExpenses,
            accountId = account.id,
            uniqueSuffixToAccountId = uniqueSuffixToAccountId
        ).netMovementPaise

        val anchors = sortAnchorsChronological(
            acctObs.filter { obs ->
                val type = BalanceObservationType.fromNameOrNull(obs.balanceType) ?: return@filter false
                if (isCreditCard) type.isLiabilityAnchor || type.isManual else type.isLiquidAnchor
            }
        )

        if (anchors.isEmpty()) {
            return ComputedAccountBalance(
                accountId = account.id,
                instrumentType = account.instrumentType,
                isCreditCard = isCreditCard,
                balancePaise = null,
                reliability = BalanceReliabilityState.UNKNOWN,
                reconciliationState = BalanceReconciliationState.NONE,
                creditLimitPaise = creditLimitPaise,
                availableCreditPaise = availableCreditPaise,
                statementAmountPaise = statementAmountPaise,
                minimumDuePaise = minimumDuePaise,
                totalDuePaise = totalDuePaise,
                recordedMovementPaise = recordedMovement
            )
        }

        // Compute running discrepancy from previous anchor + intervening eligible movements -> latest anchor
        val latest = anchors.last()
        val latestType = BalanceObservationType.fromNameOrNull(latest.balanceType)
        val isIntentionalManualResolution =
            latestType?.isManual == true &&
                latest.reconciliationState == BalanceReconciliationState.RECONCILED.name
        var discrepancy: Long? = null
        var reconState = if (isIntentionalManualResolution) {
            BalanceReconciliationState.RECONCILED
        } else {
            BalanceReconciliationState.NONE
        }
        if (anchors.size >= 2 && !isIntentionalManualResolution) {
            val prev = anchors[anchors.size - 2]
            var running: Long? = prev.amountMinor
            for (tx in allExpenses) {
                if (tx.dateMillis > prev.effectiveAtMillis && tx.dateMillis <= latest.effectiveAtMillis &&
                    isEligibleSubsequentTx(tx, account.id, prev, uniqueSuffixToAccountId)
                ) {
                    val delta = txDeltaPaise(tx, isCreditCard)
                    running = if (running != null && delta != null) checkedAdd(running, delta) else null
                }
            }
            if (running != null) {
                val diff = checkedSubtract(latest.amountMinor, running)
                discrepancy = diff
                if (diff != null && diff != 0L) {
                    reconState = BalanceReconciliationState.DISCREPANCY
                } else if (diff == 0L) {
                    reconState = BalanceReconciliationState.RECONCILED
                }
            }
        }

        // Check ambiguous same-day date-only transactions relative to latest anchor
        val latestPrec = TimestampPrecision.fromName(latest.timestampPrecision)
        val hasSameDayDateOnlyTx = allExpenses.any { tx ->
            val matches = if (!tx.accountId.isNullOrBlank()) {
                tx.accountId == account.id
            } else {
                val suffix = tx.accountSuffix?.trim()
                !suffix.isNullOrBlank() && uniqueSuffixToAccountId[suffix] == account.id
            }
            matches &&
                tx.id != latest.transactionId &&
                TimestampPrecision.fromName(tx.timestampPrecision).isDateOnly &&
                sameCalendarDay(tx.dateMillis, latest.effectiveAtMillis, timeZone)
        }
        val anchorIsDateOnly = latestPrec.isDateOnly

        // Apply subsequent eligible confirmed movements on top of the latest anchor
        var current: Long? = latest.amountMinor
        var appliedCount = 0
        for (tx in allExpenses.sortedBy { it.dateMillis }) {
            if (!isEligibleSubsequentTx(tx, account.id, latest, uniqueSuffixToAccountId)) continue
            val delta = txDeltaPaise(tx, isCreditCard)
            if (current == null || delta == null) {
                current = null
                break
            }
            current = checkedAdd(current, delta)
            appliedCount++
        }

        if (current == null) {
            return ComputedAccountBalance(
                accountId = account.id,
                instrumentType = account.instrumentType,
                isCreditCard = isCreditCard,
                balancePaise = null,
                reliability = BalanceReliabilityState.UNKNOWN,
                reconciliationState = BalanceReconciliationState.DISCREPANCY,
                anchorObservation = latest,
                asOfMillis = latest.effectiveAtMillis,
                creditLimitPaise = creditLimitPaise,
                availableCreditPaise = availableCreditPaise,
                statementAmountPaise = statementAmountPaise,
                minimumDuePaise = minimumDuePaise,
                totalDuePaise = totalDuePaise,
                recordedMovementPaise = recordedMovement
            )
        }

        val reliability = when {
            appliedCount > 0 -> BalanceReliabilityState.ESTIMATED
            latestType?.isManual == true -> BalanceReliabilityState.MANUAL
            hasSameDayDateOnlyTx || anchorIsDateOnly -> {
                if (reconState == BalanceReconciliationState.NONE) {
                    reconState = BalanceReconciliationState.AMBIGUOUS_ORDER
                }
                BalanceReliabilityState.ESTIMATED
            }
            else -> BalanceReliabilityState.VERIFIED
        }

        val computedAvailableCredit = if (isCreditCard && creditLimitPaise != null) {
            availableCreditPaise ?: checkedSubtract(creditLimitPaise, current)
        } else {
            availableCreditPaise
        }

        return ComputedAccountBalance(
            accountId = account.id,
            instrumentType = account.instrumentType,
            isCreditCard = isCreditCard,
            balancePaise = current,
            reliability = reliability,
            reconciliationState = reconState,
            discrepancyPaise = discrepancy,
            anchorObservation = latest,
            asOfMillis = latest.effectiveAtMillis,
            creditLimitPaise = creditLimitPaise,
            availableCreditPaise = computedAvailableCredit,
            statementAmountPaise = statementAmountPaise,
            minimumDuePaise = minimumDuePaise,
            totalDuePaise = totalDuePaise,
            appliedMovementCount = appliedCount,
            recordedMovementPaise = recordedMovement
        )
    }

    /**
     * Computes portfolio-wide liquid assets, credit-card liabilities, net worth,
     * and honest partial-coverage flags (Policy A).
     */
    fun computePortfolio(
        accounts: List<KnownFinancialAccount>,
        observations: List<AccountBalanceObservation>,
        expenses: List<Expense>,
        metadataByAccount: Map<String, AccountMetadata> = emptyMap(),
        timeZone: TimeZone = FinancialPeriodEngine.defaultTimeZone(),
        rejectedSuffixes: Set<String> = emptySet()
    ): PortfolioBalanceSummary {
        val activeAccounts = accounts.filter { metadataByAccount[it.id]?.isTracked != false && metadataByAccount[it.id]?.isArchived != true }
        val uniqueSuffixMap = activeAccounts
            .filter { it.accountSuffix.isNotBlank() && it.accountSuffix.trim() !in rejectedSuffixes }
            .groupBy { it.accountSuffix.trim() }
            .filterValues { it.size == 1 }
            .mapValues { it.value.single().id }

        val computed = activeAccounts.map { acct ->
            computeAccountBalance(
                account = acct,
                allObservations = observations,
                allExpenses = expenses,
                metadata = metadataByAccount[acct.id],
                uniqueSuffixToAccountId = uniqueSuffixMap,
                timeZone = timeZone
            )
        }

        val liquidAccounts = computed.filter { !it.isCreditCard }
        val cardAccounts = computed.filter { it.isCreditCard }

        val knownLiquid = liquidAccounts.filter { it.isKnown }
        val unknownLiquidCount = liquidAccounts.size - knownLiquid.size
        val liquidTotal: Long? = if (knownLiquid.isEmpty()) null else knownLiquid.fold<ComputedAccountBalance, Long?>(0L) { acc, item ->
            val b = item.balancePaise
            if (acc == null || b == null) null else checkedAdd(acc, b)
        }

        val knownCards = cardAccounts.filter { it.isKnown }
        val unknownCardCount = cardAccounts.size - knownCards.size
        val liabilityTotal: Long? = if (knownCards.isEmpty()) null else knownCards.fold<ComputedAccountBalance, Long?>(0L) { acc, item ->
            val b = item.balancePaise
            if (acc == null || b == null) null else checkedAdd(acc, b)
        }

        val partialAssets = unknownLiquidCount > 0 || (liquidAccounts.isNotEmpty() && liquidTotal == null)
        val partialLiabilities = unknownCardCount > 0 || (cardAccounts.isNotEmpty() && liabilityTotal == null)

        // Complete net worth is strictly NULL whenever ANY tracked liquid asset OR liability account is unknown (Fix 5).
        val netWorth: Long? = when {
            partialAssets || partialLiabilities -> null
            liquidTotal == null && cardAccounts.isEmpty() -> null
            liquidTotal != null && cardAccounts.isEmpty() -> liquidTotal
            liquidTotal != null && liabilityTotal != null -> checkedSubtract(liquidTotal, liabilityTotal)
            liquidTotal == null && liabilityTotal != null && liquidAccounts.isEmpty() -> checkedSubtract(0L, liabilityTotal)
            else -> null
        }

        // Overflow-safe aggregation for credit limits and available credit (Fix 5).
        val limitValues = cardAccounts.mapNotNull { it.creditLimitPaise }
        val totalLimit: Long? = if (limitValues.isEmpty()) null else limitValues.fold<Long, Long?>(0L) { acc, v ->
            if (acc == null) null else checkedAdd(acc, v)
        }
        val availValues = cardAccounts.mapNotNull { it.availableCreditPaise }
        val totalAvailCredit: Long? = if (availValues.isEmpty()) null else availValues.fold<Long, Long?>(0L) { acc, v ->
            if (acc == null) null else checkedAdd(acc, v)
        }

        return PortfolioBalanceSummary(
            accountBalances = computed,
            liquidAssetsPaise = liquidTotal,
            creditCardLiabilitiesPaise = liabilityTotal,
            netWorthPaise = netWorth,
            totalCreditLimitPaise = totalLimit,
            totalAvailableCreditPaise = totalAvailCredit,
            trackedLiquidAccountCount = liquidAccounts.size,
            knownLiquidAccountCount = knownLiquid.size,
            unknownLiquidAccountCount = unknownLiquidCount,
            trackedCardCount = cardAccounts.size,
            knownCardCount = knownCards.size,
            unknownCardCount = unknownCardCount,
            isPartialAssetCoverage = partialAssets,
            isPartialLiabilityCoverage = partialLiabilities,
            isPartialCoverage = partialAssets || partialLiabilities
        )
    }

    fun formatReliabilityLabel(state: BalanceReliabilityState): String = when (state) {
        BalanceReliabilityState.VERIFIED -> "Verified"
        BalanceReliabilityState.ESTIMATED -> "Estimated"
        BalanceReliabilityState.MANUAL -> "Manual"
        BalanceReliabilityState.UNKNOWN -> "Unknown"
    }

    fun paiseToDouble(paise: Long): Double = BigDecimal.valueOf(paise, 2).toDouble()
}
