package com.localcall.app.net

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import com.localcall.app.data.AppLogger
import com.localcall.app.model.AudioDebugStats
import com.localcall.app.model.AudioRoute
import com.localcall.app.model.CallQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class StreamRuntimeMetrics(
    val quality: CallQuality = CallQuality.GOOD,
    val packetLossPercent: Float = 0f,
    val jitterMs: Float = 0f,
    val bitrateKbps: Int = 24,
    val frameMs: Int = 20
)

data class RemoteConferenceEndpoint(
    val peerUuid: String,
    val remoteIp: String,
    val remoteAudioPort: Int,
    val isV2: Boolean,
    val codecName: String
)

class AudioStreamer(
    context: Context,
    private val onStatsUpdated: (StreamRuntimeMetrics) -> Unit,
    private val onBluetoothAvailabilityChanged: (Boolean) -> Unit,
    private val onBluetoothRouteChanged: (Boolean) -> Unit,
    private val onRouteChanged: (AudioRoute) -> Unit = {},
    private val onCellularInterruption: (paused: Boolean) -> Unit,
    private val onPermanentAudioFocusLoss: () -> Unit
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var socket: DatagramSocket? = null
    private var scope: CoroutineScope? = null
    private var callbackExecutor = Executors.newSingleThreadExecutor()

    private val isMuted = AtomicBoolean(false)
    private val isPausedBySystem = AtomicBoolean(false)
    private val isOnHold = AtomicBoolean(false)
    private val isRunning = AtomicBoolean(false)
    private val hostConferenceMode = AtomicBoolean(false)

    private var desiredRoute = AudioRoute.EARPIECE
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile private var remoteAddr: InetAddress? = null
    @Volatile private var remotePort: Int = 0
    @Volatile private var useV2Protocol: Boolean = true
    @Volatile private var activeCodecName: String = "opus"
    @Volatile private var currentMicLevel: Float = 0f
    @Volatile private var callRecorder: CallAudioRecorder? = null

    private val txPackets = AtomicLong(0L)
    private val rxPackets = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)
    private val rxBytes = AtomicLong(0L)

    private val _debugStatsFlow = MutableStateFlow(AudioDebugStats())
    val debugStatsFlow: StateFlow<AudioDebugStats> = _debugStatsFlow.asStateFlow()

    private val jitterBuffer = AdaptiveJitterBuffer()
    private val qualityMonitor = CallQualityMonitor()
    private var rateLadder = BitrateAdaptationLadder(isOpus = true)

    private var opusEncoder: OpusAudioEncoder? = null
    private var opusDecoder: OpusAudioDecoder? = null

    // Host Star-Topology Conference State (max 3 remotes + local host = 4 participants)
    private val confStreams = ConcurrentHashMap<String, ConfPeerStream>()
    private val confPlayoutQueue = ArrayBlockingQueue<ByteArray>(8)

    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var modeChangedListener: Any? = null
    private var commDeviceListener: Any? = null

    val localAudioPort: Int
        get() = socket?.takeIf { !it.isClosed }?.localPort ?: 0

    private class ConfPeerStream(
        val peerUuid: String,
        @Volatile var remoteAddr: InetAddress,
        @Volatile var ipBytes: ByteArray,
        @Volatile var remotePort: Int,
        val isV2: Boolean,
        val useOpus: Boolean,
        val decoder: OpusAudioDecoder?,
        val encoder: OpusAudioEncoder?
    ) {
        val jitterBuffer = AdaptiveJitterBuffer()
        val rateLadder = BitrateAdaptationLadder(isOpus = useOpus)
        val slotBuf = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val nextOpusBuf = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val decodeBytes = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val poppedMeta = AdaptiveJitterBuffer.PoppedSlot()
        val decoded20ms = ShortArray(AdaptiveJitterBuffer.FRAME_SAMPLES)
        val sampleRing = ShortArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES * 2)
        var ringRead = 0
        var ringCount = 0
        var lastDecodedSamples = AdaptiveJitterBuffer.FRAME_SAMPLES
        val primaryEncoded = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val prevEncoded = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        var prevEncodedLen = 0
        var sendSeq = 0L
        var lastAppliedBitrate = 24
        var lastAppliedLoss = 5
        val packetBuf = ByteArray(1500)
        val datagram = DatagramPacket(packetBuf, packetBuf.size)

        fun updateEndpoint(addr: InetAddress, port: Int) {
            remoteAddr = addr
            ipBytes = addr.address
            remotePort = port
        }

        fun closeCodecs() {
            runCatching { encoder?.stop() }
            runCatching { decoder?.stop() }
        }
    }

    fun attachRecorder(recorder: CallAudioRecorder?) {
        callRecorder = recorder
    }

    /**
     * Binds or reuses a single UDP socket with DSCP EF (0xB8) so the advertised port is
     * strictly the same socket used for both TX and RX.
     */
    fun preparePort(preferredPort: Int = 0): Int {
        val existing = socket
        if (existing != null && !existing.isClosed) {
            if (preferredPort == 0 || existing.localPort == preferredPort) {
                runCatching { existing.trafficClass = DSCP_EF }
                return existing.localPort
            }
        }
        closeSocketOnly()
        val udp = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 100
                runCatching { trafficClass = DSCP_EF }
                bind(InetSocketAddress(preferredPort.coerceAtLeast(0)))
            }
        }.getOrElse {
            DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 100
                runCatching { trafficClass = DSCP_EF }
                bind(InetSocketAddress(0))
            }
        }
        socket = udp
        AppLogger.i(TAG, "Bound UDP audio port=${udp.localPort} (preferred=$preferredPort, tos=0xB8)")
        return udp.localPort
    }

    @SuppressLint("MissingPermission")
    fun start(
        remoteIp: String,
        remoteAudioPort: Int,
        isV2: Boolean,
        codecName: String,
        initialMuted: Boolean,
        initialSpeaker: Boolean
    ) {
        if (isRunning.getAndSet(true)) return
        isMuted.set(initialMuted)
        isPausedBySystem.set(false)
        isOnHold.set(false)
        hostConferenceMode.set(false)
        clearConfStreams()
        confPlayoutQueue.clear()

        desiredRoute = if (initialSpeaker) AudioRoute.SPEAKER else AudioRoute.EARPIECE
        txPackets.set(0L)
        rxPackets.set(0L)
        txBytes.set(0L)
        rxBytes.set(0L)
        currentMicLevel = 0f

        useV2Protocol = isV2
        activeCodecName = if (isV2 && codecName == "opus" && OpusCapability.isSupported()) "opus" else "pcm16"
        rateLadder = BitrateAdaptationLadder(isOpus = activeCodecName == "opus")
        jitterBuffer.reset()
        qualityMonitor.reset()

        if (activeCodecName == "opus") {
            val enc = OpusAudioEncoder()
            val dec = OpusAudioDecoder()
            if (enc.start(24_000) && dec.start()) {
                opusEncoder = enc
                opusDecoder = dec
            } else {
                enc.stop()
                dec.stop()
                activeCodecName = "pcm16"
                rateLadder = BitrateAdaptationLadder(isOpus = false)
            }
        } else {
            val dec = OpusAudioDecoder()
            if (dec.start()) opusDecoder = dec
        }

        val activeSocket = socket?.takeIf { !it.isClosed } ?: run {
            DatagramSocket(0).apply {
                reuseAddress = true
                runCatching { trafficClass = DSCP_EF }
                socket = this
            }
        }
        activeSocket.soTimeout = 100
        runCatching { activeSocket.trafficClass = DSCP_EF }

        if (callbackExecutor.isShutdown) {
            callbackExecutor = Executors.newSingleThreadExecutor()
        }

        // Enter MODE_IN_COMMUNICATION strictly after accept/connect
        configureAudioSession()
        registerDeviceAndModeListeners()
        onBluetoothAvailabilityChanged(isBluetoothDeviceAvailable())

        val peerInet = runCatching { InetAddress.getByName(remoteIp) }.getOrNull()
        remoteAddr = peerInet
        remotePort = remoteAudioPort
        AppLogger.i(
            TAG,
            "AudioStreamer started localPort=${activeSocket.localPort} -> $remoteIp:$remoteAudioPort v2=$useV2Protocol codec=$activeCodecName"
        )

        val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = streamScope

        streamScope.launch { runCaptureAndSendLoop(activeSocket) }
        streamScope.launch { runReceiveLoop(activeSocket) }
        streamScope.launch { runPlayoutLoop() }
        streamScope.launch { runTelemetryAndRrLoop(activeSocket) }
    }

    /**
     * Switches seamlessly between 1:1 mode and Host Mix-Minus Conference mode without
     * closing or rebinding the active UDP socket.
     */
    fun setConferenceHostEndpoints(endpoints: List<RemoteConferenceEndpoint>) {
        val limited = endpoints.take(3)
        if (limited.isEmpty()) {
            hostConferenceMode.set(false)
            clearConfStreams()
            return
        }

        val desiredUuids = limited.map { it.peerUuid }.toSet()
        confStreams.keys.toList().forEach { uuid ->
            if (uuid !in desiredUuids) {
                confStreams.remove(uuid)?.closeCodecs()
            }
        }

        for (ep in limited) {
            val inet = runCatching { InetAddress.getByName(ep.remoteIp) }.getOrNull() ?: continue
            val existing = confStreams[ep.peerUuid]
            if (existing != null) {
                existing.updateEndpoint(inet, ep.remoteAudioPort)
            } else {
                val useOpus = ep.isV2 && ep.codecName == "opus" && OpusCapability.isSupported()
                var enc: OpusAudioEncoder? = null
                var dec: OpusAudioDecoder? = null
                if (useOpus) {
                    enc = OpusAudioEncoder().takeIf { it.start(24_000) }
                    dec = OpusAudioDecoder().takeIf { it.start() }
                }
                confStreams[ep.peerUuid] = ConfPeerStream(
                    peerUuid = ep.peerUuid,
                    remoteAddr = inet,
                    ipBytes = inet.address,
                    remotePort = ep.remoteAudioPort,
                    isV2 = ep.isV2,
                    useOpus = enc != null && dec != null,
                    decoder = dec,
                    encoder = enc
                )
            }
        }
        confPlayoutQueue.clear()
        hostConferenceMode.set(confStreams.isNotEmpty())
        AppLogger.i(TAG, "Conference Host Mixer active with ${confStreams.size} remote participants")
    }

    private fun clearConfStreams() {
        val all = confStreams.values.toList()
        confStreams.clear()
        all.forEach { it.closeCodecs() }
    }

    fun updateRemoteEndpoint(remoteIp: String, remoteAudioPort: Int) {
        remoteAddr = runCatching { InetAddress.getByName(remoteIp) }.getOrNull()
        remotePort = remoteAudioPort
    }

    fun setOnHold(hold: Boolean) {
        isOnHold.set(hold)
    }

    fun setMuted(muted: Boolean) {
        isMuted.set(muted)
        if (muted) currentMicLevel = 0f
    }

    fun selectAudioRoute(route: AudioRoute) {
        if (route == AudioRoute.BLUETOOTH && !isBluetoothDeviceAvailable()) return
        desiredRoute = route
        applyAudioRouting()
        onRouteChanged(desiredRoute)
    }

    fun currentAudioRoute(): AudioRoute = desiredRoute

    fun setSpeaker(enabled: Boolean) {
        selectAudioRoute(if (enabled) AudioRoute.SPEAKER else AudioRoute.EARPIECE)
    }

    fun setBluetooth(enabled: Boolean) {
        if (enabled && isBluetoothDeviceAvailable()) {
            selectAudioRoute(AudioRoute.BLUETOOTH)
        } else if (!enabled && desiredRoute == AudioRoute.BLUETOOTH) {
            selectAudioRoute(AudioRoute.EARPIECE)
        }
    }

    fun getBluetoothDeviceNames(): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices
                .filter { isBluetoothCommType(it.type) }
                .mapNotNull { it.productName?.toString()?.takeIf { n -> n.isNotBlank() } }
                .distinct()
        } else {
            @Suppress("DEPRECATION")
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .filter {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                }
                .mapNotNull { it.productName?.toString()?.takeIf { n -> n.isNotBlank() } }
                .distinct()
        }
    }

    fun isBluetoothDeviceAvailable(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.any { isBluetoothCommType(it.type) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
        }
    }

    fun stop() {
        isRunning.set(false)
        hostConferenceMode.set(false)
        clearConfStreams()
        confPlayoutQueue.clear()
        currentMicLevel = 0f
        scope?.cancel()
        scope = null
        closeSocketOnly()
        opusEncoder?.stop()
        opusEncoder = null
        opusDecoder?.stop()
        opusDecoder = null
        unregisterDeviceAndModeListeners()
        restoreAudioSession()
        jitterBuffer.reset()
        qualityMonitor.reset()
        runCatching { callbackExecutor.shutdownNow() }
    }

    private suspend fun runTelemetryAndRrLoop(activeSocket: DatagramSocket) {
        val rrBuf = ByteArray(AdaptiveJitterBuffer.RR_PACKET_BYTES)
        val rrPacket = DatagramPacket(rrBuf, rrBuf.size)
        var ticks = 0
        while (scope != null && isRunning.get()) {
            delay(250L)
            ticks++
            val snap = if (hostConferenceMode.get() && confStreams.isNotEmpty()) {
                var worstLoss = 0f
                var worstJitter = 0f
                var minTarget = 60
                confStreams.values.forEach { stream ->
                    val s = stream.jitterBuffer.snapshotStats()
                    if (s.packetLossPercent > worstLoss) worstLoss = s.packetLossPercent
                    if (s.jitterMs > worstJitter) worstJitter = s.jitterMs
                    if (s.targetDepthMs > minTarget) minTarget = s.targetDepthMs
                }
                AudioQualityStats(
                    quality = qualityMonitor.update(worstLoss, worstJitter, System.currentTimeMillis()),
                    packetLossPercent = worstLoss,
                    jitterMs = worstJitter,
                    highestSeqReceived = 0L,
                    targetDepthMs = minTarget
                )
            } else {
                jitterBuffer.snapshotStats()
            }

            val step = rateLadder.currentStep
            _debugStatsFlow.value = AudioDebugStats(
                txPackets = txPackets.get(),
                rxPackets = rxPackets.get(),
                txBytes = txBytes.get(),
                rxBytes = rxBytes.get(),
                lossPercent = qualityMonitor.emaLossPercent,
                jitterMs = qualityMonitor.emaJitterMs,
                jitterTargetMs = snap.targetDepthMs,
                bitrateKbps = step.bitrateKbps,
                frameMs = step.frameMs,
                codecName = activeCodecName,
                micLevel = currentMicLevel,
                redEnabled = rateLadder.shouldEnableRedLite
            )

            if (ticks % 4 != 0) continue

            val displayed = qualityMonitor.update(
                lossPercent = snap.packetLossPercent,
                jitterMs = snap.jitterMs,
                nowMs = System.currentTimeMillis()
            )
            onStatsUpdated(
                StreamRuntimeMetrics(
                    quality = displayed,
                    packetLossPercent = qualityMonitor.emaLossPercent,
                    jitterMs = qualityMonitor.emaJitterMs,
                    bitrateKbps = step.bitrateKbps,
                    frameMs = step.frameMs
                )
            )

            if (hostConferenceMode.get() && confStreams.isNotEmpty()) {
                confStreams.values.forEach { stream ->
                    if (stream.isV2 && stream.remotePort > 0) {
                        val legSnap = stream.jitterBuffer.snapshotStats()
                        rrBuf[0] = AdaptiveJitterBuffer.RR_PACKET_BYTE
                        rrBuf[1] = legSnap.packetLossPercent.roundToInt().coerceIn(0, 100).toByte()
                        val j = legSnap.jitterMs.roundToInt().coerceIn(0, 65535)
                        rrBuf[2] = ((j ushr 8) and 0xFF).toByte()
                        rrBuf[3] = (j and 0xFF).toByte()
                        writeUint32BigEndian(rrBuf, 4, legSnap.highestSeqReceived)
                        rrPacket.address = stream.remoteAddr
                        rrPacket.port = stream.remotePort
                        runCatching { activeSocket.send(rrPacket) }
                    }
                }
            } else if (useV2Protocol) {
                val target = remoteAddr
                val port = remotePort
                if (target != null && port > 0) {
                    rrBuf[0] = AdaptiveJitterBuffer.RR_PACKET_BYTE
                    rrBuf[1] = snap.packetLossPercent.roundToInt().coerceIn(0, 100).toByte()
                    val jitterInt = snap.jitterMs.roundToInt().coerceIn(0, 65535)
                    rrBuf[2] = ((jitterInt ushr 8) and 0xFF).toByte()
                    rrBuf[3] = (jitterInt and 0xFF).toByte()
                    writeUint32BigEndian(rrBuf, 4, snap.highestSeqReceived)
                    rrPacket.address = target
                    rrPacket.port = port
                    runCatching { activeSocket.send(rrPacket) }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureAndSendLoop(udp: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioRecord.getMinBufferSize(
            AdaptiveJitterBuffer.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AdaptiveJitterBuffer.FRAME_BYTES * 4)

        var recorder: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var agc: AutomaticGainControl? = null

        val pcm20ms = ByteArray(AdaptiveJitterBuffer.FRAME_BYTES)
        val localSamples = ShortArray(AdaptiveJitterBuffer.FRAME_SAMPLES)
        val mixTotal = IntArray(AdaptiveJitterBuffer.FRAME_SAMPLES)
        val remoteMixShorts = ShortArray(AdaptiveJitterBuffer.FRAME_SAMPLES)
        val mixMinusBytes = ByteArray(AdaptiveJitterBuffer.FRAME_BYTES)

        val pcmAccum = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val primaryEncoded = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val prevEncoded = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        var prevEncodedLen = 0

        val sendPacketBuf = ByteArray(1500)
        val datagram = DatagramPacket(sendPacketBuf, sendPacketBuf.size)
        var seq = 0L
        var accumulatedFrames = 0
        var lastAppliedBitrate = 24
        var lastAppliedLoss = 5

        try {
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                AdaptiveJitterBuffer.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) return

            val sessionId = recorder.audioSessionId
            if (AcousticEchoCanceler.isAvailable()) {
                aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }
            if (AutomaticGainControl.isAvailable()) {
                agc = runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
            }

            recorder.startRecording()

            while (isRunning.get()) {
                val readBytes = readExactFrame(recorder, pcm20ms, 0, AdaptiveJitterBuffer.FRAME_BYTES)
                if (readBytes != AdaptiveJitterBuffer.FRAME_BYTES) {
                    if (!isRunning.get()) break
                    continue
                }

                if (isOnHold.get()) {
                    currentMicLevel = 0f
                    accumulatedFrames = 0
                    continue
                }
                if (isMuted.get() || isPausedBySystem.get()) {
                    pcm20ms.fill(0)
                    currentMicLevel = 0f
                } else {
                    currentMicLevel = computeNormalizedRms(pcm20ms)
                }

                if (hostConferenceMode.get()) {
                    accumulatedFrames = 0
                    val legs = confStreams.values.toList()
                    if (legs.isNotEmpty()) {
                        leBytesToShorts(pcm20ms, 0, localSamples, AdaptiveJitterBuffer.FRAME_SAMPLES)
                        callRecorder?.pushLocalSamples(localSamples, AdaptiveJitterBuffer.FRAME_SAMPLES)

                        for (i in 0 until AdaptiveJitterBuffer.FRAME_SAMPLES) {
                            mixTotal[i] = localSamples[i].toInt()
                        }
                        for (leg in legs) {
                            pull20msFromConfStream(leg)
                            for (i in 0 until AdaptiveJitterBuffer.FRAME_SAMPLES) {
                                mixTotal[i] += leg.decoded20ms[i].toInt()
                            }
                        }

                        // Local playout = sum of all remote voices (excluding own mic)
                        val remoteBytes = ByteArray(AdaptiveJitterBuffer.FRAME_BYTES)
                        for (i in 0 until AdaptiveJitterBuffer.FRAME_SAMPLES) {
                            val r = (mixTotal[i] - localSamples[i].toInt()).coerceIn(-32768, 32767)
                            remoteMixShorts[i] = r.toShort()
                            remoteBytes[i * 2] = (r and 0xFF).toByte()
                            remoteBytes[i * 2 + 1] = ((r ushr 8) and 0xFF).toByte()
                        }
                        callRecorder?.pushRemoteSamples(remoteMixShorts, AdaptiveJitterBuffer.FRAME_SAMPLES)
                        while (!confPlayoutQueue.offer(remoteBytes)) {
                            confPlayoutQueue.poll()
                        }

                        // Mix-minus TX per remote participant
                        for (leg in legs) {
                            if (leg.remotePort <= 0) continue
                            for (i in 0 until AdaptiveJitterBuffer.FRAME_SAMPLES) {
                                val mm = (mixTotal[i] - leg.decoded20ms[i].toInt()).coerceIn(-32768, 32767)
                                mixMinusBytes[i * 2] = (mm and 0xFF).toByte()
                                mixMinusBytes[i * 2 + 1] = ((mm ushr 8) and 0xFF).toByte()
                            }
                            sendConfLegFrame(udp, leg, mixMinusBytes)
                        }
                        continue
                    }
                }

                // 1:1 Call Capture & Send
                callRecorder?.pushLocalPcm(pcm20ms, 0, AdaptiveJitterBuffer.FRAME_BYTES)

                val target = remoteAddr ?: continue
                val port = remotePort
                if (port <= 0) continue

                if (!useV2Protocol) {
                    writeUint32BigEndian(sendPacketBuf, 0, seq)
                    System.arraycopy(pcm20ms, 0, sendPacketBuf, 4, AdaptiveJitterBuffer.FRAME_BYTES)
                    seq = (seq + 1L) and AdaptiveJitterBuffer.UINT32_MAX
                    datagram.address = target
                    datagram.port = port
                    datagram.length = AdaptiveJitterBuffer.V1_PACKET_BYTES
                    if (runCatching { udp.send(datagram); true }.getOrDefault(false)) {
                        txPackets.incrementAndGet()
                        txBytes.addAndGet(AdaptiveJitterBuffer.V1_PACKET_BYTES.toLong())
                    }
                    continue
                }

                val step = rateLadder.currentStep
                val framesNeeded = (step.frameMs / 20).coerceIn(1, 3)

                System.arraycopy(
                    pcm20ms,
                    0,
                    pcmAccum,
                    accumulatedFrames * AdaptiveJitterBuffer.FRAME_BYTES,
                    AdaptiveJitterBuffer.FRAME_BYTES
                )
                accumulatedFrames++
                if (accumulatedFrames < framesNeeded) continue

                val totalSamples = accumulatedFrames * AdaptiveJitterBuffer.FRAME_SAMPLES
                accumulatedFrames = 0

                if (activeCodecName == "opus" && opusEncoder != null) {
                    val enc = opusEncoder!!
                    if (step.bitrateKbps != lastAppliedBitrate) {
                        lastAppliedBitrate = step.bitrateKbps
                        enc.setBitrate(step.bitrateKbps * 1000)
                    }
                    val reportedLoss = rateLadder.lastReportedLossPercent
                    if (reportedLoss != lastAppliedLoss) {
                        lastAppliedLoss = reportedLoss
                        enc.setExpectedPacketLoss(reportedLoss.coerceAtLeast(5))
                    }

                    val payloadLen = enc.encodeFrame(
                        pcmBytes = pcmAccum,
                        pcmOffset = 0,
                        frameSamples = totalSamples,
                        outOpus = primaryEncoded
                    )
                    if (payloadLen <= 0) continue

                    val totalLen = buildV2Packet(
                        dest = sendPacketBuf,
                        codecByte = AdaptiveJitterBuffer.CODEC_OPUS,
                        seq = seq,
                        primary = primaryEncoded,
                        primaryLen = payloadLen,
                        prev = prevEncoded,
                        prevLen = if (rateLadder.shouldEnableRedLite) prevEncodedLen else 0
                    )
                    System.arraycopy(primaryEncoded, 0, prevEncoded, 0, payloadLen)
                    prevEncodedLen = payloadLen
                    seq = (seq + 1L) and AdaptiveJitterBuffer.UINT32_MAX

                    datagram.address = target
                    datagram.port = port
                    datagram.length = totalLen
                    if (runCatching { udp.send(datagram); true }.getOrDefault(false)) {
                        txPackets.incrementAndGet()
                        txBytes.addAndGet(totalLen.toLong())
                    }
                } else {
                    val payloadLen = totalSamples * 2
                    val totalLen = buildV2Packet(
                        dest = sendPacketBuf,
                        codecByte = AdaptiveJitterBuffer.CODEC_PCM16,
                        seq = seq,
                        primary = pcmAccum,
                        primaryLen = payloadLen,
                        prev = prevEncoded,
                        prevLen = if (rateLadder.shouldEnableRedLite) prevEncodedLen else 0
                    )
                    System.arraycopy(pcmAccum, 0, prevEncoded, 0, payloadLen)
                    prevEncodedLen = payloadLen
                    seq = (seq + 1L) and AdaptiveJitterBuffer.UINT32_MAX

                    datagram.address = target
                    datagram.port = port
                    datagram.length = totalLen
                    if (runCatching { udp.send(datagram); true }.getOrDefault(false)) {
                        txPackets.incrementAndGet()
                        txBytes.addAndGet(totalLen.toLong())
                    }
                }
            }
        } catch (_: Throwable) {
            // Exits cleanly
        } finally {
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching {
                if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            }
            runCatching { recorder?.release() }
        }
    }

    private fun pull20msFromConfStream(leg: ConfPeerStream) {
        if (leg.ringCount < AdaptiveJitterBuffer.FRAME_SAMPLES) {
            leg.jitterBuffer.popPacket(leg.slotBuf, leg.nextOpusBuf, leg.poppedMeta)
            var decodedBytes = 0
            if (leg.poppedMeta.present) {
                decodedBytes = if (leg.poppedMeta.codecByte == AdaptiveJitterBuffer.CODEC_OPUS) {
                    leg.decoder?.decodeFrame(leg.slotBuf, 0, leg.poppedMeta.length, leg.decodeBytes) ?: 0
                } else {
                    leg.poppedMeta.length.coerceAtMost(leg.decodeBytes.size).also { len ->
                        System.arraycopy(leg.slotBuf, 0, leg.decodeBytes, 0, len)
                    }
                }
                if (decodedBytes > 0) {
                    leg.lastDecodedSamples = (decodedBytes / 2).coerceIn(
                        AdaptiveJitterBuffer.FRAME_SAMPLES,
                        AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES
                    )
                }
            } else if (leg.useOpus && leg.decoder != null) {
                decodedBytes = if (leg.poppedMeta.nextOpusPresent) {
                    leg.decoder.decodeFec(
                        leg.nextOpusBuf,
                        0,
                        leg.poppedMeta.nextOpusLength,
                        leg.lastDecodedSamples,
                        leg.decodeBytes
                    )
                } else if (leg.jitterBuffer.snapshotStats().highestSeqReceived > 0L) {
                    leg.decoder.concealLoss(leg.lastDecodedSamples, leg.decodeBytes)
                } else 0
            }

            if (decodedBytes >= 2) {
                val samples = (decodedBytes / 2).coerceAtMost(leg.sampleRing.size - leg.ringCount)
                for (i in 0 until samples) {
                    val idx = i * 2
                    val s = ((leg.decodeBytes[idx].toInt() and 0xFF) or (leg.decodeBytes[idx + 1].toInt() shl 8)).toShort()
                    val pos = (leg.ringRead + leg.ringCount) % leg.sampleRing.size
                    leg.sampleRing[pos] = s
                    leg.ringCount++
                }
            }
        }

        if (leg.ringCount >= AdaptiveJitterBuffer.FRAME_SAMPLES) {
            for (i in 0 until AdaptiveJitterBuffer.FRAME_SAMPLES) {
                leg.decoded20ms[i] = leg.sampleRing[leg.ringRead]
                leg.ringRead = (leg.ringRead + 1) % leg.sampleRing.size
                leg.ringCount--
            }
        } else {
            leg.decoded20ms.fill(0)
        }
    }

    private fun sendConfLegFrame(udp: DatagramSocket, leg: ConfPeerStream, pcmBytes: ByteArray) {
        if (!leg.isV2) {
            writeUint32BigEndian(leg.packetBuf, 0, leg.sendSeq)
            System.arraycopy(pcmBytes, 0, leg.packetBuf, 4, AdaptiveJitterBuffer.FRAME_BYTES)
            leg.sendSeq = (leg.sendSeq + 1L) and AdaptiveJitterBuffer.UINT32_MAX
            leg.datagram.address = leg.remoteAddr
            leg.datagram.port = leg.remotePort
            leg.datagram.length = AdaptiveJitterBuffer.V1_PACKET_BYTES
            if (runCatching { udp.send(leg.datagram); true }.getOrDefault(false)) {
                txPackets.incrementAndGet()
                txBytes.addAndGet(AdaptiveJitterBuffer.V1_PACKET_BYTES.toLong())
            }
            return
        }

        val step = leg.rateLadder.currentStep
        val enc = leg.encoder
        val totalLen: Int
        if (leg.useOpus && enc != null) {
            if (step.bitrateKbps != leg.lastAppliedBitrate) {
                leg.lastAppliedBitrate = step.bitrateKbps
                enc.setBitrate(step.bitrateKbps * 1000)
            }
            val loss = leg.rateLadder.lastReportedLossPercent
            if (loss != leg.lastAppliedLoss) {
                leg.lastAppliedLoss = loss
                enc.setExpectedPacketLoss(loss.coerceAtLeast(5))
            }
            val payloadLen = enc.encodeFrame(
                pcmBytes = pcmBytes,
                pcmOffset = 0,
                frameSamples = AdaptiveJitterBuffer.FRAME_SAMPLES,
                outOpus = leg.primaryEncoded
            )
            if (payloadLen <= 0) return
            totalLen = buildV2Packet(
                dest = leg.packetBuf,
                codecByte = AdaptiveJitterBuffer.CODEC_OPUS,
                seq = leg.sendSeq,
                primary = leg.primaryEncoded,
                primaryLen = payloadLen,
                prev = leg.prevEncoded,
                prevLen = if (leg.rateLadder.shouldEnableRedLite) leg.prevEncodedLen else 0
            )
            System.arraycopy(leg.primaryEncoded, 0, leg.prevEncoded, 0, payloadLen)
            leg.prevEncodedLen = payloadLen
        } else {
            val payloadLen = AdaptiveJitterBuffer.FRAME_BYTES
            totalLen = buildV2Packet(
                dest = leg.packetBuf,
                codecByte = AdaptiveJitterBuffer.CODEC_PCM16,
                seq = leg.sendSeq,
                primary = pcmBytes,
                primaryLen = payloadLen,
                prev = leg.prevEncoded,
                prevLen = if (leg.rateLadder.shouldEnableRedLite) leg.prevEncodedLen else 0
            )
            System.arraycopy(pcmBytes, 0, leg.prevEncoded, 0, payloadLen)
            leg.prevEncodedLen = payloadLen
        }

        leg.sendSeq = (leg.sendSeq + 1L) and AdaptiveJitterBuffer.UINT32_MAX
        leg.datagram.address = leg.remoteAddr
        leg.datagram.port = leg.remotePort
        leg.datagram.length = totalLen
        if (runCatching { udp.send(leg.datagram); true }.getOrDefault(false)) {
            txPackets.incrementAndGet()
            txBytes.addAndGet(totalLen.toLong())
        }
    }

    private fun buildV2Packet(
        dest: ByteArray,
        codecByte: Byte,
        seq: Long,
        primary: ByteArray,
        primaryLen: Int,
        prev: ByteArray,
        prevLen: Int
    ): Int {
        dest[0] = AdaptiveJitterBuffer.V2_VERSION_BYTE
        dest[1] = codecByte
        writeUint32BigEndian(dest, 2, seq)
        dest[6] = ((primaryLen ushr 8) and 0xFF).toByte()
        dest[7] = (primaryLen and 0xFF).toByte()
        System.arraycopy(primary, 0, dest, AdaptiveJitterBuffer.V2_HEADER_BYTES, primaryLen)

        var total = AdaptiveJitterBuffer.V2_HEADER_BYTES + primaryLen
        if (prevLen > 0 && total + 2 + prevLen <= 1400) {
            dest[total] = ((prevLen ushr 8) and 0xFF).toByte()
            dest[total + 1] = (prevLen and 0xFF).toByte()
            System.arraycopy(prev, 0, dest, total + 2, prevLen)
            total += 2 + prevLen
        }
        return total
    }

    private fun runReceiveLoop(udp: DatagramSocket) {
        val recvBuf = ByteArray(2048)
        val packet = DatagramPacket(recvBuf, recvBuf.size)

        while (isRunning.get()) {
            try {
                packet.length = recvBuf.size
                udp.receive(packet)
                val srcBytes = packet.address?.address ?: continue
                val srcPort = packet.port
                if (isOnHold.get()) continue

                if (hostConferenceMode.get()) {
                    val stream = matchConfStream(srcBytes, srcPort) ?: continue
                    routePacketToTarget(
                        pktLen = packet.length,
                        recvBuf = recvBuf,
                        v2Enabled = stream.isV2,
                        jb = stream.jitterBuffer,
                        ladder = stream.rateLadder,
                        dec = stream.decoder
                    )
                    continue
                }

                val expectedBytes = remoteAddr?.address ?: continue
                if (!srcBytes.contentEquals(expectedBytes)) continue
                routePacketToTarget(
                    pktLen = packet.length,
                    recvBuf = recvBuf,
                    v2Enabled = useV2Protocol,
                    jb = jitterBuffer,
                    ladder = rateLadder,
                    dec = opusDecoder
                )
            } catch (_: SocketTimeoutException) {
                // Normal tick
            } catch (_: Throwable) {
                if (!isRunning.get()) break
            }
        }
    }

    private fun matchConfStream(srcBytes: ByteArray, srcPort: Int): ConfPeerStream? {
        val legs = confStreams.values
        var ipOnlyMatch: ConfPeerStream? = null
        for (stream in legs) {
            if (stream.ipBytes.contentEquals(srcBytes)) {
                if (stream.remotePort == srcPort) return stream
                if (ipOnlyMatch == null) ipOnlyMatch = stream
            }
        }
        return ipOnlyMatch
    }

    private fun routePacketToTarget(
        pktLen: Int,
        recvBuf: ByteArray,
        v2Enabled: Boolean,
        jb: AdaptiveJitterBuffer,
        ladder: BitrateAdaptationLadder,
        dec: OpusAudioDecoder?
    ) {
        if (pktLen == AdaptiveJitterBuffer.RR_PACKET_BYTES &&
            recvBuf[0] == AdaptiveJitterBuffer.RR_PACKET_BYTE
        ) {
            val loss = recvBuf[1].toInt() and 0xFF
            val jitter = ((recvBuf[2].toInt() and 0xFF) shl 8) or (recvBuf[3].toInt() and 0xFF)
            ladder.onReceiverReport(loss, jitter)
            return
        }

        if (!v2Enabled) {
            if (pktLen != AdaptiveJitterBuffer.V1_PACKET_BYTES) return
            rxPackets.incrementAndGet()
            rxBytes.addAndGet(pktLen.toLong())
            val seq = readUint32BigEndian(recvBuf, 0)
            jb.pushPacket(
                seq = seq,
                codecByte = AdaptiveJitterBuffer.CODEC_PCM16,
                source = recvBuf,
                offset = AdaptiveJitterBuffer.V1_HEADER_BYTES,
                length = AdaptiveJitterBuffer.FRAME_BYTES,
                frameDurationMs = AdaptiveJitterBuffer.FRAME_DURATION_MS,
                arrivalMs = System.currentTimeMillis()
            )
            return
        }

        if (pktLen < AdaptiveJitterBuffer.V2_HEADER_BYTES ||
            recvBuf[0] != AdaptiveJitterBuffer.V2_VERSION_BYTE
        ) return

        val codecByte = recvBuf[1]
        val seq = readUint32BigEndian(recvBuf, 2)
        val payloadLen = ((recvBuf[6].toInt() and 0xFF) shl 8) or (recvBuf[7].toInt() and 0xFF)
        val payloadStart = AdaptiveJitterBuffer.V2_HEADER_BYTES
        if (payloadLen <= 0 || payloadStart + payloadLen > pktLen) return

        rxPackets.incrementAndGet()
        rxBytes.addAndGet(pktLen.toLong())

        val nowMs = System.currentTimeMillis()
        val durationMs = inferDurationMs(dec, codecByte, recvBuf, payloadStart, payloadLen)
        jb.pushPacket(
            seq = seq,
            codecByte = codecByte,
            source = recvBuf,
            offset = payloadStart,
            length = payloadLen,
            frameDurationMs = durationMs,
            arrivalMs = nowMs,
            isRedundancy = false
        )

        val redStart = payloadStart + payloadLen
        if (seq > 0L && pktLen >= redStart + 2) {
            val redLen = ((recvBuf[redStart].toInt() and 0xFF) shl 8) or
                (recvBuf[redStart + 1].toInt() and 0xFF)
            val redOffset = redStart + 2
            if (redLen > 0 && redOffset + redLen <= pktLen && jb.isSlotMissingOrFuture(seq - 1L)) {
                val redDur = inferDurationMs(dec, codecByte, recvBuf, redOffset, redLen)
                jb.pushPacket(
                    seq = seq - 1L,
                    codecByte = codecByte,
                    source = recvBuf,
                    offset = redOffset,
                    length = redLen,
                    frameDurationMs = redDur,
                    arrivalMs = nowMs,
                    isRedundancy = true
                )
            }
        }
    }

    private fun inferDurationMs(
        decoder: OpusAudioDecoder?,
        codecByte: Byte,
        buf: ByteArray,
        offset: Int,
        len: Int
    ): Int {
        return if (codecByte == AdaptiveJitterBuffer.CODEC_OPUS) {
            val samples = decoder?.inferFrameSamples(buf, offset, len, AdaptiveJitterBuffer.FRAME_SAMPLES)
                ?: AdaptiveJitterBuffer.FRAME_SAMPLES
            (samples / (AdaptiveJitterBuffer.SAMPLE_RATE / 1000)).coerceIn(20, 60)
        } else {
            (len / AdaptiveJitterBuffer.BYTES_PER_MS).coerceIn(20, 60)
        }
    }

    private fun runPlayoutLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioTrack.getMinBufferSize(
            AdaptiveJitterBuffer.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(AdaptiveJitterBuffer.FRAME_BYTES * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AdaptiveJitterBuffer.SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val slotBuf = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val nextOpusBuf = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val playPcm = ByteArray(AdaptiveJitterBuffer.MAX_PCM_FRAME_BYTES)
        val silenceFallback = ByteArray(AdaptiveJitterBuffer.FRAME_BYTES)
        val poppedMeta = AdaptiveJitterBuffer.PoppedSlot()
        var lastPlayedSamples = AdaptiveJitterBuffer.FRAME_SAMPLES

        try {
            track.play()
            while (isRunning.get()) {
                if (isPausedBySystem.get() || isOnHold.get()) {
                    Thread.sleep(AdaptiveJitterBuffer.FRAME_DURATION_MS.toLong())
                    continue
                }

                if (hostConferenceMode.get()) {
                    val mixedFrame = confPlayoutQueue.poll(30L, TimeUnit.MILLISECONDS)
                    if (mixedFrame != null) {
                        track.write(mixedFrame, 0, mixedFrame.size, AudioTrack.WRITE_BLOCKING)
                    } else {
                        track.write(silenceFallback, 0, silenceFallback.size, AudioTrack.WRITE_BLOCKING)
                    }
                    continue
                }

                jitterBuffer.popPacket(slotBuf, nextOpusBuf, poppedMeta)
                var playBytes = 0
                if (poppedMeta.present) {
                    if (poppedMeta.codecByte == AdaptiveJitterBuffer.CODEC_OPUS) {
                        val dec = opusDecoder
                        if (dec != null) {
                            playBytes = dec.decodeFrame(slotBuf, 0, poppedMeta.length, playPcm)
                        }
                    } else {
                        playBytes = poppedMeta.length.coerceAtMost(playPcm.size)
                        System.arraycopy(slotBuf, 0, playPcm, 0, playBytes)
                    }
                    if (playBytes > 0) {
                        lastPlayedSamples = (playBytes / 2).coerceIn(
                            AdaptiveJitterBuffer.FRAME_SAMPLES,
                            AdaptiveJitterBuffer.MAX_PCM_FRAME_SAMPLES
                        )
                    }
                } else {
                    val dec = opusDecoder
                    if (dec != null && activeCodecName == "opus") {
                        playBytes = if (poppedMeta.nextOpusPresent) {
                            dec.decodeFec(nextOpusBuf, 0, poppedMeta.nextOpusLength, lastPlayedSamples, playPcm)
                        } else {
                            dec.concealLoss(lastPlayedSamples, playPcm)
                        }
                    }
                }

                if (playBytes > 0) {
                    callRecorder?.pushRemotePcm(playPcm, 0, playBytes)
                    track.write(playPcm, 0, playBytes, AudioTrack.WRITE_BLOCKING)
                } else {
                    val written = track.write(silenceFallback, 0, silenceFallback.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) Thread.sleep(AdaptiveJitterBuffer.FRAME_DURATION_MS.toLong())
                }
            }
        } catch (_: Throwable) {
            // Exits cleanly
        } finally {
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            }
            runCatching { track.release() }
        }
    }

    private fun leBytesToShorts(src: ByteArray, offset: Int, dst: ShortArray, count: Int) {
        for (i in 0 until count) {
            val idx = offset + i * 2
            dst[i] = ((src[idx].toInt() and 0xFF) or (src[idx + 1].toInt() shl 8)).toShort()
        }
    }

    private fun computeNormalizedRms(pcm: ByteArray): Float {
        var sumSq = 0.0
        val count = pcm.size / 2
        var i = 0
        while (i + 1 < pcm.size) {
            val s = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            sumSq += s * s
            i += 2
        }
        val rms = sqrt(sumSq / count.coerceAtLeast(1)) / 32768.0
        return (rms * 4.5).toFloat().coerceIn(0f, 1f)
    }

    private fun configureAudioSession() {
        previousAudioMode = audioManager.mode
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (isRunning.get() && !isPausedBySystem.getAndSet(true)) {
                        onCellularInterruption(true)
                    }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (isRunning.get() && isPausedBySystem.getAndSet(false)) {
                        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                        applyAudioRouting()
                        onCellularInterruption(false)
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    if (isRunning.get()) onPermanentAudioFocusLoss()
                }
            }
        }

        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(focusListener)
            .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
        applyAudioRouting()
        onRouteChanged(desiredRoute)
    }

    private fun restoreAudioSession() {
        runCatching {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
        }
        runCatching { audioManager.mode = AudioManager.MODE_NORMAL }
    }

    private fun applyAudioRouting() {
        if (!isRunning.get()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audioManager.availableCommunicationDevices
            val target = when (desiredRoute) {
                AudioRoute.BLUETOOTH -> devices.firstOrNull { isBluetoothCommType(it.type) }
                AudioRoute.SPEAKER -> devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                AudioRoute.EARPIECE -> devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                } ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }
            }
            if (target != null) {
                runCatching { audioManager.setCommunicationDevice(target) }
                onBluetoothRouteChanged(isBluetoothCommType(target.type))
            } else {
                onBluetoothRouteChanged(false)
            }
        } else {
            @Suppress("DEPRECATION")
            when (desiredRoute) {
                AudioRoute.BLUETOOTH -> if (isBluetoothDeviceAvailable()) {
                    audioManager.isSpeakerphoneOn = false
                    audioManager.isBluetoothScoOn = true
                    runCatching { audioManager.startBluetoothSco() }
                    onBluetoothRouteChanged(true)
                }
                AudioRoute.SPEAKER -> {
                    runCatching { audioManager.stopBluetoothSco() }
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = true
                    onBluetoothRouteChanged(false)
                }
                AudioRoute.EARPIECE -> {
                    runCatching { audioManager.stopBluetoothSco() }
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = false
                    onBluetoothRouteChanged(false)
                }
            }
        }
    }

    private fun registerDeviceAndModeListeners() {
        val deviceCb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                onBluetoothAvailabilityChanged(isBluetoothDeviceAvailable())
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                val btAvailable = isBluetoothDeviceAvailable()
                onBluetoothAvailabilityChanged(btAvailable)
                if (!btAvailable && desiredRoute == AudioRoute.BLUETOOTH) {
                    desiredRoute = AudioRoute.EARPIECE
                    applyAudioRouting()
                    onRouteChanged(desiredRoute)
                }
            }
        }
        audioDeviceCallback = deviceCb
        audioManager.registerAudioDeviceCallback(deviceCb, null)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val modeCb = AudioManager.OnModeChangedListener { mode ->
                if (!isRunning.get()) return@OnModeChangedListener
                if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE) {
                    if (!isPausedBySystem.getAndSet(true)) onCellularInterruption(true)
                } else if (mode == AudioManager.MODE_NORMAL && isPausedBySystem.getAndSet(false)) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    applyAudioRouting()
                    onCellularInterruption(false)
                }
            }
            modeChangedListener = modeCb
            runCatching { audioManager.addOnModeChangedListener(callbackExecutor, modeCb) }

            val commCb = AudioManager.OnCommunicationDeviceChangedListener { device ->
                val isBt = device != null && isBluetoothCommType(device.type)
                onBluetoothRouteChanged(isBt)
                if (device != null) {
                    val resolved = when {
                        isBluetoothCommType(device.type) -> AudioRoute.BLUETOOTH
                        device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
                        else -> AudioRoute.EARPIECE
                    }
                    desiredRoute = resolved
                    onRouteChanged(resolved)
                }
            }
            commDeviceListener = commCb
            runCatching { audioManager.addOnCommunicationDeviceChangedListener(callbackExecutor, commCb) }
        }
    }

    private fun unregisterDeviceAndModeListeners() {
        audioDeviceCallback?.let { runCatching { audioManager.unregisterAudioDeviceCallback(it) } }
        audioDeviceCallback = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (modeChangedListener as? AudioManager.OnModeChangedListener)?.let {
                runCatching { audioManager.removeOnModeChangedListener(it) }
            }
            (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                runCatching { audioManager.removeOnCommunicationDeviceChangedListener(it) }
            }
        }
        modeChangedListener = null
        commDeviceListener = null
    }

    private fun isBluetoothCommType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
            type == AudioDeviceInfo.TYPE_HEARING_AID
    }

    private fun closeSocketOnly() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun readExactFrame(recorder: AudioRecord, dest: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length && isRunning.get()) {
            val read = recorder.read(dest, offset + total, length - total)
            if (read <= 0) return total
            total += read
        }
        return total
    }

    private fun writeUint32BigEndian(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = ((value ushr 24) and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 3] = (value and 0xFFL).toByte()
    }

    private fun readUint32BigEndian(buf: ByteArray, offset: Int): Long {
        return ((buf[offset].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 8) or
            (buf[offset + 3].toLong() and 0xFFL)
    }

    companion object {
        private const val TAG = "LocalCallAudio"
        private const val DSCP_EF = 0xB8 // Expedited Forwarding (DSCP 46)
    }
}
