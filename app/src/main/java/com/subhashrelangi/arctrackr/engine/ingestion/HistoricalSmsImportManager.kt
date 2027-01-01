package com.subhashrelangi.arctrackr.engine.ingestion
import com.subhashrelangi.arctrackr.engine.persistence.*
import com.subhashrelangi.arctrackr.engine.pipeline.*

import java.math.BigDecimal
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.isInternalMovement
import com.subhashrelangi.arctrackr.data.totalAmount
import com.subhashrelangi.arctrackr.data.isPaymentReturn
import android.content.Context
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.ExpenseDao
import com.subhashrelangi.arctrackr.engine.account.*
import com.subhashrelangi.arctrackr.security.SecureLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Progress snapshot emitted during the non-destructive SMS scan phase (Milestone 3B / 4).
 */
data class SmsScanProgress(
    val recordsProcessed: Int,
    val totalEstimated: Int? = null,
    val financialDetected: Int = 0,
    val noiseDetected: Int = 0,
    val duplicatesDetected: Int = 0,
    val isCancelled: Boolean = false
)

/**
 * Progress snapshot emitted during the persistence reconciliation import phase (Milestone 3B / 4).
 */
data class SmsImportProgress(
    val itemsProcessed: Int,
    val totalToImport: Int,
    val insertedCount: Int = 0,
    val updatedCount: Int = 0,
    val duplicatesSkipped: Int = 0,
    val reviewPendingCount: Int = 0,
    val isCancelled: Boolean = false
)

/**
 * Result of the non-destructive SCAN phase (Milestone 3B / 4).
 */
sealed class SmsScanResult {
    data class Success(
        val startTimeMillis: Long,
        val endTimeMillis: Long,
        val messagesScanned: Int,
        val financialMessages: Int,
        val nonFinancialMessages: Int,
        val noiseMessages: Int,
        val transactionCandidatesCount: Int,
        val newTransactionsCount: Int,
        val duplicatesCount: Int,
        val correlationsCount: Int,
        val pendingReviewCount: Int,
        val rejectedCount: Int,
        val totalDebitAmount: Double,
        val totalCreditAmount: Double,
        val scannedItems: List<ScannedTransactionItem>,
        val accountGroups: List<FinancialAccountGroup> = emptyList(),
        val exclusionReasonCounts: Map<DiagnosticReasonCode, Int> = emptyMap(),
        val exactRepeatCount: Int = 0
    ) : SmsScanResult()

    data object Cancelled : SmsScanResult()
    data object PermissionRequired : SmsScanResult()
    data class Failure(val error: Throwable, val message: String) : SmsScanResult()
}

/**
 * Result of the persistence reconciliation IMPORT phase (Milestone 3B / 4).
 */
sealed class SmsImportResult {
    data class Success(
        val totalProcessed: Int,
        val insertedCount: Int,
        val updatedCount: Int,
        val enrichedCount: Int,
        val duplicatesSkippedCount: Int,
        val reviewPendingCount: Int,
        val rejectedCount: Int,
        val errorCount: Int,
        val totalAmountImported: Double,
        val totalIncomeImported: Double,
        val persistenceResults: List<ExpensePersistenceResult>,
        val selectedGroupIds: Set<String>? = null
    ) : SmsImportResult()

    data object Cancelled : SmsImportResult()
    data class Failure(val error: Throwable, val message: String) : SmsImportResult()
}

/**
 * Observable lifecycle state of the Historical SMS Import Orchestrator.
 */
sealed class HistoricalSmsImportState {
    data object Idle : HistoricalSmsImportState()
    data class Scanning(val progress: SmsScanProgress) : HistoricalSmsImportState()
    data class ScanComplete(val result: SmsScanResult.Success) : HistoricalSmsImportState()
    data object ScanCancelled : HistoricalSmsImportState()
    data object PermissionRequired : HistoricalSmsImportState()
    data class Importing(val progress: SmsImportProgress) : HistoricalSmsImportState()
    data class ImportComplete(val result: SmsImportResult.Success) : HistoricalSmsImportState()
    data object ImportCancelled : HistoricalSmsImportState()
    data class Error(val message: String, val throwable: Throwable? = null) : HistoricalSmsImportState()
}

