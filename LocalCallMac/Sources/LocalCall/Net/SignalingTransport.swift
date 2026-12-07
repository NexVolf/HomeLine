import Foundation
import Network
import os

public final class SignalingSession: @unchecked Sendable {
    private static let maxBufferBytes = 65_536

    public let connection: NWConnection
    private let queue: DispatchQueue
    private var handlerLock = os_unfair_lock_s()
    private var _remoteIp: String
    private var _remotePort: UInt16
    private var receiveBuffer = Data()
    private var closed = false
    private var activeRetain: SignalingSession?
    private var handshakeTimeoutWork: DispatchWorkItem?
    private var _onMessage: ((SignalingMessage) -> Void)?
    private var _onDisconnect: (() -> Void)?

    public var remoteIp: String {
        os_unfair_lock_lock(&handlerLock)
        defer { os_unfair_lock_unlock(&handlerLock) }
        return _remoteIp
    }

    public var remotePort: UInt16 {
        os_unfair_lock_lock(&handlerLock)
        defer { os_unfair_lock_unlock(&handlerLock) }
        return _remotePort
    }

    public var onMessage: ((SignalingMessage) -> Void)? {
        get {
            os_unfair_lock_lock(&handlerLock)
            defer { os_unfair_lock_unlock(&handlerLock) }
            return _onMessage
        }
        set {
            os_unfair_lock_lock(&handlerLock)
            _onMessage = newValue
            os_unfair_lock_unlock(&handlerLock)
        }
    }

    public var onDisconnect: (() -> Void)? {
        get {
            os_unfair_lock_lock(&handlerLock)
            defer { os_unfair_lock_unlock(&handlerLock) }
            return _onDisconnect
        }
        set {
            os_unfair_lock_lock(&handlerLock)
            _onDisconnect = newValue
            os_unfair_lock_unlock(&handlerLock)
        }
    }

    public init(connection: NWConnection, queue: DispatchQueue = DispatchQueue(label: "com.localcall.mac.signaling.session", qos: .userInitiated)) {
        self.connection = connection
        self.queue = queue
        if let resolved = NetworkInterfaceHelper.normalizeIPv4Endpoint(connection.currentPath?.remoteEndpoint)
            ?? NetworkInterfaceHelper.normalizeIPv4Endpoint(connection.endpoint) {
            self._remoteIp = resolved.ip
            self._remotePort = resolved.port
        } else {
            self._remoteIp = ""
            self._remotePort = AppConstants.tcpSignalingPort
        }
    }

    deinit {
        handshakeTimeoutWork?.cancel()
        connection.stateUpdateHandler = nil
        connection.cancel()
    }

    public func armHandshakeTimeout(seconds: TimeInterval = 8.0) {
        queue.async { [weak self] in
            guard let self else { return }
            self.handshakeTimeoutWork?.cancel()
            os_unfair_lock_lock(&self.handlerLock)
            let isClosed = self.closed
            os_unfair_lock_unlock(&self.handlerLock)
            guard !isClosed else { return }
            let work = DispatchWorkItem { [weak self] in
                guard let self else { return }
                AppLogger.shared.w("Signaling", "Closing idle unauthenticated TCP session from \(self.remoteIp) after \(Int(seconds))s")
                self.close()
            }
            self.handshakeTimeoutWork = work
            self.queue.asyncAfter(deadline: .now() + seconds, execute: work)
        }
    }

    public func cancelHandshakeTimeout() {
        queue.async { [weak self] in
            self?.handshakeTimeoutWork?.cancel()
            self?.handshakeTimeoutWork = nil
        }
    }

