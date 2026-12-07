import AppKit
import Combine
import Darwin
import Foundation
import IOKit.ps
import Network

public enum DiscoveryPolicy {
    public static func heartbeatInterval(
        mode: BatteryMode,
        isPopoverOpen: Bool,
        isLowPowerMode: Bool,
        isSleeping: Bool
    ) -> TimeInterval? {
        if isSleeping {
            return nil
        }
        switch mode {
        case .fast:
            return isLowPowerMode ? 15.0 : 5.0
        case .balanced:
            if isPopoverOpen {
                return 5.0
            }
            return isLowPowerMode ? 60.0 : 30.0
        case .eco:
            if isPopoverOpen {
                return 8.0
            }
            return isLowPowerMode ? 90.0 : 60.0
        }
    }

    public static func peerStaleInterval(heartbeatInterval: TimeInterval?) -> TimeInterval {
        max((heartbeatInterval ?? 60.0) * 3.2, 70.0)
    }
}

public enum ListenerLifecycleState: Equatable {
    case stopped
    case starting
    case ready
    case retrying(attempt: Int)
    case failed(String)

    public var label: String {
        switch self {
        case .stopped: return "Stopped"
        case .starting: return "Starting"
        case .ready: return "Listening (:\(AppConstants.tcpSignalingPort))"
        case let .retrying(attempt): return "Retrying (\(attempt))"
        case let .failed(msg): return "Failed: \(msg)"
        }
    }
}

public enum BrowserLifecycleState: Equatable {
    case stopped
    case starting
    case ready
    case denied(String)
    case failed(String)

    public var label: String {
        switch self {
        case .stopped: return "Stopped"
        case .starting: return "Starting"
        case .ready: return "Browsing Bonjour"
        case let .denied(msg): return "Denied: \(msg)"
        case let .failed(msg): return "Failed: \(msg)"
        }
    }
}

/// Dedicated serial `netQueue` transport owner for `NWPathMonitor`, `NWListener` state machine,
/// `NWBrowser` state machine, and the UDP 45454 discovery socket.
private final class DiscoveryNetWorker: @unchecked Sendable {
    let netQueue = DispatchQueue(label: "com.localcall.mac.discovery", qos: .utility)

    private var pathMonitor: NWPathMonitor?
    private var pathDebounceWork: DispatchWorkItem?
    private var lastPathSignature: String = ""

    private var tcpListener: NWListener?
    private var listenerStateSnapshot: ListenerLifecycleState = .stopped
    private var listenerGeneration: UInt64 = 0
    private var listenerRetryCount: Int = 0
    private var listenerRetryWork: DispatchWorkItem?

    private var bonjourBrowser: NWBrowser?
    private var browserGeneration: UInt64 = 0

    private var udpSocketFd: Int32 = -1
    private var udpReadSource: DispatchSourceRead?

    private var currentUuid: String = ""
    private var currentName: String = ""
    private var currentColor: String? = nil
    private var running: Bool = false

    var onPathSnapshot: ((_ connected: Bool, _ interfaces: [ActiveNetworkInterface], _ primaryIp: String?, _ pathChangedAndReady: Bool) -> Void)?
    var onListenerState: ((ListenerLifecycleState) -> Void)?
    var onBrowserState: ((BrowserLifecycleState, Bool) -> Void)?
    var onBrowseResults: ((Set<NWBrowser.Result>, Set<NWBrowser.Result.Change>) -> Void)?
    var onIncomingConnection: ((NWConnection) -> Void)?
    var onUdpHeartbeat: ((_ senderIp: String, _ hb: DiscoveryHeartbeat) -> Void)?

    func start(uuid: String, name: String, color: String?) {
        netQueue.async { [weak self] in
            guard let self else { return }
            self.running = true
            self.currentUuid = uuid
            self.currentName = name
            self.currentColor = SignalingCodec.normalizeHexColor(color)
            self.startNetworkMonitorLocked()
            self.startListenerLocked()
            self.startBrowserLocked()
            self.startUdpSocketLocked()
        }
    }

    func updateIdentity(uuid: String, name: String, color: String?) {
        netQueue.async { [weak self] in
            guard let self else { return }
            self.currentUuid = uuid
            self.currentName = name
            let normColor = SignalingCodec.normalizeHexColor(color)
            self.currentColor = normColor
            guard self.running else { return }
            if let listener = self.tcpListener {
                listener.service = self.makeBonjourService(uuid: uuid, name: name, color: normColor)
            } else {
                self.startListenerLocked()
            }
        }
    }

    func stop() {
        netQueue.async { [weak self] in
            guard let self else { return }
            self.running = false
            self.lastPathSignature = ""
            self.pathDebounceWork?.cancel()
            self.pathDebounceWork = nil
            self.pathMonitor?.cancel()
            self.pathMonitor = nil
            self.stopListenerLocked()
            self.stopBrowserLocked()
            self.stopUdpSocketLocked()
        }
    }

    func sendDirectHeartbeat(_ payload: Data, to addr: sockaddr_in) {
        netQueue.async { [weak self] in
            guard let self, self.running, self.udpSocketFd >= 0 else { return }
            Self.sendUdpPayloads(payload, to: [addr], via: self.udpSocketFd)
        }
    }

    func sendDiscoveryBurst(payload: Data, knownTargets: [sockaddr_in], includeSlash24: Bool) {
        netQueue.async { [weak self] in
            guard let self, self.running, self.udpSocketFd >= 0 else { return }
            let broadcasts = NetworkInterfaceHelper.subnetBroadcastAddresses()
            let hotspots = NetworkInterfaceHelper.hotspotAndGatewayAddresses()
            Self.sendUdpPayloads(payload, to: broadcasts + hotspots + knownTargets, via: self.udpSocketFd)
            if includeSlash24 {
                let slash24 = NetworkInterfaceHelper.subnetSlash24Addresses()
                Self.sendSlash24RateLimited(payload, targets: slash24, via: self.udpSocketFd)
            }
        }
    }

    func sendGossipDirectProbes(_ hbData: Data, ips: [String]) {
        let targets = ips.compactMap { NetworkInterfaceHelper.sockaddrIn(ip: $0) }
        guard !targets.isEmpty else { return }
        netQueue.async { [weak self] in
            guard let self, self.running, self.udpSocketFd >= 0 else { return }
            Self.sendUdpPayloads(hbData, to: targets, via: self.udpSocketFd)
        }
    }