/**
 * Milestone 3B / Milestone 4: Historical SMS Import Orchestrator.
 *
 * Coordinates:
 *   SmsReader
 *       ↓
 *   SmsRecord
 *       ↓
 *   TransactionSourceEvent
 *       ↓
 *   Shared Transaction Engine (Normalization -> Classification -> Noise -> Extractor -> Validator -> Deduplicator)
 *       ↓
 *   SmsScanResult (Pure analysis, ZERO Room writes)
 *       ↓
 *   Persistence Reconciliation (TransactionPersistenceManager -> ExpenseDao -> Room)
 *
 * CRITICAL ARCHITECTURAL GUARANTEES:
 * 1. STRICT SEPARATION: scan() is 100% non-destructive. It does not insert, update, or delete Room records.
 * 2. SINGLE SOURCE OF TRUTH: Uses the existing shared transaction intelligence without duplicating parsers.
 * 3. NO SENDER WHITELISTING: Unknown/mobile senders flow through classification rather than being rejected.
 * 4. MULTI-TRANSACTION SUPPORT: One SMS containing multiple candidates is fully extracted and analyzed.
 * 5. PERSISTENCE RECONCILIATION: importTransactions() determines NEW, DUPLICATE, CORRELATED, UPDATE_EXISTING,
 *    and NEEDS_REVIEW idempotently via TransactionPersistenceManager.
 * 6. STREAMING & CANCELLATION: Supports callback early stopping and resource safety without leaking cursors.
 */
