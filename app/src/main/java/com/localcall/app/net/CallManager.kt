package com.localcall.app.net

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.DisconnectCause
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PeerRepository
import com.localcall.app.data.PopupDisplayStep
import com.localcall.app.data.SettingsRepository
import com.localcall.app.data.UserSettings
import com.localcall.app.model.AudioDebugStats
import com.localcall.app.model.AudioRoute
import com.localcall.app.model.CallDirection
import com.localcall.app.model.CallEndReason
import com.localcall.app.model.CallState
import com.localcall.app.model.ConfParticipantUi
import com.localcall.app.model.DiscoveredPeer
import com.localcall.app.model.DiscoverySource
import com.localcall.app.model.HeldCallNotice
import com.localcall.app.model.WaitingCallNotice
import com.localcall.app.service.CallService
import com.localcall.app.service.IncomingAlertPlayer
import com.localcall.app.service.NotificationHelper
import com.localcall.app.telecom.LocalCallConnectionService
import com.localcall.app.telecom.LocalCallTelecomManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

class CallManager(
    context: Context,
    private val settingsRepository: SettingsRepository,
    private val peerRepository: PeerRepository,
    private val discoveryManager: DiscoveryManager,
    private val alertPlayer: IncomingAlertPlayer,
    private val notificationHelper: NotificationHelper,
    private val linkQualityTracker: LinkQualityTracker? = null
) {
    interface ServiceController {
        fun startIncomingCallAlert(
            callId: String,
            peerUuid: String,
            peerName: String,
            peerIp: String,
            settings: UserSettings,
            suppressSound: Boolean = false,
            inviteArrivalMs: Long = SystemClock.elapsedRealtime()
        )
        fun stopIncomingCallAlert()
        fun promoteToCallForeground(peerName: String)
        fun demoteToIdleForeground()
        fun setProximityScreenOffEnabled(enabled: Boolean)
        fun launchCallUiToForeground(callId: String, peerUuid: String, peerName: String, peerIp: String)
    }

    private class CallLeg(
        val callId: String,
        val peerUuid: String,
        var peerName: String,
        val peerIp: String,
        val peerTcpPort: Int,
        var peerAudioPort: Int,
        var localAudioPort: Int,
        val direction: CallDirection,
        var protocolVersion: Int,
        var negotiatedCodec: String,
        val isRelayed: Boolean,
        val session: SignalingSession,
        var confId: String? = null,
        var hostUuid: String? = null,
        var connectedAtMs: Long = 0L,
        var elapsedSeconds: Long = 0L,
        var isRemoteOnHold: Boolean = false,
        var isPeerRecording: Boolean = false,
        var peerRecordingNoticed: Boolean = false,
        var lastActivityMs: Long = System.currentTimeMillis(),
        var readJob: Job? = null,
        var pingJob: Job? = null,
        var timeoutJob: Job? = null
    )

    private val appContext = context.applicationContext
    private var managerScope: CoroutineScope? = null

    private fun ensureScope(): CoroutineScope {
        val cur = managerScope
        if (cur != null && cur.isActive) return cur
        return CoroutineScope(SupervisorJob() + Dispatchers.IO).also {
            managerScope = it
        }
    }

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val callWakeLock: PowerManager.WakeLock = powerManager
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalCall:ActiveCallWakeLock")
        .apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifiLockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
    } else {
        WifiManager.WIFI_MODE_FULL_HIGH_PERF
    }

    private val callWifiLock: WifiLockHelper = WifiLockHelper(wifiManager, wifiLockMode)

    private class WifiLockHelper(wifiManager: WifiManager, mode: Int) {
        private val lock = wifiManager.createWifiLock(mode, "LocalCall:ActiveCallWifiLock")
            .apply { setReferenceCounted(false) }

        fun acquire() {
            runCatching { if (!lock.isHeld) lock.acquire() }
        }

        fun release() {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    private val _callState = MutableStateFlow<CallState>(CallState.Idle)
    val callState: StateFlow<CallState> = _callState.asStateFlow()

    private val stateMutex = Mutex()
    @Volatile private var serviceController: ServiceController? = null

    private var primaryLeg: CallLeg? = null
    private var heldLeg: CallLeg? = null
    private var waitingLeg: CallLeg? = null

    // Star-topology Conference Host State (self + up to 3 remotes = 4 total)
    private var activeConfId: String? = null
    private var isConfHost: Boolean = false
    private val confHostLegs = mutableListOf<CallLeg>()
    private val pendingConfDialLegs = mutableListOf<CallLeg>()
    private var remoteConfMembers: List<ConfMember> = emptyList()

    private var isLocalHold: Boolean = false
    private var currentRoute: AudioRoute = AudioRoute.EARPIECE

    private val callAudioRecorder = CallAudioRecorder(appContext)

    private var timerJob: Job? = null
    private var endedResetJob: Job? = null
    private var simulatedIncomingJob: Job? = null
    @Volatile private var simulatedCallId: String? = null

    private val audioStreamer: AudioStreamer = AudioStreamer(
        context = appContext,
        onStatsUpdated = { stats ->
            val current = _callState.value
            if (current is CallState.Active) {
                linkQualityTracker?.updateFromActiveCall(
                    peerUuid = current.peerUuid,
                    lossPercent = stats.packetLossPercent,
                    jitterMs = stats.jitterMs
                )
                _callState.value = current.copy(
                    quality = stats.quality,
                    packetLossPercent = stats.packetLossPercent,
                    jitterMs = stats.jitterMs,
                    bitrateKbps = stats.bitrateKbps,
                    frameMs = stats.frameMs
                )
            }
        },
        onBluetoothAvailabilityChanged = { available ->
            val current = _callState.value
            if (current is CallState.Active) {
                _callState.value = current.copy(
                    isBluetoothAvailable = available,
                    availableBluetoothDevices = if (available) audioStreamer.getBluetoothDeviceNames() else emptyList()
                )
            }
        },
        onBluetoothRouteChanged = { active ->
            val current = _callState.value
            if (current is CallState.Active) {
                _callState.value = current.copy(isBluetooth = active)
            }
        },
        onRouteChanged = { route ->
            currentRoute = route
            updateProximityLockForState()
            val current = _callState.value
            if (current is CallState.Active) {
                _callState.value = current.copy(
                    audioRoute = route,
                    isSpeaker = route == AudioRoute.SPEAKER,
                    isBluetooth = route == AudioRoute.BLUETOOTH
                )
            }
        },
        onCellularInterruption = { paused ->
            val current = _callState.value
            if (current is CallState.Active) {
                _callState.value = current.copy(isPausedBySystem = paused)
            }
        },
        onPermanentAudioFocusLoss = {
            ensureScope().launch(Dispatchers.IO) {
                endAllCalls(CallEndReason.CELLULAR_INTERRUPTION)
            }
        }
    )

    val debugStatsFlow: StateFlow<AudioDebugStats> = audioStreamer.debugStatsFlow

    fun attachServiceController(controller: ServiceController?) {
        serviceController = controller
    }

    fun startOutgoingCall(
        peerUuid: String,
        peerName: String,
        fallbackIp: String = "",
        fallbackPort: Int = NetworkPorts.TCP_SIGNALING_PORT
    ) {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val cur = _callState.value
                if (cur !is CallState.Idle && cur !is CallState.Ended) return@withLock
                endedResetJob?.cancel()
                startOutgoingCallInternalLocked(peerUuid, peerName, fallbackIp, fallbackPort)
            }
        }
    }

    private suspend fun startOutgoingCallInternalLocked(
        peerUuid: String,
        peerName: String,
        fallbackIp: String,
        fallbackPort: Int
    ) {
        val livePeer = discoveryManager.peersFlow.value[peerUuid]
        val cached = peerRepository.resolveCachedEndpoint(peerUuid)
        val targetIp = livePeer?.ip ?: fallbackIp.ifBlank { cached?.first.orEmpty() }
        val targetPort = livePeer?.tcpPort ?: fallbackPort.takeIf { it > 0 }
            ?: cached?.second ?: NetworkPorts.TCP_SIGNALING_PORT
        val resolvedName = livePeer?.name ?: peerName.ifBlank {
            peerRepository.findNameCached(peerUuid) ?: peerRepository.findNameForUuid(peerUuid) ?: targetIp
        }

        if (targetIp.isBlank() && discoveryManager.findRelayCandidate(peerUuid) == null) {
            if (heldLeg != null) {
                resumeHeldLegAfterSecondDialFailLocked()
            } else {
                showEndedBriefly(peerUuid, resolvedName, CallEndReason.FAILED, 0L)
            }
            return
        }

        val callId = UUID.randomUUID().toString()
        _callState.value = CallState.Outgoing(
            callId = callId,
            peerUuid = peerUuid,
            peerName = resolvedName,
            peerIp = targetIp,
            peerTcpPort = targetPort
        )
        serviceController?.promoteToCallForeground(resolvedName)
        acquireCallLocks()
        alertPlayer.startRingback(ensureScope(), speaker = false)

        val preferredPort = heldLeg?.localAudioPort ?: 0
        ensureScope().launch(Dispatchers.IO) {
            runOutgoingConnect(
                callId = callId,
                peerUuid = peerUuid,
                peerName = resolvedName,
                targetIp = targetIp,
                targetPort = targetPort,
                preferredVersion = livePeer?.protocolVersion ?: SignalingCodec.PROTOCOL_VERSION_V2,
                preferredLocalPort = preferredPort
            )
        }
    }

    /**
     * Critical path (<200ms): fires Telecom + Foreground Service FSI + Direct Activity + Overlay
     * immediately using zero-I/O cached state BEFORE any Room DB or DataStore suspension.
     */
    suspend fun onIncomingSocketInvite(
        session: SignalingSession,
        invite: SignalingMessage.Invite
    ) {
        val inviteArrivalMs = SystemClock.elapsedRealtime()
        val fastSettings = settingsRepository.fastCachedSettings()
        if (fastSettings.deviceUuid.isNotBlank() && invite.uuid == fastSettings.deviceUuid) {
            session.close()
            return
        }

        val remoteIp = session.remoteIp
        val peerTcpPort = NetworkPorts.TCP_SIGNALING_PORT
        AppLogger.popup("INVITE received from ${invite.name} uuid=${invite.uuid.take(8)} ip=$remoteIp callId=${invite.callId}")

        val fastDisplayName = peerRepository.findNameCached(invite.uuid) ?: invite.name
        val fastBlocked = peerRepository.isBlockedCached(invite.uuid)
        val fastMuted = peerRepository.isMutedCached(invite.uuid)

        if (fastBlocked || fastSettings.dndEnabled) {
            AppLogger.popup("Rejecting INVITE immediately (blocked=$fastBlocked dnd=${fastSettings.dndEnabled})")
            session.send(SignalingMessage.Reject(invite.callId, invite.protocolVersion))
            session.close()
            ensureScope().launch(Dispatchers.IO) {
                peerRepository.logCall(invite.uuid, fastDisplayName, remoteIp, peerTcpPort, CallDirection.MISSED)
            }
            return
        }

        stateMutex.withLock {
            val existingPrimary = primaryLeg
            if (existingPrimary != null) {
                val primaryIsConnected = existingPrimary.connectedAtMs > 0L
                val alreadyHasTwoOrConf = heldLeg != null || waitingLeg != null || isConfHost || activeConfId != null

                if (!primaryIsConnected || alreadyHasTwoOrConf) {
                    session.send(SignalingMessage.Busy(invite.callId, invite.protocolVersion))
                    session.close()
                    ensureScope().launch(Dispatchers.IO) {
                        peerRepository.logCall(invite.uuid, fastDisplayName, remoteIp, peerTcpPort, CallDirection.MISSED)
                    }
                    notificationHelper.showMissedCallNotification(
                        peerUuid = invite.uuid,
                        peerName = fastDisplayName,
                        peerIp = remoteIp,
                        peerPort = peerTcpPort,
                        isCallWaitingBusy = true
                    )
                    return@withLock
                }

                // Call Waiting (1 active 1:1 call + 1 incoming waiting)
                val localCodecs = OpusCapability.localSupportedCodecs()
                val chosenCodec = if (invite.protocolVersion >= 2 && invite.caps != null) {
                    SignalingCodec.chooseCodec(invite.caps.codecs, localCodecs)
                } else {
                    "pcm16"
                }

                val waitLeg = CallLeg(
                    callId = invite.callId,
                    peerUuid = invite.uuid,
                    peerName = fastDisplayName,
                    peerIp = remoteIp,
                    peerTcpPort = peerTcpPort,
                    peerAudioPort = invite.audioPort,
                    localAudioPort = 0,
                    direction = CallDirection.INCOMING,
                    protocolVersion = invite.protocolVersion,
                    negotiatedCodec = chosenCodec,
                    isRelayed = false,
                    session = session,
                    confId = invite.confId,
                    hostUuid = invite.hostUuid
                )
                waitingLeg = waitLeg

                val reply: SignalingMessage = if (invite.protocolVersion >= 2) {
                    SignalingMessage.Waiting(invite.callId, SignalingCodec.PROTOCOL_VERSION_V2)
                } else {
                    SignalingMessage.Ringing(invite.callId, SignalingCodec.PROTOCOL_VERSION_V1)
                }
                session.send(reply)
                if (!fastMuted) {
                    alertPlayer.playCallWaitingBeep()
                }
                startWaitingTimeout(waitLeg)
                waitLeg.readJob = ensureScope().launch(Dispatchers.IO) { listenLegLoop(waitLeg) }
                refreshActiveUiState()
            } else {
                // Fresh incoming call (Idle) — show 4-layer popup immediately!
                endedResetJob?.cancel()
                val localCodecs = OpusCapability.localSupportedCodecs()
                val chosenCodec = if (invite.protocolVersion >= 2 && invite.caps != null) {
                    SignalingCodec.chooseCodec(invite.caps.codecs, localCodecs)
                } else {
                    "pcm16"
                }

                val leg = CallLeg(
                    callId = invite.callId,
                    peerUuid = invite.uuid,
                    peerName = fastDisplayName,
                    peerIp = remoteIp,
                    peerTcpPort = peerTcpPort,
                    peerAudioPort = invite.audioPort,
                    localAudioPort = 0,
                    direction = CallDirection.INCOMING,
                    protocolVersion = invite.protocolVersion,
                    negotiatedCodec = chosenCodec,
                    isRelayed = false,
                    session = session,
                    confId = invite.confId,
                    hostUuid = invite.hostUuid
                )
                primaryLeg = leg

                _callState.value = CallState.Incoming(
                    callId = leg.callId,
                    peerUuid = leg.peerUuid,
                    peerName = leg.peerName,
                    peerIp = leg.peerIp,
                    peerTcpPort = leg.peerTcpPort,
                    peerAudioPort = leg.peerAudioPort,
                    confId = invite.confId,
                    hostUuid = invite.hostUuid
                )

                session.send(SignalingMessage.Ringing(leg.callId, leg.protocolVersion))

                triggerIncomingAlertChain(
                    callId = leg.callId,
                    peerUuid = leg.peerUuid,
                    peerName = leg.peerName,
                    peerIp = leg.peerIp,
                    settings = fastSettings,
                    suppressSound = fastMuted,
                    inviteArrivalMs = inviteArrivalMs
                )

                startPrimaryRingTimeout(leg)
                leg.readJob = ensureScope().launch(Dispatchers.IO) { listenLegLoop(leg) }
            }
        }

        // Asynchronous contact caching, custom nickname resolution, and cold DB safety checks
        ensureScope().launch(Dispatchers.IO) {
            val realSettings = settingsRepository.currentSettings()
            if (invite.uuid == realSettings.deviceUuid) {
                stateMutex.withLock {
                    if (primaryLeg?.callId == invite.callId) {
                        closeLegAndTransitionLocked(primaryLeg!!, CallEndReason.NORMAL, sendEnd = false)
                    }
                }
                return@launch
            }

            peerRepository.cacheDiscoveredPeer(
                DiscoveredPeer(
                    uuid = invite.uuid,
                    name = invite.name,
                    ip = remoteIp,
                    tcpPort = peerTcpPort,
                    lastSeenAtMs = System.currentTimeMillis(),
                    source = DiscoverySource.UDP,
                    protocolVersion = invite.protocolVersion,
                    isHotspotPeer = discoveryManager.isHotspotIp(remoteIp)
                )
            )
            val realBlocked = peerRepository.isBlocked(invite.uuid)
            val realName = peerRepository.findNameForUuid(invite.uuid) ?: invite.name

            stateMutex.withLock {
                val targetLeg = when {
                    primaryLeg?.callId == invite.callId -> primaryLeg
                    waitingLeg?.callId == invite.callId -> waitingLeg
                    else -> null
                } ?: return@withLock

                if (realBlocked || realSettings.dndEnabled) {
                    if (waitingLeg === targetLeg) {
                        waitingLeg = null
                        targetLeg.timeoutJob?.cancel()
                        targetLeg.readJob?.cancel()
                        targetLeg.session.send(SignalingMessage.Reject(targetLeg.callId, targetLeg.protocolVersion))
                        targetLeg.session.close()
                        refreshActiveUiState()
                    } else if (primaryLeg === targetLeg) {
                        closeLegAndTransitionLocked(targetLeg, CallEndReason.DND_SILENCED, sendEnd = true, explicitDecline = true)
                    }
                    peerRepository.logCall(invite.uuid, realName, remoteIp, peerTcpPort, CallDirection.MISSED)
                    return@withLock
                }

                if (realName != targetLeg.peerName) {
                    targetLeg.peerName = realName
                    val cur = _callState.value
                    if (cur is CallState.Incoming && cur.callId == targetLeg.callId) {
                        _callState.value = cur.copy(peerName = realName)
                    } else if (cur is CallState.Active && cur.callId == targetLeg.callId) {
                        refreshActiveUiState()
                    }
                }
            }
        }
    }

    private fun triggerIncomingAlertChain(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        settings: UserSettings,
        suppressSound: Boolean,
        inviteArrivalMs: Long
    ) {
        val svc = serviceController
        if (svc != null) {
            svc.startIncomingCallAlert(callId, peerUuid, peerName, peerIp, settings, suppressSound, inviteArrivalMs)
        } else {
            AppLogger.popup("ServiceController null -> escalating via CallService.startIncomingCallService")
            val started = CallService.startIncomingCallService(
                context = appContext,
                callId = callId,
                peerUuid = peerUuid,
                peerName = peerName,
                peerIp = peerIp,
                suppressSound = suppressSound,
                inviteArrivalMs = inviteArrivalMs
            )
            if (!started) {
                AppLogger.popup("Foreground service launch blocked -> direct Telecom + notification fallback", isError = true)
                LocalCallTelecomManager.addIncomingCall(appContext, callId, peerUuid, peerName, peerIp, inviteArrivalMs)
                if (!suppressSound) {
                    alertPlayer.startIncomingAlert(
                        ringtoneEnabled = settings.ringtoneEnabled,
                        customRingtoneUri = settings.ringtoneUri,
                        ringtoneVolume = settings.ringtoneVolume,
                        vibrationEnabled = settings.vibrationEnabled,
                        dndEnabled = settings.dndEnabled
                    )
                }
                notificationHelper.showIncomingCallNotification(callId, peerUuid, peerName, peerIp, inviteArrivalMs)
            }
        }
    }

    fun acceptIncomingCall(requireVisibleUiLaunch: Boolean = false) {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val curIncoming = _callState.value as? CallState.Incoming ?: return@withLock
                if (simulatedCallId != null && curIncoming.callId == simulatedCallId) {
                    finishSimulatedIncomingLocked("Simulated popup accepted by user")
                    return@withLock
                }
                val leg = primaryLeg ?: return@withLock

                leg.timeoutJob?.cancel()
                leg.timeoutJob = null
                stopIncomingAlertEverywhere()

                if (requireVisibleUiLaunch) {
                    serviceController?.launchCallUiToForeground(
                        leg.callId,
                        leg.peerUuid,
                        leg.peerName,
                        leg.peerIp
                    )
                }

                acquireCallLocks()
                LocalCallConnectionService.markActive(leg.callId)
                serviceController?.promoteToCallForeground(leg.peerName)

                val localAudioPort = runCatching { audioStreamer.preparePort() }.getOrElse {
                    closeLegAndTransitionLocked(leg, CallEndReason.FAILED, sendEnd = true)
                    return@withLock
                }
                leg.localAudioPort = localAudioPort

                val acceptCaps = if (leg.protocolVersion >= 2) {
                    CallCapabilities(codecs = listOf(leg.negotiatedCodec), fec = true, relay = true)
                } else null

                val sent = leg.session.send(
                    SignalingMessage.Accept(leg.callId, localAudioPort, acceptCaps, leg.protocolVersion)
                )
                if (!sent) {
                    closeLegAndTransitionLocked(leg, CallEndReason.CONNECTION_LOST, sendEnd = false)
                    return@withLock
                }

                if (!leg.confId.isNullOrBlank()) {
                    activeConfId = leg.confId
                    isConfHost = false
                }
                activateLegLocked(leg, initialMuted = false, initialSpeaker = false)
            }
        }
    }

    fun declineIncomingCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val curIncoming = _callState.value as? CallState.Incoming ?: return@withLock
                if (simulatedCallId != null && curIncoming.callId == simulatedCallId) {
                    finishSimulatedIncomingLocked("Simulated popup declined by user")
                    return@withLock
                }
                val leg = primaryLeg ?: return@withLock
                LocalCallConnectionService.markDisconnected(leg.callId, DisconnectCause.REJECTED)
                closeLegAndTransitionLocked(leg, CallEndReason.DECLINED, sendEnd = true, explicitDecline = true)
            }
        }
    }

    fun triggerTestIncomingPopup(delayMs: Long = 5_000L, modeLabel: String = "Locked screen test") {
        simulatedIncomingJob?.cancel()
        simulatedIncomingJob = ensureScope().launch(Dispatchers.IO) {
            val testId = "test-popup-${UUID.randomUUID().toString().take(8)}"
            AppLogger.popup("Scheduled $modeLabel in ${delayMs / 1000}s (callId=$testId)")
            AppLogger.recordPopupOutcome(
                callId = testId,
                step = PopupDisplayStep.NONE,
                activityDisplayed = false,
                note = "Armed ($modeLabel) — lock or switch apps now"
            )
            delay(delayMs)
            val arrivalMs = SystemClock.elapsedRealtime()
            val settings = settingsRepository.fastCachedSettings()
            stateMutex.withLock {
                if (_callState.value !is CallState.Idle && _callState.value !is CallState.Ended) {
                    AppLogger.popup("Skipped test call because a real call is active", isError = true)
                    return@withLock
                }
                endedResetJob?.cancel()
                simulatedCallId = testId
                _callState.value = CallState.Incoming(
                    callId = testId,
                    peerUuid = "test-peer-localcall",
                    peerName = modeLabel,
                    peerIp = "127.0.0.1",
                    peerTcpPort = NetworkPorts.TCP_SIGNALING_PORT,
                    peerAudioPort = 0
                )
                triggerIncomingAlertChain(
                    callId = testId,
                    peerUuid = "test-peer-localcall",
                    peerName = modeLabel,
                    peerIp = "127.0.0.1",
                    settings = settings,
                    suppressSound = false,
                    inviteArrivalMs = arrivalMs
                )
            }
            delay(25_000L)
            stateMutex.withLock {
                if (simulatedCallId == testId) {
                    finishSimulatedIncomingLocked("Simulated test timed out cleanly")
                }
            }
        }
    }

    private fun finishSimulatedIncomingLocked(note: String) {
        val prevId = simulatedCallId.orEmpty()
        simulatedCallId = null
        simulatedIncomingJob?.cancel()
        simulatedIncomingJob = null
        stopIncomingAlertEverywhere()
        if (prevId.isNotBlank()) {
            LocalCallConnectionService.markDisconnected(prevId, DisconnectCause.CANCELED)
        }
        _callState.value = CallState.Idle
        AppLogger.popup(note)
    }

    // MARK: - Hold, Recording, Audio Route & Multi-Party Star Conference

    fun setHoldFromTelecom(hold: Boolean) {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                applyLocalHoldLocked(hold)
            }
        }
    }

    fun toggleLocalHold() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                applyLocalHoldLocked(!isLocalHold)
            }
        }
    }

    private suspend fun applyLocalHoldLocked(hold: Boolean) {
        val activeLegs = activeConnectedLegsLocked()
        if (activeLegs.isEmpty()) return
        isLocalHold = hold
        audioStreamer.setOnHold(hold)
        updateProximityLockForState()
        activeLegs.forEach { leg ->
            val msg: SignalingMessage = if (hold) {
                SignalingMessage.Hold(leg.callId, leg.protocolVersion)
            } else {
                SignalingMessage.Resume(leg.callId, leg.protocolVersion)
            }
            leg.session.send(msg)
            LocalCallConnectionService.markOnHold(leg.callId, hold)
        }
        refreshActiveUiState()
    }

    fun selectAudioRoute(route: AudioRoute) {
        audioStreamer.selectAudioRoute(route)
    }

    fun toggleRecording(confirmed: Boolean = true) {
        if (!confirmed) return
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val active = primaryLeg ?: return@withLock
                if (_callState.value !is CallState.Active) return@withLock

                if (callAudioRecorder.isRecording()) {
                    callAudioRecorder.stop()
                    audioStreamer.attachRecorder(null)
                    activeConnectedLegsLocked().forEach { leg ->
                        if (leg.protocolVersion >= 2) {
                            leg.session.send(SignalingMessage.Rec(leg.callId, on = false, leg.protocolVersion))
                        }
                    }
                    refreshActiveUiState()
                } else {
                    val label = if (isConfHost || activeConfId != null) {
                        "Group_Call"
                    } else {
                        active.peerName
                    }
                    if (callAudioRecorder.start(label)) {
                        audioStreamer.attachRecorder(callAudioRecorder)
                        activeConnectedLegsLocked().forEach { leg ->
                            if (leg.protocolVersion >= 2) {
                                leg.session.send(SignalingMessage.Rec(leg.callId, on = true, leg.protocolVersion))
                            }
                        }
                        refreshActiveUiState()
                    }
                }
            }
        }
    }

    private fun stopRecordingLocked() {
        if (callAudioRecorder.isRecording()) {
            callAudioRecorder.stop()
        }
        audioStreamer.attachRecorder(null)
    }

    fun addParticipantToConference(
        peerUuid: String,
        peerName: String,
        fallbackIp: String = "",
        fallbackPort: Int = NetworkPorts.TCP_SIGNALING_PORT
    ) {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val curPrimary = primaryLeg ?: return@withLock
                if (curPrimary.connectedAtMs == 0L) return@withLock
                val myUuid = settingsRepository.fastCachedSettings().deviceUuid.ifBlank {
                    settingsRepository.ensureDeviceUuid()
                }
                if (peerUuid == myUuid) return@withLock

                val alreadyPresent = (if (isConfHost) confHostLegs else listOf(curPrimary))
                    .any { it.peerUuid == peerUuid } ||
                    pendingConfDialLegs.any { it.peerUuid == peerUuid }
                if (alreadyPresent) return@withLock

                val currentTotalCount = 1 + (if (isConfHost) confHostLegs.size else 1) + pendingConfDialLegs.size
                if (currentTotalCount >= 4) {
                    AppLogger.w(TAG, "Max 4 participants reached in conference")
                    return@withLock
                }

                // Promote 1:1 call to Star Conference Host seamlessly using SAME audioStreamer socket/port
                if (!isConfHost) {
                    val newConfId = UUID.randomUUID().toString()
                    activeConfId = newConfId
                    isConfHost = true
                    confHostLegs.clear()
                    confHostLegs.add(curPrimary)
                    syncConferenceHostMixerLocked()
                }
                val confId = activeConfId ?: UUID.randomUUID().toString().also { activeConfId = it }

                // Notify existing legs of pending addition (`ADD`)
                confHostLegs.forEach { leg ->
                    if (leg.protocolVersion >= 2) {
                        leg.session.send(SignalingMessage.Add(leg.callId, peerUuid, peerName, leg.protocolVersion))
                    }
                }
                broadcastConfListLocked()
                refreshActiveUiState()

                val myAudioPort = audioStreamer.localAudioPort.takeIf { it > 0 }
                    ?: runCatching { audioStreamer.preparePort() }.getOrDefault(0)
                if (myAudioPort <= 0) return@withLock

                launch {
                    dialNewConferenceMember(
                        confId = confId,
                        hostUuid = myUuid,
                        myAudioPort = myAudioPort,
                        peerUuid = peerUuid,
                        peerName = peerName,
                        fallbackIp = fallbackIp,
                        fallbackPort = fallbackPort
                    )
                }
            }
        }
    }

    private suspend fun dialNewConferenceMember(
        confId: String,
        hostUuid: String,
        myAudioPort: Int,
        peerUuid: String,
        peerName: String,
        fallbackIp: String,
        fallbackPort: Int
    ) {
        val livePeer = discoveryManager.peersFlow.value[peerUuid]
        val cached = peerRepository.resolveCachedEndpoint(peerUuid)
        val targetIp = livePeer?.ip ?: fallbackIp.ifBlank { cached?.first.orEmpty() }
        val targetPort = livePeer?.tcpPort ?: fallbackPort.takeIf { it > 0 }
            ?: cached?.second ?: NetworkPorts.TCP_SIGNALING_PORT

        var session = if (targetIp.isNotBlank()) {
            SignalingClient.connect(targetIp, targetPort, NetworkPorts.DIRECT_CONNECT_TIMEOUT_MS)
        } else null
        var relayedVia: String? = null
        var actualIp = targetIp
        var actualPort = targetPort

        if (session == null) {
            val bridge = discoveryManager.findRelayCandidate(peerUuid)
            if (bridge != null) {
                val bridgeSession = SignalingClient.connect(
                    bridge.ip,
                    bridge.tcpPort,
                    NetworkPorts.DIRECT_CONNECT_TIMEOUT_MS
                )
                if (bridgeSession != null) {
                    session = bridgeSession
                    relayedVia = bridge.uuid
                    actualIp = bridge.ip
                    actualPort = bridge.tcpPort
                }
            }
        }
        if (session == null) return

        val settings = settingsRepository.currentSettings()
        val callId = UUID.randomUUID().toString()
        val leg = CallLeg(
            callId = callId,
            peerUuid = peerUuid,
            peerName = peerName,
            peerIp = actualIp,
            peerTcpPort = actualPort,
            peerAudioPort = 0,
            localAudioPort = myAudioPort,
            direction = CallDirection.OUTGOING,
            protocolVersion = SignalingCodec.PROTOCOL_VERSION_V2,
            negotiatedCodec = "opus",
            isRelayed = relayedVia != null,
            session = session,
            confId = confId,
            hostUuid = hostUuid
        )

        stateMutex.withLock {
            if (!isConfHost || activeConfId != confId || primaryLeg == null) {
                session.close()
                return
            }
            pendingConfDialLegs.add(leg)
        }

        val caps = CallCapabilities(codecs = OpusCapability.localSupportedCodecs(), fec = true, relay = true)
        val sent = session.send(
            SignalingMessage.Invite(
                uuid = settings.deviceUuid,
                name = settings.displayName,
                audioPort = myAudioPort,
                callId = callId,
                caps = caps,
                via = relayedVia,
                targetUuid = if (relayedVia != null) peerUuid else null,
                confId = confId,
                hostUuid = hostUuid,
                protocolVersion = SignalingCodec.PROTOCOL_VERSION_V2
            )
        )
        if (!sent) {
            stateMutex.withLock {
                pendingConfDialLegs.remove(leg)
            }
            session.close()
            return
        }

        leg.timeoutJob = ensureScope().launch(Dispatchers.IO) {
            delay(NetworkPorts.CALL_ANSWER_TIMEOUT_MS)
            stateMutex.withLock {
                if (pendingConfDialLegs.remove(leg)) {
                    leg.readJob?.cancel()
                    leg.session.send(SignalingMessage.End(leg.callId, leg.protocolVersion))
                    leg.session.close()
                    refreshActiveUiState()
                }
            }
        }
        leg.readJob = ensureScope().launch(Dispatchers.IO) { listenLegLoop(leg) }
    }

    fun removeConferenceParticipant(memberUuid: String) {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                if (!isConfHost) return@withLock
                pendingConfDialLegs.firstOrNull { it.peerUuid == memberUuid }?.let { pend ->
                    pendingConfDialLegs.remove(pend)
                    pend.timeoutJob?.cancel()
                    pend.readJob?.cancel()
                    pend.session.send(SignalingMessage.End(pend.callId, pend.protocolVersion))
                    pend.session.close()
                }

                val target = confHostLegs.firstOrNull { it.peerUuid == memberUuid } ?: return@withLock
                if (confHostLegs.size <= 1) {
                    endAllCalls(CallEndReason.NORMAL)
                    return@withLock
                }
                confHostLegs.remove(target)
                target.timeoutJob?.cancel()
                target.pingJob?.cancel()
                target.readJob?.cancel()
                target.session.send(SignalingMessage.End(target.callId, target.protocolVersion))
                target.session.close()
                peerRepository.logCall(
                    target.peerUuid,
                    target.peerName,
                    target.peerIp,
                    target.peerTcpPort,
                    target.direction,
                    target.elapsedSeconds
                )
                primaryLeg = confHostLegs.firstOrNull()
                syncConferenceHostMixerLocked()
                broadcastConfListLocked()
                refreshActiveUiState()
            }
        }
    }

    fun holdAndStartSecondCall(
        peerUuid: String,
        peerName: String,
        fallbackIp: String = "",
        fallbackPort: Int = NetworkPorts.TCP_SIGNALING_PORT
    ) {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val curPrimary = primaryLeg ?: return@withLock
                if (heldLeg != null || isConfHost || curPrimary.peerUuid == peerUuid) return@withLock

                isLocalHold = false
                audioStreamer.stop()
                curPrimary.session.send(SignalingMessage.Hold(curPrimary.callId, curPrimary.protocolVersion))
                heldLeg = curPrimary
                primaryLeg = null
                startOutgoingCallInternalLocked(peerUuid, peerName, fallbackIp, fallbackPort)
            }
        }
    }

    fun mergeHeldIntoConference() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val active = primaryLeg ?: return@withLock
                val held = heldLeg ?: return@withLock
                if (isConfHost) return@withLock

                heldLeg = null
                isLocalHold = false
                held.session.send(SignalingMessage.Resume(held.callId, held.protocolVersion))

                val confId = UUID.randomUUID().toString()
                activeConfId = confId
                isConfHost = true
                confHostLegs.clear()
                confHostLegs.add(active)
                confHostLegs.add(held)

                syncConferenceHostMixerLocked()
                broadcastConfListLocked()
                ensureKeepaliveTimersLocked(held)
                refreshActiveUiState()
            }
        }
    }

    private suspend fun resumeHeldLegAfterSecondDialFailLocked() {
        val held = heldLeg ?: return
        heldLeg = null
        primaryLeg = held
        held.session.send(SignalingMessage.Resume(held.callId, held.protocolVersion))
        serviceController?.promoteToCallForeground(held.peerName)
        activateLegLocked(held, initialMuted = false, initialSpeaker = false)
    }

    private fun syncConferenceHostMixerLocked() {
        if (!isConfHost || confHostLegs.isEmpty()) {
            audioStreamer.setConferenceHostEndpoints(emptyList())
            return
        }
        val endpoints = confHostLegs.take(3).map { leg ->
            RemoteConferenceEndpoint(
                peerUuid = leg.peerUuid,
                remoteIp = leg.peerIp,
                remoteAudioPort = leg.peerAudioPort,
                isV2 = leg.protocolVersion >= 2,
                codecName = leg.negotiatedCodec
            )
        }
        audioStreamer.setConferenceHostEndpoints(endpoints)
    }

    private suspend fun broadcastConfListLocked() {
        val confId = activeConfId ?: return
        val settings = settingsRepository.fastCachedSettings()
        val hostMember = ConfMember(
            uuid = settings.deviceUuid.ifBlank { "host" },
            name = settings.displayName.ifBlank { "Me" }
        )
        val members = buildList {
            add(hostMember)
            confHostLegs.take(3).forEach { leg ->
                add(ConfMember(leg.peerUuid, leg.peerName))
            }
        }
        val msg = SignalingMessage.Conf(confId, members, SignalingCodec.PROTOCOL_VERSION_V2)
        confHostLegs.forEach { leg ->
            if (leg.protocolVersion >= 2) {
                leg.session.send(msg)
            }
        }
    }

    private fun activeConnectedLegsLocked(): List<CallLeg> {
        return if (isConfHost && confHostLegs.isNotEmpty()) {
            confHostLegs.toList()
        } else {
            listOfNotNull(primaryLeg)
        }
    }

    // MARK: - Call Waiting Hold / Swap / End

    fun holdAndAcceptWaitingCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val curPrimary = primaryLeg ?: return@withLock
                val wait = waitingLeg ?: return@withLock
                waitingLeg = null

                wait.timeoutJob?.cancel()
                wait.timeoutJob = null
                stopIncomingAlertEverywhere()

                val curMuted = (_callState.value as? CallState.Active)?.isMuted ?: false
                val curSpeaker = (_callState.value as? CallState.Active)?.isSpeaker ?: false

                audioStreamer.stop()
                curPrimary.session.send(SignalingMessage.Hold(curPrimary.callId, curPrimary.protocolVersion))
                heldLeg = curPrimary

                val localAudioPort = runCatching { audioStreamer.preparePort() }.getOrElse {
                    wait.session.send(SignalingMessage.End(wait.callId, wait.protocolVersion))
                    wait.session.close()
                    primaryLeg = heldLeg
                    heldLeg = null
                    primaryLeg?.let {
                        it.session.send(SignalingMessage.Resume(it.callId, it.protocolVersion))
                        activateLegLocked(it, initialMuted = curMuted, initialSpeaker = curSpeaker)
                    }
                    return@withLock
                }
                wait.localAudioPort = localAudioPort

                val acceptCaps = if (wait.protocolVersion >= 2) {
                    CallCapabilities(codecs = listOf(wait.negotiatedCodec), fec = true, relay = true)
                } else null
                val sent = wait.session.send(
                    SignalingMessage.Accept(wait.callId, localAudioPort, acceptCaps, wait.protocolVersion)
                )
                if (!sent) {
                    wait.session.close()
                    primaryLeg = heldLeg
                    heldLeg = null
                    primaryLeg?.let {
                        it.session.send(SignalingMessage.Resume(it.callId, it.protocolVersion))
                        activateLegLocked(it, initialMuted = curMuted, initialSpeaker = curSpeaker)
                    }
                    return@withLock
                }

                primaryLeg = wait
                serviceController?.promoteToCallForeground(wait.peerName)
                activateLegLocked(wait, initialMuted = false, initialSpeaker = curSpeaker)
            }
        }
    }

    fun endActiveAndAcceptWaitingCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val curPrimary = primaryLeg ?: return@withLock
                val wait = waitingLeg ?: return@withLock
                waitingLeg = null
                wait.timeoutJob?.cancel()
                wait.timeoutJob = null
                stopIncomingAlertEverywhere()
                stopRecordingLocked()

                val curSpeaker = (_callState.value as? CallState.Active)?.isSpeaker ?: false

                curPrimary.timeoutJob?.cancel()
                curPrimary.pingJob?.cancel()
                curPrimary.readJob?.cancel()
                curPrimary.session.send(SignalingMessage.End(curPrimary.callId, curPrimary.protocolVersion))
                curPrimary.session.close()
                LocalCallConnectionService.markDisconnected(curPrimary.callId, DisconnectCause.LOCAL)
                audioStreamer.stop()

                peerRepository.logCall(
                    curPrimary.peerUuid,
                    curPrimary.peerName,
                    curPrimary.peerIp,
                    curPrimary.peerTcpPort,
                    curPrimary.direction,
                    curPrimary.elapsedSeconds
                )
                primaryLeg = null

                val localAudioPort = runCatching { audioStreamer.preparePort() }.getOrElse {
                    wait.session.send(SignalingMessage.End(wait.callId, wait.protocolVersion))
                    wait.session.close()
                    if (heldLeg == null) {
                        timerJob?.cancel(); timerJob = null
                        releaseCallLocks()
                        serviceController?.demoteToIdleForeground()
                        showEndedBriefly(curPrimary.peerUuid, curPrimary.peerName, CallEndReason.NORMAL, curPrimary.elapsedSeconds)
                    }
                    return@withLock
                }
                wait.localAudioPort = localAudioPort

                val acceptCaps = if (wait.protocolVersion >= 2) {
                    CallCapabilities(codecs = listOf(wait.negotiatedCodec), fec = true, relay = true)
                } else null
                val sent = wait.session.send(
                    SignalingMessage.Accept(wait.callId, localAudioPort, acceptCaps, wait.protocolVersion)
                )
                if (!sent) {
                    wait.session.close()
                    if (heldLeg == null) {
                        timerJob?.cancel(); timerJob = null
                        releaseCallLocks()
                        serviceController?.demoteToIdleForeground()
                        showEndedBriefly(curPrimary.peerUuid, curPrimary.peerName, CallEndReason.CONNECTION_LOST, curPrimary.elapsedSeconds)
                    }
                    return@withLock
                }

                primaryLeg = wait
                serviceController?.promoteToCallForeground(wait.peerName)
                activateLegLocked(wait, initialMuted = false, initialSpeaker = curSpeaker)
            }
        }
    }

    fun declineWaitingCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val wait = waitingLeg ?: return@withLock
                waitingLeg = null
                wait.timeoutJob?.cancel()
                wait.readJob?.cancel()
                wait.session.send(SignalingMessage.Reject(wait.callId, wait.protocolVersion))
                wait.session.close()
                peerRepository.logCall(wait.peerUuid, wait.peerName, wait.peerIp, wait.peerTcpPort, CallDirection.MISSED)
                refreshActiveUiState()
            }
        }
    }

    fun swapHeldAndActiveCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val active = primaryLeg ?: return@withLock
                val held = heldLeg ?: return@withLock

                val muted = (_callState.value as? CallState.Active)?.isMuted ?: false
                val speaker = (_callState.value as? CallState.Active)?.isSpeaker ?: false

                audioStreamer.stop()
                active.session.send(SignalingMessage.Hold(active.callId, active.protocolVersion))
                held.session.send(SignalingMessage.Resume(held.callId, held.protocolVersion))

                primaryLeg = held
                heldLeg = active
                isLocalHold = false
                serviceController?.promoteToCallForeground(held.peerName)
                activateLegLocked(held, initialMuted = muted, initialSpeaker = speaker)
            }
        }
    }

    fun endHeldCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                val held = heldLeg ?: return@withLock
                heldLeg = null
                held.pingJob?.cancel()
                held.readJob?.cancel()
                held.session.send(SignalingMessage.End(held.callId, held.protocolVersion))
                held.session.close()
                LocalCallConnectionService.markDisconnected(held.callId, DisconnectCause.LOCAL)
                peerRepository.logCall(
                    held.peerUuid,
                    held.peerName,
                    held.peerIp,
                    held.peerTcpPort,
                    held.direction,
                    held.elapsedSeconds
                )
                refreshActiveUiState()
            }
        }
    }

    fun endCall() {
        ensureScope().launch(Dispatchers.IO) {
            stateMutex.withLock {
                if (isConfHost && confHostLegs.isNotEmpty()) {
                    endAllCallsLocked(CallEndReason.NORMAL)
                    return@withLock
                }
                val leg = primaryLeg
                if (leg != null) {
                    val sendLeave = activeConfId != null && !isConfHost && leg.protocolVersion >= 2
                    closeLegAndTransitionLocked(leg, CallEndReason.NORMAL, sendEnd = true, sendLeaveInsteadOfEnd = sendLeave)
                    return@withLock
                }
                val cur = _callState.value
                if (cur is CallState.Outgoing) {
                    alertPlayer.stopRingback()
                    stopRecordingLocked()
                    audioStreamer.stop()
                    releaseCallLocks()
                    serviceController?.demoteToIdleForeground()
                    peerRepository.logCall(cur.peerUuid, cur.peerName, cur.peerIp, cur.peerTcpPort, CallDirection.OUTGOING, 0L)
                    if (heldLeg != null) {
                        resumeHeldLegAfterSecondDialFailLocked()
                    } else {
                        showEndedBriefly(cur.peerUuid, cur.peerName, CallEndReason.NORMAL, 0L)
                    }
                }
            }
        }
    }

    fun toggleMute() {
        when (val cur = _callState.value) {
            is CallState.Outgoing -> _callState.value = cur.copy(isMuted = !cur.isMuted)
            is CallState.Active -> {
                val next = !cur.isMuted
                audioStreamer.setMuted(next)
                _callState.value = cur.copy(isMuted = next)
            }
            else -> Unit
        }
    }

    fun toggleSpeaker() {
        when (val cur = _callState.value) {
            is CallState.Outgoing -> {
                val next = !cur.isSpeaker
                alertPlayer.setRingbackSpeaker(next)
                _callState.value = cur.copy(isSpeaker = next)
            }
            is CallState.Active -> {
                val next = !cur.isSpeaker
                audioStreamer.setSpeaker(next)
            }
            else -> Unit
        }
    }

    fun toggleBluetooth() {
        val cur = _callState.value as? CallState.Active ?: return
        if (!cur.isBluetoothAvailable) return
        val next = !cur.isBluetooth
        audioStreamer.setBluetooth(next)
    }

    fun onWifiLost() {
        ensureScope().launch(Dispatchers.IO) {
            endAllCalls(CallEndReason.CONNECTION_LOST)
        }
    }

    fun shutdown() {
        stopIncomingAlertEverywhere()
        alertPlayer.stopRingback()
        stopRecordingLocked()
        timerJob?.cancel(); timerJob = null
        endedResetJob?.cancel(); endedResetJob = null
        (listOfNotNull(primaryLeg, heldLeg, waitingLeg) + confHostLegs + pendingConfDialLegs).distinct().forEach { leg ->
            leg.timeoutJob?.cancel()
            leg.pingJob?.cancel()
            leg.readJob?.cancel()
            leg.session.close()
            LocalCallConnectionService.markDisconnected(leg.callId, DisconnectCause.CANCELED)
        }
        primaryLeg = null; heldLeg = null; waitingLeg = null
        confHostLegs.clear(); pendingConfDialLegs.clear()
        activeConfId = null; isConfHost = false; remoteConfMembers = emptyList()
        audioStreamer.stop()
        releaseCallLocks()
        managerScope?.coroutineContext?.get(Job)?.cancel()
        managerScope = null
        _callState.value = CallState.Idle
    }

    private fun stopIncomingAlertEverywhere() {
        serviceController?.stopIncomingCallAlert()
        alertPlayer.stopIncomingRingAndVibration()
        notificationHelper.cancelIncomingCallNotification()
    }

    private suspend fun runOutgoingConnect(
        callId: String,
        peerUuid: String,
        peerName: String,
        targetIp: String,
        targetPort: Int,
        preferredVersion: Int,
        preferredLocalPort: Int = 0
    ) {
        val localAudioPort = runCatching { audioStreamer.preparePort(preferredPort = preferredLocalPort) }.getOrElse {
            stateMutex.withLock {
                if ((_callState.value as? CallState.Outgoing)?.callId == callId) {
                    alertPlayer.stopRingback()
                    audioStreamer.stop()
                    releaseCallLocks()
                    serviceController?.demoteToIdleForeground()
                    if (heldLeg != null) {
                        resumeHeldLegAfterSecondDialFailLocked()
                    } else {
                        showEndedBriefly(peerUuid, peerName, CallEndReason.FAILED, 0L)
                    }
                }
            }
            return
        }

        var session = if (targetIp.isNotBlank()) {
            SignalingClient.connect(targetIp, targetPort, NetworkPorts.DIRECT_CONNECT_TIMEOUT_MS)
        } else null

        var relayedViaBridge: String? = null
        var actualPeerIp = targetIp
        var actualPeerPort = targetPort

        if (session == null) {
            val bridge = discoveryManager.findRelayCandidate(peerUuid)
            if (bridge != null) {
                val bridgeSession = SignalingClient.connect(
                    bridge.ip,
                    bridge.tcpPort,
                    NetworkPorts.DIRECT_CONNECT_TIMEOUT_MS
                )
                if (bridgeSession != null) {
                    session = bridgeSession
                    relayedViaBridge = bridge.uuid
                    actualPeerIp = bridge.ip
                    actualPeerPort = bridge.tcpPort
                }
            }
        }

        if (session == null) {
            stateMutex.withLock {
                if ((_callState.value as? CallState.Outgoing)?.callId == callId) {
                    alertPlayer.stopRingback()
                    audioStreamer.stop()
                    releaseCallLocks()
                    serviceController?.demoteToIdleForeground()
                    peerRepository.logCall(peerUuid, peerName, targetIp, targetPort, CallDirection.OUTGOING, 0L)
                    if (heldLeg != null) {
                        resumeHeldLegAfterSecondDialFailLocked()
                    } else {
                        showEndedBriefly(peerUuid, peerName, CallEndReason.FAILED, 0L)
                    }
                }
            }
            return
        }

        val leg: CallLeg
        stateMutex.withLock {
            val cur = _callState.value
            if (cur !is CallState.Outgoing || cur.callId != callId) {
                session.close()
                return
            }
            leg = CallLeg(
                callId = callId,
                peerUuid = peerUuid,
                peerName = peerName,
                peerIp = actualPeerIp,
                peerTcpPort = actualPeerPort,
                peerAudioPort = 0,
                localAudioPort = localAudioPort,
                direction = CallDirection.OUTGOING,
                protocolVersion = preferredVersion,
                negotiatedCodec = "opus",
                isRelayed = relayedViaBridge != null,
                session = session
            )
            primaryLeg = leg
            if (relayedViaBridge != null) {
                _callState.value = cur.copy(peerIp = actualPeerIp, isRelayed = true)
            }
        }

        val settings = settingsRepository.currentSettings()
        val caps = if (preferredVersion >= 2) {
            CallCapabilities(codecs = OpusCapability.localSupportedCodecs(), fec = true, relay = true)
        } else null

        val sent = session.send(
            SignalingMessage.Invite(
                uuid = settings.deviceUuid,
                name = settings.displayName,
                audioPort = localAudioPort,
                callId = callId,
                caps = caps,
                via = relayedViaBridge,
                targetUuid = if (relayedViaBridge != null) peerUuid else null,
                protocolVersion = preferredVersion
            )
        )
        if (!sent) {
            stateMutex.withLock {
                if (primaryLeg === leg) {
                    closeLegAndTransitionLocked(leg, CallEndReason.FAILED, sendEnd = false)
                }
            }
            return
        }

        startPrimaryRingTimeout(leg)
        leg.readJob = ensureScope().launch(Dispatchers.IO) { listenLegLoop(leg) }
    }

    private fun startPrimaryRingTimeout(leg: CallLeg) {
        leg.timeoutJob?.cancel()
        leg.timeoutJob = ensureScope().launch(Dispatchers.IO) {
            delay(NetworkPorts.CALL_ANSWER_TIMEOUT_MS)
            stateMutex.withLock {
                if (primaryLeg === leg && leg.connectedAtMs == 0L) {
                    closeLegAndTransitionLocked(leg, CallEndReason.MISSED_TIMEOUT, sendEnd = true)
                    if (leg.direction == CallDirection.INCOMING) {
                        notificationHelper.showMissedCallNotification(
                            leg.peerUuid,
                            leg.peerName,
                            leg.peerIp,
                            leg.peerTcpPort
                        )
                    }
                }
            }
        }
    }

    private fun startWaitingTimeout(waitLeg: CallLeg) {
        waitLeg.timeoutJob?.cancel()
        waitLeg.timeoutJob = ensureScope().launch(Dispatchers.IO) {
            delay(NetworkPorts.CALL_ANSWER_TIMEOUT_MS)
            stateMutex.withLock {
                if (waitingLeg === waitLeg) {
                    waitingLeg = null
                    waitLeg.readJob?.cancel()
                    waitLeg.session.send(SignalingMessage.End(waitLeg.callId, waitLeg.protocolVersion))
                    waitLeg.session.close()
                    peerRepository.logCall(
                        waitLeg.peerUuid,
                        waitLeg.peerName,
                        waitLeg.peerIp,
                        waitLeg.peerTcpPort,
                        CallDirection.MISSED
                    )
                    notificationHelper.showMissedCallNotification(
                        waitLeg.peerUuid,
                        waitLeg.peerName,
                        waitLeg.peerIp,
                        waitLeg.peerTcpPort
                    )
                    refreshActiveUiState()
                }
            }
        }
    }

    private suspend fun listenLegLoop(leg: CallLeg) {
        while (true) {
            val msg = leg.session.readNext()
            if (msg == null) {
                stateMutex.withLock {
                    handleLegDisconnectLocked(leg)
                }
                return
            }

            leg.lastActivityMs = System.currentTimeMillis()

            when (msg) {
                is SignalingMessage.Ringing -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        if (primaryLeg === leg) {
                            val cur = _callState.value
                            if (cur is CallState.Outgoing && cur.callId == leg.callId) {
                                _callState.value = cur.copy(isRinging = true)
                            }
                        }
                    }
                }
                is SignalingMessage.Waiting -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        if (primaryLeg === leg) {
                            val cur = _callState.value
                            if (cur is CallState.Outgoing && cur.callId == leg.callId) {
                                _callState.value = cur.copy(isRinging = true, isWaitingOnPeer = true)
                            }
                        }
                    }
                }
                is SignalingMessage.Accept -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        if (leg in pendingConfDialLegs) {
                            leg.timeoutJob?.cancel()
                            leg.timeoutJob = null
                            pendingConfDialLegs.remove(leg)
                            val isV2 = leg.protocolVersion >= 2 && msg.protocolVersion >= 2
                            leg.protocolVersion = if (isV2) 2 else 1
                            leg.peerAudioPort = msg.audioPort
                            leg.negotiatedCodec = if (isV2 && msg.caps != null) {
                                SignalingCodec.chooseCodec(OpusCapability.localSupportedCodecs(), msg.caps.codecs)
                            } else "pcm16"
                            leg.connectedAtMs = System.currentTimeMillis()
                            leg.session.setReadTimeout(NetworkPorts.SIGNALING_READ_TIMEOUT_MS.toInt())
                            confHostLegs.add(leg)
                            syncConferenceHostMixerLocked()
                            broadcastConfListLocked()
                            if (callAudioRecorder.isRecording() && leg.protocolVersion >= 2) {
                                leg.session.send(SignalingMessage.Rec(leg.callId, on = true, leg.protocolVersion))
                            }
                            ensureTimerLoopLocked()
                            ensureKeepaliveTimersLocked(leg)
                            refreshActiveUiState()
                            return@withLock
                        }

                        if (primaryLeg === leg && leg.connectedAtMs == 0L) {
                            leg.timeoutJob?.cancel()
                            leg.timeoutJob = null
                            alertPlayer.stopRingback()

                            val isV2 = leg.protocolVersion >= 2 && msg.protocolVersion >= 2
                            leg.protocolVersion = if (isV2) 2 else 1
                            leg.peerAudioPort = msg.audioPort
                            leg.negotiatedCodec = if (isV2 && msg.caps != null) {
                                SignalingCodec.chooseCodec(OpusCapability.localSupportedCodecs(), msg.caps.codecs)
                            } else "pcm16"

                            val cur = _callState.value as? CallState.Outgoing
                            activateLegLocked(
                                leg = leg,
                                initialMuted = cur?.isMuted ?: false,
                                initialSpeaker = cur?.isSpeaker ?: false
                            )
                        }
                    }
                }
                is SignalingMessage.Reject -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        if (leg in pendingConfDialLegs) {
                            pendingConfDialLegs.remove(leg)
                            leg.timeoutJob?.cancel()
                            leg.session.close()
                            refreshActiveUiState()
                        } else if (primaryLeg === leg) {
                            closeLegAndTransitionLocked(leg, CallEndReason.DECLINED, sendEnd = false)
                        }
                    }
                    return
                }
                is SignalingMessage.Busy -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        if (leg in pendingConfDialLegs) {
                            pendingConfDialLegs.remove(leg)
                            leg.timeoutJob?.cancel()
                            leg.session.close()
                            refreshActiveUiState()
                        } else if (primaryLeg === leg) {
                            closeLegAndTransitionLocked(leg, CallEndReason.BUSY, sendEnd = false)
                        }
                    }
                    return
                }
                is SignalingMessage.Hold -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        leg.isRemoteOnHold = true
                        if (primaryLeg === leg && !isConfHost) {
                            audioStreamer.setOnHold(true)
                            refreshActiveUiState()
                        }
                    }
                }
                is SignalingMessage.Resume -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        leg.isRemoteOnHold = false
                        if (primaryLeg === leg && !isConfHost) {
                            audioStreamer.setOnHold(isLocalHold)
                            refreshActiveUiState()
                        }
                    }
                }
                is SignalingMessage.Rec -> {
                    if (msg.callId != leg.callId) continue
                    stateMutex.withLock {
                        leg.isPeerRecording = msg.on
                        if (msg.on && !leg.peerRecordingNoticed) {
                            leg.peerRecordingNoticed = true
                        }
                        if (isConfHost) {
                            confHostLegs.filter { it !== leg && it.protocolVersion >= 2 }.forEach { other ->
                                other.session.send(SignalingMessage.Rec(other.callId, on = msg.on, other.protocolVersion))
                            }
                        }
                        refreshActiveUiState()
                    }
                }
                is SignalingMessage.Add -> {
                    AppLogger.i(TAG, "Peer adding participant to conference: ${msg.name} (${msg.uuid})")
                }
                is SignalingMessage.Conf -> {
                    stateMutex.withLock {
                        if (!isConfHost && primaryLeg === leg) {
                            activeConfId = msg.confId
                            remoteConfMembers = msg.members
                            refreshActiveUiState()
                        }
                    }
                }
                is SignalingMessage.Leave, is SignalingMessage.End -> {
                    val remoteCallId = when (msg) {
                        is SignalingMessage.Leave -> msg.callId
                        is SignalingMessage.End -> msg.callId
                        else -> ""
                    }
                    if (remoteCallId != leg.callId) continue
                    stateMutex.withLock {
                        handleLegRemoteEndLocked(leg)
                    }
                    return
                }
                is SignalingMessage.Ping -> {
                    if (msg.callId == leg.callId) {
                        leg.session.send(SignalingMessage.Pong(leg.callId, leg.protocolVersion, msg.ts))
                    }
                }
                else -> Unit
            }
        }
    }

    private suspend fun handleLegDisconnectLocked(leg: CallLeg) {
        if (leg in pendingConfDialLegs) {
            pendingConfDialLegs.remove(leg)
            leg.timeoutJob?.cancel()
            leg.session.close()
            refreshActiveUiState()
            return
        }
        if (isConfHost && leg in confHostLegs) {
            removeLeavingConfLegLocked(leg, CallEndReason.CONNECTION_LOST)
            return
        }
        when {
            waitingLeg === leg -> {
                waitingLeg = null
                leg.timeoutJob?.cancel()
                leg.session.close()
                peerRepository.logCall(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort, CallDirection.MISSED)
                notificationHelper.showMissedCallNotification(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort)
                refreshActiveUiState()
            }
            heldLeg === leg -> {
                heldLeg = null
                leg.pingJob?.cancel()
                leg.session.close()
                peerRepository.logCall(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort, leg.direction, leg.elapsedSeconds)
                refreshActiveUiState()
            }
            primaryLeg === leg -> {
                val wasIncoming = _callState.value is CallState.Incoming
                closeLegAndTransitionLocked(leg, CallEndReason.CONNECTION_LOST, sendEnd = false)
                if (wasIncoming) {
                    notificationHelper.showMissedCallNotification(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort)
                }
            }
        }
    }

    private suspend fun handleLegRemoteEndLocked(leg: CallLeg) {
        if (leg in pendingConfDialLegs) {
            pendingConfDialLegs.remove(leg)
            leg.timeoutJob?.cancel()
            leg.session.close()
            refreshActiveUiState()
            return
        }
        if (isConfHost && leg in confHostLegs) {
            removeLeavingConfLegLocked(leg, CallEndReason.NORMAL)
            return
        }
        when {
            waitingLeg === leg -> {
                waitingLeg = null
                leg.timeoutJob?.cancel()
                leg.session.close()
                peerRepository.logCall(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort, CallDirection.MISSED)
                notificationHelper.showMissedCallNotification(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort)
                refreshActiveUiState()
            }
            heldLeg === leg -> {
                heldLeg = null
                leg.pingJob?.cancel()
                leg.session.close()
                peerRepository.logCall(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort, leg.direction, leg.elapsedSeconds)
                refreshActiveUiState()
            }
            primaryLeg === leg -> {
                val wasIncoming = _callState.value is CallState.Incoming
                closeLegAndTransitionLocked(leg, CallEndReason.NORMAL, sendEnd = false)
                if (wasIncoming) {
                    notificationHelper.showMissedCallNotification(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort)
                }
            }
        }
    }

    private suspend fun removeLeavingConfLegLocked(leg: CallLeg, reason: CallEndReason) {
        confHostLegs.remove(leg)
        leg.timeoutJob?.cancel()
        leg.pingJob?.cancel()
        leg.session.close()
        peerRepository.logCall(leg.peerUuid, leg.peerName, leg.peerIp, leg.peerTcpPort, leg.direction, leg.elapsedSeconds)

        if (confHostLegs.isEmpty() && pendingConfDialLegs.isEmpty()) {
            primaryLeg = leg
            endAllCallsLocked(reason)
            return
        }
        primaryLeg = confHostLegs.firstOrNull()
        syncConferenceHostMixerLocked()
        broadcastConfListLocked()
        refreshActiveUiState()
    }

    private fun activateLegLocked(leg: CallLeg, initialMuted: Boolean, initialSpeaker: Boolean) {
        if (leg.connectedAtMs == 0L) {
            leg.connectedAtMs = System.currentTimeMillis()
        }
        leg.lastActivityMs = System.currentTimeMillis()
        leg.session.setReadTimeout(NetworkPorts.SIGNALING_READ_TIMEOUT_MS.toInt())
        isLocalHold = false

        val currentBoundPort = audioStreamer.localAudioPort
        if (leg.localAudioPort <= 0 || currentBoundPort != leg.localAudioPort) {
            audioStreamer.stop()
            val boundPort = runCatching { audioStreamer.preparePort(preferredPort = leg.localAudioPort) }.getOrDefault(0)
            if (boundPort > 0) leg.localAudioPort = boundPort
        }

        audioStreamer.start(
            remoteIp = leg.peerIp,
            remoteAudioPort = leg.peerAudioPort,
            isV2 = leg.protocolVersion >= 2,
            codecName = leg.negotiatedCodec,
            initialMuted = initialMuted,
            initialSpeaker = initialSpeaker
        )
        audioStreamer.setOnHold(leg.isRemoteOnHold)
        currentRoute = audioStreamer.currentAudioRoute()
        updateProximityLockForState()

        val initialParticipants = buildParticipantsUiLocked(leg)
        _callState.value = CallState.Active(
            callId = leg.callId,
            peerUuid = leg.peerUuid,
            peerName = if (initialParticipants.size > 1) "Group Call (${initialParticipants.size})" else leg.peerName,
            peerIp = leg.peerIp,
            peerAudioPort = leg.peerAudioPort,
            connectedAtMs = leg.connectedAtMs,
            elapsedSeconds = leg.elapsedSeconds,
            isMuted = initialMuted,
            isSpeaker = initialSpeaker,
            isBluetoothAvailable = audioStreamer.isBluetoothDeviceAvailable(),
            isRemoteOnHold = leg.isRemoteOnHold,
            isLocalOnHold = isLocalHold,
            isRelayed = leg.isRelayed,
            activeCodec = leg.negotiatedCodec,
            waitingCall = waitingLeg?.let { WaitingCallNotice(it.callId, it.peerUuid, it.peerName, it.peerIp) },
            heldCall = heldLeg?.let { HeldCallNotice(it.callId, it.peerUuid, it.peerName) },
            isRecordingLocal = callAudioRecorder.isRecording(),
            recordingElapsedSeconds = callAudioRecorder.elapsedSeconds(),
            isPeerRecording = leg.isPeerRecording,
            peerRecordingNoticeName = if (leg.isPeerRecording) leg.peerName else null,
            confId = activeConfId,
            isConfHost = isConfHost,
            confParticipants = initialParticipants,
            audioRoute = currentRoute,
            availableBluetoothDevices = audioStreamer.getBluetoothDeviceNames()
        )

        ensureTimerLoopLocked()
        ensureKeepaliveTimersLocked(leg)
    }

    private fun buildParticipantsUiLocked(primary: CallLeg): List<ConfParticipantUi> {
        val barsMap = linkQualityTracker?.peerBarsFlow?.value ?: emptyMap()
        if (isConfHost && confHostLegs.isNotEmpty()) {
            val myUuid = settingsRepository.fastCachedSettings().deviceUuid
            val myName = settingsRepository.fastCachedSettings().displayName.ifBlank { "Me" }
            return buildList {
                add(ConfParticipantUi(uuid = myUuid, name = "$myName (You)", isHost = true, signalBars = 4))
                confHostLegs.forEach { leg ->
                    add(ConfParticipantUi(uuid = leg.peerUuid, name = leg.peerName, isHost = false, signalBars = barsMap[leg.peerUuid]))
                }
            }
        }
        if (activeConfId != null && remoteConfMembers.isNotEmpty()) {
            val hostUuid = primary.hostUuid ?: primary.peerUuid
            return remoteConfMembers.map { m ->
                ConfParticipantUi(
                    uuid = m.uuid,
                    name = m.name,
                    isHost = m.uuid == hostUuid,
                    signalBars = if (m.uuid == hostUuid) barsMap[primary.peerUuid] else barsMap[m.uuid]
                )
            }
        }
        return emptyList()
    }

    private fun ensureTimerLoopLocked() {
        if (timerJob?.isActive == true) return
        timerJob = ensureScope().launch(Dispatchers.IO) {
            while (isActive) {
                delay(1_000L)
                stateMutex.withLock {
                    primaryLeg?.takeIf { it.connectedAtMs > 0L }?.let { it.elapsedSeconds++ }
                    heldLeg?.takeIf { it.connectedAtMs > 0L }?.let { it.elapsedSeconds++ }
                    confHostLegs.forEach { if (it !== primaryLeg && it.connectedAtMs > 0L) it.elapsedSeconds++ }
                    val p = primaryLeg
                    val cur = _callState.value
                    if (p != null && cur is CallState.Active && cur.callId == p.callId) {
                        _callState.value = cur.copy(
                            elapsedSeconds = p.elapsedSeconds,
                            isRecordingLocal = callAudioRecorder.isRecording(),
                            recordingElapsedSeconds = callAudioRecorder.elapsedSeconds()
                        )
                    } else if (primaryLeg == null && heldLeg == null && confHostLegs.isEmpty()) {
                        return@launch
                    }
                }
            }
        }
    }

    private fun ensureKeepaliveTimersLocked(leg: CallLeg) {
        if (leg.pingJob?.isActive == true) return
        leg.pingJob = ensureScope().launch(Dispatchers.IO) {
            while (isActive) {
                delay(NetworkPorts.SIGNALING_PING_INTERVAL_MS)
                val stillTracked = stateMutex.withLock {
                    primaryLeg === leg || heldLeg === leg || (leg in confHostLegs)
                }
                if (!stillTracked) break
                if (System.currentTimeMillis() - leg.lastActivityMs > NetworkPorts.SIGNALING_READ_TIMEOUT_MS) {
                    stateMutex.withLock { handleLegDisconnectLocked(leg) }
                    break
                }
                val tsNow = System.currentTimeMillis()
                if (!leg.session.send(SignalingMessage.Ping(leg.callId, leg.protocolVersion, tsNow))) {
                    stateMutex.withLock { handleLegDisconnectLocked(leg) }
                    break
                }
            }
        }
    }

    private suspend fun closeLegAndTransitionLocked(
        leg: CallLeg,
        reason: CallEndReason,
        sendEnd: Boolean,
        explicitDecline: Boolean = false,
        sendLeaveInsteadOfEnd: Boolean = false
    ) {
        leg.timeoutJob?.cancel()
        leg.pingJob?.cancel()
        stopIncomingAlertEverywhere()
        alertPlayer.stopRingback()
        stopRecordingLocked()
        LocalCallConnectionService.markDisconnected(
            leg.callId,
            if (explicitDecline) DisconnectCause.REJECTED else DisconnectCause.LOCAL
        )

        if (sendEnd) {
            val sig: SignalingMessage = when {
                explicitDecline -> SignalingMessage.Reject(leg.callId, leg.protocolVersion)
                sendLeaveInsteadOfEnd -> SignalingMessage.Leave(leg.callId, leg.protocolVersion)
                else -> SignalingMessage.End(leg.callId, leg.protocolVersion)
            }
            leg.session.send(sig)
        }
        leg.session.close()
        audioStreamer.stop()
        linkQualityTracker?.clearActiveCall(leg.peerUuid)
        activeConfId = null
        isConfHost = false
        confHostLegs.clear()
        remoteConfMembers = emptyList()
        isLocalHold = false

        val logDir = if (leg.direction == CallDirection.INCOMING && leg.connectedAtMs == 0L) {
            CallDirection.MISSED
        } else leg.direction

        peerRepository.logCall(
            leg.peerUuid,
            leg.peerName,
            leg.peerIp,
            leg.peerTcpPort,
            logDir,
            leg.elapsedSeconds
        )

        primaryLeg = null

        val nextHeld = heldLeg
        if (nextHeld != null) {
            heldLeg = null
            primaryLeg = nextHeld
            nextHeld.session.send(SignalingMessage.Resume(nextHeld.callId, nextHeld.protocolVersion))
            serviceController?.promoteToCallForeground(nextHeld.peerName)
            activateLegLocked(nextHeld, initialMuted = false, initialSpeaker = false)
            return
        }

        waitingLeg?.let { w ->
            waitingLeg = null
            w.timeoutJob?.cancel()
            w.readJob?.cancel()
            w.session.send(SignalingMessage.Busy(w.callId, w.protocolVersion))
            w.session.close()
        }

        timerJob?.cancel(); timerJob = null
        releaseCallLocks()
        serviceController?.demoteToIdleForeground()

        if (explicitDecline && leg.direction == CallDirection.INCOMING) {
            _callState.value = CallState.Idle
        } else {
            showEndedBriefly(leg.peerUuid, leg.peerName, reason, leg.elapsedSeconds)
        }
    }

    private suspend fun endAllCalls(reason: CallEndReason) {
        stateMutex.withLock {
            endAllCallsLocked(reason)
        }
    }

    private suspend fun endAllCallsLocked(reason: CallEndReason) {
        stopRecordingLocked()
        val all = (listOfNotNull(waitingLeg, heldLeg, primaryLeg) + confHostLegs + pendingConfDialLegs).distinct()
        all.forEach { leg ->
            leg.timeoutJob?.cancel()
            leg.pingJob?.cancel()
            leg.readJob?.cancel()
            if (activeConfId != null && !isConfHost && leg === primaryLeg && leg.protocolVersion >= 2) {
                leg.session.send(SignalingMessage.Leave(leg.callId, leg.protocolVersion))
            } else {
                leg.session.send(SignalingMessage.End(leg.callId, leg.protocolVersion))
            }
            leg.session.close()
            LocalCallConnectionService.markDisconnected(leg.callId, DisconnectCause.LOCAL)
            peerRepository.logCall(
                leg.peerUuid,
                leg.peerName,
                leg.peerIp,
                leg.peerTcpPort,
                if (leg.connectedAtMs == 0L && leg.direction == CallDirection.INCOMING) CallDirection.MISSED else leg.direction,
                leg.elapsedSeconds
            )
        }
        val lastPrimary = primaryLeg ?: confHostLegs.firstOrNull()
        primaryLeg = null; heldLeg = null; waitingLeg = null
        confHostLegs.clear(); pendingConfDialLegs.clear()
        activeConfId = null; isConfHost = false; remoteConfMembers = emptyList()
        isLocalHold = false
        stopIncomingAlertEverywhere()
        alertPlayer.stopRingback()
        timerJob?.cancel(); timerJob = null
        audioStreamer.stop()
        lastPrimary?.peerUuid?.let { linkQualityTracker?.clearActiveCall(it) }
        releaseCallLocks()
        serviceController?.demoteToIdleForeground()
        if (lastPrimary != null) {
            showEndedBriefly(lastPrimary.peerUuid, lastPrimary.peerName, reason, lastPrimary.elapsedSeconds)
        } else {
            _callState.value = CallState.Idle
        }
    }

    private fun refreshActiveUiState() {
        val cur = _callState.value
        val p = primaryLeg
        if (cur is CallState.Active && p != null && cur.callId == p.callId) {
            val participants = buildParticipantsUiLocked(p)
            val allLegs = activeConnectedLegsLocked()
            val recordingLeg = allLegs.firstOrNull { it.isPeerRecording }
            _callState.value = cur.copy(
                peerName = if (participants.size > 1) "Group Call (${participants.size})" else p.peerName,
                isRemoteOnHold = p.isRemoteOnHold,
                isLocalOnHold = isLocalHold,
                waitingCall = waitingLeg?.let {
                    WaitingCallNotice(it.callId, it.peerUuid, it.peerName, it.peerIp)
                },
                heldCall = heldLeg?.let {
                    HeldCallNotice(it.callId, it.peerUuid, it.peerName)
                },
                isRecordingLocal = callAudioRecorder.isRecording(),
                recordingElapsedSeconds = callAudioRecorder.elapsedSeconds(),
                isPeerRecording = recordingLeg != null,
                peerRecordingNoticeName = recordingLeg?.peerName,
                confId = activeConfId,
                isConfHost = isConfHost,
                confParticipants = participants,
                audioRoute = currentRoute,
                availableBluetoothDevices = if (cur.isBluetoothAvailable) audioStreamer.getBluetoothDeviceNames() else emptyList()
            )
        }
    }

    private fun updateProximityLockForState() {
        val isActive = _callState.value is CallState.Active
        val shouldProx = isActive && currentRoute == AudioRoute.EARPIECE && !isLocalHold
        serviceController?.setProximityScreenOffEnabled(shouldProx)
    }

    private fun showEndedBriefly(
        peerUuid: String,
        peerName: String,
        reason: CallEndReason,
        durationSeconds: Long
    ) {
        _callState.value = CallState.Ended(peerUuid, peerName, reason, durationSeconds)
        endedResetJob?.cancel()
        endedResetJob = ensureScope().launch {
            delay(1_500L)
            if (_callState.value is CallState.Ended) {
                _callState.value = CallState.Idle
            }
        }
    }

    private fun acquireCallLocks() {
        runCatching { if (!callWakeLock.isHeld) callWakeLock.acquire(2 * 60 * 60 * 1000L) }
        callWifiLock.acquire()
    }

    private fun releaseCallLocks() {
        serviceController?.setProximityScreenOffEnabled(false)
        runCatching { if (callWakeLock.isHeld) callWakeLock.release() }
        callWifiLock.release()
    }

    companion object {
        private const val TAG = "LocalCallMgr"
    }
}