    // MARK: - NWPathMonitor (1s debounce + full recreate on change)

    private func startNetworkMonitorLocked() {
        pathMonitor?.cancel()
        let monitor = NWPathMonitor()
        monitor.pathUpdateHandler = { [weak self] path in
            self?.handlePathUpdateLocked(path)
        }
        pathMonitor = monitor
        monitor.start(queue: netQueue)
    }

    private func handlePathUpdateLocked(_ path: NWPath) {
        let connected = path.status == .satisfied &&
            (path.usesInterfaceType(.wifi) || path.usesInterfaceType(.wiredEthernet) || path.usesInterfaceType(.other))
        let ifNames = path.availableInterfaces.map(\.name).sorted().joined(separator: ",")
        let interfaces = NetworkInterfaceHelper.activeIPv4Interfaces()
        let ipSig = interfaces.map(\.id).joined(separator: ",")
        let signature = "\(connected)|\(ifNames)|\(ipSig)"
        let primaryIp = interfaces.first(where: { $0.name == "en0" })?.ip
            ?? interfaces.first(where: { $0.name.hasPrefix("en") })?.ip
            ?? interfaces.first?.ip

        onPathSnapshot?(connected, interfaces, primaryIp, false)

        guard signature != lastPathSignature else { return }
        lastPathSignature = signature

        pathDebounceWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.running else { return }
            AppLogger.shared.i("Discovery", "NWPathMonitor 1s debounced change (connected=\(connected), ips=\(ipSig)); recreating stack")
            self.stopListenerLocked()
            self.stopBrowserLocked()
            self.stopUdpSocketLocked()

            guard connected else { return }
            self.netQueue.asyncAfter(deadline: .now() + 0.2) { [weak self] in
                guard let self, self.running else { return }
                self.startListenerLocked()
                self.startBrowserLocked()
                self.startUdpSocketLocked()
                self.onPathSnapshot?(true, interfaces, primaryIp, true)
            }
        }
        pathDebounceWork = work
        netQueue.asyncAfter(deadline: .now() + 1.0, execute: work)
    }

    // MARK: - NWListener Single State Machine

    private func startListenerLocked() {
        if case .starting = listenerStateSnapshot { return }
        if case .ready = listenerStateSnapshot { return }
        guard tcpListener == nil, running else { return }

        listenerRetryWork?.cancel()
        listenerRetryWork = nil
        listenerGeneration &+= 1
        let gen = listenerGeneration

        listenerStateSnapshot = .starting
        onListenerState?(.starting)

        let tcpOpts = NWProtocolTCP.Options()
        tcpOpts.noDelay = true
        let params = NWParameters(tls: nil, tcp: tcpOpts)
        params.allowLocalEndpointReuse = true
        if let ipOpts = params.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options {
            ipOpts.version = .v4
        }

        guard let port = NWEndpoint.Port(rawValue: AppConstants.tcpSignalingPort) else {
            listenerStateSnapshot = .failed("Invalid port")
            onListenerState?(listenerStateSnapshot)
            return
        }

        let listener: NWListener
        do {
            listener = try NWListener(using: params, on: port)
        } catch {
            scheduleListenerRetryLocked(error: error)
            return
        }

        listener.service = makeBonjourService(uuid: currentUuid, name: currentName, color: currentColor)
        listener.stateUpdateHandler = { [weak self] state in
            guard let self, self.listenerGeneration == gen else { return }
            switch state {
            case .ready:
                self.listenerRetryCount = 0
                self.listenerStateSnapshot = .ready
                self.onListenerState?(.ready)
                AppLogger.shared.i("Discovery", "TCP/Bonjour NWListener ready on :\(AppConstants.tcpSignalingPort)")
            case let .waiting(err):
                AppLogger.shared.w("Discovery", "NWListener waiting: \(err.localizedDescription)")
            case let .failed(err):
                self.tcpListener = nil
                listener.cancel()
                AppLogger.shared.e("Discovery", "NWListener failed: \(err.localizedDescription)")
                self.scheduleListenerRetryLocked(error: err)
            case .cancelled:
                if self.tcpListener === listener {
                    self.tcpListener = nil
                }
            default:
                break
            }
        }
        listener.newConnectionHandler = { [weak self] connection in
            guard let self, self.listenerGeneration == gen else { return }
            self.onIncomingConnection?(connection)
        }

        tcpListener = listener
        listener.start(queue: netQueue)
    }

    private func stopListenerLocked() {
        listenerGeneration &+= 1
        listenerRetryWork?.cancel()
        listenerRetryWork = nil
        listenerRetryCount = 0
        if let listener = tcpListener {
            tcpListener = nil
            listener.stateUpdateHandler = nil
            listener.newConnectionHandler = nil
            listener.cancel()
        }
        listenerStateSnapshot = .stopped
        onListenerState?(.stopped)
    }

    private func scheduleListenerRetryLocked(error: Error) {
        let isAddrInUse: Bool
        if let nwErr = error as? NWError, case let .posix(code) = nwErr {
            isAddrInUse = (code == .EADDRINUSE)
        } else {
            isAddrInUse = error.localizedDescription.lowercased().contains("address already in use")
        }

        listenerRetryCount += 1
        if listenerRetryCount > 6 {
            listenerStateSnapshot = .failed(error.localizedDescription)
            onListenerState?(listenerStateSnapshot)
            return
        }
        let delay = isAddrInUse ? min(Double(listenerRetryCount) * 0.75, 4.0) : min(Double(listenerRetryCount) * 1.5, 6.0)
        listenerStateSnapshot = .retrying(attempt: listenerRetryCount)
        onListenerState?(listenerStateSnapshot)
        AppLogger.shared.w("Discovery", "Retrying NWListener in \(delay)s (attempt \(listenerRetryCount), addrInUse=\(isAddrInUse))")

        listenerRetryWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self, self.running else { return }
            self.listenerStateSnapshot = .stopped
            self.startListenerLocked()
        }
        listenerRetryWork = work
        netQueue.asyncAfter(deadline: .now() + delay, execute: work)
    }

    private func makeBonjourService(uuid: String, name: String, color: String?) -> NWListener.Service {
        var dict: [String: String] = [
            "uuid": uuid,
            "name": name,
            "port": String(AppConstants.tcpSignalingPort),
            "v": String(AppConstants.protocolVersion)
        ]
        if let color = SignalingCodec.normalizeHexColor(color) {
            dict["color"] = color
        }
        let txt = NWTXTRecord(dict)
        return NWListener.Service(
            name: uuid,
            type: AppConstants.bonjourServiceType,
            domain: "local.",
            txtRecord: txt
        )
    }

    // MARK: - NWBrowser Single State Machine

    private func startBrowserLocked() {
        guard bonjourBrowser == nil, running else { return }
        browserGeneration &+= 1
        let gen = browserGeneration

        onBrowserState?(.starting, false)

        let params = NWParameters.tcp
        params.includePeerToPeer = true
        let descriptor = NWBrowser.Descriptor.bonjourWithTXTRecord(
            type: AppConstants.bonjourServiceType,
            domain: "local."
        )
        let browser = NWBrowser(for: descriptor, using: params)
        browser.stateUpdateHandler = { [weak self] state in
            guard let self, self.browserGeneration == gen else { return }
            switch state {
            case .ready:
                self.onBrowserState?(.ready, false)
            case let .waiting(err):
                if Self.isPolicyDeniedError(err) {
                    self.onBrowserState?(.denied("Local Network permission denied"), true)
                } else {
                    self.onBrowserState?(.failed(err.localizedDescription), false)
                }
            case let .failed(err):
                self.bonjourBrowser = nil
                browser.cancel()
                if Self.isPolicyDeniedError(err) {
                    self.onBrowserState?(.denied("Local Network permission denied"), true)
                } else {
                    self.onBrowserState?(.failed(err.localizedDescription), false)
                }
            case .cancelled:
                if self.bonjourBrowser === browser {
                    self.bonjourBrowser = nil
                }
            default:
                break
            }
        }
        browser.browseResultsChangedHandler = { [weak self] results, changes in
            guard let self, self.browserGeneration == gen else { return }
            self.onBrowseResults?(results, changes)
        }
        bonjourBrowser = browser
        browser.start(queue: netQueue)
    }

    private func stopBrowserLocked() {
        browserGeneration &+= 1
        if let browser = bonjourBrowser {
            bonjourBrowser = nil
            browser.stateUpdateHandler = nil
            browser.browseResultsChangedHandler = nil
            browser.cancel()
        }
        onBrowserState?(.stopped, false)
    }

    private static func isPolicyDeniedError(_ err: NWError) -> Bool {
        if case let .dns(dnsErr) = err, dnsErr == -65570 {
            return true
        }
        return err.localizedDescription.contains("-65570") || err.localizedDescription.lowercased().contains("policy")
    }

    // MARK: - UDP Discovery Socket (Port 45454)

    private func startUdpSocketLocked() {
        guard udpSocketFd < 0, running else { return }

        let fd = Darwin.socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else {
            AppLogger.shared.e("Discovery", "Failed creating UDP discovery socket errno=\(errno)")
            return
        }

        var yes: Int32 = 1
        _ = setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        _ = setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, socklen_t(MemoryLayout<Int32>.size))
        _ = setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, socklen_t(MemoryLayout<Int32>.size))
        _ = fcntl(fd, F_SETFL, O_NONBLOCK)

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = AppConstants.udpDiscoveryPort.bigEndian
        addr.sin_addr = in_addr(s_addr: INADDR_ANY)

        let bindOk = withUnsafePointer(to: &addr) { ptr -> Bool in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                Darwin.bind(fd, saPtr, socklen_t(MemoryLayout<sockaddr_in>.size)) == 0
            }
        }
        guard bindOk else {
            AppLogger.shared.e("Discovery", "Failed binding UDP discovery port \(AppConstants.udpDiscoveryPort) errno=\(errno)")
            Darwin.close(fd)
            return
        }

        udpSocketFd = fd
        let source = DispatchSource.makeReadSource(fileDescriptor: fd, queue: netQueue)
        source.setEventHandler { [weak self] in
            self?.drainUdpPacketsLocked(fd: fd)
        }
        source.setCancelHandler {
            Darwin.close(fd)
        }
        udpReadSource = source
        source.resume()
    }

    private func stopUdpSocketLocked() {
        if let src = udpReadSource {
            udpReadSource = nil
            udpSocketFd = -1
            src.cancel()
        } else if udpSocketFd >= 0 {
            let fd = udpSocketFd
            udpSocketFd = -1
            Darwin.close(fd)
        }
    }

    private func drainUdpPacketsLocked(fd: Int32) {
        var buffer = [UInt8](repeating: 0, count: 2048)
        while running {
            var senderAddr = sockaddr_in()
            var senderLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let bytesRead = withUnsafeMutablePointer(to: &senderAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    buffer.withUnsafeMutableBytes { rawBuf in
                        recvfrom(fd, rawBuf.baseAddress, rawBuf.count, 0, saPtr, &senderLen)
                    }
                }
            }
            if bytesRead <= 0 { break }

            let senderIp = withUnsafePointer(to: &senderAddr) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    NetworkInterfaceHelper.ipv4String(from: saPtr)
                }
            }
            guard let senderIp else { continue }
            let data = Data(buffer.prefix(bytesRead))
            guard let hb = SignalingCodec.decodeDiscoveryHeartbeat(data) else { continue }
            onUdpHeartbeat?(senderIp, hb)
        }
    }

    private static func sendUdpPayloads(_ payload: Data, to targets: [sockaddr_in], via fd: Int32) {
        guard fd >= 0 else { return }
        for var dest in targets {
            withUnsafePointer(to: &dest) { ptr in
                ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) { saPtr in
                    payload.withUnsafeBytes { rawBuf in
                        guard let base = rawBuf.baseAddress else { return }
                        _ = Darwin.sendto(fd, base, payload.count, 0, saPtr, socklen_t(MemoryLayout<sockaddr_in>.size))
                    }
                }
            }
        }
    }

    private static func sendSlash24RateLimited(_ payload: Data, targets: [sockaddr_in], via fd: Int32) {
        let batchSize = 32
        for idx in stride(from: 0, to: targets.count, by: batchSize) {
            let end = min(idx + batchSize, targets.count)
            sendUdpPayloads(payload, to: Array(targets[idx..<end]), via: fd)
            if end < targets.count {
                usleep(4_000)
            }
        }
    }
}