    public func start(onReady: (() -> Void)? = nil) {
        os_unfair_lock_lock(&handlerLock)
        if !closed {
            activeRetain = self
        }
        os_unfair_lock_unlock(&handlerLock)

        queue.async { [weak self] in
            guard let self else { return }
            os_unfair_lock_lock(&self.handlerLock)
            let isClosed = self.closed
            os_unfair_lock_unlock(&self.handlerLock)
            guard !isClosed else { return }

            self.connection.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    if let resolved = NetworkInterfaceHelper.normalizeIPv4Endpoint(self.connection.currentPath?.remoteEndpoint)
                        ?? NetworkInterfaceHelper.normalizeIPv4Endpoint(self.connection.endpoint) {
                        os_unfair_lock_lock(&self.handlerLock)
                        self._remoteIp = resolved.ip
                        self._remotePort = resolved.port
                        os_unfair_lock_unlock(&self.handlerLock)
                    }
                    onReady?()
                    self.receiveLoop()
                case .failed, .cancelled:
                    self.handleClosed()
                default:
                    break
                }
            }
            self.connection.start(queue: self.queue)
        }
    }

    public func startAcceptedConnection() {
        os_unfair_lock_lock(&handlerLock)
        if let resolved = NetworkInterfaceHelper.normalizeIPv4Endpoint(connection.currentPath?.remoteEndpoint)
            ?? NetworkInterfaceHelper.normalizeIPv4Endpoint(connection.endpoint) {
            self._remoteIp = resolved.ip
            self._remotePort = resolved.port
        }
        if !closed {
            // Retain self across asynchronous NWConnection receive/state callbacks until handleClosed() or close() runs.
            self.activeRetain = self
        }
        os_unfair_lock_unlock(&handlerLock)

        queue.async { [weak self] in
            guard let self else { return }
            os_unfair_lock_lock(&self.handlerLock)
            let isClosed = self.closed
            os_unfair_lock_unlock(&self.handlerLock)
            guard !isClosed else { return }

            self.connection.stateUpdateHandler = { [weak self] state in
                guard let self else { return }
                switch state {
                case .ready:
                    if let resolved = NetworkInterfaceHelper.normalizeIPv4Endpoint(self.connection.currentPath?.remoteEndpoint)
                        ?? NetworkInterfaceHelper.normalizeIPv4Endpoint(self.connection.endpoint) {
                        os_unfair_lock_lock(&self.handlerLock)
                        self._remoteIp = resolved.ip
                        self._remotePort = resolved.port
                        os_unfair_lock_unlock(&self.handlerLock)
                    }
                case let .failed(err):
                    AppLogger.shared.w("Signaling", "Accepted TCP connection from \(self.remoteIp) failed: \(err.localizedDescription)")
                    self.handleClosed()
                case .cancelled:
                    self.handleClosed()
                default:
                    break
                }
            }
            self.connection.start(queue: self.queue)
            self.receiveLoop()
        }
    }

    public func send(_ message: SignalingMessage, completion: ((Bool) -> Void)? = nil) {
        guard let payload = SignalingCodec.encodeLine(message) else {
            completion?(false)
            return
        }
        queue.async { [weak self] in
            guard let self else {
                completion?(false)
                return
            }
            os_unfair_lock_lock(&self.handlerLock)
            let isClosed = self.closed
            os_unfair_lock_unlock(&self.handlerLock)
            guard !isClosed else {
                completion?(false)
                return
            }
            self.connection.send(content: payload, completion: .contentProcessed { error in
                completion?(error == nil)
            })
        }
    }

    public func close() {
        queue.async { [weak self] in
            guard let self else { return }
            os_unfair_lock_lock(&self.handlerLock)
            let alreadyClosed = self.closed
            self.closed = true
            self._onMessage = nil
            self._onDisconnect = nil
            self.activeRetain = nil
            os_unfair_lock_unlock(&self.handlerLock)
            self.handshakeTimeoutWork?.cancel()
            self.handshakeTimeoutWork = nil
            self.connection.stateUpdateHandler = nil
            self.connection.cancel()
            guard !alreadyClosed else { return }
        }
    }

    private func receiveLoop() {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] content, _, isComplete, error in
            guard let self else { return }
            os_unfair_lock_lock(&self.handlerLock)
            let isClosed = self.closed
            os_unfair_lock_unlock(&self.handlerLock)
            guard !isClosed else { return }

            if let data = content, !data.isEmpty {
                if self.receiveBuffer.count + data.count > Self.maxBufferBytes {
                    AppLogger.shared.w("Signaling", "Dropping oversized TCP signaling buffer from \(self.remoteIp)")
                    self.handleClosed()
                    return
                }
                self.receiveBuffer.append(data)
                self.drainLines(flushRemainder: isComplete)
            } else if isComplete {
                self.drainLines(flushRemainder: true)
            }
            if isComplete || error != nil {
                self.handleClosed()
                return
            }
            self.receiveLoop()
        }
    }

    private func drainLines(flushRemainder: Bool) {
        while let newlineIdx = receiveBuffer.firstIndex(of: 0x0A) {
            let lineData = receiveBuffer.subdata(in: 0..<newlineIdx)
            receiveBuffer.removeSubrange(0...newlineIdx)
            dispatchDecodedLine(lineData)
        }
        if flushRemainder && !receiveBuffer.isEmpty {
            let trailing = receiveBuffer
            receiveBuffer.removeAll(keepingCapacity: false)
            dispatchDecodedLine(trailing)
        }
    }

    private func dispatchDecodedLine(_ lineData: Data) {
        let trimmed = String(data: lineData, encoding: .utf8)?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        guard !trimmed.isEmpty else { return }
        if let msg = SignalingCodec.decode(line: lineData) {
            let handler = onMessage
            handler?(msg)
        } else {
            AppLogger.shared.w("Signaling", "Ignoring unparseable signaling line from \(remoteIp): \(trimmed.prefix(160))")
        }
    }

    private func handleClosed() {
        os_unfair_lock_lock(&handlerLock)
        let alreadyClosed = closed
        closed = true
        let disconnectCb = _onDisconnect
        _onMessage = nil
        _onDisconnect = nil
        activeRetain = nil
        os_unfair_lock_unlock(&handlerLock)
        guard !alreadyClosed else { return }
        handshakeTimeoutWork?.cancel()
        handshakeTimeoutWork = nil
        connection.stateUpdateHandler = nil
        connection.cancel()
        disconnectCb?()
    }
}

