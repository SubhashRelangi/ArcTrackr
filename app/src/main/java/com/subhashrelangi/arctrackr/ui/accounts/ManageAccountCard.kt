package com.subhashrelangi.arctrackr.ui.accounts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipSummary
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.ui.theme.ArcColors
import com.subhashrelangi.arctrackr.ui.theme.ArcShapes

/**
 * Compact, accessible Manage Accounts card driven by authoritative [AccountOwnershipSummary]
 * (Phase 1.10.3 Batch 2A).
 *
 * Hierarchy:
 * - Primary: type icon, custom/institution display name, masked suffix, latest reliable balance
 * - Secondary: instrument type, ownership status badge, all-time linked tx count, balance reliability
 * - Conditional: needs-review warning, pending count, stale indicator
 *
 * Ownership status and balance reliability remain strictly separate concepts.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ManageAccountSummaryCard(
    summary: AccountOwnershipSummary,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val account = summary.account
    val icon = when (account.instrumentType) {
        InstrumentType.CARD -> Icons.Outlined.CreditCard
        InstrumentType.WALLET -> Icons.Outlined.AccountBalanceWallet
        InstrumentType.CASH -> Icons.Outlined.Payments
        else -> Icons.Outlined.AccountBalance
    }
    val needsReview = summary.ownershipState == AccountOwnershipState.CONFLICTED ||
        summary.ownershipState == AccountOwnershipState.UNRESOLVED ||
        summary.conflicts.isNotEmpty()
    val balanceText = AccountOwnershipDisplay.balanceDisplayText(summary)
    val maskedId = AccountOwnershipDisplay.maskedIdentifier(account)
    val typeLabel = AccountOwnershipDisplay.instrumentTypeLabel(account.instrumentType)
    val hasCustomName = !summary.metadata?.displayName.isNullOrBlank() &&
        !account.institutionName.isNullOrBlank() &&
        !summary.metadata!!.displayName.equals(account.institutionName, ignoreCase = true)

    val cardA11y = buildString {
        append(summary.displayName)
        append(", $typeLabel, $maskedId, ")
        append(AccountOwnershipDisplay.ownershipAccessibilityDescription(summary.ownershipState))
        append(", balance $balanceText, ")
        append("${summary.allTimeLinkedTransactionCount} linked transactions all-time")
        if (summary.pendingTransactionCount > 0) {
            append(", ${summary.pendingTransactionCount} pending")
        }
        if (summary.isBalanceStale) append(", balance may be stale")
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = cardA11y }
            .clickable(onClick = onClick),
        shape = ArcShapes.Card,
        colors = CardDefaults.cardColors(containerColor = ArcColors.CardBackground),
        border = BorderStroke(
            width = if (needsReview) 1.5.dp else 1.dp,
            color = if (needsReview) ArcColors.WarningBorder else ArcColors.Border
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Primary Row: Icon + Name/Mask + Balance
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (needsReview) ArcColors.WarningContainer else ArcColors.PrimaryLight),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (needsReview) ArcColors.Warning else ArcColors.Primary,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = summary.displayName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = ArcColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.height(3.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = if (hasCustomName) "${account.institutionName}" else typeLabel,
                            fontSize = 12.sp,
                            color = ArcColors.TextMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(ArcColors.SurfaceHighlight)
                                .border(BorderStroke(1.dp, ArcColors.Border), CircleShape)
                                .padding(horizontal = 6.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = maskedId,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = ArcColors.TextSecondary,
                                maxLines = 1
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.width(8.dp))

                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = if (summary.isBalanceKnown) balanceText else "Unavailable",
                        fontSize = if (summary.isBalanceKnown) 14.sp else 12.sp,
                        fontWeight = if (summary.isBalanceKnown) FontWeight.Bold else FontWeight.Medium,
                        fontFamily = if (summary.isBalanceKnown) FontFamily.Monospace else FontFamily.Default,
                        color = if (summary.isBalanceKnown) ArcColors.TextPrimary else ArcColors.TextMuted,
                        maxLines = 1
                    )
                    if (summary.isBalanceKnown && summary.isCreditCard) {
                        Text(
                            text = "Outstanding",
                            fontSize = 10.sp,
                            color = ArcColors.TextMuted
                        )
                    } else if (!summary.isBalanceKnown) {
                        Text(
                            text = "Balance",
                            fontSize = 10.sp,
                            color = ArcColors.TextMuted
                        )
                    }
                }
            }

            HorizontalDivider(color = ArcColors.Border, thickness = 1.dp)

            // Secondary Row: Ownership badge + Reliability badge + Chevron
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OwnershipStatusBadge(state = summary.ownershipState)
                    BalanceReliabilityBadge(
                        reliability = summary.balanceReliability,
                        isBalanceKnown = summary.isBalanceKnown,
                        isStale = summary.isBalanceStale,
                        anchorObservationType = summary.anchorObservationType
                    )
                }

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = "Open account details",
                    tint = ArcColors.TextMuted,
                    modifier = Modifier.size(18.dp)
                )
            }

            // Metrics & Conditional Indicators Row (FlowRow prevents clipping at any width/font scale)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AccountInfoChip(
                    label = AccountOwnershipDisplay.transactionCountLabel(
                        count = summary.allTimeLinkedTransactionCount,
                        scopeLabel = "All-time"
                    ),
                    icon = Icons.AutoMirrored.Outlined.ReceiptLong
                )

                if (summary.pendingTransactionCount > 0) {
                    AccountInfoChip(
                        label = "${summary.pendingTransactionCount} pending",
                        icon = Icons.Outlined.Schedule,
                        contentColor = ArcColors.Warning,
                        bgColor = ArcColors.WarningContainer,
                        borderColor = ArcColors.WarningBorder
                    )
                }

                if (summary.conflicts.isNotEmpty()) {
                    AccountInfoChip(
                        label = "Conflict",
                        icon = Icons.Outlined.WarningAmber,
                        contentColor = ArcColors.Warning,
                        bgColor = ArcColors.WarningContainer,
                        borderColor = ArcColors.WarningBorder,
                        contentDescription = AccountOwnershipDisplay.NEEDS_REVIEW_MESSAGE
                    )
                }
            }
        }
    }
}

@Composable
fun ManageAccountsCompactSummaryBar(
    totalActiveCount: Int,
    needsReviewCount: Int,
    unresolvedAssociationCount: Int,
    onUnresolvedClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CompactStatCard(
            label = "Active",
            value = "$totalActiveCount",
            valueColor = ArcColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        CompactStatCard(
            label = "Needs review",
            value = "$needsReviewCount",
            valueColor = if (needsReviewCount > 0) ArcColors.Warning else ArcColors.TextPrimary,
            modifier = Modifier.weight(1f)
        )
        CompactStatCard(
            label = "Unresolved",
            value = "$unresolvedAssociationCount",
            valueColor = if (unresolvedAssociationCount > 0) ArcColors.Warning else ArcColors.Success,
            onClick = onUnresolvedClick,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun CompactStatCard(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        shape = ArcShapes.CardMedium,
        color = ArcColors.CardBackground,
        border = BorderStroke(1.dp, ArcColors.Border)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = value,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = valueColor
            )
            Text(
                text = label,
                fontSize = 11.sp,
                color = ArcColors.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