@MainActor
public final class DiscoveryManager: ObservableObject {
    @Published public private(set) var onlinePeers: [String: DiscoveredPeer] = [:]
    @Published public private(set) var isLocalNetworkReady: Bool = false
    @Published public private(set) var localIpAddress: String?
    @Published public private(set) var activeInterfaces: [ActiveNetworkInterface] = []
    @Published public private(set) var listenerState: ListenerLifecycleState = .stopped
    @Published public private(set) var browserState: BrowserLifecycleState = .stopped
    @Published public private(set) var localNetworkPermissionDenied: Bool = false

    public var onIncomingInvite: ((SignalingSession, SignalingMessage) -> Void)?
    public var onNetworkLostDuringCall: (() -> Void)?
    public var onSystemWillSleep: (() -> Void)?

    private let settingsStore: SettingsStore
    private let localStore: LocalStore
    private let worker = DiscoveryNetWorker()
    private let bonjourResolver = BonjourIPv4Resolver()

    private var heartbeatTimer: Timer?
    private var pruneTimer: Timer?
    private var gossipTimer: Timer?
    private var gossipDebounceWork: DispatchWorkItem?
    private var cancellables = Set<AnyCancellable>()
    private var workspaceObservers: [NSObjectProtocol] = []
    private var processObservers: [NSObjectProtocol] = []

