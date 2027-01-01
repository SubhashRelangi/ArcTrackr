package com.subhashrelangi.arctrackr.ui.accounts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AccountBalance
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.CreditCard
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.Payments
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipState
import com.subhashrelangi.arctrackr.engine.account.AccountOwnershipSummary
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.engine.finance.FinancialMoney
import com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod
import com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine
import com.subhashrelangi.arctrackr.ui.core.ArcTrackrHeader
import com.subhashrelangi.arctrackr.ui.theme.ArcColors
import com.subhashrelangi.arctrackr.ui.theme.ArcShapes
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AccountActivityPeriod(val label: String) {
    CURRENT_MONTH("This Month"),
    ALL_TIME("All Time")
}

/**
 * Dedicated Account Details screen (Phase 1.10.3 Batch 2A).
 *
 * Sections:
 * A. Account Header (display name, institution, masked suffix, type, ownership badge)
 * B. Account Balance (exact paise, reliability, as-of, provenance, discrepancy, credit card fields, manual reconciliation)
 * C. Financial Activity (period-scoped inflow/outflow/net/pending/refunds + separate all-time linked count)
 * D. Recent Linked Transactions (direct `accountId` association, link to full `AccountTransactionsScreen`)
 * E. Account Health Warnings (conditional, evidence-based only; never infers missing SMS solely from 0 txns)
 * F. Safe Existing Actions (View Transactions, Manual Balance Reconciliation)
 */
