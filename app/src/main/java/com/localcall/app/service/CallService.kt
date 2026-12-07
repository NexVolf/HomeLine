package com.localcall.app.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.localcall.app.AppVisibilityTracker
import com.localcall.app.IncomingCallActivity
import com.localcall.app.LocalCallApp
import com.localcall.app.MainActivity
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PopupDisplayStep
import com.localcall.app.data.UserSettings
import com.localcall.app.model.CallState
import com.localcall.app.net.CallManager
import com.localcall.app.net.NetworkPorts
import com.localcall.app.telecom.LocalCallTelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class CallService : Service(), CallManager.ServiceController {

    private var serviceScope: CoroutineScope? = null
    private lateinit var powerManager: PowerManager
    private lateinit var keyguardManager: KeyguardManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var overlayManager: IncomingOverlayManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingOverlayVerifyRunnable: Runnable? = null

    @Suppress("DEPRECATION")
    private val incomingWakeLock: PowerManager.WakeLock by lazy {
        powerManager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "LocalCall:IncomingWakeLock"
        ).apply { setReferenceCounted(false) }
    }

    private val proximityWakeLock: PowerManager.WakeLock? by lazy {
        if (powerManager.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
            powerManager.newWakeLock(
                PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                "LocalCall:ProximityWakeLock"
            ).apply { setReferenceCounted(false) }
        } else {
            null
        }
    }

    private val app: LocalCallApp
        get() = application as LocalCallApp

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val discovery = app.container.discoveryManager
            when (action) {
                Intent.ACTION_SCREEN_ON -> {
                    discovery.updatePowerState(
                        screenOn = true,
                        deviceIdle = powerManager.isDeviceIdleMode
                    )
                }
                Intent.ACTION_SCREEN_OFF -> {
                    discovery.updatePowerState(
                        screenOn = false,
                        deviceIdle = powerManager.isDeviceIdleMode
                    )
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    discovery.updatePowerState(
                        screenOn = powerManager.isInteractive,
                        deviceIdle = powerManager.isDeviceIdleMode
                    )
                }
            }
        }
    }

    private var powerReceiverRegistered = false
    @Volatile private var currentWifiConnected = false
    @Volatile private var currentCallPeerName: String? = null
    @Volatile private var currentCallMuted: Boolean = false
    @Volatile private var isIncomingAlertActive = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        activeInstance = this
        AppLogger.init(applicationContext)
        AppLogger.i("LocalCallSvc", "CallService.onCreate()")

        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        overlayManager = IncomingOverlayManager(applicationContext)

        val container = app.container
        container.notificationHelper.ensureChannels()
        startIdleForeground()
        LocalCallTelecomManager.ensureRegistered(applicationContext)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        serviceScope = scope

        container.callManager.attachServiceController(this)
        registerPowerStateReceiver()

        // Defer all socket/NSD/DataStore/Room work off the main thread so startup and INVITE alerting stay instantaneous
        scope.launch(Dispatchers.IO) {
            container.wifiMonitor.start()
            container.signalingServer.start(NetworkPorts.TCP_SIGNALING_PORT)
            container.peerRepository.preloadContactCache()

            val initial = container.settingsRepository.currentSettings()
            container.notificationHelper.ensureChannels(initial.ringtoneUri)

            container.discoveryManager.start(
                uuid = initial.deviceUuid,
                name = initial.displayName,
                mode = initial.batteryMode,
                avatarColor = initial.avatarColor
            )
            container.discoveryManager.updatePowerState(
                mode = initial.batteryMode,
                screenOn = powerManager.isInteractive,
                deviceIdle = powerManager.isDeviceIdleMode
            )

            launch {
                container.settingsRepository.settingsFlow.collect { settings ->
                    container.notificationHelper.ensureChannels(settings.ringtoneUri)
                    container.discoveryManager.updateIdentity(
                        uuid = settings.deviceUuid,
                        name = settings.displayName,
                        avatarColor = settings.avatarColor
                    )
                    container.discoveryManager.updatePowerState(
                        mode = settings.batteryMode,
                        screenOn = powerManager.isInteractive,
                        deviceIdle = powerManager.isDeviceIdleMode
                    )
                }
            }

            launch {
                container.wifiMonitor.wifiStatus.collect { status ->
                    currentWifiConnected = status.connected
                    container.discoveryManager.onWifiStateChanged(status.connected, status.localIp)
                    container.linkQualityTracker.updateEnvironment(
                        uiVisible = AppVisibilityTracker.isForeground,
                        wifiConnected = status.connected,
                        peers = container.discoveryManager.peersFlow.value
                    )
                    if (!status.connected) {
                        container.callManager.onWifiLost()
                    }
                    if (currentCallPeerName == null && !isIncomingAlertActive) {
                        updateIdleNotification()
                    }
                }
            }

            launch {
                container.discoveryManager.peersFlow.collect { peers ->
                    container.linkQualityTracker.updatePeerList(peers)
                }
            }

            launch {
                container.callManager.callState.collect { state ->
                    when (state) {
                        is CallState.Idle, is CallState.Ended -> {
                            setProximityScreenOffEnabled(false)
                            if (currentCallPeerName != null && !isIncomingAlertActive) {
                                demoteToIdleForeground()
                            }
                        }
                        is CallState.Active -> {
                            if (currentCallMuted != state.isMuted && currentCallPeerName != null) {
                                currentCallMuted = state.isMuted
                                container.notificationHelper.updateActiveCallNotification(state.peerName, state.isMuted)
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_REFRESH_DISCOVERY -> {
                if (!isIncomingAlertActive && currentCallPeerName == null) startIdleForeground()
                serviceScope?.launch(Dispatchers.IO) {
                    app.container.wifiMonitor.refreshNow()
                    app.container.discoveryManager.triggerManualRefresh()
                } ?: run {
                    app.container.discoveryManager.triggerManualRefresh()
                }
            }
            ACTION_INCOMING_ALERT -> {
                val callId = intent.getStringExtra(NotificationHelper.EXTRA_CALL_ID).orEmpty()
                val peerUuid = intent.getStringExtra(NotificationHelper.EXTRA_PEER_UUID).orEmpty()
                val peerName = intent.getStringExtra(NotificationHelper.EXTRA_PEER_NAME) ?: "HomeLine"
                val peerIp = intent.getStringExtra(NotificationHelper.EXTRA_PEER_IP).orEmpty()
                val suppressSound = intent.getBooleanExtra(EXTRA_SUPPRESS_SOUND, false)
                val arrivalMs = intent.getLongExtra(
                    NotificationHelper.EXTRA_INVITE_ARRIVAL_MS,
                    SystemClock.elapsedRealtime()
                )
                val settings = app.container.settingsRepository.fastCachedSettings()
                startIncomingCallAlert(callId, peerUuid, peerName, peerIp, settings, suppressSound, arrivalMs)
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (currentCallPeerName == null && !isIncomingAlertActive) {
                    startIdleForeground()
                }
            }
        }
        return START_STICKY
    }

    override fun startIncomingCallAlert(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        settings: UserSettings,
        suppressSound: Boolean,
        inviteArrivalMs: Long
    ) {
        isIncomingAlertActive = true
        val container = app.container
        val helper = container.notificationHelper

        val isScreenOn = powerManager.isInteractive
        val isKeyguardLocked = keyguardManager.isKeyguardLocked
        val overlayGranted = helper.canDrawOverlays()
        val fsiGranted = helper.canUseFullScreenIntent()
        val channelImp = helper.getIncomingChannelImportanceLabel()
        val appFg = AppVisibilityTracker.isForeground
        val cachedAvatar = container.peerRepository.avatarColorCached(peerUuid)
            ?: container.discoveryManager.peersFlow.value[peerUuid]?.avatarColor
        val cachedBars = container.linkQualityTracker.peerBarsFlow.value[peerUuid]

        AppLogger.popup(
            "4-layer popup start callId=$callId screenOn=$isScreenOn keyguard=$isKeyguardLocked " +
                "overlay=$overlayGranted fsi=$fsiGranted fg=$appFg channel=$channelImp suppressSound=$suppressSound"
        )

        // Acquire screen-bright + wakeup WakeLock (30 s safety timeout) so locked screen turns on immediately
        runCatching {
            if (incomingWakeLock.isHeld) incomingWakeLock.release()
            incomingWakeLock.acquire(30_000L)
        }.onFailure {
            AppLogger.popup("Incoming WakeLock failed: ${it.message}", isError = true)
        }

        // Start audio ringtone & repeating vibration immediately unless muted contact or DND
        if (!suppressSound) {
            container.alertPlayer.startIncomingAlert(
                ringtoneEnabled = settings.ringtoneEnabled,
                customRingtoneUri = settings.ringtoneUri,
                ringtoneVolume = settings.ringtoneVolume,
                vibrationEnabled = settings.vibrationEnabled,
                dndEnabled = settings.dndEnabled
            )
        }

        // Layer 1: Android TelecomManager Self-Managed ConnectionService (VoIP OS exemptions)
        val telecomOk = LocalCallTelecomManager.addIncomingCall(
            context = applicationContext,
            callId = callId,
            peerUuid = peerUuid,
            peerName = peerName,
            peerIp = peerIp,
            inviteArrivalMs = inviteArrivalMs
        )

        // Layer 2: CallService.startForeground() + FSI Notification on "incoming_call_v3"
        val incomingNotif = helper.buildIncomingCallNotification(
            callId = callId,
            peerUuid = peerUuid,
            peerName = peerName,
            peerIp = peerIp,
            inviteArrivalMs = inviteArrivalMs
        )
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        val fgOk = safeStartForegroundWithId(
            notificationId = NotificationHelper.NOTIFICATION_ID_INCOMING,
            notification = incomingNotif,
            fgsType = fgsType
        )
        AppLogger.popup("Layer 2 startForeground(${NotificationHelper.CHANNEL_INCOMING}) ok=$fgOk")

        var primaryDispatchedStep = when {
            telecomOk -> PopupDisplayStep.TELECOM_SELF_MANAGED
            fsiGranted -> PopupDisplayStep.FULL_SCREEN_INTENT
            else -> PopupDisplayStep.HEADS_UP_NOTIFICATION
        }

        // Layer 3: Direct startActivity when overlay permission is granted or app is foregrounded
        if (overlayGranted || appFg) {
            val directStep = if (overlayGranted || appFg) {
                PopupDisplayStep.DIRECT_START_ACTIVITY
            } else {
                PopupDisplayStep.FULL_SCREEN_INTENT
            }
            val directIntent = Intent(this, IncomingCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION
                putExtra(NotificationHelper.EXTRA_CALL_ID, callId)
                putExtra(NotificationHelper.EXTRA_PEER_UUID, peerUuid)
                putExtra(NotificationHelper.EXTRA_PEER_NAME, peerName)
                putExtra(NotificationHelper.EXTRA_PEER_IP, peerIp)
                putExtra(NotificationHelper.EXTRA_INVITE_ARRIVAL_MS, inviteArrivalMs)
                putExtra(NotificationHelper.EXTRA_LAUNCH_STEP, directStep.name)
            }
            val directResult = runCatching { startActivity(directIntent) }
            if (directResult.isSuccess) {
                primaryDispatchedStep = PopupDisplayStep.DIRECT_START_ACTIVITY
                AppLogger.popup("Layer 3 direct startActivity dispatched (overlay=$overlayGranted fg=$appFg)")
            } else {
                AppLogger.popup(
                    "Layer 3 direct startActivity failed: ${directResult.exceptionOrNull()?.message}",
                    isError = true
                )
            }
        } else {
            AppLogger.popup("Layer 3 skipped (no overlay permission and app not in foreground)")
        }

        // Layer 4: WindowManager TYPE_APPLICATION_OVERLAY full-screen fallback
        // Immediately attach if overlay is granted & we are in background on unlocked screen,
        // and also verify at +140ms if Activity failed to become visible on any OEM.
        pendingOverlayVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        val showOverlayNow = overlayGranted && !appFg && !isKeyguardLocked && !IncomingCallActivity.isVisible
        if (showOverlayNow) {
            primaryDispatchedStep = PopupDisplayStep.OVERLAY_WINDOW
            showOverlayWindowForCall(
                callId = callId,
                peerUuid = peerUuid,
                peerName = peerName,
                avatarColor = cachedAvatar,
                signalBars = cachedBars,
                inviteArrivalMs = inviteArrivalMs
            )
        } else if (overlayGranted) {
            val verifyTask = Runnable {
                if (isIncomingAlertActive && !IncomingCallActivity.isVisible &&
                    container.callManager.callState.value is CallState.Incoming
                ) {
                    AppLogger.popup("Layer 4 fallback engaged after 140ms (Activity not visible yet)")
                    showOverlayWindowForCall(
                        callId = callId,
                        peerUuid = peerUuid,
                        peerName = peerName,
                        avatarColor = cachedAvatar,
                        signalBars = cachedBars,
                        inviteArrivalMs = inviteArrivalMs
                    )
                }
            }
            pendingOverlayVerifyRunnable = verifyTask
            mainHandler.postDelayed(verifyTask, 140L)
        }

        if (fsiGranted) {
            AppLogger.popup("Layer 2 FSI attached (channel=${NotificationHelper.CHANNEL_INCOMING}, importance=$channelImp)")
        } else {
            AppLogger.popup("Layer 2 FSI denied by OS — relying on Layers 1/3/4 or heads-up", isError = true)
        }

        val dispatchLatencyMs = (SystemClock.elapsedRealtime() - inviteArrivalMs).coerceAtLeast(0L)
        AppLogger.recordPopupOutcome(
            callId = callId,
            step = primaryDispatchedStep,
            activityDisplayed = IncomingCallActivity.isVisible || overlayManager.isShowing,
            note = "Layers dispatched (${primaryDispatchedStep.label}) in ${dispatchLatencyMs}ms",
            latencyMs = dispatchLatencyMs
        )

        helper.showIncomingCallNotification(callId, peerUuid, peerName, peerIp, inviteArrivalMs)
    }

    private fun showOverlayWindowForCall(
        callId: String,
        peerUuid: String,
        peerName: String,
        avatarColor: String?,
        signalBars: Int?,
        inviteArrivalMs: Long
    ) {
        val manager = app.container.callManager
        overlayManager.show(
            callId = callId,
            peerUuid = peerUuid,
            peerName = peerName,
            avatarColor = avatarColor,
            signalBars = signalBars,
            inviteArrivalMs = inviteArrivalMs,
            onDecline = {
                overlayManager.dismiss()
                manager.declineIncomingCall()
            },
            onAccept = {
                overlayManager.dismiss()
                manager.acceptIncomingCall(requireVisibleUiLaunch = true)
            }
        )
    }

    override fun stopIncomingCallAlert() {
        pendingOverlayVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingOverlayVerifyRunnable = null
        overlayManager.dismiss()
        if (!isIncomingAlertActive && !incomingWakeLock.isHeld) return
        isIncomingAlertActive = false
        AppLogger.popup("CallService.stopIncomingCallAlert() stopping alert & overlay")
        runCatching {
            if (incomingWakeLock.isHeld) incomingWakeLock.release()
        }
        app.container.alertPlayer.stopIncomingRingAndVibration()
        if (currentCallPeerName == null) {
            startIdleForeground()
        }
        app.container.notificationHelper.cancelIncomingCallNotification()
    }

    override fun promoteToCallForeground(peerName: String) {
        isIncomingAlertActive = false
        pendingOverlayVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingOverlayVerifyRunnable = null
        overlayManager.dismiss()
        runCatching { if (incomingWakeLock.isHeld) incomingWakeLock.release() }
        app.container.notificationHelper.cancelIncomingCallNotification()
        currentCallPeerName = peerName
        currentCallMuted = false
        val notification = app.container.notificationHelper.buildActiveCallNotification(peerName, isMuted = false)
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        val fgsType = if (hasMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }

        safeStartForegroundWithId(NotificationHelper.NOTIFICATION_ID_SERVICE, notification, fgsType)
    }

    override fun demoteToIdleForeground() {
        currentCallPeerName = null
        currentCallMuted = false
        setProximityScreenOffEnabled(false)
        if (!isIncomingAlertActive) {
            startIdleForeground()
        }
    }

    override fun setProximityScreenOffEnabled(enabled: Boolean) {
        val lock = proximityWakeLock ?: return
        runCatching {
            if (enabled) {
                if (!lock.isHeld) lock.acquire(2 * 60 * 60 * 1000L)
            } else {
                if (lock.isHeld) {
                    lock.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
                }
            }
        }
    }

    override fun launchCallUiToForeground(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String
    ) {
        val intent = Intent(this, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(NotificationHelper.EXTRA_CALL_ID, callId)
            putExtra(NotificationHelper.EXTRA_PEER_UUID, peerUuid)
            putExtra(NotificationHelper.EXTRA_PEER_NAME, peerName)
            putExtra(NotificationHelper.EXTRA_PEER_IP, peerIp)
        }
        runCatching { startActivity(intent) }.onFailure {
            val fallbackMain = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            runCatching { startActivity(fallbackMain) }
        }
    }

    override fun onDestroy() {
        isRunning = false
        if (activeInstance === this) activeInstance = null
        isIncomingAlertActive = false
        AppLogger.i("LocalCallSvc", "CallService.onDestroy()")
        pendingOverlayVerifyRunnable?.let { mainHandler.removeCallbacks(it) }
        overlayManager.dismiss()
        runCatching { if (incomingWakeLock.isHeld) incomingWakeLock.release() }
        setProximityScreenOffEnabled(false)
        unregisterPowerStateReceiver()
        val container = app.container
        container.callManager.attachServiceController(null)
        container.callManager.shutdown()
        container.linkQualityTracker.stop()
        container.signalingServer.stop()
        container.discoveryManager.stop()
        container.wifiMonitor.stop()
        serviceScope?.cancel()
        serviceScope = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startIdleForeground() {
        val notification = app.container.notificationHelper.buildIdleNotification(currentWifiConnected)
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            0
        }
        safeStartForegroundWithId(NotificationHelper.NOTIFICATION_ID_SERVICE, notification, fgsType)
    }

    private fun updateIdleNotification() {
        val notification = app.container.notificationHelper.buildIdleNotification(currentWifiConnected)
        runCatching {
            notificationManager.notify(NotificationHelper.NOTIFICATION_ID_SERVICE, notification)
        }
    }

    private fun safeStartForegroundWithId(
        notificationId: Int,
        notification: android.app.Notification,
        fgsType: Int
    ): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                notificationId,
                notification,
                fgsType
            )
            true
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                AppLogger.popup("ForegroundServiceStartNotAllowedException: ${e.message}", isError = true)
            } else {
                AppLogger.popup("startForeground error: ${e.message}", isError = true)
            }
            false
        }
    }

    private fun registerPowerStateReceiver() {
        if (powerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(
            this,
            powerReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        powerReceiverRegistered = true
    }

    private fun unregisterPowerStateReceiver() {
        if (!powerReceiverRegistered) return
        runCatching { unregisterReceiver(powerReceiver) }
        powerReceiverRegistered = false
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var activeInstance: CallService? = null

        const val ACTION_START = "com.localcall.app.action.START"
        const val ACTION_REFRESH_DISCOVERY = "com.localcall.app.action.REFRESH_DISCOVERY"
        const val ACTION_INCOMING_ALERT = "com.localcall.app.action.INCOMING_ALERT"
        const val ACTION_STOP = "com.localcall.app.action.STOP"
        const val EXTRA_SUPPRESS_SOUND = "extra_suppress_sound"

        fun dismissOverlayIfVisible() {
            activeInstance?.overlayManager?.dismiss()
        }

        fun start(context: Context) {
            val appCtx = context.applicationContext
            LocalCallTelecomManager.ensureRegistered(appCtx)
            val intent = Intent(appCtx, CallService::class.java).apply { action = ACTION_START }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Exception) {
                // Background start restricted until user opens app
            }
        }

        fun startIncomingCallService(
            context: Context,
            callId: String,
            peerUuid: String,
            peerName: String,
            peerIp: String,
            suppressSound: Boolean,
            inviteArrivalMs: Long = SystemClock.elapsedRealtime()
        ): Boolean {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallService::class.java).apply {
                action = ACTION_INCOMING_ALERT
                putExtra(NotificationHelper.EXTRA_CALL_ID, callId)
                putExtra(NotificationHelper.EXTRA_PEER_UUID, peerUuid)
                putExtra(NotificationHelper.EXTRA_PEER_NAME, peerName)
                putExtra(NotificationHelper.EXTRA_PEER_IP, peerIp)
                putExtra(NotificationHelper.EXTRA_INVITE_ARRIVAL_MS, inviteArrivalMs)
                putExtra(EXTRA_SUPPRESS_SOUND, suppressSound)
            }
            return try {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            } catch (e: Exception) {
                AppLogger.popup("startIncomingCallService blocked: ${e.message}", isError = true)
                false
            }
        }

        fun requestDiscoveryRefresh(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, CallService::class.java).apply {
                action = ACTION_REFRESH_DISCOVERY
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (_: Exception) {
                (appCtx as? LocalCallApp)?.container?.discoveryManager?.triggerManualRefresh()
            }
        }
    }
}
