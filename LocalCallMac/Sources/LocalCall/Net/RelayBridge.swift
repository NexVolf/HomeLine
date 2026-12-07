import Darwin
import Foundation

/// Transparent signaling + UDP media forwarder ("via" relay bridge).
/// Neither decodes audio nor inspects payload contents: raw UDP datagrams are forwarded between legs.
public final class RelayBridge: @unchecked Sendable {
    private static let activeLock = NSLock()
    private static var activeBridges: [String: RelayBridge] = [:]

    private let callId: String
    private let callerSession: SignalingSession
    private let callerIp: String
    private var callerAudioPort: UInt16
    private let calleeIp: String
    private let calleePort: UInt16
    private var calleeAudioPort: UInt16 = 0

    private let queue = DispatchQueue(label: "com.localcall.mac.relay", qos: .userInteractive)
    private let stateLock = NSLock()
    private var closed = false
    private var accepted = false
    private var calleeSession: SignalingSession?

    private var callerUdpFd: Int32 = -1
    private var calleeUdpFd: Int32 = -1
    private var callerUdpSource: DispatchSourceRead?
    private var calleeUdpSource: DispatchSourceRead?
    private var setupTimeoutWork: DispatchWorkItem?
    private var recvBuffer = [UInt8](repeating: 0, count: 4096)

    public static func startBridge(
        callId: String,
        callerSession: SignalingSession,
        callerIp: String,
        invite: SignalingMessage,
        targetIp: String,
        targetPort: UInt16
    ) {
        guard case let .invite(callerUuid, callerName, callerAudioPort, _, caps, _, targetUuid, confId, hostUuid, version) = invite,
              !callerIp.isEmpty,
              callerAudioPort > 0 else {
            callerSession.close()
            return
        }

        let bridge = RelayBridge(
            callId: callId,
            callerSession: callerSession,
            callerIp: callerIp,
            callerAudioPort: callerAudioPort,
            calleeIp: targetIp,
            calleePort: targetPort
        )

        activeLock.lock()
        let previous = activeBridges.removeValue(forKey: callId)
        activeBridges[callId] = bridge
        activeLock.unlock()
        previous?.stop()

        bridge.begin(
            callerUuid: callerUuid,
            callerName: callerName,
            caps: caps,
            targetUuid: targetUuid,
            confId: confId,
            hostUuid: hostUuid,
            version: version
        )
    }

    private init(
        callId: String,
        callerSession: SignalingSession,
        callerIp: String,
        callerAudioPort: UInt16,
        calleeIp: String,
        calleePort: UInt16
    ) {
        self.callId = callId
        self.callerSession = callerSession
        self.callerIp = callerIp
        self.callerAudioPort = callerAudioPort
        self.calleeIp = calleeIp
        self.calleePort = calleePort
    }

    private func begin(
        callerUuid: String,
        callerName: String,
        caps: CallCapabilities?,
        targetUuid: String?,
        confId: String?,
        hostUuid: String?,
        version: Int
    ) {
        guard let (cFd, callerRelayPort) = openBoundUdpSocket(),
              let (tFd, calleeRelayPort) = openBoundUdpSocket() else {
            callerSession.send(.reject(callId: callId, version: version))
            stop()
            return
        }
        callerUdpFd = cFd
        calleeUdpFd = tFd
        installUdpForwarder(fd: cFd, expectedPeerIp: callerIp, isCallerLeg: true)
        installUdpForwarder(fd: tFd, expectedPeerIp: calleeIp, isCallerLeg: false)

        callerSession.onMessage = { [weak self] msg in
            guard let self else { return }
            self.forwardToCallee(msg)
        }
        callerSession.onDisconnect = { [weak self] in
            self?.stop()
        }

        let timeout = DispatchWorkItem { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let shouldAbort = !self.closed && !self.accepted
            self.stateLock.unlock()
            if shouldAbort {
                self.callerSession.send(.reject(callId: self.callId, version: version))
                self.stop()
            }
        }
        setupTimeoutWork = timeout
        queue.asyncAfter(deadline: .now() + AppConstants.answerTimeoutSeconds + 5.0, execute: timeout)

        SignalingClient.connect(ip: calleeIp, port: calleePort, timeoutSeconds: AppConstants.directConnectTimeoutSeconds) { [weak self] session in
            guard let self else {
                session?.close()
                return
            }
            guard let session else {
                self.callerSession.send(.reject(callId: self.callId, version: version))
                self.stop()
                return
            }

            self.stateLock.lock()
            if self.closed {
                self.stateLock.unlock()
                session.close()
                return
            }
            self.calleeSession = session
            self.stateLock.unlock()

            session.onMessage = { [weak self] msg in
                guard let self else { return }
                self.forwardToCaller(msg, callerRelayPort: callerRelayPort)
            }
            session.onDisconnect = { [weak self] in
                self?.stop()
            }

            let forwardedInvite = SignalingMessage.invite(
                uuid: callerUuid,
                name: callerName,
                audioPort: calleeRelayPort,
                callId: self.callId,
                caps: caps,
                via: nil,
                targetUuid: targetUuid,
                confId: confId,
                hostUuid: hostUuid,
                version: version
            )
            session.send(forwardedInvite)
        }
    }

