package com.subhashrelangi.arctrackr.ui.accounts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.data.AccountBalanceDao
import com.subhashrelangi.arctrackr.data.AccountBalanceObservation
import com.subhashrelangi.arctrackr.data.BalanceObservationType
import com.subhashrelangi.arctrackr.data.BalanceReconciliationState
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipSummary
import com.subhashrelangi.arctrackr.engine.finance.FinancialMoney
import com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision
import com.subhashrelangi.arctrackr.ui.core.ArcModalBottomSheet
import com.subhashrelangi.arctrackr.ui.theme.ArcColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.util.UUID

/**
 * Reusable modal bottom sheet for manual opening / correction balance entry
 * (Phase 1.10.3 Batch 2A — replaces raw `AlertDialog` in `FinancialAccountsScreen`).
 *
 * - Exact `Long` paise parsing via `BigDecimal.movePointRight(2).longValueExact()`.
 * - Async `isSubmitting` guard prevents double submission and keeps sheet open on error.
 * - Never exposes raw DB exception messages to end users.
 */
@Composable
fun ManualBalanceSheet(
    summary: AccountOwnershipSummary,
    observationCount: Int,
    accountBalanceDao: AccountBalanceDao,
    onSaved: (BalanceObservationType) -> Unit,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var balanceInput by remember(summary.account.id) { mutableStateOf("") }
    var noteInput by remember(summary.account.id) { mutableStateOf("") }
    var isOpening by remember(summary.account.id, observationCount) { mutableStateOf(observationCount == 0) }
    var inputError by remember(summary.account.id) { mutableStateOf<String?>(null) }
    var submitError by remember(summary.account.id) { mutableStateOf<String?>(null) }
    var isSubmitting by remember(summary.account.id) { mutableStateOf(false) }

    ArcModalBottomSheet(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        title = if (isOpening) "Set Opening Balance" else "Correct Account Balance",
        subtitle = "${summary.displayName} • ${AccountOwnershipDisplay.maskedIdentifier(summary.account)}",
        icon = Icons.Outlined.AccountBalanceWallet,
        iconColor = ArcColors.Primary,
        maxHeight = 520.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (summary.isBalanceKnown && summary.latestBalancePaise != null) {
                    val rel = AccountOwnershipDisplay.balanceReliabilityLabel(
                        reliability = summary.balanceReliability,
                        isBalanceKnown = true,
                        isStale = summary.isBalanceStale,
                        anchorObservationType = summary.anchorObservationType
                    )
                    "Current: ${FinancialMoney.formatPaise(summary.latestBalancePaise)} ($rel)"
                } else {
                    "Current: ${AccountOwnershipDisplay.BALANCE_UNAVAILABLE}"
                },
                fontSize = 12.5.sp,
                color = ArcColors.TextSecondary
            )

            if (summary.discrepancyPaise != null && summary.discrepancyPaise != 0L) {
                Text(
                    text = "Discrepancy detected: ${FinancialMoney.formatPaise(summary.discrepancyPaise, showPlusSign = true)}",
                    fontSize = 12.sp,
                    color = ArcColors.Warning,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = isOpening,
                    onClick = { if (!isSubmitting) isOpening = true },
                    label = { Text("Opening") }
                )
                FilterChip(
                    selected = !isOpening,
                    onClick = { if (!isSubmitting) isOpening = false },
                    label = { Text("Correction") }
                )
            }

            OutlinedTextField(
                value = balanceInput,
                onValueChange = {
                    balanceInput = it
                    inputError = null
                    submitError = null
                },
                label = {
                    Text(if (summary.isCreditCard) "Outstanding balance (₹)" else "Balance amount (₹)")
                },
                enabled = !isSubmitting,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                isError = inputError != null,
                supportingText = inputError?.let { msg -> { Text(msg) } },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ArcColors.Primary,
                    unfocusedBorderColor = ArcColors.Border,
                    focusedContainerColor = ArcColors.SurfaceHighlight,
                    unfocusedContainerColor = ArcColors.SurfaceHighlight
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = noteInput,
                onValueChange = { noteInput = it },
                label = { Text("Reason / note (optional)") },
                enabled = !isSubmitting,
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = ArcColors.Primary,
                    unfocusedBorderColor = ArcColors.Border,
                    focusedContainerColor = ArcColors.SurfaceHighlight,
                    unfocusedContainerColor = ArcColors.SurfaceHighlight
                ),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Text(
                text = "Manual adjustments never create income, expenses, or budget usage. Saved balance snapshots: $observationCount",
                fontSize = 11.5.sp,
                color = ArcColors.TextMuted,
                lineHeight = 16.sp
            )

            if (submitError != null) {
                Text(
                    text = submitError ?: "",
                    fontSize = 12.sp,
                    color = ArcColors.Danger,
                    fontWeight = FontWeight.Medium
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ArcColors.Border)
                ) {
                    Text("Cancel", color = ArcColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                }

                Button(
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary),
                    onClick = {
                        val cleaned = balanceInput.trim().replace(",", "")
                        val parsed = try {
                            if (cleaned.isEmpty()) null
                            else BigDecimal(cleaned).movePointRight(2).longValueExact()
                        } catch (_: Exception) {
                            null
                        }
                        if (parsed == null) {
                            inputError = "Enter a valid INR amount (up to 2 decimals)"
                            return@Button
                        }
                        val now = System.currentTimeMillis()
                        val obsType = if (isOpening) {
                            BalanceObservationType.MANUAL_OPENING
                        } else {
                            BalanceObservationType.MANUAL_CORRECTION
                        }
                        val obs = AccountBalanceObservation(
                            id = UUID.randomUUID().toString(),
                            accountId = summary.account.id,
                            amountMinor = parsed,
                            balanceType = obsType.name,
                            reliability = BalanceReliabilityState.MANUAL.name,
                            source = "USER_MANUAL",
                            sourceKey = null,
                            transactionId = null,
                            effectiveAtMillis = now,
                            observedAtMillis = now,
                            timestampPrecision = TimestampPrecision.EXPLICIT_DATE_TIME.name,
                            reconciliationState = if (summary.discrepancyPaise != null && summary.discrepancyPaise != 0L) {
                                BalanceReconciliationState.RECONCILED.name
                            } else {
                                BalanceReconciliationState.NONE.name
                            },
                            discrepancyMinor = if (!isOpening && summary.latestBalancePaise != null) {
                                parsed - summary.latestBalancePaise
                            } else null,
                            note = noteInput.trim().ifEmpty { null }
                        )
                        isSubmitting = true
                        submitError = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    accountBalanceDao.upsertObservation(obs)
                                }
                                isSubmitting = false
                                onSaved(obsType)
                            } catch (ce: CancellationException) {
                                isSubmitting = false
                                throw ce
                            } catch (_: Exception) {
                                isSubmitting = false
                                submitError = "Could not save balance. Please try again."
                            }
                        }
                    }
                ) {
                    if (isSubmitting) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.dp,
                            modifier = Modifier
                                .size(18.dp)
                                .semantics { contentDescription = "Saving balance" }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Saving...", color = Color.White, fontWeight = FontWeight.Bold)
                    } else {
                        Text("Save Balance", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