    private var isStarted = false
    private var isUiVisible = false
    private var isSleeping = false
    private var currentHeartbeatInterval: TimeInterval? = 30.0
    private var lastSlash24ProbeAt = Date.distantPast
    private var gossipTimestamps: [String: Int64] = [:]
    private var resolvingBonjourKeys = Set<String>()

    public init(settingsStore: SettingsStore, localStore: LocalStore) {
        self.settingsStore = settingsStore
        self.localStore = localStore
        wireWorkerCallbacks()
    }

    private func wireWorkerCallbacks() {
        worker.onPathSnapshot = { [weak self] connected, interfaces, primaryIp, recreatedAndReady in
            Task { @MainActor [weak self] in
                guard let self else { return }
                let wasConnected = self.isLocalNetworkReady
                self.isLocalNetworkReady = connected
                self.activeInterfaces = interfaces
                self.localIpAddress = primaryIp
                if !connected && wasConnected {
                    self.onNetworkLostDuringCall?()
                }
                if recreatedAndReady && self.isStarted {
                    self.runDiscoveryLadder(includeSlash24Probe: true)
                }
            }
        }
        worker.onListenerState = { [weak self] state in
            Task { @MainActor [weak self] in
                self?.listenerState = state
            }
        }
        worker.onBrowserState = { [weak self] state, denied in
            Task { @MainActor [weak self] in
                self?.browserState = state
                self?.localNetworkPermissionDenied = denied
            }
        }
        worker.onBrowseResults = { [weak self] results, changes in
            Task { @MainActor [weak self] in
                self?.handleBrowseChanges(results: results, changes: changes)
            }
        }
        worker.onIncomingConnection = { [weak self] connection in
            Task { @MainActor [weak self] in
                self?.handleIncomingTcpConnection(connection)
            }
        }
        worker.onUdpHeartbeat = { [weak self] senderIp, hb in
            Task { @MainActor [weak self] in
                guard let self, hb.uuid != self.settingsStore.deviceUUID else { return }
                self.upsertPeer(
                    uuid: hb.uuid,
                    name: hb.name,
                    ip: senderIp,
                    port: hb.port,
                    source: .udp,
                    protocolVersion: hb.version,
                    bridgeUuid: nil,
                    avatarColor: hb.color,
                    rssiDbm: hb.rssi
                )
            }
        }
    }

    public func start() {
        guard !isStarted else { return }
        isStarted = true

        observeSettingsAndPower()
        refreshLocalInterfacesAsync()
        worker.start(uuid: settingsStore.deviceUUID, name: settingsStore.displayName, color: settingsStore.avatarColor)

        restartHeartbeatTimer(immediateSend: false)
        startPruneTimer()
        startGossipTimer()
    }

    public func stop() {
        guard isStarted else { return }
        isStarted = false

        heartbeatTimer?.invalidate()
        heartbeatTimer = nil
        pruneTimer?.invalidate()
        pruneTimer = nil
        gossipTimer?.invalidate()
        gossipTimer = nil
        gossipDebounceWork?.cancel()
        gossipDebounceWork = nil
        resolvingBonjourKeys.removeAll()

        for token in workspaceObservers {
            NSWorkspace.shared.notificationCenter.removeObserver(token)
        }
        workspaceObservers.removeAll()
        for token in processObservers {
            NotificationCenter.default.removeObserver(token)
        }
        processObservers.removeAll()
        cancellables.removeAll()

        worker.stop()
    }

    public func seedCachedPeersAndProbe() {
        guard isStarted else { return }
        runDiscoveryLadder(includeSlash24Probe: false)
        probeCachedOfflinePeers()
    }

    public func setUiVisible(_ visible: Bool) {
        guard isUiVisible != visible else { return }
        isUiVisible = visible
        restartHeartbeatTimer(immediateSend: visible)
        if visible {
            triggerManualRefresh()
        }
    }

    public func triggerManualRefresh() {
        refreshLocalInterfacesAsync()
        worker.updateIdentity(uuid: settingsStore.deviceUUID, name: settingsStore.displayName, color: settingsStore.avatarColor)
        runDiscoveryLadder(includeSlash24Probe: true)
    }

    public func onIdentityOrSettingsChanged() {
        refreshLocalInterfacesAsync()
        worker.updateIdentity(uuid: settingsStore.deviceUUID, name: settingsStore.displayName, color: settingsStore.avatarColor)
        restartHeartbeatTimer(immediateSend: true)
    }

