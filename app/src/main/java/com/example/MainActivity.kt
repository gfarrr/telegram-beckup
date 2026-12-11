package com.example

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.automirrored.outlined.ListAlt
import androidx.compose.material.icons.filled.CollectionsBookmark
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.CollectionsBookmark
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.media.MusicPlaybackService
import com.example.ui.MainBackupViewModel
import com.example.ui.components.LiquidGlassBackdrop
import com.example.ui.components.LiquidGlassBottomBar
import com.example.ui.components.LiquidGlassSnackbar
import com.example.ui.components.LiquidNavItem
import com.example.ui.screens.ActivityAndQueueScreen
import com.example.ui.screens.BackupItemDetailDialog
import com.example.ui.screens.BatchDeleteCollectionItemsDialog
import com.example.ui.screens.BotPairingDialog
import com.example.ui.screens.CollectionScreen
import com.example.ui.screens.DeleteCollectionItemDialog
import com.example.ui.screens.DuplicateConfirmationDialog
import com.example.ui.screens.HomeDashboardScreen
import com.example.ui.screens.InAppMediaPreviewDialog
import com.example.ui.screens.LiquidMusicMiniPlayerBar
import com.example.ui.screens.OldFilesApprovalDialog
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.TelegramAutoBackupTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    @Volatile
    private var wasInactiveInBackground: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val backupViewModel: MainBackupViewModel = viewModel()
            val settings by backupViewModel.settingsState.collectAsStateWithLifecycle()
            val isLowEndDevice = remember(applicationContext) {
                ServiceLocator.getInstance(applicationContext).devicePerformanceProfile.isLowEndDevice
            }
            val systemDark = isSystemInDarkTheme()
            val useDarkBars = when (settings.darkThemeMode) {
                "LIGHT" -> false
                "SYSTEM" -> systemDark
                else -> true
            }
            LaunchedEffect(useDarkBars) {
                val barStyle = if (useDarkBars) {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.light(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    )
                }
                enableEdgeToEdge(
                    statusBarStyle = barStyle,
                    navigationBarStyle = barStyle
                )
            }

            TelegramAutoBackupTheme(
                themeMode = settings.darkThemeMode,
                colorPresetName = settings.themeColorPreset,
                isLowEndDevice = isLowEndDevice
            ) {
                TelegramAutoBackupApp(viewModel = backupViewModel)
            }
        }
        handleMusicNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleMusicNotificationIntent(intent)
    }

    private fun handleMusicNotificationIntent(targetIntent: Intent?) {
        if (targetIntent?.getBooleanExtra(MusicPlaybackService.EXTRA_OPEN_ACTIVE_MUSIC_PLAYER, false) == true) {
            targetIntent.removeExtra(MusicPlaybackService.EXTRA_OPEN_ACTIVE_MUSIC_PLAYER)
            runCatching {
                ViewModelProvider(this)[MainBackupViewModel::class.java].reopenActiveMusicPlayer()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        handleMusicNotificationIntent(intent)
        val appCtx = applicationContext
        val locator = ServiceLocator.getInstance(appCtx)
        val resumedFromBackground = wasInactiveInBackground
        wasInactiveInBackground = false
        if (resumedFromBackground) {
            runCatching {
                ViewModelProvider(this)[MainBackupViewModel::class.java].onAppResumedFromBackground()
            }
        }
        if (Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            runCatching {
                com.example.worker.BackupForegroundService.dismissCompletionNotification(appCtx)
                com.example.worker.BackupForegroundService.ensureStandbyNotificationActive(appCtx)
            }
        }
        locator.engineScope.launch {
            runCatching {
                com.example.worker.BackupForegroundService.dismissCompletionNotification(appCtx)
                com.example.worker.BackupForegroundService.ensureStandbyNotificationActive(appCtx)
                locator.startBackgroundAutoBackupEngine(triggerRecoveryScan = true)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        wasInactiveInBackground = true
        ServiceLocator.getInstance(applicationContext).onAppMovedToBackground()
    }
}

private const val ROUTE_HOME = "beranda"
private const val ROUTE_COLLECTION = "koleksi"
private const val ROUTE_ACTIVITY = "aktivitas"
private const val ROUTE_SETTINGS = "pengaturan"
private val ALL_MAIN_ROUTES = listOf(ROUTE_HOME, ROUTE_COLLECTION, ROUTE_ACTIVITY, ROUTE_SETTINGS)

@Composable
fun TelegramAutoBackupApp(viewModel: MainBackupViewModel) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var currentRoute by rememberSaveable { mutableStateOf(ROUTE_HOME) }
    var visitedRoutes by rememberSaveable(
        stateSaver = listSaver(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) {
        mutableStateOf(setOf(ROUTE_HOME))
    }

    val hasMediaPermissions by viewModel.hasMediaPermissions.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.dismissSnackbar()
        }
    }

    val openMultipleDocumentsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.enqueueSelectedUris(uris)
        }
    }

    val pickVisualMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(20)
    ) { uris ->
        if (uris.isNotEmpty()) {
            viewModel.enqueueSelectedUris(uris)
        }
    }

    val openDocumentTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            viewModel.addMonitoredSafFolder(treeUri)
        }
    }

    val exportCatalogLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { targetUri ->
        if (targetUri != null) {
            viewModel.exportCatalogToUri(targetUri)
        }
    }

    val importCatalogLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { sourceUri ->
        if (sourceUri != null) {
            viewModel.importCatalogFromUri(sourceUri)
        }
    }

    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshSystemAndBotState()
    }

    val requestMediaPermissionsAction = remember(permissionsLauncher) {
        {
            val perms = mutableListOf<String>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.READ_MEDIA_IMAGES)
                perms.add(Manifest.permission.READ_MEDIA_VIDEO)
                perms.add(Manifest.permission.READ_MEDIA_AUDIO)
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    perms.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                }
            } else {
                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                perms.add(Manifest.permission.ACCESS_MEDIA_LOCATION)
            }
            permissionsLauncher.launch(perms.toTypedArray())
        }
    }

    var hasAutoPromptedPermissions by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(hasMediaPermissions) {
        if (!hasMediaPermissions && !hasAutoPromptedPermissions && !Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            hasAutoPromptedPermissions = true
            runCatching { requestMediaPermissionsAction() }
        }
    }

    val onPickFilesAction = remember(openMultipleDocumentsLauncher) {
        { openMultipleDocumentsLauncher.launch(arrayOf("*/*")) }
    }
    val onPickPhotosVideosAction = remember(pickVisualMediaLauncher) {
        {
            pickVisualMediaLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
            )
        }
    }
    val onAddSafFolderAction = remember(openDocumentTreeLauncher) {
        { openDocumentTreeLauncher.launch(null) }
    }
    val onExportCatalogAction = remember(exportCatalogLauncher) {
        {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            exportCatalogLauncher.launch("gfar_telegram_catalog_$stamp.json")
        }
    }
    val onImportCatalogAction = remember(importCatalogLauncher) {
        { importCatalogLauncher.launch(arrayOf("application/json", "*/*")) }
    }
    val onRequestBatteryUnrestrictedAction = remember(context) {
        {
            val launched = runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                )
            }.isSuccess
            if (!launched) {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.fromParts("package", context.packageName, null)
                        )
                    )
                }
            }
            Unit
        }
    }

    val navigateToRoute: (String) -> Unit = remember(viewModel, focusManager) {
        { route ->
            if (route != currentRoute) {
                focusManager.clearFocus(force = true)
                if (currentRoute == ROUTE_COLLECTION && route != ROUTE_COLLECTION) {
                    viewModel.clearCollectionSelection()
                }
                visitedRoutes = visitedRoutes + route
                currentRoute = route
                viewModel.onNavigationTabSelected(route)
            }
        }
    }
    val onNavigateToCollectionAction = remember(navigateToRoute) {
        { navigateToRoute(ROUTE_COLLECTION) }
    }
    val onNavigateToActivityAction = remember(navigateToRoute) {
        { navigateToRoute(ROUTE_ACTIVITY) }
    }

    // BackHandler on secondary tabs returns to Home
    BackHandler(enabled = currentRoute != ROUTE_HOME) {
        navigateToRoute(ROUTE_HOME)
    }

    LiquidGlassBackdrop {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = {
                SnackbarHost(hostState = snackbarHostState) { data ->
                    LiquidGlassSnackbar(snackbarData = data)
                }
            },
            bottomBar = {
                AppBottomBarHost(
                    viewModel = viewModel,
                    currentRoute = currentRoute,
                    onSelectRoute = navigateToRoute
                )
            }
        ) { innerPadding ->
            CachedTabHost(
                currentRoute = currentRoute,
                visitedRoutes = visitedRoutes,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = innerPadding.calculateTopPadding())
            ) { screen, isActive ->
                when (screen) {
                    ROUTE_HOME -> HomeRoute(
                        viewModel = viewModel,
                        onPickFilesForBackup = onPickFilesAction,
                        onPickPhotosVideosForBackup = onPickPhotosVideosAction,
                        onNavigateToCollection = onNavigateToCollectionAction,
                        onNavigateToActivity = onNavigateToActivityAction,
                        onRequestPermissions = requestMediaPermissionsAction,
                        onRequestBatteryUnrestricted = onRequestBatteryUnrestrictedAction
                    )

                    ROUTE_COLLECTION -> CollectionRoute(
                        viewModel = viewModel,
                        isTabActive = isActive,
                        onPickFilesToBackup = onPickFilesAction
                    )

                    ROUTE_ACTIVITY -> ActivityRoute(viewModel = viewModel)

                    ROUTE_SETTINGS -> SettingsRoute(
                        viewModel = viewModel,
                        onAddSafFolder = onAddSafFolderAction,
                        onExportCatalog = onExportCatalogAction,
                        onImportCatalog = onImportCatalogAction
                    )
                }
            }
        }

        AppModalsHost(viewModel = viewModel)
    }
}

