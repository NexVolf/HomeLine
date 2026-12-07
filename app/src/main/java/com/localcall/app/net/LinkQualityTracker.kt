package com.localcall.app.net

import com.localcall.app.model.DiscoveredPeer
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
import kotlin.math.roundToInt

/**
 * Computes and smooths per-peer link quality (0-4 bars):
 * - Base 4 bars
 * - RTT penalty: <40ms -> 0, 40..100ms -> -1, 100..250ms -> -2, >250ms -> -3
 * - Loss over last 10 probes: >10% -> -1, >30% -> -2 total
 * - 2 consecutive missed replies -> 0 bars (offline)
 * - EMA smoothed score + 3 s sustained hysteresis before bar changes
 * - During active calls, uses live RR loss% and jitter ms instead of idle probes
 */
class LinkQualityTracker(
    private val probeFn: suspend (ip: String, port: Int) -> Long? = { ip, port ->
        SignalingClient.probeRttMs(ip, port)
    },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val emaAlpha: Float = 0.45f,
    private val hysteresisMs: Long = 3_000L
) {
    private data class PeerScoreState(
        val outcomes: ArrayDeque<Boolean> = ArrayDeque(10),
        var consecutiveMisses: Int = 0,
        var emaRawScore: Float = 4f,
        var emaInitialized: Boolean = false,
        var displayedBars: Int = 4,
        var pendingBars: Int? = null,
        var pendingSinceMs: Long = 0L,
        var lastRttMs: Long? = null,
        var inCallOverride: Boolean = false
    )

    private val lock = Any()
    private val peerStates = HashMap<String, PeerScoreState>()
    private val activePeers = HashMap<String, Pair<String, Int>>()

    private val _peerBarsFlow = MutableStateFlow<Map<String, Int>>(emptyMap())
    val peerBarsFlow: StateFlow<Map<String, Int>> = _peerBarsFlow.asStateFlow()

    @Volatile private var isUiVisible = false
    @Volatile private var wifiConnected = false

    private var probeScope: CoroutineScope? = null
    private var probeJob: Job? = null

    fun updateEnvironment(uiVisible: Boolean, wifiConnected: Boolean, peers: Map<String, DiscoveredPeer>) {
        this.isUiVisible = uiVisible
        this.wifiConnected = wifiConnected

        synchronized(lock) {
            activePeers.clear()
            for ((uuid, peer) in peers) {
                activePeers[uuid] = peer.ip to peer.tcpPort
            }
            val offlineUuids = peerStates.keys.filter { it !in activePeers && !peerStates[it]!!.inCallOverride }
            for (uuid in offlineUuids) {
                peerStates.remove(uuid)
            }
            publishSnapshotLocked()
        }

        if (uiVisible && wifiConnected) {
            startProbeLoop()
        } else {
            stopProbeLoop()
        }
    }

    fun updatePeerList(peers: Map<String, DiscoveredPeer>) {
        synchronized(lock) {
            activePeers.clear()
            for ((uuid, peer) in peers) {
                activePeers[uuid] = peer.ip to peer.tcpPort
            }
            val offlineUuids = peerStates.keys.filter { it !in activePeers && !peerStates[it]!!.inCallOverride }
            for (uuid in offlineUuids) {
                peerStates.remove(uuid)
            }
            publishSnapshotLocked()
        }
    }

    fun getLastRttMs(peerUuid: String): Long? = synchronized(lock) {
        peerStates[peerUuid]?.lastRttMs
    }

    /**
     * Records a single probe sample for [peerUuid] at [nowMs]. Exposed cleanly for unit tests.
     */
    fun recordProbeSample(peerUuid: String, rttMs: Long?, nowMs: Long = clockMs()): Int {
        val bars = synchronized(lock) {
            val st = peerStates.getOrPut(peerUuid) { PeerScoreState() }
            if (st.inCallOverride) return@synchronized st.displayedBars

            if (st.outcomes.size >= 10) st.outcomes.removeFirst()
            if (rttMs != null) {
                st.outcomes.addLast(true)
                st.consecutiveMisses = 0
                st.lastRttMs = rttMs
            } else {
                st.outcomes.addLast(false)
                st.consecutiveMisses++
            }

            if (st.consecutiveMisses >= 2) {
                st.displayedBars = 0
                st.pendingBars = null
                st.emaRawScore = 0f
                st.emaInitialized = true
                publishSnapshotLocked()
                return@synchronized 0
            }

            val total = st.outcomes.size.coerceAtLeast(1)
            val lost = st.outcomes.count { !it }
            val lossPercent = (lost * 100f) / total
            val rawScore = scoreProbeSample(rttMs, lossPercent, st.consecutiveMisses)

            if (!st.emaInitialized) {
                st.emaInitialized = true
                st.emaRawScore = rawScore.toFloat()
                st.displayedBars = rawScore
                st.pendingBars = null
            } else {
                st.emaRawScore += emaAlpha * (rawScore.toFloat() - st.emaRawScore)
                val targetBars = st.emaRawScore.roundToInt().coerceIn(0, 4)
                applyHysteresisLocked(st, targetBars, nowMs)
            }

            publishSnapshotLocked()
            st.displayedBars
        }
        return bars
    }

    /**
     * Overrides the peer's bar count using live call Receiver Report metrics.
     */
    fun updateFromActiveCall(
        peerUuid: String,
        lossPercent: Float,
        jitterMs: Float,
        nowMs: Long = clockMs()
    ): Int {
        return synchronized(lock) {
            val st = peerStates.getOrPut(peerUuid) { PeerScoreState() }
            st.inCallOverride = true
            val rawBars = scoreCallMetrics(lossPercent, jitterMs)
            if (!st.emaInitialized) {
                st.emaInitialized = true
                st.emaRawScore = rawBars.toFloat()
                st.displayedBars = rawBars
                st.pendingBars = null
            } else {
                st.emaRawScore += emaAlpha * (rawBars.toFloat() - st.emaRawScore)
                val targetBars = st.emaRawScore.roundToInt().coerceIn(0, 4)
                applyHysteresisLocked(st, targetBars, nowMs)
            }
            publishSnapshotLocked()
            st.displayedBars
        }
    }

    fun clearActiveCall(peerUuid: String) {
        synchronized(lock) {
            peerStates[peerUuid]?.inCallOverride = false
            publishSnapshotLocked()
        }
    }

    private fun applyHysteresisLocked(st: PeerScoreState, targetBars: Int, nowMs: Long) {
        if (targetBars == st.displayedBars) {
            st.pendingBars = null
        } else if (st.pendingBars != targetBars) {
            st.pendingBars = targetBars
            st.pendingSinceMs = nowMs
        } else if (nowMs - st.pendingSinceMs >= hysteresisMs) {
            st.displayedBars = targetBars
            st.pendingBars = null
        }
    }

    private fun publishSnapshotLocked() {
        val map = HashMap<String, Int>(peerStates.size)
        for ((uuid, st) in peerStates) {
            if (uuid in activePeers || st.inCallOverride) {
                map[uuid] = st.displayedBars
            }
        }
        _peerBarsFlow.value = map
    }

    private fun startProbeLoop() {
        if (probeJob?.isActive == true) return
        val scope = probeScope?.takeIf { it.isActive }
            ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also { probeScope = it }
        probeJob = scope.launch {
            while (isActive && isUiVisible && wifiConnected) {
                val targets = synchronized(lock) {
                    activePeers.entries.map { Triple(it.key, it.value.first, it.value.second) }
                }
                for ((uuid, ip, port) in targets) {
                    if (!isActive || !isUiVisible || !wifiConnected) break
                    val alreadyInCall = synchronized(lock) { peerStates[uuid]?.inCallOverride == true }
                    if (alreadyInCall) continue
                    val rtt = runCatching { probeFn(ip, port) }.getOrNull()
                    recordProbeSample(uuid, rtt)
                }
                delay(PROBE_INTERVAL_MS)
            }
        }
    }

    private fun stopProbeLoop() {
        probeJob?.cancel()
        probeJob = null
    }

    fun stop() {
        isUiVisible = false
        stopProbeLoop()
        probeScope?.coroutineContext?.get(Job)?.cancel()
        probeScope = null
    }

    companion object {
        const val PROBE_INTERVAL_MS = 15_000L

        fun scoreProbeSample(rttMs: Long?, lossPercent: Float, consecutiveMisses: Int): Int {
            if (consecutiveMisses >= 2) return 0
            var score = 4
            if (rttMs != null) {
                score -= when {
                    rttMs < 40L -> 0
                    rttMs <= 100L -> 1
                    rttMs <= 250L -> 2
                    else -> 3
                }
            } else {
                // Single probe miss: deduct 1 bar until confirmed by second consecutive miss (-> 0)
                score -= 1
            }
            score -= when {
                lossPercent > 30f -> 2
                lossPercent > 10f -> 1
                else -> 0
            }
            return score.coerceIn(0, 4)
        }

        fun scoreCallMetrics(lossPercent: Float, jitterMs: Float): Int {
            return when {
                lossPercent > 15f || jitterMs > 120f -> 1
                lossPercent > 10f || jitterMs > 90f -> 2
                lossPercent >= 3f || jitterMs > 45f -> 3
                else -> 4
            }
        }
    }
}