    public func sendDirectHeartbeat(to ip: String) {
        guard isStarted, let addr = NetworkInterfaceHelper.sockaddrIn(ip: ip) else { return }
        let tsMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        guard let payload = SignalingCodec.encodeDiscoveryHeartbeat(
            uuid: settingsStore.deviceUUID,
            name: settingsStore.displayName,
            port: AppConstants.tcpSignalingPort,
            ts: tsMs,
            rssi: NetworkInterfaceHelper.currentWifiRssiDbm(),
            color: settingsStore.avatarColor
        ) else { return }
        worker.sendDirectHeartbeat(payload, to: addr)
    }

    public func peer(for uuid: String) -> DiscoveredPeer? {
        onlinePeers[uuid]
    }

    nonisolated public static func isRunningOnBattery() -> Bool {
        guard let snapshot = IOPSCopyPowerSourcesInfo()?.takeRetainedValue(),
              let type = IOPSGetProvidingPowerSourceType(snapshot)?.takeRetainedValue() as String? else {
            return false
        }
        return type == kIOPSBatteryPowerValue
    }

    public func findRelayCandidate(excluding targetUuid: String) -> DiscoveredPeer? {
        if let target = onlinePeers[targetUuid],
           let bridgeId = target.bridgeUuid,
           bridgeId != targetUuid,
           let bridge = onlinePeers[bridgeId],
           bridge.source != .gossip && bridge.source != .cache {
            return bridge
        }
        return onlinePeers.values.first {
            $0.uuid != targetUuid && ($0.source == .bonjour || $0.source == .udp)
        }
    }

