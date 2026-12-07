import Foundation

public enum BatteryMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case fast
    case balanced
    case eco

    public var id: String { rawValue }

    public var title: String {
        switch self {
        case .fast: return "Fast"
        case .balanced: return "Balanced"
        case .eco: return "Eco"
        }
    }

    public var subtitle: String {
        switch self {
        case .fast: return "5s heartbeat always for instant discovery"
        case .balanced: return "5s while UI open, 30s hidden, 60s on battery Low Power / sleep"
        case .eco: return "60s heartbeat when hidden; refreshes discovery when UI opens"
        }
    }
}

public enum CallDirection: String, Codable, Sendable {
    case incoming
    case outgoing
    case missed
}

public enum CallQuality: String, Codable, Sendable {
    case good = "Good"
    case fair = "Fair"
    case poor = "Poor"
}

public enum CallEndReason: Equatable, Sendable {
    case normal
    case declined
    case busy
    case missedTimeout
    case dndSilenced
    case connectionLost
    case failed

    public var label: String {
        switch self {
        case .normal: return "Call Ended"
        case .declined: return "Call Declined"
        case .busy: return "Line Busy"
        case .missedTimeout: return "No Answer"
        case .dndSilenced: return "Silenced (DND)"
        case .connectionLost: return "Connection Lost"
        case .failed: return "Could Not Connect"
        }
    }
}

public enum DiscoverySource: String, Codable, Sendable {
    case bonjour
    case udp
    case gossip
    case manual
    case cache
}

public struct ActiveNetworkInterface: Identifiable, Equatable, Sendable {
    public var id: String { "\(name):\(ip)" }
    public let name: String
    public let ip: String
    public let isHotspot: Bool

    public init(name: String, ip: String, isHotspot: Bool) {
        self.name = name
        self.ip = ip
        self.isHotspot = isHotspot
    }
}

public struct DiscoveredPeer: Identifiable, Equatable, Sendable {
    public var id: String { uuid }
    public let uuid: String
    public var name: String
    public var ip: String
    public var port: UInt16
    public var lastSeenAt: Date
    public var source: DiscoverySource
    public var allIps: [String]
    public var protocolVersion: Int
    public var bridgeUuid: String?
    public var bridgeName: String?
    public var isHotspotPeer: Bool
    public var avatarColor: String?
    public var rssiDbm: Int?

    public init(
        uuid: String,
        name: String,
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        lastSeenAt: Date = Date(),
        source: DiscoverySource,
        allIps: [String]? = nil,
        protocolVersion: Int = AppConstants.protocolVersion,
        bridgeUuid: String? = nil,
        bridgeName: String? = nil,
        isHotspotPeer: Bool = false,
        avatarColor: String? = nil,
        rssiDbm: Int? = nil
    ) {
        self.uuid = uuid
        self.name = name
        self.ip = ip
        self.port = port
        self.lastSeenAt = lastSeenAt
        self.source = source
        self.allIps = allIps ?? [ip]
        self.protocolVersion = protocolVersion
        self.bridgeUuid = bridgeUuid
        self.bridgeName = bridgeName
        self.isHotspotPeer = isHotspotPeer
        self.avatarColor = avatarColor
        self.rssiDbm = rssiDbm
    }

    public var networkBadge: String {
        if let bridgeName, !bridgeName.isEmpty {
            return "Via \(bridgeName)"
        }
        if source == .gossip, let bridgeUuid, !bridgeUuid.isEmpty {
            return "Via \(bridgeUuid.prefix(6))"
        }
        if isHotspotPeer {
            return "Hotspot"
        }
        return "WiFi"
    }
}

public struct SavedContact: Codable, Identifiable, Equatable, Sendable {
    public var id: String { uuid }
    public let uuid: String
    public var displayName: String
    public var lastKnownIp: String
    public var lastKnownPort: UInt16
    public var isStarred: Bool
    public var isManual: Bool
    public var lastSeenAt: Date
    public var updatedAt: Date
    public var nickname: String
    public var isMuted: Bool
    public var isBlocked: Bool
    public var avatarColor: String?

    public init(
        uuid: String,
        displayName: String,
        lastKnownIp: String,
        lastKnownPort: UInt16 = AppConstants.tcpSignalingPort,
        isStarred: Bool = false,
        isManual: Bool = false,
        lastSeenAt: Date = Date(),
        updatedAt: Date = Date(),
        nickname: String = "",
        isMuted: Bool = false,
        isBlocked: Bool = false,
        avatarColor: String? = nil
    ) {
        self.uuid = uuid
        self.displayName = displayName
        self.lastKnownIp = lastKnownIp
        self.lastKnownPort = lastKnownPort
        self.isStarred = isStarred
        self.isManual = isManual
        self.lastSeenAt = lastSeenAt
        self.updatedAt = updatedAt
        self.nickname = nickname
        self.isMuted = isMuted
        self.isBlocked = isBlocked
        self.avatarColor = avatarColor
    }