@Composable
private fun CachedTabHost(
    currentRoute: String,
    visitedRoutes: Set<String>,
    modifier: Modifier = Modifier,
    content: @Composable (route: String, isActive: Boolean) -> Unit
) {
    val activeRoutesList = remember(visitedRoutes, currentRoute) {
        val effective = visitedRoutes + currentRoute
        ALL_MAIN_ROUTES.filter { it in effective }
    }
    Layout(
        content = {
            activeRoutesList.forEach { route ->
                val isActive = route == currentRoute
                key(route) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (isActive) Modifier else Modifier.clearAndSetSemantics { })
                    ) {
                        content(route, isActive)
                    }
                }
            }
        },
        modifier = modifier
    ) { measurables, constraints ->
        val activeIndex = activeRoutesList.indexOf(currentRoute)
        val activePlaceable = measurables.getOrNull(activeIndex)?.measure(constraints)
        val width = activePlaceable?.width ?: constraints.maxWidth
        val height = activePlaceable?.height ?: constraints.maxHeight
        layout(width, height) {
            activePlaceable?.place(0, 0)
        }
    }
}

@Composable
private fun AppBottomBarHost(
    viewModel: MainBackupViewModel,
    currentRoute: String,
    onSelectRoute: (String) -> Unit
) {
    val completedCount by viewModel.completedCount.collectAsStateWithLifecycle()
    val queuedCount by viewModel.queuedCount.collectAsStateWithLifecycle()
    val activeCount by viewModel.activeCount.collectAsStateWithLifecycle()
    val hasActiveMusicSession by remember(viewModel) {
        viewModel.backgroundMusicState
            .map { it.hasActiveSession }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val isMediaPreviewOpen by remember(viewModel) {
        viewModel.inAppMediaPreview
            .map { it != null }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)

    val navItems = remember(queuedCount, activeCount, completedCount) {
        listOf(
            LiquidNavItem(
                route = ROUTE_HOME,
                label = "Beranda",
                selectedIcon = Icons.Filled.Home,
                unselectedIcon = Icons.Outlined.Home
            ),
            LiquidNavItem(
                route = ROUTE_COLLECTION,
                label = "Koleksi",
                selectedIcon = Icons.Filled.CollectionsBookmark,
                unselectedIcon = Icons.Outlined.CollectionsBookmark,
                badgeCount = completedCount
            ),
            LiquidNavItem(
                route = ROUTE_ACTIVITY,
                label = "Aktivitas",
                selectedIcon = Icons.AutoMirrored.Filled.ListAlt,
                unselectedIcon = Icons.AutoMirrored.Outlined.ListAlt,
                badgeCount = queuedCount + activeCount
            ),
            LiquidNavItem(
                route = ROUTE_SETTINGS,
                label = "Pengaturan",
                selectedIcon = Icons.Filled.Settings,
                unselectedIcon = Icons.Outlined.Settings
            )
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        AnimatedVisibility(
            visible = hasActiveMusicSession && !isMediaPreviewOpen,
            enter = fadeIn() + slideInVertically { fullHeight -> fullHeight / 2 },
            exit = fadeOut() + slideOutVertically { fullHeight -> fullHeight / 2 }
        ) {
            AppMiniPlayerHost(viewModel = viewModel)
        }

        LiquidGlassBottomBar(
            items = navItems,
            selectedRoute = currentRoute,
            onSelect = onSelectRoute
        )
    }
}

@Composable
private fun AppMiniPlayerHost(viewModel: MainBackupViewModel) {
    val musicState by viewModel.backgroundMusicState.collectAsStateWithLifecycle()
    Column(modifier = Modifier.fillMaxWidth()) {
        LiquidMusicMiniPlayerBar(
            musicState = musicState,
            onOpenPlayer = viewModel::reopenActiveMusicPlayer,
            onTogglePlayPause = viewModel::toggleBackgroundMusicPlayPause,
            onNextTrack = viewModel::skipToNextMusicTrack,
            onStopPlayback = viewModel::stopBackgroundMusicPlayback
        )
        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Composable
private fun HomeRoute(
    viewModel: MainBackupViewModel,
    onPickFilesForBackup: () -> Unit,
    onPickPhotosVideosForBackup: () -> Unit,
    onNavigateToCollection: () -> Unit,
    onNavigateToActivity: () -> Unit,
    onRequestPermissions: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit
) {
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    val backupBot by viewModel.backupBotStatus.collectAsStateWithLifecycle()
    val loggingBot by viewModel.loggingBotStatus.collectAsStateWithLifecycle()
    val networkSnapshot by viewModel.networkSnapshot.collectAsStateWithLifecycle()
    val completedCount by viewModel.completedCount.collectAsStateWithLifecycle()
    val totalBackedUpBytes by viewModel.totalBackedUpBytes.collectAsStateWithLifecycle()
    val queuedCount by viewModel.queuedCount.collectAsStateWithLifecycle()
    val activeCount by viewModel.activeCount.collectAsStateWithLifecycle()
    val lastBackupTime by viewModel.lastSuccessfulBackupTime.collectAsStateWithLifecycle()
    val activeTransfer by viewModel.activeTransferProgress.collectAsStateWithLifecycle()
    val hasMediaPermissions by viewModel.hasMediaPermissions.collectAsStateWithLifecycle()
    val isBatteryOptimized by viewModel.isBatteryOptimized.collectAsStateWithLifecycle()

    HomeDashboardScreen(
        backupBot = backupBot,
        loggingBot = loggingBot,
        settings = settings,
        networkSnapshot = networkSnapshot,
        completedCount = completedCount,
        totalBackedUpBytes = totalBackedUpBytes,
        queuedCount = queuedCount,
        activeCount = activeCount,
        lastBackupTimeMillis = lastBackupTime,
        activeTransfer = activeTransfer,
        hasMediaPermissions = hasMediaPermissions,
        isBatteryOptimized = isBatteryOptimized,
        onToggleAutoBackup = viewModel::setAutoBackupEnabled,
        onPickFilesForBackup = onPickFilesForBackup,
        onPickPhotosVideosForBackup = onPickPhotosVideosForBackup,
        onTriggerBackupNow = viewModel::triggerManualBackupNow,
        onScanOldFiles = viewModel::scanOldFilesForPreview,
        onOpenBotConfig = viewModel::openBotPairingModal,
        onNavigateToCollection = onNavigateToCollection,
        onNavigateToActivity = onNavigateToActivity,
        onRequestPermissions = onRequestPermissions,
        onRequestBatteryUnrestricted = onRequestBatteryUnrestricted
    )
}

@Composable
private fun CollectionRoute(
    viewModel: MainBackupViewModel,
    isTabActive: Boolean,
    onPickFilesToBackup: () -> Unit
) {
    val catalogItems by viewModel.filteredCatalogItems.collectAsStateWithLifecycle()
    val missingLocalItemIds by viewModel.missingLocalItemIds.collectAsStateWithLifecycle()
    val selectedCollectionTab by viewModel.selectedCollectionTab.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val sortOption by viewModel.sortOption.collectAsStateWithLifecycle()
    val isMultiSelectMode by viewModel.isCollectionMultiSelectMode.collectAsStateWithLifecycle()
    val selectedItemIds by viewModel.selectedCollectionItemIds.collectAsStateWithLifecycle()

    CollectionScreen(
        items = catalogItems,
        missingLocalItemIds = missingLocalItemIds,
        selectedTab = selectedCollectionTab,
        searchQuery = searchQuery,
        sortOption = sortOption,
        onSelectTab = viewModel::setCollectionTab,
        onSearchQueryChange = viewModel::setSearchQuery,
        onSortOptionChange = viewModel::setSortOption,
        onItemClick = viewModel::onCollectionItemPrimaryClick,
        onRestoreClick = viewModel::restoreItem,
        onBackupNowClick = viewModel::backupSingleCollectionItem,
        onOpenExternalClick = viewModel::openItemWithThirdPartyApp,
        onViewDetailClick = viewModel::openItemDetail,
        onDeleteClick = viewModel::requestDeleteCollectionItem,
        onPickFilesToBackup = onPickFilesToBackup,
        isMultiSelectMode = isMultiSelectMode && isTabActive,
        selectedItemIds = selectedItemIds,
        onEnterMultiSelect = viewModel::enterCollectionMultiSelectWithItem,
        onToggleItemSelection = viewModel::toggleCollectionItemSelection,
        onSelectAllClick = viewModel::selectAllCollectionItems,
        onExitMultiSelect = viewModel::clearCollectionSelection,
        onBatchDeleteClick = viewModel::requestBatchDeleteSelectedItems
    )
}

@Composable
private fun ActivityRoute(viewModel: MainBackupViewModel) {
    val activityItems by viewModel.activityTransferItems.collectAsStateWithLifecycle()
    val recentLogs by viewModel.recentLogs.collectAsStateWithLifecycle()
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    val activeTransfersMap by viewModel.activeTransfersMap.collectAsStateWithLifecycle()
    val systemStatus by viewModel.systemMonitoringStatus.collectAsStateWithLifecycle()
    val systemDiagnostics by viewModel.systemDiagnostics.collectAsStateWithLifecycle()

    ActivityAndQueueScreen(
        allItems = activityItems,
        logs = recentLogs,
        uploadSpeedMode = settings.uploadSpeedMode,
        maxConcurrentUploads = settings.maxConcurrentUploads,
        activeTransfersMap = activeTransfersMap,
        systemStatus = systemStatus,
        systemDiagnostics = systemDiagnostics,
        onRetryJob = viewModel::retryBackupJob,
        onPauseJob = viewModel::pauseBackupJob,
        onResumeJob = viewModel::resumeBackupJob,
        onCancelJob = viewModel::cancelBackupJob,
        onFlushLogsToTelegram = viewModel::flushLogsNow,
        onClearLogs = viewModel::clearLocalLogs,
        onClearDiagnostics = viewModel::clearAllDiagnostics,
        onClearActivityHistory = viewModel::clearTransferActivityHistory,
        onDismissActivityItem = viewModel::dismissActivityItem,
        onItemClick = viewModel::openItemDetail
    )
}

@Composable
private fun SettingsRoute(
    viewModel: MainBackupViewModel,
    onAddSafFolder: () -> Unit,
    onExportCatalog: () -> Unit,
    onImportCatalog: () -> Unit
) {
    val settings by viewModel.settingsState.collectAsStateWithLifecycle()
    val backupBot by viewModel.backupBotStatus.collectAsStateWithLifecycle()
    val loggingBot by viewModel.loggingBotStatus.collectAsStateWithLifecycle()
    val backupBotForm by viewModel.backupBotForm.collectAsStateWithLifecycle()
    val loggingBotForm by viewModel.loggingBotForm.collectAsStateWithLifecycle()
    val monitoredFolders by viewModel.monitoredFolders.collectAsStateWithLifecycle()
    val previewCacheSizeBytes by viewModel.previewCacheSizeBytes.collectAsStateWithLifecycle()

    SettingsScreen(
        settings = settings,
        backupBot = backupBot,
        loggingBot = loggingBot,
        backupBotForm = backupBotForm,
        loggingBotForm = loggingBotForm,
        monitoredFolders = monitoredFolders,
        onBackupBotTokenChange = viewModel::onBackupBotTokenChange,
        onBackupBotTargetIdChange = viewModel::onBackupBotTargetIdChange,
        onTestBackupBotConnection = { viewModel.testBotConnectionOnly(true) },
        onVerifyBackupBotTarget = { viewModel.verifyTargetAndSendTest(true) },
        onOpenBackupBotPairingPin = { viewModel.openBotPairingModal(true) },
        onLoggingBotTokenChange = viewModel::onLoggingBotTokenChange,
        onLoggingBotGroupIdChange = viewModel::onLoggingBotTargetGroupIdChange,
        onTestLoggingBotConnection = { viewModel.testBotConnectionOnly(false) },
        onSendTestLogToGroup = { viewModel.verifyTargetAndSendTest(false) },
        onDisconnectBot = viewModel::disconnectBot,
        onToggleAutoBackup = viewModel::setAutoBackupEnabled,
        onToggleCategories = viewModel::updateCategoryPreferences,
        onSelectNetworkPolicy = viewModel::updateNetworkPolicy,
        onSelectUploadSpeedMode = viewModel::updateUploadSpeedMode,
        onSelectMaxConcurrentUploads = viewModel::updateMaxConcurrentUploads,
        onUpdateConstraints = viewModel::updateDeviceConstraints,
        onToggleForwardLogs = viewModel::setForwardLogsToTelegram,
        onChangeChunkSizeMiB = viewModel::setChunkSizeMiB,
        onAddSafFolder = onAddSafFolder,
        onRemoveSafFolder = viewModel::removeMonitoredSafFolder,
        onExportCatalog = onExportCatalog,
        onImportCatalog = onImportCatalog,
        onSendSnapshotToTelegram = viewModel::sendCatalogSnapshotToTelegram,
        onChangeThemeMode = viewModel::setDarkThemeMode,
        onChangeThemeColorPreset = viewModel::setThemeColorPreset,
        previewCacheSizeBytes = previewCacheSizeBytes,
        onClearPreviewCacheNow = viewModel::clearPreviewCacheManual,
        onSelectAutoClearCacheInterval = viewModel::updateAutoClearCacheInterval
    )
}

@Composable
private fun AppModalsHost(viewModel: MainBackupViewModel) {
    val missingLocalItemIds by viewModel.missingLocalItemIds.collectAsStateWithLifecycle()
    val pairingDialogState by viewModel.pairingDialogState.collectAsStateWithLifecycle()
    val duplicateDialogState by viewModel.duplicateDialogState.collectAsStateWithLifecycle()
    val oldFilesPreview by viewModel.oldFilesPreview.collectAsStateWithLifecycle()
    val selectedDetailItem by viewModel.selectedDetailItem.collectAsStateWithLifecycle()
    val selectedDetailParts by viewModel.selectedDetailParts.collectAsStateWithLifecycle()
    val inAppMediaPreview by viewModel.inAppMediaPreview.collectAsStateWithLifecycle()
    val itemPendingDelete by viewModel.itemPendingDelete.collectAsStateWithLifecycle()
    val itemsPendingBatchDelete by viewModel.itemsPendingBatchDelete.collectAsStateWithLifecycle()

    if (inAppMediaPreview != null) {
        InAppMediaPreviewHost(
            viewModel = viewModel,
            inAppMediaPreview = inAppMediaPreview,
            missingLocalItemIds = missingLocalItemIds
        )
    }

    BotPairingDialog(
        state = pairingDialogState,
        onTokenChange = viewModel::updatePairingTokenInput,
        onValidateAndStartPairing = viewModel::validateBotTokenAndStartPairing,
        onDismiss = viewModel::closeBotPairingModal
    )

    DuplicateConfirmationDialog(
        state = duplicateDialogState,
        onConfirmUploadCopy = viewModel::confirmDuplicateUploadAnyway,
        onDismiss = viewModel::dismissDuplicateDialog
    )

    OldFilesApprovalDialog(
        preview = oldFilesPreview,
        onApprove = viewModel::approveOldFilesBackup,
        onDismiss = viewModel::dismissOldFilesPreview
    )

    BackupItemDetailDialog(
        item = selectedDetailItem,
        parts = selectedDetailParts,
        isCloudOnly = selectedDetailItem?.let {
            it.id in missingLocalItemIds ||
                it.sourceUri.startsWith("deleted_local://") ||
                it.sourceUri.isBlank()
        } == true,
        onRestore = viewModel::restoreItem,
        onBackupNow = viewModel::backupSingleCollectionItem,
        onDeleteItem = viewModel::requestDeleteCollectionItem,
        onDismiss = viewModel::closeItemDetail
    )

    DeleteCollectionItemDialog(
        item = itemPendingDelete,
        isCloudOnly = itemPendingDelete?.let {
            it.id in missingLocalItemIds ||
                it.sourceUri.startsWith("deleted_local://") ||
                it.sourceUri.isBlank()
        } == true,
        onConfirmDelete = viewModel::confirmDeleteCollectionItem,
        onDismiss = viewModel::dismissDeleteCollectionItemDialog
    )

    BatchDeleteCollectionItemsDialog(
        items = itemsPendingBatchDelete,
        missingLocalItemIds = missingLocalItemIds,
        onConfirmDelete = viewModel::confirmBatchDeleteCollectionItems,
        onDismiss = viewModel::dismissBatchDeleteDialog
    )
}

@Composable
private fun InAppMediaPreviewHost(
    viewModel: MainBackupViewModel,
    inAppMediaPreview: com.example.ui.InAppMediaPreviewState?,
    missingLocalItemIds: Set<String>
) {
    val activePreview = inAppMediaPreview ?: return
    val previewItemId = activePreview.item.id
    val livePreviewTransferProgress by remember(previewItemId) {
        viewModel.activeTransfersMap
            .map { map -> map[previewItemId] }
            .distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)

    val musicUiControls = if (activePreview.isAudio) {
        val controls by remember(viewModel) {
            viewModel.backgroundMusicState
                .map { st ->
                    MusicPreviewControlsSnapshot(
                        hasPrevious = st.hasPrevious,
                        hasNext = st.hasNext,
                        queuePositionLabel = st.queuePositionLabel,
                        autoAdvanceEnabled = st.autoAdvanceEnabled,
                        shuffleEnabled = st.shuffleEnabled,
                        isPlaying = st.isPlaying,
                        durationMs = st.durationMs,
                        coverPalette = st.coverPalette
                    )
                }
                .distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = MusicPreviewControlsSnapshot())
        controls
    } else {
        null
    }

    InAppMediaPreviewDialog(
        state = activePreview,
        isCloudOnly = activePreview.item.let {
            it.id in missingLocalItemIds ||
                it.sourceUri.startsWith("deleted_local://") ||
                it.sourceUri.isBlank()
        },
        liveTransferProgress = livePreviewTransferProgress,
        sharedMusicPlayer = if (activePreview.isAudio) viewModel.getSharedMusicExoPlayer() else null,
        musicHasPreviousTrack = musicUiControls?.hasPrevious ?: false,
        musicHasNextTrack = musicUiControls?.hasNext ?: false,
        musicQueuePositionLabel = musicUiControls?.queuePositionLabel,
        musicAutoAdvanceEnabled = musicUiControls?.autoAdvanceEnabled ?: true,
        musicShuffleEnabled = musicUiControls?.shuffleEnabled ?: false,
        musicIsPlaying = musicUiControls?.isPlaying,
        musicDurationMs = musicUiControls?.durationMs ?: 0L,
        musicCoverPalette = musicUiControls?.coverPalette,
        onMusicPreviousTrack = viewModel::skipToPreviousMusicTrack,
        onMusicNextTrack = viewModel::skipToNextMusicTrack,
        onMusicTogglePlayPause = viewModel::toggleBackgroundMusicPlayPause,
        onMusicToggleAutoAdvance = viewModel::toggleMusicAutoAdvance,
        onMusicToggleShuffle = viewModel::toggleMusicShuffle,
        onMusicStopPlayback = viewModel::stopBackgroundMusicPlayback,
        onDownloadToDevice = viewModel::restoreItem,
        onBackupItemNow = viewModel::backupSingleCollectionItem,
        onOpenWithExternalApp = viewModel::openItemWithThirdPartyApp,
        onOpenDetails = viewModel::openItemDetail,
        onDeleteItem = viewModel::requestDeleteCollectionItem,
        onSeekRequestToFraction = viewModel::requestMediaPreviewSeek,
        onDismiss = viewModel::closeInAppMediaPreview
    )
}

@androidx.compose.runtime.Immutable
private data class MusicPreviewControlsSnapshot(
    val hasPrevious: Boolean = false,
    val hasNext: Boolean = false,
    val queuePositionLabel: String? = null,
    val autoAdvanceEnabled: Boolean = true,
    val shuffleEnabled: Boolean = false,
    val isPlaying: Boolean = false,
    val durationMs: Long = 0L,
    val coverPalette: com.example.media.CoverThemePalette? = null
)
