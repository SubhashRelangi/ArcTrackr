package com.subhashrelangi.arctrackr.engine.ingestion

import android.content.Context
import androidx.core.content.edit

/**
 * Privacy-safe, session-scoped scan transparency summary (Phase 1.8.7).
 *
 * Strictly stores aggregate integer counters and categorical [DiagnosticReasonCode] counts.
 * NEVER stores SMS text, OTPs, phone numbers, account suffixes, merchant names, amounts,
 * references, or UPI IDs. Independent of the bounded [DiagnosticEventManager] ring buffer.
 */
data class ScanTransparencySummary(
    val recordedAtMillis: Long,
    val startTimeMillis: Long,
    val endTimeMillis: Long,
    val messagesScanned: Int,
    val financialMessages: Int,
    val nonFinancialMessages: Int,
    val noiseMessages: Int,
    val candidatesExtracted: Int,
    val candidatesSelected: Int,
    val insertedCount: Int,
    val updatedCount: Int,
    val enrichedCount: Int,
    val duplicateCount: Int,
    val pendingReviewCount: Int,
    val rejectedCount: Int,
    val failedCount: Int,
    val unprocessedCount: Int,
    val exclusionReasonCounts: Map<DiagnosticReasonCode, Int> = emptyMap(),
    // Discovery observations can later enrich a row. Never add them to persistence outcomes.
    val correlatedCount: Int = 0,
    val previewDuplicateCount: Int = 0,
    val exactRepeatCount: Int = 0,
    val previewRejectedCount: Int = 0
) {
    val intentionallyExcludedMessages: Int get() = nonFinancialMessages + noiseMessages
    val totalAccountedCandidates: Int
        get() = insertedCount + updatedCount + enrichedCount + duplicateCount +
            pendingReviewCount + rejectedCount + failedCount + unprocessedCount
    val isReconciled: Boolean get() = candidatesSelected == totalAccountedCandidates
}

/**
 * Persistent local store for the latest [ScanTransparencySummary] so it survives
 * navigation, backgrounding, process death, and import recovery.
 */
object ScanSummaryStore {
    private const val PREFS_NAME = "arctrackr_scan_summary"

    @Volatile
    private var lastSummary: ScanTransparencySummary? = null

