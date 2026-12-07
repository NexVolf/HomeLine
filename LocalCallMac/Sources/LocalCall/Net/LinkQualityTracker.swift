import Foundation

@MainActor
public final class LinkQualityTracker: ObservableObject {
    @Published public private(set) var peerBars: [String: Int] = [:]

    private struct PeerState {
        var outcomes: [Bool] = []
        var consecutiveMisses: Int = 0
        var emaRawScore: Float = 4.0
        var emaInitialized: Bool = false
        var displayedBars: Int = 4
        var pendingBars: Int?
        var pendingSinceMs: Int64 = 0
        var lastRttMs: Int?
        var inCallOverride: Bool = false
    }

    private let emaAlpha: Float
    private let hysteresisMs: Int64
    private let clockMs: () -> Int64
    private var states: [String: PeerState] = [:]
    private var activePeers: [String: (ip: String, port: UInt16)] = [:]

    private var isUiVisible = false
    private var isNetworkReady = false
    private var probeTimer: Timer?

    public static let probeIntervalSeconds: TimeInterval = 15.0

    public init(
        emaAlpha: Float = 0.45,
        hysteresisMs: Int64 = 3_000,
        clockMs: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000.0) }
    ) {
        self.emaAlpha = emaAlpha
        self.hysteresisMs = hysteresisMs
        self.clockMs = clockMs
    }

    public func updateEnvironment(uiVisible: Bool, networkReady: Bool, peers: [String: DiscoveredPeer]) {
        self.isUiVisible = uiVisible
        self.isNetworkReady = networkReady
        updatePeers(peers)

        if uiVisible && networkReady {
            startProbing()
        } else {
            stopProbing()
        }
    }

    public func updatePeers(_ peers: [String: DiscoveredPeer]) {
        activePeers = peers.mapValues { ($0.ip, $0.port) }
        for uuid in Array(states.keys) where activePeers[uuid] == nil && states[uuid]?.inCallOverride != true {
            states.removeValue(forKey: uuid)
        }
        publishSnapshot()
    }

    public func lastRttMs(for peerUuid: String) -> Int? {
        states[peerUuid]?.lastRttMs
    }

    @discardableResult
    public func recordProbeSample(peerUuid: String, rttMs: Int?, nowMs: Int64? = nil) -> Int {
        let now = nowMs ?? clockMs()
        var st = states[peerUuid] ?? PeerState()
        if st.inCallOverride { return st.displayedBars }

        if st.outcomes.count >= 10 {
            st.outcomes.removeFirst()
        }
        if let rttMs {
            st.outcomes.append(true)
            st.consecutiveMisses = 0
            st.lastRttMs = rttMs
        } else {
            st.outcomes.append(false)
            st.consecutiveMisses += 1
        }

        if st.consecutiveMisses >= 2 {
            st.displayedBars = 0
            st.pendingBars = nil
            st.emaRawScore = 0
            st.emaInitialized = true
            states[peerUuid] = st
            publishSnapshot()
            return 0
        }

        let total = max(st.outcomes.count, 1)
        let lost = st.outcomes.filter { !$0 }.count
        let lossPct = (Float(lost) * 100.0) / Float(total)
        let raw = Self.scoreProbeSample(rttMs: rttMs, lossPercent: lossPct, consecutiveMisses: st.consecutiveMisses)

        if !st.emaInitialized {
            st.emaInitialized = true
            st.emaRawScore = Float(raw)
            st.displayedBars = raw
            st.pendingBars = nil
        } else {
            st.emaRawScore += emaAlpha * (Float(raw) - st.emaRawScore)
            let target = min(max(Int(st.emaRawScore.rounded()), 0), 4)
            applyHysteresis(&st, targetBars: target, nowMs: now)
        }

        states[peerUuid] = st
        publishSnapshot()
        return st.displayedBars
    }

    @discardableResult
    public func updateFromActiveCall(
        peerUuid: String,
        lossPercent: Float,
        jitterMs: Float,
        nowMs: Int64? = nil
    ) -> Int {
        let now = nowMs ?? clockMs()
        var st = states[peerUuid] ?? PeerState()
        st.inCallOverride = true
        let raw = Self.scoreCallMetrics(lossPercent: lossPercent, jitterMs: jitterMs)
        if !st.emaInitialized {
            st.emaInitialized = true
            st.emaRawScore = Float(raw)
            st.displayedBars = raw
            st.pendingBars = nil
        } else {
            st.emaRawScore += emaAlpha * (Float(raw) - st.emaRawScore)
            let target = min(max(Int(st.emaRawScore.rounded()), 0), 4)
            applyHysteresis(&st, targetBars: target, nowMs: now)
        }
        states[peerUuid] = st
        publishSnapshot()
        return st.displayedBars
    }

    public func clearActiveCall(peerUuid: String) {
        if var st = states[peerUuid] {
            st.inCallOverride = false
            states[peerUuid] = st
            publishSnapshot()
        }
    }

    private func applyHysteresis(_ st: inout PeerState, targetBars: Int, nowMs: Int64) {
        if targetBars == st.displayedBars {
            st.pendingBars = nil
        } else if st.pendingBars != targetBars {
            st.pendingBars = targetBars
            st.pendingSinceMs = nowMs
        } else if nowMs - st.pendingSinceMs >= hysteresisMs {
            st.displayedBars = targetBars
            st.pendingBars = nil
        }
    }

    private func publishSnapshot() {
        var next: [String: Int] = [:]
        for (uuid, st) in states where activePeers[uuid] != nil || st.inCallOverride {
            next[uuid] = st.displayedBars
        }
        peerBars = next
    }

    private func startProbing() {
        if probeTimer != nil { return }
        probeAllOnlineOnce()
        probeTimer = Timer.scheduledTimer(withTimeInterval: Self.probeIntervalSeconds, repeats: true) { [weak self] _ in
            Task { @MainActor [weak self] in
                self?.probeAllOnlineOnce()
            }
        }
    }

    private func stopProbing() {
        probeTimer?.invalidate()
        probeTimer = nil
    }

    private func probeAllOnlineOnce() {
        guard isUiVisible && isNetworkReady else { return }
        for (uuid, endpoint) in activePeers {
            if states[uuid]?.inCallOverride == true { continue }
            SignalingClient.probeRttMs(ip: endpoint.ip, port: endpoint.port) { [weak self] rttMs in
                Task { @MainActor [weak self] in
                    guard let self, self.isUiVisible, self.activePeers[uuid] != nil else { return }
                    self.recordProbeSample(peerUuid: uuid, rttMs: rttMs)
                }
            }
        }
    }

    public static func scoreProbeSample(rttMs: Int?, lossPercent: Float, consecutiveMisses: Int) -> Int {
        if consecutiveMisses >= 2 { return 0 }
        var score = 4
        if let rttMs {
            if rttMs < 40 {
                score -= 0
            } else if rttMs <= 100 {
                score -= 1
            } else if rttMs <= 250 {
                score -= 2
            } else {
                score -= 3
            }
        } else {
            score -= 1
        }
        if lossPercent > 30 {
            score -= 2
        } else if lossPercent > 10 {
            score -= 1
        }
        return min(max(score, 0), 4)
    }

    public static func scoreCallMetrics(lossPercent: Float, jitterMs: Float) -> Int {
        if lossPercent > 15 || jitterMs > 120 { return 1 }
        if lossPercent > 10 || jitterMs > 90 { return 2 }
        if lossPercent >= 3 || jitterMs > 45 { return 3 }
        return 4
    }
}
