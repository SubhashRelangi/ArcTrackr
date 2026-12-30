package com.subhashrelangi.arctrackr.ui

import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.subhashrelangi.arctrackr.data.AppDatabase
import com.subhashrelangi.arctrackr.data.TransactionCategory
import com.subhashrelangi.arctrackr.data.UserCategoryRule
import com.subhashrelangi.arctrackr.engine.category.MerchantIdentity
import com.subhashrelangi.arctrackr.engine.category.MerchantPreferenceLearner
import com.subhashrelangi.arctrackr.engine.persistence.TransactionPersistenceManager
import com.subhashrelangi.arctrackr.ui.theme.ArcColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Minimal management interface for explicitly remembered ArcMind merchant preferences
 * (Settings -> ArcMind -> Remembered merchants).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RememberedMerchantsScreen(
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { AppDatabase.getDatabase(context) }
    val learner = remember {
        TransactionPersistenceManager.ensureInitialized(db)
        MerchantPreferenceLearner(
            ruleDao = db.userCategoryRuleDao(),
            categoryDao = db.transactionCategoryDao(),
            ruleManager = TransactionPersistenceManager.ruleManager!!
        )
    }

    val preferences by learner.getRememberedPreferencesFlow().collectAsState(initial = emptyList())
    val activeCategories by db.transactionCategoryDao().getActiveFlow().collectAsState(initial = emptyList())
    val allCategories by db.transactionCategoryDao().getAllFlow().collectAsState(initial = emptyList())
    val categoryMap = remember(allCategories) { allCategories.associateBy { it.id } }

    var searchQuery by remember { mutableStateOf("") }
    var editingPref by remember { mutableStateOf<UserCategoryRule?>(null) }
    var showClearDialog by remember { mutableStateOf(false) }

    val filtered = remember(preferences, searchQuery, categoryMap) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) preferences
        else preferences.filter { pref ->
            pref.pattern.lowercase().contains(q) ||
                (pref.name?.lowercase()?.contains(q) == true) ||
                (categoryMap[pref.categoryId]?.name?.lowercase()?.contains(q) == true)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Remembered Merchants", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                        Text(
                            "ArcMind • Offline Global Preferences",
                            fontSize = 11.5.sp,
                            color = ArcColors.TextSecondary
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (preferences.isNotEmpty()) {
                        IconButton(onClick = { showClearDialog = true }) {
                            Icon(Icons.Outlined.DeleteSweep, contentDescription = "Clear remembered merchants")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = ArcColors.Background)
            )
        },
        containerColor = ArcColors.Background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = ArcColors.SurfaceMuted,
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            ) {
                Text(
                    text = "These preferences stay strictly on this device and apply globally to future transactions only. Historical transactions, manual rules, and unrelated aliases are never changed.",
                    fontSize = 12.sp,
                    color = ArcColors.TextSecondary,
                    modifier = Modifier.padding(12.dp)
                )
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text("Search remembered merchants") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)
            )

            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            Icons.Outlined.AutoAwesome,
                            contentDescription = null,
                            tint = ArcColors.TextSecondary,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (preferences.isEmpty()) "No remembered merchants yet" else "No matching preferences",
                            fontWeight = FontWeight.Medium,
                            color = ArcColors.TextPrimary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Edit a transaction category and choose \"Always remember\".",
                            fontSize = 12.5.sp,
                            color = ArcColors.TextSecondary
                        )
                    }
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp)
                ) {
                    items(filtered, key = { it.id }) { pref ->
                        val cat = categoryMap[pref.categoryId]
                        val label = pref.name?.removePrefix("${MerchantIdentity.LEARNED_RULE_NAME_PREFIX}: ")?.trim()
                            ?.ifBlank { pref.pattern } ?: pref.pattern
                        val catArchived = cat == null || cat.isArchived

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = ArcColors.Surface,
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = ArcColors.TextPrimary)
                                    Text(
                                        text = buildString {
                                            append(cat?.name ?: "Deleted Category")
                                            if (catArchived) append(" (inactive)")
                                            append(" • Global")
                                        },
                                        fontSize = 12.sp,
                                        color = if (catArchived) ArcColors.Warning else ArcColors.TextSecondary
                                    )
                                }
                                IconButton(onClick = { editingPref = pref }) {
                                    Icon(Icons.Outlined.Edit, contentDescription = "Change category")
                                }
                                Switch(
                                    checked = pref.isEnabled && !catArchived,
                                    enabled = !catArchived,
                                    onCheckedChange = { enabled ->
                                        scope.launch(Dispatchers.IO) {
                                            val res = learner.setPreferenceEnabled(pref.id, enabled)
                                            if (res.isFailure) {
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(context, res.exceptionOrNull()?.message ?: "Could not update preference", Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                        }
                                    }
                                )
                                IconButton(onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        learner.removePreference(pref.id)
                                        withContext(Dispatchers.Main) {
                                            Toast.makeText(context, "Removed '$label'", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Remove preference")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    editingPref?.let { pref ->
        AlertDialog(
            onDismissRequest = { editingPref = null },
            title = { Text("Change Category") },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(activeCategories, key = { it.id }) { cat: TransactionCategory ->
                        TextButton(
                            onClick = {
                                editingPref = null
                                scope.launch(Dispatchers.IO) {
                                    val res = learner.updatePreferenceCategory(pref.id, cat.id)
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(
                                            context,
                                            if (res.isSuccess) "Updated to ${cat.name}" else (res.exceptionOrNull()?.message ?: "Update failed"),
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(cat.name, color = ArcColors.TextPrimary)
                                if (cat.id == pref.categoryId) {
                                    Icon(Icons.Outlined.Check, contentDescription = null, tint = ArcColors.Primary)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { editingPref = null }) { Text("Close") }
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear Remembered Merchants?") },
            text = {
                Text("This removes all learned ArcMind merchant preferences. Manually created category rules, unrelated aliases, and historical transactions will remain untouched.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showClearDialog = false
                    scope.launch(Dispatchers.IO) {
                        val removed = learner.clearLearnedPreferences()
                        withContext(Dispatchers.Main) {
                            Toast.makeText(context, "Cleared $removed remembered merchant${if (removed == 1) "" else "s"}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) { Text("Cancel") }
            }
        )
    }
}
