package com.subhashrelangi.arctrackr.ui

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.subhashrelangi.arctrackr.ui.core.ArcTrackrHeader

@Composable
fun ArcTrackrHeader(
    title: String,
    subtitle: String? = null,
    onBackClick: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    ArcTrackrHeader(
        title = title,
        subtitle = subtitle,
        onBackClick = onBackClick,
        actions = actions
    )
}
