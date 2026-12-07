import AVFoundation
import Foundation

@MainActor
public final class CallManager: ObservableObject {
    @Published public private(set) var callState: CallState = .idle
    @Published public private(set) var debugStats: AudioDebugStats = AudioDebugStats()
    @Published public private(set) var firewallBlockedHint: String?
    @Published public private(set) var audioErrorMessage: String?

    public var onShowIncomingCallPanel: (() -> Void)?
    public var onDismissIncomingCallPanel: (() -> Void)?
    public var onShowCallWindow: (() -> Void)?
    public var onMicPermissionDenied: (() -> Void)?
    public var onWaitingCallPresented: ((WaitingCallNotice) -> Void)?
    public var findRelayPeer: ((String) -> DiscoveredPeer?)?

    private let settingsStore: SettingsStore
    private let localStore: LocalStore
    private let discoveryManager: DiscoveryManager
    private let audioEngine: AudioEngineController
    private let powerManager: PowerManager
    private let ringtonePlayer: RingtonePlayer
    private let notificationService: NotificationService
    public var linkQualityTracker: LinkQualityTracker?

    private final class CallLeg: @unchecked Sendable {
        let callId: String
        let peerUuid: String
        var peerName: String
        var peerIp: String
        let peerPort: UInt16
        var peerKnownIps: [String]
        var peerAudioPort: UInt16
        var localAudioPort: UInt16
        var session: SignalingSession
        let direction: CallDirection
        var protocolVersion: Int
        var codecName: String
        var peerCaps: CallCapabilities?
        var confId: String?
        var hostUuid: String?
        var isRelayed: Bool
        var isRemoteOnHold: Bool = false
        var isPeerRecording: Bool = false
        var connectedAt: Date = Date()
        var lastMessageAt: Date = Date()
        var logged: Bool = false
        var pingTimer: Timer?
        var watchdogTimer: Timer?
        var ringingTimeoutWork: DispatchWorkItem?

        init(
            callId: String,
            peerUuid: String,
            peerName: String,
            peerIp: String,
            peerPort: UInt16,
            peerKnownIps: [String] = [],
            peerAudioPort: UInt16,
            localAudioPort: UInt16,
            session: SignalingSession,
            direction: CallDirection,
            protocolVersion: Int,
            codecName: String,
            peerCaps: CallCapabilities? = nil,
            confId: String? = nil,
            hostUuid: String? = nil,
            isRelayed: Bool = false
        ) {
            self.callId = callId
            self.peerUuid = peerUuid
            self.peerName = peerName
            self.peerIp = peerIp
            self.peerPort = peerPort
            self.peerKnownIps = peerKnownIps
            self.peerAudioPort = peerAudioPort
            self.localAudioPort = localAudioPort
            self.session = session
            self.direction = direction
            self.protocolVersion = protocolVersion
            self.codecName = codecName
            self.peerCaps = peerCaps
            self.confId = confId
            self.hostUuid = hostUuid
            self.isRelayed = isRelayed
        }
    }

    private var activeLeg: CallLeg?
    private var heldLeg: CallLeg?
    private var waitingLeg: CallLeg?
    private var incomingLeg: CallLeg?
    private var outgoingLeg: CallLeg?

    private var activeConfId: String?
    private var isConfHost: Bool = false
    private var confHostLegs: [CallLeg] = []
    private var pendingConfDialLegs: [CallLeg] = []
    private var remoteConfMembers: [ConfMember] = []
    private var confDialTokens: [String: UUID] = [:]

    private let callRecorder = CallRecorder()

    private var outgoingDialToken: UUID?
    private var isMuted: Bool = false
    private var isLocalHold: Bool = false
    private var lastQuality: CallQuality = .good
    private var lastLossPercent: Float = 0
    private var lastJitterMs: Float = 0
    private var lastBitrateKbps: Int = 24
    private var lastFrameMs: Int = 20
    private var attemptedFirewallRelay: Bool = false

    private var durationTimer: Timer?
    private var endedResetWork: DispatchWorkItem?

