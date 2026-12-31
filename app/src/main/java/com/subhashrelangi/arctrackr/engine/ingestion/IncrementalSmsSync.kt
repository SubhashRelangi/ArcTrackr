package com.subhashrelangi.arctrackr.engine.ingestion

import com.subhashrelangi.arctrackr.engine.pipeline.TraiSenderRegistry
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

/** Inbox metadata only. The activation time scopes progress to one continuous opt-in. */
internal data class SmsCheckpoint(
    val since: Long,
    val through: Long = since,
    val lastDate: Long = 0,
    val lastId: Long = -1,
    val recent: Map<Long, Long> = emptyMap()
)

internal fun MonitoringSettingsRepository.smsSyncStart(hasPermission: Boolean): Long? {
    if (!hasPermission || !isSmsTrackingEnabled() || !getSettings().globalEnabled ||
        !isInitialOnboardingCompleted() || isSetupInProgress() || isDemoMode()) return null
    return smsTrackingSince().takeIf { it > 0 }
}

internal enum class SyncOutcome { COMPLETE, STOPPED, RETRY }

/**
 * Reads in (date, id) order. A short overlap catches delayed provider inserts,
 * including older IDs with identical timestamps. A failed page is safe to replay
 * through the same SMS event IDs used by manual imports.
 */
internal class IncrementalSmsSync(
    private val reader: SmsReader,
    private val activeSince: () -> Long?,
    private val load: () -> SmsCheckpoint?,
    private val save: (SmsCheckpoint) -> Boolean,
    private val process: suspend (SmsRecord) -> Boolean
) {
    suspend fun run(now: Long): SyncOutcome {
        val since = activeSince() ?: return SyncOutcome.STOPPED
        if (now < since) return SyncOutcome.STOPPED
        val previous = load()?.takeIf { it.since == since } ?: SmsCheckpoint(since)
        var start = maxOf(since, minOf(previous.through, now) - OVERLAP_MS)
        val recent = previous.recent.toMutableMap()
        var lastDate = previous.lastDate
        var lastId = previous.lastId
        val context = currentCoroutineContext()

        while (true) {
            context.ensureActive()
            if (activeSince() != since) return SyncOutcome.STOPPED
            val page = ArrayList<SmsRecord>(PAGE_SIZE)
            val read = reader.readSms(start, now) { row ->
                if (!context.isActive || activeSince() != since) return@readSms false
                if (recent[row.id] != row.dateMillis) page.add(row)
                page.size < PAGE_SIZE
            }
            context.ensureActive()
            if (read is SmsReadResult.PermissionRequired) return SyncOutcome.STOPPED
            if (read is SmsReadResult.Failure) return SyncOutcome.RETRY

            for (row in page) {
                context.ensureActive()
                if (activeSince() != since) return SyncOutcome.STOPPED
                val sender = TraiSenderRegistry.classify(row.address)
                // EXT-004: Only skip confirmed TRAI promotional (-P) headers with a privacy-safe diagnostic code.
                // Numeric/mobile senders are NEVER silently dropped without evaluating financial evidence
                // (honoring TransactionSourceEvent.kt contract).
                if (sender.isPromotional) {
                    DiagnosticEventManager.logReasonCode(
                        DiagnosticCategory.NOTIFICATION_IGNORED,
                        DiagnosticReasonCode.PROMOTIONAL,
                        row.address
                    )
                } else if (!process(row)) {
                    return SyncOutcome.RETRY
                }
                recent[row.id] = row.dateMillis
                if (row.dateMillis > lastDate || (row.dateMillis == lastDate && row.id > lastId)) {
                    lastDate = row.dateMillis
                    lastId = row.id
                }
            }
            context.ensureActive()
            if (activeSince() != since) return SyncOutcome.STOPPED
            val complete = page.size < PAGE_SIZE
            val through = if (complete) now else page.last().dateMillis
            recent.entries.removeAll { it.value < through - OVERLAP_MS }
            val next = SmsCheckpoint(since, through, lastDate, lastId, recent.toMap())
            if (next != previous && !save(next)) return SyncOutcome.RETRY
            if (complete) return SyncOutcome.COMPLETE
            start = through
        }
    }

    private companion object {
        const val PAGE_SIZE = 100
        const val OVERLAP_MS = 5 * 60_000L
    }
}