    private func refreshLocalInterfacesAsync() {
        worker.netQueue.async { [weak self] in
            let interfaces = NetworkInterfaceHelper.activeIPv4Interfaces()
            let primary = interfaces.first(where: { $0.name == "en0" })?.ip
                ?? interfaces.first(where: { $0.name.hasPrefix("en") })?.ip
                ?? interfaces.first?.ip
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.activeInterfaces = interfaces
                self.localIpAddress = primary
            }
        }
    }

    private func observeSettingsAndPower() {
        settingsStore.$displayName
            .dropFirst()
            .debounce(for: .milliseconds(350), scheduler: RunLoop.main)
            .sink { [weak self] _ in
                guard let self else { return }
                self.worker.updateIdentity(
                    uuid: self.settingsStore.deviceUUID,
                    name: self.settingsStore.displayName,
                    color: self.settingsStore.avatarColor
                )
                self.runDiscoveryLadder(includeSlash24Probe: false)
            }
            .store(in: &cancellables)

        settingsStore.$avatarColor
            .dropFirst()
            .sink { [weak self] _ in
                guard let self else { return }
                self.worker.updateIdentity(
                    uuid: self.settingsStore.deviceUUID,
                    name: self.settingsStore.displayName,
                    color: self.settingsStore.avatarColor
                )
                self.runDiscoveryLadder(includeSlash24Probe: false)
            }
            .store(in: &cancellables)

        settingsStore.$batteryMode
            .dropFirst()
            .sink { [weak self] _ in
                self?.restartHeartbeatTimer(immediateSend: true)
            }
            .store(in: &cancellables)

        let pToken = NotificationCenter.default.addObserver(
            forName: Notification.Name.NSProcessInfoPowerStateDidChange,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.restartHeartbeatTimer(immediateSend: false)
            }
        }
        processObservers.append(pToken)

        let wsCenter = NSWorkspace.shared.notificationCenter
        let sleepToken = wsCenter.addObserver(
            forName: NSWorkspace.willSleepNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.isSleeping = true
                self.restartHeartbeatTimer(immediateSend: false)
                self.onSystemWillSleep?()
            }
        }
        let wakeToken = wsCenter.addObserver(
            forName: NSWorkspace.didWakeNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.isSleeping = false
                self?.triggerManualRefresh()
                self?.restartHeartbeatTimer(immediateSend: true)
            }
        }
        workspaceObservers.append(contentsOf: [sleepToken, wakeToken])
    }

    // MARK: - Signaling Server Incoming Connections

    private func handleIncomingTcpConnection(_ connection: NWConnection) {
        let session = SignalingSession(connection: connection)
        let myUuid = settingsStore.deviceUUID
        let myName = settingsStore.displayName
        let myColor = settingsStore.avatarColor
        AppLogger.shared.i("Signaling", "Accepted incoming TCP connection from \(session.remoteIp):\(session.remotePort)")

        session.onMessage = { [weak self, weak session] message in
            guard let self, let session else { return }
            switch message {
            case let .whoami(version):
                session.cancelHandshakeTimeout()
                let replyVersion = version <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
                session.send(.iam(
                    uuid: myUuid,
                    name: myName,
                    port: AppConstants.tcpSignalingPort,
                    version: replyVersion
                )) { _ in
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                        session.close()
                    }
                }

            case let .ping(callId, version, ts):
                session.cancelHandshakeTimeout()
                let replyVersion = version <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
                session.send(.pong(callId: callId, version: replyVersion, ts: ts)) { _ in
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                        session.close()
                    }
                }

            case let .hello(peerUuid, peerName, peerColor, version):
                session.cancelHandshakeTimeout()
                let replyVersion = version <= 1 ? AppConstants.protocolVersionV1 : AppConstants.protocolVersion
                let senderIp = session.remoteIp
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.localStore.updateAvatarColor(uuid: peerUuid, color: peerColor)
                    if var existing = self.onlinePeers[peerUuid] {
                        if let norm = SignalingCodec.normalizeHexColor(peerColor) {
                            existing.avatarColor = norm
                        }
                        if !peerName.isEmpty {
                            existing.name = peerName
                        }
                        self.onlinePeers[peerUuid] = existing
                    } else if !senderIp.isEmpty {
                        self.upsertPeer(
                            uuid: peerUuid,
                            name: peerName,
                            ip: senderIp,
                            port: AppConstants.tcpSignalingPort,
                            source: .udp,
                            protocolVersion: replyVersion,
                            bridgeUuid: nil,
                            avatarColor: peerColor
                        )
                    }
                }
                session.send(.hello(uuid: myUuid, name: myName, color: myColor, version: replyVersion)) { _ in
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                        session.close()
                    }
                }

            case let .peers(hop, list, _):
                session.cancelHandshakeTimeout()
                let senderIp = session.remoteIp
                Task { @MainActor [weak self] in
                    self?.handleGossipReceived(list: list, hop: hop, senderIp: senderIp)
                }
                DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.2) {
                    session.close()
                }

            case let .invite(peerUuid, peerName, peerAudioPort, callId, _, via, targetUuid, _, _, version):
                session.cancelHandshakeTimeout()
                session.onMessage = nil
                AppLogger.shared.i(
                    "Signaling",
                    "Received INVITE callId=\(callId) from \(peerName) (\(peerUuid)) @ \(session.remoteIp) audioPort=\(peerAudioPort) v=\(version) via=\(via ?? "direct")"
                )
                if let via, !via.isEmpty, via == myUuid, let targetUuid, !targetUuid.isEmpty, targetUuid != myUuid {
                    Task { @MainActor [weak self] in
                        guard let self else {
                            session.close()
                            return
                        }
                        if let resolved = self.resolveTargetForRelay(uuid: targetUuid) {
                            RelayBridge.startBridge(
                                callId: callId,
                                callerSession: session,
                                callerIp: session.remoteIp,
                                invite: message,
                                targetIp: resolved.ip,
                                targetPort: resolved.port
                            )
                        } else {
                            session.send(.reject(callId: callId, version: version))
                            DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                                session.close()
                            }
                        }
                    }
                } else {
                    Task { @MainActor [weak self] in
                        self?.onIncomingInvite?(session, message)
                    }
                }

            default:
                AppLogger.shared.w("Signaling", "Unexpected pre-call message from \(session.remoteIp): closing session")
                session.close()
            }
        }
        session.armHandshakeTimeout(seconds: 8.0)
        session.startAcceptedConnection()
    }

    private func resolveTargetForRelay(uuid: String) -> (ip: String, port: UInt16)? {
        if let peer = onlinePeers[uuid], !peer.ip.isEmpty {
            return (peer.ip, peer.port)
        }
        if let fallback = localStore.resolveEndpoint(uuid: uuid) {
            return (fallback.ip, fallback.port)
        }
        return nil
    }

    // MARK: - Bonjour Results Resolution

    private func handleBrowseChanges(results: Set<NWBrowser.Result>, changes: Set<NWBrowser.Result.Change>) {
        for change in changes {
            if case let .removed(result) = change {
                if case let .service(name, _, _, _) = result.endpoint {
                    onlinePeers.removeValue(forKey: name)
                }
            }
        }

        for result in results {
            guard case let .service(serviceName, serviceType, serviceDomain, _) = result.endpoint else { continue }

            var txtUuid = serviceName
            var txtName = serviceName
            var txtPort = AppConstants.tcpSignalingPort
            var txtVersion = AppConstants.protocolVersionV1
            var txtColor: String? = nil

            if case let .bonjour(record) = result.metadata {
                if let u = record["uuid"], !u.isEmpty { txtUuid = u }
                if let n = record["name"], !n.isEmpty { txtName = n }
                if let pStr = record["port"], let p = UInt16(pStr), p > 0 { txtPort = p }
                if let vStr = record["v"], let v = Int(vStr), v >= 1 { txtVersion = v }
                if let cStr = record["color"] { txtColor = SignalingCodec.normalizeHexColor(cStr) }
            }

            guard txtUuid != settingsStore.deviceUUID else { continue }
            guard txtVersion == 1 || txtVersion == 2 else { continue }

            if let existing = onlinePeers[txtUuid],
               existing.source == .bonjour,
               Date().timeIntervalSince(existing.lastSeenAt) < 10.0 {
                continue
            }

            let resolveKey = "\(serviceName)|\(serviceType)|\(serviceDomain)"
            guard !resolvingBonjourKeys.contains(resolveKey) else { continue }
            resolvingBonjourKeys.insert(resolveKey)

            bonjourResolver.resolve(name: serviceName, type: serviceType, domain: serviceDomain) { [weak self] ip, resolvedPort in
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.resolvingBonjourKeys.remove(resolveKey)
                    guard let ip else { return }
                    let finalPort = resolvedPort ?? txtPort
                    self.upsertPeer(
                        uuid: txtUuid,
                        name: txtName,
                        ip: ip,
                        port: finalPort,
                        source: .bonjour,
                        protocolVersion: txtVersion,
                        bridgeUuid: nil,
                        avatarColor: txtColor
                    )
                }
            }
        }
    }

    // MARK: - 6-Stage Parallel Discovery Ladder

    private func runDiscoveryLadder(includeSlash24Probe: Bool) {
        guard isStarted else { return }
        let tsMs = Int64(Date().timeIntervalSince1970 * 1000.0)
        guard let payload = SignalingCodec.encodeDiscoveryHeartbeat(
            uuid: settingsStore.deviceUUID,
            name: settingsStore.displayName,
            port: AppConstants.tcpSignalingPort,
            ts: tsMs,
            rssi: NetworkInterfaceHelper.currentWifiRssiDbm(),
            color: settingsStore.avatarColor
        ) else { return }

        let now = Date()
        let shouldRunSlash24 = includeSlash24Probe &&
            (onlinePeers.isEmpty || now.timeIntervalSince(lastSlash24ProbeAt) >= 8.0)
        if shouldRunSlash24 {
            lastSlash24ProbeAt = now
        }

        var knownTargets = [sockaddr_in]()
        var seenKnown = Set<UInt32>()
        for cached in localStore.cachedPeerList() where cached.uuid != settingsStore.deviceUUID {
            if let sin = NetworkInterfaceHelper.sockaddrIn(ip: cached.ip), !seenKnown.contains(sin.sin_addr.s_addr) {
                seenKnown.insert(sin.sin_addr.s_addr)
                knownTargets.append(sin)
            }
        }
        for saved in localStore.savedContacts where saved.uuid != settingsStore.deviceUUID && !saved.lastKnownIp.isEmpty {
            if let sin = NetworkInterfaceHelper.sockaddrIn(ip: saved.lastKnownIp), !seenKnown.contains(sin.sin_addr.s_addr) {
                seenKnown.insert(sin.sin_addr.s_addr)
                knownTargets.append(sin)
            }
        }

        worker.sendDiscoveryBurst(payload: payload, knownTargets: knownTargets, includeSlash24: shouldRunSlash24)

        if includeSlash24Probe {
            probeCachedOfflinePeers()
        }
        if !onlinePeers.isEmpty {
            scheduleGossipFlush(delay: 0.4)
        }
    }

    private func probeCachedOfflinePeers() {
        let localIps = Set(activeInterfaces.map(\.ip))
        var probedIps = Set<String>()

        for saved in localStore.savedContacts where saved.uuid != settingsStore.deviceUUID && !saved.lastKnownIp.isEmpty {
            if onlinePeers[saved.uuid] != nil || localIps.contains(saved.lastKnownIp) || probedIps.contains(saved.lastKnownIp) {
                continue
            }
            probedIps.insert(saved.lastKnownIp)
            let fallbackPort = saved.lastKnownPort > 0 ? saved.lastKnownPort : AppConstants.tcpSignalingPort
            SignalingClient.probePeerWithVersion(ip: saved.lastKnownIp, port: fallbackPort) { [weak self] payload, ver in
                guard let payload, let resolvedUuid = payload.uuid else { return }
                Task { @MainActor [weak self] in
                    guard let self, resolvedUuid != self.settingsStore.deviceUUID else { return }
                    self.upsertPeer(
                        uuid: resolvedUuid,
                        name: payload.name,
                        ip: payload.ip,
                        port: payload.port,
                        source: .cache,
                        protocolVersion: ver,
                        bridgeUuid: nil
                    )
                }
            }
        }

        for cached in localStore.cachedPeerList() where cached.uuid != settingsStore.deviceUUID && !cached.ip.isEmpty {
            if onlinePeers[cached.uuid] != nil || localIps.contains(cached.ip) || probedIps.contains(cached.ip) {
                continue
            }
            probedIps.insert(cached.ip)
            let fallbackPort = cached.port > 0 ? cached.port : AppConstants.tcpSignalingPort
            SignalingClient.probePeerWithVersion(ip: cached.ip, port: fallbackPort) { [weak self] payload, ver in
                guard let payload, let resolvedUuid = payload.uuid else { return }
                Task { @MainActor [weak self] in
                    guard let self, resolvedUuid != self.settingsStore.deviceUUID else { return }
                    self.upsertPeer(
                        uuid: resolvedUuid,
                        name: payload.name,
                        ip: payload.ip,
                        port: payload.port,
                        source: .cache,
                        protocolVersion: ver,
                        bridgeUuid: nil
                    )
                }
            }
        }
    }

    // MARK: - Stage 5: PEERS Gossip Protocol

    private func startGossipTimer() {
        gossipTimer?.invalidate()
        gossipTimer = Timer.scheduledTimer(withTimeInterval: AppConstants.gossipIntervalSeconds, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.sendGossipToAllPeers(hop: 1)
            }
        }
    }

    private func scheduleGossipFlush(delay: TimeInterval = 1.2) {
        gossipDebounceWork?.cancel()
        let work = DispatchWorkItem { [weak self] in
            Task { @MainActor [weak self] in
                self?.sendGossipToAllPeers(hop: 1)
            }
        }
        gossipDebounceWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
    }

    private func sendGossipToAllPeers(hop: Int) {
        guard isStarted, hop <= AppConstants.maxGossipHop else { return }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)

        var entries: [GossipPeerEntry] = []
        let localIps = activeInterfaces.map(\.ip)
        if !localIps.isEmpty {
            entries.append(
                GossipPeerEntry(
                    uuid: settingsStore.deviceUUID,
                    name: settingsStore.displayName,
                    ips: localIps,
                    port: AppConstants.tcpSignalingPort,
                    ts: nowMs
                )
            )
        }
        for peer in onlinePeers.values {
            entries.append(
                GossipPeerEntry(
                    uuid: peer.uuid,
                    name: peer.name,
                    ips: peer.allIps,
                    port: peer.port,
                    ts: gossipTimestamps[peer.uuid] ?? Int64(peer.lastSeenAt.timeIntervalSince1970 * 1000)
                )
            )
        }
        guard !entries.isEmpty else { return }

        let message = SignalingMessage.peers(hop: hop, list: entries, version: AppConstants.protocolVersion)
        let directPeers = onlinePeers.values.filter { $0.source != .gossip }
        for peer in directPeers {
            SignalingClient.connect(ip: peer.ip, port: peer.port, timeoutSeconds: 2.0) { session in
                guard let session else { return }
                session.send(message) { _ in
                    DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                        session.close()
                    }
                }
            }
        }
    }

    private func handleGossipReceived(list: [GossipPeerEntry], hop: Int, senderIp: String) {
        guard hop >= 1 && hop <= AppConstants.maxGossipHop else { return }

        let now = Date()
        let senderPeer = onlinePeers.values.first { $0.ip == senderIp || $0.allIps.contains(senderIp) }
        var forwardCandidates: [GossipPeerEntry] = []

        for entry in list where entry.uuid != settingsStore.deviceUUID && !entry.ips.isEmpty {
            let previousTs = gossipTimestamps[entry.uuid] ?? 0
            if entry.ts < previousTs {
                continue
            }
            gossipTimestamps[entry.uuid] = entry.ts
            if entry.ts > previousTs {
                forwardCandidates.append(entry)
            }

            let existing = onlinePeers[entry.uuid]
            guard let primaryIp = entry.ips.first else { continue }
            let isDirectExisting = existing != nil && (existing?.source == .bonjour || existing?.source == .udp)
            let targetIp = (isDirectExisting ? existing?.ip : nil) ?? primaryIp
            let targetSource = (isDirectExisting ? existing?.source : nil) ?? .gossip

            upsertPeer(
                uuid: entry.uuid,
                name: entry.name,
                ip: targetIp,
                port: entry.port,
                source: targetSource,
                protocolVersion: max(existing?.protocolVersion ?? AppConstants.protocolVersion, AppConstants.protocolVersion),
                bridgeUuid: isDirectExisting ? nil : (senderPeer?.uuid ?? existing?.bridgeUuid),
                bridgeName: isDirectExisting ? nil : (senderPeer?.name ?? existing?.bridgeName),
                additionalIps: entry.ips,
                lastSeen: now
            )

            if let hbData = SignalingCodec.encodeDiscoveryHeartbeat(
                uuid: settingsStore.deviceUUID,
                name: settingsStore.displayName,
                port: AppConstants.tcpSignalingPort
            ) {
                worker.sendGossipDirectProbes(hbData, ips: entry.ips)
            }
        }

        if hop < AppConstants.maxGossipHop && !forwardCandidates.isEmpty {
            let nextMessage = SignalingMessage.peers(hop: hop + 1, list: forwardCandidates, version: AppConstants.protocolVersion)
            let directPeers = onlinePeers.values.filter {
                $0.source != .gossip && $0.ip != senderIp
            }
            for peer in directPeers {
                SignalingClient.connect(ip: peer.ip, port: peer.port, timeoutSeconds: 2.0) { session in
                    guard let session else { return }
                    session.send(nextMessage) { _ in
                        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 0.15) {
                            session.close()
                        }
                    }
                }
            }
        }
    }

    // MARK: - Peer Table Maintenance

    private func restartHeartbeatTimer(immediateSend: Bool) {
        heartbeatTimer?.invalidate()
        heartbeatTimer = nil

        let interval = DiscoveryPolicy.heartbeatInterval(
            mode: settingsStore.batteryMode,
            isPopoverOpen: isUiVisible,
            isLowPowerMode: ProcessInfo.processInfo.isLowPowerModeEnabled,
            isSleeping: isSleeping
        )
        currentHeartbeatInterval = interval

        guard let interval else { return }
        heartbeatTimer = Timer.scheduledTimer(withTimeInterval: interval, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                guard let self else { return }
                let needSlash24 = self.isUiVisible && self.onlinePeers.isEmpty
                self.runDiscoveryLadder(includeSlash24Probe: needSlash24)
            }
        }
        if immediateSend {
            runDiscoveryLadder(includeSlash24Probe: false)
        }
    }

    private func startPruneTimer() {
        pruneTimer?.invalidate()
        pruneTimer = Timer.scheduledTimer(withTimeInterval: 15.0, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.pruneStalePeers()
            }
        }
    }

    private func pruneStalePeers() {
        let normalStale = DiscoveryPolicy.peerStaleInterval(heartbeatInterval: currentHeartbeatInterval)
        let now = Date()
        for (uuid, peer) in onlinePeers {
            let maxAge = peer.source == .gossip ? AppConstants.gossipExpirySeconds : normalStale
            if now.timeIntervalSince(peer.lastSeenAt) > maxAge {
                onlinePeers.removeValue(forKey: uuid)
            }
        }
    }

    private func upsertPeer(
        uuid: String,
        name: String,
        ip: String,
        port: UInt16,
        source: DiscoverySource,
        protocolVersion: Int,
        bridgeUuid: String?,
        bridgeName: String? = nil,
        additionalIps: [String] = [],
        lastSeen: Date = Date(),
        avatarColor: String? = nil,
        rssiDbm: Int? = nil
    ) {
        guard !uuid.isEmpty, !ip.isEmpty else { return }
        let existing = onlinePeers[uuid]
        let isNew = existing == nil

        var mergedIps = existing?.allIps ?? []
        for candidate in [ip] + additionalIps where !candidate.isEmpty && !mergedIps.contains(candidate) {
            mergedIps.append(candidate)
        }

        let resolvedSource: DiscoverySource
        let resolvedIp: String
        let resolvedBridge: String?
        let resolvedBridgeName: String?
        if source == .bonjour || source == .udp {
            resolvedSource = source
            resolvedIp = ip
            resolvedBridge = nil
            resolvedBridgeName = nil
        } else if let existing, existing.source == .bonjour || existing.source == .udp {
            resolvedSource = existing.source
            resolvedIp = existing.ip
            resolvedBridge = nil
            resolvedBridgeName = nil
        } else {
            resolvedSource = source
            resolvedIp = ip
            resolvedBridge = bridgeUuid ?? existing?.bridgeUuid
            resolvedBridgeName = bridgeName ?? existing?.bridgeName
        }

        let resolvedName = name.isEmpty ? (existing?.name ?? "Unknown") : name
        let resolvedColor = SignalingCodec.normalizeHexColor(avatarColor) ?? existing?.avatarColor
        let resolvedRssi = rssiDbm ?? existing?.rssiDbm
        let isHotspot = NetworkInterfaceHelper.isHotspotIP(resolvedIp) ||
            mergedIps.contains(where: { NetworkInterfaceHelper.isHotspotIP($0) }) ||
            activeInterfaces.contains(where: { $0.isHotspot && sameSlash24($0.ip, resolvedIp) })

        let peer = DiscoveredPeer(
            uuid: uuid,
            name: resolvedName,
            ip: resolvedIp,
            port: port > 0 ? port : (existing?.port ?? AppConstants.tcpSignalingPort),
            lastSeenAt: lastSeen,
            source: resolvedSource,
            allIps: mergedIps,
            protocolVersion: max(protocolVersion, existing?.protocolVersion ?? AppConstants.protocolVersionV1),
            bridgeUuid: resolvedBridge,
            bridgeName: resolvedBridgeName,
            isHotspotPeer: isHotspot,
            avatarColor: resolvedColor,
            rssiDbm: resolvedRssi
        )
        onlinePeers[uuid] = peer
        localStore.cacheDiscoveredPeer(peer)

        if resolvedColor == nil && source != .gossip {
            SignalingClient.sendHello(
                ip: resolvedIp,
                port: peer.port,
                uuid: settingsStore.deviceUUID,
                name: settingsStore.displayName,
                color: settingsStore.avatarColor
            ) { [weak self] peerColor in
                guard let peerColor else { return }
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    self.localStore.updateAvatarColor(uuid: uuid, color: peerColor)
                    if var p = self.onlinePeers[uuid] {
                        p.avatarColor = peerColor
                        self.onlinePeers[uuid] = p
                    }
                }
            }
        }

        if isNew && source != .gossip {
            scheduleGossipFlush(delay: 1.0)
        }
    }

    private func sameSlash24(_ ip1: String, _ ip2: String) -> Bool {
        let p1 = ip1.split(separator: ".")
        let p2 = ip2.split(separator: ".")
        return p1.count == 4 && p2.count == 4 && p1[0] == p2[0] && p1[1] == p2[1] && p1[2] == p2[2]
    }
}
