package com.localcall.app.model

enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED
}

enum class CallQuality(val label: String) {
    GOOD("Good"),
    FAIR("Fair"),
    POOR("Poor")
}

enum class CallEndReason {
    NORMAL,
    DECLINED,
    BUSY,
    MISSED_TIMEOUT,
    DND_SILENCED,
    CONNECTION_LOST,
    CELLULAR_INTERRUPTION,
    FAILED
}

enum class DiscoverySource(val debugLabel: String) {
    MDNS("NSD"),
    UDP("UDP"),
    SCAN("scan"),
    GOSSIP("gossip"),
    MANUAL("manual"),
    CACHE("cache")
}

enum class AudioRoute(val label: String) {
    EARPIECE("Phone"),
    SPEAKER("Speaker"),
    BLUETOOTH("Bluetooth")
}

data class ConfParticipantUi(
    val uuid: String,
    val name: String,
    val isHost: Boolean = false,
    val signalBars: Int? = null
)

data class SavedRecordingItem(
    val fileName: String,
    val filePath: String,
    val displayName: String,
    val createdAtMs: Long,
    val durationSeconds: Long,
    val sizeBytes: Long
)

data class DiscoveredPeer(
    val uuid: String,
    val name: String,
    val ip: String,
    val tcpPort: Int,
    val lastSeenAtMs: Long,
    val source: DiscoverySource,
    val allIps: List<String> = listOf(ip),
    val protocolVersion: Int = 2,
    val bridgeUuid: String? = null,
    val bridgeName: String? = null,
    val isHotspotPeer: Boolean = false,
    val avatarColor: String? = null,
    val rssiDbm: Int? = null
)

data class ManualPeerPayload(
    val uuid: String?,
    val name: String,
    val ip: String,
    val port: Int
)

data class WaitingCallNotice(
    val callId: String,
    val peerUuid: String,
    val peerName: String,
    val peerIp: String
)

data class HeldCallNotice(
    val callId: String,
    val peerUuid: String,
    val peerName: String
)

data class AudioDebugStats(
    val txPackets: Long = 0L,
    val rxPackets: Long = 0L,
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val lossPercent: Float = 0f,
    val jitterMs: Float = 0f,
    val jitterTargetMs: Int = 80,
    val bitrateKbps: Int = 24,
    val frameMs: Int = 20,
    val codecName: String = "opus",
    val micLevel: Float = 0f,
    val redEnabled: Boolean = false
)

sealed interface CallState {
    data object Idle : CallState

    data class Outgoing(
        val callId: String,
        val peerUuid: String,
        val peerName: String,
        val peerIp: String,
        val peerTcpPort: Int,
        val isRinging: Boolean = false,
        val isWaitingOnPeer: Boolean = false,
        val isRelayed: Boolean = false,
        val isMuted: Boolean = false,
        val isSpeaker: Boolean = false,
        val startedAtMs: Long = System.currentTimeMillis()
    ) : CallState

    data class Incoming(
        val callId: String,
        val peerUuid: String,
        val peerName: String,
        val peerIp: String,
        val peerTcpPort: Int,
        val peerAudioPort: Int,
        val confId: String? = null,
        val hostUuid: String? = null,
        val receivedAtMs: Long = System.currentTimeMillis()
    ) : CallState

    data class Active(
        val callId: String,
        val peerUuid: String,
        val peerName: String,
        val peerIp: String,
        val peerAudioPort: Int,
        val connectedAtMs: Long,
        val elapsedSeconds: Long = 0L,
        val isMuted: Boolean = false,
        val isSpeaker: Boolean = false,
        val isBluetooth: Boolean = false,
        val isBluetoothAvailable: Boolean = false,
        val isPausedBySystem: Boolean = false,
        val isRemoteOnHold: Boolean = false,
        val isLocalOnHold: Boolean = false,
        val isRelayed: Boolean = false,
        val activeCodec: String = "opus",
        val bitrateKbps: Int = 24,
        val frameMs: Int = 20,
        val quality: CallQuality = CallQuality.GOOD,
        val packetLossPercent: Float = 0f,
        val jitterMs: Float = 0f,
        val waitingCall: WaitingCallNotice? = null,
        val heldCall: HeldCallNotice? = null,
        val isRecordingLocal: Boolean = false,
        val recordingElapsedSeconds: Long = 0L,
        val isPeerRecording: Boolean = false,
        val peerRecordingNoticeName: String? = null,
        val confId: String? = null,
        val isConfHost: Boolean = false,
        val confParticipants: List<ConfParticipantUi> = emptyList(),
        val audioRoute: AudioRoute = AudioRoute.EARPIECE,
        val availableBluetoothDevices: List<String> = emptyList()
    ) : CallState

    data class Ended(
        val peerUuid: String,
        val peerName: String,
        val reason: CallEndReason,
        val durationSeconds: Long = 0L
    ) : CallState
}