    private enum CodingKeys: String, CodingKey {
        case uuid, displayName, lastKnownIp, lastKnownPort, isStarred, isManual, lastSeenAt, updatedAt
        case nickname, isMuted, isBlocked, avatarColor
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.uuid = try c.decode(String.self, forKey: .uuid)
        self.displayName = try c.decode(String.self, forKey: .displayName)
        self.lastKnownIp = try c.decodeIfPresent(String.self, forKey: .lastKnownIp) ?? ""
        self.lastKnownPort = try c.decodeIfPresent(UInt16.self, forKey: .lastKnownPort) ?? AppConstants.tcpSignalingPort
        self.isStarred = try c.decodeIfPresent(Bool.self, forKey: .isStarred) ?? false
        self.isManual = try c.decodeIfPresent(Bool.self, forKey: .isManual) ?? false
        self.lastSeenAt = try c.decodeIfPresent(Date.self, forKey: .lastSeenAt) ?? Date()
        self.updatedAt = try c.decodeIfPresent(Date.self, forKey: .updatedAt) ?? Date()
        self.nickname = try c.decodeIfPresent(String.self, forKey: .nickname) ?? ""
        self.isMuted = try c.decodeIfPresent(Bool.self, forKey: .isMuted) ?? false
        self.isBlocked = try c.decodeIfPresent(Bool.self, forKey: .isBlocked) ?? false
        self.avatarColor = try c.decodeIfPresent(String.self, forKey: .avatarColor)
    }

    public func effectiveDisplayName(networkName: String? = nil) -> String {
        let localNick = nickname.trimmingCharacters(in: .whitespacesAndNewlines)
        if !localNick.isEmpty { return localNick }
        if let networkName, !networkName.isEmpty { return networkName }
        return displayName
    }
}

public struct CachedPeer: Codable, Identifiable, Equatable, Sendable {
    public var id: String { uuid }
    public let uuid: String
    public var displayName: String
    public var ip: String
    public var port: UInt16
    public var lastSeenAt: Date
    public var avatarColor: String?

    public init(
        uuid: String,
        displayName: String,
        ip: String,
        port: UInt16,
        lastSeenAt: Date = Date(),
        avatarColor: String? = nil
    ) {
        self.uuid = uuid
        self.displayName = displayName
        self.ip = ip
        self.port = port
        self.lastSeenAt = lastSeenAt
        self.avatarColor = avatarColor
    }

    private enum CodingKeys: String, CodingKey {
        case uuid, displayName, ip, port, lastSeenAt, avatarColor
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.uuid = try c.decode(String.self, forKey: .uuid)
        self.displayName = try c.decode(String.self, forKey: .displayName)
        self.ip = try c.decode(String.self, forKey: .ip)
        self.port = try c.decodeIfPresent(UInt16.self, forKey: .port) ?? AppConstants.tcpSignalingPort
        self.lastSeenAt = try c.decodeIfPresent(Date.self, forKey: .lastSeenAt) ?? Date()
        self.avatarColor = try c.decodeIfPresent(String.self, forKey: .avatarColor)
    }
}

public struct CallHistoryEntry: Codable, Identifiable, Equatable, Sendable {
    public let id: UUID
    public let peerUuid: String
    public let peerName: String
    public let peerIp: String
    public let peerPort: UInt16
    public let direction: CallDirection
    public let timestamp: Date
    public let durationSeconds: Int

    public init(
        id: UUID = UUID(),
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: UInt16 = AppConstants.tcpSignalingPort,
        direction: CallDirection,
        timestamp: Date = Date(),
        durationSeconds: Int = 0
    ) {
        self.id = id
        self.peerUuid = peerUuid
        self.peerName = peerName
        self.peerIp = peerIp
        self.peerPort = peerPort
        self.direction = direction
        self.timestamp = timestamp
        self.durationSeconds = durationSeconds
    }
}

public struct ManualPeerPayload: Equatable, Sendable {
    public let uuid: String?
    public let name: String
    public let ip: String
    public let port: UInt16

    public init(uuid: String?, name: String, ip: String, port: UInt16) {
        self.uuid = uuid
        self.name = name
        self.ip = ip
        self.port = port
    }
}