    fun save(context: Context?, summary: ScanTransparencySummary) {
        lastSummary = summary
        if (context == null) return
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val encodedReasons = summary.exclusionReasonCounts.entries
                .sortedBy { it.key.name }
                .joinToString(",") { "${it.key.name}:${it.value}" }
            prefs.edit {
                putLong("recorded_at", summary.recordedAtMillis)
                putLong("start_ms", summary.startTimeMillis)
                putLong("end_ms", summary.endTimeMillis)
                putInt("msgs_scanned", summary.messagesScanned)
                putInt("msgs_financial", summary.financialMessages)
                putInt("msgs_non_financial", summary.nonFinancialMessages)
                putInt("msgs_noise", summary.noiseMessages)
                putInt("cands_extracted", summary.candidatesExtracted)
                putInt("cands_selected", summary.candidatesSelected)
                putInt("inserted", summary.insertedCount)
                putInt("updated", summary.updatedCount)
                putInt("enriched", summary.enrichedCount)
                putInt("duplicates", summary.duplicateCount)
                putInt("preview_duplicates", summary.previewDuplicateCount)
                putInt("exact_repeats", summary.exactRepeatCount)
                putInt("preview_rejected", summary.previewRejectedCount)
                putInt("correlated", summary.correlatedCount)
                putInt("pending_review", summary.pendingReviewCount)
                putInt("rejected", summary.rejectedCount)
                putInt("failed", summary.failedCount)
                putInt("unprocessed", summary.unprocessedCount)
                putString("reason_counts", encodedReasons)
            }
        }
    }

    fun load(context: Context?): ScanTransparencySummary? {
        lastSummary?.let { return it }
        if (context == null) return null
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.contains("recorded_at")) return null
            val reasonRaw = prefs.getString("reason_counts", "").orEmpty()
            val reasons = buildMap<DiagnosticReasonCode, Int> {
                if (reasonRaw.isNotBlank()) {
                    for (part in reasonRaw.split(',')) {
                        val kv = part.split(':')
                        if (kv.size == 2) {
                            val code = runCatching { DiagnosticReasonCode.valueOf(kv[0]) }.getOrNull()
                            val count = kv[1].toIntOrNull()
                            if (code != null && count != null && count > 0) put(code, count)
                        }
                    }
                }
            }
            ScanTransparencySummary(
                recordedAtMillis = prefs.getLong("recorded_at", 0L),
                startTimeMillis = prefs.getLong("start_ms", 0L),
                endTimeMillis = prefs.getLong("end_ms", 0L),
                messagesScanned = prefs.getInt("msgs_scanned", 0),
                financialMessages = prefs.getInt("msgs_financial", 0),
                nonFinancialMessages = prefs.getInt("msgs_non_financial", 0),
                noiseMessages = prefs.getInt("msgs_noise", 0),
                candidatesExtracted = prefs.getInt("cands_extracted", 0),
                candidatesSelected = prefs.getInt("cands_selected", 0),
                insertedCount = prefs.getInt("inserted", 0),
                updatedCount = prefs.getInt("updated", 0),
                enrichedCount = prefs.getInt("enriched", 0),
                duplicateCount = prefs.getInt("duplicates", 0),
                previewDuplicateCount = prefs.getInt("preview_duplicates", 0),
                exactRepeatCount = prefs.getInt("exact_repeats", 0),
                previewRejectedCount = prefs.getInt("preview_rejected", 0),
                correlatedCount = prefs.getInt("correlated", 0),
                pendingReviewCount = prefs.getInt("pending_review", 0),
                rejectedCount = prefs.getInt("rejected", 0),
                failedCount = prefs.getInt("failed", 0),
                unprocessedCount = prefs.getInt("unprocessed", 0),
                exclusionReasonCounts = reasons
            ).also { lastSummary = it }
        }.getOrNull()
    }

    fun getCached(): ScanTransparencySummary? = lastSummary

    fun clear(context: Context? = null) {
        lastSummary = null
        if (context == null) return
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit { clear() }
        }
    }
}

/**
 * Maps an ignored/rejected pipeline reason string strictly to a categorical [DiagnosticReasonCode]
 * (never retaining raw SMS text or identifiers).
 */
fun classifyDiagnosticReason(reason: String?, isNoise: Boolean): DiagnosticReasonCode {
    val r = reason.orEmpty().lowercase()
    return when {
        r.contains("otp") || r.contains("verification") -> DiagnosticReasonCode.OTP_ONLY
        r.contains("promo") || r.contains("offer") || r.contains("marketing") || r.contains("loan") -> DiagnosticReasonCode.PROMOTIONAL
        r.contains("future") || r.contains("scheduled") || r.contains("mandate") -> DiagnosticReasonCode.FUTURE_TRANSACTION
        r.contains("request") || r.contains("collect") -> DiagnosticReasonCode.PAYMENT_REQUEST
        r.contains("failed") || r.contains("declined") || r.contains("cancelled") -> DiagnosticReasonCode.FAILED_TRANSACTION
        r.contains("direction") || r.contains("conflicting") -> DiagnosticReasonCode.DIRECTION_UNKNOWN
        r.contains("amount") || r.contains("non-positive") || r.contains("absent") -> DiagnosticReasonCode.AMOUNT_MISSING
        r.contains("informational") || r.contains("balance") || r.contains("limit") || r.contains("statement") || r.contains("reminder") -> DiagnosticReasonCode.INFORMATIONAL
        r.contains("unanchored") || r.contains("carrier") || r.contains("service") -> DiagnosticReasonCode.INSUFFICIENT_EVIDENCE
        isNoise -> DiagnosticReasonCode.INFORMATIONAL
        else -> DiagnosticReasonCode.NON_FINANCIAL
    }
}
