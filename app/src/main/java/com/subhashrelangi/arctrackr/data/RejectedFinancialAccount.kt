package com.subhashrelangi.arctrackr.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry
import com.subhashrelangi.arctrackr.engine.account.InstrumentType

/**
 * Room entity representing an explicitly rejected financial account identity (Phase 1.10.2 Batch 2 / AID-006).
 *
 * Semantics:
 * - Means: "I do not own this financial account. Do not automatically register or link this identity again."
 * - Uses canonical identity `${institutionId}_${instrumentType}_${safeSuffix}` (provider-aware for wallets,
 *   `"cash_liquid"` for cash).
 * - Never suppresses unrelated accounts sharing the same suffix or institution.
 * - Never stores raw SMS, full account numbers, card numbers, OTPs, PINs, CVVs, or credentials.
 */
@Entity(
    tableName = "rejected_financial_accounts",
    indices = [
        Index(value = ["accountSuffix"]),
        Index(value = ["institutionId"]),
        Index(value = ["instrumentType"]),
        Index(value = ["institutionId", "instrumentType", "accountSuffix"], unique = true)
    ]
)
data class RejectedFinancialAccount(
    @PrimaryKey
    val id: String,
    val institutionId: String? = null,
    val instrumentType: InstrumentType = InstrumentType.BANK_ACCOUNT,
    val accountSuffix: String = "",
    val rejectedAtMillis: Long = System.currentTimeMillis(),
    val reason: String = REASON_USER_REJECTED,
    val displayLabel: String? = null
) {
    companion object {
        const val REASON_USER_REJECTED = "USER_REJECTED"
        const val REASON_USER_NOT_OWNED = "USER_NOT_OWNED"
        const val REASON_BACKUP_RESTORE = "BACKUP_RESTORE"

        /**
         * Creates a canonical [RejectedFinancialAccount] from a [KnownFinancialAccount].
         * Refuses broad suffix-only rejections without an institution ID (except CASH).
         */
        fun fromAccount(
            account: KnownFinancialAccount,
            reason: String = REASON_USER_REJECTED,
            rejectedAtMillis: Long = System.currentTimeMillis()
        ): RejectedFinancialAccount {
            return create(
                institutionId = account.institutionId,
                instrumentType = account.instrumentType,
                accountSuffix = account.accountSuffix,
                reason = reason,
                displayLabel = account.institutionName,
                rejectedAtMillis = rejectedAtMillis
            )
        }

        /**
         * Creates a sanitized, canonical [RejectedFinancialAccount].
         *
         * Enforces collision safety:
         * - BANK_ACCOUNT and CARD require a canonical non-blank institutionId AND a safe 3–4 digit suffix.
         * - WALLET requires a canonical non-blank provider institutionId.
         * - CASH uses canonical `"cash"` / `"cash_liquid"`.
         */
        fun create(
            institutionId: String?,
            instrumentType: InstrumentType,
            accountSuffix: String = "",
            reason: String = REASON_USER_REJECTED,
            displayLabel: String? = null,
            rejectedAtMillis: Long = System.currentTimeMillis()
        ): RejectedFinancialAccount {
            val cleanInstId = when (instrumentType) {
                InstrumentType.CASH -> "cash"
                InstrumentType.UNKNOWN -> {
                    throw IllegalArgumentException("Cannot reject UNKNOWN instrument type without explicit classification")
                }
                else -> CanonicalInstitutionRegistry.canonicalStorageId(institutionId, instrumentType)
                    ?: throw IllegalArgumentException("Cannot reject an account without a canonical institution identifier")
            }

            val safeSuffix = when (instrumentType) {
                InstrumentType.CASH -> ""
                InstrumentType.WALLET -> {
                    val clean = if (accountSuffix.isNotBlank()) {
                        AccountIdentityExtractor.safeSuffix(accountSuffix) ?: accountSuffix.filter { it.isDigit() }
                    } else ""
                    if (clean.length >= 4) clean.takeLast(4) else clean
                }
                InstrumentType.BANK_ACCOUNT, InstrumentType.CARD -> {
                    AccountIdentityExtractor.safeSuffix(accountSuffix)
                        ?: accountSuffix.filter { it.isDigit() }.takeIf { it.length in 3..4 }
                        ?: throw IllegalArgumentException("Cannot reject $instrumentType without a valid 3-4 digit suffix")
                }
                InstrumentType.UNKNOWN -> {
                    throw IllegalArgumentException("Cannot reject UNKNOWN instrument type without explicit classification")
                }
            }

            val id = KnownFinancialAccount.generateId(cleanInstId, instrumentType, safeSuffix)
            val sanitizedLabel = displayLabel?.trim()?.take(64)?.takeUnless { it.isBlank() }
            val safeReason = reason.trim().ifBlank { REASON_USER_REJECTED }.take(48)

            return RejectedFinancialAccount(
                id = id,
                institutionId = cleanInstId,
                instrumentType = instrumentType,
                accountSuffix = safeSuffix,
                rejectedAtMillis = rejectedAtMillis,
                reason = safeReason,
                displayLabel = sanitizedLabel
            )
        }
    }
}
