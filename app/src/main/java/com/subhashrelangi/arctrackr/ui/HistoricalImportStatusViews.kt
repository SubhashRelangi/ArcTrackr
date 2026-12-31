package com.subhashrelangi.arctrackr.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.clickable
import com.subhashrelangi.arctrackr.engine.ingestion.ScanSummaryStore
import com.subhashrelangi.arctrackr.engine.ingestion.ScanTransparencySummary
import com.subhashrelangi.arctrackr.engine.ingestion.DiagnosticReasonCode
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.data.HistoricalImportState
import com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportSnapshot
import com.subhashrelangi.arctrackr.ui.theme.ArcColors

/**
 * Shared progress view displayed during durable historical SMS imports (Phase 1.6).
 * Preserves ArcTrackr's visual design while keeping navigation non-blocking.
 */
@Composable
fun HistoricalImportProgressView(
    snapshot: HistoricalImportSnapshot,
    onContinueToApp: () -> Unit,
    onOpenReview: (() -> Unit)? = null,
    onRequestCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val stateLabel = when (snapshot.state) {
        HistoricalImportState.QUEUED -> "Preparing import..."
        HistoricalImportState.RECOVERING -> "Recovering interrupted import..."
        else -> "Importing transactions"
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(ArcColors.Primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.Sync,
                contentDescription = "Importing",
                tint = ArcColors.Primary,
                modifier = Modifier.size(32.dp)
            )
        }

        Text(
            text = stateLabel,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = ArcColors.TextPrimary,
            textAlign = TextAlign.Center
        )

        Text(
            text = "${snapshot.processedCount} of ${snapshot.totalSelected} processed",
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = ArcColors.Primary,
            textAlign = TextAlign.Center
        )

        LinearProgressIndicator(
            progress = { snapshot.progressFraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp)),
            color = ArcColors.Primary,
            trackColor = ArcColors.Border
        )

        Text(
            text = "You can continue using ArcTrackr while your transactions are being imported.",
            fontSize = 13.sp,
            color = ArcColors.TextSecondary,
            textAlign = TextAlign.Center,
            lineHeight = 18.sp
        )

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            color = ArcColors.Surface,
            border = BorderStroke(1.dp, ArcColors.Border)
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ImportCountRow("Inserted", snapshot.insertedCount)
                ImportCountRow("Updated", snapshot.updatedCount)
                ImportCountRow("Enriched", snapshot.enrichedCount)
                ImportCountRow("Duplicates", snapshot.duplicateCount)
                ImportCountRow("Pending review", snapshot.pendingReviewCount)
                ImportCountRow("Rejected", snapshot.rejectedCount)
                ImportCountRow("Failed", snapshot.failedCount)
                ImportCountRow("Remaining", snapshot.unprocessedCount)
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        Button(
            onClick = onContinueToApp,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary, contentColor = Color.White)
        ) {
            Text(text = "Continue in Background", fontSize = 14.5.sp, fontWeight = FontWeight.Bold)
        }

        if (onOpenReview != null) {
            OutlinedButton(
                onClick = onOpenReview,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = CircleShape
            ) {
                Text(text = "Open Review", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        TextButton(onClick = onRequestCancel) {
            Text(text = "Cancel Import", color = Color(0xFFDC2626), fontWeight = FontWeight.SemiBold)
        }
    }
}

/**
 * Shared final reconciled import summary displaying every mutually exclusive outcome count.
 */
@Composable
fun HistoricalImportSummaryView(
    snapshot: HistoricalImportSnapshot,
    onViewTransactions: () -> Unit,
    onOpenReview: () -> Unit,
    onRetryFailed: (() -> Unit)? = null,
    onResumeSession: (() -> Unit)? = null,
    onDone: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isComplete = snapshot.state == HistoricalImportState.COMPLETED
    val title = when (snapshot.state) {
        HistoricalImportState.COMPLETED -> "Import Complete"
        HistoricalImportState.PARTIAL -> "Import Partially Completed"
        HistoricalImportState.CANCELLED -> "Import Cancelled"
        HistoricalImportState.FAILED -> "Import Failed"
        else -> "Import Summary"
    }
    val accent = when (snapshot.state) {
        HistoricalImportState.COMPLETED -> ArcColors.Primary
        HistoricalImportState.PARTIAL -> Color(0xFFD97706)
        HistoricalImportState.CANCELLED -> Color(0xFF64748B)
        else -> Color(0xFFDC2626)
    }
    val subtitle = when (snapshot.state) {
        HistoricalImportState.COMPLETED -> "All ${snapshot.totalSelected} selected candidates have been accounted for."
        HistoricalImportState.PARTIAL -> "${snapshot.processedCount} of ${snapshot.totalSelected} processed. Review failed or remaining items below."
        HistoricalImportState.CANCELLED -> "Previously committed transactions remain saved in your ledger."
        HistoricalImportState.FAILED -> "Import paused or failed (${snapshot.session.lastErrorCategory ?: "error"}). Previously committed rows remain saved."
        else -> ""
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isComplete) Icons.Default.CheckCircle else Icons.Outlined.ErrorOutline,
                contentDescription = title,
                tint = accent,
                modifier = Modifier.size(34.dp)
            )
        }

        Text(
            text = title,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
            color = ArcColors.TextPrimary,
            textAlign = TextAlign.Center
        )

        Text(
            text = subtitle,
            fontSize = 13.sp,
            color = ArcColors.TextSecondary,
            textAlign = TextAlign.Center,
            lineHeight = 18.sp
        )

        val context = LocalContext.current
        val scanSummary = remember(snapshot.sessionId, snapshot.processedCount) {
            val prev = ScanSummaryStore.load(context)
            ScanTransparencySummary(
                recordedAtMillis = System.currentTimeMillis(),
                startTimeMillis = snapshot.session.startTimeMillis,
                endTimeMillis = snapshot.session.endTimeMillis,
                messagesScanned = prev?.messagesScanned?.takeIf { it > 0 } ?: snapshot.session.discoveryMessagesScanned,
                financialMessages = prev?.financialMessages?.takeIf { it > 0 } ?: snapshot.session.discoveryFinancialMessages,
                nonFinancialMessages = prev?.nonFinancialMessages ?: 0,
                noiseMessages = prev?.noiseMessages ?: 0,
                candidatesExtracted = prev?.candidatesExtracted?.takeIf { it > 0 } ?: snapshot.totalSelected,
                candidatesSelected = snapshot.totalSelected,
                insertedCount = snapshot.insertedCount,
                updatedCount = snapshot.updatedCount,
                enrichedCount = snapshot.enrichedCount,
                duplicateCount = snapshot.duplicateCount,
                pendingReviewCount = snapshot.pendingReviewCount,
                rejectedCount = snapshot.rejectedCount,
                failedCount = snapshot.failedCount,
                unprocessedCount = snapshot.unprocessedCount,
                exclusionReasonCounts = prev?.exclusionReasonCounts.orEmpty()
            ).also { ScanSummaryStore.save(context, it) }
        }
        var showBreakdown by remember { mutableStateOf(false) }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            color = ArcColors.Surface,
            border = BorderStroke(1.dp, ArcColors.Border)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (scanSummary != null && scanSummary.messagesScanned > 0) {
                    ImportCountRow("SMS messages examined", scanSummary.messagesScanned, bold = true)
                    ImportCountRow("Financial messages found", scanSummary.financialMessages)
                    ImportCountRow("Intentionally excluded", scanSummary.intentionallyExcludedMessages)
                    HorizontalDivider(color = ArcColors.Border)
                }
                ImportCountRow("Financial events selected", snapshot.totalSelected, bold = true)
                HorizontalDivider(color = ArcColors.Border)
                ImportCountRow("Expenses inserted", snapshot.insertedCount)
                ImportCountRow("Existing updated", snapshot.updatedCount)
                ImportCountRow("Evidence enriched", snapshot.enrichedCount)
                ImportCountRow("Already recorded (duplicates)", snapshot.duplicateCount)
                ImportCountRow("Requiring review", snapshot.pendingReviewCount)
                ImportCountRow("Rejected", snapshot.rejectedCount)
                ImportCountRow("Processing failures", snapshot.failedCount)
                ImportCountRow("Remaining unprocessed", snapshot.unprocessedCount)
                HorizontalDivider(color = ArcColors.Border)
                ImportCountRow("Total events accounted", snapshot.processedCount + snapshot.unprocessedCount, bold = true)

                if (scanSummary != null && scanSummary.exclusionReasonCounts.isNotEmpty()) {
                    HorizontalDivider(color = ArcColors.Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showBreakdown = !showBreakdown }
                            .padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Detailed Breakdown (Privacy-Safe)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ArcColors.Primary
                        )
                        Icon(
                            imageVector = if (showBreakdown) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = if (showBreakdown) "Collapse breakdown" else "Expand breakdown",
                            tint = ArcColors.Primary
                        )
                    }
                    if (showBreakdown) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Counts reflect categorical reasons only — no SMS text, amounts, merchants, phone numbers, or account suffixes are stored.",
                                fontSize = 11.sp,
                                color = ArcColors.TextMuted,
                                lineHeight = 14.sp
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            scanSummary.exclusionReasonCounts.entries
                                .sortedByDescending { it.value }
                                .forEach { (code, count) ->
                                    ImportCountRow(formatReasonCodeLabel(code), count)
                                }
                        }
                    }
                }
            }
        }

        if (snapshot.unprocessedCount > 0 && onResumeSession != null) {
            Button(
                onClick = onResumeSession,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary, contentColor = Color.White)
            ) {
                Text("Resume Interrupted Session (${snapshot.unprocessedCount})", fontWeight = FontWeight.Bold)
            }
        }

        if (snapshot.failedCount > 0 && onRetryFailed != null) {
            OutlinedButton(
                onClick = onRetryFailed,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = CircleShape
            ) {
                Text("Retry Failed Candidates (${snapshot.failedCount})", fontWeight = FontWeight.SemiBold)
            }
        }

        if (snapshot.pendingReviewCount > 0) {
            Button(
                onClick = onOpenReview,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD97706), contentColor = Color.White)
            ) {
                Text("Open Review (${snapshot.pendingReviewCount})", fontWeight = FontWeight.Bold)
            }
        }

        Button(
            onClick = onViewTransactions,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary, contentColor = Color.White)
        ) {
            Text("View Transactions", fontWeight = FontWeight.Bold)
        }

        TextButton(onClick = onDone) {
            Text("Go to Home", fontWeight = FontWeight.SemiBold, color = ArcColors.TextSecondary)
        }
    }
}

