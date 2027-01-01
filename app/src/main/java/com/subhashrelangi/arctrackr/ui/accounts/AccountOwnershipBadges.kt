package com.subhashrelangi.arctrackr.ui.accounts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.TrendingUp
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.subhashrelangi.arctrackr.data.BalanceReliabilityState
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.ui.theme.ArcColors
import kotlinx.coroutines.flow.Flow

/**
 * Lifecycle-aware Flow collector built on existing `androidx.lifecycle:lifecycle-runtime-ktx`
 * (zero new Gradle dependencies). Stops upstream collection when lifecycle drops below [minActiveState].
 */
@Composable
fun <T> Flow<T>.collectAsStateWithLifecycleCompat(
    initialValue: T,
    minActiveState: Lifecycle.State = Lifecycle.State.STARTED
): State<T> {
    val lifecycleOwner = LocalLifecycleOwner.current
    return produceState(initialValue = initialValue, key1 = this, key2 = lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(minActiveState) {
            this@collectAsStateWithLifecycleCompat.collect { value = it }
        }
    }
}

/**
 * Accessible ownership status pill (Phase 1.10.3 Batch 2A).
 * Always pairs an icon + explicit label + semantic theme color (never color alone).
 */
@Composable
fun OwnershipStatusBadge(
    state: AccountOwnershipState,
    modifier: Modifier = Modifier
) {
    val label = AccountOwnershipDisplay.ownershipLabel(state)
    val a11yDesc = AccountOwnershipDisplay.ownershipAccessibilityDescription(state)

    val (bg, border, fg, icon) = when (state) {
        AccountOwnershipState.USER_CONFIRMED -> Quad(
            ArcColors.SuccessContainer,
            ArcColors.SuccessBorder,
            ArcColors.Success,
            Icons.Outlined.CheckCircle
        )
        AccountOwnershipState.DETECTED_UNCONFIRMED -> Quad(
            ArcColors.UpiBadgeBg,
            ArcColors.Border,
            ArcColors.UpiBadgeText,
            Icons.Outlined.Sensors
        )
        AccountOwnershipState.CONFLICTED -> Quad(
            ArcColors.WarningContainer,
            ArcColors.WarningBorder,
            ArcColors.Warning,
            Icons.Outlined.WarningAmber
        )
        AccountOwnershipState.UNRESOLVED -> Quad(
            ArcColors.UnresolvedBg,
            ArcColors.UnresolvedBorder,
            ArcColors.Unresolved,
            Icons.AutoMirrored.Outlined.HelpOutline
        )
        AccountOwnershipState.REJECTED -> Quad(
            ArcColors.DangerContainer,
            ArcColors.DangerBorder,
            ArcColors.Danger,
            Icons.Outlined.Block
        )
    }

    BadgePill(
        label = label,
        icon = icon,
        bg = bg,
        border = border,
        contentColor = fg,
        contentDescription = a11yDesc,
        modifier = modifier
    )
}

/**
 * Accessible balance reliability pill, strictly independent from [OwnershipStatusBadge].
 */
@Composable
fun BalanceReliabilityBadge(
    reliability: BalanceReliabilityState,
    isBalanceKnown: Boolean,
    isStale: Boolean,
    anchorObservationType: String? = null,
    modifier: Modifier = Modifier
) {
    val label = AccountOwnershipDisplay.balanceReliabilityLabel(
        reliability = reliability,
        isBalanceKnown = isBalanceKnown,
        isStale = isStale,
        anchorObservationType = anchorObservationType
    )

    val (bg, border, fg, icon) = when {
        !isBalanceKnown -> Quad(
            ArcColors.SurfaceHighlight,
            ArcColors.Border,
            ArcColors.TextMuted,
            Icons.AutoMirrored.Outlined.HelpOutline
        )
        isStale -> Quad(
            ArcColors.WarningContainer,
            ArcColors.WarningBorder,
            ArcColors.Warning,
            Icons.Outlined.Schedule
        )
        reliability == BalanceReliabilityState.MANUAL -> Quad(
            ArcColors.SurfaceHighlight,
            ArcColors.Border,
            ArcColors.TextPrimary,
            Icons.Outlined.EditNote
        )
        reliability == BalanceReliabilityState.VERIFIED -> Quad(
            ArcColors.SuccessContainer,
            ArcColors.SuccessBorder,
            ArcColors.Success,
            Icons.Outlined.VerifiedUser
        )
        reliability == BalanceReliabilityState.ESTIMATED -> Quad(
            ArcColors.WarningContainer,
            ArcColors.WarningBorder,
            ArcColors.Warning,
            Icons.AutoMirrored.Outlined.TrendingUp
        )
        else -> Quad(
            ArcColors.SurfaceHighlight,
            ArcColors.Border,
            ArcColors.TextMuted,
            Icons.AutoMirrored.Outlined.HelpOutline
        )
    }

    BadgePill(
        label = label,
        icon = icon,
        bg = bg,
        border = border,
        contentColor = fg,
        contentDescription = "Balance reliability: $label",
        modifier = modifier
    )
}

@Composable
fun AccountInfoChip(
    label: String,
    icon: ImageVector? = null,
    contentColor: Color = ArcColors.TextSecondary,
    bgColor: Color = ArcColors.SurfaceHighlight,
    borderColor: Color = ArcColors.Border,
    contentDescription: String? = null,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else Modifier
            )
            .clip(RoundedCornerShape(6.dp))
            .background(bgColor)
            .border(BorderStroke(1.dp, borderColor), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(11.dp)
                )
            }
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = contentColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun BadgePill(
    label: String,
    icon: ImageVector,
    bg: Color,
    border: Color,
    contentColor: Color,
    contentDescription: String,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .semantics(mergeDescendants = true) {
                this.contentDescription = contentDescription
            }
            .clip(CircleShape)
            .background(bg)
            .border(BorderStroke(1.dp, border), CircleShape)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = label,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Bold,
                color = contentColor,
                maxLines = 1
            )
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
