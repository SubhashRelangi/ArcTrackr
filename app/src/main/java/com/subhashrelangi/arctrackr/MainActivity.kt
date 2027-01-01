package com.subhashrelangi.arctrackr

import com.subhashrelangi.arctrackr.engine.category.CategorySource
import com.subhashrelangi.arctrackr.ui.core.ArcConfirmationBottomSheet
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import com.subhashrelangi.arctrackr.ui.AppLockScreen
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.subhashrelangi.arctrackr.data.Expense
import com.subhashrelangi.arctrackr.data.KnownFinancialAccountRepository
import com.subhashrelangi.arctrackr.engine.account.AccountReconciliationManager
import com.subhashrelangi.arctrackr.engine.ingestion.NotificationPermissionHelper
import com.subhashrelangi.arctrackr.engine.ingestion.SmsPermissionHelper
import com.subhashrelangi.arctrackr.engine.notification.BudgetAlertTrigger
import com.subhashrelangi.arctrackr.engine.persistence.TransactionManager
import com.subhashrelangi.arctrackr.security.SecureLogger
import com.subhashrelangi.arctrackr.ui.AddExpenseDialog
import com.subhashrelangi.arctrackr.ui.DarkDeleteConfirmDialog
import com.subhashrelangi.arctrackr.ui.InitialSmsImportDialog
import com.subhashrelangi.arctrackr.ui.NotificationPermissionDialog
import com.subhashrelangi.arctrackr.ui.TransactionDetailDialog
import com.subhashrelangi.arctrackr.utils.RegexPatternsManager
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : FragmentActivity() {

    companion object {
        const val EXTRA_NAVIGATE_TO = "extra_navigate_to"
        const val EXTRA_OPEN_ADD_EXPENSE_CASH = "extra_open_add_expense_cash"
        val pendingNavigateToState = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
        val pendingOpenCashExpenseState = kotlinx.coroutines.flow.MutableStateFlow(false)
    }

    private val isAppUnlockedState = kotlinx.coroutines.flow.MutableStateFlow(false)

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: android.content.Intent?) {
        intent?.getStringExtra(EXTRA_NAVIGATE_TO)?.let { target ->
            pendingNavigateToState.value = target
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_ADD_EXPENSE_CASH, false) == true) {
            pendingOpenCashExpenseState.value = true
        }
    }

    private val screenOffReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == android.content.Intent.ACTION_SCREEN_OFF) {
                val privacyManager = com.subhashrelangi.arctrackr.security.PrivacySettingsManager.getInstance(this@MainActivity)
                if (privacyManager.isAppLockEnabled()) {
                    isAppUnlockedState.value = false
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Reset demo mode and clear any lingering demo data on launch if in demo mode
        val settingsRepo = com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository.getInstance(this)
        if (settingsRepo.isDemoMode()) {
            settingsRepo.setDemoMode(false)
            settingsRepo.setSetupInProgress(false)
            val db = com.subhashrelangi.arctrackr.data.AppDatabase.getDatabase(this)
            lifecycleScope.launch(Dispatchers.IO) {
                com.subhashrelangi.arctrackr.data.MockData.clearDemoData(db)
            }
        }

        // Listen for screen-off events so the app locks immediately when the phone is locked
        val filter = android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenOffReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenOffReceiver, filter)
        }

        // Ensure clear visibility and high contrast for system bars (status bar & mobile navigation bar)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.isAppearanceLightStatusBars = true
        insetsController.isAppearanceLightNavigationBars = true
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
            window.navigationBarDividerColor = android.graphics.Color.TRANSPARENT
        }

        // Initialize Notification Channels and ensure daily alarms are registered
        com.subhashrelangi.arctrackr.engine.notification.NotificationChannelManager.createAllChannels(this)
        com.subhashrelangi.arctrackr.engine.notification.DailyNotificationScheduler.scheduleAll(this)
        handleNotificationIntent(intent)

        val privacyManager = com.subhashrelangi.arctrackr.security.PrivacySettingsManager.getInstance(this)

        // Apply screen security immediately on launch (disabled in DEBUG builds to allow inspection & screenshots)
        if (!BuildConfig.DEBUG && privacyManager.isScreenSecurityEnabled()) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }

        // On launch: require biometric/PIN unlock if App Lock is enabled
        isAppUnlockedState.value = !privacyManager.isAppLockEnabled()

        if (!BuildConfig.DEBUG) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    privacyManager.screenSecurityFlow.collect { enabled ->
                        if (enabled) {
                            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                        } else {
                            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    }
                }
            }
        }

        setContent {
            val isAppLockEnabled by privacyManager.appLockFlow.collectAsState()
            val isUnlocked by isAppUnlockedState.collectAsState()
            val themeMode by settingsRepo.themeModeFlow.collectAsState()

            // Inactivity ticker: automatically lock if left idle for 5 minutes
            LaunchedEffect(isAppLockEnabled, isUnlocked) {
                if (isAppLockEnabled && isUnlocked) {
                    while (true) {
                        kotlinx.coroutines.delay(5_000L)
                        if (privacyManager.isSessionExpired()) {
                            isAppUnlockedState.value = false
                            break
                        }
                    }
                }
            }

            com.subhashrelangi.arctrackr.ui.theme.ArcTrackrTheme(themeMode = themeMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    if (isAppLockEnabled && !isUnlocked) {
                        AppLockScreen(
                            onUnlockSuccess = {
                                isAppUnlockedState.value = true
                                privacyManager.setLastActiveTimestamp(System.currentTimeMillis())
                            }
                        )
                    } else {
                        ExpenseScreen()
                    }
                }
            }
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        val privacyManager = com.subhashrelangi.arctrackr.security.PrivacySettingsManager.getInstance(this)
        if (privacyManager.isAppLockEnabled() && isAppUnlockedState.value) {
            privacyManager.setLastActiveTimestamp(System.currentTimeMillis())
        }
    }

    override fun onResume() {
        super.onResume()
        com.subhashrelangi.arctrackr.engine.ingestion.SmsSyncJobs.refresh(this)
        com.subhashrelangi.arctrackr.engine.ingestion.NotificationRecovery.refresh(this)
        com.subhashrelangi.arctrackr.engine.ingestion.HistoricalImportCoordinator.scheduleRecoveryIfNeeded(this)
        val privacyManager = com.subhashrelangi.arctrackr.security.PrivacySettingsManager.getInstance(this)
        if (!BuildConfig.DEBUG && privacyManager.isScreenSecurityEnabled()) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        if (privacyManager.isAppLockEnabled() && privacyManager.isSessionExpired()) {
            isAppUnlockedState.value = false
        }
    }

    override fun onPause() {
        super.onPause()
        val privacyManager = com.subhashrelangi.arctrackr.security.PrivacySettingsManager.getInstance(this)
        if (privacyManager.isAppLockEnabled() && isAppUnlockedState.value) {
            privacyManager.setLastActiveTimestamp(System.currentTimeMillis())
        }
    }

    override fun onStop() {
        super.onStop()
        val keyguardManager = getSystemService(android.content.Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        if (keyguardManager?.isKeyguardLocked == true) {
            val privacyManager = com.subhashrelangi.arctrackr.security.PrivacySettingsManager.getInstance(this)
            if (privacyManager.isAppLockEnabled()) {
                isAppUnlockedState.value = false
            }
        }
        val settingsRepo = com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository.getInstance(this)
        if (settingsRepo.isDemoMode()) {
            settingsRepo.setDemoMode(false)
            settingsRepo.setSetupInProgress(false)
            val db = com.subhashrelangi.arctrackr.data.AppDatabase.getDatabase(this)
            lifecycleScope.launch(Dispatchers.IO) {
                com.subhashrelangi.arctrackr.data.MockData.clearDemoData(db)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Exception) {}
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExpenseScreen() {

    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val settingsRepo = remember {
        com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository.getInstance(context)
    }
    val profileName by settingsRepo.getProfileNameFlow().collectAsState()

    var isNotificationAccessGranted by remember {
        mutableStateOf(NotificationPermissionHelper.isNotificationAccessGranted(context))
    }

    var hasDismissedNotificationPermissionDialog by rememberSaveable {
        mutableStateOf(false)
    }

    var pendingHomeNotificationGrant by rememberSaveable {
        mutableStateOf(false)
    }

    var hasDismissedInitialSmsImportDialog by rememberSaveable {
        mutableStateOf(false)
    }

    val database = remember { com.subhashrelangi.arctrackr.data.AppDatabase.getDatabase(context) }
    val expenseDao = remember { database.expenseDao() }
    val expenses by expenseDao.getAllExpenses().collectAsState(initial = emptyList())

    val knownAccountDao = remember { database.knownFinancialAccountDao() }
    val knownAccounts by knownAccountDao.getAllFlow().collectAsState(initial = emptyList())
    val accountBalanceDao = remember { database.accountBalanceDao() }
    val balanceObservations by accountBalanceDao.getAllObservationsFlow().collectAsState(initial = emptyList())
    val accountMetadataList by accountBalanceDao.getAllMetadataFlow().collectAsState(initial = emptyList())
    val categoryDao = remember { database.transactionCategoryDao() }
    val allCategories by categoryDao.getAllFlow().collectAsState(initial = emptyList())
    val recentMerchants = remember(expenses) {
        expenses.map { it.merchant }
            .filter { it.isNotBlank() && it != "-" && it != "Unknown Merchant" }
            .distinct()
            .take(8)
    }

    val accountRepo = remember { KnownFinancialAccountRepository(knownAccountDao, database.rejectedFinancialAccountDao()) }
    val rejectedAccounts by database.rejectedFinancialAccountDao().getAllFlow().collectAsState(initial = emptyList())
    val reconciliationManager = remember { AccountReconciliationManager(expenseDao, accountRepo, database) }
    val ownershipService = remember {
        com.subhashrelangi.arctrackr.engine.account.AccountOwnershipService(
            expenseDao = expenseDao,
            accountRepository = accountRepo,
            reconciliationManager = reconciliationManager,
            accountBalanceDao = accountBalanceDao,
            database = database
        )
    }
    val transactionManager = remember {
        TransactionManager(expenseDao, database.transactionCategoryDao(), database.accountBalanceDao(), database)
    }
    val preferenceLearner = remember {
        com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager.ensureInitialized(database)
        com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner(
            ruleDao = database.userCategoryRuleDao(),
            categoryDao = database.transactionCategoryDao(),
            ruleManager = com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager.ruleManager!!
        )
    }
    var pendingRememberPrompt by remember { mutableStateOf<Triple<com.subhashrelangi.arctrackr.data.Expense, String, String>?>(null) }
    var lastUndoSnapshot by remember { mutableStateOf<com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner.UndoSnapshot?>(null) }
    var undoBannerMessage by remember { mutableStateOf<String?>(null) }

    var refreshTrigger by remember {
        mutableStateOf(0)
    }

    var showAddDialog by remember {
        mutableStateOf(false)
    }

    var showApproveDialog by remember {
        mutableStateOf<Expense?>(null)
    }

    var showCompleteAllDialog by remember {
        mutableStateOf(false)
    }

    var detailExpense by remember {
        mutableStateOf<Expense?>(null)
    }

    var actionSheetExpense by remember {
        mutableStateOf<Expense?>(null)
    }

    var editExpense by remember {
        mutableStateOf<Expense?>(null)
    }

    var deleteConfirmExpense by remember {
        mutableStateOf<Expense?>(null)
    }

    // ---- Home page month selection (drives Money In/Out + Spending chart) ----
    val keyFormat = remember { SimpleDateFormat("yyyy-MM", Locale.US) }
    val currentMonthKey = remember { keyFormat.format(Date()) }
    val currentYear = remember {
        java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
    }

    var selectedMonth by remember {
        mutableStateOf(currentMonthKey)
    }

    // Build the month list: current month back to the month of the oldest transaction
    val availableMonths = remember(expenses) {
        val cal = java.util.Calendar.getInstance()
        val oldest = expenses.minOfOrNull { it.dateMillis }
        if (oldest != null) {
            cal.timeInMillis = oldest
        }
        cal.set(java.util.Calendar.DAY_OF_MONTH, 1)
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)

        val keyFormatLocal = SimpleDateFormat("yyyy-MM", Locale.US)
        val monthFormat = SimpleDateFormat("MMMM", Locale.ENGLISH)
        val monthYearFormat = SimpleDateFormat("MMMM yyyy", Locale.ENGLISH)

        val months = mutableListOf<com.subhashrelangi.arctrackr.ui.MonthOption>()
        var guard = 0

        while (guard < 600) {

            val key = keyFormatLocal.format(cal.time)

            months.add(
                com.subhashrelangi.arctrackr.ui.MonthOption(
                    key = key,
                    label = if (cal.get(java.util.Calendar.YEAR) == currentYear) {
                        monthFormat.format(cal.time)
                    } else {
                        monthYearFormat.format(cal.time)
                    }
                )
            )

            if (key == currentMonthKey) break

            cal.add(java.util.Calendar.MONTH, 1)
            guard++
        }

        months.asReversed()
    }

    val selectedMonthLabel = availableMonths
        .firstOrNull { it.key == selectedMonth }
        ?.label
        ?: "This Month"

    // Transactions scoped to the selected calendar month using shared FinancialPeriodEngine (FIN-005)
    val periodExpenses = remember(selectedMonth, expenses) {
        val bounds = com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.monthBounds(selectedMonth)
            ?: com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.boundsFor(
                com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod.CURRENT_MONTH
            )
        expenses.filter { bounds.contains(it.dateMillis) }
    }

    val isOnboardingCompleted = settingsRepo.isInitialOnboardingCompleted()
    val isSetupInProgress = settingsRepo.isSetupInProgress()

    val activityIntent = (context as? android.app.Activity)?.intent
    val targetRouteFromIntent = remember(activityIntent) {
        activityIntent?.getStringExtra("route")
    }

    val backStackSaver = remember {
        Saver<MutableState<List<String>>, List<String>>(
            save = { state ->
                if (settingsRepo.isDemoMode()) {
                    listOf("InitialOnboarding")
                } else {
                    state.value
                }
            },
            restore = { saved ->
                mutableStateOf(
                    if (settingsRepo.isDemoMode()) {
                        listOf("InitialOnboarding")
                    } else {
                        saved.ifEmpty {
                            if (settingsRepo.isInitialOnboardingCompleted()) listOf("Home") else listOf("InitialOnboarding")
                        }
                    }
                )
            }
        )
    }

    var backStack by rememberSaveable(saver = backStackSaver) {
        mutableStateOf(
            if (isOnboardingCompleted) {
                if (!targetRouteFromIntent.isNullOrEmpty()) {
                    listOf("Home", targetRouteFromIntent)
                } else {
                    listOf("Home")
                }
            } else {
                listOf("InitialOnboarding")
            }
        )
    }
    val currentRoute = backStack.lastOrNull() ?: if (isOnboardingCompleted) "Home" else "InitialOnboarding"

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                // If user leaves or closes the app while in demo mode,
                // immediately exit demo mode, wipe mock data, and reset backStack to InitialOnboarding
                if (settingsRepo.isDemoMode()) {
                    settingsRepo.setDemoMode(false)
                    settingsRepo.setSetupInProgress(false)
                    scope.launch(Dispatchers.IO) {
                        com.subhashrelangi.arctrackr.data.MockData.clearDemoData(database)
                    }
                    backStack = listOf("InitialOnboarding")
                }
            } else if (event == Lifecycle.Event.ON_RESUME) {
                if (settingsRepo.isDemoMode()) {
                    settingsRepo.setDemoMode(false)
                    settingsRepo.setSetupInProgress(false)
                    scope.launch(Dispatchers.IO) {
                        com.subhashrelangi.arctrackr.data.MockData.clearDemoData(database)
                    }
                    backStack = listOf("InitialOnboarding")
                }
                val granted = NotificationPermissionHelper.isNotificationAccessGranted(context)
                if (isNotificationAccessGranted != granted) {
                    isNotificationAccessGranted = granted
                }
                if (granted) {
                    com.subhashrelangi.arctrackr.service.NotificationReaderService.ensureListenerConnected(context)
                }
                if (pendingHomeNotificationGrant) {
                    pendingHomeNotificationGrant = false
                    if (granted) {
                        settingsRepo.setGlobalEnabled(true)
                        settingsRepo.setNotificationTrackingEnabled(true)
                    } else {
                        settingsRepo.setGlobalEnabled(false)
                        settingsRepo.setNotificationTrackingEnabled(false)
                    }
                }
                if (SmsPermissionHelper.isSmsPermissionGranted(context)) {
                    SmsPermissionHelper.setInitialImportCompleted(context, true)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(database) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            try {
                com.subhashrelangi.arctrackr.engine.finance.HistoricalBalanceRecoveryManager.runStartupRecoveryIfNeeded(
                    context = context.applicationContext,
                    database = database
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Non-blocking startup recovery failure is retried automatically on next launch.
            }
        }
    }

    LaunchedEffect(targetRouteFromIntent) {
        if (settingsRepo.isDemoMode()) {
            settingsRepo.setDemoMode(false)
            scope.launch(Dispatchers.IO) {
                com.subhashrelangi.arctrackr.data.MockData.clearDemoData(database)
            }
            backStack = listOf("InitialOnboarding")
        } else if (settingsRepo.isInitialOnboardingCompleted() && !targetRouteFromIntent.isNullOrEmpty()) {
            backStack = listOf("Home", targetRouteFromIntent)
        }
    }

    var isSearching by remember {
        mutableStateOf(false)
    }

    var searchQuery by remember {
        mutableStateOf("")
    }

    var ledgerSearchFocusTrigger by remember {
        mutableStateOf(0)
    }

    fun navigateTo(route: String) {
        if (route != currentRoute) {
            isSearching = false
            searchQuery = ""
        }
        if (route == currentRoute) return

        if (route == "Home") {
            backStack = listOf("Home")
        } else if (route == "InitialOnboarding") {
            backStack = listOf("InitialOnboarding")
        } else if (route == "LocalFirstSetup") {
            val base = if (backStack.contains("InitialOnboarding")) listOf("InitialOnboarding") else emptyList()
            backStack = base + "LocalFirstSetup"
        } else {
            // Remove previous occurrence of route to prevent loops, and push to top of stack
            val filtered = backStack.filter { it != route }
            backStack = filtered + route
        }
    }

    val pendingNav by MainActivity.pendingNavigateToState.collectAsState()
    val pendingCash by MainActivity.pendingOpenCashExpenseState.collectAsState()
    LaunchedEffect(pendingNav, pendingCash) {
        pendingNav?.let { target ->
            navigateTo(target)
            MainActivity.pendingNavigateToState.value = null
        }
        if (pendingCash) {
            showAddDialog = true
            MainActivity.pendingOpenCashExpenseState.value = false
        }
    }

    fun navigateBack() {
        if (backStack.lastOrNull() == "LocalFirstSetup") {
            settingsRepo.setSetupInProgress(false)
        }
        if (backStack.size > 1) {
            backStack = backStack.dropLast(1)
        }
    }

    val isDemoModeActive = !settingsRepo.isInitialOnboardingCompleted() && settingsRepo.isDemoMode()
    BackHandler(enabled = detailExpense != null || editExpense != null || actionSheetExpense != null || showAddDialog || backStack.size > 1 || isDemoModeActive) {
        if (detailExpense != null) {
            detailExpense = null
        } else if (editExpense != null) {
            editExpense = null
        } else if (actionSheetExpense != null) {
            actionSheetExpense = null
        } else if (showAddDialog) {
            showAddDialog = false
        } else if (isDemoModeActive && (backStack.size <= 1 || currentRoute == "Home")) {
            settingsRepo.setDemoMode(false)
            settingsRepo.setSetupInProgress(false)
            scope.launch(Dispatchers.IO) {
                com.subhashrelangi.arctrackr.data.MockData.clearDemoData(database)
            }
            backStack = listOf("InitialOnboarding")
        } else {
            navigateBack()
        }
    }

    var editingRegexRuleId by remember {
        mutableStateOf<String?>(null)
    }
    
    var editingRegexRuleCategory by remember {
        mutableStateOf("Amount")
    }

    var editingRegexTestMessage by remember {
        mutableStateOf<String?>(null)
    }

    var viewingAccountId by rememberSaveable {
        mutableStateOf<String?>(null)
    }

    var applyingRuleId by rememberSaveable {
        mutableStateOf<String?>(null)
    }

    val homeSearchFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isSearching) {
        if (isSearching) {
            kotlinx.coroutines.delay(120)
            try {
                homeSearchFocusRequester.requestFocus()
            } catch (_: Exception) {}
        }
    }

    val displayedExpenses =
        if (searchQuery.isNotBlank()) {
            expenses.filter { exp ->
                val acc = exp.accountId?.let { id -> knownAccounts.find { it.id == id } }
                val bankName = acc?.institutionName ?: ""
                val amountStr = String.format(java.util.Locale.US, "%.2f", exp.amount)
                com.subhashrelangi.arctrackr.ui.core.SmartSearchMatcher.matches(
                    searchQuery,
                    exp.merchant,
                    exp.category,
                    exp.tag,
                    exp.note,
                    exp.rawText,
                    exp.accountSuffix,
                    bankName,
                    amountStr,
                    exp.amount.toString(),
                    exp.type
                )
            }.sortedByDescending { exp ->
                com.subhashrelangi.arctrackr.ui.core.SmartSearchMatcher.score(searchQuery, exp.merchant, exp.category, exp.note)
            }
        } else {
            expenses
        }

    Scaffold(
        containerColor = com.subhashrelangi.arctrackr.ui.theme.ArcColors.Background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),

        topBar = {
            val isOverlayActive = showAddDialog || showApproveDialog != null || detailExpense != null || editExpense != null
            if (!isOverlayActive && currentRoute in listOf("Home", "Transactions", "Pending", "Review", "Insights", "Settings")) {
                val showSearch = currentRoute in listOf("Home", "Insights", "Analytics", "Settings", "Pending", "Review")
                val showProfile = currentRoute == "Home"
                val profileInitials = remember(profileName) {
                    val parts = profileName.trim().split("\\s+".toRegex()).filter { it.isNotBlank() }
                    when {
                        parts.size >= 2 -> "${parts[0].first().uppercase()}${parts[1].first().uppercase()}"
                        parts.size == 1 && parts[0].isNotEmpty() -> "${parts[0].first().uppercase()}"
                        else -> "PV"
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(com.subhashrelangi.arctrackr.ui.theme.ArcColors.Background)
                        .statusBarsPadding()
                ) {
                    com.subhashrelangi.arctrackr.ui.core.ArcTrackrHeader(
                        title = "ArcTrackr",
                        showSearch = showSearch,
                        isSearchActive = isSearching,
                        showProfile = showProfile,
                        profileInitials = profileInitials,
                        onSearchClick = {
                            isSearching = !isSearching
                            if (!isSearching) searchQuery = ""
                        },
                        onProfileClick = {
                            navigateTo("FinancialAccounts")
                        }
                    )

                    AnimatedVisibility(
                        visible = isSearching && showSearch,
                        enter = fadeIn() + expandVertically(),
                        exit = fadeOut() + shrinkVertically()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .padding(top = 2.dp, bottom = 8.dp)
                        ) {
                            com.subhashrelangi.arctrackr.ui.ledger.LedgerSearchBar(
                                query = searchQuery,
                                onQueryChange = { searchQuery = it },
                                focusRequester = homeSearchFocusRequester,
                                backgroundColor = com.subhashrelangi.arctrackr.ui.theme.ArcColors.SurfaceHighlight,
                                borderColor = com.subhashrelangi.arctrackr.ui.theme.ArcColors.Border,
                                placeholderText = when (currentRoute) {
                                    "Insights", "Analytics" -> "Search analytics by category, merchant..."
                                    "Settings" -> "Search settings, accounts, rules..."
                                    "Pending", "Review" -> "Search unconfirmed transactions, merchants..."
                                    else -> "Search transactions, merchants, accounts..."
                                },
                                onCloseClick = {
                                    isSearching = false
                                    searchQuery = ""
                                }
                            )
                        }
                    }
                }
            } else if (
                !isOverlayActive &&
                currentRoute != "SmsImport" &&
                currentRoute != "SmsScan" &&
                currentRoute != "SmsResult" &&
                currentRoute != "SettingsSmsImport" &&
                currentRoute != "InitialOnboarding" &&
                currentRoute != "LocalFirstSetup" &&
                currentRoute != "FinancialAccounts" &&
                currentRoute != "AccountDetails" &&
                currentRoute != "UnresolvedTransactions" &&
                currentRoute != "AccountTransactions" &&
                currentRoute != "CategoryManagement" &&
                currentRoute != "CategoryRules" &&
                currentRoute != "MerchantAliases" &&
                currentRoute != "ApplyCategoryRules" &&
                currentRoute != "Analytics" &&
                currentRoute != "Budgets" &&
                currentRoute != "Backup" &&
                currentRoute != "SupportedApps" &&
                currentRoute != "ClearAllData" &&
                currentRoute != "IgnoreRules" &&
                currentRoute != "DeveloperOptions" &&
                currentRoute != "RegexPatterns" &&
                currentRoute != "EditRegexPattern" &&
                currentRoute != "Database" &&
                currentRoute != "NotificationSettings"
            ) {
                val title = when (currentRoute) {
                    "Database" -> "Database"
                    "ClearAllData" -> "Clear All Data"
                    "IgnoreRules" -> "Ignore Rules"
                    "DeveloperOptions" -> "Developer Options"
                    "RegexPatterns" -> "Regex Patterns"
                    "EditRegexPattern" -> if (editingRegexRuleId == null) "Add Pattern" else "Edit Pattern"
                    "SupportedApps" -> "Monitored Apps"
                    else -> "ArcTrackr"
                }

                val subtitle = when (currentRoute) {
                    "SupportedApps" -> "Choose which apps can be monitored"
                    "IgnoreRules" -> "Keywords, senders or patterns to ignore"
                    "DeveloperOptions" -> "Advanced tools for debugging and customization."
                    "RegexPatterns" -> "Define how amounts, names and transaction details are extracted."
                    "EditRegexPattern" -> null
                    else -> null
                }

                val onBackClick: (() -> Unit)? = if (backStack.size > 1) {
                    { navigateBack() }
                } else {
                    null
                }

                com.subhashrelangi.arctrackr.ui.ArcTrackrHeader(
                    title = title,
                    subtitle = subtitle,
                    onBackClick = onBackClick,
                    actions = {
                        if (currentRoute == "RegexPatterns") {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(com.subhashrelangi.arctrackr.ui.theme.ArcColors.Surface)
                                    .border(BorderStroke(1.dp, com.subhashrelangi.arctrackr.ui.theme.ArcColors.Border), CircleShape)
                                    .clickable { /* TODO */ },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Outlined.HelpOutline, contentDescription = "Help", tint = com.subhashrelangi.arctrackr.ui.theme.ArcColors.TextPrimary, modifier = Modifier.size(19.dp))
                            }
                        } else if (currentRoute == "EditRegexPattern") {
                            if (editingRegexRuleId != null) {
                                val context = LocalContext.current
                                TextButton(onClick = {
                                    RegexPatternsManager.resetSystemRule(context, editingRegexRuleId!!)
                                    navigateBack()
                                }) {
                                    Icon(Icons.Filled.Refresh, contentDescription = "Reset", tint = com.subhashrelangi.arctrackr.ui.theme.ArcColors.TextPrimary, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Reset", color = com.subhashrelangi.arctrackr.ui.theme.ArcColors.TextPrimary, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                    }
                )
            }
        },

        bottomBar = {},

        floatingActionButton = {}

    ) { padding ->

        Box(
            modifier = Modifier.fillMaxSize()
        ) {
            val showBottomNav = !showAddDialog && showApproveDialog == null && detailExpense == null && editExpense == null && currentRoute !in listOf(
                "InitialOnboarding",
                "LocalFirstSetup",
                "ClearAllData",
                "SmsImport",
                "SmsScan",
                "SmsResult",
                "SettingsSmsImport",
                "SupportedApps",
                "CategoryManagement",
                "FinancialAccounts",
                "AccountDetails",
                "UnresolvedTransactions",
                "AccountTransactions",
                "CategoryRules",
                "MerchantAliases",
                "ApplyCategoryRules",
                "Analytics",
                "Budgets",
                "Backup",
                "DeveloperOptions",
                "IgnoreRules",
                "RegexPatterns",
                "EditRegexPattern",
                "Database",
                "NotificationSettings"
            )

            val contentTopPadding = if (currentRoute in listOf(
                "InitialOnboarding", "LocalFirstSetup", "SmsImport", "SmsScan", "SmsResult", "SettingsSmsImport",
                "CategoryManagement", "SupportedApps", "ClearAllData", "Budgets", "IgnoreRules", "Backup",
                "FinancialAccounts", "AccountDetails", "UnresolvedTransactions", "AccountTransactions", "DeveloperOptions", "RegexPatterns", "EditRegexPattern",
                "Analytics", "CategoryRules", "MerchantAliases", "Database", "ApplyCategoryRules", "NotificationSettings"
            )) 0.dp else padding.calculateTopPadding()
            val contentModifier = if (showBottomNav) {
                Modifier
                    .padding(top = contentTopPadding)
                    .fillMaxSize()
            } else {
                Modifier
                    .padding(top = contentTopPadding)
                    .fillMaxSize()
                    .navigationBarsPadding()
            }
            Column(
                modifier = contentModifier
            ) {

            if (currentRoute == "Transactions") {

                com.subhashrelangi.arctrackr.ui.ledger.LedgerPage(
                    expenses = periodExpenses,
                    isDemoMode = settingsRepo.isDemoMode(),
                    showHeader = true,
                    onProfileClick = {
                        navigateTo("FinancialAccounts")
                    },
                    searchFocusTrigger = ledgerSearchFocusTrigger,
                    onExpenseClick = { expense ->
                        if (expense.isPending) {
                            showApproveDialog = expense
                        } else {
                            detailExpense = expense
                        }
                    },
                    onExpenseLongClick = { expense ->
                        actionSheetExpense = expense
                    },
                    onAddTransactionClick = {
                        showAddDialog = true
                    },
                    onScanSmsClick = {
                        navigateTo("SmsImport")
                    },
                    selectedMonth = selectedMonth,
                    availableMonths = availableMonths,
                    onMonthChange = {
                        selectedMonth = it
                    }
                )

            } else if (currentRoute == "Settings") {

                val todayBounds = com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.boundsFor(
                    com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod.TODAY
                )
                val monthBounds = com.subhashrelangi.arctrackr.engine.finance.FinancialPeriodEngine.boundsFor(
                    com.subhashrelangi.arctrackr.engine.finance.FinancialPeriod.CURRENT_MONTH
                )
                val todayTxnCount = expenses.count { todayBounds.contains(it.dateMillis) && !it.isPending }
                val thisMonthTxnCount = expenses.count { monthBounds.contains(it.dateMillis) && !it.isPending }

                com.subhashrelangi.arctrackr.ui.SettingsScreen(
                    onNavigate = {
                        navigateTo(it)
                    },
                    todayCount = todayTxnCount,
                    thisMonthCount = thisMonthTxnCount,
                    searchQuery = searchQuery,
                    onAddExpenseClick = {
                        showAddDialog = true
                    }
                )

            } else if (currentRoute == "ClearAllData") {

                com.subhashrelangi.arctrackr.ui.ClearAllDataScreen(
                    onNavigate = {
                        navigateTo(it)
                    },
                    onNavigateBack = {
                        navigateBack()
                    },
                    onClearData = {
                        val repo = com.subhashrelangi.arctrackr.settings.MonitoringSettingsRepository.getInstance(context)
                        val wasCompleted = repo.isInitialSmsImportCompleted()
                        scope.launch(Dispatchers.IO) {
                            try {
                                val db = com.subhashrelangi.arctrackr.data.AppDatabase.getDatabase(context)
                                db.expenseDao().clearAll()
                                db.knownFinancialAccountDao().deleteAll()
                                db.rejectedFinancialAccountDao().deleteAll()
                                db.userCategoryRuleDao().deleteAll()
                                db.merchantAliasDao().deleteAll()
                                db.budgetDao().clearAll()
                                db.budgetDao().clearAllAlertStates()
                                db.transactionCategoryDao().deleteCustomCategories()
                                try {
                                    db.openHelper.writableDatabase.execSQL("DELETE FROM deleted_transaction_tombstones;")
                                    db.openHelper.writableDatabase.execSQL("VACUUM;")
                                } catch (_: Exception) {}
                                com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager.invalidateCategoryCaches()

                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "All records wiped successfully", Toast.LENGTH_SHORT).show()
                                }
                            } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                SecureLogger.e("MainActivity", "Failed to clear all data", e)
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to clear all data", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        repo.setInitialSmsImportCompleted(wasCompleted)
                        navigateBack()
                    }
                )

            } else if (currentRoute == "SmsImport" || currentRoute == "SmsScan" || currentRoute == "SmsResult") {

                com.subhashrelangi.arctrackr.ui.SmsSetupScreen(
                    initialStartScanning = (currentRoute == "SmsScan"),
                    initialShowResult = (currentRoute == "SmsResult"),
                    onImportCompleted = {
                        settingsRepo.setSetupInProgress(false)
                        settingsRepo.setDemoMode(false)
                        settingsRepo.setInitialOnboardingCompleted(true)
                        SmsPermissionHelper.setInitialImportCompleted(context, true)
                        backStack = listOf("Home")
                    },
                    onNavigateToReview = {
                        settingsRepo.setSetupInProgress(false)
                        settingsRepo.setDemoMode(false)
                        settingsRepo.setInitialOnboardingCompleted(true)
                        SmsPermissionHelper.setInitialImportCompleted(context, true)
                        backStack = listOf("Home", "Review")
                    },
                    onSkipClick = {
                        scope.launch(Dispatchers.IO) {
                            com.subhashrelangi.arctrackr.data.MockData.clearDemoData(database)
                        }
                        settingsRepo.setSetupInProgress(false)
                        settingsRepo.setDemoMode(false)
                        settingsRepo.setInitialOnboardingCompleted(true)
                        SmsPermissionHelper.setInitialImportCompleted(context, true)
                        backStack = listOf("Home")
                    },
                    onBackClick = {
                        navigateBack()
                    }
                )

            } else if (currentRoute == "SettingsSmsImport") {

                com.subhashrelangi.arctrackr.ui.SettingsSmsImportScreen(
                    onNavigateBack = {
                        navigateBack()
                    },
                    onNavigateToLedger = {
                        backStack = listOf("Home", "Transactions")
                    }
                )

            } else if (currentRoute == "SupportedApps") {

                com.subhashrelangi.arctrackr.ui.SupportedAppsScreen(
                    onNavigateBack = {
                        navigateBack()
                    }
                )

            } else if (currentRoute == "Database") {

                com.subhashrelangi.arctrackr.ui.DatabaseScreen(
                    onNavigateBack = { navigateBack() }
                )

            } else if (currentRoute == "IgnoreRules") {

                com.subhashrelangi.arctrackr.ui.IgnoreRulesScreen(
                    onNavigateBack = { navigateBack() }
                )

            } else if (currentRoute == "NotificationSettings") {

                com.subhashrelangi.arctrackr.ui.NotificationSettingsScreen(
                    onNavigateBack = { navigateBack() }
                )

            } else if (currentRoute == "DeveloperOptions") {
                com.subhashrelangi.arctrackr.ui.DeveloperOptionsScreen(
                    onNavigate = { navigateTo(it) },
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "RegexPatterns") {
                com.subhashrelangi.arctrackr.ui.RegexPatternsScreen(
                    onAddPattern = { category ->
                        editingRegexRuleId = null
                        editingRegexRuleCategory = category
                        editingRegexTestMessage = null
                        navigateTo("EditRegexPattern")
                    },
                    onEditPattern = { rule ->
                        editingRegexRuleId = rule.id
                        editingRegexRuleCategory = rule.category
                        editingRegexTestMessage = rule.testMessage
                        navigateTo("EditRegexPattern")
                    },
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "EditRegexPattern") {
                com.subhashrelangi.arctrackr.ui.EditRegexPatternScreen(
                    ruleId = editingRegexRuleId,
                    defaultCategory = editingRegexRuleCategory,
                    initialTestMessage = editingRegexTestMessage,
                    onBack = { navigateBack() }
                )
            } else if (currentRoute == "FinancialAccounts") {
                com.subhashrelangi.arctrackr.ui.FinancialAccountsScreen(
                    onNavigateBack = { navigateBack() },
                    onNavigateToUnresolved = { navigateTo("UnresolvedTransactions") },
                    onNavigateToSmsImport = { navigateTo("SettingsSmsImport") },
                    onOpenAccountDetails = { accId ->
                        viewingAccountId = accId
                        navigateTo("AccountDetails")
                    },
                    onViewAccountTransactions = { accId ->
                        viewingAccountId = accId
                        navigateTo("AccountTransactions")
                    },
                    manager = reconciliationManager,
                    ownershipService = ownershipService
                )
            } else if (currentRoute == "AccountDetails") {
                com.subhashrelangi.arctrackr.ui.accounts.AccountDetailsScreen(
                    accountId = viewingAccountId ?: "",
                    onNavigateBack = { navigateBack() },
                    onViewAllTransactions = { accId ->
                        viewingAccountId = accId
                        navigateTo("AccountTransactions")
                    },
                    onNavigateToUnresolved = { navigateTo("UnresolvedTransactions") },
                    onNavigateToSmsImport = { navigateTo("SettingsSmsImport") },
                    onTransactionClick = { exp -> detailExpense = exp },
                    ownershipService = ownershipService
                )
            } else if (currentRoute == "UnresolvedTransactions") {
                com.subhashrelangi.arctrackr.ui.UnresolvedTransactionsScreen(
                    onNavigateBack = { navigateBack() },
                    manager = reconciliationManager,
                    transactionManager = transactionManager
                )
            } else if (currentRoute == "AccountTransactions") {
                com.subhashrelangi.arctrackr.ui.AccountTransactionsScreen(
                    accountId = viewingAccountId ?: "",
                    onNavigateBack = { navigateBack() },
                    manager = reconciliationManager,
                    ownershipService = ownershipService
                )
            } else if (currentRoute == "CategoryManagement") {
                com.subhashrelangi.arctrackr.ui.CategoryManagementScreen(
                    onNavigateBack = { navigateBack() },
                    onNavigateToRules = { navigateTo("CategoryRules") },
                    onNavigateToAliases = { navigateTo("MerchantAliases") },
                    onNavigateToApplyRules = {
                        applyingRuleId = null
                        navigateTo("ApplyCategoryRules")
                    }
                )
            } else if (currentRoute == "CategoryRules") {
                com.subhashrelangi.arctrackr.ui.CategoryRulesScreen(
                    onNavigateBack = { navigateBack() },
                    onNavigateToApplyRules = { ruleId ->
                        applyingRuleId = ruleId
                        navigateTo("ApplyCategoryRules")
                    }
                )
            } else if (currentRoute == "MerchantAliases") {
                com.subhashrelangi.arctrackr.ui.MerchantAliasesScreen(
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "RememberedMerchants") {
                com.subhashrelangi.arctrackr.ui.RememberedMerchantsScreen(
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "ApplyCategoryRules") {
                com.subhashrelangi.arctrackr.ui.HistoricalRuleApplicationScreen(
                    initialRuleId = applyingRuleId,
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "Analytics" || currentRoute == "Insights") {
                com.subhashrelangi.arctrackr.ui.AnalyticsScreen(
                    onNavigateBack = { navigateBack() },
                    showInternalHeader = (currentRoute == "Analytics"),
                    searchQuery = searchQuery,
                    onAddExpenseClick = { showAddDialog = true },
                    onAllCategoriesClick = { navigateTo("CategoryManagement") },
                    onManageRulesClick = { navigateTo("CategoryRules") },
                    isDemoMode = settingsRepo.isDemoMode(),
                    isSetupCompleted = settingsRepo.isInitialOnboardingCompleted() || settingsRepo.isInitialSmsImportCompleted(),
                    onStartSetup = { navigateTo("InitialOnboarding") },
                    onViewLedger = { navigateTo("Transactions") }
                )
            } else if (currentRoute == "Budgets") {
                com.subhashrelangi.arctrackr.ui.BudgetsScreen(
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "Backup") {
                com.subhashrelangi.arctrackr.ui.BackupScreen(
                    onNavigateBack = { navigateBack() }
                )
            } else if (currentRoute == "Pending" || currentRoute == "Review") {

                com.subhashrelangi.arctrackr.ui.review.ReviewPage(
                    expenses = displayedExpenses,
                    showHeader = false,
                    isDemoMode = settingsRepo.isDemoMode(),
                    isSetupCompleted = settingsRepo.isInitialOnboardingCompleted() || settingsRepo.isInitialSmsImportCompleted(),
                    searchQuery = searchQuery,
                    onSearchClick = {
                        isSearching = !isSearching
                    },
                    onAddExpenseClick = {
                        showAddDialog = true
                    },
                    onViewLedger = {
                        navigateTo("Transactions")
                    },
                    onStartSetup = {
                        navigateTo("InitialOnboarding")
                    },
                    onEditExpense = {
                        editExpense = it
                    }
                )

            } else if (currentRoute == "InitialOnboarding") {

                com.subhashrelangi.arctrackr.ui.InitialPageScreen(
                    onStartSetupClick = {
                        scope.launch(Dispatchers.IO) {
                            com.subhashrelangi.arctrackr.data.MockData.clearDemoData(database)
                        }
                        settingsRepo.setDemoMode(false)
                        settingsRepo.setSetupInProgress(true)
                        navigateTo("LocalFirstSetup")
                    },
                    onSkipToDashboardClick = {
                        // Demo mode: give access to all features with dummy data across all screens.
                        // DO NOT set initialOnboardingCompleted to true in persistent SharedPreferences!
                        // This guarantees that when the user closes the app and opens again, it returns to the Initial Setup page.
                        scope.launch(Dispatchers.IO) {
                            com.subhashrelangi.arctrackr.data.MockData.seedCompleteDemoData(database)
                        }
                        settingsRepo.setSetupInProgress(false)
                        settingsRepo.setDemoMode(true)
                        hasDismissedNotificationPermissionDialog = true
                        hasDismissedInitialSmsImportDialog = true
                        navigateTo("Home")
                        Toast.makeText(context, "Demo mode active with sample data", Toast.LENGTH_SHORT).show()
                    }
                )

            } else if (currentRoute == "LocalFirstSetup") {

                com.subhashrelangi.arctrackr.ui.LocalFirstSetupScreen(
                    onSetupCompleted = { autoScanSms ->
                        hasDismissedNotificationPermissionDialog = true
                        hasDismissedInitialSmsImportDialog = true
                        backStack = listOf("InitialOnboarding", "LocalFirstSetup", "SmsImport")
                    },
                    onSkipToDemoClick = {
                        scope.launch(Dispatchers.IO) {
                            com.subhashrelangi.arctrackr.data.MockData.seedCompleteDemoData(database)
                        }
                        settingsRepo.setSetupInProgress(false)
                        settingsRepo.setDemoMode(true)
                        hasDismissedNotificationPermissionDialog = true
                        hasDismissedInitialSmsImportDialog = true
                        navigateTo("Home")
                        Toast.makeText(context, "Demo mode active with sample data", Toast.LENGTH_SHORT).show()
                    },
                    onBackClick = {
                        if (backStack.size > 1) {
                            backStack = backStack.dropLast(1)
                        } else {
                            navigateTo("InitialOnboarding")
                        }
                    }
                )

            } else if (currentRoute != "Home") {

                Box(
                    modifier =
                        Modifier.fillMaxSize(),
                    contentAlignment =
                        Alignment.Center
                ) {

                    Text(
                        text =
                            "$currentRoute Screen Coming Soon!",
                        style =
                            MaterialTheme
                                .typography
                                .titleLarge
                    )
                }

            } else {

                // Keep refreshTrigger observed for manual refresh.
                val trigger = refreshTrigger

                com.subhashrelangi.arctrackr.ui.HomeScreenRedesign(
                    expenses = displayedExpenses,
                    isDemoMode = settingsRepo.isDemoMode(),
                    knownAccounts = knownAccounts,
                    rejectedAccounts = rejectedAccounts,
                    balanceObservations = balanceObservations,
                    accountMetadata = accountMetadataList,
                    showHeader = false,
                    onSearchClick = {
                        isSearching = !isSearching
                    },
                    onAddExpenseClick = {
                        showAddDialog = true
                    },
                    onReviewClick = {
                        navigateTo("Pending")
                    },
                    onAccountsClick = {
                        navigateTo("FinancialAccounts")
                    },
                    onScanSmsClick = {
                        navigateTo("SmsImport")
                    },
                    onBudgetsClick = {
                        navigateTo("Budgets")
                    },
                    onExportClick = {
                        navigateTo("Backup")
                    },
                    onViewAllClick = {
                        navigateTo("Transactions")
                    },
                    onExpenseClick = { expense ->
                        if (expense.isPending) {
                            showApproveDialog = expense
                        } else {
                            detailExpense = expense
                        }
                    },
                    onExpenseLongClick = { expense ->
                        actionSheetExpense = expense
                    }
                )
            }
        }

        if (showBottomNav) {
            val pendingCount = com.subhashrelangi.arctrackr.engine.finance.FinancialSummaryEngine.reviewCounts(expenses).pendingCount
            val destination = com.subhashrelangi.arctrackr.ui.core.ArcDestination.fromRoute(currentRoute)
            com.subhashrelangi.arctrackr.ui.core.ArcTrackrBottomNavigationBar(
                modifier = Modifier.align(Alignment.BottomCenter),
                currentDestination = destination,
                reviewBadgeCount = pendingCount,
                isStatic = true,
                onNavigate = { dest ->
                    navigateTo(dest.route)
                }
            )
        }
    }

        pendingRememberPrompt?.let { (savedExpense, targetCategoryId, targetCategoryName) ->
            val label = com.subhashrelangi.arctrackr.engine.category.MerchantIdentity.displayLabel(savedExpense.merchant)
            AlertDialog(
                onDismissRequest = { pendingRememberPrompt = null },
                title = { Text("Remember Merchant?") },
                text = {
                    Text("Remember $label as $targetCategoryName for future transactions? This applies globally on this device and won't change historical records.")
                },
                confirmButton = {
                    TextButton(onClick = {
                        pendingRememberPrompt = null
                        scope.launch(Dispatchers.IO) {
                            when (val result = preferenceLearner.rememberPreference(savedExpense.merchant, targetCategoryId)) {
                                is com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner.RememberResult.Saved -> {
                                    withContext(Dispatchers.Main) {
                                        lastUndoSnapshot = result.undoSnapshot
                                        undoBannerMessage = "Remembered $label as $targetCategoryName"
                                    }
                                }
                                is com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner.RememberResult.Rejected -> {
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(context, result.reason, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        }
                    }) {
                        Text("Always remember")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRememberPrompt = null }) {
                        Text("Just this time")
                    }
                }
            )
        }

        lastUndoSnapshot?.let { snapshot ->
            val bannerText = undoBannerMessage ?: "Preference saved"
            AlertDialog(
                onDismissRequest = {
                    lastUndoSnapshot = null
                    undoBannerMessage = null
                },
                title = { Text("Preference Saved") },
                text = { Text("$bannerText. Future matching transactions will use this category automatically.") },
                confirmButton = {
                    TextButton(onClick = {
                        lastUndoSnapshot = null
                        undoBannerMessage = null
                    }) {
                        Text("Done")
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        lastUndoSnapshot = null
                        undoBannerMessage = null
                        scope.launch(Dispatchers.IO) {
                            val undoRes = preferenceLearner.undoPreference(snapshot)
                            withContext(Dispatchers.Main) {
                                val msg = when (undoRes) {
                                    is com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner.UndoResult.Restored ->
                                        "Undid preference (this transaction's category was kept)"
                                    is com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner.UndoResult.SkippedNewerEdit ->
                                        undoRes.reason
                                    is com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner.UndoResult.Failed ->
                                        undoRes.reason
                                }
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }) {
                        Text("Undo")
                    }
                }
            )
        }

        if (showAddDialog) {
            AddExpenseDialog(
                initialAmount = "",
                initialMerchant = "",
                initialType = "Debit",
                initialNote = "",
                initialDateMillis = System.currentTimeMillis(),
                knownAccounts = knownAccounts,
                allCategories = allCategories,
                recentMerchants = recentMerchants,
                onDismiss = {
                    showAddDialog = false
                },
                onAddFull = { amount, merchant, type, tag, note, dateMillis, accountId, accountSuffix, categoryId ->
                    val newExpense = Expense(
                        id = 0,
                        amount = amount,
                        merchant = merchant,
                        dateMillis = dateMillis,
                        type = type,
                        notificationKey = UUID.randomUUID().toString(),
                        isPending = false,
                        rawText = "Manual Entry",
                        tag = tag,
                        note = note,
                        source = "MANUAL",
                        accountId = accountId,
                        accountSuffix = accountSuffix,
                        categoryId = categoryId,
                        categorySource = if (categoryId != null) CategorySource.USER_ASSIGNED else CategorySource.NONE
                    )
                    scope.launch(Dispatchers.IO) {
                        try {
                            val id = expenseDao.insert(newExpense)
                            if (id <= 0) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to save transaction", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                BudgetAlertTrigger.onTransactionCommitted(context, newExpense.copy(id = id.toInt()))
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to insert manual expense", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to save transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    showAddDialog = false
                },
                onAdd = { amount, merchant, type, tag, note, dateMillis ->
                    val newExpense = Expense(
                        id = 0,
                        amount = amount,
                        merchant = merchant,
                        dateMillis = dateMillis,
                        type = type,
                        notificationKey = UUID.randomUUID().toString(),
                        isPending = false,
                        rawText = "Manual Entry",
                        tag = tag,
                        note = note,
                        source = "MANUAL"
                    )
                    scope.launch(Dispatchers.IO) {
                        try {
                            val id = expenseDao.insert(newExpense)
                            if (id <= 0) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to save transaction", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                BudgetAlertTrigger.onTransactionCommitted(context, newExpense.copy(id = id.toInt()))
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to insert manual expense", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to save transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    showAddDialog = false
                }
            )
        }

        showApproveDialog?.let { pendingExpense ->
            AddExpenseDialog(
                initialAmount = if (pendingExpense.amount > 0) pendingExpense.amount.toString() else "",
                initialMerchant = if (pendingExpense.merchant.isNotBlank()) pendingExpense.merchant else "Unknown Merchant",
                initialType = pendingExpense.type ?: "Debit",
                initialTag = pendingExpense.tag ?: "",
                initialNote = pendingExpense.note ?: "",
                initialDateMillis = pendingExpense.dateMillis,
                rawText = pendingExpense.rawText,
                knownAccounts = knownAccounts,
                allCategories = allCategories,
                recentMerchants = recentMerchants,
                onDismiss = {
                    showApproveDialog = null
                },
                onDelete = {
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = transactionManager.deleteTransaction(pendingExpense.id)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to delete pending transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    showApproveDialog = null
                },
                onAddFull = { amount, merchant, type, tag, note, dateMillis, accountId, accountSuffix, categoryId ->
                    val updated = pendingExpense.copy(
                        amount = amount,
                        merchant = merchant,
                        type = type,
                        tag = tag,
                        note = note,
                        dateMillis = dateMillis,
                        accountId = accountId ?: pendingExpense.accountId,
                        accountSuffix = accountSuffix ?: pendingExpense.accountSuffix,
                        categoryId = categoryId ?: pendingExpense.categoryId,
                        categorySource = if (categoryId != null) CategorySource.USER_ASSIGNED else pendingExpense.categorySource,
                        isPending = false
                    )
                    scope.launch(Dispatchers.IO) {
                        try {
                            val count = expenseDao.update(updated)
                            if (count <= 0) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to approve transaction", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                                BudgetAlertTrigger.onTransactionCommitted(context, updated)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to approve pending transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to approve transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    showApproveDialog = null
                },
                onAdd = { amount, merchant, type, tag, note, dateMillis ->
                    val updated = pendingExpense.copy(
                        amount = amount,
                        merchant = merchant,
                        type = type,
                        tag = tag,
                        note = note,
                        dateMillis = dateMillis,
                        isPending = false
                    )
                    scope.launch(Dispatchers.IO) {
                        try {
                            val count = expenseDao.update(updated)
                            if (count <= 0) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to approve transaction", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                                BudgetAlertTrigger.onTransactionCommitted(context, updated)
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to approve pending transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to approve transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    showApproveDialog = null
                }
            )
        }

        if (showCompleteAllDialog) {
            val pendingExpenses = expenses.filter { it.isPending }
            ArcConfirmationBottomSheet(
                title = "Complete all pending transactions?",
                message = "This will approve all ${pendingExpenses.size} pending transactions currently waiting for review and commit them to the ledger.",
                confirmText = "Complete All",
                cancelText = "Cancel",
                icon = Icons.Outlined.CheckCircle,
                iconColor = com.subhashrelangi.arctrackr.ui.theme.ArcColors.Primary,
                isDestructive = false,
                onConfirm = {
                    showCompleteAllDialog = false
                    val toComplete = expenses.filter { it.isPending }
                    val ids = toComplete.map { it.id }
                    if (ids.isEmpty()) return@ArcConfirmationBottomSheet
                    scope.launch {
                        try {
                            val approved = withContext(Dispatchers.IO) {
                                expenseDao.approvePendingAndReturn(ids)
                            }
                            if (approved.isNotEmpty()) {
                                com.subhashrelangi.arctrackr.engine.finance.StartupBalanceRecoveryCheckpoint.markDirtyGlobal()
                            }
                            BudgetAlertTrigger.onTransactionsCommitted(context, approved)
                            refreshTrigger++
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Completed ${approved.size} pending transactions", Toast.LENGTH_SHORT).show()
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to batch approve pending transactions", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to complete pending transactions", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onDismiss = { showCompleteAllDialog = false }
            )
        }

        actionSheetExpense?.let { sheetExpense ->

            com.subhashrelangi.arctrackr.ui.TransactionActionSheet(

                expense = sheetExpense,

                onDismiss = {
                    actionSheetExpense = null
                },

                onEdit = {
                    editExpense = sheetExpense
                    actionSheetExpense = null
                },

                onDelete = {
                    deleteConfirmExpense = sheetExpense
                    actionSheetExpense = null
                }
            )
        }

        detailExpense?.let { expenseToShow ->
            TransactionDetailDialog(
                expense = expenseToShow,
                initialEditMode = false,
                closeOnBackOrSave = false,
                knownAccounts = knownAccounts,
                allCategories = allCategories,
                recentMerchants = recentMerchants,
                onDismiss = {
                    detailExpense = null
                },
                onSaveEdit = { updatedExpense ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = transactionManager.updateTransaction(updatedExpense)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to update transaction", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                val saved = res.getOrThrow()
                                val newCatId = saved.categoryId
                                val categoryChanged = newCatId != null && newCatId != expenseToShow.categoryId
                                if (categoryChanged && preferenceLearner.shouldOfferToRemember(saved, newCatId)) {
                                    val catName = allCategories.find { it.id == newCatId }?.name ?: saved.tag ?: newCatId
                                    withContext(Dispatchers.Main) {
                                        pendingRememberPrompt = Triple(saved, newCatId, catName)
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to update transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to update transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    detailExpense = null
                },
                onAssignAccount = { expenseId, targetAccountId ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = reconciliationManager.assignAccount(expenseId, targetAccountId)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to assign account", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to assign account", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to assign account", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onReassignAccount = { expenseId, newAccountId ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = reconciliationManager.reassignAccount(expenseId, newAccountId)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to reassign account", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to reassign account", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to reassign account", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onUnlinkAccount = { expenseId ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = reconciliationManager.unlinkAccount(expenseId)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to unlink account", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to unlink account", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to unlink account", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onDelete = { expenseToDelete ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = transactionManager.deleteTransaction(expenseToDelete.id)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to delete transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    detailExpense = null
                }
            )
        }

        editExpense?.let { expenseToEdit ->
            TransactionDetailDialog(
                expense = expenseToEdit,
                initialEditMode = true,
                closeOnBackOrSave = true,
                knownAccounts = knownAccounts,
                allCategories = allCategories,
                recentMerchants = recentMerchants,
                onDismiss = {
                    editExpense = null
                },
                onSaveEdit = { updatedExpense ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = transactionManager.updateTransaction(updatedExpense)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to update transaction", Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                val saved = res.getOrThrow()
                                val newCatId = saved.categoryId
                                val categoryChanged = newCatId != null && newCatId != expenseToEdit.categoryId
                                if (categoryChanged && preferenceLearner.shouldOfferToRemember(saved, newCatId)) {
                                    val catName = allCategories.find { it.id == newCatId }?.name ?: saved.tag ?: newCatId
                                    withContext(Dispatchers.Main) {
                                        pendingRememberPrompt = Triple(saved, newCatId, catName)
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to update transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to update transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    editExpense = null
                },
                onAssignAccount = { expenseId, targetAccountId ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = reconciliationManager.assignAccount(expenseId, targetAccountId)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to assign account", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to assign account", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to assign account", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onReassignAccount = { expenseId, newAccountId ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = reconciliationManager.reassignAccount(expenseId, newAccountId)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to reassign account", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to reassign account", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to reassign account", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onUnlinkAccount = { expenseId ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = reconciliationManager.unlinkAccount(expenseId)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to unlink account", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to unlink account", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to unlink account", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onDelete = { expenseToDelete ->
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = transactionManager.deleteTransaction(expenseToDelete.id)
                            if (res.isFailure) {
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to delete transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    editExpense = null
                }
            )
        }

        deleteConfirmExpense?.let { expenseToDelete ->
            val isCredit = expenseToDelete.type.equals("Credit", ignoreCase = true)
            val sign = if (isCredit) "+" else "-"
            DarkDeleteConfirmDialog(
                expense = expenseToDelete,
                sign = sign,
                onConfirm = {
                    val idToDelete = expenseToDelete.id
                    deleteConfirmExpense = null
                    scope.launch(Dispatchers.IO) {
                        try {
                            val res = transactionManager.deleteTransaction(idToDelete)
                            withContext(Dispatchers.Main) {
                                if (res.isSuccess) {
                                    Toast.makeText(context, "Transaction deleted", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                                }
                            }
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            SecureLogger.e("MainActivity", "Failed to delete transaction", e)
                            withContext(Dispatchers.Main) {
                                Toast.makeText(context, "Failed to delete transaction", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
                onDismiss = { deleteConfirmExpense = null }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ExpenseItemRow(
    expense: Expense,
    isLast: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {}
) {

    val dateFormat =
        SimpleDateFormat(
            "MMM dd, HH:mm",
            Locale.getDefault()
        )

    val dateString =
        dateFormat.format(
            Date(expense.dateMillis)
        )

    val isCredit =
        expense.type == "Credit"

    val iconBgColor =
        if (isCredit) {
            Color(0xFFE8F5E9)
        } else {
            Color(0xFFFFEBEE)
        }

    val iconColor =
        if (isCredit) {
            Color(0xFF4CAF50)
        } else {
            Color(0xFFF44336)
        }

    val icon =
        if (isCredit) {
            Icons.Filled.KeyboardArrowUp
        } else {
            Icons.Filled.KeyboardArrowDown
        }

    val amountColor =
        if (isCredit) {
            Color(0xFF4CAF50)
        } else {
            Color(0xFFD32F2F)
        }

    val sign =
        if (isCredit) {
            "+"
        } else {
            "-"
        }

    Surface(

        modifier =
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = onLongClick
                ),

        color =
            Color.Transparent

    ) {

        Column {

            Row(

                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = 16.dp,
                        vertical = 12.dp
                    ),

                verticalAlignment =
                    Alignment.CenterVertically

            ) {

                Box(

                    modifier = Modifier
                        .size(44.dp)
                        .background(
                            iconBgColor,
                            CircleShape
                        ),

                    contentAlignment =
                        Alignment.Center

                ) {

                    Icon(
                        imageVector = icon,
                        contentDescription =
                            expense.type,
                        tint = iconColor,
                        modifier =
                            Modifier.size(24.dp)
                    )
                }

                Spacer(
                    modifier =
                        Modifier.width(16.dp)
                )

                Column(
                    modifier =
                        Modifier.weight(1f)
                ) {

                    Text(
                        text =
                            expense.merchant.ifBlank { "Unknown" },
                        fontWeight =
                            FontWeight.Bold,
                        fontSize = 15.sp,
                        color =
                            Color(0xFF1E1E1E)
                    )

                    Text(

                        text =
                            dateString +
                                    if (
                                        expense.tag != null
                                    ) {
                                        " \u2022 ${expense.tag}"
                                    } else {
                                        ""
                                    } +
                                    if (
                                        !expense.note
                                            .isNullOrBlank()
                                    ) {
                                        " \u2022 ${expense.note}"
                                    } else {
                                        ""
                                    },

                        fontSize = 13.sp,

                        color =
                            Color(0xFF757575)
                    )
                }

                Column(
                    horizontalAlignment =
                        Alignment.End
                ) {

                    Text(
                        text =
                            "$sign\u20B9${expense.amount}",
                        fontWeight =
                            FontWeight.Bold,
                        fontSize = 15.sp,
                        color =
                            amountColor
                    )

                    Text(
                        text =
                            expense.type,
                        fontSize = 13.sp,
                        color =
                            Color(0xFF757575)
                    )
                }
            }

            if (!isLast) {

                HorizontalDivider(

                    modifier =
                        Modifier.padding(
                            start = 76.dp,
                            end = 16.dp
                        ),

                    color =
                        Color(0xFFF5F5F5),

                    thickness = 1.dp
                )
            }
        }
    }
}
