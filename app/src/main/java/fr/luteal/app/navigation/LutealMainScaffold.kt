package fr.luteal.app.navigation

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Today
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.Density
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import fr.luteal.app.EntrySaveState
import fr.luteal.app.LutealViewModel
import fr.luteal.app.R
import fr.luteal.core.model.ObservationCatalog
import fr.luteal.core.model.TemperatureUnit
import fr.luteal.core.model.UserRole
import java.time.LocalDate

@Composable
fun LutealMainScaffold(
    widgetDestination: String? = null,
    onWidgetDestinationConsumed: () -> Unit = {},
    pendingImportJson: String? = null,
    onPendingImportConsumed: () -> Unit = {},
    viewModel: LutealViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var selectedDestination by rememberSaveable { mutableStateOf(LutealDestination.TODAY) }
    var editorRequest by remember { mutableStateOf<EditorRequest?>(null) }
    var showBackfillDialog by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val settingsViewModel: SettingsViewModel = hiltViewModel()
    val context = LocalContext.current
    val saveError = stringResource(R.string.save_error)
    val saveSuccess = stringResource(R.string.save_success_local)
    val userRole = UserRole.fromName(uiState.preferences.userRole)
    val isDuoEnabled = uiState.preferences.duoEnabled
    val destinations = visibleDestinations(userRole, isDuoEnabled)
    val currentDestination = selectedDestination.takeIf { it in destinations } ?: defaultDestination(userRole)

    LaunchedEffect(destinations) {
        if (selectedDestination !in destinations) {
            selectedDestination = defaultDestination(userRole)
        }
    }

    LaunchedEffect(pendingImportJson, uiState.preferences.hasCompletedOnboarding) {
        val json = pendingImportJson ?: return@LaunchedEffect
        if (!uiState.preferences.hasCompletedOnboarding) return@LaunchedEffect

        selectedDestination = LutealDestination.SETTINGS
        settingsViewModel.inspectBackupJson(json)
        onPendingImportConsumed()
    }

    // Widget requests survive a cold start and wait until onboarding is
    // complete. They navigate only; health data is still edited and confirmed
    // inside the app.
    LaunchedEffect(widgetDestination, uiState.preferences.hasCompletedOnboarding) {
        val destination = widgetDestination ?: return@LaunchedEffect
        if (!uiState.preferences.hasCompletedOnboarding) return@LaunchedEffect
        when (destination) {
            fr.luteal.app.MainActivity.WIDGET_DESTINATION_TODAY -> {
                selectedDestination = defaultDestination(userRole)
            }
            fr.luteal.app.MainActivity.WIDGET_DESTINATION_TODAY_EDITOR -> {
                if (userRole == UserRole.PARTNER_VIEWER) {
                    selectedDestination = LutealDestination.DUO
                } else {
                    selectedDestination = LutealDestination.TODAY
                    viewModel.clearEntrySaveState()
                    editorRequest = EditorRequest(uiState.today, startPeriodIntent = false)
                }
            }
            // The Duo widget and partner alerts only exist for someone in a
            // Duo, so opening one turns the tab back on rather than landing
            // on a destination that is not there.
            fr.luteal.app.MainActivity.WIDGET_DESTINATION_DUO -> {
                if (!isDuoEnabled) viewModel.setDuoEnabled(true)
                selectedDestination = LutealDestination.DUO
            }
        }
        onWidgetDestinationConsumed()
    }

    LaunchedEffect(uiState.operationFailed) {
        if (uiState.operationFailed) {
            snackbarHostState.showSnackbar(saveError)
            viewModel.clearOperationError()
        }
    }

    LaunchedEffect(uiState.entrySaveState) {
        if (uiState.entrySaveState == EntrySaveState.SUCCESS) {
            editorRequest = null
            snackbarHostState.showSnackbar(saveSuccess)
            viewModel.clearEntrySaveState()
        }
    }

    if (uiState.isInitializing) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { }
    } else if (!uiState.preferences.hasCompletedOnboarding) {
        OnboardingScreen(
            onComplete = { role, focusMap, ageBandId ->
                viewModel.completeOnboarding(role, focusMap, ageBandId)
            }
        )
    } else {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    LutealBottomNavigationBar(
                        selectedDestination = currentDestination,
                        onSelectDestination = { selectedDestination = it },
                        destinations = destinations
                    )
                }
            ) { contentPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Box(modifier = Modifier.fillMaxSize().widthIn(max = 760.dp)) {
                        when (currentDestination) {
                            LutealDestination.TODAY -> TodayScreen(
                                state = uiState,
                                onStartPeriod = {
                                    viewModel.clearEntrySaveState()
                                    editorRequest = EditorRequest(uiState.today, startPeriodIntent = true)
                                },
                                onEditToday = {
                                    viewModel.clearEntrySaveState()
                                    editorRequest = EditorRequest(uiState.today, startPeriodIntent = false)
                                },
                                onBackfillCycle = { showBackfillDialog = true },
                                onTogglePillTakenToday = viewModel::setPillTakenToday
                            )
                            LutealDestination.JOURNAL -> JournalScreen(
                                state = uiState,
                                onSelectDate = {
                                    viewModel.clearEntrySaveState()
                                    editorRequest = EditorRequest(it, startPeriodIntent = false)
                                },
                                onEditCycle = { cycleId, newStartDate ->
                                    viewModel.editCycleStartDate(cycleId, newStartDate)
                                },
                                onDeleteCycle = { cycleId ->
                                    viewModel.deleteCycle(cycleId)
                                },
                                onToggleCycleExclusion = { cycleId, isExcluded, reason ->
                                    viewModel.toggleCycleExclusion(cycleId, isExcluded, reason)
                                },
                                onExportClinicalReport = viewModel::exportClinicalReport,
                                onStartPeriod = {
                                    viewModel.clearEntrySaveState()
                                    editorRequest = EditorRequest(uiState.today, startPeriodIntent = true)
                                },
                                onTogglePillTakenOnDate = viewModel::setPillTakenOnDate
                            )
                            LutealDestination.DUO -> DuoScreen(
                                userRole = userRole,
                                onOpenSettings = {
                                    selectedDestination = LutealDestination.SETTINGS
                                }
                            )
                            LutealDestination.SETTINGS -> SettingsScreen(viewModel = settingsViewModel)
                        }
                    }
                }
            }
        }
    }

    if (showBackfillDialog) {
        BackfillCycleDialog(
            existingCycleStarts = uiState.cycles.map { it.startDate }.toSet(),
            onConfirm = { startDate ->
                viewModel.addBackfilledCycle(startDate)
                showBackfillDialog = false
            },
            onDismiss = { showBackfillDialog = false }
        )
    }

    editorRequest?.let { req ->
        DailyEntrySheet(
            date = req.date,
            existingEntry = uiState.entries.firstOrNull { it.date == req.date },
            previousDayEntry = uiState.entries.firstOrNull { it.date == req.date.minusDays(1) },
            existingBiomarker = uiState.biomarkers.firstOrNull { it.date == req.date },
            temperatureUnit = TemperatureUnit.entries.firstOrNull {
                it.name == uiState.preferences.temperatureUnit
            } ?: TemperatureUnit.CELSIUS,
            currentCycle = uiState.currentCycle,
            offeredSymptomIds = ObservationCatalog.symptomIdsFor(
                uiState.preferences.declaredContexts
            ),
            startPeriodIntent = req.startPeriodIntent,
            isSaving = uiState.entrySaveState == EntrySaveState.SAVING,
            saveFailed = uiState.entrySaveState == EntrySaveState.FAILED,
            onDismiss = {
                viewModel.clearEntrySaveState()
                editorRequest = null
            },
            onSave = viewModel::saveEntry
        )
    }
}

