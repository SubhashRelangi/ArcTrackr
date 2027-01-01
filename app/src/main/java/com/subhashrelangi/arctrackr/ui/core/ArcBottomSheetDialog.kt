package com.subhashrelangi.arctrackr.ui.core

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.ui.theme.ArcColors

/**
 * Standard ArcTrackr Bottom-to-Center Modal Bottom Sheet.
 * Anchors firmly to the bottom of the screen and animates smoothly upward,
 * replacing center pop-up dialogs with a modern, ergonomic bottom-sheet experience.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArcModalBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconColor: Color = ArcColors.Primary,
    showCloseButton: Boolean = true,
    minHeight: Dp = 200.dp,
    maxHeight: Dp = 560.dp,
    contentPadding: PaddingValues = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = ArcColors.SurfaceElevated,
        windowInsets = WindowInsets(0, 0, 0, 0),
        dragHandle = {
            BottomSheetDefaults.DragHandle(
                color = ArcColors.Border,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
            )
        },
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        tonalElevation = 6.dp
    ) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .heightIn(min = minHeight, max = maxHeight)
                .padding(contentPadding)
                .padding(bottom = 16.dp)
        ) {
            if (title != null || icon != null || showCloseButton) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (icon != null) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(iconColor.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = iconColor,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                        }

                        Column {
                            if (title != null) {
                                Text(
                                    text = title,
                                    color = ArcColors.TextPrimary,
                                    fontSize = 17.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            if (subtitle != null) {
                                Text(
                                    text = subtitle,
                                    color = ArcColors.TextSecondary,
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }

                    if (showCloseButton) {
                        IconButton(
                            onClick = onDismissRequest,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close",
                                tint = ArcColors.TextMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            content()
        }
    }
}

/**
 * Standard ArcTrackr Bottom-to-Center Confirmation Sheet.
 * Replaces center confirmation AlertDialogs.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArcConfirmationBottomSheet(
    title: String,
    message: String = "",
    description: String = message,
    confirmText: String = "Confirm",
    cancelText: String = "Cancel",
    icon: ImageVector = Icons.Outlined.DeleteOutline,
    iconColor: Color = ArcColors.Danger,
    confirmColor: Color? = null,
    isDestructive: Boolean = true,
    isSubmitting: Boolean = false,
    errorMessage: String? = null,
    dismissOnConfirm: Boolean = true,
    retryText: String? = null,
    onRetry: (() -> Unit)? = null,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit = {},
    onDismissRequest: () -> Unit = onDismiss
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val effectiveDismiss = if (onDismissRequest != onDismiss && onDismiss == {}) onDismissRequest else onDismiss
    val effectiveMessage = if (message.isNotBlank()) message else description
    val resolvedConfirmColor = confirmColor ?: (if (isDestructive) ArcColors.Danger else ArcColors.Primary)

    ModalBottomSheet(
        onDismissRequest = { if (!isSubmitting) effectiveDismiss() },
        sheetState = sheetState,
        containerColor = ArcColors.SurfaceElevated,
        windowInsets = WindowInsets(0, 0, 0, 0),
        dragHandle = {
            BottomSheetDefaults.DragHandle(
                color = ArcColors.Border,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
            )
        },
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        tonalElevation = 6.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
        ) {
            // Header with Icon & Title
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(CircleShape)
                        .background(iconColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconColor,
                        modifier = Modifier.size(20.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Text(
                    text = title,
                    color = ArcColors.TextPrimary,
                    fontSize = 17.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = effectiveMessage,
                color = ArcColors.TextSecondary,
                fontSize = 13.5.sp,
                lineHeight = 19.sp
            )

            if (!errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = ArcColors.DangerContainer,
                    border = BorderStroke(1.dp, ArcColors.DangerBorder)
                ) {
                    Text(
                        text = errorMessage,
                        color = ArcColors.Danger,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            // Action Buttons (Cancel / Confirm or Retry)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = effectiveDismiss,
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, ArcColors.Border)
                ) {
                    Text(
                        text = cancelText,
                        color = ArcColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Button(
                    onClick = {
                        if (isSubmitting) return@Button
                        if (onRetry != null && !retryText.isNullOrBlank() && !errorMessage.isNullOrBlank()) {
                            onRetry()
                        } else {
                            onConfirm()
                            if (dismissOnConfirm) {
                                effectiveDismiss()
                            }
                        }
                    },
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = resolvedConfirmColor
                    )
                ) {
                    if (isSubmitting) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.dp,
                            modifier = Modifier
                                .size(18.dp)
                                .semantics { contentDescription = "Processing" }
                        )
                    } else {
                        val buttonLabel = if (onRetry != null && !retryText.isNullOrBlank() && !errorMessage.isNullOrBlank()) {
                            retryText
                        } else confirmText
                        Text(
                            text = buttonLabel,
                            color = Color.White,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