@Composable
fun HistoricalImportCancelDialog(
    committedCount: Int,
    onConfirmCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cancel import?") },
        text = {
            Text(
                "Previously committed transactions ($committedCount) remain safely saved in your ledger. " +
                    "Unprocessed items will not be imported unless you start a new scan."
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirmCancel) {
                Text("Cancel Import", color = Color(0xFFDC2626), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Keep Importing")
            }
        }
    )
}

@Composable
fun ScanTransparencySummaryDialog(
    summary: ScanTransparencySummary,
    onDismiss: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Last SMS Scan Summary", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ImportCountRow("SMS messages examined", summary.messagesScanned, bold = true)
                ImportCountRow("Financial messages found", summary.financialMessages)
                ImportCountRow("Intentionally excluded", summary.intentionallyExcludedMessages)
                HorizontalDivider(color = ArcColors.Border)
                ImportCountRow("Expenses imported", summary.insertedCount)
                ImportCountRow("Already recorded", summary.duplicateCount)
                ImportCountRow("Evidence enriched", summary.enrichedCount)
                ImportCountRow("Requiring review", summary.pendingReviewCount)
                ImportCountRow("Processing failures", summary.failedCount)
                if (summary.exclusionReasonCounts.isNotEmpty()) {
                    HorizontalDivider(color = ArcColors.Border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { expanded = !expanded }
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Detailed Breakdown", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = ArcColors.Primary)
                        Icon(
                            imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = ArcColors.Primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    if (expanded) {
                        summary.exclusionReasonCounts.entries
                            .sortedByDescending { it.value }
                            .forEach { (code, count) ->
                                ImportCountRow(formatReasonCodeLabel(code), count)
                            }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close", fontWeight = FontWeight.Bold) }
        }
    )
}

private fun formatReasonCodeLabel(code: DiagnosticReasonCode): String = when (code) {
    DiagnosticReasonCode.NON_FINANCIAL -> "Non-financial message"
    DiagnosticReasonCode.INFORMATIONAL -> "Informational / balance notice"
    DiagnosticReasonCode.OTP_ONLY -> "OTP / verification code"
    DiagnosticReasonCode.PROMOTIONAL -> "Promotional / marketing"
    DiagnosticReasonCode.FUTURE_TRANSACTION -> "Future / scheduled payment"
    DiagnosticReasonCode.PAYMENT_REQUEST -> "Payment / collect request"
    DiagnosticReasonCode.FAILED_TRANSACTION -> "Failed / declined attempt"
    DiagnosticReasonCode.AMOUNT_MISSING -> "Missing or invalid amount"
    DiagnosticReasonCode.AMOUNT_AMBIGUOUS -> "Ambiguous amount"
    DiagnosticReasonCode.INVALID_AMOUNT -> "Invalid amount format"
    DiagnosticReasonCode.DIRECTION_UNKNOWN -> "Unknown direction (review)"
    DiagnosticReasonCode.CONFLICTING_DIRECTION -> "Conflicting direction (review)"
    DiagnosticReasonCode.ACCOUNT_UNKNOWN -> "Unrecognized account"
    DiagnosticReasonCode.ACCOUNT_EXCLUDED -> "Excluded account"
    DiagnosticReasonCode.INSUFFICIENT_EVIDENCE -> "Insufficient banking evidence"
    DiagnosticReasonCode.EXTRACTION_FAILED -> "Extraction failure"
    DiagnosticReasonCode.VALIDATION_FAILED -> "Validation check failed"
    DiagnosticReasonCode.NEEDS_REVIEW -> "Sent to review"
}

@Composable
private fun ImportCountRow(label: String, value: Int, bold: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
            color = if (bold) ArcColors.TextPrimary else ArcColors.TextSecondary
        )
        Text(
            text = "$value",
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = ArcColors.TextPrimary
        )
    }
}
