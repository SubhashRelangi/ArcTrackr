package com.subhashrelangi.arctrackr.engine.pipeline
import com.subhashrelangi.arctrackr.engine.account.*

import com.subhashrelangi.arctrackr.engine.account.AccountIdentityExtractor
import com.subhashrelangi.arctrackr.engine.account.FinancialAccountIdentity
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.account.UserAccountContext
import com.subhashrelangi.arctrackr.utils.IgnoreRule
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Pure, deterministic extractor that produces [StructuredTransactionCandidate] from a classified
 * [NormalizedNotification] (Step 5).
 *
 * Extracts:
 * - Primary transaction amount (differentiating from balances, fees, cashbacks, limits, and taxes)
 * - Merchant / counterparty
 * - UPI ID
 * - Reference numbers (UTR, RRN, UPI Ref, Txn ID)
 * - Account / Card suffix
 * - Transaction status (SUCCESS, FAILED, PENDING, REVERSED, REFUNDED, DECLINED)
 * - Direction (DEBIT, CREDIT, UNKNOWN)
 * - Field-level evidence tracking
 *
 * Does NOT:
 * - Insert into Room database
 * - Create Pending Expenses
 * - Perform confidence scoring or auto-acceptance (Step 6)
 * - Correlate or deduplicate (Step 7)
 */
object StructuredTransactionExtractor {

    // Regex for recognizing monetary values with explicit currency prefix or suffix (incl. lakh/crore multipliers, EXT-008)
    private val CURRENCY_PREFIX_AMOUNT_PATTERN = Regex(
        """(?i)(₹|rs\.?|inr|rupees?)\s*([0-9][0-9,]*(?:\.[0-9]+)?)(?:\s*(lakhs?|lacs?|crores?))?(?=\s|[^0-9A-Za-z]|$)"""
    )

    private val CURRENCY_SUFFIX_AMOUNT_PATTERN = Regex(
        """(?i)\b([0-9][0-9,]*(?:\.[0-9]+)?)(?:/-)?\s*(₹|rs\.?|inr|rupees?)\b"""
    )

    // Numbers preceded directly by action verbs (without currency symbols)
    private val ACTION_PRECEDED_AMOUNT_PATTERN = Regex(
        """(?i)\b(?:debited|debit|credited|credit|paid|spent|sent|transferred|withdrawn|deposited|refunded|deducted|received|payment of|txn of|transfer of)\s*(?:by|of|for|is|:)?\s*([0-9][0-9,]*(?:\.[0-9]+)?)\b"""
    )

    // Valid Indian/Western comma grouping (reject malformed e.g. "1,2,34.00")
    private val VALID_AMOUNT_NUMBER = Regex("""^(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{2,3})*)(?:\.[0-9]{1,2})?$""")

    // Post-labeled inline secondary spans (e.g. "including Rs.10 fee", "got Rs.50 cashback", "+ Rs.90 GST")
    private val SUFFIX_SECONDARY_AMOUNT_PATTERN = Regex(
        """(?i)(?:\b(?:including|with|plus|got|earned|saved)\s+|\+\s*)(?:(?:rs\.?|inr|₹)\s*)?([0-9][0-9,]*(?:\.[0-9]{1,2})?)\s+(fee|charges?|gst|cgst|sgst|tax|vat|cashback|discount|off)\b"""
    )

    // Universal inline secondary labeled monetary spans (Phase 1.8 EXT-001 / FND-006 / EXT-015).
    // Works with OR without currency markers, with dot/colon/slash punctuation, BEFORE or AFTER the primary transaction!
    private val INLINE_SECONDARY_AMOUNT_PATTERN = Regex(
        """(?i)\b(available\s+cash\s+limit|available\s+bal(?:ance)?|avl\.?\s*bal(?:ance)?|closing\s+bal(?:ance)?|opening\s+bal(?:ance)?|ledger\s+bal(?:ance)?|remaining\s+bal(?:ance)?|rem\.?\s*bal(?:ance)?|current\s+bal(?:ance)?|clear\s+bal(?:ance)?|a/c\s+bal(?:ance)?|acc(?:ount)?\s+bal(?:ance)?|bal(?:ance)?|available\s+credit(?:\s+limit)?|avl\.?\s*credit(?:\s+limit)?|avail\.?\s*credit(?:\s+limit)?|remaining\s+credit|available\s+(?:limit|lmt)|avl\.?\s*(?:limit|lmt)|avail\.?\s*(?:limit|lmt)|total\s+(?:credit\s+)?(?:limit|lmt)|sanctioned\s+limit|credit\s+limit|card\s+limit|daily\s+limit|transaction\s+limit|transfer\s+limit|minimum\s+(?:amount\s+)?due|min\.?\s*(?:amt\.?\s*)?due|total\s+(?:amount\s+)?due|payment\s+due|statement\s+(?:amount|amt)|current\s+outstanding|outstanding\s+(?:bill|amount|balance)|convenience\s+fee|processing\s+fee|transaction\s+fee|service\s+charge|surcharge|fee(?:\s+of)?|cgst|sgst|gst|vat|tax|got|earned|you\s+saved|discount)\s*(?:is|of|[:=-])?\s*(?:(?:rs\.?|inr|₹)\s*)?([0-9][0-9,]*(?:\.[0-9]{1,2})?)(?:\s*(lakhs?|lacs?|crores?))?(?:\s+(?:cashback|rewards?|discount|off|fee|charges?|gst|tax))?\b"""
    )

    // Context detection patterns for amount categorization
    private val INLINE_LEDGER_FIELD = Regex(
        """(?i)\b(?:(?:available|avl\.?|avail\.?|closing|opening|remaining|rem\.?|current|ledger|total|sanctioned)\s+(?:bal(?:ance)?|credit(?:\s+limit)?|limit|lmt)|a/c\s+bal(?:ance)?|bal(?:ance)?|credit\s+limit|minimum\s+(?:amount\s+)?due|min\.?\s*(?:amt\.?\s*)?due|total\s+(?:amount\s+)?due|payment\s+due|statement\s+(?:amount|amt)|current\s+outstanding|outstanding\s+(?:bill|amount|balance)|convenience\s+fee|processing\s+fee|service\s+charge|gst|cgst|sgst|tax|vat)\s*(?:is|of|[:=-])?"""
    )

    private val BALANCE_CONTEXT_PATTERN = Regex(
        """(?i)\b(available balance|avl bal|available bal|current balance|account balance|closing balance|ledger balance|remaining balance|remaining amount|clear balance|acc balance|a/c balance|bal\s*[:is\-=]?|balance\s*[:is\-=]?|bal\s+rs\.?|bal\s+inr|bal\s+₹|avl\s+bal\s*[:is\-=]?)\b"""
    )

    private val LIMIT_CONTEXT_PATTERN = Regex(
        """(?i)\b(avl\s*limit|available\s*limit|avl\s*lmt|available\s*lmt|transaction\s*limit|daily\s*limit|transfer\s*limit|credit\s*limit|card\s*limit|limit\s*[:is\-=]?|limit\s+is|limit\s+of)\b"""
    )

    private val FEE_CONTEXT_PATTERN = Regex(
        """(?i)\b(transaction fee|service charge|convenience fee|surcharge|fee of|fee|charges?)\b"""
    )

    private val CASHBACK_CONTEXT_PATTERN = Regex(
        """(?i)\b(cashback|reward points?|reward|discount|saved|bonus)\b"""
    )

    private val TAX_CONTEXT_PATTERN = Regex(
        """(?i)\b(gst|cgst|sgst|tax|vat)\b"""
    )

    private val TOTAL_CONTEXT_PATTERN = Regex(
        """(?i)\b(total\s*[:is\-=]?|total amount|total payment|grand total)\b"""
    )

    private val TRANSACTION_ACTION_CONTEXT_PATTERN = Regex(
        """(?i)\b(paid|debited|debit(?!\s*(?:card|limit|offer|option))|spent|sent|transferred|credited|credit(?!\s*(?:card|limit|score|bill|line|facility|offer|option))|received|withdrawn|withdrawal|deposited|refunded|deducted|charged|payment of|txn of|transfer of|purchase|order payment|payment successful|transaction successful|recharge(?:d)?\s+(?:was\s+|is\s+|has been\s+)?(?:successful|completed)|recharge of)\b"""
    )

    private val PLAN_OR_OFFER_CONTEXT_PATTERN = Regex(
        """(?i)\b(?:plan\s+(?:of|at|for|@)?|pack\s+(?:of|at|for|@)?|starting\s+at|starts\s+at|special\s+offer|offer\s+price|plan\s+price|recharge\s+with\s+(?:rs\.?|inr|₹)?\s*\d+|recharge\s+plan|subscribe\s+now|get\s+[A-Za-z0-9]+\s+premium|premium\s+for\s+(?:rs\.?|inr|₹)?\s*\d+|for\s+\d+\s+(?:months?|days?|years?)|is\s+one\s+bill\s+away|chance\s+to\s+win|use\s+[a-z0-9_]{4,15}|no\s+extra\s+fees|no\s+fees)\b"""
    )

    private val INR_CURRENCY_MARKER = Regex("""(?i)(?:₹|\binr\b|\brs\.?(?=\s|\d|$)|\brupees?\b)""")

    // Status patterns (avoid matching "Processing Fee" as PENDING, EXT-008/027)
    private val STATUS_PENDING_PATTERN = Regex(
        """(?i)\b(payment pending|transaction pending|pending|in progress|processing(?!\s+fee))\b"""
    )

    private val STATUS_REFUNDED_PATTERN = Regex(
        """(?i)\b(refund processed|refund received|refund credited|refund of|refunded|credited as (?:a )?refund)\b"""
    )

    private val STATUS_REVERSED_PATTERN = Regex(
        """(?i)\b(payment reversed|transaction reversed|reversed|reversal)\b"""
    )

    private val STATUS_SUCCESS_PATTERN = Regex(
        """(?i)\b(payment successful|transaction successful|transfer successful|order payment successful|payment completed|successful|completed)\b"""
    )

    // Merchant / Payee patterns (allows optional intervening amount and account/date clauses)
    private val OUTGOING_MERCHANT_PATTERNS = listOf(
        Regex("""(?i)\b(?:paid|sent|transferred|transfer|trf|payment|debited|debit)\b(?:[^\n!?]*?)\b(?:to|towards|at|for\s+payment\s+to|credited\s+to|vpa\s+to)\s+(?!(?:a/c|ac|acct|account|your\s+(?:a/c|ac|account|wallet)|my\s+(?:a/c|ac|account)|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)\b(?:purchase\s+at|purchase\s+on|spent\s+at)\s+([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)\b(?:spent|purchase)\b.*?\b(?:at|towards|to)\s+(?!(?:a/c|ac|acct|account|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)\b(?:paid\s+to|sent\s+to|transferred\s+to|trf\s+to|transfer\s+to)\s+(?!(?:a/c|ac|acct|account|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50}?)(?:\s+(?:for|of|is)?\s*(?:rs\.?|inr|₹)\s*\d)"""),
        Regex("""(?i)\btrf\s+(?:to\s+)?(?!(?:a/c|ac|acct|account|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)\b(?:debited|paid|sent|transferred)\s+(?:for|towards)\s+(?!(?:a/c|ac|acct|account|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)^to\s+(?!(?:a/c|ac|acct|account|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})\s*[:\-,]\s*(?:payment|paid|sent|transferred)""")
    )

