package com.subhashrelangi.arctrackr.engine.account

import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder
import com.subhashrelangi.arctrackr.security.SecureLogger

/**
 * Result metrics returned by [AccountReconciliationBackfiller.backfill].
 */
data class BackfillResult(
    val processedCount: Int = 0,
    val reconciledCount: Int = 0,
    val ambiguousCount: Int = 0,
    val unmatchedCount: Int = 0,
    val noAccountDataCount: Int = 0,
    val skippedAlreadyResolvedCount: Int = 0
)

/**
 * Milestone 5: Safe, deterministic backfiller for linking unresolved [Expense] records
 * to [KnownFinancialAccount] records.
 *
 * Guarantees:
 * 1. ZERO GUESSING: Only deterministic suffix and instrument evidence can establish a link.
 * 2. PROHIBITED SIGNALS: Never links based solely on amount, merchant, date, timestamp, or proximity.
 * 3. STRICT AMBIGUITY HANDLING: If multiple known accounts share the suffix without disambiguating signal,
 *    leaves [Expense.accountId] as null.
 * 4. IDEMPOTENT: Never overwrites an already resolved [Expense.accountId].
 * 5. PRIVACY: Suffixes are restricted to safe 3–4 digits; full account numbers are never parsed or stored.
 */
class AccountReconciliationBackfiller(
    private val expenseDao: ExpenseDao,
    private val accountRepository: KnownFinancialAccountRepository,
    private val accountMatcher: KnownFinancialAccountMatcher? = null,
    private val accountBalanceDao: AccountBalanceDao? = null
) {

    companion object {
        private const val TAG = "AccountReconciliationBackfiller"
        private val NOTE_ACCOUNT_SUFFIX_REGEX = Regex("""(?i)(?:A/c:\s*XX|Card:\s*XX)(\d{3,4})\b""")
        private val MASKED_PATTERN = Regex("""(?i)(?:[Xx*]{3,}|(?:A/c|Account|Acct|Card)[\s.:#]*[Xx*]*)(\d{3,4})\b""")
    }

    /**
     * Executes safe, idempotent backfill across all expenses currently missing an account link.
     */
    suspend fun backfill(): BackfillResult {
        val unresolvedExpenses = expenseDao.getExpensesWithoutAccount()
        SecureLogger.i(TAG, "Starting safe backfill for ${unresolvedExpenses.size} unresolved expenses")

        var reconciledCount = 0
        var ambiguousCount = 0
        var unmatchedCount = 0
        var noAccountDataCount = 0

        for (expense in unresolvedExpenses) {
            // Invariant guard: strictly skip if accountId is already set
            if (expense.accountId != null) {
                continue
            }

            val outcome = backfillSingleExpense(expense)
            when (outcome) {
                Outcome.RECONCILED -> reconciledCount++
                Outcome.AMBIGUOUS -> ambiguousCount++
                Outcome.UNMATCHED -> unmatchedCount++
                Outcome.NO_ACCOUNT_DATA -> noAccountDataCount++
                Outcome.SKIPPED -> { /* Already resolved */ }
            }
        }

        // Phase 1.9.12 (Stage 6): Also recover missing eligible balance observations for
        // already-assigned expenses whose account was registered AFTER ingestion (bounded, idempotent,
        // never overwrites valid existing accountId links).
        accountBalanceDao?.let { balDao ->
            val knownAccounts = accountRepository.getAll()
            for (acct in knownAccounts) {
                recoverMissingObservationsForAccount(acct, balDao)
            }
        }

        val result = BackfillResult(
            processedCount = unresolvedExpenses.size,
            reconciledCount = reconciledCount,
            ambiguousCount = ambiguousCount,
            unmatchedCount = unmatchedCount,
            noAccountDataCount = noAccountDataCount,
            skippedAlreadyResolvedCount = 0
        )
        SecureLogger.i(TAG, "Backfill complete: processed=${result.processedCount}, reconciled=${result.reconciledCount}, ambiguous=${result.ambiguousCount}, unmatched=${result.unmatchedCount}")
        return result
    }

    /**
     * Bounded, idempotent recovery of missing eligible balance/limit observations for an already-linked
     * [account]. Skips transactions that already have any observation attached by `transactionId` so
     * repeated runs avoid redundant parsing.
     */
    suspend fun recoverMissingObservationsForAccount(
        account: KnownFinancialAccount,
        balDao: AccountBalanceDao
    ): Int {
        // AID-006 / RCS-005: Never recover balance observations for deleted or rejected accounts.
        if (accountRepository.isRejected(account.id) || accountRepository.getById(account.id) == null) {
            return 0
        }
        val linkedExpenses = expenseDao.getExpensesByAccountId(account.id)
        if (linkedExpenses.isEmpty()) return 0
        val existingTxIds = balDao.getObservationsForAccount(account.id)
            .mapNotNull { it.transactionId }
            .toSet()
        val missing = linkedExpenses.filter { exp ->
            !exp.isPending && exp.id !in existingTxIds && !exp.rawText.isNullOrBlank()
        }
        if (missing.isEmpty()) return 0
        return AccountBalanceObservationRecorder.recoverFromExpenses(balDao, account, missing, accountRepository)
    }

    /**
     * Reconciles a single expense deterministically.
     */
    suspend fun backfillSingleExpense(expense: Expense): Outcome {
        if (expense.accountId != null) {
            return Outcome.SKIPPED
        }

        // 1. Extract safe suffix
        val safeSuffix = resolveSafeSuffix(expense)
        if (safeSuffix == null) {
            // No deterministic suffix evidence found.
            // Explicit rule: Amount, merchant, timestamp alone are strictly insufficient.
            return Outcome.NO_ACCOUNT_DATA
        }

        // 2. Determine instrument type signal if present
        val detectedInstrument = detectInstrumentType(expense)

        // 3. Query active (non-rejected) known accounts with this suffix
        val candidateAccounts = accountRepository.findBySuffix(safeSuffix)
            .filterNot { accountRepository.isRejected(it.id) }
        if (candidateAccounts.isEmpty()) {
            // Suffix is present, but registry contains no compatible active account.
            // RCS-005: Conditional suffix-only update never clears an intervening manual assignment.
            if (expense.accountSuffix == null) {
                expenseDao.updateAccountSuffixIfUnassigned(expense.id, safeSuffix)
            }
            return Outcome.UNMATCHED
        }

        // Filter candidates by instrument type if detected
        val compatibleAccounts = if (detectedInstrument != InstrumentType.UNKNOWN) {
            candidateAccounts.filter { it.instrumentType == detectedInstrument }
        } else {
            candidateAccounts
        }

        // RCS-010: Check whether any rejected account shares this suffix and compatible instrument type.
        // Rejecting account A must NEVER turn surviving sibling account B into the sole fallback owner
        // for transactions that lack independent bank evidence.
        val hasConflictingRejectedSibling = accountRepository.findRejectedBySuffix(safeSuffix).any { rej ->
            detectedInstrument == InstrumentType.UNKNOWN ||
                rej.instrumentType == InstrumentType.UNKNOWN ||
                rej.instrumentType == detectedInstrument
        }

        // EXT-012 / RCS-009: Always verify canonical bank compatibility even when compatibleAccounts.size == 1!
        // Never link an explicit HDFC expense to a lone APGB registry account sharing suffix 9020.
        val bankName = extractBankEvidence(expense)
        val canonicalBankId = bankName?.let { CanonicalInstitutionRegistry.normalizeInstitutionId(it) }
        val finalCandidates = if (!bankName.isNullOrBlank()) {
            val matchingBank = compatibleAccounts.filter { acct ->
                val acctCanonical = CanonicalInstitutionRegistry.normalizeInstitutionId(acct.institutionId)
                    ?: CanonicalInstitutionRegistry.normalizeInstitutionId(acct.institutionName)
                acct.institutionName.equals(bankName, ignoreCase = true) ||
                    acct.institutionId.equals(bankName, ignoreCase = true) ||
                    (canonicalBankId != null && acctCanonical == canonicalBankId)
            }
            matchingBank // empty -> Outcome.UNMATCHED instead of wrong-bank linkage!
        } else if (hasConflictingRejectedSibling) {
            // No independent bank evidence and a sibling account sharing this suffix was rejected.
            return Outcome.AMBIGUOUS
        } else {
            compatibleAccounts
        }

        return when {
            finalCandidates.size == 1 -> {
                val matched = finalCandidates.first()
                // RCS-005 / RCS-006: Atomic conditional link checks accountId IS NULL,
                // accountSuffix IS :expectedPreviousSuffix (null-safe), account exists,
                // AND account is NOT in rejected_financial_accounts inside SQLite.
                val updatedRows = expenseDao.linkAccountIfUnassignedAndEligible(
                    id = expense.id,
                    accountId = matched.id,
                    accountSuffix = safeSuffix,
                    expectedPreviousSuffix = expense.accountSuffix
                )
                if (updatedRows <= 0) {
                    SecureLogger.d(TAG, "Skipped conditional backfill for expense id=${expense.id} (assigned, deleted, or rejected)")
                    return Outcome.SKIPPED
                }
                // Phase 1.9.7: Recover any previously skipped balance observations ONLY after verified linkage.
                accountBalanceDao?.let { balDao ->
                    if (!accountRepository.isRejected(matched.id) && accountRepository.getById(matched.id) != null) {
                        val linked = expense.copy(accountId = matched.id, accountSuffix = safeSuffix)
                        AccountBalanceObservationRecorder.recoverFromExpense(balDao, matched, linked, accountRepository)
                    }
                }
                SecureLogger.d(TAG, "Reconciled expense id=${expense.id} to eligible account")
                Outcome.RECONCILED
            }
            finalCandidates.size > 1 -> {
                // Ambiguity: Multiple compatible accounts exist; never guess!
                if (expense.accountSuffix == null) {
                    expenseDao.updateAccountSuffixIfUnassigned(expense.id, safeSuffix)
                }
                SecureLogger.d(TAG, "Ambiguous account for expense id=${expense.id} (${finalCandidates.size} candidates). Left null.")
                Outcome.AMBIGUOUS
            }
            else -> {
                if (expense.accountSuffix == null) {
                    expenseDao.updateAccountSuffixIfUnassigned(expense.id, safeSuffix)
                }
                Outcome.UNMATCHED
            }
        }
    }

    private fun resolveSafeSuffix(expense: Expense): String? {
        // Source 1: Already populated safe suffix
        if (!expense.accountSuffix.isNullOrBlank()) {
            return AccountIdentityExtractor.safeSuffix(expense.accountSuffix)
        }

        // Source 2: Structured Note tokens (e.g. "A/c: XX9020" or "Card: XX9020")
        val note = expense.note
        if (!note.isNullOrBlank()) {
            val match = NOTE_ACCOUNT_SUFFIX_REGEX.find(note)
            if (match != null) {
                val safe = AccountIdentityExtractor.safeSuffix(match.groupValues[1])
                if (safe != null) return safe
            }
        }

        // Source 3: Raw notification / SMS text (shared owner-side resolver: Findings A & B)
        val rawText = expense.rawText
        if (!rawText.isNullOrBlank()) {
            val dir = when {
                expense.type.equals("Credit", ignoreCase = true) -> com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection.CREDIT
                expense.type.equals("Debit", ignoreCase = true) -> com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection.DEBIT
                else -> com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection.UNKNOWN
            }
            val ownerRes = AccountIdentityExtractor.resolveOwnerAccountSuffix(rawText, dir)
            if (ownerRes.isCounterpartyOnly || ownerRes.isAmbiguous) {
                return null
            }
            if (ownerRes.suffix != null) {
                return ownerRes.suffix
            }
            for (match in MASKED_PATTERN.findAll(rawText)) {
                if (AccountIdentityExtractor.isCounterpartySuffixClause(rawText, match.range.first, dir)) {
                    continue
                }
                val safe = AccountIdentityExtractor.safeSuffix(match.groupValues[1])
                if (safe != null) return safe
            }
        }

        return null
    }

    private fun detectInstrumentType(expense: Expense): InstrumentType {
        val note = expense.note?.lowercase() ?: ""
        val raw = expense.rawText?.lowercase() ?: ""
        return when {
            note.contains("wallet") || raw.contains("wallet") || note.contains("gift card") || raw.contains("gift card") || raw.contains("amazon pay balance") -> InstrumentType.WALLET
            note.contains("liquid cash") || raw.contains("liquid cash") || expense.source.equals("MANUAL_CASH", ignoreCase = true) -> InstrumentType.CASH
            note.contains("card:") || ((raw.contains("credit card") || raw.contains("debit card")) && !note.contains("a/c:")) -> InstrumentType.CARD
            note.contains("a/c:") || Regex("""\b(?:a/c|account|acct)\b""").containsMatchIn(raw) -> InstrumentType.BANK_ACCOUNT
            raw.contains("card ending") || raw.contains("card no") || raw.contains("debit card") || raw.contains("credit card") -> InstrumentType.CARD
            else -> InstrumentType.UNKNOWN
        }
    }

    private fun extractBankEvidence(expense: Expense): String? {
        val note = expense.note ?: ""
        if (note.contains("Bank: ")) {
            val after = note.substringAfter("Bank: ")
            val bank = after.substringBefore(" |").substringBefore(";").trim()
            if (bank.isNotBlank()) return bank
        }
        return null
    }

    enum class Outcome {
        RECONCILED,
        AMBIGUOUS,
        UNMATCHED,
        NO_ACCOUNT_DATA,
        SKIPPED
    }
}
