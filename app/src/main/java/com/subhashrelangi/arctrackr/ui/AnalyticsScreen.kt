package com.subhashrelangi.arctrackr.ui

import androidx.compose.runtime.Composable
import com.subhashrelangi.arctrackr.service.AnalyticsManager
import com.subhashrelangi.arctrackr.ui.insights.InsightsPage

/**
 * Backward-compatible entrypoint delegating to the production [InsightsPage].
 */
@Composable
fun AnalyticsScreen(
    onNavigateBack: () -> Unit = {},
    analyticsManager: AnalyticsManager? = null,
    showInternalHeader: Boolean = true,
    searchQuery: String = "",
    onAddExpenseClick: () -> Unit = {},
    onAllCategoriesClick: () -> Unit = {},
    onManageRulesClick: () -> Unit = {},
    isDemoMode: Boolean = false,
    isSetupCompleted: Boolean = false,
    onStartSetup: () -> Unit = {},
    onViewLedger: () -> Unit = {}
) {
    InsightsPage(
        analyticsManager = analyticsManager,
        showHeader = showInternalHeader,
        onNavigateBack = onNavigateBack,
        searchQuery = searchQuery,
        onAddExpenseClick = onAddExpenseClick,
        onAllCategoriesClick = onAllCategoriesClick,
        onManageRulesClick = onManageRulesClick,
        isDemoMode = isDemoMode,
        isSetupCompleted = isSetupCompleted,
        onStartSetup = onStartSetup,
        onViewLedger = onViewLedger
    )
}
