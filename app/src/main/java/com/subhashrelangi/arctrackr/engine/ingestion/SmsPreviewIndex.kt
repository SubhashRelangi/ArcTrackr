package com.subhashrelangi.arctrackr.engine.ingestion

import com.subhashrelangi.arctrackr.engine.pipeline.StructuredTransactionCandidate
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionDeduplicator
import com.subhashrelangi.arctrackr.engine.pipeline.TransactionRecord

/** Narrow historical preview comparisons without changing the shared matching rules. */
internal class SmsPreviewIndex {
    private val byKey = mutableMapOf<String, TransactionRecord>()
    private val byReference = mutableMapOf<String, MutableList<TransactionRecord>>()
    private val byTime = mutableMapOf<Long, MutableList<TransactionRecord>>()

    fun add(record: TransactionRecord) {
        byKey[record.id] = record
        for (reference in TransactionDeduplicator.extractReferenceSet(record)) {
            byReference.getOrPut(reference) { mutableListOf() }.add(record)
        }
        byTime.getOrPut(bucket(record.transactionTimestamp)) { mutableListOf() }.add(record)
    }

    fun candidates(candidate: StructuredTransactionCandidate): Collection<TransactionRecord> {
        val matches = linkedMapOf<String, TransactionRecord>()
        byKey[candidate.sourceNotificationKey]?.let { matches[it.id] = it }
        // References can conflict even outside the fingerprint window.
        for (reference in TransactionDeduplicator.extractReferenceSet(candidate)) {
            for (record in byReference[reference].orEmpty()) matches[record.id] = record
        }
        val center = bucket(candidate.transactionTimestamp)
        for (slot in center - 1..center + 1) {
            for (record in byTime[slot].orEmpty()) {
                if (record.amount == candidate.amount && record.direction == candidate.direction) {
                    matches[record.id] = record
                }
            }
        }
        return matches.values
    }

    private fun bucket(time: Long) = time / TransactionDeduplicator.FINGERPRINT_CORRELATION_WINDOW_MS
}
