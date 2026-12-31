package com.subhashrelangi.arctrackr.engine.ingestion

import com.subhashrelangi.arctrackr.data.toPaiseOrNull
import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDeduplicator
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionRecord
import java.math.BigDecimal

/** Narrow historical preview comparisons without changing the shared matching rules. */
internal class SmsPreviewIndex {
    private val byKey = mutableMapOf<String, TransactionRecord>()
    private val byReference = mutableMapOf<String, MutableList<TransactionRecord>>()
    private val byTime = mutableMapOf<Long, MutableList<TransactionRecord>>()
    private val byArrival = mutableMapOf<Long, MutableList<TransactionRecord>>()

    fun add(record: TransactionRecord) {
        byKey[record.id] = record
        for (reference in TransactionDeduplicator.extractReferenceSet(record)) {
            byReference.getOrPut(reference) { mutableListOf() }.add(record)
        }
        byTime.getOrPut(bucket(record.transactionTimestamp)) { mutableListOf() }.add(record)
        // Only date-only records need an arrival-time index (avoids scanning unrelated timed rows).
        if (record.timestampPrecision == TimestampPrecision.EXPLICIT_DATE_ONLY &&
            record.timestamp > 0L && record.timestamp != record.transactionTimestamp) {
            byArrival.getOrPut(bucket(record.timestamp)) { mutableListOf() }.add(record)
        }
    }

    fun candidates(candidate: StructuredTransactionCandidate): Collection<TransactionRecord> {
        val matches = linkedMapOf<String, TransactionRecord>()
        byKey[candidate.sourceNotificationKey]?.let { matches[it.id] = it }
        // References can conflict even outside the fingerprint window.
        for (reference in TransactionDeduplicator.extractReferenceSet(candidate)) {
            for (record in byReference[reference].orEmpty()) matches[record.id] = record
        }
        val candAmt = candidate.amount
        val center = bucket(candidate.transactionTimestamp)
        for (slot in center - 1..center + 1) {
            for (record in byTime[slot].orEmpty()) {
                if (amountsEqual(record.amount, candAmt) && record.direction == candidate.direction) {
                    matches[record.id] = record
                }
            }
        }
        if (candidate.postTime > 0L) {
            val arrivalCenter = bucket(candidate.postTime)
            for (slot in arrivalCenter - 1..arrivalCenter + 1) {
                for (record in byArrival[slot].orEmpty()) {
                    if (amountsEqual(record.amount, candAmt) && record.direction == candidate.direction) {
                        matches[record.id] = record
                    }
                }
            }
        }
        return matches.values
    }

    private fun amountsEqual(a: Double?, b: Double?): Boolean {
        if (a == null || b == null) return false
        val pa = a.toPaiseOrNull()
        val pb = b.toPaiseOrNull()
        if (pa != null && pb != null) return pa == pb
        if (!a.isFinite() || !b.isFinite()) return false
        return BigDecimal.valueOf(a).compareTo(BigDecimal.valueOf(b)) == 0
    }

    private fun bucket(time: Long) = time / TransactionDeduplicator.FINGERPRINT_CORRELATION_WINDOW_MS
}