class HistoricalSmsImportManager(
    private val smsReader: SmsReader,
    private val dao: ExpenseDao,
    private val persistenceManager: TransactionPersistenceManager = TransactionPersistenceManager,
    private val synchronizer: HistoricalSmsAccountRegistrySynchronizer? = null
) {

    private val _state = MutableStateFlow<HistoricalSmsImportState>(HistoricalSmsImportState.Idle)
    val state: StateFlow<HistoricalSmsImportState> = _state.asStateFlow()

    private val executionMutex = Mutex()

    /**
     * Executes a non-destructive SCAN of historical SMS within [startTimeMillis..endTimeMillis].
     *
     * Analyzes all messages through the Shared Transaction Engine, evaluates deduplication/correlation
     * against existing database records, and returns structured statistics and candidates.
     * ZERO database mutations take place during this call.
     *
     * @param startTimeMillis Start boundary timestamp (inclusive).
     * @param endTimeMillis End boundary timestamp (inclusive).
     * @param progressCallback Optional callback returning false to cancel the scan.
     */
    suspend fun scan(
        startTimeMillis: Long,
        endTimeMillis: Long,
        progressCallback: ((SmsScanProgress) -> Boolean)? = null
    ): SmsScanResult = scanWithIgnoreRules(startTimeMillis, endTimeMillis, emptyList(), progressCallback)

    suspend fun scanWithIgnoreRules(
        startTimeMillis: Long,
        endTimeMillis: Long,
        ignoreRules: List<com.subhashrelangi.arctrackr.utils.IgnoreRule> = emptyList(),
        progressCallback: ((SmsScanProgress) -> Boolean)? = null
    ): SmsScanResult = executionMutex.withLock {
        SecureLogger.i(TAG, "Starting non-destructive SMS scan for range [$startTimeMillis..$endTimeMillis]")

        var isCancelled = false
        var messagesScanned = 0
        var financialMessages = 0
        var nonFinancialMessages = 0
        var noiseMessages = 0
        var transactionCandidatesCount = 0
        var newTransactionsCount = 0
        var duplicatesCount = 0
        var correlationsCount = 0
        var exactRepeatCount = 0
        // References to the existing preview items only. No message data enters the summary.
        val previewSources = mutableMapOf<String, TransactionSourceEvent>()
        var pendingReviewCount = 0
        var rejectedCount = 0
        var totalDebitAmount = BigDecimal.ZERO
        var totalCreditAmount = BigDecimal.ZERO

        val scannedItems = mutableListOf<ScannedTransactionItem>()
        val claimedRecordIds = mutableSetOf<String>()
        val inScanSeenRecords = SmsPreviewIndex()
        val exclusionReasonCounts = mutableMapOf<DiagnosticReasonCode, Int>()
        fun recordReason(code: DiagnosticReasonCode) {
            exclusionReasonCounts[code] = (exclusionReasonCounts[code] ?: 0) + 1
        }
        val tombstonedKeys = dao.getAllTombstonedSmsSourceKeys().toSet()
        val totalEstimatedMessages = smsReader.getMessageCount(startTimeMillis, endTimeMillis)
        dispatchScanProgress(0, totalEstimatedMessages, 0, 0, 0, progressCallback)

        val readResult = smsReader.readSms(startTimeMillis, endTimeMillis) { smsRecord ->
            messagesScanned++

            // 1. Convert to normalized TransactionSourceEvent
            val event = smsRecord.toSourceEvent()
            val captured = event.toCapturedNotificationInfo()

            val candidates = when (val analysis = TransactionAnalysis.analyze(captured, TransactionAnalysis.Mode.SMS_PREVIEW, ignoreRules)) {
                is TransactionAnalysis.Candidates -> analysis.items
                is TransactionAnalysis.Ignored -> {
                    if (analysis.isNoise) noiseMessages++ else nonFinancialMessages++
                    recordReason(classifyDiagnosticReason(analysis.reason, analysis.isNoise))
                    val cont = dispatchScanProgress(messagesScanned, totalEstimatedMessages, financialMessages, noiseMessages, duplicatesCount, progressCallback)
                    if (!cont) isCancelled = true
                    return@readSms cont
                }
            }

            financialMessages++
            for (validated in candidates) {
                val candidate = validated.candidate
                val amount = candidate.amount

                if (validated.isRejected || amount == null || amount <= 0.0 || amount.isNaN() || amount.isInfinite()) {
                    rejectedCount++
                    val rejReason = validated.rejectionReasons.firstOrNull()
                        ?: if (amount == null || amount <= 0.0) "amount_missing" else "validation_failed"
                    recordReason(classifyDiagnosticReason(rejReason, isNoise = false))
                    continue
                }

                transactionCandidatesCount++

                // Milestone P2 Step 4 / Phase 1.8 EXT-017: Check exact candidate key tombstone so deleting
                // one sibling in a multi-transaction SMS (sms_X#0) does NOT suppress surviving siblings (sms_X#1).
                val candKey = candidate.sourceNotificationKey
                val isTombstoned = candKey.isNotBlank() && tombstonedKeys.contains(candKey)

                if (isTombstoned) {
                    duplicatesCount++
                    val accountIdentity = AccountIdentityExtractor.extractIdentity(
                        candidate = validated,
                        rawBody = smsRecord.body,
                        sender = smsRecord.address
                    )
                    scannedItems.add(
                        ScannedTransactionItem(
                            candidate = validated,
                            sourceEvent = event,
                            plannedDecision = DedupDecision.DUPLICATE,
                            matchStrategy = MatchStrategy.SOURCE_EVENT_ID,
                            matchedRecordId = candKey,
                            reason = "Transaction source was previously deleted by user",
                            accountIdentity = accountIdentity
                        )
                    )
                    continue
                }

                // Non-destructive targeted candidate lookup from database
                val existingRecordsFromDb = kotlinx.coroutines.runBlocking {
                    val targeted = persistenceManager.findTargetedCandidates(validated, dao)
                    persistenceManager.recordsForMatching(targeted, dao)
                }

                // Combine DB records with prior in-scan candidates to prevent intra-scan duplicates
                val candidatePool = existingRecordsFromDb + inScanSeenRecords.candidates(candidate)

                val dedupResult = TransactionDeduplicator.evaluate(validated, candidatePool, claimedRecordIds)
                if (dedupResult.matchedRecordId != null) {
                    claimedRecordIds.add(dedupResult.matchedRecordId)
                }

                if (dedupResult.isNew) {
                    newTransactionsCount++
                    inScanSeenRecords.add(TransactionRecord.fromValidated(validated, TransactionSourceType.SMS_HISTORY))
                    previewSources[candKey] = event
                } else if (dedupResult.isDuplicate) {
                    duplicatesCount++
                } else if (dedupResult.isCorrelated) {
                    // Keep CORRELATED for persistence so the additional source evidence is saved.
                    val prior = previewSources[dedupResult.matchedRecordId]
                    if (prior != null && prior.sourceId != event.sourceId &&
                        prior.sender == event.sender && prior.rawText == event.rawText) {
                        exactRepeatCount++
                        duplicatesCount++
                    } else {
                        correlationsCount++
                    }
                } else if (dedupResult.needsReview) {
                    pendingReviewCount++
                } else if (dedupResult.isUpdate) {
                    // Update to existing transaction
                    correlationsCount++
                }

                // New volume includes new rows awaiting validation review. Existing matches
                // can enrich the ledger without adding a second amount.
                if (dedupResult.isNew && candidate.returnType == null) {
                    when (candidate.direction) {
                        TransactionDirection.CREDIT -> totalCreditAmount += BigDecimal.valueOf(amount)
                        TransactionDirection.DEBIT -> totalDebitAmount += BigDecimal.valueOf(amount)
                        TransactionDirection.UNKNOWN -> Unit
                    }
                }

                // Step 3: Account Identity Extraction (strictly after validation and deduplication)
                val accountIdentity = AccountIdentityExtractor.extractIdentity(
                    candidate = validated,
                    rawBody = smsRecord.body,
                    sender = smsRecord.address
                )

                scannedItems.add(
                    ScannedTransactionItem(
                        candidate = validated,
                        sourceEvent = event,
                        plannedDecision = dedupResult.decision,
                        matchStrategy = dedupResult.strategy,
                        matchedRecordId = dedupResult.matchedRecordId,
                        reason = dedupResult.reason,
                        accountIdentity = accountIdentity
                    )
                )
            }

            val cont = dispatchScanProgress(messagesScanned, totalEstimatedMessages, financialMessages, noiseMessages, duplicatesCount, progressCallback)
            if (!cont) isCancelled = true
            cont
        }

        // Handle reader outcomes
        when (readResult) {
            is SmsReadResult.PermissionRequired -> {
                SecureLogger.w(TAG, "Scan failed: READ_SMS permission required")
                _state.value = HistoricalSmsImportState.PermissionRequired
                SmsScanResult.PermissionRequired
            }

            is SmsReadResult.Failure -> {
                SecureLogger.e(TAG, "Scan failed: ${readResult.message}", readResult.error)
                _state.value = HistoricalSmsImportState.Error(readResult.message, readResult.error)
                SmsScanResult.Failure(readResult.error, readResult.message)
            }

            is SmsReadResult.Success -> {
                if (isCancelled) {
                    SecureLogger.i(TAG, "Scan cancelled by caller after $messagesScanned messages")
                    _state.value = HistoricalSmsImportState.ScanCancelled
                    SmsScanResult.Cancelled
                } else {
                    // Step 4: Stable In-Memory Account Grouping (strictly ZERO Room writes)
                    val accountGroups = FinancialAccountGrouper.groupTransactions(scannedItems)

                    val result = SmsScanResult.Success(
                        startTimeMillis = startTimeMillis,
                        endTimeMillis = endTimeMillis,
                        messagesScanned = messagesScanned,
                        financialMessages = financialMessages,
                        nonFinancialMessages = nonFinancialMessages,
                        noiseMessages = noiseMessages,
                        transactionCandidatesCount = transactionCandidatesCount,
                        newTransactionsCount = newTransactionsCount,
                        duplicatesCount = duplicatesCount,
                        correlationsCount = correlationsCount,
                        exactRepeatCount = exactRepeatCount,
                        pendingReviewCount = pendingReviewCount,
                        rejectedCount = rejectedCount,
                        totalDebitAmount = totalDebitAmount.toDouble(),
                        totalCreditAmount = totalCreditAmount.toDouble(),
                        scannedItems = scannedItems,
                        accountGroups = accountGroups,
                        exclusionReasonCounts = exclusionReasonCounts.toMap()
                    )
                    ScanSummaryStore.save(
                        context = null,
                        summary = ScanTransparencySummary(
                            recordedAtMillis = System.currentTimeMillis(),
                            startTimeMillis = startTimeMillis,
                            endTimeMillis = endTimeMillis,
                            messagesScanned = messagesScanned,
                            financialMessages = financialMessages,
                            nonFinancialMessages = nonFinancialMessages,
                            noiseMessages = noiseMessages,
                            candidatesExtracted = transactionCandidatesCount,
                            candidatesSelected = scannedItems.size,
                            insertedCount = 0,
                            updatedCount = 0,
                            enrichedCount = 0,
                            duplicateCount = 0,
                            previewDuplicateCount = duplicatesCount,
                            exactRepeatCount = exactRepeatCount,
                            previewRejectedCount = rejectedCount,
                            correlatedCount = correlationsCount,
                            pendingReviewCount = pendingReviewCount,
                            rejectedCount = 0,
                            failedCount = 0,
                            unprocessedCount = scannedItems.size - pendingReviewCount,
                            exclusionReasonCounts = exclusionReasonCounts.toMap()
                        )
                    )
                    SecureLogger.i(TAG, "Scan completed successfully: $messagesScanned scanned, $financialMessages financial, $transactionCandidatesCount candidates")
                    _state.value = HistoricalSmsImportState.ScanComplete(result)
                    result
                }
            }
        }
    }

    /**
     * Executes persistence reconciliation for the candidates produced during [scan].
     *
     * Processes candidates idempotently through [TransactionPersistenceManager] and persists
     * to Room via [ExpenseDao].
     *
     * @param scanResult The successful scan result containing analyzed candidates.
     * @param selectedGroupIds Optional set of stable group IDs to import. If null, imports all candidates.
     * @param progressCallback Optional callback returning false to cancel the import.
     */
    suspend fun importTransactions(
        scanResult: SmsScanResult.Success,
        selectedGroupIds: Set<String>? = null,
        progressCallback: ((SmsImportProgress) -> Boolean)? = null
    ): SmsImportResult = importTransactions(scanResult, selectedGroupIds, null, progressCallback)

    suspend fun importTransactions(
        scanResult: SmsScanResult.Success,
        selectedGroupIds: Set<String>?,
        selectedItemIds: Set<String>?,
        progressCallback: ((SmsImportProgress) -> Boolean)? = null
    ): SmsImportResult = executionMutex.withLock {
        // Step 6: Filter items to only include those belonging to selected group IDs and selected item IDs
        val items = scanResult.scannedItems.filter { item ->
            val groupMatch = if (selectedGroupIds != null) {
                val groupId = AccountIdentityExtractor.generateGroupId(item.accountIdentity)
                selectedGroupIds.contains(groupId)
            } else true
            val itemMatch = if (selectedItemIds != null) {
                selectedItemIds.contains(item.sourceEvent.sourceId)
            } else true
            groupMatch && itemMatch
        }

        SecureLogger.i(TAG, "Starting persistence reconciliation for ${items.size} candidates (selectedGroupIds: ${selectedGroupIds?.size ?: "ALL"})")

        var insertedCount = 0
        var updatedCount = 0
        var enrichedCount = 0
        var duplicatesSkippedCount = 0
        var reviewPendingCount = 0
        var rejectedCount = 0
        var errorCount = 0
        val imported = mutableMapOf<Int, Expense>()

        val persistenceResults = mutableListOf<ExpensePersistenceResult>()
        val claimedRecordIds = mutableSetOf<String>()
        var isCancelled = false
        // Milestone 3/5: Synchronize selected account identities into KnownFinancialAccount registry
        if (synchronizer != null && items.isNotEmpty()) {
            val selectedIdentities = items.map { it.accountIdentity }.distinct()
            synchronizer.synchronizeAll(selectedIdentities)
        }

        // The inbox is normally newest first. Commit purchases before returns in the same selection.
        val ordered = items.sortedBy { it.candidate.candidate.returnType != null }
        for ((index, item) in ordered.withIndex()) {
            if (progressCallback != null) {
                val progress = SmsImportProgress(
                    itemsProcessed = index,
                    totalToImport = items.size,
                    insertedCount = insertedCount,
                    updatedCount = updatedCount,
                    duplicatesSkipped = duplicatesSkippedCount,
                    reviewPendingCount = reviewPendingCount,
                    isCancelled = false
                )
                _state.value = HistoricalSmsImportState.Importing(progress)
                if (!progressCallback(progress)) {
                    isCancelled = true
                    break
                }
            }

            // Ensure bank / account metadata is attached to candidate before persistence
            val identityEvidence = item.accountIdentity.evidenceSource ?: ""
            val isUnsafeSuffix = identityEvidence.contains("COUNTERPARTY_ONLY") ||
                identityEvidence.contains("SUFFIX_AMBIGUOUS") ||
                identityEvidence.contains("CONFLICT")
            val isUnconfirmedWallet = item.accountIdentity.instrumentType == InstrumentType.WALLET &&
                (item.accountIdentity.confidence != IdentityConfidence.HIGH || identityEvidence.contains("body_tx_inferred"))

            val candidateToProcess = if (item.accountIdentity.isPartiallyIdentified && !isUnconfirmedWallet) {
                val rawSuffix = item.accountIdentity.accountSuffix ?: item.accountIdentity.cardSuffix
                val safeSuffix = rawSuffix?.let { AccountIdentityExtractor.safeSuffix(it) }
                val instrumentType = when {
                    item.accountIdentity.instrumentType != InstrumentType.UNKNOWN -> item.accountIdentity.instrumentType
                    !item.accountIdentity.cardSuffix.isNullOrBlank() -> InstrumentType.CARD
                    else -> InstrumentType.BANK_ACCOUNT
                }
                val accountId = when (instrumentType) {
                    InstrumentType.WALLET -> item.accountIdentity.institutionId?.let { "${it}_wallet" } ?: "unknown_wallet"
                    InstrumentType.CASH -> "cash_liquid"
                    else -> if (safeSuffix != null && !isUnsafeSuffix) {
                        com.subhashrelangi.arctrackr.data.KnownFinancialAccount.generateId(
                            item.accountIdentity.institutionId,
                            instrumentType,
                            safeSuffix
                        )
                    } else null
                }

                val enrichment = if (accountId != null) {
                    AccountEnrichment(
                        accountId = accountId,
                        institutionId = item.accountIdentity.institutionId,
                        institutionName = item.accountIdentity.institutionName,
                        instrumentType = instrumentType
                    )
                } else null

                val resolvedAccountSuffix = if (isUnsafeSuffix) null
                    else item.accountIdentity.accountSuffix ?: item.candidate.candidate.accountSuffix

                val updatedCand = item.candidate.candidate.copy(
                    bank = item.accountIdentity.institutionName ?: item.candidate.candidate.bank,
                    accountSuffix = resolvedAccountSuffix,
                    cardSuffix = item.accountIdentity.cardSuffix ?: item.candidate.candidate.cardSuffix,
                    accountEnrichment = enrichment
                )
                item.candidate.copy(candidate = updatedCand)
            } else if (isUnsafeSuffix) {
                item.candidate.copy(candidate = item.candidate.candidate.copy(accountSuffix = null, accountEnrichment = null))
            } else {
                item.candidate
            }

            val result = persistenceManager.processValidatedCandidate(
                validated = candidateToProcess,
                dao = dao,
                claimedRecordIds = claimedRecordIds
            )
            persistenceResults.add(result)
            val inserted = when (result) {
                is ExpensePersistenceResult.Inserted -> result.expense
                is ExpensePersistenceResult.ReviewPending -> result.expense
                else -> null
            }
            if (inserted != null) {
                val relationshipId = inserted.relationshipId
                if (!inserted.isInternalMovement) {
                    imported[inserted.id] = inserted
                } else if (relationshipId != null && imported.isNotEmpty()) {
                    // A later SMS can turn a previously counted row into the first leg of a transfer.
                    dao.getExpensesByRelationshipId(relationshipId).forEach { imported.remove(it.id) }
                }
            }

            when (result) {
                is ExpensePersistenceResult.Inserted -> {
                    insertedCount++

                    // Preserve bank institution in Expense.note if not already present
                    val instName = item.accountIdentity.institutionName
                    if (!instName.isNullOrBlank()) {
                        val currentNote = result.expense.note
                        val bankToken = "Bank: $instName"
                        if (currentNote == null || !currentNote.contains(bankToken)) {
                            val enrichedNote = if (currentNote.isNullOrBlank()) bankToken else "$bankToken | $currentNote"
                            val enriched = result.expense.copy(note = enrichedNote)
                            dao.update(enriched)
                        }
                    }
                }

                is ExpensePersistenceResult.Updated -> {
                    updatedCount++
                }

                is ExpensePersistenceResult.Enriched -> {
                    enrichedCount++
                }

                is ExpensePersistenceResult.SkippedDuplicate -> {
                    duplicatesSkippedCount++
                }

                is ExpensePersistenceResult.ReviewPending -> {
                    reviewPendingCount++

                    // Preserve bank institution in Expense.note if not already present
                    val instName = item.accountIdentity.institutionName
                    if (!instName.isNullOrBlank()) {
                        val currentNote = result.expense.note
                        val bankToken = "Bank: $instName"
                        if (currentNote == null || !currentNote.contains(bankToken)) {
                            val enrichedNote = if (currentNote.isNullOrBlank()) bankToken else "$bankToken | $currentNote"
                            val enriched = result.expense.copy(note = enrichedNote)
                            dao.update(enriched)
                        }
                    }
                }

                is ExpensePersistenceResult.Rejected -> {
                    rejectedCount++
                }

                is ExpensePersistenceResult.Error -> {
                    errorCount++
                }

                is ExpensePersistenceResult.IgnoredNonFinancial -> {
                    // Non-financial item ignored during persistence
                }
            }
        }

        if (isCancelled) {
            SecureLogger.i(TAG, "Import cancelled by caller after processing $insertedCount inserts")
            _state.value = HistoricalSmsImportState.ImportCancelled
            return SmsImportResult.Cancelled
        }

        val importResult = SmsImportResult.Success(
            totalProcessed = persistenceResults.size,
            insertedCount = insertedCount,
            updatedCount = updatedCount,
            enrichedCount = enrichedCount,
            duplicatesSkippedCount = duplicatesSkippedCount,
            reviewPendingCount = reviewPendingCount,
            rejectedCount = rejectedCount,
            errorCount = errorCount,
            totalAmountImported = com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
                .summarize(imported.values.toList()).netSpending,
            totalIncomeImported = com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine
                .summarize(imported.values.toList()).grossIncome,
            persistenceResults = persistenceResults,
            selectedGroupIds = selectedGroupIds
        )

        // Milestone 3: Synchronize selected account identities into KnownFinancialAccount registry
        if (synchronizer != null && items.isNotEmpty()) {
            val selectedIdentities = items.map { it.accountIdentity }.distinct()
            synchronizer.synchronizeAll(selectedIdentities)
        }

        SecureLogger.i(TAG, "Import complete: $insertedCount inserted, $enrichedCount enriched, $duplicatesSkippedCount duplicates skipped, $reviewPendingCount review pending")
        _state.value = HistoricalSmsImportState.ImportComplete(importResult)
        return importResult
    }

    /**
     * Backward-compatible overload for callers providing progressCallback without selectedGroupIds.
     */
    suspend fun importTransactions(
        scanResult: SmsScanResult.Success,
        progressCallback: ((SmsImportProgress) -> Boolean)?
    ): SmsImportResult = importTransactions(scanResult, null, null, progressCallback)

    /**
     * Convenience method combining non-destructive SCAN followed immediately by IMPORT.
     */
    suspend fun scanAndImport(
        startTimeMillis: Long,
        endTimeMillis: Long,
        scanProgress: ((SmsScanProgress) -> Boolean)? = null,
        importProgress: ((SmsImportProgress) -> Boolean)? = null
    ): SmsImportResult {
        return when (val scanRes = scan(startTimeMillis, endTimeMillis, scanProgress)) {
            is SmsScanResult.Success -> importTransactions(scanRes, importProgress)
            is SmsScanResult.Cancelled -> SmsImportResult.Cancelled
            is SmsScanResult.PermissionRequired -> SmsImportResult.Failure(
                SecurityException("READ_SMS permission required"),
                "SMS permission not granted"
            )
            is SmsScanResult.Failure -> SmsImportResult.Failure(scanRes.error, scanRes.message)
        }
    }

    /**
     * Resets the internal observable state back to Idle.
     */
    fun resetState() {
        _state.value = HistoricalSmsImportState.Idle
    }

    private fun dispatchScanProgress(
        processed: Int,
        total: Int?,
        financial: Int,
        noise: Int,
        duplicates: Int,
        callback: ((SmsScanProgress) -> Boolean)?
    ): Boolean {
        val progress = SmsScanProgress(
            recordsProcessed = processed,
            totalEstimated = total,
            financialDetected = financial,
            noiseDetected = noise,
            duplicatesDetected = duplicates,
            isCancelled = false
        )
        _state.value = HistoricalSmsImportState.Scanning(progress)
        return callback?.invoke(progress) ?: true
    }

    companion object {
        private const val TAG = "ArcTrackr:SmsImport"

        fun create(
            context: Context,
            smsReader: SmsReader = SmsReader.create(context),
            database: AppDatabase = AppDatabase.getDatabase(context)
        ): HistoricalSmsImportManager {
            val accountRepo = com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository(database.knownFinancialAccountDao())
            val synchronizer = HistoricalSmsAccountRegistrySynchronizer(accountRepo, database.expenseDao())
            return HistoricalSmsImportManager(
                smsReader = smsReader,
                dao = database.expenseDao(),
                persistenceManager = TransactionPersistenceManager,
                synchronizer = synchronizer
            )
        }
    }
}
