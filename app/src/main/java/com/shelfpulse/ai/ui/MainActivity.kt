package com.shelfpulse.ai.ui

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.shelfpulse.ai.R
import com.shelfpulse.ai.ShelfPulseApplication
import com.shelfpulse.ai.nativebridge.ModelAssetValidator
import com.shelfpulse.ai.nativebridge.ModelBuildProfile
import com.shelfpulse.ai.nativebridge.ModelStartupResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.shelfpulse.ai.ui.screens.*
import com.shelfpulse.ai.ui.theme.ShelfPulseShellTheme
import com.shelfpulse.ai.ui.theme.ShelfPulseThemeStorage
import com.shelfpulse.ai.ui.theme.LegacyShelfPulseContent
import com.shelfpulse.ai.ui.theme.LocalShelfPulseShellDark
import com.shelfpulse.ai.ui.theme.currentAdaptivePalette
import com.shelfpulse.ai.ui.components.AppearanceSettingsDialog
import com.shelfpulse.ai.ui.components.ReportTimeZoneDialog
import com.shelfpulse.ai.ui.components.ModelDownloadDialog
import com.shelfpulse.ai.ui.components.modelDownloadEntryVisible
import com.shelfpulse.ai.data.storage.ReportTimeZoneStorage
import com.shelfpulse.ai.domain.model.ReportTimeZone
import java.util.TimeZone
import com.shelfpulse.ai.ui.viewmodel.HistoryViewModel
import com.shelfpulse.ai.ui.viewmodel.PortableBackupViewModel
import com.shelfpulse.ai.ui.viewmodel.LiveScanViewModel
import com.shelfpulse.ai.ui.viewmodel.SnapVerifyViewModel
import com.shelfpulse.ai.ui.viewmodel.VideoAuditViewModel

enum class NavigationTab(val titleRes: Int, val compactTitleRes: Int, val icon: ImageVector) {
    SNAP_VERIFY(R.string.tab_snap_verify, R.string.tab_snap_verify_compact, Icons.Default.CameraAlt),
    LIVE_SCAN(R.string.tab_live_scan, R.string.tab_live_scan_compact, Icons.Default.Videocam),
    VIDEO_AUDIT(R.string.tab_video_audit, R.string.tab_video_audit_compact, Icons.Default.Movie),
    HISTORY(R.string.tab_history, R.string.tab_history_compact, Icons.Default.History)
}

/** Shared navigation/lifecycle gate; repeated reconciliation is idempotent
 * because LiveScanViewModel fences pending and already-owned claims. */
internal fun reconcileLiveScreenAdmission(
    tab: NavigationTab,
    ready: Boolean,
    cameraGranted: Boolean,
    started: Boolean,
    setEligible: (Boolean) -> Unit,
    admit: () -> Unit
) {
    val eligible = tab == NavigationTab.LIVE_SCAN && ready && cameraGranted && started
    setEligible(eligible)
    if (eligible) admit()
}

class MainActivity : AppCompatActivity() {

