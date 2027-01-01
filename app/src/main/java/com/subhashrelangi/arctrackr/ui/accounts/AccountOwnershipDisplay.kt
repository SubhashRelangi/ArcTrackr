package com.subhashrelangi.arctrackr.ui.accounts

import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipSummary
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.FinancialMoney
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure, deterministic display-label and formatting policy for ArcTrackr account ownership UI
 * (Phase 1.10.3 Batch 2A).
 *
 * Strictly separates:
 * - User-confirmed ownership vs extraction confidence.
 * - Unknown balance ("Balance unavailable") vs confirmed zero balance ("₹0.00").
 * - Balance vs recorded net movement (never substitutes movement for balance).
 * - Period-scoped vs all-time linked transaction counts.
 */
object AccountOwnershipDisplay {

    const val BALANCE_UNAVAILABLE = "Balance unavailable"
    const val NO_LINKED_TRANSACTIONS = "No linked transactions yet"
    const val NEEDS_REVIEW_MESSAGE = "This account needs review"
    const val ACCOUNT_UNAVAILABLE_MESSAGE = "This account is no longer available"

    fun ownershipLabel(state: AccountOwnershipState): String = when (state) {
        AccountOwnershipState.USER_CONFIRMED -> "Confirmed"
        AccountOwnershipState.DETECTED_UNCONFIRMED -> "Detected"
        AccountOwnershipState.CONFLICTED -> "Needs review"
        AccountOwnershipState.UNRESOLVED -> "Unresolved"
        AccountOwnershipState.REJECTED -> "Rejected"
    }

    fun ownershipAccessibilityDescription(state: AccountOwnershipState): String = when (state) {
        AccountOwnershipState.USER_CONFIRMED -> "Ownership confirmed by user"
        AccountOwnershipState.DETECTED_UNCONFIRMED -> "Detected automatically, awaiting user confirmation"
        AccountOwnershipState.CONFLICTED -> "Needs review due to conflicting identity evidence"
        AccountOwnershipState.UNRESOLVED -> "Account identity unresolved"
        AccountOwnershipState.REJECTED -> "Account rejected by user"
    }

    fun instrumentTypeLabel(type: InstrumentType): String = when (type) {
        InstrumentType.BANK_ACCOUNT -> "Bank Account"
        InstrumentType.CARD -> "Credit Card"
        InstrumentType.WALLET -> "Digital Wallet"
        InstrumentType.CASH -> "Cash Account"
        InstrumentType.UNKNOWN -> "Unresolved Account"
    }

    fun maskedIdentifier(account: KnownFinancialAccount): String {
        val clean = account.accountSuffix.trim().filter { it.isLetterOrDigit() }
        return when {
            clean.isNotEmpty() -> "••••${clean.takeLast(4)}"
            account.instrumentType == InstrumentType.WALLET -> "Wallet"
            account.instrumentType == InstrumentType.CASH -> "Cash"
            else -> "No suffix"
        }
    }

    fun balanceDisplayText(summary: AccountOwnershipSummary): String {
        val paise = summary.latestBalancePaise
        return if (!summary.isBalanceKnown || paise == null) {
            BALANCE_UNAVAILABLE
        } else {
            FinancialMoney.formatPaise(paise, alwaysShowPaise = true)
        }
    }

    fun balanceDisplayText(balancePaise: Long?, isBalanceKnown: Boolean): String =
        if (!isBalanceKnown || balancePaise == null) {
            BALANCE_UNAVAILABLE
        } else {
            FinancialMoney.formatPaise(balancePaise, alwaysShowPaise = true)
        }

    fun balanceReliabilityLabel(
        reliability: BalanceReliabilityState,
        isBalanceKnown: Boolean,
        isStale: Boolean,
        anchorObservationType: String? = null
    ): String {
        if (!isBalanceKnown) return "Unknown"
        val base = when (reliability) {
            BalanceReliabilityState.MANUAL -> "Manual"
            BalanceReliabilityState.VERIFIED -> if (anchorObservationType == "CARD_OUTSTANDING") "Statement" else "Bank-reported"
            BalanceReliabilityState.ESTIMATED -> "Estimated"
            BalanceReliabilityState.UNKNOWN -> "Unknown"
        }
        return if (isStale) "$base • Stale" else base
    }

    fun balanceSourceLabel(source: String?): String = when (source?.uppercase(Locale.US)) {
        "USER_MANUAL" -> "Manual entry"
        "SMS", "HISTORICAL_SMS" -> "SMS alert"
        "NOTIFICATION", "LIVE_NOTIFICATION" -> "Notification"
        null, "" -> "Unavailable"
        else -> source.replace('_', ' ').lowercase(Locale.US).replaceFirstChar { it.uppercase(Locale.US) }
    }

    /**
     * Truthful hero title for a selected Home wallet card (resolves U-07).
     * Never labels a reliable balance as "NET MOVEMENT".
     */
    fun homeCardHeroTitle(
        cardName: String,
        hasReliableBalance: Boolean,
        reliability: BalanceReliabilityState,
        isCreditCard: Boolean
    ): String {
        val prefix = cardName.trim().uppercase(Locale.US).ifBlank { "ACCOUNT" }
        return when {
            !hasReliableBalance -> "$prefix • $BALANCE_UNAVAILABLE"
            isCreditCard && reliability == BalanceReliabilityState.ESTIMATED -> "$prefix • ESTIMATED OUTSTANDING"
            isCreditCard -> "$prefix • OUTSTANDING BALANCE"
            reliability == BalanceReliabilityState.MANUAL -> "$prefix • MANUAL BALANCE"
            reliability == BalanceReliabilityState.ESTIMATED -> "$prefix • ESTIMATED BALANCE"
            else -> "$prefix • ACCOUNT BALANCE"
        }
    }

    fun formatAsOfLabel(millis: Long?): String? {
        if (millis == null || millis <= 0L) return null
        val fmt = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US)
        return fmt.format(Date(millis))
    }

    fun formatShortDate(millis: Long?): String? {
        if (millis == null || millis <= 0L) return null
        val fmt = SimpleDateFormat("dd MMM yyyy", Locale.US)
        return fmt.format(Date(millis))
    }

    fun transactionCountLabel(count: Int, scopeLabel: String? = null): String {
        val noun = if (count == 1) "txn" else "txns"
        return if (scopeLabel.isNullOrBlank()) "$count $noun" else "$count $noun ($scopeLabel)"
    }
}