    private val INCOMING_MERCHANT_PATTERNS = listOf(
        Regex("""(?i)\b(?:received|money\s+received|transfer|trf|credited|credit|payment\s+of)\b(?:[^\n!?]*?)\s+from\s+(?!(?:a/c|ac|acct|account|your\s+(?:a/c|ac|account)|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)\b(?:refund\s+of.*(?:received\s+from|from))\s+([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)\brefund\s+(?:(?:rs\.?|inr|₹)\s*)?\d[\d,]*(?:\.\d{1,2})?\s+from\s+([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""),
        Regex("""(?i)^from\s+(?!(?:a/c|ac|acct|account|card)\b)([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})\s*[:\-,]\s*(?:received|credited)""")
    )

    private val REVERSAL_MERCHANT_PATTERN = Regex(
        """(?i)\b(?:reversal of payment to)\s+([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,50})"""
    )

    // UPI ID pattern: name@bank (exclude web email domains with dots like .com, .in)
    private val UPI_ID_PATTERN = Regex(
        """\b([a-zA-Z0-9.\-_]{2,50}@[a-zA-Z]{2,30})\b"""
    )

    // Reference patterns
    private val UPI_REF_PATTERN = Regex(
        """(?i)\b(?:upi\s*ref(?:erence)?(?:\s*no\.?)?|upi\s*txn(?:\s*id)?)\s*[:\-#]?\s*([a-zA-Z0-9]{6,30})\b"""
    )

    private val COMPACT_UPI = Regex("""(?i)\bUPI/(CR|DR)/(\d{12})\b""")

    private val UPI_SLASH_REF_PATTERN = Regex(
        """(?i)\bUPI/(?:CREDIT|DEBIT)/([a-zA-Z0-9]{6,30})\b"""
    )

    private val UTR_PATTERN = Regex(
        """(?i)\bUTR\s*[:\-#]?\s*([a-zA-Z0-9]{9,30})\b"""
    )

    private val RRN_PATTERN = Regex(
        """(?i)\bRRN\s*[:\-#]?\s*([0-9]{9,16})\b"""
    )

    private val GENERAL_REF_PATTERN = Regex(
        """(?i)\b(?:ref\b|ref\s*no\.?|ref\s*num(?:ber)?\.?|refno\b|reference(?:\s*(?:id|no\.?))?\b|order\s*(?:id|no\.?)|txn\s*(?:id)?|transaction\s*(?:id)?|recharge\s*(?:id|no\.?|num(?:ber)?\.?|ref(?:erence)?\.?))\s*[:\-#]?\s*(?=[A-Za-z0-9]*\d)([a-zA-Z0-9]{4,30})\b"""
    )

    // Account / Card suffix patterns
    private val EXPLICIT_ACCOUNT_PATTERN = Regex(
        """(?i)\b(?:a/c\.?|account|acct)\b\s*(?:no\.?|num(?:ber)?\.?)?\s*[:\-#]?\s*(?:ending\s*(?:with|in)?\s*[:\-#]?)?\s*[xX*\u2022\u25CF.]*\s*(\d{3,6})\b"""
    )

    // Masked standalone account pattern e.g. "XXXXX9020", "****9020", "••••9020", "XX1065", "XXXXX 9020", "...7890"
    private val MASKED_ACCOUNT_PATTERN = Regex(
        """(?i)(?<![a-zA-Z0-9])([xX*\u2022\u25CF]{2,}|\.{3,})\s*(\d{3,6})\b"""
    )

    // Context prefix immediately preceding a masked candidate that indicates it is a card rather than an account
    private val CARD_PREFIX_PATTERN = Regex(
        """(?i)\b(?:card)\b\s*(?:no\.?|num(?:ber)?\.?)?\s*[:\-#]?\s*(?:ending\s*(?:with|in)?\s*[:\-#]?)?\s*$"""
    )

    // Context prefix immediately preceding a masked candidate that indicates non-account metadata (reference, OTP, PIN)
    private val NON_ACCOUNT_PREFIX_PATTERN = Regex(
        """(?i)\b(?:ref\s*(?:no\.?|num(?:ber)?\.?)?|refno\.?|reference\s*(?:no\.?|num(?:ber)?\.?)?|txn\s*(?:id)?|transaction\s*(?:id)?|utr|rrn|otp|pin|code|order\s*(?:id|no\.?)?|inv(?:oice)?\s*(?:id|no\.?)?|receipt\s*(?:no\.?)?|mobile\s*(?:no\.?)?|mob\s*(?:no\.?)?|phone\s*(?:no\.?)?|upi\s*(?:id)?|vpa|bill\s*(?:no\.?)?|loan\s*(?:no\.?)?|policy\s*(?:no\.?)?|folio\s*(?:no\.?)?)\s*[:\-#]?\s*$"""
    )

    private val CARD_SUFFIX_PATTERN = Regex(
        """(?i)\b(?:card)\b\s*(?:no\.?|num(?:ber)?\.?)?\s*[:\-#]?\s*(?:ending\s*(?:with|in)?\s*[:\-#]?)?\s*[xX*\u2022\u25CF.]*\s*(\d{3,6})\b"""
    )

    private val MONTH_MAP = mapOf(
        "jan" to 0, "january" to 0,
        "feb" to 1, "february" to 1,
        "mar" to 2, "march" to 2,
        "apr" to 3, "april" to 3,
        "may" to 4,
        "jun" to 5, "june" to 5,
        "jul" to 6, "july" to 6,
        "aug" to 7, "august" to 7,
        "sep" to 8, "september" to 8,
        "oct" to 9, "october" to 9,
        "nov" to 10, "november" to 10,
        "dec" to 11, "december" to 11
    )

    private val DATE_TIME_PATTERN = Regex(
        """(?i)\b(\d{1,2})[-/ ]([A-Za-z]{3,9}|\d{1,2})(?:[-/ ](\d{2,4}))?\s*(?:at\s+|,\s*|\s+)\s*([01]?[0-9]|2[0-3]):([0-5][0-9])(?::([0-5][0-9]))?\s*(am|pm)?\b"""
    )

    private val TIME_DATE_PATTERN = Regex(
        """(?i)\b([01]?[0-9]|2[0-3]):([0-5][0-9])(?::([0-5][0-9]))?\s*(am|pm)?\s+(?:on|dated)\s+(\d{1,2})[-/ ]([A-Za-z]{3,9}|\d{1,2})(?:[-/ ](\d{2,4}))?\b"""
    )

    private val TIME_ONLY_PATTERN = Regex(
        """(?i)\b(?:at\s+|time\s*[:\-]?\s*)?([01]?[0-9]|2[0-3]):([0-5][0-9])(?::([0-5][0-9]))?\s*(am|pm)?\b"""
    )

    private val DATE_NAMED_MONTH_PATTERN = Regex(
        """(?i)\b(?:on\s+(?:date\s+)?)?(\d{1,2})[-/ ]?(jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|jun(?:e)?|jul(?:y)?|aug(?:ust)?|sep(?:tember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)(?:[-/ ]?(\d{2,4}))?\b"""
    )

    private val UNRELATED_DATE_PREFIX_PATTERN = Regex(
        """(?i)\b(?:bill\s+due|due(?:\s+(?:on|by|date|before))?|pay(?:ment)?\s+(?:due|by|before)|repay\s+by|statement(?:\s+date|\s+period)?|settlement(?:\s+date)?|valid\s+(?:till|thru|until|upto|up\s+to)|expir(?:es?|y|ing)(?:\s+on)?|next\s+(?:bill|due|emi|cycle)|emi\s+date|maturity(?:\s+date)?|last\s+date)\s*[:\-]?\s*(?:on\s+|date\s+)?$"""
    )

    private val CURRENCY_BEFORE_DAY_PATTERN = Regex("""(?i)(?:₹|\brs\.?|\binr)\s*$""")

    private val DATE_NUMERIC_PATTERN = Regex(
        """(?i)\b(?:on\s+(?:date\s+)?)?(\d{1,2})[-/](\d{1,2})[-/](\d{2,4})\b"""
    )

    // Boundary words that terminate a merchant phrase
    private val MERCHANT_BOUNDARY_PATTERN = Regex(
        """(?i)\b(from|on|using|via|thru|through|ref|refno|ref\s*no|txn|txnid|txn\s*id|avl|available\s+(?:limit|balance|bal|lmt)|balance|bal|a/c|account|card|upi\s*ref|utr|rrn|info|if\s+not|call|sms|successful|completed|failed|pending|not\s+you|help|was)\b"""
    )

    // Phrases that look like merchants but are accounts / methods
    private val INVALID_MERCHANT_PREFIX_PATTERN = Regex(
        """(?i)^(account|a/c|ac|acct|your account|your a/c|card|vpa|upi id|upi|bank|your bank)\b"""
    )

    /**
     * Extracts ALL structured transaction candidates from a [NotificationClassificationResult] (Step 10).
     * Supports one notification containing 0, 1, or N independent transaction candidates.
     */
    fun extractAll(
        classification: NotificationClassificationResult
    ): List<StructuredTransactionCandidate> {
        if (classification.isNoise || classification.financialRelevance == FinancialRelevance.NON_FINANCIAL) {
            return emptyList()
        }

        val notification = classification.normalized

        // Step 4.5: Actual Transaction Event Gate (Notification-level check)
        val notifAssessment = ActualTransactionEventGate.assessNotification(notification, classification)
        if (notifAssessment.actualEvent == ActualEventStatus.FALSE) {
            return emptyList()
        }

        // Layer 3.5: Transaction DNA Verification Bridge
        val notifDnaProfile = TransactionDnaVerifier.verify(notification.normalizedCombinedText, packageName = notification.packageName)
        if (!notifDnaProfile.meetsExtractionThreshold) {
            return emptyList()
        }

        val segments = segmentNotification(notification)
        val candidates = mutableListOf<StructuredTransactionCandidate>()

        if (segments.size > 1) {
            for ((index, segment) in segments.withIndex()) {
                val segAssessment = ActualTransactionEventGate.assessClause(segment)
                if (segAssessment.actualEvent == ActualEventStatus.FALSE) {
                    continue
                }
                val segDnaProfile = TransactionDnaVerifier.verify(segment, packageName = notification.packageName)
                // EXT-032: When a multi-line message is anchored overall, allow concise sibling lines
                // (e.g. "Paid Rs.500 to Amazon\nPaid Rs.200 to Uber") to inherit anchor, while still dropping
                // pure unanchored lines that failed EventGate above.
                val finalProfile = if (segDnaProfile.meetsExtractionThreshold) segDnaProfile else notifDnaProfile
                val candidate = extractFromSegment(
                    segmentText = segment,
                    wholeNotification = notification,
                    subIndex = index,
                    totalSegments = segments.size
                )
                if (candidate != null) {
                    candidates.add(candidate.copy(eventAssessment = segAssessment, confidenceProfile = finalProfile))
                }
            }
        }

        // If segmentation did not produce candidates, evaluate as a single global notification
        if (candidates.isEmpty()) {
            val singleCandidate = extractInternal(notification, classification)
            val candAssessment = ActualTransactionEventGate.assessCandidate(singleCandidate, classification)
            if (candAssessment.actualEvent != ActualEventStatus.FALSE) {
                candidates.add(singleCandidate.copy(eventAssessment = candAssessment, confidenceProfile = notifDnaProfile))
            }
        }

        return candidates
    }

    /**
     * Extracts all structured transaction candidates directly from a normalized notification.
     */
    fun extractAll(
        notification: NormalizedNotification,
        ignoreRules: List<IgnoreRule> = emptyList()
    ): List<StructuredTransactionCandidate> {
        val classification = FinancialClassifier.classify(notification, ignoreRules)
        return extractAll(classification)
    }

    /**
     * Extracts structured transaction candidate from a [NotificationClassificationResult].
     * Returns the primary/first candidate or null if none.
     */
    fun extract(
        classification: NotificationClassificationResult
    ): StructuredTransactionCandidate? {
        return extractAll(classification).firstOrNull()
    }

    /**
     * Convenience method to classify and extract in a single call.
     */
    fun extract(
        notification: NormalizedNotification,
        ignoreRules: List<IgnoreRule> = emptyList()
    ): StructuredTransactionCandidate? {
        val classification = FinancialClassifier.classify(notification, ignoreRules)
        return extract(classification)
    }

    /**
     * Direct extraction without classification gate (useful for testing extraction logic directly).
     */
    fun extractDirect(
        notification: NormalizedNotification,
        classification: NotificationClassificationResult? = null
    ): StructuredTransactionCandidate {
        return extractInternal(notification, classification)
    }

    /**
     * Segments a notification into individual transaction clauses/lines.
     */
    fun segmentNotification(notification: NormalizedNotification): List<String> {
        val lines = notification.normalizedTextLines.map { it.trim() }.filter { it.isNotBlank() }

        // 1. InboxStyle textLines
        if (lines.size > 1) {
            val candidateLines = lines.filter { line ->
                hasTransactionActionOrAmount(line) && !isPureSummaryLine(line)
            }
            val nonSubsumedLines = candidateLines.filter { line ->
                candidateLines.none { other -> other.length > line.length && other.contains(line, ignoreCase = true) }
            }
            if (nonSubsumedLines.size > 1) {
                return nonSubsumedLines
            }
        }

        // 2. Newline-separated in bigText or combinedText
        val fullText = notification.normalizedCombinedText
        val textByNewlines = fullText.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        if (textByNewlines.size > 1) {
            val candidateLines = textByNewlines.filter { line ->
                hasTransactionActionOrAmount(line) && !isPureSummaryLine(line)
            }
            val nonSubsumedLines = candidateLines.filter { line ->
                candidateLines.none { other -> other.length > line.length && other.contains(line, ignoreCase = true) }
            }
            if (nonSubsumedLines.size > 1) {
                return nonSubsumedLines
            }
        }

        // 3. Numbered entries: e.g. "1. Paid ₹500... 2. Paid ₹250..." or "1) ... 2) ..."
        val numberedPattern = Regex("""(?:\s|^)(?=[0-9]{1,2}[.)]\s*(?:paid|debited|spent|sent|transferred|credited|received|refunded|payment|txn|₹|rs\.?)\b)""", RegexOption.IGNORE_CASE)
        val numberedSplits = fullText.split(numberedPattern).map { it.trim() }.filter { it.isNotBlank() }
        if (numberedSplits.size > 1) {
            val valid = numberedSplits.filter { hasTransactionActionOrAmount(it) && !isPureSummaryLine(it) }
            if (valid.size > 1) {
                return valid
            }
        }

        // 4. Bullet entries: "• Paid ₹500... • Paid ₹250..."
        if (fullText.contains("•") || fullText.contains(" - ")) {
            val bulletSplits = fullText.split(Regex("""(?:\s|^)[•\-]\s*""")).map { it.trim() }.filter { it.isNotBlank() }
            if (bulletSplits.size > 1) {
                val valid = bulletSplits.filter { hasTransactionActionOrAmount(it) && !isPureSummaryLine(it) }
                if (valid.size > 1) {
                    return valid
                }
            }
        }

        // 5. Clause splits (periods, semicolons, and/&)
        val clauseSplits = splitIntoActionClauses(fullText)
        if (clauseSplits.size > 1) {
            return clauseSplits
        }

        return listOf(fullText)
    }

    private fun isSameAccountConflictingPair(fullText: String): Boolean {
        val txLines = fullText.split('\n').map { it.trim() }.filter { it.isNotBlank() && hasTransactionActionOrAmount(it) && !isPureSummaryLine(it) }
        if (txLines.size != 1) return false
        val line = txLines.single()
        val hasDebit = Regex("""(?i)\b(?:debited|debit)\b""").containsMatchIn(line)
        val hasCredit = Regex("""(?i)\b(?:credited|credit)\b""").containsMatchIn(line)
        if (!hasDebit || !hasCredit) return false
        if (Regex("""(?i)\b(?:reversed|reversal|refund|cashback)\b""").containsMatchIn(line)) return false
        val accts = EXPLICIT_ACCOUNT_PATTERN.findAll(line)
            .mapNotNull { it.groups[1]?.value?.let { d -> d.filter(Char::isDigit).takeLast(4) } }
            .toSet()
        val amts = CURRENCY_PREFIX_AMOUNT_PATTERN.findAll(line)
            .mapNotNull { parseExactAmount(it.groups[2]?.value.orEmpty(), it.groups[3]?.value) }
            .toSet()
        // Ignore abbreviation/decimal dots like "Rs.300" or "300.00"; only skip multi-sentence texts with ". "
        val hasSentenceBoundary = Regex("""(?<!\bRs)(?<!\bNo)(?<!\bAmt)\.\s+\S""", RegexOption.IGNORE_CASE).containsMatchIn(line)
        return accts.size <= 1 && amts.size == 1 && !hasSentenceBoundary
    }

    private fun splitIntoActionClauses(fullText: String): List<String> {
        val clauseRegex = Regex("""(?<=[.!?;,])\s+(?=(?:transaction\s*[0-9]*\s*[:\-]?\s*)?(?:(?:(?:a/c|acct|acc|account|card)\s+[x*]*\d{3,6}\s+)|(?:₹|rs\.?|inr)\s*[0-9]+.*?\b(?:paid|debited|debit|spent|sent|transferred|credited|credit|received|refunded|charged|deducted|withdrawn|deposited)\b|(?:paid|debited|debit|spent|sent|transferred|credited|credit|received|refunded|charged|deducted|withdrawn|deposited|payment of|txn of|transfer of)\b))""", RegexOption.IGNORE_CASE)
        val clauses = fullText.split(clauseRegex).map { it.trim() }.filter { it.isNotBlank() }
        if (clauses.size > 1) {
            val valid = clauses.filter { hasTransactionActionOrAmount(it) && !isPureSummaryLine(it) }
            if (valid.size > 1) {
                return valid
            }
        }

        // X097: Do NOT split a single-sentence same-account contradictory debit+credit pair of identical amount
        // (e.g. "A/c XX4821 debited Rs.300 and credited Rs.300") so conflicting-direction guard catches it!
        if (isSameAccountConflictingPair(fullText)) {
            return listOf(fullText)
        }

        val conjRegex = Regex("""\s+(?:and|&)\s+(?=(?:transaction\s*[0-9]*\s*[:\-]?\s*)?(?:paid|debited|debit|spent|sent|transferred|credited|credit|received|refunded|charged|deducted|withdrawn|deposited|payment of|txn of|transfer of|(?:₹|rs\.?|inr)\s*[0-9]+)\b)""", RegexOption.IGNORE_CASE)
        val conjClauses = fullText.split(conjRegex).map { it.trim() }.filter { it.isNotBlank() }
        if (conjClauses.size > 1) {
            // Propagate leading verb to a second amount sharing the verb (e.g. "Paid Rs.500 and Rs.200 to Ravi")
            val leadVerb = Regex("""(?i)\b(paid|debited|credited|spent|sent|transferred|received)\b""").find(conjClauses.first())?.value
            val normalized = conjClauses.mapIndexed { idx, part ->
                if (idx > 0 && leadVerb != null &&
                    !Regex("""(?i)\b(paid|debited|debit|spent|sent|transferred|credited|credit|received|refunded|charged|deducted|withdrawn|deposited|fee|gst|tax|cashback)\b""").containsMatchIn(part) &&
                    (CURRENCY_PREFIX_AMOUNT_PATTERN.containsMatchIn(part) || CURRENCY_SUFFIX_AMOUNT_PATTERN.containsMatchIn(part))
                ) {
                    "$leadVerb $part"
                } else part
            }
            val valid = normalized.filter { hasTransactionActionOrAmount(it) && !isPureSummaryLine(it) }
            if (valid.size > 1) {
                return valid
            }
        }

        return listOf(fullText)
    }

    private fun hasTransactionActionOrAmount(line: String): Boolean {
        val hasAction = Regex("""(?i)\b(paid|debited|debit|spent|sent|transferred|credited|credit|received|refunded|charged|deducted|withdrawn|withdrawal|deposited|reversed|reversal|fee|payment|txn)\b""").containsMatchIn(line)
        val hasAmount = CURRENCY_PREFIX_AMOUNT_PATTERN.containsMatchIn(line) ||
                CURRENCY_SUFFIX_AMOUNT_PATTERN.containsMatchIn(line) ||
                ACTION_PRECEDED_AMOUNT_PATTERN.containsMatchIn(line)
        return hasAction && hasAmount
    }

    private fun isPureSummaryLine(line: String): Boolean {
        val trimmed = line.trim()
        val isTotalOnly = Regex("""(?i)^(?:grand\s+)?total(?:\s+spent)?\s*[:\-]?\s*(?:(?:rs\.?|inr|₹)\s*)?[0-9,]+(?:\.[0-9]{1,2})?(?:\s+(?:today|this\s+(?:week|month|year)))?\s*[.!?]?$""").matches(trimmed)
        val isYouSpentSummary = Regex("""(?i)^you\s+(?:have\s+)?spent\s+(?:(?:rs\.?|inr|₹)\s*)?[0-9,]+(?:\.[0-9]{1,2})?\s+(?:today|this\s+(?:week|month|year)|in\s+total)\s*[.!?]?$""").matches(trimmed)
        val isBalanceOnly = Regex("""(?i)^(?:available\s+balance|avl\.?\s*bal(?:ance)?|balance|bal)\s*[:\-]?\s*(?:(?:rs\.?|inr|₹)\s*)?[0-9,]+(?:\.[0-9]{1,2})?\s*[.!?]?$""").matches(trimmed)
        return isTotalOnly || isYouSpentSummary || isBalanceOnly
    }

    private fun extractFromSegment(
        segmentText: String,
        wholeNotification: NormalizedNotification,
        subIndex: Int,
        totalSegments: Int
    ): StructuredTransactionCandidate? {
        val evidenceMap = mutableMapOf<String, FieldEvidence>()
        val secondaryAmounts = mutableListOf<SecondaryAmount>()

        // 1. Amount Extraction within this segment
        val extractedAmount = extractAmount(segmentText, secondaryAmounts, evidenceMap)
        if (extractedAmount == null || extractedAmount <= 0.0) {
            return null
        }

        // A sibling payment cannot supply missing identity, status or direction evidence.
        val currency = if (CURRENCY_PREFIX_AMOUNT_PATTERN.containsMatchIn(segmentText) ||
            CURRENCY_SUFFIX_AMOUNT_PATTERN.containsMatchIn(segmentText)) "INR" else null
        val status = extractStatus(segmentText, evidenceMap)
        val direction = extractDirection(segmentText, null, status, evidenceMap, wholeNotification.packageName)
        val upiId = extractUpiId(segmentText, evidenceMap)
        val (merchant, counterparty) = extractMerchantAndCounterparty(segmentText, upiId, evidenceMap)
        val (refId, utr, rrn, upiTxnId) = extractReferences(segmentText, evidenceMap)
        val accountSuffix = extractAccountSuffix(segmentText, evidenceMap)
        val cardSuffix = extractCardSuffix(segmentText, evidenceMap)

        // 8. Temporal & Bank Details
        val temporal = extractTemporalDetails(segmentText, wholeNotification.postTime, evidenceMap)

        val bank = extractBank(
            text = segmentText,
            sender = wholeNotification.packageName,
            accountSuffix = accountSuffix
        )
        val paymentRail = extractPaymentRail(segmentText)

        val sourceKey = if (totalSegments > 1) "${wholeNotification.notificationKey}#$subIndex" else wholeNotification.notificationKey

        return StructuredTransactionCandidate(
            sourceNotificationKey = sourceKey,
            packageName = wholeNotification.packageName,
            postTime = wholeNotification.postTime,
            transactionTimestamp = temporal.timestamp,
            transactionTimestampSource = temporal.source,
            timestampPrecision = temporal.precision,
            amount = extractedAmount,
            currency = currency,
            merchant = merchant,
            counterparty = counterparty,
            direction = direction,
            status = status,
            referenceId = refId,
            utr = utr,
            rrn = rrn,
            upiTransactionId = upiTxnId,
            upiId = upiId,
            accountSuffix = accountSuffix,
            cardSuffix = cardSuffix,
            secondaryAmounts = secondaryAmounts,
            evidence = evidenceMap,
            isUpdate = wholeNotification.isUpdate,
            groupKey = wholeNotification.groupKey,
            isGroup = wholeNotification.isGroup,
            isGroupSummary = wholeNotification.isGroupSummary,
            rawContent = segmentText,
            bank = bank,
            paymentRail = paymentRail,
            transactionDateString = temporal.dateString,
            transactionTimeString = temporal.timeString,
            temporalEvidence = temporal.temporalEvidence,
            eventAssessment = ActualTransactionEventGate.assessClause(segmentText, extractedAmount),
            confidenceProfile = TransactionDnaVerifier.verify(segmentText, packageName = wholeNotification.packageName)
        )
    }

    private fun extractInternal(
        notification: NormalizedNotification,
        classification: NotificationClassificationResult?
    ): StructuredTransactionCandidate {
        val text = notification.normalizedCombinedText
        val evidenceMap = mutableMapOf<String, FieldEvidence>()
        val secondaryAmounts = mutableListOf<SecondaryAmount>()

        // 1. Amount Extraction & Disambiguation
        val extractedAmount = extractAmount(text, secondaryAmounts, evidenceMap)

        // Currency
        val currency = if (extractedAmount != null || secondaryAmounts.isNotEmpty()) {
            if (INR_CURRENCY_MARKER.containsMatchIn(text)) {
                "INR"
            } else {
                null
            }
        } else {
            null
        }

        // 2. Status Extraction
        val status = extractStatus(text, evidenceMap)

        // 3. Direction Extraction
        val direction = extractDirection(text, classification, status, evidenceMap, notification.packageName)

        // 4. UPI ID Extraction
        val upiId = extractUpiId(text, evidenceMap)

        // 5. Merchant / Counterparty Extraction
        var (merchant, counterparty) = extractMerchantAndCounterparty(text, upiId, evidenceMap)
        val titleTextInternal = notification.normalizedTitle ?: notification.raw.title
        val senderAddress = notification.packageName
        if (merchant == null && !titleTextInternal.isNullOrBlank()) {
            val isSenderHeader = titleTextInternal.equals(senderAddress, ignoreCase = true) ||
                TraiSenderRegistry.classify(titleTextInternal).senderTier != SenderTier.UNKNOWN
            val titleMerchant = extractMerchantFromTitle(titleTextInternal)
            if (titleMerchant != null && !isSenderHeader) {
                merchant = titleMerchant
                if (counterparty == null) counterparty = titleMerchant
                evidenceMap["merchant"] = FieldEvidence(
                    fieldName = "merchant",
                    extractedValue = titleMerchant,
                    sourceSnippet = titleTextInternal,
                    ruleOrPattern = "TITLE_MERCHANT_EXTRACTION"
                )
            }
        }

        // 6. Reference IDs (UTR, RRN, UPI Ref, Gen Ref)
        val (refId, utr, rrn, upiTxnId) = extractReferences(text, evidenceMap)

        // 7. Account / Card Suffix
        val accountSuffix = extractAccountSuffix(text, evidenceMap)
        val cardSuffix = extractCardSuffix(text, evidenceMap)

        // 8. Temporal & Bank Details
        val temporal = extractTemporalDetails(text, notification.postTime, evidenceMap)

        val bank = extractBank(
            text = text,
            sender = notification.packageName,
            accountSuffix = accountSuffix
        )

        val paymentRail = extractPaymentRail(text)

        return StructuredTransactionCandidate(
            sourceNotificationKey = notification.notificationKey,
            packageName = notification.packageName,
            postTime = notification.postTime,
            transactionTimestamp = temporal.timestamp,
            transactionTimestampSource = temporal.source,
            timestampPrecision = temporal.precision,
            amount = extractedAmount,
            currency = currency,
            merchant = merchant,
            counterparty = counterparty,
            direction = direction,
            status = status,
            referenceId = refId,
            utr = utr,
            rrn = rrn,
            upiTransactionId = upiTxnId,
            upiId = upiId,
            accountSuffix = accountSuffix,
            cardSuffix = cardSuffix,
            secondaryAmounts = secondaryAmounts,
            evidence = evidenceMap,
            isUpdate = notification.isUpdate,
            groupKey = notification.groupKey,
            isGroup = notification.isGroup,
            isGroupSummary = notification.isGroupSummary,
            rawContent = notification.normalizedCombinedText,
            bank = bank,
            paymentRail = paymentRail,
            transactionDateString = temporal.dateString,
            transactionTimeString = temporal.timeString,
            temporalEvidence = temporal.temporalEvidence,
            eventAssessment = ActualTransactionEventGate.assess(text, notification.packageName, extractedAmount),
            confidenceProfile = TransactionDnaVerifier.verify(text, packageName = notification.packageName)
        )
    }

    private data class ParsedAmountCandidate(
        val amount: Double,
        val rawSnippet: String,
        val startIndex: Int,
        val endIndex: Int,
        val clauseSnippet: String,
        var isBalance: Boolean = false,
        var isLimit: Boolean = false,
        var isFee: Boolean = false,
        var isCashback: Boolean = false,
        var isTax: Boolean = false,
        var isTotal: Boolean = false,
        var isPlanOrOffer: Boolean = false,
        var hasActionVerb: Boolean = false,
        var hasCurrencyMarker: Boolean = false
    )

    private fun parseExactAmount(rawNum: String, unit: String? = null): Double? {
        val trimmed = rawNum.trim()
        if (!VALID_AMOUNT_NUMBER.matches(trimmed)) return null // Rejects malformed commas & 3+ decimal digits (EXT-008)
        val clean = trimmed.replace(",", "")
        var bd = clean.toBigDecimalOrNull() ?: return null
        if (!unit.isNullOrBlank()) {
            val mult = when (unit.lowercase()) {
                "lakh", "lakhs", "lac", "lacs" -> java.math.BigDecimal(100_000)
                "crore", "crores" -> java.math.BigDecimal(10_000_000)
                else -> java.math.BigDecimal.ONE
            }
            bd = bd.multiply(mult)
        }
        if (bd.signum() <= 0) return null
        // Reject overflow above Long.MAX_VALUE / 100 paise
        val maxRupees = java.math.BigDecimal("90000000000000")
        if (bd > maxRupees) return null
        return bd.toDouble()
    }

    private fun classifyInlineLabel(label: String): SecondaryAmountType {
        val l = label.lowercase()
        return when {
            l.contains("cash") && l.contains("limit") -> SecondaryAmountType.OTHER
            l.contains("bal") -> SecondaryAmountType.BALANCE
            (l.contains("avl") || l.contains("avail") || l.contains("remaining")) &&
                (l.contains("limit") || l.contains("lmt") || l.contains("credit")) -> SecondaryAmountType.AVAILABLE_CREDIT
            l.contains("limit") || l.contains("lmt") -> SecondaryAmountType.LIMIT
            l.contains("min") && l.contains("due") -> SecondaryAmountType.MINIMUM_DUE
            (l.contains("total") || l.contains("payment")) && l.contains("due") -> SecondaryAmountType.TOTAL_DUE
            l.contains("statement") -> SecondaryAmountType.STATEMENT_AMOUNT
            l.contains("outstanding") -> SecondaryAmountType.CARD_OUTSTANDING
            l.contains("fee") || l.contains("charge") || l.contains("surcharge") -> SecondaryAmountType.FEE
            l.contains("gst") || l.contains("tax") || l.contains("vat") -> SecondaryAmountType.TAX_OR_GST
            l.contains("discount") -> SecondaryAmountType.DISCOUNT
            l.contains("cashback") || l.contains("got") || l.contains("earned") || l.contains("saved") -> SecondaryAmountType.CASHBACK
            else -> SecondaryAmountType.OTHER
        }
    }

    private fun extractAmount(
        text: String,
        secondaryAmounts: MutableList<SecondaryAmount>,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): Double? {
        if (LanguagePolicyHelper.shouldRejectAsUnsupportedLanguage(text)) {
            return null
        }

        val candidates = mutableListOf<ParsedAmountCandidate>()
        // Step 0 (EXT-001 / FND-006 / EXT-015): Extract & exclude ALL inline secondary labeled fields FIRST,
        // whether BEFORE or AFTER the primary transaction and WITH or WITHOUT repeated currency markers!
        val secondarySpans = mutableListOf<IntRange>()
        for (match in INLINE_SECONDARY_AMOUNT_PATTERN.findAll(text)) {
            val label = match.groups[1]?.value ?: continue
            val numStr = match.groups[2]?.value ?: continue
            val unit = match.groups[3]?.value
            val parsed = parseExactAmount(numStr, unit) ?: continue
            val secType = classifyInlineLabel(label)
            secondarySpans.add(match.range)
            secondaryAmounts.add(SecondaryAmount(secType, parsed, match.value.trim(), match.value.trim()))
        }
        for (match in SUFFIX_SECONDARY_AMOUNT_PATTERN.findAll(text)) {
            if (secondarySpans.any { match.range.first <= it.last && match.range.last >= it.first }) continue
            val numStr = match.groups[1]?.value ?: continue
            val label = match.groups[2]?.value ?: continue
            val parsed = parseExactAmount(numStr) ?: continue
            secondarySpans.add(match.range)
            secondaryAmounts.add(SecondaryAmount(classifyInlineLabel(label), parsed, match.value.trim(), match.value.trim()))
        }

        val ledgerFields = INLINE_LEDGER_FIELD.findAll(text).map { it.range.first }.toSet()

        fun overlapsSecondary(start: Int, end: Int): Boolean =
            secondarySpans.any { start <= it.last && end >= it.first }

        fun findClause(start: Int, end: Int): String {
            fun isSentenceBoundary(index: Int): Boolean {
                if (index in ledgerFields) return true
                val c = text[index]
                if (c == '\n' || c == ';') return true
                if (c == '.') {
                    if (index + 1 < text.length && text[index + 1].isDigit()) return false
                    if (index >= 2 && text.substring(maxOf(0, index - 2), index).equals("rs", ignoreCase = true)) return false
                    if (index >= 3 && text.substring(maxOf(0, index - 3), index).equals("a/c", ignoreCase = true)) return false
                    if (index + 1 == text.length || text[index + 1].isWhitespace()) return true
                }
                return false
            }
            var clauseStart = 0
            for (i in (start - 1) downTo 0) {
                if (isSentenceBoundary(i)) {
                    clauseStart = if (i in ledgerFields) i else i + 1
                    break
                }
            }
            var clauseEnd = text.length
            for (i in end until text.length) {
                if (isSentenceBoundary(i)) {
                    clauseEnd = i
                    break
                }
            }
            return text.substring(clauseStart, clauseEnd).trim()
        }

        // Check for negative-prefixed amounts (EXT-008: never flip "-Rs.500" into "+500"!)
        fun isNegativePrefixed(start: Int): Boolean {
            if (start <= 0) return false
            val prev = text[start - 1]
            if (prev == '-') {
                val beforePrev = if (start >= 2) text[start - 2] else ' '
                // Exclude bank/SMS dash separators like "Bank-Rs.500" or "Txn - Rs.500"
                return beforePrev.isWhitespace() || beforePrev == ':' || beforePrev == '(' || start == 1
            }
            return false
        }

        // 1. Check Currency-Prefixed amounts (e.g. ₹500, Rs. 1,200, Rs 10 lakh)
        for (match in CURRENCY_PREFIX_AMOUNT_PATTERN.findAll(text)) {
            if (overlapsSecondary(match.range.first, match.range.last)) continue
            if (isNegativePrefixed(match.range.first)) return null // Ambiguous negative amount -> Review
            val numStr = match.groups[2]?.value ?: continue
            val unit = match.groups[3]?.value
            // Reject negative sign inside currency marker e.g. "Rs.-500"
            if (match.value.contains(".-") || match.value.contains(" -")) return null
            val parsed = parseExactAmount(numStr, unit) ?: return null // Reject malformed decimals/commas -> Review
            val clause = findClause(match.range.first, match.range.last)

            candidates.add(
                ParsedAmountCandidate(
                    amount = parsed,
                    rawSnippet = match.value.trim(),
                    startIndex = match.range.first,
                    endIndex = match.range.last,
                    clauseSnippet = clause,
                    hasCurrencyMarker = true
                )
            )
        }

        // 2. Check Currency-Suffixed amounts (e.g. 500 INR, 500/- INR, 0.50 rupees)
        for (match in CURRENCY_SUFFIX_AMOUNT_PATTERN.findAll(text)) {
            if (overlapsSecondary(match.range.first, match.range.last)) continue
            if (candidates.any { it.startIndex == match.range.first }) continue
            val numStr = match.groups[1]?.value ?: continue
            val parsed = parseExactAmount(numStr) ?: return null
            val clause = findClause(match.range.first, match.range.last)

            candidates.add(
                ParsedAmountCandidate(
                    amount = parsed,
                    rawSnippet = match.value.trim(),
                    startIndex = match.range.first,
                    endIndex = match.range.last,
                    clauseSnippet = clause,
                    hasCurrencyMarker = true
                )
            )
        }

        // 3. Check Action-Preceded amounts without currency (e.g. "debited by 250.0")
        for (match in ACTION_PRECEDED_AMOUNT_PATTERN.findAll(text)) {
            if (overlapsSecondary(match.range.first, match.range.last)) continue
            val numStr = match.groups[1]?.value ?: continue
            val numStart = match.value.lastIndexOf(numStr) + match.range.first
            val numEnd = numStart + numStr.length
            // EXT-009: Reject dates (20-11-26), times (10:30), phone country codes (+91), and numeric IDs
            if (numStart > 0 && text[numStart - 1] == '+') continue
            if (numEnd < text.length && (text[numEnd] == '-' || text[numEnd] == '/' || text[numEnd] == ':')) continue
            val clean = numStr.replace(",", "")
            if (clean.length >= 10 && !clean.contains(".")) continue
            val intVal = clean.toLongOrNull()
            // Reject 4-digit year (e.g. "Refunded 2026 summary") without currency marker
            if (intVal != null && intVal in 1900L..2100L && !clean.contains(".")) {
                val after = text.substring(numEnd).trimStart()
                if (after.startsWith("summary", true) || after.startsWith("statement", true) || after.startsWith("bill", true)) continue
            }
            // Reject 6-digit OTP when followed by otp/pin/code
            if (intVal != null && clean.length in 4..8 && !clean.contains(".")) {
                val after = text.substring(numEnd).trimStart().lowercase()
                if (after.startsWith("otp") || after.startsWith("pin") || after.startsWith("code")) continue
            }

            val parsed = parseExactAmount(numStr) ?: continue
            if (candidates.any { numStart >= it.startIndex && numStart <= it.endIndex }) continue

            val verbToNum = match.value.substring(0, match.value.lastIndexOf(numStr))
            if (verbToNum.contains("a/c", true) || verbToNum.contains("account", true) ||
                verbToNum.contains("card", true) || verbToNum.contains("ref", true) ||
                verbToNum.contains("utr", true) || verbToNum.contains("rrn", true) ||
                verbToNum.contains("otp", true) || verbToNum.contains("pin", true) ||
                verbToNum.contains("order", true) || verbToNum.contains("invoice", true) ||
                verbToNum.contains("inv", true) || verbToNum.contains("vpa", true) ||
                verbToNum.contains("xx", true)) {
                continue
            }

            val clause = findClause(match.range.first, match.range.last)
            candidates.add(
                ParsedAmountCandidate(
                    amount = parsed,
                    rawSnippet = match.value.trim(),
                    startIndex = match.range.first,
                    endIndex = match.range.last,
                    clauseSnippet = clause,
                    hasCurrencyMarker = false
                )
            )
        }

        // Categorize remaining (already secondary-scrubbed!) candidates.
        // Do NOT falsely taint primary cashback credits (e.g. "Cashback of ₹50 credited") as secondary!
        val isStandaloneCashbackCredit = Regex("""(?i)\b(?:cashback\s+of|cashback\s+credited|cashback\s+received)\b""").containsMatchIn(text) &&
            Regex("""(?i)\b(?:credited|received|added)\b""").containsMatchIn(text) &&
            !Regex("""(?i)\b(?:paid|debited|spent|charged|deducted)\b""").containsMatchIn(text)

        for (candidate in candidates) {
            val clause = candidate.clauseSnippet
            // Only apply balance/limit/fee/tax flags if the label is NOT already consumed in secondarySpans
            val cleanClause = SUFFIX_SECONDARY_AMOUNT_PATTERN.replace(
                INLINE_SECONDARY_AMOUNT_PATTERN.replace(clause, " "),
                " "
            )
            candidate.isBalance = BALANCE_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            candidate.isLimit = LIMIT_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            val isStandaloneFeeDebit = Regex("""(?i)\bfee\s+(?:charged|debited|deducted)\b""").containsMatchIn(cleanClause)
            candidate.isFee = !isStandaloneFeeDebit && FEE_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            candidate.isCashback = !isStandaloneCashbackCredit && CASHBACK_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            candidate.isTax = TAX_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            candidate.isTotal = TOTAL_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            candidate.hasActionVerb = TRANSACTION_ACTION_CONTEXT_PATTERN.containsMatchIn(cleanClause)
            val isConditionalOffer = Regex("""(?i)\bpay\s+(?:rs\.?|inr|₹)?\s*\d+.*(?:and get|to get|and receive)\b""").containsMatchIn(cleanClause)
            candidate.isPlanOrOffer = (PLAN_OR_OFFER_CONTEXT_PATTERN.containsMatchIn(cleanClause) || isConditionalOffer) && !candidate.hasActionVerb
        }

        // Record secondary amounts
        for (c in candidates) {
            when {
                c.isBalance -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.BALANCE, c.amount, c.rawSnippet, c.clauseSnippet)
                )
                c.isLimit -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.LIMIT, c.amount, c.rawSnippet, c.clauseSnippet)
                )
                c.isFee -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.FEE, c.amount, c.rawSnippet, c.clauseSnippet)
                )
                c.isCashback -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.CASHBACK, c.amount, c.rawSnippet, c.clauseSnippet)
                )
                c.isTax -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.TAX_OR_GST, c.amount, c.rawSnippet, c.clauseSnippet)
                )
                c.isTotal -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.TOTAL, c.amount, c.rawSnippet, c.clauseSnippet)
                )
                c.isPlanOrOffer -> secondaryAmounts.add(
                    SecondaryAmount(SecondaryAmountType.OTHER, c.amount, c.rawSnippet, c.clauseSnippet)
                )
            }
        }

        // Filter valid transaction candidates (must not be balance, limit, fee, cashback, tax, or plan price)
        val validCandidates = candidates.filter {
            !it.isBalance && !it.isLimit && !it.isFee && !it.isCashback && !it.isTax && !it.isPlanOrOffer
        }

        if (validCandidates.isEmpty()) {
            return null
        }

        // Deterministic Ranking:
        // 1. Direct transaction action verb takes highest priority (e.g. "₹500 paid" > "Total ₹590")
        // 2. Total amount candidate (if no direct action verb exists)
        // 3. Generic currency candidate
        val selected = validCandidates.firstOrNull { it.hasActionVerb && !it.isTotal }
            ?: validCandidates.firstOrNull { it.hasActionVerb }
            ?: validCandidates.firstOrNull { it.isTotal }
            ?: validCandidates.firstOrNull { it.hasCurrencyMarker }
            ?: validCandidates.firstOrNull()

        if (selected != null) {
            evidenceMap["amount"] = FieldEvidence(
                fieldName = "amount",
                extractedValue = selected.amount.toString(),
                sourceSnippet = selected.clauseSnippet,
                ruleOrPattern = if (selected.hasActionVerb) "ACTION_VERB_ASSOCIATION" else "CURRENCY_MARKER"
            )
            return selected.amount
        }

        return null
    }

    private fun extractStatus(
        text: String,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): TransactionStatus? {
        val status = when {
            PaymentFailure.declined.containsMatchIn(text) -> TransactionStatus.DECLINED
            PaymentFailure.failed.containsMatchIn(text) && !PaymentFailure.isPriorAttemptOnly(text) -> TransactionStatus.FAILED
            STATUS_PENDING_PATTERN.containsMatchIn(text) -> TransactionStatus.PENDING
            STATUS_REVERSED_PATTERN.containsMatchIn(text) -> TransactionStatus.REVERSED
            STATUS_REFUNDED_PATTERN.containsMatchIn(text) && !PaymentReturn.isFutureOrInitiated(text) -> TransactionStatus.REFUNDED
            STATUS_SUCCESS_PATTERN.containsMatchIn(text) -> TransactionStatus.SUCCESS
            else -> null
        }

        if (status != null) {
            val snippet = when (status) {
                TransactionStatus.DECLINED -> PaymentFailure.declined.find(text)?.value ?: ""
                TransactionStatus.FAILED -> PaymentFailure.failed.find(text)?.value ?: ""
                TransactionStatus.PENDING -> STATUS_PENDING_PATTERN.find(text)?.value ?: ""
                TransactionStatus.REVERSED -> STATUS_REVERSED_PATTERN.find(text)?.value ?: ""
                TransactionStatus.REFUNDED -> STATUS_REFUNDED_PATTERN.find(text)?.value ?: ""
                TransactionStatus.SUCCESS -> STATUS_SUCCESS_PATTERN.find(text)?.value ?: ""
            }
            evidenceMap["status"] = FieldEvidence(
                fieldName = "status",
                extractedValue = status.name,
                sourceSnippet = snippet,
                ruleOrPattern = "EXPLICIT_STATUS_PATTERN"
            )
        }

        return status
    }

    private val EXPLICIT_RECIPIENT_CREDIT = Regex(
        """(?i)\bcredited\s+to\s+(?:(?:your|my)\s+)?(?:vpa\b|[\w.-]+@|(?:bank\s+)?account\b|a/c\b|wallet\b)"""
    )
    private val SENDER_DEBIT = Regex(
        """(?i)\b(?:debited\s+from\s+(?:sender|remitter)|(?:sender|remitter)\s+(?:was\s+)?debited)\b"""
    )
    private val RECEIVED_FROM = Regex("""(?i)\breceived\s+(?:(?:rs\.?|inr|₹)\s*[\d,.]+\s+)?from\b""")
    private val OUTGOING_PAYMENT = Regex("""(?i)\b(?:debited|paid|sent|transferred|spent)\b""")

    private fun extractDirection(
        text: String,
        classification: NotificationClassificationResult?,
        status: TransactionStatus?,
        evidenceMap: MutableMap<String, FieldEvidence>,
        sender: String
    ): TransactionDirection {
        if (status == TransactionStatus.REVERSED && PaymentReturn.creditedReversal(text)) {
            evidenceMap["direction"] = FieldEvidence("direction", "CREDIT", "Reversal credited to account", "POSTED_REVERSAL")
            return TransactionDirection.CREDIT
        }

        // Reversals are ambiguous regarding overall ledger direction unless explicitly clarified
        if (status == TransactionStatus.REVERSED || text.contains("reversal", ignoreCase = true)) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.UNKNOWN.name,
                sourceSnippet = "Contains reversal keyword; direction left unresolved",
                ruleOrPattern = "REVERSAL_AMBIGUITY"
            )
            return TransactionDirection.UNKNOWN
        }

        // An address alone does not identify the payer. Explicit receipt or sender evidence
        // takes precedence over the generic "credited to VPA" beneficiary pattern.
        if (EXPLICIT_RECIPIENT_CREDIT.containsMatchIn(text) &&
            (SENDER_DEBIT.containsMatchIn(text) ||
                (RECEIVED_FROM.containsMatchIn(text) && !OUTGOING_PAYMENT.containsMatchIn(text)))) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.CREDIT.name,
                sourceSnippet = "Incoming transfer with explicit receipt or sender debit",
                ruleOrPattern = "RECIPIENT_CREDIT"
            )
            return TransactionDirection.CREDIT
        }

        // 1. Check for beneficiary credit in an account debit message:
        // E.g. "Your a/c ... is debited for Rs.100 ... and credited to Subhash" or "credited to VPA 9704147837-3@axl"
        val isAccountDebitedBeneficiaryCredited = Regex(
            """(?i)\b(?:debited|debit)\b.*?\b(?:(?:and\s+)?credited\s+to\s+(?!(?:your\s+|my\s+)?(?:a/c|ac|acct|account|wallet)\b)|beneficiary\b.*?\bcredited\b)"""
        ).containsMatchIn(text) || Regex(
            """(?i)\b(?:debited|debit|paid|transferred|sent|payment\s+(?:of|to|successful))\b.*?\b(?:(?:and\s+)?credited\s+to\s+(?:merchant|beneficiary|payee|vpa\b|[a-zA-Z0-9.\-_]+@)|(?:merchant|beneficiary|payee)\b.*?\bcredited\b)|\bcredited\s+to\s+(?:merchant|beneficiary|payee|vpa\b|[a-zA-Z0-9.\-_]+@)"""
        ).containsMatchIn(text)

        if (isAccountDebitedBeneficiaryCredited) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.DEBIT.name,
                sourceSnippet = "User payment/account debit with merchant/beneficiary credit clause",
                ruleOrPattern = "ACCOUNT_DEBIT_BENEFICIARY_CREDIT"
            )
            return TransactionDirection.DEBIT
        }

        // 2. Check for account credited with sender debited:
        // E.g. "Rs 500 credited to your A/c ending 1234 debited from sender rahul@okhdfcbank"
        val isAccountCreditedSenderDebited = Regex(
            """(?i)\b(?:credited|credit|received)\b.*?\b(?:(?:and\s+)?debited\s+from\b|from\s+(?:a/c|account|sender)?\s*.*?\bdebited\b)|\bdebited\s+from\s+(?:sender|remitter|[a-zA-Z0-9.\-_]+@)\b"""
        ).containsMatchIn(text)

        if (isAccountCreditedSenderDebited) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.CREDIT.name,
                sourceSnippet = "User account credited with sender debit clause",
                ruleOrPattern = "ACCOUNT_CREDIT_SENDER_DEBIT"
            )
            return TransactionDirection.CREDIT
        }

        // 2b. Secondary cashback/reward clause handling (e.g. "Paid Rs 299 to Jio. Rs 25 cashback credited to wallet")
        val hasPrimarySpendWithCashback = Regex("""(?i)\b(?:paid|debited|spent|purchase|recharge|payment)\b.*?\b(?:cashback|reward)\s+(?:of\s+(?:rs\.?|inr|₹)?\s*[\d,]+(?:\.\d{1,2})?\s+)?(?:credited|received|added)""").containsMatchIn(text)
        if (hasPrimarySpendWithCashback) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.DEBIT.name,
                sourceSnippet = "Primary spend with secondary cashback reward clause",
                ruleOrPattern = "PRIMARY_SPEND_WITH_CASHBACK"
            )
            return TransactionDirection.DEBIT
        }

        // 2b-bis. Cashback credit referencing an earlier purchase (e.g. "Rs.200 cashback received for Rs.2000 purchase")
        if (Regex("""(?i)\bcashback\s+(?:of\s+(?:rs\.?|inr|₹)?\s*[\d,.]+\s+)?(?:received|credited)\b""").containsMatchIn(text) &&
            !Regex("""(?i)\b(?:paid|debited|spent|charged|deducted)\b""").containsMatchIn(text)
        ) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.CREDIT.name,
                sourceSnippet = "Cashback credited/received",
                ruleOrPattern = "CASHBACK_CREDIT"
            )
            return TransactionDirection.CREDIT
        }

        // 2c. Explicit user account credited vs debited dominance (ignore future passive phrases like "will be debited")
        val directionText = Regex("""(?i)\b(?:will|would|may|might|shall|to)\s+be\s+(?:debited|credited|deducted|charged|refunded|reversed)\b""").replace(text, " ")
        val hasSenderDebit = Regex("""\bdebited\s+from\s+(?:sender|remitter|[a-zA-Z0-9.\-_]+@)""", RegexOption.IGNORE_CASE).containsMatchIn(directionText)
        val hasMerchantPayeeCredit = Regex("""\bcredited\s+to\s+(?:merchant|beneficiary|payee|vpa|[a-zA-Z0-9.\-_]+@)""", RegexOption.IGNORE_CASE).containsMatchIn(directionText)

        val isUserAccountCredited = (Regex(
            """(?i)\b(?:your\s+)?(?:a/c|acct|acc|account|wallet)\b.*?\b(?:is\s+|was\s+|has been\s+)?credited\b|\b(?:is\s+|was\s+|has been\s+)?credited\s+(?:in|into|to|with|by|for|on)\s+(?:your\s+)?(?:a/c|acct|acc|account|wallet)\b|\bcredited\s+to\s+(?:your|my)\s+(?:a/c|acct|acc|account|wallet)\b|\bcredited\s+to\s+[x*]*\d{3,6}\b|\b(?:payment|transfer)\s+(?:of\s+(?:rs\.?|inr|₹)?\s*[\d,]+(?:\.\d{1,2})?(?:/-)?\s+)?to\s+(?:your|my)\s+(?:a/c|acct|acc|account|wallet)\b|\btransferred\s+to\s+(?:your\s+|my\s+)?(?:a/c|acct|acc|account|wallet)\b"""
        ).containsMatchIn(directionText)) && !hasMerchantPayeeCredit && !hasPrimarySpendWithCashback
        val isUserAccountDebited = (Regex(
            """(?i)\b(?:your\s+)?(?:a/c|acct|acc|account|wallet)\b.*?\b(?:is\s+|was\s+|has been\s+)?debited\b|\b(?:is\s+|was\s+|has been\s+)?debited\s+(?:from|in|by|for)\s+(?:your\s+)?(?:a/c|acct|acc|account|wallet)\b|\bdebited\s+from\s+[x*]*\d{3,6}\b"""
        ).containsMatchIn(directionText)) && !hasSenderDebit

        if (isUserAccountCredited && !isUserAccountDebited) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.CREDIT.name,
                sourceSnippet = "User account explicitly credited",
                ruleOrPattern = "USER_ACCOUNT_EXPLICIT_CREDIT"
            )
            return TransactionDirection.CREDIT
        }

        if (isUserAccountDebited && !isUserAccountCredited) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.DEBIT.name,
                sourceSnippet = "User account explicitly debited",
                ruleOrPattern = "USER_ACCOUNT_EXPLICIT_DEBIT"
            )
            return TransactionDirection.DEBIT
        }

        // 2d. P2P Incoming payment (e.g. "Rahul sent you ₹500", "Payment of Rs 1,500 received from Ramesh")
        val isP2PIncoming = Regex("""(?i)\b(?:sent\s+you|received\s+(?:from|via)|payment\s+received\s+from|money\s+received\s+from|payment\s+of\s+(?:rs\.?|inr|₹)?\s*[\d,]+(?:\.\d{1,2})?(?:/-)?\s+received)\b""").containsMatchIn(text)
        if (isP2PIncoming && !isUserAccountDebited) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.CREDIT.name,
                sourceSnippet = "P2P incoming payment received",
                ruleOrPattern = "P2P_INCOMING_SENT_YOU"
            )
            return TransactionDirection.CREDIT
        }

        val hasDebitWord = Regex("""(?i)\b(debited|debit(?!\s*(?:card|ending|limit|offer|option))|dr(?=\s+(?:from|to|a/c))|paid|spent|withdrawn|withdrawal|deducted|charged|made on|payment\s+to\s+(?!(?:your|my)\s+(?:a/c|account|wallet))|credited\s+to\s+(?:merchant|beneficiary|payee|vpa|[a-zA-Z0-9.\-_]+@))\b""").containsMatchIn(directionText)
        val hasCreditWord = Regex("""(?i)\b(credited(?!\s+to\s+(?:merchant|beneficiary|payee|vpa|[a-zA-Z0-9.\-_]+@))|credit(?!\s*(?:card|score|limit|bill|line|facility|offer|option))|cr(?=\s+(?:to|in|into|a/c))|deposited|received|refunded)\b""").containsMatchIn(directionText)

        // Ambiguous when both debit and credit words are present
        if (hasDebitWord && hasCreditWord) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.UNKNOWN.name,
                sourceSnippet = "Contains conflicting debit and credit signals",
                ruleOrPattern = "CONFLICTING_DIRECTION"
            )
            return TransactionDirection.UNKNOWN
        }

        // Direction from Actual Transaction Event Gate
        val gateAssessment = ActualTransactionEventGate.assessClause(text)
        if (gateAssessment.actualEvent == ActualEventStatus.TRUE && gateAssessment.directionHint != TransactionDirection.UNKNOWN) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = gateAssessment.directionHint.name,
                sourceSnippet = "Actual Transaction Event Gate: ${gateAssessment.directionHint.name}",
                ruleOrPattern = "ACTUAL_EVENT_GATE_${gateAssessment.directionHint.name}"
            )
            return gateAssessment.directionHint
        }

        val hasDebitExplicit = Regex("""(?i)\b(paid to|sent to(?!\s+(?:your|my))|transferred to(?!\s+(?:your|my))|debited from|spent at|spent on|purchase at|paid at|debited by|debited for|paid using|is debited|was debited|has been debited|debited|debit(?!\s*(?:card|limit|offer|option))|dr(?=\s+(?:from|to|a/c))|deducted|charged|withdrawn|withdrawal|payment\s+made|made on(?:\s+[A-Za-z0-9 &._-]+)?\s+card|payment\s+to\s+(?!(?:your|my)\s+(?:a/c|acct|acc|account|wallet))[A-Za-z0-9 &._-]+|credited\s+to\s+(?:merchant|beneficiary|payee|vpa|[a-zA-Z0-9.\-_]+@))\b""").containsMatchIn(directionText)
        val hasCreditExplicit = Regex("""(?i)\b(received from|credited to\s+(?:(?:your|my|our)\s+(?:a/c|account|wallet)|[x*]*\d{3,6})|credited in|credited into|credited with|credited by|credited for|deposited|refund of .* received|cashback received|cashback credited|is credited|was credited|has been credited|credited(?!\s+to\s+(?:merchant|beneficiary|payee|vpa|[a-zA-Z0-9.\-_]+@))|credit(?!\s*(?:card|limit|score|bill|line|facility|offer|option))|cr(?=\s+(?:to|in|into|a/c))|added to wallet|added to your (?:account|a/c|wallet)|payment\s+to\s+(?:your|my)\s+(?:a/c|acct|acc|account|wallet))\b""").containsMatchIn(directionText)

        if (hasCreditExplicit && !hasDebitExplicit) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.CREDIT.name,
                sourceSnippet = "Explicit credit action found",
                ruleOrPattern = "EXPLICIT_CREDIT_PATTERN"
            )
            return TransactionDirection.CREDIT
        }

        if (hasDebitExplicit && !hasCreditExplicit) {
            evidenceMap["direction"] = FieldEvidence(
                fieldName = "direction",
                extractedValue = TransactionDirection.DEBIT.name,
                sourceSnippet = "Explicit debit action found",
                ruleOrPattern = "EXPLICIT_DEBIT_PATTERN"
            )
            return TransactionDirection.DEBIT
        }

        // A compact bank narration is directional only for one successful account movement on a Tier-1 bank.
        // Preserves Stage7ParserTest invariant: bare unanchored UPI/CR or UPI/DR without bank/completion stays UNKNOWN.
        if (!hasDebitWord && !hasCreditWord && status == TransactionStatus.SUCCESS) {
            val record = COMPACT_UPI.findAll(text).singleOrNull()
            if (record != null && EXPLICIT_ACCOUNT_PATTERN.containsMatchIn(text)) {
                val source = TraiSenderRegistry.classify(sender)
                if (source.isTier1Bank && !source.isHardDrop) {
                    val direction = if (record.groupValues[1].equals("CR", true))
                        TransactionDirection.CREDIT else TransactionDirection.DEBIT
                    evidenceMap["direction"] = FieldEvidence("direction", direction.name, record.value, "BANK_UPI_DIRECTION")
                    return direction
                }
            }
        }

        // Fall back to Step 4 DirectionHint if available
        if (classification != null) {
            when (classification.directionHint) {
                DirectionHint.DEBIT_HINT -> {
                    evidenceMap["direction"] = FieldEvidence(
                        fieldName = "direction",
                        extractedValue = TransactionDirection.DEBIT.name,
                        sourceSnippet = "Inherited from Step 4 debit hint",
                        ruleOrPattern = "STEP4_DEBIT_HINT"
                    )
                    return TransactionDirection.DEBIT
                }
                DirectionHint.CREDIT_HINT -> {
                    evidenceMap["direction"] = FieldEvidence(
                        fieldName = "direction",
                        extractedValue = TransactionDirection.CREDIT.name,
                        sourceSnippet = "Inherited from Step 4 credit hint",
                        ruleOrPattern = "STEP4_CREDIT_HINT"
                    )
                    return TransactionDirection.CREDIT
                }
                DirectionHint.UNKNOWN -> {}
            }
        }

        return TransactionDirection.UNKNOWN
    }

    private fun extractUpiId(
        text: String,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): String? {
        val matches = UPI_ID_PATTERN.findAll(text)
        for (match in matches) {
            val handle = match.value
            val domain = handle.substringAfter("@")
            // EXT-024: Check the ORIGINAL text after match end too so "support@amazon.in" is never truncated to "support@amazon"!
            val nextChar = text.getOrNull(match.range.last + 1)
            val followedByTld = nextChar == '.'
            if (!domain.contains(".") && !followedByTld) {
                evidenceMap["upiId"] = FieldEvidence(
                    fieldName = "upiId",
                    extractedValue = handle,
                    sourceSnippet = match.value,
                    ruleOrPattern = "UPI_ID_PATTERN"
                )
                return handle
            }
        }
        return null
    }

    private fun extractMerchantAndCounterparty(
        text: String,
        upiId: String?,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): Pair<String?, String?> {
        var rawCandidate: String? = null
        var matchedPatternName: String? = null
        var isCounterparty = false

        // 1. Check Reversal
        val reversalMatch = REVERSAL_MERCHANT_PATTERN.find(text)
        if (reversalMatch != null) {
            rawCandidate = reversalMatch.groups[1]?.value
            matchedPatternName = "REVERSAL_MERCHANT_PATTERN"
        }

        // 2. Check Incoming (Counterparty / Sender)
        if (rawCandidate == null) {
            for (pattern in INCOMING_MERCHANT_PATTERNS) {
                val match = pattern.find(text)
                if (match != null) {
                    rawCandidate = match.groups[1]?.value
                    matchedPatternName = "INCOMING_MERCHANT_PATTERN"
                    isCounterparty = true
                    break
                }
            }
        }

        // 3. Check Outgoing (Payee / Merchant)
        if (rawCandidate == null) {
            for (pattern in OUTGOING_MERCHANT_PATTERNS) {
                val match = pattern.find(text)
                if (match != null) {
                    rawCandidate = match.groups[1]?.value
                    matchedPatternName = "OUTGOING_MERCHANT_PATTERN"
                    break
                }
            }
        }

        if (rawCandidate == null) {
            return Pair(null, null)
        }

        // Clean candidate
        var cleaned = rawCandidate.trim()

        // Stop at sentence boundary (period followed by whitespace or end of string)
        val periodMatch = Regex("""\.(?:\s+|$)""").find(cleaned)
        if (periodMatch != null) {
            cleaned = cleaned.substring(0, periodMatch.range.first).trim()
        }

        // Stop before newline
        if (cleaned.contains("\n")) {
            cleaned = cleaned.substringBefore("\n").trim()
        }

        val boundaryMatch = MERCHANT_BOUNDARY_PATTERN.find(cleaned)
        if (boundaryMatch != null && boundaryMatch.range.first > 0) {
            cleaned = cleaned.substring(0, boundaryMatch.range.first).trim()
        }

        // Strip trailing and leading punctuation / brackets / parentheses
        cleaned = cleaned.trimEnd('.', ',', ';', ':', '!', '-', '\'', '"', '(', ')', '[', ']', '{', '}').trim()
        cleaned = cleaned.trimStart('.', ',', ';', ':', '!', '-', '\'', '"', '(', ')', '[', ']', '{', '}').trim()

        // Strip trailing parenthesized reference noise like "(UPI Ref 123)" or "(Ref 4321)"
        if (cleaned.contains("(") && cleaned.endsWith(")")) {
            val parenContent = cleaned.substringAfterLast("(")
            if (Regex("""(?i)\b(upi|ref|txn|utr|rrn|bal|id|p2p|transfer)\b""").containsMatchIn(parenContent)) {
                cleaned = cleaned.substringBeforeLast("(").trim()
            }
        }

        // Strip trailing standalone masked account or numeric reference (e.g. "Subhash XXXXXX1234" or "Subhash 123456")
        cleaned = cleaned.replace(Regex("""\s+[xX*\u2022\u25CF\d]{4,}\s*$"""), "").trim()

        // Remove trailing punctuation again after parenthetical/mask strip
        cleaned = cleaned.trimEnd('.', ',', ';', ':', '!', '-', '\'', '"', '(', ')', '[', ']', '{', '}').trim()

        // If candidate matches UPI ID or starts with UPI ID, do NOT treat as merchant name
        if (cleaned.contains("@")) {
            return Pair(null, null)
        }

        // Reject if it starts with invalid prefix like "account", "card", "vpa", "ac"
        if (INVALID_MERCHANT_PREFIX_PATTERN.containsMatchIn(cleaned)) {
            return Pair(null, null)
        }

        // Reject if purely numeric, masked, or symbols (e.g. "****1234", "XXXXX", "123456")
        if (cleaned.matches(Regex("""^[xX*\u2022\u25CF\d\s\-#.]+$"""))) {
            return Pair(null, null)
        }

        if (cleaned.length < 2) {
            return Pair(null, null)
        }

        if (cleaned.equals("unknown", ignoreCase = true) || cleaned.equals("unknown merchant", ignoreCase = true)) {
            return Pair(null, null)
        }

        val fieldKey = if (isCounterparty) "counterparty" else "merchant"
        evidenceMap[fieldKey] = FieldEvidence(
            fieldName = fieldKey,
            extractedValue = cleaned,
            sourceSnippet = "$rawCandidate -> $cleaned",
            ruleOrPattern = matchedPatternName
        )

        return if (isCounterparty) {
            Pair(cleaned, cleaned)
        } else {
            Pair(cleaned, null)
        }
    }

    private val GENERIC_APP_OR_NOTIFICATION_TITLES = setOf(
        "google pay", "gpay", "phonepe", "paytm", "bhim", "bhim upi", "cred",
        "amazon pay", "mobikwik", "freecharge", "whatsapp", "messages", "sms",
        "banking alert", "bank alert", "payment alert", "transaction alert",
        "notification", "alert", "security alert", "system", "android system", "bank"
    )

    private val NON_STANDALONE_TITLE_KEYWORDS = setOf(
        "bank", "banking", "bk", "alert", "alerts", "notification", "notifications",
        "notice", "update", "updates", "reminder", "message", "messages", "sms",
        "otp", "statement", "balance", "bal", "offer", "win", "prize",
        "recharge", "bill", "due", "payment", "payments", "pay", "transaction",
        "transactions", "txn", "security", "system", "service", "services",
        "debit", "credit", "credited", "debited", "upi", "wallet", "account", "a/c"
    )

    private val BANK_CODE_PATTERNS = listOf(
        "ippb", "sbi", "sbiinb", "sbiupi", "sbipsg", "apgb", "hdfc", "hdfcbk", "icici", "icicib",
        "axis", "axisbk", "pnb", "pnbsms", "bob", "bobsms", "baroda", "kotak", "kotakb",
        "canara", "canbnk", "idfc", "idfcfb", "indusind", "yesbank", "yesbnk", "rbl", "rblbnk",
        "federal", "fedbnk", "unionbank", "uboi", "uco", "boi", "iob", "cbi", "centralbank",
        "paytm", "phonepe", "gpay", "cred", "mobikwik"
    )

    fun extractMerchantFromTitle(title: String?): String? {
        if (title.isNullOrBlank()) return null
        val trimmed = title.trim()
        val lower = trimmed.lowercase()
        if (lower in GENERIC_APP_OR_NOTIFICATION_TITLES) return null

        // 1. Action title e.g. "Paid to Ramesh", "Payment to Swiggy", "Transfer to Ravi"
        val actionTitleMatch = Regex("""\b(?:paid|sent|transferred|transfer|payment)\s+(?:to|at|towards)\s+([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,40})""", RegexOption.IGNORE_CASE).find(trimmed)
        if (actionTitleMatch != null) {
            val name = actionTitleMatch.groups[1]?.value?.trim()?.trimEnd('.', ',', ';', ':', '!', '-')
            if (!name.isNullOrBlank() && name.length >= 2 && !name.equals("unknown", ignoreCase = true) && name.lowercase() !in GENERIC_APP_OR_NOTIFICATION_TITLES) {
                return name
            }
        }

        // 2. Incoming title e.g. "Refund from Amazon", "Received from Subhash"
        val incomingTitleMatch = Regex("""\b(?:received|refund\s+of|money\s+received)\s+from\s+([A-Za-z0-9][A-Za-z0-9 &._\-@']{1,40})""", RegexOption.IGNORE_CASE).find(trimmed)
        if (incomingTitleMatch != null) {
            val name = incomingTitleMatch.groups[1]?.value?.trim()?.trimEnd('.', ',', ';', ':', '!', '-')
            if (!name.isNullOrBlank() && name.length >= 2 && !name.equals("unknown", ignoreCase = true) && name.lowercase() !in GENERIC_APP_OR_NOTIFICATION_TITLES) {
                return name
            }
        }

        // 3. Standalone clean contact/merchant title e.g. "Ramesh Kumar", "Chai Point", "Swiggy"
        // Disqualify if title contains any banking, telecom, or system keywords
        val words = lower.split(Regex("""[^a-z0-9]+""")).filter { it.isNotBlank() }
        val hasDisallowedWord = words.any { it in NON_STANDALONE_TITLE_KEYWORDS }
        val isSmsOrBankSenderCode = (Regex("""^(?:[A-Za-z]{2}-)?[A-Za-z0-9]{3,11}(?:-[A-Za-z0-9]+)?$""").matches(trimmed) &&
            (trimmed.contains("-") || trimmed.length in 3..8 && trimmed.all { it.isLetterOrDigit() && !it.isLowerCase() })) ||
            TraiSenderRegistry.classify(trimmed).senderTier != SenderTier.UNKNOWN
        val hasBankToken = BANK_CODE_PATTERNS.any { lower.contains(it) }

        if (!hasDisallowedWord && !isSmsOrBankSenderCode && !hasBankToken && trimmed.length in 2..40 && !Regex("""^\d+$""").matches(trimmed)) {
            val cleaned = trimmed.replace(Regex("""(?i)\s*[-|]\s*(?:payment|upi|alert|successful).*$"""), "").trim()
            if (cleaned.length >= 2 && cleaned.lowercase() !in GENERIC_APP_OR_NOTIFICATION_TITLES) {
                return cleaned
            }
        }

        return null
    }

    private data class ExtractedReferences(
        val refId: String?,
        val utr: String?,
        val rrn: String?,
        val upiTxnId: String?
    )

    private fun extractReferences(
        text: String,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): ExtractedReferences {
        var upiRef: String? = null
        var utr: String? = null
        var rrn: String? = null
        var generalRef: String? = null

        val upiMatch = UPI_REF_PATTERN.find(text)
        if (upiMatch != null) {
            upiRef = upiMatch.groups[1]?.value?.trim()
            if (upiRef != null) {
                evidenceMap["upiTransactionId"] = FieldEvidence(
                    fieldName = "upiTransactionId",
                    extractedValue = upiRef,
                    sourceSnippet = upiMatch.value,
                    ruleOrPattern = "UPI_REF_PATTERN"
                )
            }
        }

        if (upiRef == null) {
            val upiSlashMatch = UPI_SLASH_REF_PATTERN.find(text)
            if (upiSlashMatch != null) {
                val slashRef = upiSlashMatch.groups[1]?.value?.trim()
                if (slashRef != null) {
                    upiRef = slashRef
                    evidenceMap["upiTransactionId"] = FieldEvidence(
                        fieldName = "upiTransactionId",
                        extractedValue = slashRef,
                        sourceSnippet = upiSlashMatch.value,
                        ruleOrPattern = "UPI_SLASH_REF_PATTERN"
                    )
                }
            }
        }

        if (upiRef == null) {
            COMPACT_UPI.findAll(text).singleOrNull()?.let { record ->
                val id = record.groupValues[2]
                upiRef = id
                evidenceMap["upiTransactionId"] = FieldEvidence("upiTransactionId", id, record.value, "COMPACT_UPI_REF")
            }
        }

        val utrMatch = UTR_PATTERN.find(text)
        if (utrMatch != null) {
            utr = utrMatch.groups[1]?.value?.trim()
            if (utr != null) {
                evidenceMap["utr"] = FieldEvidence(
                    fieldName = "utr",
                    extractedValue = utr,
                    sourceSnippet = utrMatch.value,
                    ruleOrPattern = "UTR_PATTERN"
                )
            }
        }

        val rrnMatch = RRN_PATTERN.find(text)
        if (rrnMatch != null) {
            rrn = rrnMatch.groups[1]?.value?.trim()
            if (rrn != null) {
                evidenceMap["rrn"] = FieldEvidence(
                    fieldName = "rrn",
                    extractedValue = rrn,
                    sourceSnippet = rrnMatch.value,
                    ruleOrPattern = "RRN_PATTERN"
                )
            }
        }

        val genMatches = GENERAL_REF_PATTERN.findAll(text)
        for (genMatch in genMatches) {
            val candidate = genMatch.groups[1]?.value?.trim()
            // Avoid capturing word "No", trivial noise, status words, or helpline numbers
            if (candidate != null &&
                !candidate.equals("no", ignoreCase = true) &&
                !candidate.equals("erence", ignoreCase = true) &&
                !candidate.equals("reference", ignoreCase = true) &&
                !candidate.equals("successful", ignoreCase = true) &&
                !candidate.equals("completed", ignoreCase = true) &&
                !candidate.equals("failed", ignoreCase = true) &&
                !candidate.equals("pending", ignoreCase = true) &&
                !candidate.startsWith("1800") &&
                !candidate.startsWith("1860") &&
                candidate.length >= 3) {
                generalRef = candidate
                evidenceMap["referenceId"] = FieldEvidence(
                    fieldName = "referenceId",
                    extractedValue = candidate,
                    sourceSnippet = genMatch.value,
                    ruleOrPattern = "GENERAL_REF_PATTERN"
                )
                break
            }
        }

        // If referenceId is null, but upiRef, utr, or rrn was extracted, populate referenceId as primary reference
        val primaryRef = generalRef ?: upiRef ?: utr ?: rrn

        return ExtractedReferences(
            refId = primaryRef,
            utr = utr,
            rrn = rrn,
            upiTxnId = upiRef
        )
    }

    private fun cleanAccountSuffix(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        return when {
            digits.length >= 4 -> digits.takeLast(4)
            digits.length == 3 -> digits
            else -> null
        }
    }

    private fun extractAccountSuffix(
        text: String,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): String? {
        // Priority 1: Explicit account context ("A/c", "account", "acct", "account ending", etc.)
        val explicitMatch = EXPLICIT_ACCOUNT_PATTERN.find(text)
        if (explicitMatch != null) {
            val rawDigits = explicitMatch.groups[1]?.value
            if (rawDigits != null) {
                val clean = cleanAccountSuffix(rawDigits)
                if (clean != null) {
                    evidenceMap["accountSuffix"] = FieldEvidence(
                        fieldName = "accountSuffix",
                        extractedValue = clean,
                        sourceSnippet = explicitMatch.value,
                        ruleOrPattern = "EXPLICIT_ACCOUNT_PATTERN"
                    )
                    return clean
                }
            }
        }

        // Priority 2: Masked account pattern with clear masking characters ("XXXXX9020", "****9020", etc.)
        // Deterministic scan: inspect candidates left-to-right, selecting the first valid account candidate.
        val maskedMatches = MASKED_ACCOUNT_PATTERN.findAll(text)
        for (match in maskedMatches) {
            val prefix = text.substring(0, match.range.first).trimEnd()

            // Disqualify if preceded by card context (handled by extractCardSuffix)
            if (CARD_PREFIX_PATTERN.containsMatchIn(prefix)) {
                continue
            }

            // Disqualify if preceded by reference / OTP / PIN context
            if (NON_ACCOUNT_PREFIX_PATTERN.containsMatchIn(prefix)) {
                continue
            }

            val rawDigits = match.groups[2]?.value ?: continue
            val clean = cleanAccountSuffix(rawDigits) ?: continue

            evidenceMap["accountSuffix"] = FieldEvidence(
                fieldName = "accountSuffix",
                extractedValue = clean,
                sourceSnippet = match.value,
                ruleOrPattern = "MASKED_ACCOUNT_PATTERN"
            )
            return clean
        }

        return null
    }

    private fun extractCardSuffix(
        text: String,
        evidenceMap: MutableMap<String, FieldEvidence>
    ): String? {
        val match = CARD_SUFFIX_PATTERN.find(text) ?: return null
        val rawDigits = match.groups[1]?.value ?: return null
        val suffix = cleanAccountSuffix(rawDigits) ?: return null
        evidenceMap["cardSuffix"] = FieldEvidence(
            fieldName = "cardSuffix",
            extractedValue = suffix,
            sourceSnippet = match.value,
            ruleOrPattern = "CARD_SUFFIX_PATTERN"
        )
        return suffix
    }

    data class ExtractedTemporalDetails(
        val timestamp: Long,
        val source: TimestampSource,
        val dateString: String?,
        val timeString: String?,
        val temporalEvidence: TemporalTransactionEvidence,
        val precision: TimestampPrecision = temporalEvidence.timestampPrecision
    )

    private fun formatTime(hour: Int, minute: Int, seconds: String): String =
        if (seconds.isEmpty()) String.format(Locale.ROOT, "%02d:%02d", hour, minute)
        else String.format(Locale.ROOT, "%02d:%02d:%02d", hour, minute, seconds.toInt())

    private fun strictCalendar(year: Int, month0: Int, day: Int, hour: Int, minute: Int, second: Int): java.util.Calendar? {
        if (month0 !in 0..11 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) return null
        if (year !in 1990..2100) return null
        return try {
            java.util.Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(year, month0, day, hour, minute, second)
                set(java.util.Calendar.MILLISECOND, 0)
                // Force strict validation immediately.
                timeInMillis
            }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun isValidCalendarDate(year: Int, month0: Int, day: Int): Boolean =
        strictCalendar(year, month0, day, 0, 0, 0) != null

    /**
     * Bounded missing-year inference (TSD-007):
     * Uses anchor year unless that date is > 7 days in the future relative to anchor (e.g. Dec 31 received Jan 1),
     * in which case it rolls back to anchorYear - 1.
     */
    private fun inferYearForMissingYear(month0: Int, day: Int, baseCal: java.util.Calendar): Int? {
        val baseYear = baseCal.get(java.util.Calendar.YEAR)
        val futureLimitMillis = baseCal.timeInMillis + 7L * 24L * 60L * 60L * 1000L
        val currentYearCal = strictCalendar(baseYear, month0, day, 0, 0, 0)
        if (currentYearCal != null && currentYearCal.timeInMillis > futureLimitMillis) {
            val prevYear = baseYear - 1
            return if (isValidCalendarDate(prevYear, month0, day)) prevYear else null
        }
        if (currentYearCal != null) return baseYear
        val prevYear = baseYear - 1
        return if (isValidCalendarDate(prevYear, month0, day)) prevYear else null
    }

    private fun hasUnrelatedDatePrefix(text: String, matchStart: Int): Boolean {
        val prefixStart = (matchStart - 32).coerceAtLeast(0)
        val prefix = text.substring(prefixStart, matchStart)
        return UNRELATED_DATE_PREFIX_PATTERN.containsMatchIn(prefix)
    }

    private fun hasCurrencyPrefixBeforeDay(text: String, matchStart: Int): Boolean {
        val prefixStart = (matchStart - 8).coerceAtLeast(0)
        val prefix = text.substring(prefixStart, matchStart)
        return CURRENCY_BEFORE_DAY_PATTERN.containsMatchIn(prefix)
    }

    fun extractTemporalDetails(
        text: String,
        anchorTime: Long,
        evidenceMap: MutableMap<String, FieldEvidence>? = null
    ): ExtractedTemporalDetails {
        val baseTime = if (anchorTime > 0) anchorTime else System.currentTimeMillis()
        val baseCal = java.util.Calendar.getInstance().apply {
            timeInMillis = baseTime
        }

        // 1. Try Date + Time (skip unrelated due/statement/settlement dates & strictly validate calendar dates)
        for (matchDateTime in DATE_TIME_PATTERN.findAll(text)) {
            if (hasUnrelatedDatePrefix(text, matchDateTime.range.first)) continue
            val day = matchDateTime.groupValues[1].toIntOrNull() ?: continue
            val monthStr = matchDateTime.groupValues[2].lowercase()
            val month = MONTH_MAP[monthStr] ?: monthStr.toIntOrNull()?.takeIf { it in 1..12 }?.minus(1) ?: continue
            val yearStr = matchDateTime.groupValues[3]
            val year = if (yearStr.isNotBlank()) {
                val y = yearStr.toIntOrNull() ?: continue
                if (y < 100) 2000 + y else y
            } else {
                inferYearForMissingYear(month, day, baseCal) ?: continue
            }
            var hour = matchDateTime.groupValues[4].toIntOrNull() ?: continue
            val minute = matchDateTime.groupValues[5].toIntOrNull() ?: continue
            val secondStr = matchDateTime.groupValues[6]
            val second = if (secondStr.isNotBlank()) secondStr.toIntOrNull() ?: continue else 0
            val amPm = matchDateTime.groupValues[7].lowercase()
            if (amPm == "pm" && hour < 12) hour += 12
            if (amPm == "am" && hour == 12) hour = 0

            val dateCal = strictCalendar(year, month, day, 0, 0, 0) ?: continue
            val cal = strictCalendar(year, month, day, hour, minute, second) ?: continue
            val ts = cal.timeInMillis
            val dateTs = dateCal.timeInMillis
            val rawDateStr = matchDateTime.groupValues[0].substringBefore(" at ").substringBefore(",").substringBefore(" ").trim()
            val rawTimeStr = formatTime(hour, minute, secondStr)

            evidenceMap?.put("transactionTimestamp", FieldEvidence(
                fieldName = "transactionTimestamp",
                extractedValue = ts.toString(),
                sourceSnippet = matchDateTime.value,
                ruleOrPattern = "DATE_TIME_PATTERN"
            ))

            val temporal = TemporalTransactionEvidence(
                transactionDateMillis = dateTs,
                transactionTimeMillis = ts,
                sourceEventTimeMillis = baseTime,
                timestampSource = TimestampSource.CONTENT,
                timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME
            )

            return ExtractedTemporalDetails(
                timestamp = ts,
                source = TimestampSource.CONTENT,
                dateString = rawDateStr,
                timeString = rawTimeStr,
                temporalEvidence = temporal,
                precision = TimestampPrecision.EXPLICIT_DATE_TIME
            )
        }

        // 2. Try Time + Date (e.g. "10:30 AM on 25-Sep", "10:30 on 25/09/2026")
        for (matchTimeDate in TIME_DATE_PATTERN.findAll(text)) {
            if (hasUnrelatedDatePrefix(text, matchTimeDate.range.first)) continue
            var hour = matchTimeDate.groupValues[1].toIntOrNull() ?: continue
            val minute = matchTimeDate.groupValues[2].toIntOrNull() ?: continue
            val secondStr = matchTimeDate.groupValues[3]
            val second = if (secondStr.isNotBlank()) secondStr.toIntOrNull() ?: continue else 0
            val amPm = matchTimeDate.groupValues[4].lowercase()
            if (amPm == "pm" && hour < 12) hour += 12
            if (amPm == "am" && hour == 12) hour = 0

            val day = matchTimeDate.groupValues[5].toIntOrNull() ?: continue
            val monthStr = matchTimeDate.groupValues[6].lowercase()
            val month = MONTH_MAP[monthStr] ?: monthStr.toIntOrNull()?.takeIf { it in 1..12 }?.minus(1) ?: continue
            val yearStr = matchTimeDate.groupValues[7]
            val year = if (yearStr.isNotBlank()) {
                val y = yearStr.toIntOrNull() ?: continue
                if (y < 100) 2000 + y else y
            } else {
                inferYearForMissingYear(month, day, baseCal) ?: continue
            }

            val dateCal = strictCalendar(year, month, day, 0, 0, 0) ?: continue
            val cal = strictCalendar(year, month, day, hour, minute, second) ?: continue
            val ts = cal.timeInMillis
            val dateTs = dateCal.timeInMillis
            val rawTimeStr = formatTime(hour, minute, secondStr)
            val rawDateStr = matchTimeDate.value.substringAfter("on ").substringAfter("dated ").trim()

            evidenceMap?.put("transactionTimestamp", FieldEvidence(
                fieldName = "transactionTimestamp",
                extractedValue = ts.toString(),
                sourceSnippet = matchTimeDate.value,
                ruleOrPattern = "TIME_DATE_PATTERN"
            ))

            val temporal = TemporalTransactionEvidence(
                transactionDateMillis = dateTs,
                transactionTimeMillis = ts,
                sourceEventTimeMillis = baseTime,
                timestampSource = TimestampSource.CONTENT,
                timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME
            )

            return ExtractedTemporalDetails(
                timestamp = ts,
                source = TimestampSource.CONTENT,
                dateString = rawDateStr,
                timeString = rawTimeStr,
                temporalEvidence = temporal,
                precision = TimestampPrecision.EXPLICIT_DATE_TIME
            )
        }

        // 3. Try Date Only (Named Month: e.g. "on date 02Sep26", "on 02-Sep-2026", "on 25-Dec")
        for (matchNamedDate in DATE_NAMED_MONTH_PATTERN.findAll(text)) {
            if (hasUnrelatedDatePrefix(text, matchNamedDate.range.first)) continue
            if (hasCurrencyPrefixBeforeDay(text, matchNamedDate.range.first)) continue
            val day = matchNamedDate.groupValues[1].toIntOrNull() ?: continue
            val monthStr = matchNamedDate.groupValues[2].lowercase()
            val month = MONTH_MAP[monthStr] ?: continue
            val yearStr = matchNamedDate.groupValues[3]
            // Avoid matching stray "<digits> may" prose without year or separator unless "on/dated" preceded it
            if (yearStr.isBlank() && monthStr == "may" &&
                !matchNamedDate.value.contains("-") && !matchNamedDate.value.contains("/") &&
                !matchNamedDate.value.lowercase().startsWith("on ")) {
                continue
            }
            val year = if (yearStr.isNotBlank()) {
                val y = yearStr.toIntOrNull() ?: continue
                if (y < 100) 2000 + y else y
            } else {
                inferYearForMissingYear(month, day, baseCal) ?: continue
            }

            val dateCal = strictCalendar(year, month, day, 0, 0, 0) ?: continue
            val dateTs = dateCal.timeInMillis
            val rawDateStr = matchNamedDate.value.replace(Regex("""(?i)^on\s+(?:date\s+)?"""), "").trim()

            evidenceMap?.put("transactionTimestamp", FieldEvidence(
                fieldName = "transactionTimestamp",
                extractedValue = dateTs.toString(),
                sourceSnippet = matchNamedDate.value,
                ruleOrPattern = "DATE_NAMED_MONTH_PATTERN"
            ))

            val temporal = TemporalTransactionEvidence(
                transactionDateMillis = dateTs,
                transactionTimeMillis = null, // Explicitly null: message had no time
                sourceEventTimeMillis = baseTime,
                timestampSource = TimestampSource.CONTENT,
                timestampPrecision = TimestampPrecision.EXPLICIT_DATE_ONLY
            )

            return ExtractedTemporalDetails(
                timestamp = dateTs,
                source = TimestampSource.CONTENT,
                dateString = rawDateStr,
                timeString = null, // Will result in transactionTime = "UNKNOWN"
                temporalEvidence = temporal,
                precision = TimestampPrecision.EXPLICIT_DATE_ONLY
            )
        }

        // 4. Try Date Only (Numeric Month: e.g. "on 02-09-26", "15/09/2026")
        for (matchNumDate in DATE_NUMERIC_PATTERN.findAll(text)) {
            if (hasUnrelatedDatePrefix(text, matchNumDate.range.first)) continue
            val day = matchNumDate.groupValues[1].toIntOrNull() ?: continue
            val monthNum = matchNumDate.groupValues[2].toIntOrNull() ?: continue
            if (monthNum !in 1..12) continue
            val yearStr = matchNumDate.groupValues[3]
            val year = if (yearStr.isNotBlank()) {
                val y = yearStr.toIntOrNull() ?: continue
                if (y < 100) 2000 + y else y
            } else {
                inferYearForMissingYear(monthNum - 1, day, baseCal) ?: continue
            }

            val dateCal = strictCalendar(year, monthNum - 1, day, 0, 0, 0) ?: continue
            val dateTs = dateCal.timeInMillis
            val rawDateStr = matchNumDate.value.replace(Regex("""(?i)^on\s+(?:date\s+)?"""), "").trim()

            evidenceMap?.put("transactionTimestamp", FieldEvidence(
                fieldName = "transactionTimestamp",
                extractedValue = dateTs.toString(),
                sourceSnippet = matchNumDate.value,
                ruleOrPattern = "DATE_NUMERIC_PATTERN"
            ))

            val temporal = TemporalTransactionEvidence(
                transactionDateMillis = dateTs,
                transactionTimeMillis = null, // Explicitly null: message had no time
                sourceEventTimeMillis = baseTime,
                timestampSource = TimestampSource.CONTENT,
                timestampPrecision = TimestampPrecision.EXPLICIT_DATE_ONLY
            )

            return ExtractedTemporalDetails(
                timestamp = dateTs,
                source = TimestampSource.CONTENT,
                dateString = rawDateStr,
                timeString = null, // Will result in transactionTime = "UNKNOWN"
                temporalEvidence = temporal,
                precision = TimestampPrecision.EXPLICIT_DATE_ONLY
            )
        }

        // 5. Try Time Only (e.g. "at 10:30 AM", "10:30", "time 14:30") with midnight rollover guard (TSD-007)
        for (matchTime in TIME_ONLY_PATTERN.findAll(text)) {
            if (hasUnrelatedDatePrefix(text, matchTime.range.first)) continue
            var hour = matchTime.groupValues[1].toIntOrNull() ?: continue
            val minute = matchTime.groupValues[2].toIntOrNull() ?: continue
            val secondStr = matchTime.groupValues[3]
            val second = if (secondStr.isNotBlank()) secondStr.toIntOrNull() ?: continue else 0
            val amPm = matchTime.groupValues[4].lowercase()
            if (amPm == "pm" && hour < 12) hour += 12
            if (amPm == "am" && hour == 12) hour = 0

            val cal = strictCalendar(
                baseCal.get(java.util.Calendar.YEAR),
                baseCal.get(java.util.Calendar.MONTH),
                baseCal.get(java.util.Calendar.DAY_OF_MONTH),
                hour, minute, second
            ) ?: continue
            // If time-only alert arrives just after midnight (e.g. 23:55 received at 00:02),
            // roll back 1 day instead of shifting the transaction forward ~24 hours.
            if (cal.timeInMillis > baseTime + 15L * 60L * 1000L) {
                cal.add(java.util.Calendar.DAY_OF_MONTH, -1)
            }
            val ts = cal.timeInMillis
            val rawTimeStr = matchTime.value.trim()
            evidenceMap?.put("transactionTimestamp", FieldEvidence(
                fieldName = "transactionTimestamp",
                extractedValue = ts.toString(),
                sourceSnippet = matchTime.value,
                ruleOrPattern = "TIME_ONLY_PATTERN"
            ))

            val temporal = TemporalTransactionEvidence(
                transactionDateMillis = null,
                transactionTimeMillis = ts,
                sourceEventTimeMillis = baseTime,
                timestampSource = TimestampSource.CONTENT,
                timestampPrecision = TimestampPrecision.EXPLICIT_TIME_ONLY
            )

            return ExtractedTemporalDetails(
                timestamp = ts,
                source = TimestampSource.CONTENT,
                dateString = null,
                timeString = rawTimeStr,
                temporalEvidence = temporal,
                precision = TimestampPrecision.EXPLICIT_TIME_ONLY
            )
        }

        // 6. Fallback (neither date nor time in content)
        val fallbackSource = if (anchorTime > 0) TimestampSource.NOTIFICATION_POST_TIME else TimestampSource.FALLBACK
        val temporal = TemporalTransactionEvidence(
            transactionDateMillis = null,
            transactionTimeMillis = null,
            sourceEventTimeMillis = baseTime,
            timestampSource = fallbackSource,
            timestampPrecision = TimestampPrecision.RECEIPT_FALLBACK
        )

        return ExtractedTemporalDetails(
            timestamp = baseTime,
            source = fallbackSource,
            dateString = null,
            timeString = null,
            temporalEvidence = temporal,
            precision = TimestampPrecision.RECEIPT_FALLBACK
        )
    }

    @Deprecated("Prefer extractTemporalDetails() which preserves TimestampPrecision and receipt anchor.")
    fun extractTransactionTimestamp(
        text: String,
        postTime: Long,
        evidenceMap: MutableMap<String, FieldEvidence>? = null
    ): Pair<Long, TimestampSource>? {
        val details = extractTemporalDetails(text, postTime, evidenceMap)
        return if (details.source == TimestampSource.CONTENT) {
            Pair(details.timestamp, details.source)
        } else {
            null
        }
    }

    fun extractPaymentRail(text: String): String? {
        val match = Regex("""(?i)\b(UPI|IMPS|NEFT|RTGS|ATM|POS|CARD|NETBANKING)\b""").find(text)
        return match?.value?.uppercase()
    }

    fun extractBank(
        text: String,
        sender: String? = null,
        userAccounts: List<UserAccountContext> = emptyList(),
        accountSuffix: String? = null
    ): String? {
        // 1. User Account Context
        if (accountSuffix != null && userAccounts.isNotEmpty()) {
            val matched = userAccounts.firstOrNull { it.matchesAccountSuffix(accountSuffix) }
            if (!matched?.bankName.isNullOrBlank()) {
                return normalizeBankName(matched?.bankName!!)
            }
        }

        // 2. Trailing hyphen/dash suffix: e.g. "-IPPB", "-SBI", "-APGBank", ".-IPPB" (strip URLs first to prevent matching URL path slugs)
        val textWithoutUrls = NotificationNormalizer.stripUrls(text)
        val suffixMatch = Regex("""(?i)[-–—]\s*([A-Za-z0-9]{2,15}(?:Bank|BK)?)\s*[.]?\s*$""").find(textWithoutUrls)
        if (suffixMatch != null) {
            val raw = suffixMatch.groupValues[1].trim()
            if (isValidBankToken(raw)) return normalizeBankName(raw)
        }

        // 3. "thru <Bank>" e.g. "thru IPPB"
        val thruMatch = Regex("""(?i)\bthru\s+([A-Za-z0-9]{2,15})\b""").find(textWithoutUrls)
        if (thruMatch != null) {
            val raw = thruMatch.groupValues[1].trim()
            if (isValidBankToken(raw)) return normalizeBankName(raw)
        }

        // 4. Any hyphenated bank code in text: e.g. "-IPPB", "-SBI", "-APGBank"
        val anyHyphenMatch = Regex("""(?i)[-–—](IPPB|SBI|APGBank|APGB|HDFC|ICICI|AXIS|PNB|BOB|KOTAK|CANARA|UNIONB|UBIN|BOISMS|BOI|INDBNK|INDIANB|FEDBNK|IDBI|IDBIBK|AIRTELPB|PAYTMB)\b""").find(textWithoutUrls)
        if (anyHyphenMatch != null) {
            return normalizeBankName(anyHyphenMatch.groupValues[1])
        }

        // 5. Sender / Header (e.g. "AD-IPPB", "SBIUPI", "VK-SBI", "APGB", "APGBank")
        if (!sender.isNullOrBlank()) {
            val cleanSender = sender.substringAfter("-").trim()
            for (candidate in listOf("IPPB", "IPBMSG", "SBI", "APGBank", "APGB", "HDFC", "ICICI", "AXIS", "PNB", "BOB", "KOTAK", "CANARA", "UNIONB", "UBIN", "BOISMS", "BOI", "INDBNK", "INDIANB", "FEDBNK", "IDBI", "AIRTELPB", "PAYTMB")) {
                if (cleanSender.contains(candidate, ignoreCase = true)) {
                    return normalizeBankName(candidate)
                }
            }
        }

        return null
    }

    private fun normalizeBankName(raw: String): String {
        return when {
            raw.equals("APGBank", ignoreCase = true) -> "APGBank"
            raw.equals("APGB", ignoreCase = true) -> "APGB"
            raw.equals("IPBMSG", ignoreCase = true) -> "IPPB"
            else -> raw.uppercase()
        }
    }

    private fun isValidBankToken(token: String): Boolean {
        val lower = token.lowercase()
        val noise = setOf(
            "sms", "otp", "call", "info", "team", "app", "alert", "care", "help",
            "bills", "bill", "recharge", "plan", "pack", "status", "order", "mobile",
            "payment", "update", "track", "link", "click", "web", "online",
            "upi", "imps", "neft", "rtgs", "atm", "pos", "card", "netbanking"
        )
        return token.length in 2..15 && lower !in noise
    }
}