public enum SignalingClient {
    public static func connect(
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        timeoutSeconds: TimeInterval = AppConstants.directConnectTimeoutSeconds,
        completion: @escaping (SignalingSession?) -> Void
    ) {
        let tcpOpts = NWProtocolTCP.Options()
        tcpOpts.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcpOpts)
        if let ipOpts = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ipOpts.version = .v4
        }

        guard let nwPort = NWEndpoint.Port(rawValue: port),
              PeerQrCodec.isValidIPv4(ip) else {
            completion(nil)
            return
        }
        let connection = NWConnection(host: NWEndpoint.Host(ip), port: nwPort, using: params)
        let session = SignalingSession(connection: connection)
        let lock = NSLock()
        var settled = false

        let timeoutWork = DispatchWorkItem {
            lock.lock()
            let shouldFail = !settled
            settled = true
            lock.unlock()
            if shouldFail {
                session.close()
                completion(nil)
            }
        }
        DispatchQueue.global(qos: .userInitiated).asyncAfter(deadline: .now() + timeoutSeconds, execute: timeoutWork)

        session.onDisconnect = {
            lock.lock()
            let shouldFail = !settled
            settled = true
            lock.unlock()
            if shouldFail {
                timeoutWork.cancel()
                completion(nil)
            }
        }

        session.start {
            lock.lock()
            let shouldSucceed = !settled
            settled = true
            lock.unlock()
            if shouldSucceed {
                timeoutWork.cancel()
                session.onDisconnect = nil
                completion(session)
            } else {
                session.close()
            }
        }
    }

    public static func probePeer(
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        completion: @escaping (ManualPeerPayload?) -> Void
    ) {
        probePeerWithVersion(ip: ip, port: port) { payload, _ in
            completion(payload)
        }
    }

    public static func probePeerWithVersion(
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        completion: @escaping (ManualPeerPayload?, Int) -> Void
    ) {
        connect(ip: ip, port: port, timeoutSeconds: 2.5) { session in
            guard let session else {
                completion(nil, AppConstants.protocolVersion)
                return
            }
            let lock = NSLock()
            var finished = false
            let finishOnce: (ManualPeerPayload?, Int) -> Void = { payload, ver in
                lock.lock()
                let shouldRun = !finished
                finished = true
                lock.unlock()
                guard shouldRun else { return }
                session.close()
                completion(payload, ver)
            }
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 2.5) {
                finishOnce(nil, AppConstants.protocolVersion)
            }
            session.onMessage = { msg in
                if case let .iam(uuid, name, resolvedPort, version) = msg {
                    finishOnce(ManualPeerPayload(uuid: uuid, name: name, ip: ip, port: resolvedPort), version)
                }
            }
            session.onDisconnect = {
                finishOnce(nil, AppConstants.protocolVersion)
            }
            session.send(.whoami(version: AppConstants.protocolVersion))
        }
    }

    public static func probeRttMs(
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        timeoutSeconds: TimeInterval = 2.0,
        completion: @escaping (Int?) -> Void
    ) {
        connect(ip: ip, port: port, timeoutSeconds: timeoutSeconds) { session in
            guard let session else {
                completion(nil)
                return
            }
            let lock = NSLock()
            var finished = false
            let callId = "probe-\(UUID().uuidString.lowercased())"
            let wallTs = Int64(Date().timeIntervalSince1970 * 1000.0)
            let startNs = DispatchTime.now().uptimeNanoseconds

            let finishOnce: (Int?) -> Void = { rttMs in
                lock.lock()
                let shouldRun = !finished
                finished = true
                lock.unlock()
                guard shouldRun else { return }
                session.close()
                completion(rttMs)
            }

            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + timeoutSeconds) {
                finishOnce(nil)
            }
            session.onMessage = { msg in
                if case let .pong(cid, _, _) = msg, cid == callId {
                    let deltaMs = max(1, Int((DispatchTime.now().uptimeNanoseconds &- startNs) / 1_000_000))
                    finishOnce(deltaMs)
                }
            }
            session.onDisconnect = {
                finishOnce(nil)
            }
            session.send(.ping(callId: callId, version: AppConstants.protocolVersion, ts: wallTs))
        }
    }

    public static func sendHello(
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        uuid: String,
        name: String,
        color: String?,
        completion: ((String?) -> Void)? = nil
    ) {
        connect(ip: ip, port: port, timeoutSeconds: 2.0) { session in
            guard let session else {
                completion?(nil)
                return
            }
            let lock = NSLock()
            var finished = false
            let finishOnce: (String?) -> Void = { peerColor in
                lock.lock()
                let shouldRun = !finished
                finished = true
                lock.unlock()
                guard shouldRun else { return }
                session.close()
                completion?(peerColor)
            }
            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 2.0) {
                finishOnce(nil)
            }
            session.onMessage = { msg in
                if case let .hello(_, _, peerColor, _) = msg {
                    finishOnce(SignalingCodec.normalizeHexColor(peerColor))
                }
            }
            session.onDisconnect = {
                finishOnce(nil)
            }
            session.send(.hello(uuid: uuid, name: name, color: color, version: AppConstants.protocolVersion))
        }
    }
}