@Composable
fun AccountDetailsScreen(
    accountId: String,
    onNavigateBack: () -> Unit,
    onViewAllTransactions: (String) -> Unit,
    onNavigateToUnresolved: () -> Unit = {},
    onNavigateToSmsImport: (() -> Unit)? = null,
    onTransactionClick: ((Expense) -> Unit)? = null,
    ownershipService: AccountOwnershipService? = null,
    nowMillis: Long = remember(accountId) { System.currentTimeMillis() }
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val database = remember { AppDatabase.getDatabase(context) }

    val service = remember(ownershipService, database) {
        ownershipService ?: run {
            val repo = KnownFinancialAccountRepository(
                database.knownFinancialAccountDao(),
                database.rejectedFinancialAccountDao()
            )
            val recon = AccountReconciliationManager(database.expenseDao(), repo, database)
            AccountOwnershipService(
                expenseDao = database.expenseDao(),
                accountRepository = repo,
                reconciliationManager = recon,
                accountBalanceDao = database.accountBalanceDao(),
                database = database
            )
        }
    }

    var selectedPeriod by rememberSaveable(accountId) { mutableStateOf(AccountActivityPeriod.CURRENT_MONTH) }
    var showManualBalanceSheet by rememberSaveable(accountId) { mutableStateOf(false) }

    val periodBounds = remember(selectedPeriod) {
        when (selectedPeriod) {
            AccountActivityPeriod.CURRENT_MONTH -> FinancialPeriodEngine.boundsFor(FinancialPeriod.CURRENT_MONTH)
            AccountActivityPeriod.ALL_TIME -> null
        }
    }

    val summaryFlow = remember(service, accountId, periodBounds, nowMillis) {
        service.observeAccountSummary(
            accountId = accountId,
            periodBounds = periodBounds,
            nowMillis = nowMillis
        )
    }
    // Use nullable sentinel wrapper so loading vs "account no longer available" are strictly distinct!
    val summaryState by remember(summaryFlow) {
        summaryFlow.map<AccountOwnershipSummary?, AccountSummaryUiState> { s ->
            if (s != null) AccountSummaryUiState.Loaded(s) else AccountSummaryUiState.Unavailable
        }
    }.collectAsStateWithLifecycleCompat(initialValue = AccountSummaryUiState.Loading)

    val linkedTransactionsFlow = remember(database, accountId) {
        database.expenseDao().getExpensesByAccountIdFlow(accountId)
    }
    val linkedTransactions by linkedTransactionsFlow.collectAsStateWithLifecycleCompat(initialValue = emptyList())

    val observationsFlow = remember(database, accountId) {
        database.accountBalanceDao().getAllObservationsFlow().map { list ->
            list.filter { it.accountId == accountId }
        }
    }
    val observations by observationsFlow.collectAsStateWithLifecycleCompat(initialValue = emptyList())

    val loadedSummary = (summaryState as? AccountSummaryUiState.Loaded)?.summary

    Scaffold(
        containerColor = ArcColors.Background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            Surface(
                color = ArcColors.Background,
                shadowElevation = 0.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                ArcTrackrHeader(
                    title = loadedSummary?.displayName ?: "Account Details",
                    subtitle = loadedSummary?.let {
                        val inst = it.account.institutionName?.takeIf { n -> n.isNotBlank() && !n.equals(it.displayName, ignoreCase = true) }
                        if (inst != null) "$inst • ${AccountOwnershipDisplay.maskedIdentifier(it.account)}"
                        else "${AccountOwnershipDisplay.instrumentTypeLabel(it.account.instrumentType)} • ${AccountOwnershipDisplay.maskedIdentifier(it.account)}"
                    } ?: "Account overview",
                    onBackClick = onNavigateBack,
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding(),
                    horizontalPadding = 16.dp
                )
            }
        }
    ) { innerPadding ->
        when (val state = summaryState) {
            AccountSummaryUiState.Loading -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        CircularProgressIndicator(
                            color = ArcColors.Primary,
                            modifier = Modifier
                                .size(32.dp)
                                .semantics { contentDescription = "Loading account details" }
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Loading account...",
                            fontSize = 13.5.sp,
                            color = ArcColors.TextSecondary
                        )
                    }
                }
            }

            AccountSummaryUiState.Unavailable -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = ArcShapes.Card,
                        colors = CardDefaults.cardColors(containerColor = ArcColors.CardBackground),
                        border = BorderStroke(1.dp, ArcColors.Border)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.ErrorOutline,
                                contentDescription = null,
                                tint = ArcColors.TextMuted,
                                modifier = Modifier.size(36.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = AccountOwnershipDisplay.ACCOUNT_UNAVAILABLE_MESSAGE,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = ArcColors.TextPrimary,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "It may have been removed, merged, or rejected. Existing transactions remain safe.",
                                fontSize = 12.5.sp,
                                color = ArcColors.TextSecondary,
                                textAlign = TextAlign.Center,
                                lineHeight = 18.sp
                            )
                            Spacer(modifier = Modifier.height(18.dp))
                            Button(
                                onClick = onNavigateBack,
                                colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("Back to Manage Accounts", color = Color.White, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            is AccountSummaryUiState.Loaded -> {
                val summary = state.summary
                val recentLinked = remember(linkedTransactions) { linkedTransactions.take(5) }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 36.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Section A — Account Identity Header Card
                    item(key = "header_identity") {
                        AccountIdentityHeaderCard(summary = summary)
                    }

                    // Section E (Elevated above the fold when conflicts/unresolved exist!)
                    if (summary.conflicts.isNotEmpty() || summary.unresolvedTransactionCount > 0) {
                        item(key = "health_section_priority") {
                            AccountHealthCard(
                                summary = summary,
                                onNavigateToUnresolved = onNavigateToUnresolved,
                                onNavigateToSmsImport = onNavigateToSmsImport
                            )
                        }
                    }

                    // Section B — Account Balance Card
                    item(key = "balance_section") {
                        AccountBalanceDetailCard(
                            summary = summary,
                            observationCount = observations.size,
                            onReconcileBalance = { showManualBalanceSheet = true }
                        )
                    }

                    // Section C — Financial Activity Summary (Period-scoped vs All-Time)
                    item(key = "activity_section") {
                        AccountActivityCard(
                            summary = summary,
                            selectedPeriod = selectedPeriod,
                            onPeriodChange = { selectedPeriod = it }
                        )
                    }

                    // Section E (Balance-only hints kept below activity to avoid pushing core metrics down)
                    if (summary.conflicts.isEmpty() &&
                        summary.unresolvedTransactionCount == 0 &&
                        (!summary.isBalanceKnown || summary.isBalanceStale)
                    ) {
                        item(key = "health_section") {
                            AccountHealthCard(
                                summary = summary,
                                onNavigateToUnresolved = onNavigateToUnresolved,
                                onNavigateToSmsImport = onNavigateToSmsImport
                            )
                        }
                    }

                    // Section D — Recent Linked Transactions
                    item(key = "recent_tx_header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp)
                                .semantics { heading() },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Recent Transactions",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Bold,
                                color = ArcColors.TextPrimary
                            )
                            Text(
                                text = "${linkedTransactions.size} all-time",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = ArcColors.TextMuted
                            )
                        }
                    }

                    if (recentLinked.isEmpty()) {
                        item(key = "recent_tx_empty") {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = ArcShapes.CardMedium,
                                color = ArcColors.CardBackground,
                                border = BorderStroke(1.dp, ArcColors.Border)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(20.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Outlined.ReceiptLong,
                                        contentDescription = null,
                                        tint = ArcColors.TextMuted,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Text(
                                        text = AccountOwnershipDisplay.NO_LINKED_TRANSACTIONS,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = ArcColors.TextPrimary,
                                        textAlign = TextAlign.Center
                                    )
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "Transactions linked to this account will appear here.",
                                        fontSize = 12.sp,
                                        color = ArcColors.TextSecondary,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    } else {
                        items(recentLinked, key = { it.id }) { exp ->
                            AccountDetailTransactionRow(
                                expense = exp,
                                onClick = {
                                    if (onTransactionClick != null) {
                                        onTransactionClick(exp)
                                    } else {
                                        onViewAllTransactions(accountId)
                                    }
                                }
                            )
                        }
                    }

                    // Section F — Safe Existing Actions
                    item(key = "actions_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { onViewAllTransactions(accountId) },
                                colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.ReceiptLong,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "View All Transactions (${linkedTransactions.size})",
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                            }

                            OutlinedButton(
                                onClick = { showManualBalanceSheet = true },
                                border = BorderStroke(1.dp, ArcColors.Primary),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.EditNote,
                                    contentDescription = null,
                                    tint = ArcColors.Primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = if (summary.isBalanceKnown) "Correct Balance / Reconcile" else "Set Opening Balance",
                                    color = ArcColors.Primary,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showManualBalanceSheet && loadedSummary != null) {
        ManualBalanceSheet(
            summary = loadedSummary,
            observationCount = observations.size,
            accountBalanceDao = database.accountBalanceDao(),
            onSaved = { obsType ->
                showManualBalanceSheet = false
                scope.launch {
                    snackbarHostState.showSnackbar(
                        "Saved ${obsType.name.replace('_', ' ').lowercase(Locale.US)} without affecting income/spending"
                    )
                }
            },
            onDismiss = { showManualBalanceSheet = false }
        )
    }
}

private sealed interface AccountSummaryUiState {
    data object Loading : AccountSummaryUiState
    data object Unavailable : AccountSummaryUiState
    data class Loaded(val summary: AccountOwnershipSummary) : AccountSummaryUiState
}

@Composable
private fun AccountIdentityHeaderCard(summary: AccountOwnershipSummary) {
    val account = summary.account
    val icon = when (account.instrumentType) {
        InstrumentType.CARD -> Icons.Outlined.CreditCard
        InstrumentType.WALLET -> Icons.Outlined.AccountBalanceWallet
        InstrumentType.CASH -> Icons.Outlined.Payments
        else -> Icons.Outlined.AccountBalance
    }
    val hasCustomName = !summary.metadata?.displayName.isNullOrBlank() &&
        !account.institutionName.isNullOrBlank() &&
        !summary.metadata!!.displayName.equals(account.institutionName, ignoreCase = true)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = ArcShapes.Card,
        colors = CardDefaults.cardColors(containerColor = ArcColors.CardBackground),
        border = BorderStroke(1.dp, ArcColors.Border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ArcColors.PrimaryLight),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = AccountOwnershipDisplay.instrumentTypeLabel(account.instrumentType),
                        tint = ArcColors.Primary,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = summary.displayName,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = ArcColors.TextPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (hasCustomName) {
                        Text(
                            text = account.institutionName ?: "",
                            fontSize = 12.5.sp,
                            color = ArcColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${AccountOwnershipDisplay.instrumentTypeLabel(account.instrumentType)} • ${AccountOwnershipDisplay.maskedIdentifier(account)}",
                        fontSize = 12.sp,
                        color = ArcColors.TextMuted
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
        }
    }
}

@Composable
private fun AccountBalanceDetailCard(
    summary: AccountOwnershipSummary,
    observationCount: Int,
    onReconcileBalance: () -> Unit
) {
    val balanceLabel = if (summary.isCreditCard) "Outstanding Balance" else "Latest Reliable Balance"
    val balanceText = AccountOwnershipDisplay.balanceDisplayText(summary)
    val asOfText = AccountOwnershipDisplay.formatAsOfLabel(summary.balanceAsOfMillis)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = ArcShapes.Card,
        colors = CardDefaults.cardColors(containerColor = ArcColors.CardBackground),
        border = BorderStroke(1.dp, ArcColors.Border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = balanceLabel.uppercase(Locale.US),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.6.sp,
                color = ArcColors.TextMuted,
                modifier = Modifier.semantics { heading() }
            )

            Text(
                text = balanceText,
                fontSize = if (summary.isBalanceKnown) 26.sp else 20.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = if (summary.isBalanceKnown) FontFamily.Monospace else FontFamily.Default,
                color = if (summary.isBalanceKnown) ArcColors.TextPrimary else ArcColors.TextSecondary
            )

            if (summary.isConfirmedZeroBalance) {
                Text(
                    text = "Confirmed zero balance",
                    fontSize = 12.sp,
                    color = ArcColors.Success,
                    fontWeight = FontWeight.Medium
                )
            } else if (!summary.isBalanceKnown) {
                Text(
                    text = "No verified bank statement or manual balance recorded yet. Movement totals are never treated as a balance.",
                    fontSize = 12.sp,
                    color = ArcColors.TextSecondary,
                    lineHeight = 16.5.sp
                )
            }

            HorizontalDivider(color = ArcColors.Border, thickness = 1.dp)

            KeyValueRow(
                label = "Source",
                value = AccountOwnershipDisplay.balanceSourceLabel(summary.balanceSource)
            )
            if (asOfText != null) {
                KeyValueRow(label = "As of", value = asOfText)
            }
            KeyValueRow(label = "Saved snapshots", value = "$observationCount")

            if (summary.discrepancyPaise != null && summary.discrepancyPaise != 0L) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = ArcColors.WarningContainer,
                    border = BorderStroke(1.dp, ArcColors.WarningBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = ArcColors.Warning,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Discrepancy: ${FinancialMoney.formatPaise(summary.discrepancyPaise, showPlusSign = true)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ArcColors.Warning
                        )
                    }
                }
            }

            // Credit card distinct fields — NEVER mixed with liquid bank balances!
            if (summary.isCreditCard) {
                HorizontalDivider(color = ArcColors.Border, thickness = 1.dp)
                Text(
                    text = "CREDIT CARD DETAILS",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = ArcColors.TextMuted,
                    letterSpacing = 0.5.sp
                )
                KeyValueRow(
                    label = "Available credit",
                    value = summary.availableCreditPaise?.let { FinancialMoney.formatPaise(it) } ?: "Unavailable"
                )
                KeyValueRow(
                    label = "Total credit limit",
                    value = summary.creditLimitPaise?.let { FinancialMoney.formatPaise(it) } ?: "Unavailable"
                )
                if (summary.statementAmountPaise != null) {
                    KeyValueRow(label = "Statement amount", value = FinancialMoney.formatPaise(summary.statementAmountPaise))
                }
                if (summary.minimumDuePaise != null) {
                    KeyValueRow(label = "Minimum due", value = FinancialMoney.formatPaise(summary.minimumDuePaise))
                }
            }

            OutlinedButton(
                onClick = onReconcileBalance,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, ArcColors.Border),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Text(
                    text = if (summary.isBalanceKnown) "Update Manual Balance" else "Enter Opening Balance",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ArcColors.Primary
                )
            }
        }
    }
}