    @Suppress("DEPRECATION")
    private fun applyAppearanceBars(color: Int, dark: Boolean) {
        window.statusBarColor = color
        window.navigationBarColor = color
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as ShelfPulseApplication
        val modelProfile = ModelBuildProfile.current
        // Stable Activity-scoped owners preserve completed review drafts and
        // confirmed saves when the model is temporarily unavailable.
        val owners = ViewModelProvider(this, viewModelFactory {
            initializer { SnapVerifyViewModel(app.nativeEngine, app.repository, manualOnly = modelProfile.manualWorkspace) }
            initializer { LiveScanViewModel(app.nativeEngine, app.repository) }
            initializer { VideoAuditViewModel(app.nativeEngine, app.repository) }
            initializer { HistoryViewModel(app.repository) }
            initializer { PortableBackupViewModel(app, app.database) }
        })
        val snapViewModel = owners[SnapVerifyViewModel::class.java]
        val liveViewModel = owners[LiveScanViewModel::class.java]
        val videoAuditViewModel = owners[VideoAuditViewModel::class.java]
        val historyViewModel = owners[HistoryViewModel::class.java]
        val backupViewModel = owners[PortableBackupViewModel::class.java]

        fun invalidateActiveScans() {
            if (app.nativeEngine.modelReady.value) return
            snapViewModel.invalidateRunningInference()
            videoAuditViewModel.invalidateRunningAudit()
            liveViewModel.invalidateModelTracking()
        }

        val appearanceStorage = ShelfPulseThemeStorage(app)
        val zoneStorage = ReportTimeZoneStorage(app)
        setContent {
            var appearanceMode by remember { mutableStateOf(appearanceStorage.read()) }
            val zoneChanges = remember { zoneStorage.observe() }
            val zoneId by zoneChanges.collectAsState()
            var deviceZone by remember { mutableStateOf(TimeZone.getDefault()) }
            var zoneSaving by remember { mutableStateOf(false) }
            var zoneError by remember { mutableStateOf(false) }
            val zone = remember(zoneId, deviceZone) { ReportTimeZone.resolve(zoneId, deviceZone) }
            DisposableEffect(app) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.action == Intent.ACTION_TIMEZONE_CHANGED) deviceZone = TimeZone.getDefault()
                    }
                }
                ContextCompat.registerReceiver(app, receiver, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED)
                onDispose { app.unregisterReceiver(receiver) }
            }
            var appearanceSaving by remember { mutableStateOf(false) }
            var appearanceError by remember { mutableStateOf(false) }
            val appearanceScope = rememberCoroutineScope()
            ShelfPulseShellTheme(appearanceMode) {
                var selectedTab by rememberSaveable { mutableStateOf(NavigationTab.SNAP_VERIFY) }
                var showBackup by rememberSaveable { mutableStateOf(false) }
                var showUpdates by rememberSaveable { mutableStateOf(false) }
                var showAppearance by rememberSaveable { mutableStateOf(false) }
                var showTimeZone by rememberSaveable { mutableStateOf(false) }
                // Inert UI only: never restore this modal or any download intent.
                var showModelDownloads by remember { mutableStateOf(false) }
                val modelDownloadEntry = modelDownloadEntryVisible(modelProfile, selectedTab)
                val openModelDownloads: () -> Unit = {
                    if (modelDownloadEntry && !showBackup && !showUpdates && !showAppearance && !showTimeZone) {
                        showModelDownloads = true
                    }
                }
                val shellDark = LocalShelfPulseShellDark.current
                val adaptivePalette = currentAdaptivePalette()
                val barColor = MaterialTheme.colorScheme.background.toArgb()
                // The shell owns system-bar areas; legacy scan contents sit inside
                // their existing dark surface rather than inheriting a light palette.
                SideEffect { applyAppearanceBars(barColor, shellDark) }
                LegacyShelfPulseContent {
                    UpdateDialog(app.appUpdater, this@MainActivity, showUpdates) { showUpdates = false }
                    PortableBackupDialog(backupViewModel, showBackup) { showBackup = false }
                }
                if (showAppearance) AppearanceSettingsDialog(appearanceMode, appearanceSaving, appearanceError,
                    onSelect = { selected ->
                        if (!appearanceSaving && selected != appearanceMode) {
                            appearanceSaving = true
                            appearanceError = false
                            appearanceScope.launch {
                                try {
                                    if (appearanceStorage.save(selected)) appearanceMode = selected
                                    else appearanceError = true
                                } finally { appearanceSaving = false }
                            }
                        }
                    },
                    onDismiss = { if (!appearanceSaving) { showAppearance = false; appearanceError = false } })
                if (showTimeZone) ReportTimeZoneDialog(zoneId, deviceZone, zoneSaving, zoneError,
                    onSelect = { selected ->
                        // Even a displayed selection may be stale while an older Activity's save commits.
                        // Serialize every explicit choice so the latest tap wins.
                        if (!zoneSaving) {
                            zoneSaving = true
                            zoneError = false
                            appearanceScope.launch {
                                try {
                                    if (zoneStorage.save(selected)) {
                                        showTimeZone = false
                                    } else zoneError = true
                                } finally { zoneSaving = false }
                            }
                        }
                    },
                    onDismiss = { if (!zoneSaving) { showTimeZone = false; zoneError = false } })
                if (showModelDownloads && modelDownloadEntry) {
                    ModelDownloadDialog { showModelDownloads = false }
                }
                val updateStatus by app.appUpdater.state.collectAsState()
                val liveScreenToken = remember { Any() }
                val engineReady by app.nativeEngine.modelReady.collectAsState()
                val trackedEpoch by app.nativeEngine.trackedEpochChanges.collectAsState()
                val activeVideoEpoch by app.nativeEngine.activeVideoTrackerEpoch.collectAsState()
                val liveWaitingForVideo by liveViewModel.waitingForVideo.collectAsState()
                val liveOwnsTracker by liveViewModel.ownsTracker.collectAsState()
                val liveHasClaimedOwner by liveViewModel.hasClaimedOwner.collectAsState()
                val recoveringLiveOwner by liveViewModel.recoveringOwner.collectAsState()
                // Collect from StateFlow directly (including its current value),
                // but expose only the boolean projections to the navigation UI.
                // Live frame updates with unchanged eligibility must not recompose
                // the Activity-level navigation or retire an existing draft.
                val liveState = liveViewModel.uiState.collectAsState()
                val liveDetachedReview by remember(liveState) {
                    derivedStateOf(structuralEqualityPolicy()) { liveState.value.isDetachedReview }
                }
                val snapState = snapViewModel.uiState.collectAsState()
                val snapCanSave by remember(snapState) {
                    derivedStateOf(structuralEqualityPolicy()) { snapState.value.canSaveResult }
                }
                val videoState = videoAuditViewModel.uiState.collectAsState()
                val videoCanSave by remember(videoState) {
                    derivedStateOf(structuralEqualityPolicy()) { videoState.value.canSave }
                }
                var modelResult by remember { mutableStateOf<ModelStartupResult?>(null) }
                var startupAttempt by remember { mutableIntStateOf(0) }
                var hasCameraPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.CAMERA
                        ) == PackageManager.PERMISSION_GRANTED
                    )
                }

                // Stable physical picker registration survives every destination
                // branch, including retained review, permissions and History.
                val photoPicker = rememberSnapPhotoPicker(snapViewModel) {
                    selectedTab == NavigationTab.SNAP_VERIFY &&
                        (modelProfile.manualWorkspace || (app.nativeEngine.modelReady.value && hasCameraPermission &&
                            ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) ==
                                PackageManager.PERMISSION_GRANTED))
                }
                LaunchedEffect(selectedTab, engineReady, hasCameraPermission) {
                    if (!photoPicker.isDeliveryEligible()) photoPicker.invalidateDelivery()
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { isGranted ->
                    hasCameraPermission = isGranted
                    if (!photoPicker.isDeliveryEligible()) photoPicker.invalidateDelivery()
                }

                LaunchedEffect(Unit) {
                    // Manual photo import uses the system picker, not CAMERA.
                    if (!modelProfile.manualWorkspace && !hasCameraPermission) {
                        permissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }

                LaunchedEffect(engineReady) {
                    if (!app.nativeEngine.modelReady.value) invalidateActiveScans()
                }

                LaunchedEffect(startupAttempt) {
                    if (modelProfile.manualWorkspace) {
                        // Neither manual-only nor dormant downloadable-engine mode may use bundled/cached models.
                        modelResult = ModelStartupResult.ASSETS_UNAVAILABLE
                        return@LaunchedEffect
                    }
                    if (!app.nativeEngine.modelReady.value) {
                        invalidateActiveScans()
                        // Cancel and drain only inference workers. Confirmed DB
                        // saves use their own jobs and are not cancelled here.
                        val drained = withTimeoutOrNull(5_000) {
                            snapViewModel.awaitRetiredInference()
                            videoAuditViewModel.awaitRetiredAudit()
                            true
                        } == true
                        if (!drained) {
                            modelResult = ModelStartupResult.NATIVE_INIT_FAILED
                            return@LaunchedEffect
                        }
                    }
                    val refreshPackaged = startupAttempt > 0
                    modelResult = withContext(Dispatchers.IO) {
                        app.modelStartupGate.start(
                            prepare = { ModelAssetValidator.prepareModels(app, refreshPackaged) },
                            isEngineReady = { app.nativeEngine.modelReady.value },
                            initialize = { param, bin ->
                                app.nativeEngine.initialize(param, bin, useGpu = false)
                            }
                        )
                    }
                }

                // Only a selected, ready, camera-authorized Live screen may
                // initially claim the process tracker. Opening History or Snap
                // never retires another window's active scan.
                val activityLifecycle = this@MainActivity.lifecycle
                fun reconcileLiveAdmission(tab: NavigationTab) {
                    reconcileLiveScreenAdmission(tab, app.nativeEngine.modelReady.value,
                        hasCameraPermission, activityLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
                        { liveViewModel.setLiveScreenEligible(liveScreenToken, it) },
                        liveViewModel::admitInitialLiveOwner)
                }

                // Navigation/readiness changes reconcile without disposing the
                // lifecycle observer or cancelling an already valid new claim.
                LaunchedEffect(selectedTab, engineReady, hasCameraPermission) {
                    reconcileLiveAdmission(selectedTab)
                }

                DisposableEffect(activityLifecycle) {
                    val activity = this@MainActivity
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME && modelProfile.manualWorkspace) {
                            hasCameraPermission = ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
                                PackageManager.PERMISSION_GRANTED
                        }
                        if (event == Lifecycle.Event.ON_START) app.appUpdater.foregroundChanged(activity, true)
                        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY)
                            app.appUpdater.foregroundChanged(activity, false)
                    }
                    activityLifecycle.addObserver(observer)
                    app.appUpdater.foregroundChanged(activity, activityLifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
                    onDispose {
                        activityLifecycle.removeObserver(observer)
                        app.appUpdater.foregroundChanged(activity, false)
                    }
                }

                DisposableEffect(activityLifecycle, liveScreenToken) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_STOP || event == Lifecycle.Event.ON_DESTROY) {
                            liveViewModel.setLiveScreenEligible(liveScreenToken, false)
                        } else if (event == Lifecycle.Event.ON_START) reconcileLiveAdmission(selectedTab)
                    }
                    activityLifecycle.addObserver(observer)
                    reconcileLiveAdmission(selectedTab)
                    onDispose {
                        activityLifecycle.removeObserver(observer)
                        liveViewModel.setLiveScreenEligible(liveScreenToken, false)
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    // Readiness is process-wide; an earlier failed Activity is
                    // not a second veto after another Activity restores it.
                    val scanReady = engineReady

                    Scaffold(
                        topBar = {
                            if (selectedTab == NavigationTab.HISTORY &&
                                updateStatus.phase == com.shelfpulse.ai.update.AppUpdater.Phase.AVAILABLE) {
                                Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                                    TextButton(onClick = { showUpdates = true }, modifier = Modifier.fillMaxWidth()) {
                                        Text(stringResource(R.string.ota_banner))
                                    }
                                }
                            }
                        },
                        bottomBar = {
                            val compactLabels = useCompactNavigationLabels(
                                LocalConfiguration.current.screenWidthDp,
                                LocalDensity.current.fontScale
                            )
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.background,
                                tonalElevation = 8.dp
                            ) {
                                NavigationTab.values().forEach { tab ->
                                    val fullTitle = stringResource(tab.titleRes)
                                    val updateAvailable = tab == NavigationTab.HISTORY && updateStatus.phase ==
                                        com.shelfpulse.ai.update.AppUpdater.Phase.AVAILABLE
                                    // Compact visual names do not replace full accessible destination
                                    // names. On an update, retain both the History name and notice.
                                    val accessibleTitle = if (updateAvailable) {
                                        "$fullTitle. ${stringResource(R.string.ota_banner)}"
                                    } else fullTitle
                                    NavigationBarItem(
                                        selected = selectedTab == tab,
                                        modifier = if (compactLabels) {
                                            Modifier.semantics { contentDescription = accessibleTitle }
                                        } else Modifier,
                                        onClick = {
                                            showModelDownloads = false
                                            selectedTab = tab
                                            if (tab != NavigationTab.SNAP_VERIFY) photoPicker.invalidateDelivery()
                                            // Reconcile immediately even if a rapid round-trip returns
                                            // to the prior composition's identical effect keys.
                                            reconcileLiveAdmission(tab)
                                        },
                                        icon = {
                                            if (updateAvailable) {
                                                BadgedBox(badge = { Badge() }) {
                                                    Icon(tab.icon, contentDescription = if (compactLabels) null
                                                        else stringResource(R.string.ota_banner))
                                                }
                                            } else Icon(tab.icon, contentDescription = if (compactLabels) null else fullTitle)
                                        },
                                        label = {
                                            if (compactLabels) {
                                                Text(
                                                    stringResource(tab.compactTitleRes),
                                                    modifier = Modifier.clearAndSetSemantics {},
                                                    maxLines = 1,
                                                    softWrap = false,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            } else Text(fullTitle)
                                        },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = MaterialTheme.colorScheme.onPrimary,
                                            indicatorColor = MaterialTheme.colorScheme.primary
                                        )
                                    )
                                }
                            }
                        }
                    ) { innerPadding ->
                        Box(modifier = Modifier.padding(innerPadding)) {
                            val retainedReview = !scanReady && when (selectedTab) {
                                NavigationTab.SNAP_VERIFY -> snapCanSave
                                NavigationTab.VIDEO_AUDIT -> videoCanSave
                                NavigationTab.LIVE_SCAN -> liveDetachedReview
                                else -> false
                            }
                            when {
                                selectedTab == NavigationTab.HISTORY -> HistoryScreen(historyViewModel,
                                    onBackup = { showBackup = true }, onUpdates = { showUpdates = true },
                                    onAppearance = { showAppearance = true }, zone = zone,
                                    onTimeZone = { showTimeZone = true },
                                    onModelDownloads = if (modelDownloadEntry) openModelDownloads else null)
                                modelProfile.manualWorkspace && selectedTab == NavigationTab.SNAP_VERIFY -> SnapVerifyScreen(
                                    snapViewModel,
                                    photoPicker,
                                    cameraAllowed = hasCameraPermission,
                                    onRequestCamera = { permissionLauncher.launch(Manifest.permission.CAMERA) }
                                )
                                modelProfile.manualWorkspace && selectedTab != NavigationTab.SNAP_VERIFY -> Box(
                                    Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center
                                ) {
                                    if (modelDownloadEntry) {
                                        Column(
                                            modifier = Modifier.verticalScroll(rememberScrollState()),
                                            verticalArrangement = Arrangement.spacedBy(12.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                            Text(stringResource(R.string.downloadable_model_unavailable))
                                            OutlinedButton(onClick = openModelDownloads) {
                                                Text(stringResource(R.string.model_download_title))
                                            }
                                        }
                                    } else {
                                        Text(stringResource(R.string.manual_model_unavailable))
                                    }
                                }
                                retainedReview -> Column(Modifier.fillMaxSize()) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            stringResource(
                                                when (modelResult) {
                                                    null -> R.string.model_loading
                                                    ModelStartupResult.ASSETS_UNAVAILABLE -> R.string.model_missing_title
                                                    ModelStartupResult.REPAIR_SLOTS_EXHAUSTED -> R.string.model_repair_slots_title
                                                    else -> R.string.model_init_failed_title
                                                }
                                            ),
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (modelResult == ModelStartupResult.READY || modelResult?.canRetry == true) {
                                            TextButton(onClick = {
                                                modelResult = null
                                                startupAttempt++
                                            }) { Text(stringResource(R.string.model_retry)) }
                                        }
                                    }
                                    if (modelResult == ModelStartupResult.REPAIR_SLOTS_EXHAUSTED) {
                                        Text(
                                            stringResource(R.string.model_repair_slots_msg),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                        )
                                    }
                                    Box(Modifier.weight(1f)) {
                                        if (selectedTab == NavigationTab.SNAP_VERIFY) {
                                            SnapVerifyScreen(snapViewModel, photoPicker, allowNewScan = false)
                                        } else if (selectedTab == NavigationTab.LIVE_SCAN) {
                                            RetiredLiveScanScreen(liveViewModel, recoveringLiveOwner, canRecover = false)
                                        } else VideoAuditScreen(videoAuditViewModel, allowNewScan = false)
                                    }
                                }
                                !scanReady && modelResult == ModelStartupResult.REPAIR_SLOTS_EXHAUSTED -> ModelDiagnosticScreen(
                                    result = ModelStartupResult.REPAIR_SLOTS_EXHAUSTED,
                                    onRetry = { }
                                )
                                !hasCameraPermission -> CameraPermissionFallback(onGrant = {
                                    permissionLauncher.launch(Manifest.permission.CAMERA)
                                })
                                !scanReady && modelResult == null -> Box(
                                    Modifier.fillMaxSize(), contentAlignment = Alignment.Center
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        CircularProgressIndicator()
                                        Text(stringResource(R.string.model_loading))
                                    }
                                }
                                !scanReady -> ModelDiagnosticScreen(
                                    result = modelResult?.takeUnless { it == ModelStartupResult.READY }
                                        ?: ModelStartupResult.NATIVE_INIT_FAILED,
                                    onRetry = {
                                        modelResult = null
                                        startupAttempt++
                                    }
                                )
                                selectedTab == NavigationTab.SNAP_VERIFY -> SnapVerifyScreen(snapViewModel, photoPicker)
                                selectedTab == NavigationTab.LIVE_SCAN && !liveHasClaimedOwner &&
                                    (activeVideoEpoch != null || liveWaitingForVideo) -> Column(
                                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Text(stringResource(if (activeVideoEpoch != null)
                                        R.string.live_video_tracker_busy else R.string.live_video_tracker_released),
                                        color = Color(adaptivePalette.warning.foreground),
                                        modifier = Modifier.background(Color(adaptivePalette.warning.container)).padding(8.dp))
                                    Button(
                                        enabled = activeVideoEpoch == null && liveWaitingForVideo && !recoveringLiveOwner,
                                        onClick = { liveViewModel.retryInitialLiveOwner() },
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(adaptivePalette.primaryAction.background),
                                            contentColor = Color(adaptivePalette.primaryAction.foreground),
                                            disabledContainerColor = Color(adaptivePalette.raisedSurface.background),
                                            disabledContentColor = Color(adaptivePalette.mutedText))
                                    ) { Text(stringResource(R.string.live_video_tracker_retry)) }
                                }
                                selectedTab == NavigationTab.LIVE_SCAN && !liveHasClaimedOwner -> Box(
                                    Modifier.fillMaxSize(), contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        CircularProgressIndicator(color = Color(adaptivePalette.primaryAction.background))
                                        Text(stringResource(R.string.live_tracker_preparing), color = Color(adaptivePalette.page.foreground))
                                    }
                                }
                                selectedTab == NavigationTab.LIVE_SCAN && (!liveOwnsTracker || liveDetachedReview) ->
                                    RetiredLiveScanScreen(liveViewModel, recoveringLiveOwner,
                                        canRecover = activeVideoEpoch == null,
                                        videoTrackerBusy = activeVideoEpoch != null)
                                // Disposing the old screen closes its binding and
                                // analyzer. A queued frame cannot borrow the replacement epoch.
                                selectedTab == NavigationTab.LIVE_SCAN -> key(trackedEpoch) {
                                    LegacyScanSurface { LiveScanScreen(liveViewModel) }
                                }
                                else -> VideoAuditScreen(videoAuditViewModel)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Fixed dark body until each legacy screen is independently migrated. */
@Composable
private fun LegacyScanSurface(content: @Composable () -> Unit) {
    LegacyShelfPulseContent {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground, content = content)
    }
}

@Composable
private fun CameraPermissionFallback(onGrant: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Icon(
                imageVector = Icons.Default.CameraAlt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(64.dp)
            )
            Text(
                text = stringResource(R.string.camera_permission_required),
                color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.bodyLarge
            )
            Button(
                onClick = onGrant,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
            ) {
                Text(text = stringResource(R.string.btn_grant_permission), color = MaterialTheme.colorScheme.onPrimary)
            }
        }
    }
}