@Composable
internal fun LutealBottomNavigationBar(
    selectedDestination: LutealDestination,
    onSelectDestination: (LutealDestination) -> Unit,
    modifier: Modifier = Modifier,
    destinations: List<LutealDestination> = LutealDestination.entries
) {
    val currentDensity = LocalDensity.current
    val useCompactNavigationLabels = currentDensity.fontScale >= 1.5f

    // Clamping the density fontScale inside the navigation bar to 1.3f
    // ensures all 4 destination labels stay complete without ellipsis truncation
    // at 200% Android system font scale. The icon contentDescription preserves
    // the full accessible destination name for screen readers.
    CompositionLocalProvider(
        LocalDensity provides Density(
            density = currentDensity.density,
            fontScale = currentDensity.fontScale.coerceAtMost(1.3f)
        )
    ) {
        NavigationBar(
            containerColor = MaterialTheme.colorScheme.surface,
            modifier = modifier
        ) {
            destinations.forEach { destination ->
                val visibleLabelRes = if (
                    useCompactNavigationLabels && destination == LutealDestination.TODAY
                ) {
                    R.string.nav_today_compact
                } else {
                    destination.labelRes
                }
                val isSelected = destination == selectedDestination
                NavigationBarItem(
                    selected = isSelected,
                    onClick = { onSelectDestination(destination) },
                    icon = {
                        Icon(
                            imageVector = if (isSelected) destination.selectedIcon else destination.unselectedIcon,
                            contentDescription = stringResource(destination.labelRes)
                        )
                    },
                    label = {
                        Text(
                            text = stringResource(visibleLabelRes),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    colors = NavigationBarItemDefaults.colors(
                        indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                        selectedIconColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selectedTextColor = MaterialTheme.colorScheme.primary,
                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
        }
    }
}

internal fun visibleDestinations(
    userRole: UserRole = UserRole.PRIMARY_TRACKER,
    isDuoEnabled: Boolean = true
): List<LutealDestination> = when (userRole) {
    UserRole.PARTNER_VIEWER -> listOf(LutealDestination.DUO, LutealDestination.SETTINGS)
    UserRole.PRIMARY_TRACKER -> LutealDestination.entries.filter { it != LutealDestination.DUO || isDuoEnabled }
}

internal fun defaultDestination(userRole: UserRole): LutealDestination = when (userRole) {
    UserRole.PARTNER_VIEWER -> LutealDestination.DUO
    UserRole.PRIMARY_TRACKER -> LutealDestination.TODAY
}

private data class EditorRequest(
    val date: LocalDate,
    val startPeriodIntent: Boolean
)

internal enum class LutealDestination(
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    TODAY(R.string.nav_today, Icons.Rounded.Today, Icons.Rounded.CalendarToday),
    JOURNAL(R.string.nav_journal, Icons.AutoMirrored.Rounded.MenuBook, Icons.AutoMirrored.Outlined.MenuBook),
    DUO(R.string.nav_duo, Icons.Rounded.Favorite, Icons.Rounded.FavoriteBorder),
    SETTINGS(R.string.nav_settings, Icons.Rounded.Settings, Icons.Outlined.Settings);

    val icon: ImageVector get() = selectedIcon
}