@Composable
private fun AccountActivityCard(
    summary: AccountOwnershipSummary,
    selectedPeriod: AccountActivityPeriod,
    onPeriodChange: (AccountActivityPeriod) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = ArcShapes.Card,
        colors = CardDefaults.cardColors(containerColor = ArcColors.CardBackground),
        border = BorderStroke(1.dp, ArcColors.Border)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "FINANCIAL ACTIVITY",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                    color = ArcColors.TextMuted,
                    modifier = Modifier.semantics { heading() }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                AccountActivityPeriod.entries.forEach { period ->
                    val selected = period == selectedPeriod
                    Surface(
                        onClick = { onPeriodChange(period) },
                        shape = CircleShape,
                        color = if (selected) ArcColors.FilterChipSelectedBg else ArcColors.FilterChipBg,
                        border = BorderStroke(1.dp, if (selected) ArcColors.FilterChipSelectedBg else ArcColors.Border),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(
                                text = period.label,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selected) ArcColors.FilterChipSelectedText else ArcColors.TextPrimary
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricBox(
                    label = "Inflow (${selectedPeriod.label})",
                    value = FinancialMoney.formatPaise(summary.totalInflowPaise, showPlusSign = summary.totalInflowPaise > 0L),
                    valueColor = ArcColors.Credit,
                    modifier = Modifier.weight(1f)
                )
                MetricBox(
                    label = "Outflow (${selectedPeriod.label})",
                    value = FinancialMoney.formatPaise(summary.totalOutflowPaise),
                    valueColor = ArcColors.TextPrimary,
                    modifier = Modifier.weight(1f)
                )
            }

            HorizontalDivider(color = ArcColors.Border, thickness = 1.dp)

            KeyValueRow(
                label = "Net movement (${selectedPeriod.label})",
                value = FinancialMoney.formatPaise(summary.netMovementPaise, showPlusSign = summary.netMovementPaise > 0L),
                valueColor = when {
                    summary.netMovementPaise > 0L -> ArcColors.Credit
                    summary.netMovementPaise < 0L -> ArcColors.DebitDanger
                    else -> ArcColors.TextPrimary
                },
                monospace = true,
                bold = true
            )
            KeyValueRow(label = "Completed (${selectedPeriod.label})", value = "${summary.completedTransactionCount}")
            KeyValueRow(label = "Pending (${selectedPeriod.label})", value = "${summary.pendingTransactionCount}")
            if (summary.refundsPaise > 0L) {
                KeyValueRow(label = "Refunds (${selectedPeriod.label})", value = FinancialMoney.formatPaise(summary.refundsPaise))
            }
            KeyValueRow(label = "All-time linked transactions", value = "${summary.allTimeLinkedTransactionCount}")

            if (summary.linkedTransactionCount == 0) {
                Text(
                    text = "No transactions recorded for ${selectedPeriod.label.lowercase(Locale.US)}.",
                    fontSize = 12.sp,
                    color = ArcColors.TextMuted
                )
            }
        }
    }
}