    public init(
        settingsStore: SettingsStore,
        localStore: LocalStore,
        discoveryManager: DiscoveryManager,
        audioEngine: AudioEngineController,
        powerManager: PowerManager,
        ringtonePlayer: RingtonePlayer,
        notifications: NotificationService
    ) {
        self.settingsStore = settingsStore
        self.localStore = localStore
        self.discoveryManager = discoveryManager
        self.audioEngine = audioEngine
        self.powerManager = powerManager
        self.ringtonePlayer = ringtonePlayer
        self.notificationService = notifications

        self.audioEngine.onRuntimeMetrics = { [weak self] metrics in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.lastQuality = metrics.quality
                self.lastLossPercent = metrics.packetLossPercent
                self.lastJitterMs = metrics.jitterMs
                self.lastBitrateKbps = metrics.bitrateKbps
                self.lastFrameMs = metrics.frameMs
                if let active = self.activeLeg {
                    self.linkQualityTracker?.updateFromActiveCall(
                        peerUuid: active.peerUuid,
                        lossPercent: metrics.packetLossPercent,
                        jitterMs: metrics.jitterMs
                    )
                }
                self.refreshConnectedState()
            }
        }
        self.audioEngine.onDebugStats = { [weak self] stats in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.debugStats = stats
                self.evaluateFirewallAndRxHealth(stats: stats)
            }
        }
        self.audioEngine.onAudioError = { [weak self] err in
            Task { @MainActor [weak self] in
                self?.audioErrorMessage = err
            }
        }
    }

    public func clearAudioError() {
        audioErrorMessage = nil
    }

    // MARK: - Outgoing Call (Direct 3s -> Relay Fallback)

    public func startOutgoingCall(peerUuid: String, peerName: String, fallbackIp: String, fallbackPort: UInt16) {
        let resolvedPeer = discoveryManager.onlinePeers[peerUuid]
        let ip = resolvedPeer?.ip ?? fallbackIp
        let port = resolvedPeer?.port ?? (fallbackPort > 0 ? fallbackPort : AppConstants.tcpSignalingPort)
        let name = resolvedPeer?.name ?? peerName
        startOutgoingCall(uuid: peerUuid, name: name, ip: ip, port: port)
    }

    public func startOutgoingCall(uuid: String, name: String, ip: String, port: UInt16) {
        if case .ended = callState {
            endedResetWork?.cancel()
            endedResetWork = nil
            callState = .idle
        }
        guard !callState.isInCall else { return }

        let status = AudioEngineController.microphoneAuthorizationStatus()
        if status == .denied || status == .restricted {
            onMicPermissionDenied?()
            return
        }

        AudioEngineController.requestMicrophonePermission { [weak self] granted in
            Task { @MainActor [weak self] in
                guard let self else { return }
                guard granted else {
                    self.onMicPermissionDenied?()
                    return
                }
                self.beginOutgoingSignaling(uuid: uuid, name: name, ip: ip, port: port)
            }
        }
    }

    private func beginOutgoingSignaling(uuid: String, name: String, ip: String, port: UInt16) {
        let preferredPort = heldLeg?.localAudioPort ?? 0
        guard let myAudioPort = audioEngine.prepareRandomPort(preferredPort: preferredPort) else {
            if heldLeg != nil {
                resumeHeldAfterSecondDialFailure()
            } else {
                emitEnded(peerUuid: uuid, peerName: name, reason: .failed, duration: 0)
            }
            return
        }

        let callId = UUID().uuidString.lowercased()
        let dialToken = UUID()
        outgoingDialToken = dialToken
        isMuted = false
        audioErrorMessage = nil
        firewallBlockedHint = nil
        attemptedFirewallRelay = false
        endedResetWork?.cancel()
        endedResetWork = nil

        powerManager.beginCallAssertion()
        callState = .outgoing(
            callId: callId,
            peerUuid: uuid,
            peerName: name,
            peerIp: ip,
            peerPort: port,
            isRinging: false,
            isWaitingOnPeer: false,
            isRelayed: false,
            isMuted: false
        )
        onShowCallWindow?()
        ringtonePlayer.startRingbackLooping()

        SignalingClient.connect(
            ip: ip,
            port: port,
            timeoutSeconds: AppConstants.directConnectTimeoutSeconds
        ) { [weak self] directSession in
            Task { @MainActor [weak self] in
                guard let self, self.outgoingDialToken == dialToken else {
                    directSession?.close()
                    return
                }
                if let directSession {
                    self.sendInviteOnSession(
                        directSession,
                        callId: callId,
                        peerUuid: uuid,
                        peerName: name,
                        peerIp: ip,
                        peerPort: port,
                        myAudioPort: myAudioPort,
                        viaBridgeUuid: nil
                    )
                    return
                }

                // Direct TCP failed within 3s -> attempt relay through a bridge that sees both peers
                guard let bridge = self.findRelayPeer?(uuid) ?? self.discoveryManager.findRelayCandidate(excluding: uuid) else {
                    self.ringtonePlayer.stopRingback()
                    self.localStore.logCall(peerUuid: uuid, peerName: name, peerIp: ip, peerPort: port, direction: .outgoing, durationSeconds: 0)
                    self.audioEngine.stop()
                    if self.heldLeg != nil {
                        self.resumeHeldAfterSecondDialFailure()
                    } else {
                        self.emitEnded(peerUuid: uuid, peerName: name, reason: .failed, duration: 0)
                    }
                    return
                }

                self.callState = .outgoing(
                    callId: callId,
                    peerUuid: uuid,
                    peerName: name,
                    peerIp: bridge.ip,
                    peerPort: bridge.port,
                    isRinging: false,
                    isWaitingOnPeer: false,
                    isRelayed: true,
                    isMuted: self.isMuted
                )

                SignalingClient.connect(
                    ip: bridge.ip,
                    port: bridge.port,
                    timeoutSeconds: AppConstants.directConnectTimeoutSeconds
                ) { [weak self] relaySession in
                    Task { @MainActor [weak self] in
                        guard let self, self.outgoingDialToken == dialToken else {
                            relaySession?.close()
                            return
                        }
                        guard let relaySession else {
                            self.ringtonePlayer.stopRingback()
                            self.localStore.logCall(peerUuid: uuid, peerName: name, peerIp: ip, peerPort: port, direction: .outgoing, durationSeconds: 0)
                            self.audioEngine.stop()
                            if self.heldLeg != nil {
                                self.resumeHeldAfterSecondDialFailure()
                            } else {
                                self.emitEnded(peerUuid: uuid, peerName: name, reason: .failed, duration: 0)
                            }
                            return
                        }
                        self.sendInviteOnSession(
                            relaySession,
                            callId: callId,
                            peerUuid: uuid,
                            peerName: name,
                            peerIp: bridge.ip,
                            peerPort: bridge.port,
                            myAudioPort: myAudioPort,
                            viaBridgeUuid: bridge.uuid
                        )
                    }
                }
            }
        }
    }

    private func sendInviteOnSession(
        _ session: SignalingSession,
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: UInt16,
        myAudioPort: UInt16,
        viaBridgeUuid: String?
    ) {
        let resolvedAudioIp = session.remoteIp.isEmpty ? peerIp : session.remoteIp
        let isRelayed = viaBridgeUuid != nil
        let knownIps = knownIpsForPeer(uuid: peerUuid, primaryIp: resolvedAudioIp)
        let leg = CallLeg(
            callId: callId,
            peerUuid: peerUuid,
            peerName: peerName,
            peerIp: resolvedAudioIp,
            peerPort: peerPort,
            peerKnownIps: knownIps,
            peerAudioPort: 0,
            localAudioPort: myAudioPort,
            session: session,
            direction: .outgoing,
            protocolVersion: AppConstants.protocolVersion,
            codecName: "pcm16",
            isRelayed: isRelayed
        )
        outgoingLeg = leg
        installSessionHandlers(for: leg)

        let timeoutWork = DispatchWorkItem { [weak self, weak leg] in
            Task { @MainActor [weak self] in
                guard let self, let leg, self.outgoingLeg === leg else { return }
                self.ringtonePlayer.stopRingback()
                self.sendEndSafe(leg)
                self.cleanupLeg(leg, reason: .missedTimeout, logAsMissedIfUnanswered: false)
                self.outgoingLeg = nil
                self.emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: .missedTimeout, duration: 0)
            }
        }
        leg.ringingTimeoutWork = timeoutWork
        DispatchQueue.main.asyncAfter(deadline: .now() + AppConstants.answerTimeoutSeconds, execute: timeoutWork)

        let localCaps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
        session.send(
            .invite(
                uuid: settingsStore.deviceUUID,
                name: settingsStore.displayName,
                audioPort: myAudioPort,
                callId: callId,
                caps: localCaps,
                via: viaBridgeUuid,
                targetUuid: viaBridgeUuid != nil ? peerUuid : nil,
                version: AppConstants.protocolVersion
            )
        )
    }

    // MARK: - Incoming Call & Call Waiting

    public func handleIncomingInvite(session: SignalingSession, invite: SignalingMessage) {
        let arrivalNs = DispatchTime.now().uptimeNanoseconds
        guard case let .invite(peerUuid, peerName, peerAudioPort, callId, peerCaps, _, _, confId, hostUuid, version) = invite else {
            session.close()
            return
        }
        let remoteIp = session.remoteIp
        let replyVer = version <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
        let remotePort = session.remotePort > 0 ? session.remotePort : AppConstants.tcpSignalingPort
        let knownIps = knownIpsForPeer(uuid: peerUuid, primaryIp: remoteIp)
        let displayName = localStore.effectiveName(uuid: peerUuid, networkName: peerName)
        AppLogger.shared.popup("INVITE received callId=\(callId) from=\(displayName) uuid=\(peerUuid.prefix(8)) ip=\(remoteIp):\(peerAudioPort)")

        if localStore.isBlocked(uuid: peerUuid) {
            AppLogger.shared.popup("Blocked contact \(displayName): auto-rejecting and logging missed call")
            localStore.logCall(
                peerUuid: peerUuid,
                peerName: displayName,
                peerIp: remoteIp,
                peerPort: remotePort,
                direction: .missed,
                durationSeconds: 0
            )
            session.send(.reject(callId: callId, version: replyVer)) { _ in
                DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                    session.close()
                }
            }
            return
        }

        let isMutedContact = localStore.isMuted(uuid: peerUuid)

        if settingsStore.dndEnabled {
            AppLogger.shared.popup("Rejecting INVITE callId=\(callId): DND is enabled")
            localStore.logCall(
                peerUuid: peerUuid,
                peerName: displayName,
                peerIp: remoteIp,
                peerPort: remotePort,
                direction: .missed,
                durationSeconds: 0
            )
            session.send(.reject(callId: callId, version: replyVer)) { _ in
                DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                    session.close()
                }
            }
            return
        }

        // Busy if already handling 2 calls or active conference or another call in progress
        if heldLeg != nil || waitingLeg != nil || incomingLeg != nil || outgoingLeg != nil || isConfHost || activeConfId != nil {
            AppLogger.shared.i("LocalCallRing", "Replying BUSY to INVITE callId=\(callId)")
            session.send(.busy(callId: callId, version: replyVer)) { _ in
                DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                    session.close()
                }
            }
            localStore.logCall(
                peerUuid: peerUuid,
                peerName: displayName,
                peerIp: remoteIp,
                peerPort: remotePort,
                direction: .missed,
                durationSeconds: 0
            )
            notificationService.postMissedCallNotification(
                peerUuid: peerUuid,
                peerName: displayName,
                peerIp: remoteIp,
                peerPort: remotePort,
                whileBusy: true
            )
            return
        }

        let localCaps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
        let negotiatedCodec = replyVer == AppConstants.protocolVersionV1
            ? "pcm16"
            : SignalingCodec.chooseCodec(callerCodecs: peerCaps?.codecs ?? ["pcm16"], calleeCodecs: localCaps.codecs)

        // Call Waiting when in exactly 1 active call
        if activeLeg != nil {
            let waiting = CallLeg(
                callId: callId,
                peerUuid: peerUuid,
                peerName: displayName,
                peerIp: remoteIp,
                peerPort: remotePort,
                peerKnownIps: knownIps,
                peerAudioPort: peerAudioPort,
                localAudioPort: 0,
                session: session,
                direction: .incoming,
                protocolVersion: replyVer,
                codecName: negotiatedCodec,
                peerCaps: peerCaps
            )
            waitingLeg = waiting
            installSessionHandlers(for: waiting)

            let timeoutWork = DispatchWorkItem { [weak self, weak waiting] in
                Task { @MainActor [weak self] in
                    guard let self, let waiting, self.waitingLeg === waiting else { return }
                    self.sendEndSafe(waiting)
                    self.cleanupLeg(waiting, reason: .missedTimeout, logAsMissedIfUnanswered: true)
                    self.waitingLeg = nil
                    self.notificationService.clearIncomingCallNotification(callId: waiting.callId)
                    self.refreshConnectedState()
                }
            }
            waiting.ringingTimeoutWork = timeoutWork
            DispatchQueue.main.asyncAfter(deadline: .now() + AppConstants.answerTimeoutSeconds, execute: timeoutWork)

            session.send(.waiting(callId: callId, version: replyVer))
            if !isMutedContact {
                ringtonePlayer.playCallWaitingBeep()
            }
            let notice = WaitingCallNotice(callId: callId, peerUuid: peerUuid, peerName: displayName, peerIp: remoteIp)
            onWaitingCallPresented?(notice)
            refreshConnectedState()
            return
        }

        // Normal incoming call (no active call)
        if case .ended = callState {
            endedResetWork?.cancel()
            endedResetWork = nil
        }

        let incoming = CallLeg(
            callId: callId,
            peerUuid: peerUuid,
            peerName: displayName,
            peerIp: remoteIp,
            peerPort: remotePort,
            peerKnownIps: knownIps,
            peerAudioPort: peerAudioPort,
            localAudioPort: 0,
            session: session,
            direction: .incoming,
            protocolVersion: replyVer,
            codecName: negotiatedCodec,
            peerCaps: peerCaps,
            confId: confId,
            hostUuid: hostUuid
        )
        incomingLeg = incoming
        isMuted = false
        isLocalHold = false
        audioErrorMessage = nil
        firewallBlockedHint = nil
        attemptedFirewallRelay = false
        installSessionHandlers(for: incoming)

        powerManager.beginCallAssertion()

        let timeoutWork = DispatchWorkItem { [weak self, weak incoming] in
            Task { @MainActor [weak self] in
                guard let self, let incoming, self.incomingLeg === incoming else { return }
                self.ringtonePlayer.stop()
                self.sendEndSafe(incoming)
                self.cleanupLeg(incoming, reason: .missedTimeout, logAsMissedIfUnanswered: true)
                self.incomingLeg = nil
                self.onDismissIncomingCallPanel?()
                self.notificationService.clearIncomingCallNotification(callId: incoming.callId)
                self.notificationService.postMissedCallNotification(
                    peerUuid: incoming.peerUuid,
                    peerName: incoming.peerName,
                    peerIp: incoming.peerIp,
                    peerPort: incoming.peerPort
                )
                self.emitEnded(peerUuid: incoming.peerUuid, peerName: incoming.peerName, reason: .missedTimeout, duration: 0)
            }
        }
        incoming.ringingTimeoutWork = timeoutWork
        DispatchQueue.main.asyncAfter(deadline: .now() + AppConstants.answerTimeoutSeconds, execute: timeoutWork)

        session.send(.ringing(callId: callId, version: replyVer))

        callState = .incoming(
            callId: callId,
            peerUuid: peerUuid,
            peerName: displayName,
            peerIp: remoteIp,
            peerPort: remotePort,
            peerAudioPort: peerAudioPort
        )

        if settingsStore.ringtoneEnabled && !isMutedContact {
            ringtonePlayer.startLooping(
                ringtonePath: settingsStore.selectedRingtonePath,
                volume: settingsStore.ringtoneVolume
            )
        } else {
            AppLogger.shared.popup("Incoming ringtone muted (setting=\(settingsStore.ringtoneEnabled) contactMuted=\(isMutedContact)); showing popup")
        }
        notificationService.postIncomingCallNotification(callId: callId, peerName: displayName, peerUuid: peerUuid)
        let panelLatencyMs = (DispatchTime.now().uptimeNanoseconds &- arrivalNs) / 1_000_000
        AppLogger.shared.popup("Triggering floating NSPanel + notification for callId=\(callId) (dispatchLatency=\(panelLatencyMs)ms)")
        onShowIncomingCallPanel?()
    }

    public func acceptIncomingCall() {
        guard let leg = incomingLeg else { return }
        ringtonePlayer.stop()
        onDismissIncomingCallPanel?()
        notificationService.clearIncomingCallNotification(callId: leg.callId)

        let status = AudioEngineController.microphoneAuthorizationStatus()
        if status == .denied || status == .restricted {
            onMicPermissionDenied?()
            leg.session.send(.reject(callId: leg.callId, version: leg.protocolVersion))
            cleanupLeg(leg, reason: .failed, logAsMissedIfUnanswered: true)
            incomingLeg = nil
            emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: .failed, duration: 0)
            return
        }

        AudioEngineController.requestMicrophonePermission { [weak self, weak leg] granted in
            Task { @MainActor [weak self] in
                guard let self, let leg, self.incomingLeg === leg else { return }
                guard granted, let myAudioPort = self.audioEngine.prepareRandomPort() else {
                    if !granted { self.onMicPermissionDenied?() }
                    leg.session.send(.reject(callId: leg.callId, version: leg.protocolVersion))
                    self.cleanupLeg(leg, reason: .failed, logAsMissedIfUnanswered: true)
                    self.incomingLeg = nil
                    self.emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: .failed, duration: 0)
                    return
                }

                leg.ringingTimeoutWork?.cancel()
                leg.ringingTimeoutWork = nil
                leg.localAudioPort = myAudioPort
                leg.connectedAt = Date()
                leg.lastMessageAt = Date()

                let localCaps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
                leg.session.send(
                    .accept(
                        callId: leg.callId,
                        audioPort: myAudioPort,
                        caps: leg.protocolVersion >= 2 ? localCaps : nil,
                        version: leg.protocolVersion
                    )
                )

                self.incomingLeg = nil
                if let cid = leg.confId, !cid.isEmpty {
                    self.activeConfId = cid
                    self.isConfHost = false
                }
                self.promoteToActive(leg)
                self.onShowCallWindow?()
            }
        }
    }

    public func declineIncomingCall() {
        guard let leg = incomingLeg else { return }
        ringtonePlayer.stop()
        onDismissIncomingCallPanel?()
        notificationService.clearIncomingCallNotification(callId: leg.callId)
        leg.session.send(.reject(callId: leg.callId, version: leg.protocolVersion)) { _ in
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                leg.session.close()
            }
        }
        cleanupLeg(leg, reason: .declined, logAsMissedIfUnanswered: true)
        incomingLeg = nil
        emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: .declined, duration: 0)
    }

    // MARK: - Call Waiting / Hold / Swap / End & Accept Controls

    public func holdAndAcceptWaitingCall() {
        guard let currentActive = activeLeg,
              let waiting = waitingLeg,
              heldLeg == nil else { return }

        AudioEngineController.requestMicrophonePermission { [weak self, weak waiting] granted in
            Task { @MainActor [weak self] in
                guard let self, let waiting, self.waitingLeg === waiting, self.activeLeg === currentActive else { return }
                guard granted else {
                    self.onMicPermissionDenied?()
                    self.declineWaitingCall()
                    return
                }

                self.audioEngine.stop(keepSocket: false)
                currentActive.session.send(.hold(callId: currentActive.callId, version: currentActive.protocolVersion))
                self.heldLeg = currentActive
                self.activeLeg = nil

                guard let myAudioPort = self.audioEngine.prepareRandomPort() else {
                    waiting.session.send(.reject(callId: waiting.callId, version: waiting.protocolVersion))
                    self.cleanupLeg(waiting, reason: .failed, logAsMissedIfUnanswered: true)
                    self.waitingLeg = nil
                    self.activeLeg = currentActive
                    self.heldLeg = nil
                    currentActive.session.send(.resume(callId: currentActive.callId, version: currentActive.protocolVersion))
                    if let rePort = self.audioEngine.prepareRandomPort(preferredPort: currentActive.localAudioPort) {
                        currentActive.localAudioPort = rePort
                        self.startAudioAndTimers(for: currentActive)
                    }
                    return
                }

                waiting.ringingTimeoutWork?.cancel()
                waiting.ringingTimeoutWork = nil
                waiting.localAudioPort = myAudioPort
                waiting.connectedAt = Date()
                waiting.lastMessageAt = Date()
                self.waitingLeg = nil
                self.isMuted = false

                let localCaps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
                waiting.session.send(
                    .accept(
                        callId: waiting.callId,
                        audioPort: myAudioPort,
                        caps: waiting.protocolVersion >= 2 ? localCaps : nil,
                        version: waiting.protocolVersion
                    )
                )
                self.promoteToActive(waiting)
            }
        }
    }

    public func endCurrentAndAcceptWaitingCall() {
        guard let currentActive = activeLeg, let waiting = waitingLeg else { return }

        AudioEngineController.requestMicrophonePermission { [weak self, weak waiting] granted in
            Task { @MainActor [weak self] in
                guard let self, let waiting, self.waitingLeg === waiting else { return }
                guard granted else {
                    self.onMicPermissionDenied?()
                    self.declineWaitingCall()
                    return
                }

                self.sendEndSafe(currentActive)
                self.activeLeg = nil
                self.cleanupLeg(currentActive, reason: .normal, logAsMissedIfUnanswered: false)

                guard let myAudioPort = self.audioEngine.prepareRandomPort() else {
                    waiting.session.send(.reject(callId: waiting.callId, version: waiting.protocolVersion))
                    self.cleanupLeg(waiting, reason: .failed, logAsMissedIfUnanswered: true)
                    self.waitingLeg = nil
                    self.emitEnded(peerUuid: currentActive.peerUuid, peerName: currentActive.peerName, reason: .normal, duration: 0)
                    return
                }

                waiting.ringingTimeoutWork?.cancel()
                waiting.ringingTimeoutWork = nil
                waiting.localAudioPort = myAudioPort
                waiting.connectedAt = Date()
                waiting.lastMessageAt = Date()
                self.waitingLeg = nil
                self.isMuted = false

                let localCaps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
                waiting.session.send(
                    .accept(
                        callId: waiting.callId,
                        audioPort: myAudioPort,
                        caps: waiting.protocolVersion >= 2 ? localCaps : nil,
                        version: waiting.protocolVersion
                    )
                )
                self.promoteToActive(waiting)
            }
        }
    }

    public func declineWaitingCall() {
        guard let waiting = waitingLeg else { return }
        waiting.session.send(.reject(callId: waiting.callId, version: waiting.protocolVersion)) { _ in
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                waiting.session.close()
            }
        }
        cleanupLeg(waiting, reason: .declined, logAsMissedIfUnanswered: true)
        waitingLeg = nil
        notificationService.clearIncomingCallNotification(callId: waiting.callId)
        refreshConnectedState()
    }

    public func swapHeldAndActiveCall() {
        guard let currentActive = activeLeg, let currentHeld = heldLeg else { return }

        audioEngine.stop(keepSocket: false)
        currentActive.session.send(.hold(callId: currentActive.callId, version: currentActive.protocolVersion))
        currentHeld.session.send(.resume(callId: currentHeld.callId, version: currentHeld.protocolVersion))

        heldLeg = currentActive
        activeLeg = currentHeld
        isMuted = false

        if let rePort = audioEngine.prepareRandomPort(preferredPort: currentHeld.localAudioPort) {
            currentHeld.localAudioPort = rePort
        }
        startAudioAndTimers(for: currentHeld)
        refreshConnectedState()
    }

    public func endHeldCall() {
        guard let held = heldLeg else { return }
        sendEndSafe(held)
        cleanupLeg(held, reason: .normal, logAsMissedIfUnanswered: false)
        heldLeg = nil
        refreshConnectedState()
    }

    public func toggleLocalHold() {
        let legs = activeConnectedLegs()
        guard !legs.isEmpty else { return }
        isLocalHold.toggle()
        audioEngine.setOnHold(isLocalHold)
        for leg in legs {
            if isLocalHold {
                leg.session.send(.hold(callId: leg.callId, version: leg.protocolVersion))
            } else {
                leg.session.send(.resume(callId: leg.callId, version: leg.protocolVersion))
            }
        }
        refreshConnectedState()
    }

    public func toggleRecording(confirmed: Bool = true) {
        guard confirmed, activeLeg != nil else { return }
        if callRecorder.isRecording {
            stopRecordingAndBroadcast()
        } else {
            let label = isConfHost || activeConfId != nil ? "Group_Call" : (activeLeg?.peerName ?? "Call")
            if callRecorder.start(peerName: label, directory: settingsStore.recordingsDirectoryURL()) != nil {
                audioEngine.attachRecorder(callRecorder)
                for leg in activeConnectedLegs() where leg.protocolVersion >= 2 {
                    leg.session.send(.rec(callId: leg.callId, on: true, version: leg.protocolVersion))
                }
            }
            refreshConnectedState()
        }
    }

    private func stopRecordingAndBroadcast() {
        guard callRecorder.isRecording else { return }
        callRecorder.stop()
        audioEngine.attachRecorder(nil)
        for leg in activeConnectedLegs() where leg.protocolVersion >= 2 {
            leg.session.send(.rec(callId: leg.callId, on: false, version: leg.protocolVersion))
        }
        refreshConnectedState()
    }

    private func stopRecordingSilent() {
        if callRecorder.isRecording {
            callRecorder.stop()
        }
        audioEngine.attachRecorder(nil)
    }

    public func addParticipantToConference(uuid: String, name: String, ip: String, port: UInt16) {
        guard let curActive = activeLeg,
              uuid != settingsStore.deviceUUID else { return }

        let currentRemoteLegs = isConfHost ? confHostLegs : [curActive]
        if currentRemoteLegs.contains(where: { $0.peerUuid == uuid }) ||
            pendingConfDialLegs.contains(where: { $0.peerUuid == uuid }) {
            return
        }
        let totalCount = 1 + currentRemoteLegs.count + pendingConfDialLegs.count
        guard totalCount < 4 else { return }

        if !isConfHost {
            let newConfId = UUID().uuidString.lowercased()
            activeConfId = newConfId
            isConfHost = true
            confHostLegs = [curActive]
            syncConferenceHostMixer()
        }
        let confId = activeConfId ?? UUID().uuidString.lowercased()
        activeConfId = confId

        for leg in confHostLegs where leg.protocolVersion >= 2 {
            leg.session.send(.add(callId: leg.callId, uuid: uuid, name: name, version: leg.protocolVersion))
        }
        broadcastConfList()
        refreshConnectedState()

        let resolvedPeer = discoveryManager.onlinePeers[uuid]
        let targetIp = resolvedPeer?.ip ?? ip
        let targetPort = resolvedPeer?.port ?? (port > 0 ? port : AppConstants.tcpSignalingPort)
        let resolvedName = resolvedPeer?.name ?? name
        let myAudioPort = audioEngine.localAudioPort > 0
            ? audioEngine.localAudioPort
            : (audioEngine.prepareRandomPort() ?? 0)
        guard myAudioPort > 0 else { return }

        let callId = UUID().uuidString.lowercased()
        let dialToken = UUID()
        confDialTokens[callId] = dialToken

        SignalingClient.connect(
            ip: targetIp,
            port: targetPort,
            timeoutSeconds: AppConstants.directConnectTimeoutSeconds
        ) { [weak self] directSession in
            Task { @MainActor [weak self] in
                guard let self, self.confDialTokens[callId] == dialToken else {
                    directSession?.close()
                    return
                }
                if let directSession {
                    self.sendConfInvite(
                        session: directSession,
                        confId: confId,
                        callId: callId,
                        peerUuid: uuid,
                        peerName: resolvedName,
                        peerIp: targetIp,
                        peerPort: targetPort,
                        myAudioPort: myAudioPort,
                        viaBridgeUuid: nil
                    )
                    return
                }
                guard let bridge = self.findRelayPeer?(uuid) ?? self.discoveryManager.findRelayCandidate(excluding: uuid) else {
                    self.confDialTokens.removeValue(forKey: callId)
                    return
                }
                SignalingClient.connect(
                    ip: bridge.ip,
                    port: bridge.port,
                    timeoutSeconds: AppConstants.directConnectTimeoutSeconds
                ) { [weak self] relaySession in
                    Task { @MainActor [weak self] in
                        guard let self, self.confDialTokens[callId] == dialToken, let relaySession else {
                            relaySession?.close()
                            return
                        }
                        self.sendConfInvite(
                            session: relaySession,
                            confId: confId,
                            callId: callId,
                            peerUuid: uuid,
                            peerName: resolvedName,
                            peerIp: bridge.ip,
                            peerPort: bridge.port,
                            myAudioPort: myAudioPort,
                            viaBridgeUuid: bridge.uuid
                        )
                    }
                }
            }
        }
    }

    private func sendConfInvite(
        session: SignalingSession,
        confId: String,
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: UInt16,
        myAudioPort: UInt16,
        viaBridgeUuid: String?
    ) {
        confDialTokens.removeValue(forKey: callId)
        guard isConfHost, activeConfId == confId else {
            session.close()
            return
        }
        let resolvedAudioIp = session.remoteIp.isEmpty ? peerIp : session.remoteIp
        let leg = CallLeg(
            callId: callId,
            peerUuid: peerUuid,
            peerName: peerName,
            peerIp: resolvedAudioIp,
            peerPort: peerPort,
            peerKnownIps: knownIpsForPeer(uuid: peerUuid, primaryIp: resolvedAudioIp),
            peerAudioPort: 0,
            localAudioPort: myAudioPort,
            session: session,
            direction: .outgoing,
            protocolVersion: AppConstants.protocolVersion,
            codecName: "pcm16",
            confId: confId,
            hostUuid: settingsStore.deviceUUID,
            isRelayed: viaBridgeUuid != nil
        )
        pendingConfDialLegs.append(leg)
        installSessionHandlers(for: leg)

        let timeoutWork = DispatchWorkItem { [weak self, weak leg] in
            Task { @MainActor [weak self] in
                guard let self, let leg else { return }
                if let idx = self.pendingConfDialLegs.firstIndex(where: { $0 === leg }) {
                    self.pendingConfDialLegs.remove(at: idx)
                    self.sendEndSafe(leg)
                    self.cleanupLeg(leg, reason: .missedTimeout, logAsMissedIfUnanswered: false)
                    self.refreshConnectedState()
                }
            }
        }
        leg.ringingTimeoutWork = timeoutWork
        DispatchQueue.main.asyncAfter(deadline: .now() + AppConstants.answerTimeoutSeconds, execute: timeoutWork)

        let localCaps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
        session.send(
            .invite(
                uuid: settingsStore.deviceUUID,
                name: settingsStore.displayName,
                audioPort: myAudioPort,
                callId: callId,
                caps: localCaps,
                via: viaBridgeUuid,
                targetUuid: viaBridgeUuid != nil ? peerUuid : nil,
                confId: confId,
                hostUuid: settingsStore.deviceUUID,
                version: AppConstants.protocolVersion
            )
        )
    }

    public func removeConferenceParticipant(uuid: String) {
        guard isConfHost else { return }
        if let pendIdx = pendingConfDialLegs.firstIndex(where: { $0.peerUuid == uuid }) {
            let pend = pendingConfDialLegs.remove(at: pendIdx)
            sendEndSafe(pend)
            cleanupLeg(pend, reason: .normal, logAsMissedIfUnanswered: false)
        }
        guard let idx = confHostLegs.firstIndex(where: { $0.peerUuid == uuid }) else { return }
        if confHostLegs.count <= 1 {
            endCurrentCall()
            return
        }
        let target = confHostLegs.remove(at: idx)
        sendEndSafe(target)
        cleanupLeg(target, reason: .normal, logAsMissedIfUnanswered: false)
        activeLeg = confHostLegs.first
        syncConferenceHostMixer()
        broadcastConfList()
        refreshConnectedState()
    }

    public func holdAndStartSecondCall(uuid: String, name: String, ip: String, port: UInt16) {
        guard let currentActive = activeLeg,
              heldLeg == nil,
              !isConfHost,
              currentActive.peerUuid != uuid else { return }

        audioEngine.stop(keepSocket: false)
        isLocalHold = false
        currentActive.session.send(.hold(callId: currentActive.callId, version: currentActive.protocolVersion))
        heldLeg = currentActive
        activeLeg = nil
        beginOutgoingSignaling(uuid: uuid, name: name, ip: ip, port: port)
    }

    public func mergeHeldIntoConference() {
        guard let currentActive = activeLeg,
              let currentHeld = heldLeg,
              !isConfHost else { return }

        heldLeg = nil
        isLocalHold = false
        currentHeld.session.send(.resume(callId: currentHeld.callId, version: currentHeld.protocolVersion))

        let confId = UUID().uuidString.lowercased()
        activeConfId = confId
        isConfHost = true
        confHostLegs = [currentActive, currentHeld]
        syncConferenceHostMixer()
        broadcastConfList()
        ensureKeepaliveTimers(for: currentHeld)
        refreshConnectedState()
    }

    private func resumeHeldAfterSecondDialFailure() {
        guard let held = heldLeg else { return }
        heldLeg = nil
        held.session.send(.resume(callId: held.callId, version: held.protocolVersion))
        if let rePort = audioEngine.prepareRandomPort(preferredPort: held.localAudioPort) {
            held.localAudioPort = rePort
        }
        isMuted = false
        isLocalHold = false
        promoteToActive(held)
    }

    private func syncConferenceHostMixer() {
        guard isConfHost, !confHostLegs.isEmpty else {
            audioEngine.setConferenceHostEndpoints([])
            return
        }
        let endpoints = confHostLegs.prefix(3).map { leg in
            RemoteConferenceEndpointMac(
                peerUuid: leg.peerUuid,
                peerIp: leg.peerIp,
                peerAudioPort: leg.peerAudioPort,
                peerKnownIps: knownIpsForPeer(uuid: leg.peerUuid, primaryIp: leg.peerIp),
                isV2: leg.protocolVersion >= 2,
                codecName: leg.codecName
            )
        }
        audioEngine.setConferenceHostEndpoints(endpoints)
    }

    private func broadcastConfList() {
        guard let confId = activeConfId else { return }
        let selfMember = ConfMember(uuid: settingsStore.deviceUUID, name: settingsStore.displayName)
        let members = [selfMember] + confHostLegs.prefix(3).map {
            ConfMember(uuid: $0.peerUuid, name: $0.peerName)
        }
        let msg = SignalingMessage.conf(confId: confId, members: members, version: AppConstants.protocolVersion)
        for leg in confHostLegs where leg.protocolVersion >= 2 {
            leg.session.send(msg)
        }
    }

    private func activeConnectedLegs() -> [CallLeg] {
        if isConfHost && !confHostLegs.isEmpty {
            return confHostLegs
        }
        if let active = activeLeg {
            return [active]
        }
        return []
    }

    // MARK: - Active Controls & Teardown

    public func toggleMute() {
        isMuted.toggle()
        audioEngine.setMuted(isMuted)
        switch callState {
        case let .outgoing(callId, peerUuid, peerName, peerIp, peerPort, isRinging, isWaitingOnPeer, isRelayed, _):
            callState = .outgoing(
                callId: callId,
                peerUuid: peerUuid,
                peerName: peerName,
                peerIp: peerIp,
                peerPort: peerPort,
                isRinging: isRinging,
                isWaitingOnPeer: isWaitingOnPeer,
                isRelayed: isRelayed,
                isMuted: isMuted
            )
        case .connected:
            refreshConnectedState()
        default:
            break
        }
    }

    public func endCall() {
        endCurrentCall()
    }

    public func handleNetworkOrSleepLoss() {
        stopRecordingSilent()
        confDialTokens.removeAll()
        if !confHostLegs.isEmpty || !pendingConfDialLegs.isEmpty {
            for leg in confHostLegs + pendingConfDialLegs {
                cleanupLeg(leg, reason: .connectionLost, logAsMissedIfUnanswered: false)
            }
            let first = confHostLegs.first ?? activeLeg
            confHostLegs.removeAll()
            pendingConfDialLegs.removeAll()
            activeConfId = nil; isConfHost = false; remoteConfMembers = []
            activeLeg = nil
            if let first {
                let dur = max(0, Int(Date().timeIntervalSince(first.connectedAt)))
                emitEnded(peerUuid: first.peerUuid, peerName: first.peerName, reason: .connectionLost, duration: dur)
                return
            }
        }
        if activeLeg != nil || incomingLeg != nil || outgoingLeg != nil || heldLeg != nil || waitingLeg != nil {
            if let incoming = incomingLeg {
                ringtonePlayer.stop()
                onDismissIncomingCallPanel?()
                notificationService.clearIncomingCallNotification(callId: incoming.callId)
                cleanupLeg(incoming, reason: .connectionLost, logAsMissedIfUnanswered: true)
                incomingLeg = nil
            }
            if let waiting = waitingLeg {
                notificationService.clearIncomingCallNotification(callId: waiting.callId)
                cleanupLeg(waiting, reason: .connectionLost, logAsMissedIfUnanswered: true)
                waitingLeg = nil
            }
            if let held = heldLeg {
                cleanupLeg(held, reason: .connectionLost, logAsMissedIfUnanswered: false)
                heldLeg = nil
            }
            if let active = activeLeg {
                let dur = max(0, Int(Date().timeIntervalSince(active.connectedAt)))
                cleanupLeg(active, reason: .connectionLost, logAsMissedIfUnanswered: false)
                activeLeg = nil
                emitEnded(peerUuid: active.peerUuid, peerName: active.peerName, reason: .connectionLost, duration: dur)
                return
            }
            if let outgoing = outgoingLeg {
                ringtonePlayer.stopRingback()
                cleanupLeg(outgoing, reason: .connectionLost, logAsMissedIfUnanswered: false)
                outgoingLeg = nil
                emitEnded(peerUuid: outgoing.peerUuid, peerName: outgoing.peerName, reason: .connectionLost, duration: 0)
                return
            }
            if case let .outgoing(_, peerUuid, peerName, _, _, _, _, _, _) = callState {
                outgoingDialToken = nil
                ringtonePlayer.stopRingback()
                audioEngine.stop(keepSocket: false)
                emitEnded(peerUuid: peerUuid, peerName: peerName, reason: .connectionLost, duration: 0)
            }
        }
    }

    public func endCurrentCall() {
        outgoingDialToken = nil
        confDialTokens.removeAll()
        ringtonePlayer.stop()
        ringtonePlayer.stopRingback()
        stopRecordingSilent()
        firewallBlockedHint = nil

        if isConfHost && (!confHostLegs.isEmpty || !pendingConfDialLegs.isEmpty) {
            let first = confHostLegs.first ?? activeLeg
            let duration = first.map { max(0, Int(Date().timeIntervalSince($0.connectedAt))) } ?? 0
            for leg in confHostLegs + pendingConfDialLegs {
                sendEndSafe(leg)
                cleanupLeg(leg, reason: .normal, logAsMissedIfUnanswered: false)
            }
            confHostLegs.removeAll()
            pendingConfDialLegs.removeAll()
            activeConfId = nil
            isConfHost = false
            remoteConfMembers = []
            activeLeg = nil
            isLocalHold = false
            if let first {
                emitEnded(peerUuid: first.peerUuid, peerName: first.peerName, reason: .normal, duration: duration)
            } else {
                callState = .idle
            }
            return
        }

        if let waiting = waitingLeg, activeLeg == nil {
            waiting.session.send(.reject(callId: waiting.callId, version: waiting.protocolVersion))
            cleanupLeg(waiting, reason: .declined, logAsMissedIfUnanswered: true)
            waitingLeg = nil
        }

        if let active = activeLeg {
            let duration = max(0, Int(Date().timeIntervalSince(active.connectedAt)))
            if activeConfId != nil && !isConfHost && active.protocolVersion >= 2 {
                active.session.send(.leave(callId: active.callId, version: active.protocolVersion))
            } else {
                sendEndSafe(active)
            }
            activeConfId = nil
            remoteConfMembers = []
            isLocalHold = false
            cleanupLeg(active, reason: .normal, logAsMissedIfUnanswered: false)
            activeLeg = nil

            if let held = heldLeg {
                heldLeg = nil
                held.session.send(.resume(callId: held.callId, version: held.protocolVersion))
                if let rePort = audioEngine.prepareRandomPort(preferredPort: held.localAudioPort) {
                    held.localAudioPort = rePort
                }
                isMuted = false
                promoteToActive(held)
                return
            }

            if let waiting = waitingLeg {
                sendEndSafe(waiting)
                cleanupLeg(waiting, reason: .missedTimeout, logAsMissedIfUnanswered: true)
                waitingLeg = nil
            }
            emitEnded(peerUuid: active.peerUuid, peerName: active.peerName, reason: .normal, duration: duration)
            return
        }

        if incomingLeg != nil {
            declineIncomingCall()
            return
        }

        if let outgoing = outgoingLeg {
            sendEndSafe(outgoing)
            cleanupLeg(outgoing, reason: .normal, logAsMissedIfUnanswered: false)
            outgoingLeg = nil
            if heldLeg != nil {
                resumeHeldAfterSecondDialFailure()
            } else {
                emitEnded(peerUuid: outgoing.peerUuid, peerName: outgoing.peerName, reason: .normal, duration: 0)
            }
            return
        }

        if case let .outgoing(_, peerUuid, peerName, _, _, _, _, _, _) = callState {
            audioEngine.stop(keepSocket: false)
            if heldLeg != nil {
                resumeHeldAfterSecondDialFailure()
            } else {
                emitEnded(peerUuid: peerUuid, peerName: peerName, reason: .normal, duration: 0)
            }
        }
    }

    public func dismissEndedBanner() {
        endedResetWork?.cancel()
        endedResetWork = nil
        if case .ended = callState {
            callState = .idle
        }
    }

    // MARK: - Firewall Detection & Automatic Relay Attempt

    private func evaluateFirewallAndRxHealth(stats: AudioDebugStats) {
        guard let active = activeLeg, !active.isRemoteOnHold else {
            if firewallBlockedHint != nil { firewallBlockedHint = nil }
            return
        }

        if stats.rxPackets > 0 {
            if firewallBlockedHint != nil {
                firewallBlockedHint = nil
            }
            return
        }

        let elapsed = Date().timeIntervalSince(active.connectedAt)
        if elapsed >= 5.0 && stats.txPackets >= 25 && stats.rxPackets == 0 {
            if firewallBlockedHint == nil {
                firewallBlockedHint = "Allow incoming connections for \(AppConstants.appName) in System Settings > Network > Firewall"
                AppLogger.shared.w(
                    "Firewall",
                    "Suspected macOS firewall block: txPackets=\(stats.txPackets) rxPackets=0 after \(Int(elapsed))s -> trying relay fallback if available"
                )
            }
            if !attemptedFirewallRelay && !active.isRelayed {
                attemptedFirewallRelay = true
                attemptRelayFallbackForActiveLeg(active)
            }
        }
    }

    private func attemptRelayFallbackForActiveLeg(_ active: CallLeg) {
        guard let bridge = findRelayPeer?(active.peerUuid) ?? discoveryManager.findRelayCandidate(excluding: active.peerUuid) else {
            return
        }
        AppLogger.shared.i("Firewall", "Attempting automatic relay fallback via bridge \(bridge.name) (\(bridge.ip))")

        let relayCallId = UUID().uuidString.lowercased()
        guard let relayAudioPort = audioEngine.prepareRandomPort(preferredPort: active.localAudioPort) else { return }

        SignalingClient.connect(ip: bridge.ip, port: bridge.port, timeoutSeconds: AppConstants.directConnectTimeoutSeconds) { [weak self, weak active] relaySession in
            Task { @MainActor [weak self] in
                guard let self, let active, self.activeLeg === active, let relaySession else {
                    relaySession?.close()
                    return
                }
                let oldSession = active.session
                let oldCallId = active.callId
                let oldVer = active.protocolVersion

                // Detach old direct leg silently so disconnect doesn't prematurely end the call while switching to relay
                active.pingTimer?.invalidate()
                active.pingTimer = nil
                active.watchdogTimer?.invalidate()
                active.watchdogTimer = nil
                active.session.onMessage = nil
                active.session.onDisconnect = nil
                active.logged = true
                self.activeLeg = nil
                self.audioEngine.stop(keepSocket: true)

                let relayedLeg = CallLeg(
                    callId: relayCallId,
                    peerUuid: active.peerUuid,
                    peerName: active.peerName,
                    peerIp: bridge.ip,
                    peerPort: bridge.port,
                    peerKnownIps: [bridge.ip] + bridge.allIps,
                    peerAudioPort: 0,
                    localAudioPort: relayAudioPort,
                    session: relaySession,
                    direction: .outgoing,
                    protocolVersion: AppConstants.protocolVersion,
                    codecName: active.codecName,
                    isRelayed: true
                )
                self.outgoingLeg = relayedLeg
                self.installSessionHandlers(for: relayedLeg)
                self.callState = .outgoing(
                    callId: relayCallId,
                    peerUuid: active.peerUuid,
                    peerName: active.peerName,
                    peerIp: bridge.ip,
                    peerPort: bridge.port,
                    isRinging: false,
                    isWaitingOnPeer: false,
                    isRelayed: true,
                    isMuted: self.isMuted
                )

                let timeoutWork = DispatchWorkItem { [weak self, weak relayedLeg] in
                    Task { @MainActor [weak self] in
                        guard let self, let relayedLeg, self.outgoingLeg === relayedLeg else { return }
                        self.outgoingLeg = nil
                        self.cleanupLeg(relayedLeg, reason: .missedTimeout, logAsMissedIfUnanswered: false)
                        self.emitEnded(peerUuid: relayedLeg.peerUuid, peerName: relayedLeg.peerName, reason: .failed, duration: 0)
                    }
                }
                relayedLeg.ringingTimeoutWork = timeoutWork
                DispatchQueue.main.asyncAfter(deadline: .now() + 12.0, execute: timeoutWork)

                oldSession.send(.end(callId: oldCallId, version: oldVer)) { _ in
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                        oldSession.close()
                    }
                }

                let caps = CallCapabilities(codecs: OpusCapability.localSupportedCodecs(), fec: true, relay: true)
                relaySession.send(
                    .invite(
                        uuid: self.settingsStore.deviceUUID,
                        name: self.settingsStore.displayName,
                        audioPort: relayAudioPort,
                        callId: relayCallId,
                        caps: caps,
                        via: bridge.uuid,
                        targetUuid: active.peerUuid,
                        version: AppConstants.protocolVersion
                    )
                )
            }
        }
    }

    // MARK: - Signaling Message Dispatch

    private func installSessionHandlers(for leg: CallLeg) {
        leg.session.onMessage = { [weak self, weak leg] message in
            Task { @MainActor [weak self] in
                guard let self, let leg else { return }
                self.handleSignalingMessage(message, on: leg)
            }
        }
        leg.session.onDisconnect = { [weak self, weak leg] in
            Task { @MainActor [weak self] in
                guard let self, let leg else { return }
                self.handleLegDisconnected(leg)
            }
        }
    }

    private func handleSignalingMessage(_ message: SignalingMessage, on leg: CallLeg) {
        leg.lastMessageAt = Date()
        switch message {
        case let .ringing(msgCallId, msgVer) where msgCallId == leg.callId:
            guard outgoingLeg === leg,
                  case let .outgoing(cId, u, n, ip, port, _, _, relayed, muted) = callState else { return }
            leg.protocolVersion = msgVer <= 1 ? 1 : AppConstants.protocolVersion
            callState = .outgoing(
                callId: cId,
                peerUuid: u,
                peerName: n,
                peerIp: ip,
                peerPort: port,
                isRinging: true,
                isWaitingOnPeer: false,
                isRelayed: relayed,
                isMuted: muted
            )

        case let .waiting(msgCallId, msgVer) where msgCallId == leg.callId:
            guard outgoingLeg === leg,
                  case let .outgoing(cId, u, n, ip, port, _, _, relayed, muted) = callState else { return }
            leg.protocolVersion = msgVer <= 1 ? 1 : AppConstants.protocolVersion
            callState = .outgoing(
                callId: cId,
                peerUuid: u,
                peerName: n,
                peerIp: ip,
                peerPort: port,
                isRinging: true,
                isWaitingOnPeer: true,
                isRelayed: relayed,
                isMuted: muted
            )
            ringtonePlayer.startRingbackLooping()

        case let .accept(msgCallId, peerAudioPort, caps, msgVer) where msgCallId == leg.callId:
            if let pendIdx = pendingConfDialLegs.firstIndex(where: { $0 === leg }) {
                pendingConfDialLegs.remove(at: pendIdx)
                leg.ringingTimeoutWork?.cancel()
                leg.ringingTimeoutWork = nil
                let effectiveVer = msgVer <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
                leg.protocolVersion = effectiveVer
                leg.peerAudioPort = peerAudioPort
                leg.peerCaps = caps
                leg.codecName = effectiveVer == AppConstants.protocolVersionV1
                    ? "pcm16"
                    : SignalingCodec.chooseCodec(callerCodecs: OpusCapability.localSupportedCodecs(), calleeCodecs: caps?.codecs ?? ["pcm16"])
                leg.connectedAt = Date()
                confHostLegs.append(leg)
                syncConferenceHostMixer()
                broadcastConfList()
                if callRecorder.isRecording && leg.protocolVersion >= 2 {
                    leg.session.send(.rec(callId: leg.callId, on: true, version: leg.protocolVersion))
                }
                ensureKeepaliveTimers(for: leg)
                refreshConnectedState()
                return
            }

            guard outgoingLeg === leg else { return }
            ringtonePlayer.stopRingback()
            leg.ringingTimeoutWork?.cancel()
            leg.ringingTimeoutWork = nil
            outgoingLeg = nil

            let effectiveVer = msgVer <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
            leg.protocolVersion = effectiveVer
            leg.peerAudioPort = peerAudioPort
            leg.peerCaps = caps
            leg.codecName = effectiveVer == AppConstants.protocolVersionV1
                ? "pcm16"
                : SignalingCodec.chooseCodec(callerCodecs: OpusCapability.localSupportedCodecs(), calleeCodecs: caps?.codecs ?? ["pcm16"])
            leg.connectedAt = Date()

            if let oldActive = activeLeg, oldActive !== leg {
                cleanupLeg(oldActive, reason: .normal, logAsMissedIfUnanswered: false)
                activeLeg = nil
            }
            promoteToActive(leg)

        case let .reject(msgCallId, _) where msgCallId == leg.callId:
            if let pendIdx = pendingConfDialLegs.firstIndex(where: { $0 === leg }) {
                pendingConfDialLegs.remove(at: pendIdx)
                cleanupLeg(leg, reason: .declined, logAsMissedIfUnanswered: false)
                refreshConnectedState()
                return
            }
            handleRemoteTerminated(leg: leg, reason: .declined, logMissedIfIncomingUnanswered: false)

        case let .busy(msgCallId, _) where msgCallId == leg.callId:
            if let pendIdx = pendingConfDialLegs.firstIndex(where: { $0 === leg }) {
                pendingConfDialLegs.remove(at: pendIdx)
                cleanupLeg(leg, reason: .busy, logAsMissedIfUnanswered: false)
                refreshConnectedState()
                return
            }
            handleRemoteTerminated(leg: leg, reason: .busy, logMissedIfIncomingUnanswered: false)

        case let .leave(msgCallId, _) where msgCallId == leg.callId:
            let wasAnswered = (activeLeg === leg || heldLeg === leg || confHostLegs.contains(where: { $0 === leg }))
            handleRemoteTerminated(leg: leg, reason: .normal, logMissedIfIncomingUnanswered: !wasAnswered)

        case let .end(msgCallId, _) where msgCallId == leg.callId:
            let wasAnswered = (activeLeg === leg || heldLeg === leg || confHostLegs.contains(where: { $0 === leg }))
            handleRemoteTerminated(leg: leg, reason: .normal, logMissedIfIncomingUnanswered: !wasAnswered)

        case let .hold(msgCallId, _) where msgCallId == leg.callId:
            leg.isRemoteOnHold = true
            if activeLeg === leg && !isConfHost {
                audioEngine.setOnHold(true)
                refreshConnectedState()
            }

        case let .resume(msgCallId, _) where msgCallId == leg.callId:
            leg.isRemoteOnHold = false
            if activeLeg === leg && !isConfHost {
                audioEngine.setOnHold(isLocalHold)
                refreshConnectedState()
            }

        case let .rec(msgCallId, on, _) where msgCallId == leg.callId:
            leg.isPeerRecording = on
            if isConfHost {
                for other in confHostLegs where other !== leg && other.protocolVersion >= 2 {
                    other.session.send(.rec(callId: other.callId, on: on, version: other.protocolVersion))
                }
            }
            refreshConnectedState()

        case let .add(_, _, name, _):
            AppLogger.shared.i("LocalCallMgr", "Host adding \(name) to conference")

        case let .conf(cid, members, _):
            if !isConfHost && activeLeg === leg {
                activeConfId = cid
                remoteConfMembers = members
                refreshConnectedState()
            }

        case let .ping(msgCallId, msgVer, ts) where msgCallId == leg.callId:
            let pongVer = msgVer <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
            leg.session.send(.pong(callId: msgCallId, version: pongVer, ts: ts))

        case let .pong(msgCallId, _, _) where msgCallId == leg.callId:
            break

        default:
            break
        }
    }

    private func handleRemoteTerminated(leg: CallLeg, reason: CallEndReason, logMissedIfIncomingUnanswered: Bool) {
        if outgoingLeg === leg {
            ringtonePlayer.stopRingback()
            outgoingLeg = nil
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: false)
            if heldLeg != nil {
                resumeHeldAfterSecondDialFailure()
            } else if activeLeg == nil {
                emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: reason, duration: 0)
            }
            return
        }
        if let pendIdx = pendingConfDialLegs.firstIndex(where: { $0 === leg }) {
            pendingConfDialLegs.remove(at: pendIdx)
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: false)
            refreshConnectedState()
            return
        }
        if isConfHost, let confIdx = confHostLegs.firstIndex(where: { $0 === leg }) {
            confHostLegs.remove(at: confIdx)
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: false)
            if confHostLegs.isEmpty && pendingConfDialLegs.isEmpty {
                let dur = max(0, Int(Date().timeIntervalSince(leg.connectedAt)))
                stopRecordingSilent()
                activeConfId = nil
                isConfHost = false
                remoteConfMembers = []
                activeLeg = nil
                emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: reason, duration: dur)
            } else {
                activeLeg = confHostLegs.first
                syncConferenceHostMixer()
                broadcastConfList()
                refreshConnectedState()
            }
            return
        }
        if incomingLeg === leg {
            ringtonePlayer.stop()
            onDismissIncomingCallPanel?()
            notificationService.clearIncomingCallNotification(callId: leg.callId)
            incomingLeg = nil
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: logMissedIfIncomingUnanswered)
            if logMissedIfIncomingUnanswered {
                notificationService.postMissedCallNotification(
                    peerUuid: leg.peerUuid,
                    peerName: leg.peerName,
                    peerIp: leg.peerIp,
                    peerPort: leg.peerPort
                )
            }
            emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: reason, duration: 0)
            return
        }
        if waitingLeg === leg {
            notificationService.clearIncomingCallNotification(callId: leg.callId)
            waitingLeg = nil
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: logMissedIfIncomingUnanswered)
            refreshConnectedState()
            return
        }
        if heldLeg === leg {
            heldLeg = nil
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: false)
            refreshConnectedState()
            return
        }
        if activeLeg === leg {
            stopRecordingSilent()
            activeConfId = nil
            remoteConfMembers = []
            isLocalHold = false
            let duration = max(0, Int(Date().timeIntervalSince(leg.connectedAt)))
            activeLeg = nil
            cleanupLeg(leg, reason: reason, logAsMissedIfUnanswered: false)

            if let held = heldLeg {
                heldLeg = nil
                held.session.send(.resume(callId: held.callId, version: held.protocolVersion))
                if let rePort = audioEngine.prepareRandomPort(preferredPort: held.localAudioPort) {
                    held.localAudioPort = rePort
                }
                isMuted = false
                promoteToActive(held)
                return
            }

            if let waiting = waitingLeg {
                sendEndSafe(waiting)
                cleanupLeg(waiting, reason: .missedTimeout, logAsMissedIfUnanswered: true)
                waitingLeg = nil
            }
            emitEnded(peerUuid: leg.peerUuid, peerName: leg.peerName, reason: reason, duration: duration)
        }
    }

    private func handleLegDisconnected(_ leg: CallLeg) {
        let wasAnswered = (activeLeg === leg || heldLeg === leg || confHostLegs.contains(where: { $0 === leg }))
        let reason: CallEndReason = wasAnswered ? .connectionLost : .missedTimeout
        handleRemoteTerminated(leg: leg, reason: reason, logMissedIfIncomingUnanswered: !wasAnswered && leg.direction == .incoming)
    }

    // MARK: - Active Leg Helpers

    private func knownIpsForPeer(uuid: String, primaryIp: String) -> [String] {
        var ips: [String] = []
        if !primaryIp.isEmpty { ips.append(primaryIp) }
        if let peer = discoveryManager.onlinePeers[uuid] {
            for ip in [peer.ip] + peer.allIps where !ip.isEmpty && !ips.contains(ip) {
                ips.append(ip)
            }
        }
        return ips
    }

    private func promoteToActive(_ leg: CallLeg) {
        activeLeg = leg
        lastQuality = .good
        lastLossPercent = 0
        lastJitterMs = 0
        lastBitrateKbps = leg.codecName == "opus" ? 24 : 256
        lastFrameMs = 20
        firewallBlockedHint = nil
        audioErrorMessage = nil

        startAudioAndTimers(for: leg)
        refreshConnectedState()
    }

    private func startAudioAndTimers(for leg: CallLeg) {
        let latestIps = knownIpsForPeer(uuid: leg.peerUuid, primaryIp: leg.peerIp)
        audioEngine.start(
            peerIp: leg.peerIp,
            peerAudioPort: leg.peerAudioPort,
            peerKnownIps: latestIps,
            isV2: leg.protocolVersion >= 2,
            codecName: leg.codecName,
            initialMuted: isMuted
        )
        audioEngine.setOnHold(leg.isRemoteOnHold)

        ensureKeepaliveTimers(for: leg)
        if let held = heldLeg {
            ensureKeepaliveTimers(for: held)
        }

        durationTimer?.invalidate()
        durationTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.refreshConnectedState()
            }
        }
    }

    private func ensureKeepaliveTimers(for leg: CallLeg) {
        if leg.pingTimer == nil {
            leg.pingTimer = Timer.scheduledTimer(withTimeInterval: AppConstants.signalingPingIntervalSeconds, repeats: true) { [weak self, weak leg] _ in
                Task { @MainActor [weak self] in
                    guard let self, let leg, (self.activeLeg === leg || self.heldLeg === leg || self.confHostLegs.contains(where: { $0 === leg })) else { return }
                    let tsMs = Int64(Date().timeIntervalSince1970 * 1000.0)
                    leg.session.send(.ping(callId: leg.callId, version: leg.protocolVersion, ts: tsMs))
                }
            }
        }
        if leg.watchdogTimer == nil {
            leg.watchdogTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self, weak leg] _ in
                Task { @MainActor [weak self] in
                    guard let self, let leg else { return }
                    guard self.activeLeg === leg || self.heldLeg === leg || self.confHostLegs.contains(where: { $0 === leg }) else { return }
                    if Date().timeIntervalSince(leg.lastMessageAt) >= AppConstants.signalingSilenceTimeoutSeconds {
                        AppLogger.shared.w("LocalCallManager", "Signaling timeout (15s without message) on call \(leg.callId)")
                        self.sendEndSafe(leg)
                        self.handleRemoteTerminated(leg: leg, reason: .connectionLost, logMissedIfIncomingUnanswered: false)
                    }
                }
            }
        }
    }

    private func buildConfParticipantsUi() -> [ConfParticipantUi] {
        let barsMap = linkQualityTracker?.peerBars ?? [:]
        if isConfHost && !confHostLegs.isEmpty {
            let selfMember = ConfParticipantUi(
                uuid: settingsStore.deviceUUID,
                name: "\(settingsStore.displayName) (You)",
                isHost: true,
                signalBars: 4
            )
            let remoteUi = confHostLegs.map { leg in
                ConfParticipantUi(
                    uuid: leg.peerUuid,
                    name: leg.peerName,
                    isHost: false,
                    signalBars: barsMap[leg.peerUuid]
                )
            }
            return [selfMember] + remoteUi
        }
        if activeConfId != nil && !remoteConfMembers.isEmpty, let active = activeLeg {
            let hostUuid = active.hostUuid ?? active.peerUuid
            return remoteConfMembers.map { m in
                ConfParticipantUi(
                    uuid: m.uuid,
                    name: m.name,
                    isHost: m.uuid == hostUuid,
                    signalBars: m.uuid == hostUuid ? barsMap[active.peerUuid] : barsMap[m.uuid]
                )
            }
        }
        return []
    }

    private func refreshConnectedState() {
        guard let active = activeLeg else { return }
        let elapsed = max(0, Int(Date().timeIntervalSince(active.connectedAt)))
        let waitingNotice = waitingLeg.map {
            WaitingCallNotice(callId: $0.callId, peerUuid: $0.peerUuid, peerName: $0.peerName, peerIp: $0.peerIp)
        }
        let heldNotice = heldLeg.map {
            HeldCallNotice(callId: $0.callId, peerUuid: $0.peerUuid, peerName: $0.peerName)
        }
        let participants = buildConfParticipantsUi()
        let activeLegs = activeConnectedLegs()
        let recLeg = activeLegs.first { $0.isPeerRecording }
        let headerName = participants.count > 1 ? "Group Call (\(participants.count))" : active.peerName

        callState = .connected(
            callId: active.callId,
            peerUuid: active.peerUuid,
            peerName: headerName,
            peerIpAddress: active.peerIp,
            peerAudioPort: active.peerAudioPort,
            connectedAt: active.connectedAt,
            elapsedSeconds: elapsed,
            isMuted: isMuted,
            isRemoteOnHold: active.isRemoteOnHold,
            isLocalOnHold: isLocalHold,
            isRelayed: active.isRelayed,
            activeCodec: active.codecName,
            bitrateKbps: lastBitrateKbps,
            frameMs: lastFrameMs,
            quality: lastQuality,
            packetLossPercent: lastLossPercent,
            jitterMs: lastJitterMs,
            waitingCall: waitingNotice,
            heldCall: heldNotice,
            isRecordingLocal: callRecorder.isRecording,
            recordingElapsedSeconds: callRecorder.elapsedSeconds,
            isPeerRecording: recLeg != nil,
            peerRecordingName: recLeg?.peerName,
            confId: activeConfId,
            isConfHost: isConfHost,
            confParticipants: participants
        )
    }

    private func sendEndSafe(_ leg: CallLeg) {
        leg.session.send(.end(callId: leg.callId, version: leg.protocolVersion))
    }

    private func cleanupLeg(_ leg: CallLeg, reason: CallEndReason, logAsMissedIfUnanswered: Bool) {
        leg.ringingTimeoutWork?.cancel()
        leg.ringingTimeoutWork = nil
        leg.pingTimer?.invalidate()
        leg.pingTimer = nil
        leg.watchdogTimer?.invalidate()
        leg.watchdogTimer = nil
        leg.session.onMessage = nil
        leg.session.onDisconnect = nil

        if activeLeg == nil {
            audioEngine.stop(keepSocket: false)
            durationTimer?.invalidate()
            durationTimer = nil
        }
        linkQualityTracker?.clearActiveCall(peerUuid: leg.peerUuid)

        if !leg.logged {
            leg.logged = true
            let wasAnswered = leg.peerAudioPort > 0 && leg.connectedAt.timeIntervalSince1970 > 0 &&
                (reason == .normal || reason == .connectionLost) && !logAsMissedIfUnanswered
            let duration = wasAnswered ? max(0, Int(Date().timeIntervalSince(leg.connectedAt))) : 0
            let recordedDirection: CallDirection
            if logAsMissedIfUnanswered && leg.direction == .incoming {
                recordedDirection = .missed
            } else {
                recordedDirection = leg.direction
            }
            localStore.logCall(
                peerUuid: leg.peerUuid,
                peerName: leg.peerName,
                peerIp: leg.peerIp,
                peerPort: leg.peerPort,
                direction: recordedDirection,
                durationSeconds: duration
            )
        }

        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
            leg.session.close()
        }
    }

    private func emitEnded(peerUuid: String, peerName: String, reason: CallEndReason, duration: Int) {
        if activeLeg == nil && incomingLeg == nil && outgoingLeg == nil && heldLeg == nil {
            audioEngine.stop(keepSocket: false)
            durationTimer?.invalidate()
            durationTimer = nil
            powerManager.endCallAssertion()
            firewallBlockedHint = nil
        }

        callState = .ended(
            peerUuid: peerUuid,
            peerName: peerName,
            reason: reason,
            durationSeconds: duration
        )

        endedResetWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                if case .ended = self.callState {
                    self.callState = .idle
                }
            }
        }
        endedResetWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.2, execute: work)
    }
}
