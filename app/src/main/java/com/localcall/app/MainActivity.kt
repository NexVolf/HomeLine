package com.localcall.app

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localcall.app.data.AppLogger
import com.localcall.app.data.UserSettings
import com.localcall.app.model.AudioDebugStats
import com.localcall.app.model.BatteryMode
import com.localcall.app.model.CallState
import com.localcall.app.net.NetworkPorts
import com.localcall.app.net.SignalingClient
import com.localcall.app.net.UpdateChecker
import com.localcall.app.service.CallService
import com.localcall.app.service.NotificationHelper
import com.localcall.app.service.WatchdogWorker
import com.localcall.app.ui.call.IncomingCallScreen
import com.localcall.app.ui.call.OutgoingAndActiveCallScreen
import com.localcall.app.ui.contacts.ContactCardModel
import com.localcall.app.ui.contacts.ContactDetailSheet
import com.localcall.app.ui.contacts.ContactsScreen
import com.localcall.app.ui.history.HistoryScreen
import com.localcall.app.ui.onboarding.OnboardingScreen
import com.localcall.app.ui.settings.AddManualScreen
import com.localcall.app.ui.settings.BatteryBackgroundScreen
import com.localcall.app.ui.settings.CallPopupHealthScreen
import com.localcall.app.ui.settings.DebugScreen
import com.localcall.app.ui.settings.RecordingsScreen
import com.localcall.app.ui.settings.SettingsScreen
import com.localcall.app.ui.components.formatDuration
import com.localcall.app.ui.theme.LocalCallColors
import com.localcall.app.ui.theme.LocalCallTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private enum class MainTab {
    RECENTS,
    CONTACTS,
    SETTINGS
}

private enum class SubRoute {
    NONE,
    ADD_MANUAL,
    BATTERY_BACKGROUND,
    CALL_POPUP_HEALTH,
    RECORDINGS,
    DEBUG
}

private data class PendingCallRequest(
    val uuid: String,
    val name: String,
    val ip: String,
    val port: Int,
    val isAcceptIncoming: Boolean = false
)

private data class SelectedContactSheetSeed(
    val uuid: String,
    val networkName: String,
    val ip: String,
    val port: Int
)

class MainActivity : ComponentActivity() {

    private var pendingIntentAction by mutableStateOf<Intent?>(null)

