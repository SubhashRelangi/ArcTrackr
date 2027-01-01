package com.subhashrelangi.arctrackr.ui

import androidx.compose.foundation.verticalScroll
import com.subhashrelangi.arctrackr.ui.core.ArcConfirmationBottomSheet
import com.subhashrelangi.arctrackr.ui.core.ArcModalBottomSheet
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import com.subhashrelangi.arctrackr.engine.account.WalletProviderRegistry
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.CallMerge
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.window.Dialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.data.AccountSource
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.KnownFinancialAccount
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.account.IdentityConfidence
import com.subhashrelangi.arctrackr.engine.account.InstrumentType
import com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository
import com.subhashrelangi.arctrackr.ui.core.ArcTrackrHeader
import com.subhashrelangi.arctrackr.ui.review.ArcColors
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private val slateTitle: Color
    @Composable @ReadOnlyComposable get() = ArcColors.TextPrimary

private val slateSub: Color
    @Composable @ReadOnlyComposable get() = ArcColors.TextMuted

private val cardBorder: Color
    @Composable @ReadOnlyComposable get() = ArcColors.Border

private val lightBg: Color
    @Composable @ReadOnlyComposable get() = ArcColors.Background

private val cardBg: Color
    @Composable @ReadOnlyComposable get() = ArcColors.CardBackground

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FinancialAccountsScreen(
    onNavigateBack: () -> Unit,
    onNavigateToUnresolved: () -> Unit,
    onNavigateToSmsImport: (() -> Unit)? = null,
    onViewAccountTransactions: (String) -> Unit = {},
    manager: AccountReconciliationManager? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val database = remember { AppDatabase.getDatabase(context) }
    val settingsRepo = remember { MonitoringSettingsRepository.getInstance(context) }
    val isDemoMode = remember { settingsRepo.isDemoMode() }

    val reconciliationManager = remember {
        manager ?: run {
            val repo = KnownFinancialAccountRepository(
                database.knownFinancialAccountDao(),
                database.rejectedFinancialAccountDao()
            )
            AccountReconciliationManager(database.expenseDao(), repo, database)
        }
    }

    val dbAccounts by reconciliationManager.getAllKnownAccountsFlow().collectAsState(initial = emptyList())
    val rejectedAccounts by reconciliationManager.getAllRejectedAccountsFlow().collectAsState(initial = emptyList())
    var rejectedToRestore by remember { mutableStateOf<com.subhashrelangi.arctrackr.data.RejectedFinancialAccount?>(null) }
    var showRejectedSection by remember { mutableStateOf(false) }
    val unresolvedExpenses by reconciliationManager.getUnresolvedTransactionsFlow().collectAsState(initial = emptyList())
    val allExpenses by database.expenseDao().getAllExpenses().collectAsState(initial = emptyList())
    val allObservations by database.accountBalanceDao().getAllObservationsFlow().collectAsState(initial = emptyList())
    val allAccountMetadata by database.accountBalanceDao().getAllMetadataFlow().collectAsState(initial = emptyList())
    val metadataByAccount = remember(allAccountMetadata) { allAccountMetadata.associateBy { it.accountId } }
    var accountForBalanceEdit by remember { mutableStateOf<KnownFinancialAccount?>(null) }

    val rejectedSuffixes = remember(rejectedAccounts) {
        rejectedAccounts.mapNotNull { it.accountSuffix.trim().takeIf { s -> s.isNotBlank() } }.toSet()
    }
    val uniqueSuffixMap = remember(dbAccounts, rejectedSuffixes) {
        dbAccounts.filter { it.accountSuffix.isNotBlank() && it.accountSuffix.trim() !in rejectedSuffixes }
            .groupBy { it.accountSuffix.trim() }
            .filterValues { it.size == 1 }
            .mapValues { it.value.single().id }
    }

    // Compute live linked transaction counts (using unique suffix fallback matching Home — FIN-012)
    val accountTxnCounts: Map<String, Int> = remember(allExpenses, uniqueSuffixMap) {
        val countMap = mutableMapOf<String, Int>()
        for (expense in allExpenses) {
            val accId = expense.accountId?.takeIf { it.isNotBlank() }
                ?: expense.accountSuffix?.trim()?.let { uniqueSuffixMap[it] }
            if (!accId.isNullOrBlank()) {
                countMap[accId] = (countMap[accId] ?: 0) + 1
            }
        }
        countMap
    }

    // Authoritative external movement flows per account (exact paise, excludes pending/internal/Unknown — FIN-012)
    val currentMonthBounds = remember {
        com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.boundsFor(
            com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod.CURRENT_MONTH
        )
    }
    val accountSummaries = remember(dbAccounts, allExpenses, uniqueSuffixMap, currentMonthBounds) {
        dbAccounts.associate { acct ->
            acct.id to com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine.accountMovement(
                expenses = allExpenses,
                accountId = acct.id,
                bounds = currentMonthBounds,
                uniqueSuffixToAccountId = uniqueSuffixMap
            )
        }
    }

    val accountOutflows: Map<String, Double> = remember(accountSummaries) {
        accountSummaries.mapValues { java.math.BigDecimal.valueOf(it.value.externalOutPaise, 2).toDouble() }
    }

    val accountInflows: Map<String, Double> = remember(accountSummaries) {
        accountSummaries.mapValues { java.math.BigDecimal.valueOf(it.value.externalInPaise, 2).toDouble() }
    }

    // Reference accounts fallback only for Demo Mode
    val referenceFallbackAccounts = remember {
        listOf(
            KnownFinancialAccount(
                id = "hdfc_card_4821",
                institutionId = "hdfc",
                institutionName = "HDFC Bank",
                accountSuffix = "4821",
                instrumentType = InstrumentType.CARD,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.HISTORICAL_SMS
            ),
            KnownFinancialAccount(
                id = "icici_bank_1092",
                institutionId = "icici",
                institutionName = "ICICI Bank",
                accountSuffix = "1092",
                instrumentType = InstrumentType.BANK_ACCOUNT,
                confidence = IdentityConfidence.HIGH,
                source = AccountSource.LIVE_NOTIFICATION
            ),
            KnownFinancialAccount(
                id = "sbi_card_7734",
                institutionId = "sbi",
                institutionName = "SBI",
                accountSuffix = "7734",
                instrumentType = InstrumentType.CARD,
                confidence = IdentityConfidence.MEDIUM,
                source = AccountSource.OTHER
            )
        )
    }

    var isReordered by remember { mutableStateOf(false) }

    // When NOT in demo mode, strictly show real accounts from database
    val accounts = remember(dbAccounts, isReordered, isDemoMode) {
        val baseList = when {
            dbAccounts.isNotEmpty() -> dbAccounts
            isDemoMode -> referenceFallbackAccounts
            else -> emptyList()
        }
        if (isReordered) {
            baseList.sortedByDescending { accountTxnCounts[it.id] ?: 0 }
        } else {
            baseList
        }
    }

    // Initially, do NOT select any bank until user taps one
    var selectedAccountId by remember { mutableStateOf<String?>(null) }

    val activeInspectorAccount = remember(selectedAccountId, accounts) {
        accounts.firstOrNull { it.id == selectedAccountId }
    }

    var accountToDelete by remember { mutableStateOf<KnownFinancialAccount?>(null) }
    var accountToMerge by remember { mutableStateOf<KnownFinancialAccount?>(null) }
    var showAddAccountDialog by remember { mutableStateOf(false) }

    val pendingTriageCount = unresolvedExpenses.size

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = lightBg,
        topBar = {
            Surface(
                color = lightBg,
                shadowElevation = 0.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(lightBg)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(lightBg)
                        .statusBarsPadding()
                ) {
                    ArcTrackrHeader(
                        title = "Financial Accounts",
                        subtitle = "Discovered Cards & Bank Accounts",
                        onBackClick = onNavigateBack,
                        modifier = Modifier.fillMaxWidth(),
                        horizontalPadding = 16.dp,
                        actions = {
                            // Circular "+" button to manually add account
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(cardBg)
                                    .border(BorderStroke(1.dp, cardBorder), CircleShape)
                                    .clickable { showAddAccountDialog = true },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Add,
                                    contentDescription = "Add Account Manually",
                                    tint = slateTitle,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    )
                }
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 48.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Triage Banner (Only when pending transactions exist!)
            if (pendingTriageCount > 0) {
                item(key = "triage_banner_active") {
                    val triageBg = if (ArcColors.isDark) ArcColors.WarningAmberBg else Color(0xFFFEF3C7)
                    val triageBorder = if (ArcColors.isDark) ArcColors.WarningAmberBorder else Color(0xFFFDE68A)
                    val triageIconBg = if (ArcColors.isDark) ArcColors.SurfaceElevated else Color(0xFFFDE68A)
                    val triageAccent = if (ArcColors.isDark) Color(0xFFFBBF24) else Color(0xFF92400E)
                    val triageSubText = if (ArcColors.isDark) ArcColors.TextSecondary else Color(0xFF78350F)
                    val triageButtonBg = if (ArcColors.isDark) ArcColors.SurfaceHighlight else Color.White

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onNavigateToUnresolved() },
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = triageBg),
                        border = BorderStroke(1.dp, triageBorder),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(triageIconBg),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Schedule,
                                    contentDescription = "Triage",
                                    tint = triageAccent,
                                    modifier = Modifier.size(22.dp)
                                )
                            }

                            Spacer(modifier = Modifier.width(14.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "TRIAGE REQUIRED • $pendingTriageCount Pending",
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = triageAccent
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "$pendingTriageCount transaction(s) waiting for account assignment",
                                    fontSize = 12.sp,
                                    color = triageSubText,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Spacer(modifier = Modifier.width(8.dp))

                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(triageButtonBg)
                                    .border(BorderStroke(1.dp, triageBorder), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = "Open Triage",
                                    tint = triageAccent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            } else if (accounts.isNotEmpty()) {
                // Calm reassurance banner when everything is 100% reconciled
                item(key = "reconciled_status_banner") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onNavigateToUnresolved() },
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = cardBg),
                        border = BorderStroke(1.dp, cardBorder),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CheckCircle,
                                contentDescription = "Synced",
                                tint = ArcColors.Primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "All transactions reconciled to known accounts",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = slateSub,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = null,
                                tint = slateSub,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }

            // 2. Active Inspector Section (PLACED AT THE TOP!)
            item(key = "active_inspector_section") {
                if (activeInspectorAccount != null) {
                    val activeTxnCount = getTxnCount(activeInspectorAccount, accountTxnCounts[activeInspectorAccount.id], isDemoMode)
                    val activeOutflow = accountOutflows[activeInspectorAccount.id] ?: 0.0
                    val activeInflow = accountInflows[activeInspectorAccount.id] ?: 0.0
                    val activeBalance = remember(activeInspectorAccount, allObservations, allExpenses, metadataByAccount, uniqueSuffixMap) {
                        com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine.computeAccountBalance(
                            account = activeInspectorAccount,
                            allObservations = allObservations,
                            allExpenses = allExpenses,
                            metadata = metadataByAccount[activeInspectorAccount.id],
                            uniqueSuffixToAccountId = uniqueSuffixMap
                        )
                    }
                    val activeObsCount = remember(activeInspectorAccount, allObservations) {
                        allObservations.count { it.accountId == activeInspectorAccount.id }
                    }

                    ActiveInspectorThemedCard(
                        account = activeInspectorAccount,
                        txnCount = activeTxnCount,
                        outflow = activeOutflow,
                        inflow = activeInflow,
                        computedBalance = activeBalance,
                        observationCount = activeObsCount,
                        onSetBalance = { accountForBalanceEdit = activeInspectorAccount },
                        onDeselect = { selectedAccountId = null },
                        onViewTransactions = { onViewAccountTransactions(activeInspectorAccount.id) },
                        onMergeAccount = { accountToMerge = activeInspectorAccount },
                        onDeleteAccount = { accountToDelete = activeInspectorAccount }
                    )
                } else {
                    EmptyInspectorPromptCard()
                }
            }

            // 3. Discovered Accounts Section Header
            item(key = "accounts_section_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Discovered Accounts",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = slateTitle
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(ArcColors.SurfaceHighlight)
                                .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(999.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "${accounts.size} Linked",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = slateSub
                            )
                        }
                    }

                    // "⇅ Reorder" Action
                    if (accounts.size > 1) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    isReordered = !isReordered
                                    scope.launch {
                                        snackbarHostState.showSnackbar(
                                            if (isReordered) "Sorted by transaction volume" else "Default registry order"
                                        )
                                    }
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.SwapVert,
                                contentDescription = "Reorder",
                                tint = slateSub,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text(
                                text = "Reorder",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                color = slateSub
                            )
                        }
                    }
                }
            }

            // 4. Accounts List Cards OR Empty State (if no real accounts yet)
            if (accounts.isNotEmpty()) {
                items(accounts, key = { it.id }) { account ->
                    val isSelected = account.id == selectedAccountId
                    val txnCount = getTxnCount(account, accountTxnCounts[account.id], isDemoMode)
                    val outflow = accountOutflows[account.id] ?: 0.0
                    val inflow = accountInflows[account.id] ?: 0.0

                    FinancialAccountThemedCard(
                        account = account,
                        txnCount = txnCount,
                        outflow = outflow,
                        inflow = inflow,
                        isSelected = isSelected,
                        onClick = {
                            selectedAccountId = if (selectedAccountId == account.id) null else account.id
                        }
                    )
                }
            } else {
                item(key = "empty_accounts_state") {
                    EmptyAccountsDiscoveryCard(
                        onNavigateToSmsImport = onNavigateToSmsImport,
                        onAddAccount = { showAddAccountDialog = true }
                    )
                }
            }

            // 5. "⊕ Link New Account Manually" Button (Scrollable action)
            item(key = "btn_link_manual_account") {
                Surface(
                    onClick = { showAddAccountDialog = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                    color = cardBg,
                    border = BorderStroke(1.2.dp, Color(0xFF10B981))
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AddCircleOutline,
                            contentDescription = "Link",
                            tint = Color(0xFF059669),
                            modifier = Modifier.size(19.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Link New Account Manually",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF059669)
                        )
                    }
                }
            }

            // 5b. Rejected Accounts (Only shown when explicit rejections exist — Phase 1.10.2 Batch 2)
            if (rejectedAccounts.isNotEmpty() && !isDemoMode) {
                item(key = "rejected_accounts_section") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = cardBg),
                        border = BorderStroke(1.dp, cardBorder),
                        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { showRejectedSection = !showRejectedSection },
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Rejected Accounts (${rejectedAccounts.size})",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = slateTitle
                                )
                                Text(
                                    text = if (showRejectedSection) "Hide" else "Manage",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = ArcColors.Primary
                                )
                            }
                            if (showRejectedSection) {
                                Text(
                                    text = "These identities will not be auto-registered or auto-linked. Restore any account to track it again.",
                                    fontSize = 11.5.sp,
                                    color = slateSub
                                )
                                rejectedAccounts.forEach { rej ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        val label = rej.displayLabel?.takeIf { it.isNotBlank() }
                                            ?: rej.institutionId?.uppercase()
                                            ?: "Account"
                                        val suffixText = if (rej.accountSuffix.isNotBlank()) " ••••${rej.accountSuffix}" else ""
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "$label$suffixText",
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = slateTitle
                                            )
                                            Text(
                                                text = rej.instrumentType.name.replace('_', ' '),
                                                fontSize = 11.sp,
                                                color = slateSub
                                            )
                                        }
                                        TextButton(onClick = { rejectedToRestore = rej }) {
                                            Text("Restore", fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 6. Security & Privacy Footer
            item(key = "privacy_footer") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 8.dp)
                ) {
                    Text(
                        text = "ArcTrackr operates offline  •  Transaction signatures remain local",
                        fontSize = 11.5.sp,
                        color = Color(0xFF94A3B8),
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.navigationBarsPadding().height(60.dp))
                }
            }
        }
    }

    // Manual Opening / Balance Correction Dialog (Phase 1.9 Batch 2.1 — Fix 7)
    accountForBalanceEdit?.let { targetAccount ->
        val existingObs = remember(targetAccount.id, allObservations) {
            allObservations.filter { it.accountId == targetAccount.id }
        }
        val currentComputed = remember(targetAccount, allObservations, allExpenses, metadataByAccount, uniqueSuffixMap) {
            com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine.computeAccountBalance(
                account = targetAccount,
                allObservations = allObservations,
                allExpenses = allExpenses,
                metadata = metadataByAccount[targetAccount.id],
                uniqueSuffixToAccountId = uniqueSuffixMap
            )
        }
        var balanceInput by remember(targetAccount.id) { mutableStateOf("") }
        var noteInput by remember(targetAccount.id) { mutableStateOf("") }
        var isOpening by remember(targetAccount.id, existingObs.isEmpty()) { mutableStateOf(existingObs.isEmpty()) }
        var inputError by remember(targetAccount.id) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { accountForBalanceEdit = null },
            title = {
                Text(
                    text = if (isOpening) "Set Opening Balance" else "Correct Account Balance",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (currentComputed.isKnown) {
                            val rel = com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine.formatReliabilityLabel(currentComputed.reliability)
                            "Current: ${com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(currentComputed.balancePaise!!)} ($rel)"
                        } else {
                            "Current: Unknown (no reliable observation yet)"
                        },
                        fontSize = 12.5.sp,
                        color = ArcColors.TextSecondary
                    )
                    if (currentComputed.discrepancyPaise != null && currentComputed.discrepancyPaise != 0L) {
                        Text(
                            text = "Discrepancy detected: ${com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(currentComputed.discrepancyPaise, showPlusSign = true)}",
                            fontSize = 12.sp,
                            color = Color(0xFFD97706),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = isOpening,
                            onClick = { isOpening = true },
                            label = { Text("Opening") }
                        )
                        FilterChip(
                            selected = !isOpening,
                            onClick = { isOpening = false },
                            label = { Text("Correction") }
                        )
                    }
                    OutlinedTextField(
                        value = balanceInput,
                        onValueChange = {
                            balanceInput = it
                            inputError = null
                        },
                        label = {
                            Text(if (currentComputed.isCreditCard) "Outstanding balance (₹)" else "Balance amount (₹)")
                        },
                        singleLine = true,
                        isError = inputError != null,
                        supportingText = inputError?.let { msg -> { Text(msg) } }
                    )
                    OutlinedTextField(
                        value = noteInput,
                        onValueChange = { noteInput = it },
                        label = { Text("Reason / note (optional)") },
                        singleLine = true
                    )
                    Text(
                        text = "Manual adjustments never create income, expenses, or budget usage. History entries: ${existingObs.size}",
                        fontSize = 11.sp,
                        color = ArcColors.TextSecondary
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cleaned = balanceInput.trim().replace(",", "")
                        val parsed = try {
                            java.math.BigDecimal(cleaned).movePointRight(2).longValueExact()
                        } catch (_: Exception) {
                            null
                        }
                        if (parsed == null) {
                            inputError = "Enter a valid INR amount (up to 2 decimals)"
                            return@TextButton
                        }
                        val now = System.currentTimeMillis()
                        val obsType = if (isOpening) {
                            com.subhashrelangi.arctrackr.data.BalanceObservationType.MANUAL_OPENING
                        } else {
                            com.subhashrelangi.arctrackr.data.BalanceObservationType.MANUAL_CORRECTION
                        }
                        val obs = com.subhashrelangi.arctrackr.data.AccountBalanceObservation(
                            id = java.util.UUID.randomUUID().toString(),
                            accountId = targetAccount.id,
                            amountMinor = parsed,
                            balanceType = obsType.name,
                            reliability = com.subhashrelangi.arctrackr.data.BalanceReliabilityState.MANUAL.name,
                            source = "USER_MANUAL",
                            sourceKey = null,
                            transactionId = null,
                            effectiveAtMillis = now,
                            observedAtMillis = now,
                            timestampPrecision = com.subhashrelangi.arctrackr.engine.pipeline.TimestampPrecision.EXPLICIT_DATE_TIME.name,
                            reconciliationState = if (currentComputed.discrepancyPaise != null && currentComputed.discrepancyPaise != 0L) {
                                com.subhashrelangi.arctrackr.data.BalanceReconciliationState.RECONCILED.name
                            } else {
                                com.subhashrelangi.arctrackr.data.BalanceReconciliationState.NONE.name
                            },
                            discrepancyMinor = if (!isOpening && currentComputed.balancePaise != null) {
                                parsed - currentComputed.balancePaise
                            } else null,
                            note = noteInput.trim().ifEmpty { null }
                        )
                        accountForBalanceEdit = null
                        scope.launch(Dispatchers.IO) {
                            try {
                                database.accountBalanceDao().upsertObservation(obs)
                                withContext(Dispatchers.Main) {
                                    snackbarHostState.showSnackbar("Saved ${obsType.name.replace('_', ' ').lowercase()} without affecting income/spending")
                                }
                            } catch (e: Exception) {
                                withContext(Dispatchers.Main) {
                                    snackbarHostState.showSnackbar("Failed to save balance: ${e.message}")
                                }
                            }
                        }
                    }
                ) {
                    Text("Save Balance", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { accountForBalanceEdit = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    // ArcTrackr Bottom Sheet: Delete / Reject Account Confirmation
    accountToDelete?.let { account ->
        val targetTxnCount = getTxnCount(account, accountTxnCounts[account.id], isDemoMode)
        val canExplicitlyReject = !account.institutionId.isNullOrBlank() || account.instrumentType == InstrumentType.CASH
        var rejectPermanently by remember(account.id) { mutableStateOf(false) }

        ArcModalBottomSheet(
            onDismissRequest = { accountToDelete = null },
            title = "Remove ${account.institutionName ?: "Account"}?",
            icon = Icons.Outlined.DeleteOutline,
            iconColor = ArcColors.Danger,
            maxHeight = 420.dp
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (account.accountSuffix.isNotBlank()) {
                        "$targetTxnCount transaction(s) are currently mapped to ••••${account.accountSuffix}. Removing this account keeps all transactions intact and returns them to unassigned triage."
                    } else {
                        "$targetTxnCount transaction(s) are currently mapped to ${account.institutionName ?: "this wallet"}. Removing this account keeps all transactions intact and returns them to unassigned triage."
                    },
                    fontSize = 13.sp,
                    color = slateSub
                )
                if (canExplicitlyReject) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { rejectPermanently = !rejectPermanently },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Checkbox(
                            checked = rejectPermanently,
                            onCheckedChange = { rejectPermanently = it }
                        )
                        Text(
                            text = "Reject incorrect account — do not auto-add or auto-link it again",
                            fontSize = 12.5.sp,
                            color = slateTitle
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = { accountToDelete = null }) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Danger),
                        onClick = {
                            val target = account
                            val shouldReject = rejectPermanently && canExplicitlyReject
                            accountToDelete = null
                            if (selectedAccountId == target.id) {
                                selectedAccountId = null
                            }
                            scope.launch(Dispatchers.IO) {
                                try {
                                    val res = if (shouldReject) {
                                        reconciliationManager.rejectAccount(target.id)
                                    } else {
                                        reconciliationManager.deleteAccount(target.id)
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (res.isSuccess) {
                                            val action = if (shouldReject) "Rejected" else "Removed"
                                            snackbarHostState.showSnackbar("$action ${target.institutionName ?: "account"} (${res.getOrDefault(0)} transactions unlinked)")
                                        } else {
                                            snackbarHostState.showSnackbar("Failed to update account: ${res.exceptionOrNull()?.message ?: "error"}")
                                        }
                                    }
                                } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                        snackbarHostState.showSnackbar("Failed to update account: ${e.message}")
                                    }
                                }
                            }
                        }
                    ) {
                        Text(if (rejectPermanently && canExplicitlyReject) "Reject Account" else "Remove Account", color = Color.White)
                    }
                }
            }
        }
    }

    // ArcTrackr Bottom Sheet: Restore Rejected Account Confirmation
    rejectedToRestore?.let { rejected ->
        val label = rejected.displayLabel?.takeIf { it.isNotBlank() } ?: rejected.institutionId?.uppercase() ?: "Account"
        val suffixDesc = if (rejected.accountSuffix.isNotBlank()) " ••••${rejected.accountSuffix}" else ""
        ArcConfirmationBottomSheet(
            title = "Restore $label$suffixDesc?",
            message = "This removes the rejection preference and adds the account back as user-confirmed. Existing historical transactions will not be automatically reassigned.",
            confirmText = "Restore Account",
            cancelText = "Cancel",
            icon = Icons.Outlined.Restore,
            iconColor = ArcColors.Primary,
            isDestructive = false,
            onConfirm = {
                val target = rejected
                rejectedToRestore = null
                scope.launch(Dispatchers.IO) {
                    val res = reconciliationManager.restoreRejectedAccount(target.id)
                    withContext(Dispatchers.Main) {
                        if (res.isSuccess) {
                            snackbarHostState.showSnackbar("Restored $label$suffixDesc")
                        } else {
                            snackbarHostState.showSnackbar("Failed to restore account: ${res.exceptionOrNull()?.message ?: "error"}")
                        }
                    }
                }
            },
            onDismiss = { rejectedToRestore = null }
        )
    }

    // ArcTrackr Bottom Sheet: Merge Account
    accountToMerge?.let { sourceAccount ->
        var targetSelected by remember { mutableStateOf<KnownFinancialAccount?>(null) }
        val candidates = remember(sourceAccount, accounts) {
            accounts.filter { it.id != sourceAccount.id }
        }

        ArcModalBottomSheet(
            onDismissRequest = { accountToMerge = null },
            title = "Merge Account",
            icon = Icons.AutoMirrored.Outlined.CallMerge,
            iconColor = ArcColors.Primary,
            maxHeight = 480.dp
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = if (sourceAccount.accountSuffix.isNotBlank()) {
                        "Consolidate transactions from ${sourceAccount.institutionName ?: "Source"} ••••${sourceAccount.accountSuffix} into a target account:"
                    } else {
                        "Consolidate transactions from ${sourceAccount.institutionName ?: "Source"} into a target account:"
                    },
                    fontSize = 13.sp,
                    color = slateSub
                )

                if (candidates.isEmpty()) {
                    Text(
                        text = "No other account available to merge into.",
                        fontSize = 12.sp,
                        color = ArcColors.Danger
                    )
                } else {
                    candidates.forEach { candidate ->
                        val isChosen = targetSelected?.id == candidate.id
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { targetSelected = candidate },
                            shape = RoundedCornerShape(12.dp),
                            color = if (isChosen) ArcColors.SurfaceHighlight else cardBg,
                            border = BorderStroke(1.5.dp, if (isChosen) ArcColors.Primary else cardBorder)
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                RadioButton(
                                    selected = isChosen,
                                    onClick = { targetSelected = candidate },
                                    colors = RadioButtonDefaults.colors(selectedColor = ArcColors.Primary)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Column {
                                    Text(
                                        text = if (candidate.accountSuffix.isNotBlank()) {
                                            "${candidate.institutionName ?: "Account"} ••••${candidate.accountSuffix}"
                                        } else {
                                            candidate.institutionName ?: "Wallet"
                                        },
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.5.sp,
                                        color = slateTitle
                                    )
                                    Text(
                                        text = if (candidate.instrumentType == InstrumentType.CARD) "Credit Card" else "Savings Account",
                                        fontSize = 11.5.sp,
                                        color = slateSub
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = { accountToMerge = null },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(44.dp),
                        border = BorderStroke(1.dp, cardBorder)
                    ) {
                        Text("Cancel", color = slateSub)
                    }

                    Button(
                        onClick = {
                            val target = targetSelected
                            if (target != null) {
                                accountToMerge = null
                                if (selectedAccountId == sourceAccount.id) {
                                    selectedAccountId = target.id
                                }
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        val res = reconciliationManager.mergeAccounts(sourceAccount.id, target.id)
                                        withContext(Dispatchers.Main) {
                                            if (res.isSuccess) {
                                                snackbarHostState.showSnackbar("Merged into ${target.institutionName ?: "account"} (${res.getOrDefault(0)} transactions updated)")
                                            } else {
                                                snackbarHostState.showSnackbar("Failed to merge accounts")
                                            }
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            snackbarHostState.showSnackbar("Failed to merge accounts: ${e.message}")
                                        }
                                    }
                                }
                            }
                        },
                        enabled = targetSelected != null,
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) {
                        Text("Confirm Merge", fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }
            }
        }
    }

    // ArcTrackr Styled Dialog: Add Manual Account
    if (showAddAccountDialog) {
        var bankNameInput by remember { mutableStateOf("") }
        var suffixInput by remember { mutableStateOf("") }
        var selectedType by remember { mutableStateOf(InstrumentType.BANK_ACCOUNT) }
        var walletProviderId by remember { mutableStateOf("") }
        var isError by remember { mutableStateOf(false) }

        val installedWallets = remember(context) { WalletProviderRegistry.getInstalledWallets(context) }
        val allWallets = remember { WalletProviderRegistry.getAllSupportedWallets() }
        val displayWallets = if (installedWallets.isNotEmpty()) installedWallets else allWallets

        ArcModalBottomSheet(
            onDismissRequest = { showAddAccountDialog = false },
            title = "Link Financial Account",
            subtitle = "Add account for local reconciliation",
            icon = Icons.Outlined.AddCircleOutline,
            iconColor = ArcColors.Primary,
            maxHeight = 560.dp
        ) {
            val scrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Instrument Type Selector (4 Types: Bank, Card, Wallet, Cash)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Account Category",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = slateTitle
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            listOf(
                                Triple("Bank", InstrumentType.BANK_ACCOUNT, Icons.Outlined.AccountBalance),
                                Triple("Card", InstrumentType.CARD, Icons.Outlined.CreditCard),
                                Triple("Wallet", InstrumentType.WALLET, Icons.Outlined.AccountBalanceWallet),
                                Triple("Cash", InstrumentType.CASH, Icons.Outlined.Payments)
                            ).forEach { (label, type, icon) ->
                                val isTypeSelected = selectedType == type
                                Surface(
                                    onClick = {
                                        selectedType = type
                                        isError = false
                                        if (type == InstrumentType.CASH) {
                                            bankNameInput = "Liquid Cash"
                                        } else if (type == InstrumentType.WALLET && bankNameInput == "Liquid Cash") {
                                            bankNameInput = ""
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(38.dp),
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (isTypeSelected) ArcColors.Primary else ArcColors.SurfaceHighlight,
                                    border = BorderStroke(1.dp, if (isTypeSelected) ArcColors.Primary else cardBorder)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxSize(),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = icon,
                                            contentDescription = null,
                                            tint = if (isTypeSelected) Color.White else slateSub,
                                            modifier = Modifier.size(13.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = label,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (isTypeSelected) Color.White else slateTitle
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Dynamic Fields based on Type
                    when (selectedType) {
                        InstrumentType.WALLET -> {
                            // Suggest installed payment apps as quick chips
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = if (installedWallets.isNotEmpty()) "Installed Payment Apps" else "Supported Wallets",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = slateTitle
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    displayWallets.forEach { provider ->
                                        val isProviderSelected = walletProviderId == provider.id
                                        Surface(
                                            onClick = {
                                                walletProviderId = provider.id
                                                bankNameInput = provider.canonicalName
                                                isError = false
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            color = if (isProviderSelected) ArcColors.PrimaryLight else ArcColors.SurfaceHighlight,
                                            border = BorderStroke(1.dp, if (isProviderSelected) ArcColors.Primary else cardBorder)
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Outlined.AccountBalanceWallet,
                                                    contentDescription = null,
                                                    tint = if (isProviderSelected) ArcColors.Primary else slateSub,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                                Text(
                                                    text = provider.canonicalName.replace(" Wallet", "").replace(" Balance", ""),
                                                    fontSize = 12.sp,
                                                    fontWeight = if (isProviderSelected) FontWeight.Bold else FontWeight.Medium,
                                                    color = if (isProviderSelected) ArcColors.Primary else slateTitle
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Wallet Display Name
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = "Wallet Display Name",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = slateTitle
                                )
                                OutlinedTextField(
                                    value = bankNameInput,
                                    onValueChange = {
                                        bankNameInput = it
                                        if (isError) isError = false
                                    },
                                    placeholder = {
                                        Text("e.g. PhonePe Wallet, Paytm Wallet", fontSize = 12.5.sp, color = slateSub)
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.AccountBalanceWallet,
                                            contentDescription = null,
                                            tint = slateSub,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    singleLine = true,
                                    textStyle = androidx.compose.ui.text.TextStyle(
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = slateTitle
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = ArcColors.SurfaceHighlight,
                                        unfocusedContainerColor = ArcColors.SurfaceHighlight,
                                        focusedBorderColor = ArcColors.Primary,
                                        unfocusedBorderColor = cardBorder
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = ArcColors.SurfaceHighlight,
                                border = BorderStroke(1.dp, cardBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Info,
                                        contentDescription = null,
                                        tint = slateSub,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Each payment app has a single wallet. No account number or suffix is needed.",
                                        fontSize = 11.5.sp,
                                        color = slateSub,
                                        lineHeight = 15.sp
                                    )
                                }
                            }
                        }

                        InstrumentType.CASH -> {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = ArcColors.SurfaceHighlight,
                                border = BorderStroke(1.dp, cardBorder),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Payments,
                                        contentDescription = null,
                                        tint = ArcColors.Primary,
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Column {
                                        Text(
                                            text = "Liquid Cash Account",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = slateTitle
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = "Used for tracking physical cash-in-hand and daily expenses. No setup or bank details required.",
                                            fontSize = 11.5.sp,
                                            color = slateSub,
                                            lineHeight = 15.sp
                                        )
                                    }
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = "Account Name",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = slateTitle
                                )
                                OutlinedTextField(
                                    value = bankNameInput,
                                    onValueChange = { bankNameInput = it },
                                    placeholder = {
                                        Text("Liquid Cash", fontSize = 12.5.sp, color = slateSub)
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Payments,
                                            contentDescription = null,
                                            tint = slateSub,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    singleLine = true,
                                    textStyle = androidx.compose.ui.text.TextStyle(
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = slateTitle
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = ArcColors.SurfaceHighlight,
                                        unfocusedContainerColor = ArcColors.SurfaceHighlight,
                                        focusedBorderColor = ArcColors.Primary,
                                        unfocusedBorderColor = cardBorder
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }

                        else -> {
                            // Standard Bank or Card
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = if (selectedType == InstrumentType.CARD) "Card Issuer / Bank Name" else "Bank Name",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = slateTitle
                                )
                                OutlinedTextField(
                                    value = bankNameInput,
                                    onValueChange = {
                                        bankNameInput = it
                                        if (isError) isError = false
                                    },
                                    placeholder = {
                                        Text(
                                            if (selectedType == InstrumentType.CARD) "e.g. HDFC Card, SBI Card, OneCard" else "e.g. HDFC Bank, SBI, ICICI",
                                            fontSize = 12.5.sp,
                                            color = slateSub
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (selectedType == InstrumentType.CARD) Icons.Outlined.CreditCard else Icons.Outlined.AccountBalance,
                                            contentDescription = null,
                                            tint = slateSub,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    singleLine = true,
                                    textStyle = androidx.compose.ui.text.TextStyle(
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = slateTitle
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = ArcColors.SurfaceHighlight,
                                        unfocusedContainerColor = ArcColors.SurfaceHighlight,
                                        focusedBorderColor = ArcColors.Primary,
                                        unfocusedBorderColor = cardBorder
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = if (selectedType == InstrumentType.CARD) "Card Suffix (Last 4 Digits)" else "Account Suffix (Last 4 Digits)",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = slateTitle
                                )
                                OutlinedTextField(
                                    value = suffixInput,
                                    onValueChange = {
                                        if (it.length <= 4 && it.all { char -> char.isDigit() }) {
                                            suffixInput = it
                                            if (isError) isError = false
                                        }
                                    },
                                    placeholder = {
                                        Text("e.g. 4821", fontSize = 12.5.sp, color = slateSub)
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.CreditCard,
                                            contentDescription = null,
                                            tint = slateSub,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    },
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    singleLine = true,
                                    textStyle = androidx.compose.ui.text.TextStyle(
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = slateTitle
                                    ),
                                    shape = RoundedCornerShape(10.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedContainerColor = ArcColors.SurfaceHighlight,
                                        unfocusedContainerColor = ArcColors.SurfaceHighlight,
                                        focusedBorderColor = ArcColors.Primary,
                                        unfocusedBorderColor = cardBorder
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    if (isError) {
                        Text(
                            text = if (selectedType == InstrumentType.WALLET) "Please select or enter a wallet name"
                            else "Please enter name and last 4 digits suffix",
                            color = ArcColors.Danger,
                            fontSize = 11.sp
                        )
                    }

                    Spacer(modifier = Modifier.height(2.dp))

                    // Action buttons
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { showAddAccountDialog = false },
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                            shape = CircleShape,
                            border = BorderStroke(1.dp, cardBorder)
                        ) {
                            Text("Cancel", color = slateSub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }

                        Button(
                            onClick = {
                                val newAccount = when (selectedType) {
                                    InstrumentType.WALLET -> {
                                        val name = bankNameInput.trim().ifBlank {
                                            WalletProviderRegistry.getProviderById(walletProviderId)?.canonicalName ?: "Digital Wallet"
                                        }
                                        if (name.isBlank()) {
                                            isError = true
                                            return@Button
                                        }
                                        val pid = if (walletProviderId.isNotBlank()) {
                                            WalletProviderRegistry.normalizeProviderId(walletProviderId) ?: walletProviderId
                                        } else {
                                            com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry.canonicalStorageId(
                                                name,
                                                InstrumentType.WALLET
                                            ) ?: name.lowercase().replace(" ", "_")
                                        }
                                        KnownFinancialAccount.create(
                                            institutionId = pid,
                                            institutionName = name,
                                            accountSuffix = "",
                                            instrumentType = InstrumentType.WALLET,
                                            confidence = IdentityConfidence.HIGH,
                                            source = AccountSource.USER_CONFIRMED
                                        )
                                    }
                                    InstrumentType.CASH -> {
                                        val name = bankNameInput.trim().ifBlank { "Liquid Cash" }
                                        KnownFinancialAccount.create(
                                            institutionId = "cash",
                                            institutionName = name,
                                            accountSuffix = "",
                                            instrumentType = InstrumentType.CASH,
                                            confidence = IdentityConfidence.HIGH,
                                            source = AccountSource.USER_CONFIRMED
                                        )
                                    }
                                    else -> {
                                        val cleanSuffix = suffixInput.trim()
                                        val instName = bankNameInput.trim()
                                        if (instName.isBlank() || cleanSuffix.length < 2) {
                                            isError = true
                                            return@Button
                                        }
                                        val canonicalInstId = com.subhashrelangi.arctrackr.engine.account.CanonicalInstitutionRegistry.canonicalStorageId(
                                            raw = instName,
                                            instrumentType = selectedType
                                        ) ?: instName.lowercase().replace(" ", "_")
                                        KnownFinancialAccount.create(
                                            institutionId = canonicalInstId,
                                            institutionName = instName,
                                            accountSuffix = cleanSuffix,
                                            instrumentType = selectedType,
                                            confidence = IdentityConfidence.HIGH,
                                            source = AccountSource.USER_CONFIRMED
                                        )
                                    }
                                }

                                showAddAccountDialog = false
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        // RCS-008: Detect existing rejection and route through explicit restoration confirmation.
                                        val existingRejection = reconciliationManager.findMatchingRejection(newAccount)
                                        if (existingRejection != null) {
                                            withContext(Dispatchers.Main) {
                                                rejectedToRestore = existingRejection
                                            }
                                            return@launch
                                        }
                                        reconciliationManager.registerAccount(newAccount)
                                        withContext(Dispatchers.Main) {
                                            selectedAccountId = newAccount.id
                                        }
                                        val backfillerRepo = com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository(
                                            database.knownFinancialAccountDao(),
                                            database.rejectedFinancialAccountDao()
                                        )
                                        val backfiller = com.subhashrelangi.arctrackr.engine.account.AccountReconciliationBackfiller(
                                            expenseDao = database.expenseDao(),
                                            accountRepository = backfillerRepo,
                                            accountBalanceDao = database.accountBalanceDao()
                                        )
                                        val backfillRes = backfiller.backfill()
                                        val linkedExps = database.expenseDao().getExpensesByAccountId(newAccount.id)
                                        val recoveredObs = com.subhashrelangi.arctrackr.engine.finance.AccountBalanceObservationRecorder.recoverFromExpenses(
                                            dao = database.accountBalanceDao(),
                                            account = newAccount,
                                            expenses = linkedExps,
                                            accountRepository = backfillerRepo
                                        )
                                        val backfilled = backfillRes.reconciledCount
                                        val displayLabel = newAccount.institutionName ?: "Account"
                                        withContext(Dispatchers.Main) {
                                            val msg = if (newAccount.accountSuffix.isNotBlank()) "$displayLabel ••••${newAccount.accountSuffix}" else displayLabel
                                            val detail = buildList {
                                                if (backfilled > 0) add("$backfilled txn(s)")
                                                if (recoveredObs > 0) add("$recoveredObs balance snapshot(s)")
                                            }.joinToString(", ")
                                            snackbarHostState.showSnackbar(
                                                if (detail.isNotEmpty()) "Linked $msg ($detail recovered)"
                                                else "Linked $msg"
                                            )
                                        }
                                    } catch (e: Exception) {
                                        withContext(Dispatchers.Main) {
                                            snackbarHostState.showSnackbar("Failed to add account: ${e.message}")
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary),
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                            shape = CircleShape
                        ) {
                            Text("Add Account", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.White)
                        }
                    }
                }
        }
    }
}

/**
 * Empty / Prompt state for the Active Inspector when no account is selected yet.
 */
@Composable
private fun EmptyInspectorPromptCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, cardBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(ArcColors.SurfaceHighlight),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = slateSub,
                    modifier = Modifier.size(22.dp)
                )
            }

            Spacer(modifier = Modifier.width(14.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Account Inspector",
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = slateTitle
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Select an account or card below to inspect its balance, provenance, and actions.",
                    fontSize = 12.sp,
                    color = slateSub,
                    lineHeight = 16.5.sp
                )
            }
        }
    }
}

/**
 * Empty state card shown when zero accounts are discovered and not in demo mode.
 * Suggests importing SMS messages or manually linking an account.
 */
@Composable
private fun EmptyAccountsDiscoveryCard(
    onNavigateToSmsImport: (() -> Unit)?,
    onAddAccount: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.dp, cardBorder),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(ArcColors.PrimaryLight),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.AccountBalance,
                    contentDescription = null,
                    tint = ArcColors.Primary,
                    modifier = Modifier.size(26.dp)
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "No Discovered Accounts",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = slateTitle
            )

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = "ArcTrackr detects cards and bank accounts automatically from SMS & UPI alerts. Import past SMS messages or link an account manually to get started.",
                fontSize = 12.5.sp,
                color = slateSub,
                textAlign = TextAlign.Center,
                lineHeight = 18.sp
            )

            Spacer(modifier = Modifier.height(18.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (onNavigateToSmsImport != null) {
                    Button(
                        onClick = onNavigateToSmsImport,
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(containerColor = ArcColors.Primary)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ChatBubbleOutline,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                            tint = Color.White
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Import SMS", fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    }
                }

                OutlinedButton(
                    onClick = onAddAccount,
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp),
                    shape = CircleShape,
                    border = BorderStroke(1.dp, cardBorder),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = slateTitle)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = slateTitle
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add Manual", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = slateTitle)
                }
            }
        }
    }
}

/**
 * Account List Item Card matching ArcTrackr fintech aesthetic.
 */
@Composable
private fun FinancialAccountThemedCard(
    account: KnownFinancialAccount,
    txnCount: Int,
    outflow: Double,
    inflow: Double,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val (displayName, subTitle) = getAccountDisplayTokens(account)
    val (sourceLabel, sourceIcon) = getSourceDisplayTokens(account.source)
    val isDarkTheme = ArcColors.isDark
    val (confLabel, confBg, confBorder, confText) = getConfidenceDisplayTokens(account.confidence, isDarkTheme)

    val isCard = account.instrumentType == InstrumentType.CARD
    val isWallet = account.instrumentType == InstrumentType.WALLET
    val isCash = account.instrumentType == InstrumentType.CASH
    val iconBg = if (isCard || isWallet || isCash) ArcColors.PrimaryLight else ArcColors.SurfaceHighlight
    val iconColor = if (isCard || isWallet || isCash) ArcColors.Primary else slateTitle

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) ArcColors.PrimaryLight else cardBg
        ),
        border = BorderStroke(
            if (isSelected) 1.5.dp else 1.dp,
            if (isSelected) ArcColors.Primary else cardBorder
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            // Main Info Row: Squircle Icon + Title / Suffix + Selection / Chevron
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Leading Squircle Icon
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(iconBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when (account.instrumentType) {
                            InstrumentType.CARD -> Icons.Outlined.CreditCard
                            InstrumentType.WALLET -> Icons.Outlined.AccountBalanceWallet
                            InstrumentType.CASH -> Icons.Outlined.Payments
                            else -> Icons.Outlined.AccountBalance
                        },
                        contentDescription = null,
                        tint = iconColor,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))

                // Account Name & Details
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = displayName,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = slateTitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )

                        Spacer(modifier = Modifier.width(8.dp))

                        val badgeText = when {
                            account.accountSuffix.isNotBlank() -> "••${account.accountSuffix}"
                            account.instrumentType == InstrumentType.WALLET -> "WALLET"
                            account.instrumentType == InstrumentType.CASH -> "CASH"
                            else -> "ACCOUNT"
                        }

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(ArcColors.SurfaceHighlight)
                                .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(999.dp))
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = badgeText,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = slateSub
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(3.dp))

                    Text(
                        text = subTitle,
                        fontSize = 12.sp,
                        color = slateSub,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(ArcColors.PrimaryLight)
                            .border(BorderStroke(1.dp, ArcColors.PrimaryBorder), RoundedCornerShape(999.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = null,
                                tint = ArcColors.Primary,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = "Selected",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = ArcColors.Primary
                            )
                        }
                    }
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = slateSub,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            HorizontalDivider(color = cardBorder, thickness = 1.dp)

            Spacer(modifier = Modifier.height(10.dp))

            // Footer Metrics Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Badges (Txn count + Source)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Transaction count pill
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(ArcColors.SurfaceHighlight)
                            .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ReceiptLong,
                                contentDescription = null,
                                tint = slateSub,
                                modifier = Modifier.size(12.dp)
                            )
                            Text(
                                text = "$txnCount txns",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = slateTitle
                            )
                        }
                    }

                    // Source badge
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(ArcColors.SurfaceHighlight)
                            .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = sourceIcon,
                                contentDescription = null,
                                tint = slateSub,
                                modifier = Modifier.size(11.dp)
                            )
                            Text(
                                text = sourceLabel,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                color = slateSub
                            )
                        }
                    }
                }

                // Right: Flow Amount or Confidence
                if (outflow > 0.0 || inflow > 0.0) {
                    val isOut = outflow > 0.0
                    val amount = if (isOut) outflow else inflow
                    val prefix = if (isOut) "-₹" else "+₹"
                    Text(
                        text = "$prefix${formatAmount(amount)}",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (isOut) slateTitle else ArcColors.Primary
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(confBg)
                            .border(BorderStroke(1.dp, confBorder), RoundedCornerShape(999.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(confText)
                            )
                            Text(
                                text = confLabel,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = confText
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Active Inspector Card matching ArcTrackr fintech aesthetic.
 * Fixed title length to prevent ID pill squishing.
 */
@Composable
private fun ActiveInspectorThemedCard(
    account: KnownFinancialAccount,
    txnCount: Int,
    outflow: Double,
    inflow: Double,
    computedBalance: com.subhashrelangi.arctrackr.engine.finance.ComputedAccountBalance? = null,
    observationCount: Int = 0,
    onSetBalance: () -> Unit = {},
    onDeselect: () -> Unit,
    onViewTransactions: () -> Unit,
    onMergeAccount: () -> Unit,
    onDeleteAccount: () -> Unit
) {
    val (displayName, subTitle) = getAccountDisplayTokens(account)
    val isCard = account.instrumentType == InstrumentType.CARD
    val isWallet = account.instrumentType == InstrumentType.WALLET
    val isCash = account.instrumentType == InstrumentType.CASH
    val iconBg = if (isCard || isWallet || isCash) (if (ArcColors.isDark) Color(0xFF064E3B) else Color(0xFFECFDF5)) else ArcColors.SurfaceHighlight
    val iconColor = if (isCard || isWallet || isCash) (if (ArcColors.isDark) Color(0xFF34D399) else Color(0xFF047857)) else ArcColors.TextPrimary

    val fingerprint = "${account.institutionId?.uppercase() ?: "ARC"}-${when (account.instrumentType) {
        InstrumentType.CARD -> "CC"
        InstrumentType.WALLET -> "WLT"
        InstrumentType.CASH -> "CASH"
        else -> "BA"
    }}${if (account.accountSuffix.isNotBlank()) "-${account.accountSuffix.uppercase()}" else ""}-V2"

    val dateFormat = remember { SimpleDateFormat("hh:mm a", Locale.US) }
    val formattedTime = remember(account.updatedAt) {
        if (account.updatedAt > 0) dateFormat.format(Date(account.updatedAt)) else "Recent activity"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = cardBg),
        border = BorderStroke(1.5.dp, ArcColors.Primary),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            // Header: "● ACTIVE INSPECTOR" + "#ACC-XXXX" pill + Close button
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(ArcColors.Primary)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "ACTIVE INSPECTOR",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = ArcColors.Primary,
                        letterSpacing = 0.5.sp
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val inspectorBadge = when {
                        account.accountSuffix.isNotBlank() -> "#ACC-${account.accountSuffix}"
                        account.instrumentType == InstrumentType.WALLET -> "#WALLET"
                        account.instrumentType == InstrumentType.CASH -> "#CASH"
                        else -> "#ACC"
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(ArcColors.SurfaceHighlight)
                            .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(999.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = inspectorBadge,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = slateSub
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(ArcColors.SurfaceHighlight)
                            .clickable(onClick = onDeselect),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Unselect",
                            tint = slateSub,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Account identity overview
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(iconBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when (account.instrumentType) {
                            InstrumentType.CARD -> Icons.Outlined.CreditCard
                            InstrumentType.WALLET -> Icons.Outlined.AccountBalanceWallet
                            InstrumentType.CASH -> Icons.Outlined.Payments
                            else -> Icons.Outlined.AccountBalance
                        },
                        contentDescription = null,
                        tint = iconColor,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayName,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = slateTitle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "$subTitle • ${account.source.name.replace("_", " ")}",
                        fontSize = 11.5.sp,
                        color = slateSub,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = cardBorder, thickness = 1.dp)
            Spacer(modifier = Modifier.height(12.dp))

            // Technical Specs Table
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DetailRow(label = "Parser Fingerprint", value = fingerprint, isHighlight = true)
                DetailRow(label = "Confidence", value = account.confidence.name, isHighlight = false)
                if (computedBalance != null) {
                    val balText = if (computedBalance.isKnown) {
                        com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(computedBalance.balancePaise!!)
                    } else "Unknown"
                    val relText = com.subhashrelangi.arctrackr.engine.finance.HybridAccountBalanceEngine.formatReliabilityLabel(computedBalance.reliability)
                    DetailRow(
                        label = if (computedBalance.isCreditCard) "Outstanding" else "Balance",
                        value = "$balText ($relText)",
                        isHighlight = computedBalance.isKnown
                    )
                    computedBalance.asOfMillis?.let { ts ->
                        val asOfFmt = remember(ts) {
                            SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.US).format(Date(ts))
                        }
                        DetailRow(label = "As Of", value = asOfFmt, isHighlight = false)
                    }
                    computedBalance.anchorObservation?.source?.let { src ->
                        DetailRow(label = "Provenance", value = src.replace('_', ' '), isHighlight = false)
                    }
                    if (computedBalance.discrepancyPaise != null && computedBalance.discrepancyPaise != 0L) {
                        DetailRow(
                            label = "Discrepancy",
                            value = com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatPaise(
                                computedBalance.discrepancyPaise,
                                showPlusSign = true
                            ),
                            isHighlight = true
                        )
                    }
                    DetailRow(label = "Balance History", value = "$observationCount observation(s)", isHighlight = false)
                }
                DetailRow(label = "Last Matched Activity", value = formattedTime, isHighlight = false)

                if (outflow > 0.0 || inflow > 0.0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Recorded Flow (This Month)",
                            fontSize = 12.sp,
                            color = slateSub
                        )
                        Text(
                            text = "-₹${formatAmount(outflow)}  /  +₹${formatAmount(inflow)}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = slateTitle
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Action 0: Set Opening / Correct Balance (Fix 7)
            Surface(
                onClick = onSetBalance,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                shape = RoundedCornerShape(12.dp),
                color = if (ArcColors.isDark) Color(0xFF064E3B) else Color(0xFFECFDF5),
                border = BorderStroke(1.dp, Color(0xFF10B981))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = if (computedBalance?.isKnown == true) "Correct Balance / Resolve" else "Set Opening Balance",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (ArcColors.isDark) Color(0xFF34D399) else Color(0xFF047857)
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Action 1: View Transactions
            Surface(
                onClick = onViewTransactions,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp),
                shape = RoundedCornerShape(12.dp),
                color = ArcColors.SurfaceHighlight,
                border = BorderStroke(1.dp, cardBorder)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ReceiptLong,
                        contentDescription = null,
                        tint = slateTitle,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "View Transactions",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = slateTitle,
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(cardBg)
                            .border(BorderStroke(1.dp, cardBorder), RoundedCornerShape(999.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "$txnCount",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = slateSub
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Actions 2 & 3: Merge Account & Delete Account side by side
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    onClick = onMergeAccount,
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = cardBg,
                    border = BorderStroke(1.dp, cardBorder)
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.CallMerge,
                            contentDescription = null,
                            tint = slateTitle,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Merge",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = slateTitle
                        )
                    }
                }

                Surface(
                    onClick = onDeleteAccount,
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp),
                    shape = RoundedCornerShape(10.dp),
                    color = ArcColors.DangerContainer,
                    border = BorderStroke(1.dp, ArcColors.DangerBorder)
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = null,
                            tint = ArcColors.Danger,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Delete",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ArcColors.Danger
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = "Deleting returns $txnCount transactions to Unresolved status",
                fontSize = 11.sp,
                color = Color(0xFF94A3B8),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

// -----------------------------------------------------------------------------
// Helper Token Resolvers
// -----------------------------------------------------------------------------

private fun getAccountDisplayTokens(account: KnownFinancialAccount): Pair<String, String> {
    val name = account.institutionName?.takeUnless { it.isBlank() } ?: account.institutionId?.uppercase() ?: "Account"
    val subTitle = when (account.instrumentType) {
        InstrumentType.CARD -> "Credit Card"
        InstrumentType.BANK_ACCOUNT -> "Savings Account"
        InstrumentType.WALLET -> "Digital Wallet"
        InstrumentType.CASH -> "Cash in Hand"
        else -> "Financial Account"
    }

    return Pair(name, subTitle)
}

private fun getSourceDisplayTokens(source: AccountSource): Pair<String, ImageVector> {
    return when (source) {
        AccountSource.HISTORICAL_SMS -> Pair("SMS Sync", Icons.Outlined.ChatBubbleOutline)
        AccountSource.LIVE_NOTIFICATION -> Pair("Live UPI", Icons.Outlined.Notifications)
        AccountSource.USER_CONFIRMED -> Pair("Manual", Icons.Outlined.CheckCircleOutline)
        else -> Pair("SMS Alert", Icons.Outlined.Schedule)
    }
}

private fun getConfidenceDisplayTokens(confidence: IdentityConfidence, isDark: Boolean = false): Tuple4<String, Color, Color, Color> {
    return when (confidence) {
        IdentityConfidence.HIGH -> if (isDark) {
            Tuple4("Acct Verified", Color(0xFF0B1F17), Color(0xFF164433), Color(0xFF34D399))
        } else {
            Tuple4("Acct Verified", Color(0xFFECFDF5), Color(0xFFA7F3D0), Color(0xFF047857))
        }
        IdentityConfidence.MEDIUM -> if (isDark) {
            Tuple4("ID Medium", Color(0xFF1C170D), Color(0xFF3D2E14), Color(0xFFFBBF24))
        } else {
            Tuple4("ID Medium", Color(0xFFFEF3C7), Color(0xFFFDE68A), Color(0xFFB45309))
        }
        else -> if (isDark) {
            Tuple4("Acct Unverified", Color(0xFF18181D), Color(0xFF27272A), Color(0xFF94A3B8))
        } else {
            Tuple4("Acct Unverified", Color(0xFFF1F5F9), Color(0xFFE2E8F0), Color(0xFF64748B))
        }
    }
}

private fun getTxnCount(account: KnownFinancialAccount, liveCount: Int?, isDemoMode: Boolean): Int {
    if (liveCount != null && liveCount > 0) return liveCount
    if (isDemoMode) {
        return when (account.accountSuffix) {
            "4821" -> 142
            "1092" -> 84
            "7734" -> 12
            else -> liveCount ?: 0
        }
    }
    return liveCount ?: 0
}

private fun formatAmount(amount: Double): String {
    return com.subhashrelangi.arctrackr.engine.finance.FinancialMoney.formatAmount(amount).removePrefix("₹")
}

private data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@Composable
fun DetailRow(label: String, value: String, isHighlight: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = ArcColors.TextSecondary
        )
        Text(
            text = value,
            fontSize = 12.sp,
            fontWeight = if (isHighlight) FontWeight.Bold else FontWeight.Medium,
            color = ArcColors.TextPrimary,
            fontFamily = if (isHighlight) FontFamily.Monospace else FontFamily.Default
        )
    }
}
