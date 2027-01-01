package com.subhashrelangi.arctrackr.engine.account

import com.subhashrelangi.arctrackr.engine.pipeline.NotificationNormalizer
import com.subhashrelangi.arctrackr.engine.pipeline.TraiSenderRegistry
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDirection

/**
 * Result of role- and clause-scoped, order-independent institution resolution (AID-001, AID-002).
 */
data class InstitutionResolution(
    val institutionId: String? = null,
    val institutionName: String? = null,
    val evidenceSource: String = "NONE",
    val hasConflict: Boolean = false
)

/**
 * Single authoritative registry and resolver for Indian financial institutions.
 *
 * Replaces duplicate bank lists previously split across AccountIdentityExtractor,
 * StructuredTransactionExtractor, and KnownFinancialAccountMatcher.
 *
 * Guarantees:
 * 1. Order-independent evidence collection (registry list order NEVER chooses a winner).
 * 2. Strips URLs, UPI PSP handles (@okhdfcbank, @okicici, etc.), IFSC codes, and glued ref tokens
 *    before matching body text.
 * 3. Clause/role-scoped classification distinguishes owner-side accounts and bank signatures
 *    from beneficiary, payee, remitter, sender, merchant, and informational mentions.
 * 4. Contradictory strong signals (e.g. sender header != owner clause, or multiple owner banks)
 *    return [InstitutionResolution.hasConflict] = true with null institutionId rather than guessing.
 * 5. Never infers a bank from Android package names or personal mobile numbers.
 */
object CanonicalInstitutionRegistry {

    data class InstitutionDefinition(
        val id: String,
        val canonicalName: String,
        val bodyPatterns: List<Regex>,
        val senderTokens: List<String>
    )

