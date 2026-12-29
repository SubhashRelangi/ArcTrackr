package com.subhashrelangi.arctrackr.engine.pipeline

import com.subhashrelangi.arctrackr.utils.IgnoreRule

/** Read-only processing shared by SMS previews and direct persistence. */
internal sealed interface TransactionAnalysis {
    data class Ignored(val reason: String, val isNoise: Boolean = false) : TransactionAnalysis
    data class Candidates(val items: List<ValidatedTransactionCandidate>) : TransactionAnalysis

    companion object {
        fun analyze(
            captured: CapturedNotificationInfo,
            mode: Mode,
            ignoreRules: List<IgnoreRule> = emptyList()
        ): TransactionAnalysis {
            val normalized = NotificationNormalizer.normalize(captured)
                ?: return Ignored("Notification could not be normalized")
            val classification = FinancialClassifier.classify(normalized, ignoreRules)
            if (classification.financialRelevance == FinancialRelevance.NON_FINANCIAL) {
                return Ignored("Notification is not financially relevant", classification.isNoise)
            }
            if (classification.isNoise) {
                val reason = classification.noiseReasons.joinToString("; ").ifBlank { classification.noiseCategory.name }
                return Ignored("Notification classified as noise: $reason", isNoise = true)
            }

            // SMS previews assess individual extracted events. Direct ingestion also
            // rejects a non-transactional notification before splitting its content.
            if (mode == Mode.DIRECT) {
                val assessment = ActualTransactionEventGate.assessNotification(normalized, classification)
                if (assessment.actualEvent == ActualEventStatus.FALSE) {
                    val reason = assessment.diagnosticReasons.joinToString("; ").ifBlank { assessment.eventType.name }
                    return Ignored("No actual transaction event: $reason")
                }
            }

            val candidates = StructuredTransactionExtractor.extractAll(classification)
            if (candidates.isEmpty()) return Ignored("No structured transaction candidate could be extracted")
            return Candidates(candidates.map { TransactionValidator.validate(it, classification) })
        }
    }

    enum class Mode { SMS_PREVIEW, DIRECT }
}
