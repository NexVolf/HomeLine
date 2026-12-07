package com.localcall.app

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PopupDisplayStep
import com.localcall.app.model.CallState
import com.localcall.app.service.CallService
import com.localcall.app.service.NotificationHelper
import com.localcall.app.ui.call.IncomingCallScreen
import com.localcall.app.ui.call.OutgoingAndActiveCallScreen
import com.localcall.app.ui.theme.LocalCallTheme

class IncomingCallActivity : ComponentActivity() {

    private var extraCallId by mutableStateOf("")
    private var extraPeerUuid by mutableStateOf("")
    private var extraPeerName by mutableStateOf("")
    private var launchStep by mutableStateOf(PopupDisplayStep.DIRECT_START_ACTIVITY)
    private var inviteArrivalMs by mutableLongStateOf(0L)
    private var isKeyguardLockedState by mutableStateOf(false)
    private var didLogFirstFrameForCallId by mutableStateOf("")

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val container = (application as LocalCallApp).container
        if (granted) {
            container.callManager.acceptIncomingCall()
        } else {
            Toast.makeText(
                this,
                "Microphone permission is required to answer voice calls",
                Toast.LENGTH_SHORT
            ).show()
            container.callManager.declineIncomingCall()
            finishAndRemoveTaskSafely()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        configureLockScreenWindow()
        super.onCreate(savedInstanceState)

        applyIncomingIntent(intent)

        if (intent?.getBooleanExtra(NotificationHelper.EXTRA_AUTO_ACCEPT, false) == true) {
            handleUserAccept()
        }

        val container = (application as LocalCallApp).container
        val existingState = container.callManager.callState.value
        if (existingState !is CallState.Incoming && existingState !is CallState.Active && existingState !is CallState.Outgoing) {
            AppLogger.popup("IncomingCallActivity finishing in onCreate because callState=$existingState")
            finishAndRemoveTaskSafely()
            return
        }

        setContent {
            LocalCallTheme {
                val callState by container.callManager.callState.collectAsStateWithLifecycle()
                val discoveredPeers by container.discoveryManager.peersFlow.collectAsStateWithLifecycle()
                val peerBars by container.linkQualityTracker.peerBarsFlow.collectAsStateWithLifecycle()
                val savedContacts by container.peerRepository.savedContactsFlow
                    .collectAsStateWithLifecycle(initialValue = emptyList())
                val settings by container.settingsRepository.settingsFlow
                    .collectAsStateWithLifecycle(initialValue = null)

                BackHandler(enabled = true) {
                    if (callState is CallState.Active) {
                        val openMain = Intent(this@IncomingCallActivity, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                        }
                        runCatching { startActivity(openMain) }
                        finish()
                    }
                }

                when (val s = callState) {
                    is CallState.Incoming -> {
                        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                        val lockedNow = km.isKeyguardLocked || isKeyguardLockedState
                        val useSlide = lockedNow ||
                            launchStep == PopupDisplayStep.FULL_SCREEN_INTENT ||
                            launchStep == PopupDisplayStep.OVERLAY_WINDOW ||
                            launchStep == PopupDisplayStep.TELECOM_SELF_MANAGED

                        val saved = savedContacts.firstOrNull { it.uuid == s.peerUuid }
                        val avatarColor = saved?.avatarColor ?: discoveredPeers[s.peerUuid]?.avatarColor

                        IncomingCallScreen(
                            callerName = s.peerName,
                            callerUuid = s.peerUuid,
                            callerAvatarColor = avatarColor,
                            signalBars = peerBars[s.peerUuid],
                            useSlideToAnswer = useSlide,
                            onDecline = {
                                container.callManager.declineIncomingCall()
                                finishAndRemoveTaskSafely()
                            },
                            onAccept = { handleUserAccept() }
                        )

                        SideEffect {
                            if (didLogFirstFrameForCallId != s.callId) {
                                didLogFirstFrameForCallId = s.callId
                                val arrival = inviteArrivalMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
                                val latencyMs = (SystemClock.elapsedRealtime() - arrival).coerceAtLeast(0L)
                                AppLogger.popup(
                                    "IncomingCallActivity first frame rendered callId=${s.callId} " +
                                        "step=${launchStep.label} latency=${latencyMs}ms useSlide=$useSlide"
                                )
                                AppLogger.recordPopupOutcome(
                                    callId = s.callId,
                                    step = launchStep,
                                    activityDisplayed = true,
                                    note = "Shown via ${launchStep.label} in ${latencyMs}ms",
                                    latencyMs = latencyMs
                                )
                            }
                        }
                    }

                    is CallState.Outgoing, is CallState.Active, is CallState.Ended -> {
                        val activeUuid = when (s) {
                            is CallState.Outgoing -> s.peerUuid
                            is CallState.Active -> s.peerUuid
                            is CallState.Ended -> s.peerUuid
                            else -> ""
                        }
                        val onlineForAdd = remember(discoveredPeers, savedContacts) {
                            discoveredPeers.values.toList()
                        }
                        val saved = savedContacts.firstOrNull { it.uuid == activeUuid }
                        val avatarColor = saved?.avatarColor ?: discoveredPeers[activeUuid]?.avatarColor

                        OutgoingAndActiveCallScreen(
                            state = s,
                            peerAvatarColor = avatarColor,
                            signalBars = peerBars[activeUuid],
                            discoveredPeers = onlineForAdd,
                            peerBarsMap = peerBars,
                            askBeforeRecording = settings?.askBeforeRecording == true,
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
                            onMinimize = {
                                val openMain = Intent(this@IncomingCallActivity, MainActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                }
                                runCatching { startActivity(openMain) }
                                finish()
                            },
                            onEndCall = {
                                container.callManager.endCall()
                                finishAndRemoveTaskSafely()
                            },
                            onHoldAndAcceptWaiting = { container.callManager.holdAndAcceptWaitingCall() },
                            onEndAndAcceptWaiting = { container.callManager.endActiveAndAcceptWaitingCall() },
                            onDeclineWaiting = { container.callManager.declineWaitingCall() },
                            onSwapHeld = { container.callManager.swapHeldAndActiveCall() },
                            onEndHeld = { container.callManager.endHeldCall() }
                        )
                    }

                    CallState.Idle -> {
                        LaunchedEffect(Unit) {
                            finishAndRemoveTaskSafely()
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        configureLockScreenWindow()
        super.onNewIntent(intent)
        setIntent(intent)
        applyIncomingIntent(intent)
        if (intent.getBooleanExtra(NotificationHelper.EXTRA_AUTO_ACCEPT, false)) {
            handleUserAccept()
        }
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        // Activity reached foreground visibly — remove redundant overlay fallback if active
        CallService.dismissOverlayIfVisible()
        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        isKeyguardLockedState = km.isKeyguardLocked
        val cur = (application as LocalCallApp).container.callManager.callState.value
        val activeCallId = (cur as? CallState.Incoming)?.callId ?: extraCallId
        val arrival = inviteArrivalMs.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        val latencyMs = (SystemClock.elapsedRealtime() - arrival).coerceAtLeast(0L)
        if (cur is CallState.Incoming) {
            AppLogger.popup(
                "IncomingCallActivity.onResume() visible=true callId=$activeCallId locked=$isKeyguardLockedState " +
                    "step=${launchStep.label} latency=${latencyMs}ms"
            )
            AppLogger.recordPopupOutcome(
                callId = activeCallId,
                step = launchStep,
                activityDisplayed = true,
                note = "Displayed via ${launchStep.label} in ${latencyMs}ms",
                latencyMs = latencyMs
            )
        } else if (cur !is CallState.Active && cur !is CallState.Outgoing) {
            finishAndRemoveTaskSafely()
        }
    }

    override fun onPause() {
        isVisible = false
        super.onPause()
    }

    override fun onDestroy() {
        isVisible = false
        super.onDestroy()
    }

    private fun applyIncomingIntent(intent: Intent?) {
        extraCallId = intent?.getStringExtra(NotificationHelper.EXTRA_CALL_ID).orEmpty()
        extraPeerUuid = intent?.getStringExtra(NotificationHelper.EXTRA_PEER_UUID).orEmpty()
        extraPeerName = intent?.getStringExtra(NotificationHelper.EXTRA_PEER_NAME).orEmpty()
        inviteArrivalMs = intent?.getLongExtra(NotificationHelper.EXTRA_INVITE_ARRIVAL_MS, 0L)
            ?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        launchStep = intent?.getStringExtra(NotificationHelper.EXTRA_LAUNCH_STEP)
            ?.let { raw -> runCatching { PopupDisplayStep.valueOf(raw) }.getOrNull() }
            ?: PopupDisplayStep.DIRECT_START_ACTIVITY

        val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        isKeyguardLockedState = km.isKeyguardLocked
    }

    private fun handleUserAccept() {
        val container = (application as LocalCallApp).container
        // Dismiss keyguard ONLY when user explicitly accepts (never before accept)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked) {
                km.requestDismissKeyguard(this, null)
            }
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        }

        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            container.callManager.acceptIncomingCall()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun configureLockScreenWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
    }

    private fun finishAndRemoveTaskSafely() {
        if (isFinishing) return
        runCatching { finishAndRemoveTask() }.onFailure { finish() }
    }

    companion object {
        @Volatile
        var isVisible: Boolean = false
            private set
    }
}