    val DEFINITIONS: List<InstitutionDefinition> = listOf(
        InstitutionDefinition(
            id = "hdfc",
            canonicalName = "HDFC Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:HDFC\s*Bank|HDFCBK|HDFC)\b""")
            ),
            senderTokens = listOf("HDFCBK", "HDFC")
        ),
        InstitutionDefinition(
            id = "sbi",
            canonicalName = "SBI",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:State\s+Bank\s+of\s+India|SBIINB|SBIUPI|SBIPSG|SBISMS|SBINB|SBIBNK|SBI)\b""")
            ),
            senderTokens = listOf("SBIINB", "SBIUPI", "SBIPSG", "SBISMS", "SBINB", "SBIBNK", "SBI")
        ),
        InstitutionDefinition(
            id = "icici",
            canonicalName = "ICICI Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:ICICI\s*Bank|ICICIB|ICICI)\b""")
            ),
            senderTokens = listOf("ICICIB", "ICICI")
        ),
        InstitutionDefinition(
            id = "axis",
            canonicalName = "Axis Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Axis\s*Bank|AXISBK|Axis)\b""")
            ),
            senderTokens = listOf("AXISBK", "AXIS")
        ),
        InstitutionDefinition(
            id = "kotak",
            canonicalName = "Kotak Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Kotak\s*(?:Mahindra)?(?:\s*Bank)?|KOTAKB)\b""")
            ),
            senderTokens = listOf("KOTAKB", "KOTAK")
        ),
        InstitutionDefinition(
            id = "pnb",
            canonicalName = "PNB",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Punjab\s+National\s+Bank|PNBSMS|PNB)\b""")
            ),
            senderTokens = listOf("PNBSMS", "PNB")
        ),
        InstitutionDefinition(
            id = "bob",
            canonicalName = "Bank of Baroda",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Bank\s+of\s+Baroda|BOBSMS|BOB)\b""")
            ),
            senderTokens = listOf("BOBSMS", "BARODA", "BOB")
        ),
        InstitutionDefinition(
            id = "canara",
            canonicalName = "Canara Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Canara\s*Bank|CANBNK|Canara)\b""")
            ),
            senderTokens = listOf("CANBNK", "CANARA")
        ),
        InstitutionDefinition(
            id = "ippb",
            canonicalName = "IPPB",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:India\s+Post(?:\s*Payments\s*Bank)?|IPPBMS|IPBMSG|IPPB)\b""")
            ),
            senderTokens = listOf("IPPBMS", "IPBMSG", "IPPB")
        ),
        InstitutionDefinition(
            id = "apgb",
            canonicalName = "APGBank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:APGBank|APGB)\b""")
            ),
            senderTokens = listOf("APGBANK", "APGB")
        ),
        InstitutionDefinition(
            id = "union",
            canonicalName = "Union Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Union\s*Bank(?:\s*of\s*India)?|UNIONB|UBIN)\b""")
            ),
            senderTokens = listOf("UNIONB", "UNION", "UBIN")
        ),
        InstitutionDefinition(
            id = "indusind",
            canonicalName = "IndusInd Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:IndusInd(?:\s*Bank)?|INDUSB)\b""")
            ),
            senderTokens = listOf("INDUSB", "INDUSIND")
        ),
        InstitutionDefinition(
            id = "yesbank",
            canonicalName = "Yes Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Yes\s*Bank|YESBNK)\b""")
            ),
            senderTokens = listOf("YESBNK", "YESBANK")
        ),
        InstitutionDefinition(
            id = "idfc",
            canonicalName = "IDFC FIRST Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:IDFC\s*(?:FIRST)?(?:\s*Bank)?|IDFCFB)\b""")
            ),
            senderTokens = listOf("IDFCFB", "IDFC")
        ),
        InstitutionDefinition(
            id = "federal",
            canonicalName = "Federal Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Federal\s*Bank|FEDBNK)\b""")
            ),
            senderTokens = listOf("FEDBNK", "FEDERAL")
        ),
        InstitutionDefinition(
            id = "boi",
            canonicalName = "Bank of India",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Bank\s+of\s+India|BOISMS|BOIIND|BOI)\b""")
            ),
            senderTokens = listOf("BOISMS", "BOIIND", "BOI")
        ),
        InstitutionDefinition(
            id = "cbin",
            canonicalName = "Central Bank of India",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Central\s+Bank(?:\s*of\s*India)?|CBIN)\b""")
            ),
            senderTokens = listOf("CBIN", "CENTRAL")
        ),
        InstitutionDefinition(
            id = "indianbank",
            canonicalName = "Indian Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Indian\s*Bank|INDBNK|INDIANB)\b""")
            ),
            senderTokens = listOf("INDBNK", "INDIANB")
        ),
        InstitutionDefinition(
            id = "rbl",
            canonicalName = "RBL Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:RBL\s*Bank|RBLBNK|RBL)\b""")
            ),
            senderTokens = listOf("RBLBNK", "RBL")
        ),
        InstitutionDefinition(
            id = "jiopay",
            canonicalName = "Jio Payments Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Jio\s*Payments?\s*Bank|JioPay|JIOBNK)\b""")
            ),
            senderTokens = listOf("JIOPAY", "JIOBNK")
        ),
        InstitutionDefinition(
            id = "idbi",
            canonicalName = "IDBI Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:IDBI\s*Bank|IDBIBK|IDBI)\b""")
            ),
            senderTokens = listOf("IDBIBK", "IDBI")
        ),
        InstitutionDefinition(
            id = "airtelpb",
            canonicalName = "Airtel Payments Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Airtel\s*Payments?\s*Bank|AIRTELPB)\b""")
            ),
            senderTokens = listOf("AIRTELPB")
        ),
        InstitutionDefinition(
            id = "paytmpb",
            canonicalName = "Paytm Payments Bank",
            bodyPatterns = listOf(
                Regex("""(?i)\b(?:Paytm\s*Payments?\s*Bank|PAYTMB)\b""")
            ),
            senderTokens = listOf("PAYTMB")
        )
    )

    private val BY_ID: Map<String, InstitutionDefinition> = DEFINITIONS.associateBy { it.id }

    private val VPA_OR_EMAIL_REGEX = Regex("""\b[A-Za-z0-9._+-]+@[A-Za-z0-9.-]+\b""")
    private val IFSC_REGEX = Regex("""\b[A-Za-z]{4}0[A-Za-z0-9]{6}\b""")
    private val GLUED_REF_REGEX = Regex("""(?i)\b(?:ref|utr|rrn|txn|ord)[A-Za-z0-9]*\d[A-Za-z0-9]*\b""")

    private val HYPHEN_SIGNATURE_PREFIX = Regex("""[-–—]\s*$""")
    private val TRAILING_PUNCT_ONLY = Regex("""^[\s.,:;!?)\]]*$""")
    private val SENTENCE_SPLIT_BOUNDARY = Regex("""[.\n;!?]""")
    private val OWNER_ACCOUNT_NOUN_AFTER = Regex("""(?i)^\s*(?:a/c\.?|account|acct|credit\s+card|debit\s+card|card|savings?|current)\b""")
    private val BANK_ALERT_HEADER_AFTER = Regex("""(?i)^\s*(?:alert|sms|info|bank\s+alert|update)\b""")

    // Counterparty / non-owner role cues immediately preceding a bank mention within the same clause
    private val COUNTERPARTY_PREFIX = Regex(
        """(?i)\b(?:beneficiary|payee|recipient|remitter|favour\s+of|favor\s+of|ifsc|merchant|transferred\s+to|sent\s+to|paid\s+to|payment\s+to|credited\s+to\s+(?:beneficiary|payee|recipient|merchant|third[- ]?party|another)|call|contact|customer\s+(?:care|support)|helpline|support\s+at|powered\s+by|processed\s+by|gateway|razorpay|payu|billdesk|ccavenue|stripe|cashback|offer|offers|reward|rewards|discount)\b[^.;\n]*$"""
    )
    private val GENERIC_TO_PREFIX = Regex("""(?i)\b(?:to|towards?)\s+(?!your\b)[^.;\n]*$""")
    private val CREDIT_FROM_PREFIX = Regex("""(?i)\b(?:received\s+from|credited\s+from|from)\s+[^.;\n]*$""")
    private val OWNER_THRU_PREFIX = Regex("""(?i)\bthru\s*$""")
    private val OWNER_STRONG_PREFIX = Regex(
        """(?i)(?:\byour|\bfrom\s+your|\binto\s+your|\bin\s+your|\bto\s+your|\bdebited\s+(?:from|by)|\bwithdrawn\s+from|\bdeducted\s+from|\bspent\s+(?:on|from|at)|\bcharged\s+(?:on|to|by)|\bcredited\s+(?:to|in|into|by)|\bdeposited\s+(?:to|in|into|by)|\bpaid\s+(?:from|by|using|via))\s*$"""
    )
    private val OWNER_CLAUSE_RECENT = Regex(
        """(?i)\b(?:from\s+your|into\s+your|to\s+your|in\s+your|debited\s+from|debited\s+by|credited\s+by|withdrawn\s+from|deducted\s+from|spent\s+on|charged\s+on|paid\s+from|paid\s+by)\b[^.;\n]{0,30}$"""
    )
    private val CREDIT_SIGNAL = Regex("""(?i)\b(?:credited|received|deposited)\b""")
    private val CONJUNCTION_OWNER_LIST = Regex("""(?i)\b(?:a/c\.?|account|acct|card)\s*[xX*\u2022\u25CF\d]*\s+(?:and|&)\s+$""")

    // Trailing token after hyphen that represents noise, not a bank
    private val NOISE_HYPHEN_TOKENS = setOf(
        "sms", "otp", "call", "info", "team", "app", "alert", "care", "help",
        "bills", "bill", "recharge", "plan", "pack", "status", "order", "mobile",
        "payment", "update", "track", "link", "click", "web", "online",
        "upi", "imps", "neft", "rtgs", "atm", "pos", "card", "netbanking"
    )

    private enum class BodyRole {
        OWNER_SIGNATURE,
        OWNER_CLAUSE,
        COUNTERPARTY,
        NEUTRAL
    }

    /**
     * Strips URLs, UPI handles / emails, IFSC codes, and glued alphanumeric reference tokens
     * so they cannot pollute institution extraction.
     */
    fun stripNonInstitutionTokens(text: String?): String {
        if (text.isNullOrBlank()) return ""
        val withoutUrls = NotificationNormalizer.stripUrls(text)
        return withoutUrls
            .let { VPA_OR_EMAIL_REGEX.replace(it, " ") }
            .let { IFSC_REGEX.replace(it, " ") }
            .let { GLUED_REF_REGEX.replace(it, " ") }
            .replace(Regex("""[ \t]+"""), " ")
            .trim()
    }

    fun getById(id: String?): InstitutionDefinition? =
        id?.trim()?.lowercase()?.let { BY_ID[it] }

    /**
     * Matches a bank name, id, or legacy sender token to a canonical [InstitutionDefinition].
     */
    fun findByNameOrToken(raw: String?): InstitutionDefinition? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim()
        return DEFINITIONS.firstOrNull { def ->
            def.id.equals(clean, ignoreCase = true) ||
                def.canonicalName.equals(clean, ignoreCase = true) ||
                def.senderTokens.any { it.equals(clean, ignoreCase = true) }
        }
    }

    /**
     * Normalizes a free-form bank name, alias, underscore ID, or sender token to its canonical
     * institution ID, if uniquely recognized by [DEFINITIONS].
     *
     * Handles case, leading/trailing spaces, underscores, hyphens, dots, and repeated whitespace.
     * Never performs unrestricted fuzzy matching and returns null for unknown or ambiguous inputs.
     */
    fun normalizeInstitutionId(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim()
        findByNameOrToken(clean)?.let { return it.id }

        val spaced = clean
            .replace(Regex("""[_\-.]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
        if (spaced.isBlank()) return null
        findByNameOrToken(spaced)?.let { return it.id }

        // Check whether exactly one canonical institution definition matches the normalized phrase.
        // Strictly reject 0 or >1 matches so distinct banks can never be fuzzily merged.
        val matchingDefs = DEFINITIONS.filter { def ->
            def.bodyPatterns.any { pattern ->
                val m = pattern.find(spaced)
                m != null && m.range.first == 0 && m.range.last == spaced.length - 1
            }
        }
        return if (matchingDefs.size == 1) matchingDefs.single().id else null
    }

    /**
     * Normalizes a free-form bank name to its canonical institution ID, if known.
     */
    fun normalizeToId(raw: String?): String? {
        normalizeInstitutionId(raw)?.let { return it }
        if (raw.isNullOrBlank()) return null
        val resolved = resolve(text = raw, sender = null)
        return resolved.institutionId
    }

    /**
     * Produces the canonical storage identifier for an institution across banks, cards, wallets,
     * and liquid cash (RCS-009).
     *
     * - CASH -> "cash"
     * - WALLET -> delegates to [WalletProviderRegistry.normalizeProviderId]
     * - BANK_ACCOUNT / CARD / UNKNOWN -> uses [normalizeInstitutionId]; for custom user-defined
     *   institutions with no canonical match, produces a deterministic lowercase underscore slug
     *   without fuzzy merging.
     */
    fun canonicalStorageId(
        raw: String?,
        instrumentType: InstrumentType = InstrumentType.BANK_ACCOUNT
    ): String? {
        if (instrumentType == InstrumentType.CASH) return "cash"
        if (raw.isNullOrBlank()) return null
        if (instrumentType == InstrumentType.WALLET) {
            return WalletProviderRegistry.normalizeProviderId(raw)
        }
        normalizeInstitutionId(raw)?.let { return it }
        return raw.trim()
            .lowercase()
            .replace(Regex("""[^a-z0-9]+"""), "_")
            .trim('_')
            .takeUnless { it.isBlank() }
    }

    /**
     * Resolves the canonical owner institution from an SMS/notification body and optional sender header.
     *
     * Resolution is strictly order-independent across [DEFINITIONS].
     */
    fun resolve(
        text: String?,
        sender: String? = null,
        direction: TransactionDirection? = null,
        definitions: List<InstitutionDefinition> = DEFINITIONS
    ): InstitutionResolution {
        val sanitized = stripNonInstitutionTokens(text)
        val isCredit = direction == TransactionDirection.CREDIT ||
            (direction == null && sanitized.isNotBlank() && CREDIT_SIGNAL.containsMatchIn(sanitized) &&
                !Regex("""(?i)\bdebited\b""").containsMatchIn(sanitized))

        val signatureIds = linkedSetOf<String>()
        val ownerClauseIds = linkedSetOf<String>()
        val neutralIds = linkedSetOf<String>()

        if (sanitized.isNotBlank()) {
            // Track any bank mentioned as OWNER earlier in the same sentence (for "your HDFC A/c ... and SBI A/c ...")
            val ownerSpansBySentence = mutableListOf<IntRange>()
            data class FoundMention(val id: String, val start: Int, val end: Int, val role: BodyRole)
            val allMentions = mutableListOf<FoundMention>()

            for (def in definitions) {
                for (pattern in def.bodyPatterns) {
                    for (match in pattern.findAll(sanitized)) {
                        val role = classifyBodyMention(sanitized, match.range.first, match.range.last + 1, isCredit)
                        allMentions.add(FoundMention(def.id, match.range.first, match.range.last + 1, role))
                        if (role == BodyRole.OWNER_CLAUSE) {
                            ownerSpansBySentence.add(match.range)
                        }
                    }
                }
            }

            // Second pass: promote "and <Bank> A/c" immediately following an owner account mention in the same clause
            for (m in allMentions) {
                val effectiveRole = if (m.role == BodyRole.NEUTRAL || m.role == BodyRole.COUNTERPARTY) {
                    val before = sanitized.substring(maxOf(0, m.start - 40), m.start)
                    val after = sanitized.substring(m.end, minOf(sanitized.length, m.end + 25))
                    val isConjoinedOwner = CONJUNCTION_OWNER_LIST.containsMatchIn(before) &&
                        OWNER_ACCOUNT_NOUN_AFTER.containsMatchIn(after) &&
                        ownerSpansBySentence.any { it.last < m.start && m.start - it.last <= 45 &&
                            !SENTENCE_SPLIT_BOUNDARY.containsMatchIn(sanitized.substring(it.last, m.start)) }
                    if (isConjoinedOwner) BodyRole.OWNER_CLAUSE else m.role
                } else {
                    m.role
                }

                when (effectiveRole) {
                    BodyRole.OWNER_SIGNATURE -> signatureIds.add(m.id)
                    BodyRole.OWNER_CLAUSE -> ownerClauseIds.add(m.id)
                    BodyRole.NEUTRAL -> neutralIds.add(m.id)
                    BodyRole.COUNTERPARTY -> Unit
                }
            }
        }

        val senderId = resolveSenderInstitution(sender, definitions)?.id

        // Order-independent resolution across distinct institution ID sets
        val strongBodyIds = signatureIds + ownerClauseIds

        if (strongBodyIds.size > 1) {
            return InstitutionResolution(
                institutionId = null,
                institutionName = null,
                evidenceSource = "CONFLICT_BODY",
                hasConflict = true
            )
        }

        val singleBodyId = strongBodyIds.firstOrNull()
        if (singleBodyId != null && senderId != null) {
            return if (singleBodyId == senderId) {
                val def = definitions.firstOrNull { it.id == singleBodyId } ?: BY_ID[singleBodyId]
                InstitutionResolution(
                    institutionId = singleBodyId,
                    institutionName = def?.canonicalName,
                    evidenceSource = "BODY_AND_SENDER",
                    hasConflict = false
                )
            } else {
                InstitutionResolution(
                    institutionId = null,
                    institutionName = null,
                    evidenceSource = "CONFLICT_BODY_SENDER",
                    hasConflict = true
                )
            }
        }

        if (singleBodyId != null) {
            val def = definitions.firstOrNull { it.id == singleBodyId } ?: BY_ID[singleBodyId]
            val src = if (signatureIds.isNotEmpty()) "BODY_SIGNATURE" else "BODY_OWNER_CLAUSE"
            return InstitutionResolution(
                institutionId = singleBodyId,
                institutionName = def?.canonicalName,
                evidenceSource = src,
                hasConflict = false
            )
        }

        if (senderId != null) {
            val def = definitions.firstOrNull { it.id == senderId } ?: BY_ID[senderId]
            return InstitutionResolution(
                institutionId = senderId,
                institutionName = def?.canonicalName,
                evidenceSource = "SENDER_HEADER",
                hasConflict = false
            )
        }

        if (neutralIds.size == 1) {
            val id = neutralIds.first()
            val def = definitions.firstOrNull { it.id == id } ?: BY_ID[id]
            return InstitutionResolution(
                institutionId = id,
                institutionName = def?.canonicalName,
                evidenceSource = "BODY_EXPLICIT",
                hasConflict = false
            )
        }

        if (neutralIds.size > 1) {
            return InstitutionResolution(
                institutionId = null,
                institutionName = null,
                evidenceSource = "CONFLICT_AMBIGUOUS",
                hasConflict = true
            )
        }

        return InstitutionResolution()
    }

    /**
     * Resolves an institution strictly from a TRAI SMS sender header.
     * Never infers a bank from Android package names (containing '.') or personal phone numbers.
     */
    fun resolveSenderInstitution(
        sender: String?,
        definitions: List<InstitutionDefinition> = DEFINITIONS
    ): InstitutionDefinition? {
        if (sender.isNullOrBlank()) return null
        val trimmed = sender.trim()
        // Never infer banks from Android package names (e.g. com.hdfc.bank, com.phonepe.app)
        if (trimmed.contains('.')) return null
        // Never infer banks from personal phone numbers
        if (TraiSenderRegistry.isPersonalMobileSender(trimmed)) return null

        val entityCode = TraiSenderRegistry.classify(trimmed).entityCode?.uppercase()
            ?: run {
                val after = trimmed.substringAfter("-").uppercase()
                after.substringBefore("-").trim()
            }

        if (entityCode.isBlank() || entityCode in NOISE_HYPHEN_TOKENS) return null

        // 1. Exact token match (unambiguous across registry)
        val exactMatches = definitions.filter { def ->
            def.senderTokens.any { it.equals(entityCode, ignoreCase = true) }
        }
        if (exactMatches.size == 1) return exactMatches.first()
        if (exactMatches.size > 1) return null

        // 2. Bounded prefix/contains match only if uniquely identifying a single institution
        val containsMatches = definitions.filter { def ->
            def.senderTokens.any { token ->
                token.length >= 4 && entityCode.contains(token, ignoreCase = true)
            }
        }
        if (containsMatches.size == 1) return containsMatches.first()

        return null
    }

    private fun classifyBodyMention(
        text: String,
        start: Int,
        end: Int,
        isCredit: Boolean
    ): BodyRole {
        val rawBefore = text.substring(maxOf(0, start - 80), start)
        val rawAfter = text.substring(end, minOf(text.length, end + 30))

        // 1. Trailing bank signature: e.g. "-IPPB", "-APGBank.", "— SBI"
        val hyphenMatch = HYPHEN_SIGNATURE_PREFIX.find(rawBefore)
        if (hyphenMatch != null) {
            val beforeHyphen = rawBefore.substring(0, hyphenMatch.range.first)
            val precededByWordBoundary = beforeHyphen.isEmpty() || beforeHyphen.last().isWhitespace() || beforeHyphen.last() in ".,;:)!"
            val token = text.substring(start, end).trim().lowercase()
            if (precededByWordBoundary && token !in NOISE_HYPHEN_TOKENS &&
                (TRAILING_PUNCT_ONLY.matches(rawAfter) || text.substring(end).trimStart().isEmpty() || rawAfter.startsWith("\n") || rawAfter.startsWith(" "))
            ) {
                return BodyRole.OWNER_SIGNATURE
            }
        }

        // Extract current clause prefix (back to nearest sentence/line delimiter)
        val lastBoundary = rawBefore.indexOfLast { it == '.' || it == '\n' || it == ';' || it == '!' || it == '?' }
        val clausePrefix = if (lastBoundary >= 0) rawBefore.substring(lastBoundary + 1) else rawBefore
        // Trim leading spaces/punctuation
        val trimmedPrefix = clausePrefix.trimStart()

        // Narrow to sub-clause after the nearest strong role pivot ("thru", "from", "to", "into", etc.)
        val pivotMatch = Regex("""(?i)\b(?:thru|from|into|to|towards?|beneficiary|payee|recipient|remitter|ifsc)\b""").findAll(trimmedPrefix).lastOrNull()
        val afterPivot = if (pivotMatch != null) trimmedPrefix.substring(pivotMatch.range.first) else trimmedPrefix

        // 2. Explicit owner-side cues (checked BEFORE broad counterparty "to/from")
        if (OWNER_THRU_PREFIX.containsMatchIn(afterPivot)) {
            return BodyRole.OWNER_CLAUSE
        }
        if (OWNER_STRONG_PREFIX.containsMatchIn(trimmedPrefix)) {
            return BodyRole.OWNER_CLAUSE
        }
        if (Regex("""(?i)\b(?:to|into|in)\s+your\s*$""").containsMatchIn(trimmedPrefix) ||
            Regex("""(?i)\bfrom\s+your\s*$""").containsMatchIn(trimmedPrefix)
        ) {
            return BodyRole.OWNER_CLAUSE
        }
        if (Regex("""(?i)^your\s*$""").containsMatchIn(afterPivot.trimStart()) ||
            Regex("""(?i)\byour\s+(?:[a-z]+\s+){0,2}$""").containsMatchIn(trimmedPrefix)
        ) {
            if (!COUNTERPARTY_PREFIX.containsMatchIn(afterPivot)) {
                return BodyRole.OWNER_CLAUSE
            }
        }

        // 3. Counterparty / beneficiary / remitter / IFSC / merchant cues
        if (COUNTERPARTY_PREFIX.containsMatchIn(afterPivot)) {
            return BodyRole.COUNTERPARTY
        }
        if (isCredit && CREDIT_FROM_PREFIX.containsMatchIn(afterPivot)) {
            return BodyRole.COUNTERPARTY
        }
        if (GENERIC_TO_PREFIX.containsMatchIn(afterPivot)) {
            // Allow "credited to <Owner Bank> A/c" only when it clearly says "your" (handled above) or bank alert header
            val isCreditedToWithoutYour = isCredit && Regex("""(?i)^to\s*$""").containsMatchIn(afterPivot) &&
                OWNER_ACCOUNT_NOUN_AFTER.containsMatchIn(rawAfter)
            if (!isCreditedToWithoutYour) {
                return BodyRole.COUNTERPARTY
            }
        }

        // 4. Remaining owner-side account/card clauses (e.g. "SBI A/c XX1234 credited", "HDFC alert:")
        if (OWNER_CLAUSE_RECENT.containsMatchIn(trimmedPrefix)) {
            return BodyRole.OWNER_CLAUSE
        }
        if (OWNER_ACCOUNT_NOUN_AFTER.containsMatchIn(rawAfter)) {
            return BodyRole.OWNER_CLAUSE
        }
        if (start == 0 || lastBoundary == rawBefore.length - 1 || trimmedPrefix.isEmpty()) {
            if (BANK_ALERT_HEADER_AFTER.containsMatchIn(rawAfter)) {
                return BodyRole.OWNER_CLAUSE
            }
        }

        // 5. Otherwise neutral (usable only when unique and no stronger owner/sender evidence exists)
        return BodyRole.NEUTRAL
    }
}