@Composable
private fun AccountHealthCard(
    summary: AccountOwnershipSummary,
    onNavigateToUnresolved: () -> Unit,
    onNavigateToSmsImport: (() -> Unit)?
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = ArcShapes.Card,
        colors = CardDefaults.cardColors(containerColor = ArcColors.WarningContainer),
        border = BorderStroke(1.dp, ArcColors.WarningBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = ArcColors.Warning,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = "Account Health",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = ArcColors.Warning
                )
            }

            summary.conflicts.forEach { conflict ->
                Text(
                    text = "• ${conflict.explanation}",
                    fontSize = 12.sp,
                    color = ArcColors.TextPrimary,
                    lineHeight = 17.sp
                )
            }

            if (summary.unresolvedTransactionCount > 0) {
                Text(
                    text = "• ${summary.unresolvedTransactionCount} transaction(s) linked here still need review.",
                    fontSize = 12.sp,
                    color = ArcColors.TextPrimary
                )
            }
            if (!summary.isBalanceKnown) {
                Text(
                    text = "• Balance unavailable — enter an opening balance or import alerts containing balance text.",
                    fontSize = 12.sp,
                    color = ArcColors.TextPrimary
                )
            } else if (summary.isBalanceStale) {
                Text(
                    text = "• Balance may be stale (last updated ${AccountOwnershipDisplay.formatShortDate(summary.balanceAsOfMillis) ?: "earlier"}).",
                    fontSize = 12.sp,
                    color = ArcColors.TextPrimary
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (summary.unresolvedTransactionCount > 0 || summary.conflicts.isNotEmpty()) {
                    OutlinedButton(
                        onClick = onNavigateToUnresolved,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ArcColors.WarningBorder),
                        modifier = Modifier.heightIn(min = 42.dp)
                    ) {
                        Text("Open Review", color = ArcColors.Warning, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (onNavigateToSmsImport != null && !summary.isBalanceKnown) {
                    OutlinedButton(
                        onClick = onNavigateToSmsImport,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ArcColors.Border),
                        modifier = Modifier.heightIn(min = 42.dp)
                    ) {
                        Icon(Icons.Outlined.Sms, contentDescription = null, tint = ArcColors.TextPrimary, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Import SMS", color = ArcColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun AccountDetailTransactionRow(
    expense: Expense,
    onClick: () -> Unit
) {
    val isCredit = expense.type.equals("Credit", ignoreCase = true)
    val dateText = remember(expense.dateMillis) {
        SimpleDateFormat("dd MMM, hh:mm a", Locale.US).format(Date(expense.dateMillis))
    }
    val amountText = FinancialMoney.formatAmount(expense.amount, showPlusSign = isCredit).let {
        if (isCredit) it else "-$it"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = ArcShapes.CardMedium,
        color = ArcColors.CardBackground,
        border = BorderStroke(1.dp, ArcColors.Border)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = expense.merchant.ifBlank { "Unknown merchant" },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = ArcColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = buildString {
                        append(dateText)
                        expense.tag?.takeIf { it.isNotBlank() }?.let { append(" • $it") }
                        if (expense.isPending) append(" • Pending")
                    },
                    fontSize = 11.5.sp,
                    color = if (expense.isPending) ArcColors.Warning else ArcColors.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Text(
                text = amountText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = if (isCredit) ArcColors.Credit else ArcColors.TextPrimary
            )

            Spacer(modifier = Modifier.width(4.dp))

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = ArcColors.TextMuted,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun MetricBox(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = ArcShapes.InnerBox,
        color = ArcColors.SurfaceHighlight,
        border = BorderStroke(1.dp, ArcColors.Border)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(text = label, fontSize = 11.sp, color = ArcColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = value,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = valueColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun KeyValueRow(
    label: String,
    value: String,
    highlight: Boolean = false,
    valueColor: Color = if (highlight) ArcColors.Primary else ArcColors.TextPrimary,
    monospace: Boolean = highlight,
    bold: Boolean = highlight
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            color = ArcColors.TextSecondary,
            modifier = Modifier.weight(1f, fill = false)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            fontSize = 12.5.sp,
            fontWeight = if (bold) FontWeight.Bold else FontWeight.SemiBold,
            fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
