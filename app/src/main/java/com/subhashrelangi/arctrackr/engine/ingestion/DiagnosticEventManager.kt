package com.subhashrelangi.arctrackr.engine.ingestion

import com.subhashrelangi.arctrackr.security.SecureLogger
import com.subhashrelangi.arctrackr.security.SensitiveDataSanitizer
import java.util.Collections

/**
 * Structured diagnostic event categories for ArcTrackr ingestion pipeline.
 *
 * Requirements:
 * Must never contain sensitive financial payloads, raw notification texts, SMS bodies,
 * account numbers, transaction amounts, or OTPs.
 */
enum class DiagnosticCategory {
    LISTENER_CONNECTED,
    LISTENER_DISCONNECTED,
    NOTIFICATION_RECEIVED,
    NOTIFICATION_IGNORED,
    CONTENT_UNAVAILABLE,
    SOURCE_NOT_SUPPORTED,
    PARSE_FAILED,
    AMOUNT_UNAVAILABLE,
    DIRECTION_AMBIGUOUS,
    VALIDATION_REJECTED,
    DUPLICATE_SKIPPED,
    PERSISTENCE_FAILED,
    TRANSACTION_PERSISTED
}

/**
 * Privacy-safe structured rejection and review reason codes (Phase 1.8.1 / EXT-029, EXT-030).
 *
 * Codes are strictly categorical and never embed raw SMS text, notification content,
 * OTPs, account numbers, merchant names, amounts, references, or UPI IDs.
 */
enum class DiagnosticReasonCode {
    NON_FINANCIAL,
    INFORMATIONAL,
    OTP_ONLY,
    PROMOTIONAL,
    FUTURE_TRANSACTION,
    PAYMENT_REQUEST,
    FAILED_TRANSACTION,
    AMOUNT_MISSING,
    AMOUNT_AMBIGUOUS,
    INVALID_AMOUNT,
    DIRECTION_UNKNOWN,
    CONFLICTING_DIRECTION,
    ACCOUNT_UNKNOWN,
    ACCOUNT_EXCLUDED,
    ACCOUNT_SYNC_DEFERRED,
    INSUFFICIENT_EVIDENCE,
    EXTRACTION_FAILED,
    VALIDATION_FAILED,
    NEEDS_REVIEW
}

/**
 * Privacy-safe diagnostic event record.
 */
data class DiagnosticEvent(
    val category: DiagnosticCategory,
    val packageName: String? = null,
    val reason: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val reasonCode: DiagnosticReasonCode? = null
)

/**
 * In-memory thread-safe diagnostic event manager.
 * Holds recent events in an LRU/ring buffer for testing, UI status verification,
 * and logs structured diagnostic events safely through [SecureLogger].
 */
object DiagnosticEventManager {
    private const val TAG = "DiagnosticEventManager"
    private const val MAX_EVENTS = 200

    private val eventList: MutableList<DiagnosticEvent> =
        Collections.synchronizedList(mutableListOf<DiagnosticEvent>())

    private val listeners: MutableList<(DiagnosticEvent) -> Unit> =
        Collections.synchronizedList(mutableListOf())

    private val APP_PACKAGE_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+$""")
    private val TRAI_HEADER_REGEX = Regex("""^[A-Za-z]{2}-[A-Za-z0-9]{3,12}(?:-[A-Za-z])?$""")

    /**
     * Strictly sanitizes event source identifiers so phone numbers, raw SMS headers,
     * OTPs, account suffixes, amounts, or text snippets can NEVER enter diagnostic storage.
     */
    fun sanitizeSource(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        val digitCount = trimmed.count { it.isDigit() }
        return when {
            trimmed.startsWith("+") || (digitCount >= 6 && trimmed.all { it.isDigit() || it == '-' || it == ' ' || it == '(' || it == ')' }) -> "numeric_sender"
            APP_PACKAGE_REGEX.matches(trimmed) && digitCount < 6 -> trimmed.take(100)
            TRAI_HEADER_REGEX.matches(trimmed) -> "sms_header"
            else -> "unknown"
        }
    }

    /**
     * Records a privacy-safe diagnostic event.
     * Sanitizes reason and packageName to guarantee no PII/phone numbers/amounts are recorded.
     */
    fun logEvent(
        category: DiagnosticCategory,
        packageName: String? = null,
        reason: String? = null,
        reasonCode: DiagnosticReasonCode? = null
    ): DiagnosticEvent {
        val safePkg = sanitizeSource(packageName)
        // When a categorical reasonCode is provided, strictly store only the code name (zero free text).
        val safeReason = if (reasonCode != null) {
            reasonCode.name
        } else {
            reason?.let { SensitiveDataSanitizer.sanitize(it).take(200) }
        }
        val event = DiagnosticEvent(
            category = category,
            packageName = safePkg,
            reason = safeReason,
            timestamp = System.currentTimeMillis(),
            reasonCode = reasonCode
        )

        synchronized(eventList) {
            if (eventList.size >= MAX_EVENTS) {
                eventList.removeAt(0)
            }
            eventList.add(event)
        }

        SecureLogger.d(
            TAG,
            "Diagnostic: category=${event.category}, code=${event.reasonCode}, pkg=${event.packageName}, reason=${event.reason}"
        )

        synchronized(listeners) {
            for (listener in listeners) {
                try {
                    listener(event)
                } catch (e: Throwable) {
                    SecureLogger.e(TAG, "Listener exception in logEvent", e)
                }
            }
        }

        return event
    }

    /**
     * Records a strictly code-only privacy-safe rejection/review event (zero raw text).
     */
    fun logReasonCode(
        category: DiagnosticCategory,
        reasonCode: DiagnosticReasonCode,
        packageName: String? = null
    ): DiagnosticEvent = logEvent(
        category = category,
        packageName = packageName,
        reason = reasonCode.name,
        reasonCode = reasonCode
    )

    /**
     * Aggregate counts by [DiagnosticReasonCode] for privacy-safe observability.
     */
    fun getReasonCodeCounts(): Map<DiagnosticReasonCode, Int> = synchronized(eventList) {
        eventList.mapNotNull { it.reasonCode }.groupingBy { it }.eachCount()
    }

    /**
     * Retrieves all recorded diagnostic events.
     */
    fun getEvents(): List<DiagnosticEvent> {
        return synchronized(eventList) {
            eventList.toList()
        }
    }

    /**
     * Retrieves all recorded diagnostic events for a specific category.
     */
    fun getEventsForCategory(category: DiagnosticCategory): List<DiagnosticEvent> {
        return synchronized(eventList) {
            eventList.filter { it.category == category }
        }
    }

    /**
     * Adds an event listener.
     */
    fun addListener(listener: (DiagnosticEvent) -> Unit) {
        listeners.add(listener)
    }

    /**
     * Removes an event listener.
     */
    fun removeListener(listener: (DiagnosticEvent) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Clears all recorded events (useful for tests).
     */
    fun clearEvents() {
        synchronized(eventList) {
            eventList.clear()
        }
    }
}