public struct ConfParticipantUi: Identifiable, Equatable, Hashable, Sendable {
    public var id: String { uuid }
    public let uuid: String
    public let name: String
    public let isHost: Bool
    public let signalBars: Int?

    public init(uuid: String, name: String, isHost: Bool = false, signalBars: Int? = nil) {
        self.uuid = uuid
        self.name = name
        self.isHost = isHost
        self.signalBars = signalBars
    }
}

public struct SavedRecordingItem: Identifiable, Equatable, Hashable, Sendable {
    public var id: String { url.path }
    public let fileName: String
    public let url: URL
    public let displayName: String
    public let createdAt: Date
    public let durationSeconds: Int
    public let sizeBytes: Int64

    public init(
        fileName: String,
        url: URL,
        displayName: String,
        createdAt: Date,
        durationSeconds: Int,
        sizeBytes: Int64
    ) {
        self.fileName = fileName
        self.url = url
        self.displayName = displayName
        self.createdAt = createdAt
        self.durationSeconds = durationSeconds
        self.sizeBytes = sizeBytes
    }
}

public struct WaitingCallNotice: Equatable, Sendable {
    public let callId: String
    public let peerUuid: String
    public let peerName: String
    public let peerIp: String
}

public struct HeldCallNotice: Equatable, Sendable {
    public let callId: String
    public let peerUuid: String
    public let peerName: String
}

public struct AudioDebugStats: Equatable, Sendable {
    public var txPackets: UInt64 = 0
    public var rxPackets: UInt64 = 0
    public var txBytes: UInt64 = 0
    public var rxBytes: UInt64 = 0
    public var rejectedPackets: UInt64 = 0
    public var lossPercent: Float = 0
    public var jitterMs: Float = 0
    public var jitterTargetMs: Int = 60
    public var bitrateKbps: Int = 24
    public var frameMs: Int = 20
    public var codecName: String = "opus"
    public var micLevel: Float = 0
    public var redEnabled: Bool = false
    public var voiceProcessingEnabled: Bool = false
    public var localAudioPort: UInt16 = 0
    public var peerEndpoint: String = ""
    public var fecRecoveredPackets: UInt64 = 0
    public var plcConcealedFrames: UInt64 = 0

    public init() {}
}

public struct RingtoneOption: Identifiable, Equatable, Hashable, Sendable {
    public var id: String { path }
    public let title: String
    public let path: String
    public let isCustom: Bool

    public init(title: String, path: String, isCustom: Bool) {
        self.title = title
        self.path = path
        self.isCustom = isCustom
    }
}

public enum CallState: Equatable {
    case idle
    case outgoing(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: UInt16,
        isRinging: Bool,
        isWaitingOnPeer: Bool,
        isRelayed: Bool,
        isMuted: Bool
    )
    case incoming(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: UInt16,
        peerAudioPort: UInt16
    )
    case connected(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIpAddress: String,
        peerAudioPort: UInt16,
        connectedAt: Date,
        elapsedSeconds: Int,
        isMuted: Bool,
        isRemoteOnHold: Bool,
        isLocalOnHold: Bool,
        isRelayed: Bool,
        activeCodec: String,
        bitrateKbps: Int,
        frameMs: Int,
        quality: CallQuality,
        packetLossPercent: Float,
        jitterMs: Float,
        waitingCall: WaitingCallNotice?,
        heldCall: HeldCallNotice?,
        isRecordingLocal: Bool,
        recordingElapsedSeconds: Int,
        isPeerRecording: Bool,
        peerRecordingName: String?,
        confId: String?,
        isConfHost: Bool,
        confParticipants: [ConfParticipantUi]
    )
    case ended(
        peerUuid: String,
        peerName: String,
        reason: CallEndReason,
        durationSeconds: Int
    )

    public var isInCall: Bool {
        switch self {
        case .outgoing, .incoming, .connected:
            return true
        case .idle, .ended:
            return false
        }
    }
}

public struct AudioDeviceItem: Identifiable, Equatable, Hashable, Sendable {
    public let id: UInt32
    public let uid: String
    public let name: String
    public let isInput: Bool
    public let isOutput: Bool
    public let isBluetooth: Bool

    public init(id: UInt32, uid: String, name: String, isInput: Bool, isOutput: Bool, isBluetooth: Bool) {
        self.id = id
        self.uid = uid
        self.name = name
        self.isInput = isInput
        self.isOutput = isOutput
        self.isBluetooth = isBluetooth
    }
}