    private func forwardToCallee(_ msg: SignalingMessage) {
        stateLock.lock()
        let isClosed = closed
        let session = calleeSession
        stateLock.unlock()
        guard !isClosed else { return }

        session?.send(msg)
        if case .end = msg {
            queue.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                self?.stop()
            }
        }
    }

    private func forwardToCaller(_ msg: SignalingMessage, callerRelayPort: UInt16) {
        stateLock.lock()
        let isClosed = closed
        stateLock.unlock()
        guard !isClosed else { return }

        switch msg {
        case let .accept(msgCallId, peerAudioPort, caps, ver):
            stateLock.lock()
            accepted = true
            calleeAudioPort = peerAudioPort
            setupTimeoutWork?.cancel()
            setupTimeoutWork = nil
            stateLock.unlock()
            callerSession.send(.accept(callId: msgCallId, audioPort: callerRelayPort, caps: caps, version: ver))
        case .reject, .busy, .end:
            callerSession.send(msg)
            queue.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                self?.stop()
            }
        default:
            callerSession.send(msg)
        }
    }

    private func openBoundUdpSocket() -> (Int32, UInt16)? {
        let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else { return nil }
        var yes: Int32 = 1
        _ = setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        _ = setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &yes, socklen_t(MemoryLayout<Int32>.size))
        var tos: Int32 = 0xB8
        _ = setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, socklen_t(MemoryLayout<Int32>.size))
        let flags = Darwin.fcntl(fd, F_GETFL, 0)
        if flags >= 0 {
            _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK)
        }

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: INADDR_ANY)

        let bindOk = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                Darwin.bind(fd, saPtr, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
            }
        }
        guard bindOk else {
            Darwin.close(fd)
            return nil
        }

        var boundAddr = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        let nameOk = withUnsafeMutablePointer(to: &boundAddr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                getsockname(fd, saPtr, &len) == 0
            }
        }
        guard nameOk else {
            Darwin.close(fd)
            return nil
        }
        let port = UInt16(bigEndian: boundAddr.sin_port)
        guard port > 0 else {
            Darwin.close(fd)
            return nil
        }
        return (fd, port)
    }

    private func installUdpForwarder(fd: Int32, expectedPeerIp: String, isCallerLeg: Bool) {
        let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: queue)
        source.setEventHandler { [weak self] in
            self?.drainAndForwardUdp(fd: fd, expectedPeerIp: expectedPeerIp, isCallerLeg: isCallerLeg)
        }
        source.setCancelHandler {
            Darwin.close(fd)
        }
        if isCallerLeg {
            callerUdpSource = source
        } else {
            calleeUdpSource = source
        }
        source.resume()
    }

    private func drainAndForwardUdp(fd: Int32, expectedPeerIp: String, isCallerLeg: Bool) {
        while true {
            var srcAddr = sockaddr_in()
            var srcLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &srcAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    recvBuffer.withUnsafeMutableBytes { rawBuf in
                        recvfrom(fd, rawBuf.baseAddress, rawBuf.count, 0, saPtr, &srcLen)
                    }
                }
            }
            if n <= 0 {
                break
            }

            let srcIp = withUnsafePointer(to: &srcAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    NetworkInterfaceHelper.ipv4String(from: $0)
                }
            }
            let srcPort = UInt16(bigEndian: srcAddr.sin_port)

            stateLock.lock()
            let isClosed = closed
            let expectedPort = isCallerLeg ? callerAudioPort : calleeAudioPort
            let allowPacket = (srcIp == expectedPeerIp) || (expectedPort > 0 && srcPort == expectedPort)
            if !allowPacket {
                stateLock.unlock()
                continue
            }
            if isCallerLeg && srcPort > 0 {
                callerAudioPort = srcPort
            } else if !isCallerLeg && srcPort > 0 {
                calleeAudioPort = srcPort
            }
            let outFd = isCallerLeg ? calleeUdpFd : callerUdpFd
            let destIp = isCallerLeg ? calleeIp : callerIp
            let destPort = isCallerLeg ? calleeAudioPort : callerAudioPort
            stateLock.unlock()

            guard !isClosed, outFd >= 0, destPort > 0,
                  var destSin = NetworkInterfaceHelper.sockaddrIn(ip: destIp, port: destPort) else {
                continue
            }

            withUnsafePointer(to: &destSin) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    recvBuffer.withUnsafeBytes { rawBuf in
                        guard let base = rawBuf.baseAddress else { return }
                        _ = Darwin.sendto(outFd, base, n, 0, saPtr, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
        }
    }

    public func stop() {
        stateLock.lock()
        guard !closed else {
            stateLock.unlock()
            return
        }
        closed = true
        setupTimeoutWork?.cancel()
        setupTimeoutWork = nil
        let cSource = callerUdpSource
        let tSource = calleeUdpSource
        callerUdpSource = nil
        calleeUdpSource = nil
        let cFd = callerUdpFd
        let tFd = calleeUdpFd
        callerUdpFd = -1
        calleeUdpFd = -1
        let cSession = calleeSession
        calleeSession = nil
        stateLock.unlock()

        RelayBridge.activeLock.lock()
        if RelayBridge.activeBridges[callId] === self {
            RelayBridge.activeBridges.removeValue(forKey: callId)
        }
        RelayBridge.activeLock.unlock()

        if let cSource { cSource.cancel() } else if cFd >= 0 { Darwin.close(cFd) }
        if let tSource { tSource.cancel() } else if tFd >= 0 { Darwin.close(tFd) }
        callerSession.close()
        cSession?.close()
    }
}