    private val app: LocalCallApp
        get() = application as LocalCallApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(applicationContext)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.WHITE, Color.WHITE),
            navigationBarStyle = SystemBarStyle.light(Color.WHITE, Color.WHITE)
        )
        pendingIntentAction = intent

        setContent {
            LocalCallTheme {
                LocalCallRoot(
                    app = app,
                    pendingIntent = pendingIntentAction,
                    onConsumeIntent = { pendingIntentAction = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingIntentAction = intent
    }

    override fun onStart() {
        super.onStart()
        AppVisibilityTracker.isForeground = true
        val container = app.container
        // Strictly non-blocking on main thread (wifiMonitor, discovery & quality probing run on IO)
        container.discoveryManager.updatePowerState(uiVisible = true)
        container.linkQualityTracker.updateEnvironment(
            uiVisible = true,
            wifiConnected = container.wifiMonitor.wifiStatus.value.connected,
            peers = container.discoveryManager.peersFlow.value
        )
        container.wifiMonitor.refreshNow()
        if (CallService.isRunning) {
            CallService.requestDiscoveryRefresh(applicationContext)
        }
    }

    override fun onStop() {
        AppVisibilityTracker.isForeground = false
        val container = app.container
        container.discoveryManager.updatePowerState(uiVisible = false)
        container.linkQualityTracker.updateEnvironment(
            uiVisible = false,
            wifiConnected = container.wifiMonitor.wifiStatus.value.connected,
            peers = container.discoveryManager.peersFlow.value
        )
        super.onStop()
    }

    companion object {
        const val ACTION_CALLBACK_PEER = "com.localcall.app.action.CALLBACK_PEER"
    }
}

@Composable
private fun LocalCallRoot(
    app: LocalCallApp,
    pendingIntent: Intent?,
    onConsumeIntent: () -> Unit
) {
    val container = app.container
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val settings by container.settingsRepository.settingsFlow
        .collectAsStateWithLifecycle(initialValue = null)
    val wifiStatus by container.wifiMonitor.wifiStatus.collectAsStateWithLifecycle()
    val discoveredPeers by container.discoveryManager.peersFlow.collectAsStateWithLifecycle()
    val peerBars by container.linkQualityTracker.peerBarsFlow.collectAsStateWithLifecycle()
    val savedContacts by container.peerRepository.savedContactsFlow
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val callHistory by container.peerRepository.callHistoryFlow
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val callState by container.callManager.callState.collectAsStateWithLifecycle()
    val debugStats by container.callManager.debugStatsFlow.collectAsStateWithLifecycle(initialValue = AudioDebugStats())

    // Feature B.1: Recents is default home tab, followed by Contacts | Settings
    var selectedTab by remember { mutableStateOf(MainTab.RECENTS) }
    var subRoute by remember { mutableStateOf(SubRoute.NONE) }
    var isCallMinimized by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var queuedCallRequest by remember { mutableStateOf<PendingCallRequest?>(null) }
    var contactSheetSeed by remember { mutableStateOf<SelectedContactSheetSeed?>(null) }
    var availableUpdate by remember { mutableStateOf<UpdateChecker.Update?>(null) }
    var isCheckingUpdates by remember { mutableStateOf(false) }
    var updateStatusMessage by remember { mutableStateOf<String?>(null) }

    val openUpdateDownloadUrl: (String) -> Unit = { url ->
        runCatching {
            val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(viewIntent)
        }
    }

    val runManualUpdateCheck: () -> Unit = {
        if (!isCheckingUpdates) {
            isCheckingUpdates = true
            scope.launch {
                val found = UpdateChecker.checkLatestUpdate()
                container.settingsRepository.recordUpdateCheck()
                isCheckingUpdates = false
                if (found != null) {
                    availableUpdate = found
                    updateStatusMessage = "Version ${found.version} available"
                } else {
                    availableUpdate = null
                    updateStatusMessage = "You're up to date"
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        resumeTick++
    }

    val micLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = queuedCallRequest
        queuedCallRequest = null
        if (granted && req != null) {
            if (req.isAcceptIncoming) {
                container.callManager.acceptIncomingCall()
            } else {
                container.callManager.startOutgoingCall(
                    peerUuid = req.uuid,
                    peerName = req.name,
                    fallbackIp = req.ip,
                    fallbackPort = req.port
                )
            }
        } else if (!granted) {
            Toast.makeText(
                app,
                "Microphone permission is required for voice calls",
                Toast.LENGTH_SHORT
            ).show()
            if (req?.isAcceptIncoming == true) {
                container.callManager.declineIncomingCall()
            }
        }
    }

    fun startCallWithMicCheck(uuid: String, name: String, ip: String, port: Int) {
        val hasMic = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            container.callManager.startOutgoingCall(
                peerUuid = uuid,
                peerName = name,
                fallbackIp = ip,
                fallbackPort = port
            )
        } else {
            queuedCallRequest = PendingCallRequest(uuid, name, ip, port)
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun acceptIncomingWithMicCheck() {
        val hasMic = ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            container.callManager.acceptIncomingCall()
        } else {
            queuedCallRequest = PendingCallRequest("", "", "", 0, isAcceptIncoming = true)
            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val effectiveSettings = settings ?: UserSettings(onboardingCompleted = true)

    LaunchedEffect(settings?.onboardingCompleted) {
        if (settings?.onboardingCompleted == true) {
            launch(Dispatchers.IO) {
                container.settingsRepository.ensureDeviceUuid()
                CallService.start(app)
                WatchdogWorker.schedule(app)
            }
        }
    }

    // Check GitHub Releases only when the foreground Recents UI is open and at most once every 24h
    LaunchedEffect(selectedTab, subRoute, settings?.onboardingCompleted) {
        val loaded = settings ?: return@LaunchedEffect
        if (!loaded.onboardingCompleted || selectedTab != MainTab.RECENTS || subRoute != SubRoute.NONE) {
            return@LaunchedEffect
        }
        val now = System.currentTimeMillis()
        if (now - loaded.lastUpdateCheckMs < UpdateChecker.CHECK_INTERVAL_MS) {
            return@LaunchedEffect
        }
        container.settingsRepository.recordUpdateCheck(now)
        val found = UpdateChecker.checkLatestUpdate()
        if (found != null) {
            availableUpdate = found
            updateStatusMessage = "Version ${found.version} available"
        }
    }

    LaunchedEffect(pendingIntent, settings?.onboardingCompleted) {
        val intent = pendingIntent ?: return@LaunchedEffect
        if (settings?.onboardingCompleted != true) return@LaunchedEffect
        when {
            intent.action == MainActivity.ACTION_CALLBACK_PEER -> {
                val uuid = intent.getStringExtra(NotificationHelper.EXTRA_PEER_UUID).orEmpty()
                val name = intent.getStringExtra(NotificationHelper.EXTRA_PEER_NAME).orEmpty()
                val ip = intent.getStringExtra(NotificationHelper.EXTRA_PEER_IP).orEmpty()
                val port = intent.getIntExtra(
                    NotificationHelper.EXTRA_PEER_PORT,
                    NetworkPorts.TCP_SIGNALING_PORT
                )
                if (uuid.isNotBlank() || ip.isNotBlank()) {
                    startCallWithMicCheck(uuid.ifBlank { "manual-$ip-$port" }, name, ip, port)
                }
            }
            intent.getBooleanExtra(NotificationHelper.EXTRA_OPEN_HISTORY, false) -> {
                selectedTab = MainTab.RECENTS
                subRoute = SubRoute.NONE
            }
            intent.getBooleanExtra(NotificationHelper.EXTRA_OPEN_CALL, false) -> {
                isCallMinimized = false
            }
        }
        onConsumeIntent()
    }

    LaunchedEffect(callState) {
        when (callState) {
            is CallState.Idle, is CallState.Incoming -> isCallMinimized = false
            else -> Unit
        }
    }

    if (settings != null && !settings!!.onboardingCompleted) {
        OnboardingScreen(
            initialName = settings!!.displayName,
            deviceUuid = settings!!.deviceUuid,
            notificationHelper = container.notificationHelper,
            onSaveName = { newName ->
                scope.launch { container.settingsRepository.setDisplayName(newName) }
            },
            onTriggerTestPopup = { modeLabel ->
                CallService.start(app)
                container.callManager.triggerTestIncomingPopup(delayMs = 5_000L, modeLabel = modeLabel)
            },
            onComplete = {
                scope.launch {
                    container.settingsRepository.setOnboardingCompleted(true)
                    CallService.start(app)
                    WatchdogWorker.schedule(app)
                }
            }
        )
        return
    }

    // Active / Incoming / Outgoing / Ended call overlay
    when (val activeCall = callState) {
        is CallState.Incoming -> {
            BackHandler(enabled = true) {}
            val saved = savedContacts.firstOrNull { it.uuid == activeCall.peerUuid }
            val avatarColor = saved?.avatarColor ?: discoveredPeers[activeCall.peerUuid]?.avatarColor
            val isLocked = remember(resumeTick) {
                (app.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == true
            }
            IncomingCallScreen(
                callerName = activeCall.peerName,
                callerUuid = activeCall.peerUuid,
                callerAvatarColor = avatarColor,
                signalBars = peerBars[activeCall.peerUuid],
                useSlideToAnswer = isLocked,
                onDecline = { container.callManager.declineIncomingCall() },
                onAccept = { acceptIncomingWithMicCheck() }
            )
            return
        }
        is CallState.Outgoing, is CallState.Active, is CallState.Ended -> {
            if (!isCallMinimized || activeCall is CallState.Ended) {
                BackHandler(enabled = true) {
                    if (activeCall !is CallState.Ended) {
                        isCallMinimized = true
                    }
                }
                val activeUuid = when (activeCall) {
                    is CallState.Outgoing -> activeCall.peerUuid
                    is CallState.Active -> activeCall.peerUuid
                    is CallState.Ended -> activeCall.peerUuid
                    else -> ""
                }
                val onlineForAdd = remember(discoveredPeers) { discoveredPeers.values.toList() }
                val saved = savedContacts.firstOrNull { it.uuid == activeUuid }
                val avatarColor = saved?.avatarColor ?: discoveredPeers[activeUuid]?.avatarColor
                OutgoingAndActiveCallScreen(
                    state = activeCall,
                    peerAvatarColor = avatarColor,
                    signalBars = peerBars[activeUuid],
                    discoveredPeers = onlineForAdd,
                    peerBarsMap = peerBars,
                    askBeforeRecording = effectiveSettings.askBeforeRecording,
                    onToggleMute = { container.callManager.toggleMute() },
                    onToggleSpeaker = { container.callManager.toggleSpeaker() },
                    onToggleBluetooth = { container.callManager.toggleBluetooth() },
                    onSelectAudioRoute = { route -> container.callManager.selectAudioRoute(route) },
                    onToggleHold = { container.callManager.toggleLocalHold() },
                    onToggleRecord = { confirmed -> container.callManager.toggleRecording(confirmed) },
                    onAddParticipant = { uuid, name, ip, port, asConf ->
                        if (asConf) {
                            container.callManager.addParticipantToConference(uuid, name, ip, port)
                        } else {
                            container.callManager.holdAndStartSecondCall(uuid, name, ip, port)
                        }
                    },
                    onRemoveConfMember = { memberUuid ->
                        container.callManager.removeConferenceParticipant(memberUuid)
                    },
                    onMergeHeldCall = { container.callManager.mergeHeldIntoConference() },
                    onMinimize = { isCallMinimized = true },
                    onEndCall = { container.callManager.endCall() },
                    onHoldAndAcceptWaiting = { container.callManager.holdAndAcceptWaitingCall() },
                    onEndAndAcceptWaiting = { container.callManager.endActiveAndAcceptWaitingCall() },
                    onDeclineWaiting = { container.callManager.declineWaitingCall() },
                    onSwapHeld = { container.callManager.swapHeldAndActiveCall() },
                    onEndHeld = { container.callManager.endHeldCall() }
                )
                return
            }
        }
        CallState.Idle -> Unit
    }

    if (subRoute != SubRoute.NONE) {
        BackHandler { subRoute = SubRoute.NONE }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(LocalCallColors.Background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            when (subRoute) {
                SubRoute.ADD_MANUAL -> {
                    AddManualScreen(
                        onProbePeer = { ip, port ->
                            container.discoveryManager.sendDirectProbe(ip)
                            SignalingClient.probePeer(ip, port)
                        },
                        onSaveContact = { uuid, name, ip, port ->
                            scope.launch {
                                container.peerRepository.saveOrToggleStar(
                                    uuid = uuid,
                                    name = name,
                                    ip = ip,
                                    port = port,
                                    starred = false,
                                    isManual = true
                                )
                                subRoute = SubRoute.NONE
                            }
                        },
                        onSaveAndCall = { uuid, name, ip, port ->
                            scope.launch {
                                container.peerRepository.saveOrToggleStar(
                                    uuid = uuid,
                                    name = name,
                                    ip = ip,
                                    port = port,
                                    starred = false,
                                    isManual = true
                                )
                                subRoute = SubRoute.NONE
                                startCallWithMicCheck(uuid, name, ip, port)
                            }
                        },
                        onBack = { subRoute = SubRoute.NONE }
                    )
                }
                SubRoute.BATTERY_BACKGROUND -> {
                    BatteryBackgroundScreen(
                        batteryMode = effectiveSettings.batteryMode,
                        onSelectBatteryMode = { mode ->
                            scope.launch { container.settingsRepository.setBatteryMode(mode) }
                        },
                        onBack = { subRoute = SubRoute.NONE }
                    )
                }
                SubRoute.CALL_POPUP_HEALTH -> {
                    CallPopupHealthScreen(
                        notificationHelper = container.notificationHelper,
                        onRequestRuntimeNotificationPermission = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        },
                        onTriggerTestPopup = { modeLabel ->
                            CallService.start(app)
                            container.callManager.triggerTestIncomingPopup(delayMs = 5_000L, modeLabel = modeLabel)
                        },
                        onBack = { subRoute = SubRoute.NONE }
                    )
                }
                SubRoute.RECORDINGS -> {
                    RecordingsScreen(
                        onBack = { subRoute = SubRoute.NONE }
                    )
                }
                SubRoute.DEBUG -> {
                    DebugScreen(
                        localUuid = effectiveSettings.deviceUuid,
                        debugStats = debugStats,
                        wifiStatus = wifiStatus,
                        discoveredPeers = discoveredPeers,
                        peerBars = peerBars,
                        onBack = { subRoute = SubRoute.NONE }
                    )
                }
                SubRoute.NONE -> Unit
            }
        }
        return
    }

    val notificationsEnabled = remember(resumeTick) {
        container.notificationHelper.areNotificationsEnabled()
    }
    val canUseFsi = remember(resumeTick) {
        container.notificationHelper.canUseFullScreenIntent()
    }
    val isChannelHealthy = remember(resumeTick) {
        container.notificationHelper.isIncomingChannelHealthy()
    }
    val canOverlay = remember(resumeTick) {
        container.notificationHelper.canDrawOverlays()
    }

    val criticalPopupIssues = remember(notificationsEnabled, canUseFsi, isChannelHealthy) {
        val issues = mutableListOf<String>()
        if (!notificationsEnabled) issues.add("Notifications disabled")
        if (!canUseFsi) issues.add("Full-screen call permission off")
        if (!isChannelHealthy) issues.add("Incoming call channel blocked or low priority")
        issues
    }
    val totalHealthIssues = criticalPopupIssues.size + if (canOverlay) 0 else 1

    Scaffold(
        containerColor = LocalCallColors.Background,
        bottomBar = {
            Column(modifier = Modifier.background(LocalCallColors.Background)) {
                HorizontalDivider(thickness = 0.5.dp, color = LocalCallColors.Hairline)
                NavigationBar(
                    containerColor = LocalCallColors.Background,
                    tonalElevation = 0.dp
                ) {
                    val itemColors = NavigationBarItemDefaults.colors(
                        selectedIconColor = LocalCallColors.TextPrimary,
                        selectedTextColor = LocalCallColors.TextPrimary,
                        unselectedIconColor = LocalCallColors.TextTertiary,
                        unselectedTextColor = LocalCallColors.TextTertiary,
                        indicatorColor = androidx.compose.ui.graphics.Color.Transparent
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.RECENTS,
                        onClick = { selectedTab = MainTab.RECENTS },
                        icon = { Icon(Icons.Outlined.History, contentDescription = "Recents") },
                        label = { Text("Recents", fontSize = 11.sp, fontWeight = FontWeight.Medium) },
                        colors = itemColors
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.CONTACTS,
                        onClick = { selectedTab = MainTab.CONTACTS },
                        icon = { Icon(Icons.Outlined.People, contentDescription = "Contacts") },
                        label = { Text("Contacts", fontSize = 11.sp, fontWeight = FontWeight.Medium) },
                        colors = itemColors
                    )
                    NavigationBarItem(
                        selected = selectedTab == MainTab.SETTINGS,
                        onClick = { selectedTab = MainTab.SETTINGS },
                        icon = { Icon(Icons.Outlined.Settings, contentDescription = "Settings") },
                        label = { Text("Settings", fontSize = 11.sp, fontWeight = FontWeight.Medium) },
                        colors = itemColors
                    )
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val activeMinimized = if (isCallMinimized && (callState is CallState.Active || callState is CallState.Outgoing)) {
                callState
            } else null
            if (activeMinimized != null) {
                val barText = when (activeMinimized) {
                    is CallState.Active -> "Active call: ${activeMinimized.peerName} • ${formatDuration(activeMinimized.elapsedSeconds)} • Tap to return"
                    is CallState.Outgoing -> "Calling ${activeMinimized.peerName} • Tap to return"
                    else -> "Return to active call"
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { isCallMinimized = false },
                    color = LocalCallColors.Green,
                    shadowElevation = 0.dp,
                    tonalElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Call,
                            contentDescription = null,
                            tint = androidx.compose.ui.graphics.Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = barText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = androidx.compose.ui.graphics.Color.White,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
            // Non-dismissable popup health warning banner when critical OS permissions/channel are blocked
            if (criticalPopupIssues.isNotEmpty()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { subRoute = SubRoute.CALL_POPUP_HEALTH },
                    color = LocalCallColors.SecondarySurface,
                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                    shadowElevation = 0.dp,
                    tonalElevation = 0.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = LocalCallColors.Red,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "${criticalPopupIssues.first()} — incoming calls may not pop up. Tap to fix.",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (selectedTab) {
                    MainTab.RECENTS -> {
                        HistoryScreen(
                            history = callHistory,
                            discoveredPeers = discoveredPeers,
                            savedContacts = savedContacts,
                            peerBars = peerBars,
                            onCallBack = { entry ->
                                val saved = savedContacts.firstOrNull { it.uuid == entry.peerUuid }
                                val live = discoveredPeers[entry.peerUuid]
                                startCallWithMicCheck(
                                    uuid = entry.peerUuid,
                                    name = saved?.effectiveDisplayName(live?.name ?: entry.peerName)
                                        ?: live?.name
                                        ?: entry.peerName,
                                    ip = live?.ip ?: entry.peerIp,
                                    port = live?.tcpPort ?: entry.peerPort
                                )
                            },
                            onOpenContactCard = { uuid, name, ip, port ->
                                contactSheetSeed = SelectedContactSheetSeed(uuid, name, ip, port)
                            },
                            onDeleteItem = { id ->
                                scope.launch { container.peerRepository.deleteHistoryItem(id) }
                            },
                            onClearAll = {
                                scope.launch { container.peerRepository.clearHistory() }
                            },
                            onOpenRecordings = { subRoute = SubRoute.RECORDINGS },
                            availableUpdate = availableUpdate,
                            dismissedUpdateVersion = effectiveSettings.dismissedUpdateVersion,
                            onOpenUpdateUrl = openUpdateDownloadUrl,
                            onDismissUpdate = { ver ->
                                scope.launch { container.settingsRepository.setDismissedUpdateVersion(ver) }
                            }
                        )
                    }
                    MainTab.CONTACTS -> {
                        ContactsScreen(
                            wifiStatus = wifiStatus,
                            discoveredPeers = discoveredPeers,
                            savedContacts = savedContacts,
                            peerBars = peerBars,
                            onRefreshDiscovery = { CallService.requestDiscoveryRefresh(app) },
                            onCallPeer = { uuid, name, ip, port ->
                                startCallWithMicCheck(uuid, name, ip, port)
                            },
                            onOpenContactCard = { uuid, name, ip, port ->
                                contactSheetSeed = SelectedContactSheetSeed(uuid, name, ip, port)
                            },
                            onOpenAddManual = { subRoute = SubRoute.ADD_MANUAL }
                        )
                    }
                    MainTab.SETTINGS -> {
                        SettingsScreen(
                            settings = effectiveSettings,
                            wifiStatus = wifiStatus,
                            canUseFullScreenIntent = canUseFsi,
                            popupIssuesCount = totalHealthIssues,
                            onUpdateName = { newName ->
                                scope.launch { container.settingsRepository.setDisplayName(newName) }
                            },
                            onUpdateAvatarColor = { colorHex ->
                                scope.launch { container.settingsRepository.setAvatarColor(colorHex) }
                            },
                            onToggleRingtone = { enabled ->
                                scope.launch { container.settingsRepository.setRingtoneEnabled(enabled) }
                            },
                            onPickSystemRingtone = { uri, title ->
                                scope.launch {
                                    container.settingsRepository.setRingtoneSelection(uri, title)
                                    container.notificationHelper.ensureChannels(uri)
                                }
                            },
                            onPickCustomAudioUri = { docUri ->
                                scope.launch {
                                    val copied = container.settingsRepository.copyPickedAudioToAppStorage(docUri)
                                    if (copied != null) {
                                        container.settingsRepository.setRingtoneSelection(copied.first, copied.second)
                                        container.notificationHelper.ensureChannels(copied.first)
                                        Toast.makeText(app, "Ringtone set: ${copied.second}", Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(app, "Could not read selected audio file", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            onChangeRingtoneVolume = { vol ->
                                scope.launch { container.settingsRepository.setRingtoneVolume(vol) }
                            },
                            onTestRingtone = {
                                container.alertPlayer.startTestRingtone(
                                    customRingtoneUri = effectiveSettings.ringtoneUri,
                                    ringtoneVolume = effectiveSettings.ringtoneVolume,
                                    scope = scope
                                )
                            },
                            onToggleVibration = { enabled ->
                                scope.launch { container.settingsRepository.setVibrationEnabled(enabled) }
                            },
                            onToggleDnd = { enabled ->
                                scope.launch { container.settingsRepository.setDndEnabled(enabled) }
                            },
                            onToggleAskBeforeRecording = { enabled ->
                                scope.launch { container.settingsRepository.setAskBeforeRecording(enabled) }
                            },
                            onOpenRecordings = { subRoute = SubRoute.RECORDINGS },
                            onSelectBatteryMode = { mode: BatteryMode ->
                                scope.launch { container.settingsRepository.setBatteryMode(mode) }
                            },
                            onOpenCallPopupHealth = { subRoute = SubRoute.CALL_POPUP_HEALTH },
                            onOpenBatteryBackground = { subRoute = SubRoute.BATTERY_BACKGROUND },
                            onOpenAddManual = { subRoute = SubRoute.ADD_MANUAL },
                            onOpenDebugScreen = {
                                container.wifiMonitor.refreshNow()
                                subRoute = SubRoute.DEBUG
                            },
                            availableUpdate = availableUpdate,
                            isCheckingUpdates = isCheckingUpdates,
                            updateStatusMessage = updateStatusMessage,
                            onCheckForUpdates = runManualUpdateCheck,
                            onOpenUpdateUrl = openUpdateDownloadUrl
                        )
                    }
                }
            }
        }
    }

    val sheetSeed = contactSheetSeed
    if (sheetSeed != null) {
        val saved = savedContacts.firstOrNull { it.uuid == sheetSeed.uuid }
        val live = discoveredPeers[sheetSeed.uuid]
        val peerHistory by remember(sheetSeed.uuid) {
            container.peerRepository.observeHistoryForPeer(sheetSeed.uuid)
        }.collectAsStateWithLifecycle(initialValue = emptyList())

        val cardModel = ContactCardModel(
            uuid = sheetSeed.uuid,
            networkName = live?.name ?: saved?.displayName ?: sheetSeed.networkName,
            nickname = saved?.nickname.orEmpty(),
            ip = live?.ip ?: saved?.lastKnownIp ?: sheetSeed.ip,
            port = live?.tcpPort ?: saved?.lastKnownPort ?: sheetSeed.port,
            isOnline = live != null,
            lastSeenAtMs = live?.lastSeenAtMs ?: saved?.lastSeenAtMs ?: 0L,
            isStarred = saved?.isStarred == true,
            isMuted = saved?.isMuted == true,
            isBlocked = saved?.isBlocked == true,
            canDelete = saved != null,
            avatarColor = saved?.avatarColor ?: live?.avatarColor,
            signalBars = if (live != null) (peerBars[sheetSeed.uuid] ?: 4) else null
        )

        ContactDetailSheet(
            contact = cardModel,
            peerHistory = peerHistory,
            onDismiss = { contactSheetSeed = null },
            onCall = {
                startCallWithMicCheck(cardModel.uuid, cardModel.effectiveName, cardModel.ip, cardModel.port)
            },
            onToggleStar = {
                scope.launch {
                    container.peerRepository.saveOrToggleStar(
                        uuid = cardModel.uuid,
                        name = cardModel.networkName,
                        ip = cardModel.ip,
                        port = cardModel.port,
                        starred = !cardModel.isStarred,
                        avatarColor = cardModel.avatarColor
                    )
                }
            },
            onToggleMute = {
                scope.launch {
                    container.peerRepository.setMuted(
                        uuid = cardModel.uuid,
                        nameHint = cardModel.networkName,
                        ipHint = cardModel.ip,
                        portHint = cardModel.port,
                        muted = !cardModel.isMuted
                    )
                }
            },
            onToggleBlocked = {
                scope.launch {
                    container.peerRepository.setBlocked(
                        uuid = cardModel.uuid,
                        nameHint = cardModel.networkName,
                        ipHint = cardModel.ip,
                        portHint = cardModel.port,
                        blocked = !cardModel.isBlocked
                    )
                }
            },
            onSaveNickname = { newNickname ->
                scope.launch {
                    container.peerRepository.setNickname(
                        uuid = cardModel.uuid,
                        nameHint = cardModel.networkName,
                        ipHint = cardModel.ip,
                        portHint = cardModel.port,
                        nickname = newNickname
                    )
                }
            },
            onDeleteContact = {
                scope.launch { container.peerRepository.deleteSavedContact(cardModel.uuid) }
            }
        )
    }
}
