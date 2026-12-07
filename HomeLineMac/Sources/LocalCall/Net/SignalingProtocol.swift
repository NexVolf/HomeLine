import Foundation

public struct CallCapabilities: Equatable, Sendable {
    public let codecs: [String]
    public let fec: Bool
    public let relay: Bool

    public init(codecs: [String] = ["opus", "pcm16"], fec: Bool = true, relay: Bool = true) {
        self.codecs = codecs
        self.fec = fec
        self.relay = relay
    }
}

public struct GossipPeerEntry: Equatable, Sendable {
    public let uuid: String
    public let name: String
    public let ips: [String]
    public let port: UInt16
    public let ts: Int64

    public init(uuid: String, name: String, ips: [String], port: UInt16, ts: Int64) {
        self.uuid = uuid
        self.name = name
        self.ips = ips
        self.port = port
        self.ts = ts
    }
}

public struct ConfMember: Equatable, Hashable, Sendable {
    public let uuid: String
    public let name: String

    public init(uuid: String, name: String) {
        self.uuid = uuid
        self.name = name
    }
}

public enum SignalingMessage: Equatable, Sendable {
    case invite(
        uuid: String,
        name: String,
        audioPort: UInt16,
        callId: String,
        caps: CallCapabilities?,
        via: String?,
        targetUuid: String?,
        confId: String? = nil,
        hostUuid: String? = nil,
        version: Int
    )
    case ringing(callId: String, version: Int)
    case waiting(callId: String, version: Int)
    case accept(callId: String, audioPort: UInt16, caps: CallCapabilities?, version: Int)
    case reject(callId: String, version: Int)
    case busy(callId: String, version: Int)
    case end(callId: String, version: Int)
    case hold(callId: String, version: Int)
    case resume(callId: String, version: Int)
    case rec(callId: String, on: Bool, version: Int)
    case add(callId: String, uuid: String, name: String, version: Int)
    case conf(confId: String, members: [ConfMember], version: Int)
    case leave(callId: String, version: Int)
    case ping(callId: String, version: Int, ts: Int64? = nil)
    case pong(callId: String, version: Int, ts: Int64? = nil)
    case hello(uuid: String, name: String, color: String?, version: Int)
    case peers(hop: Int, list: [GossipPeerEntry], version: Int)
    case whoami(version: Int)
    case iam(uuid: String, name: String, port: UInt16, version: Int)

    public var versionValue: Int {
        switch self {
        case let .invite(_, _, _, _, _, _, _, _, _, v),
             let .ringing(_, v),
             let .waiting(_, v),
             let .accept(_, _, _, v),
             let .reject(_, v),
             let .busy(_, v),
             let .end(_, v),
             let .hold(_, v),
             let .resume(_, v),
             let .rec(_, _, v),
             let .add(_, _, _, v),
             let .conf(_, _, v),
             let .leave(_, v),
             let .ping(_, v, _),
             let .pong(_, v, _),
             let .hello(_, _, _, v),
             let .peers(_, _, v),
             let .whoami(v),
             let .iam(_, _, _, v):
            return v
        }
    }
}

public struct DiscoveryHeartbeat: Equatable, Sendable {
    public let type: String
    public let version: Int
    public let uuid: String
    public let name: String
    public let port: UInt16
    public let ts: Int64?
    public let rssi: Int?
    public let color: String?

    public init(
        type: String,
        version: Int,
        uuid: String,
        name: String,
        port: UInt16,
        ts: Int64? = nil,
        rssi: Int? = nil,
        color: String? = nil
    ) {
        self.type = type
        self.version = version
        self.uuid = uuid
        self.name = name
        self.port = port
        self.ts = ts
        self.rssi = rssi
        self.color = color
    }
}

public enum SignalingCodec {
    public static func normalizeHexColor(_ raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines),
              trimmed.range(of: #"^#[0-9A-Fa-f]{6}$"#, options: .regularExpression) != nil
        else { return nil }
        return trimmed.uppercased()
    }

    public static func chooseCodec(callerCodecs: [String], calleeCodecs: [String]) -> String {
        let calleeSet = Set(calleeCodecs.map { $0.lowercased() })
        for codec in callerCodecs {
            let lower = codec.lowercased()
            if calleeSet.contains(lower) {
                return lower
            }
        }
        return "pcm16"
    }

    public static func encode(_ message: SignalingMessage) -> Data? {
        var dict: [String: Any] = ["v": message.versionValue]
        switch message {
        case let .invite(uuid, name, audioPort, callId, caps, via, targetUuid, confId, hostUuid, _):
            dict["t"] = "INVITE"
            dict["uuid"] = uuid
            dict["name"] = name
            dict["audioPort"] = Int(audioPort)
            dict["callId"] = callId
            if let caps {
                dict["caps"] = ["codecs": caps.codecs, "fec": caps.fec, "relay": caps.relay]
            }
            if let via, !via.isEmpty { dict["via"] = via }
            if let targetUuid, !targetUuid.isEmpty { dict["to"] = targetUuid }
            if let confId, !confId.isEmpty { dict["conf"] = confId }
            if let hostUuid, !hostUuid.isEmpty { dict["host"] = hostUuid }
        case let .ringing(callId, _):
            dict["t"] = "RINGING"
            dict["callId"] = callId
        case let .waiting(callId, _):
            dict["t"] = "WAITING"
            dict["callId"] = callId
        case let .accept(callId, audioPort, caps, _):
            dict["t"] = "ACCEPT"
            dict["callId"] = callId
            dict["audioPort"] = Int(audioPort)
            if let caps {
                dict["caps"] = ["codecs": caps.codecs, "fec": caps.fec, "relay": caps.relay]
            }
        case let .reject(callId, _):
            dict["t"] = "REJECT"
            dict["callId"] = callId
        case let .busy(callId, _):
            dict["t"] = "BUSY"
            dict["callId"] = callId
        case let .end(callId, _):
            dict["t"] = "END"
            dict["callId"] = callId
        case let .hold(callId, _):
            dict["t"] = "HOLD"
            dict["callId"] = callId
        case let .resume(callId, _):
            dict["t"] = "RESUME"
            dict["callId"] = callId
        case let .rec(callId, on, _):
            dict["t"] = "REC"
            dict["callId"] = callId
            dict["on"] = on
        case let .add(callId, uuid, name, _):
            dict["t"] = "ADD"
            dict["callId"] = callId
            dict["uuid"] = uuid
            dict["name"] = name
        case let .conf(confId, members, _):
            dict["t"] = "CONF"
            dict["confId"] = confId
            dict["members"] = members.prefix(16).map { member -> [String: Any] in
                [
                    "uuid": member.uuid,
                    "name": member.name
                ]
            }
        case let .leave(callId, _):
            dict["t"] = "LEAVE"
            dict["callId"] = callId
        case let .ping(callId, _, ts):
            dict["t"] = "PING"
            dict["callId"] = callId
            if let ts { dict["ts"] = ts }
        case let .pong(callId, _, ts):
            dict["t"] = "PONG"
            dict["callId"] = callId
            if let ts { dict["ts"] = ts }
        case let .hello(uuid, name, color, _):
            dict["t"] = "HELLO"
            dict["uuid"] = uuid
            dict["name"] = name
            if let normalized = normalizeHexColor(color) {
                dict["color"] = normalized
            }
        case let .peers(hop, list, _):
            dict["t"] = "PEERS"
            dict["hop"] = hop
            dict["list"] = list.map { entry -> [String: Any] in
                [
                    "uuid": entry.uuid,
                    "name": entry.name,
                    "ips": entry.ips,
                    "port": Int(entry.port),
                    "ts": entry.ts
                ]
            }
        case .whoami:
            dict["t"] = "WHOAMI"
        case let .iam(uuid, name, port, _):
            dict["t"] = "IAM"
            dict["uuid"] = uuid
            dict["name"] = name
            dict["port"] = Int(port)
        }
        return try? JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys])
    }

    public static func encodeLine(_ message: SignalingMessage) -> Data? {
        guard var data = encode(message) else { return nil }
        data.append(0x0A)
        return data
    }

    public static func decode(line: Data) -> SignalingMessage? {
        guard line.count <= 65_536,
              let str = String(data: line, encoding: .utf8)?
                  .trimmingCharacters(in: .whitespacesAndNewlines),
              !str.isEmpty,
              let raw = str.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: raw)) as? [String: Any]
        else { return nil }

        guard let version = (obj["v"] as? NSNumber)?.intValue,
              (version == AppConstants.protocolVersionV1 || version == AppConstants.protocolVersion),
              let type = (obj["t"] as? String)?.uppercased()
        else { return nil }

        switch type {
        case "INVITE":
            guard let uuid = nonEmpty(obj["uuid"]),
                  let callId = nonEmpty(obj["callId"]),
                  let portNum = (obj["audioPort"] as? NSNumber)?.intValue,
                  (1...65535).contains(portNum)
            else { return nil }
            let name = nonEmpty(obj["name"]) ?? "HomeLine User"
            let caps = (obj["caps"] as? [String: Any]).map(decodeCaps)
            let via = nonEmpty(obj["via"])
            let target = nonEmpty(obj["to"])
            let confId = nonEmpty(obj["conf"])
            let hostUuid = nonEmpty(obj["host"])
            return .invite(
                uuid: uuid,
                name: name,
                audioPort: UInt16(portNum),
                callId: callId,
                caps: caps,
                via: via,
                targetUuid: target,
                confId: confId,
                hostUuid: hostUuid,
                version: version
            )
        case "RINGING":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .ringing(callId: callId, version: version)
        case "WAITING":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .waiting(callId: callId, version: version)
        case "ACCEPT":
            guard let callId = nonEmpty(obj["callId"]),
                  let portNum = (obj["audioPort"] as? NSNumber)?.intValue,
                  (1...65535).contains(portNum)
            else { return nil }
            let caps = (obj["caps"] as? [String: Any]).map(decodeCaps)
            return .accept(callId: callId, audioPort: UInt16(portNum), caps: caps, version: version)
        case "REJECT":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .reject(callId: callId, version: version)
        case "BUSY":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .busy(callId: callId, version: version)
        case "END":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .end(callId: callId, version: version)
        case "HOLD":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .hold(callId: callId, version: version)
        case "RESUME":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .resume(callId: callId, version: version)
        case "REC":
            guard let callId = nonEmpty(obj["callId"]),
                  let on = obj["on"] as? Bool
            else { return nil }
            return .rec(callId: callId, on: on, version: version)
        case "ADD":
            guard let callId = nonEmpty(obj["callId"]),
                  let uuid = nonEmpty(obj["uuid"])
            else { return nil }
            let name = nonEmpty(obj["name"]) ?? "HomeLine User"
            return .add(callId: callId, uuid: uuid, name: name, version: version)
        case "CONF":
            guard let confId = nonEmpty(obj["confId"]),
                  let arr = obj["members"] as? [[String: Any]]
            else { return nil }
            var members: [ConfMember] = []
            for item in arr.prefix(16) {
                guard let uuid = nonEmpty(item["uuid"]) else { continue }
                let name = nonEmpty(item["name"]) ?? "HomeLine User"
                members.append(ConfMember(uuid: uuid, name: name))
            }
            return .conf(confId: confId, members: members, version: version)
        case "LEAVE":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            return .leave(callId: callId, version: version)
        case "PING":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            let ts = (obj["ts"] as? NSNumber)?.int64Value
            return .ping(callId: callId, version: version, ts: ts)
        case "PONG":
            guard let callId = nonEmpty(obj["callId"]) else { return nil }
            let ts = (obj["ts"] as? NSNumber)?.int64Value
            return .pong(callId: callId, version: version, ts: ts)
        case "HELLO":
            guard let uuid = nonEmpty(obj["uuid"]) else { return nil }
            let name = nonEmpty(obj["name"]) ?? "HomeLine User"
            let color = normalizeHexColor(obj["color"] as? String)
            return .hello(uuid: uuid, name: name, color: color, version: version)
        case "PEERS":
            guard let hop = (obj["hop"] as? NSNumber)?.intValue,
                  (1...AppConstants.maxGossipHop).contains(hop),
                  let arr = obj["list"] as? [[String: Any]]
            else { return nil }
            var entries: [GossipPeerEntry] = []
            for item in arr.prefix(128) {
                guard let uuid = nonEmpty(item["uuid"]),
                      let ips = (item["ips"] as? [String])?.filter({ PeerQrCodec.isValidIPv4($0) }),
                      !ips.isEmpty
                else { continue }
                let name = nonEmpty(item["name"]) ?? "HomeLine User"
                let portNum = (item["port"] as? NSNumber)?.intValue ?? Int(AppConstants.tcpSignalingPort)
                let tsVal = (item["ts"] as? NSNumber)?.int64Value ?? 0
                if (1...65535).contains(portNum) && tsVal > 0 {
                    entries.append(GossipPeerEntry(uuid: uuid, name: name, ips: ips, port: UInt16(portNum), ts: tsVal))
                }
            }
            return .peers(hop: hop, list: entries, version: version)
        case "WHOAMI":
            return .whoami(version: version)
        case "IAM":
            guard let uuid = nonEmpty(obj["uuid"]) else { return nil }
            let name = nonEmpty(obj["name"]) ?? "HomeLine User"
            let portNum = (obj["port"] as? NSNumber)?.intValue ?? Int(AppConstants.tcpSignalingPort)
            guard (1...65535).contains(portNum) else { return nil }
            return .iam(uuid: uuid, name: name, port: UInt16(portNum), version: version)
        default:
            return nil
        }
    }

    public static func encodeDiscoveryHeartbeat(
        uuid: String,
        name: String,
        port: UInt16 = AppConstants.tcpSignalingPort,
        version: Int = AppConstants.protocolVersion,
        ts: Int64? = nil,
        rssi: Int? = nil,
        color: String? = nil
    ) -> Data? {
        var payload: [String: Any] = [
            "t": "HB",
            "v": version,
            "uuid": uuid,
            "name": name,
            "port": Int(port)
        ]
        if let ts { payload["ts"] = ts }
        if let rssi { payload["rssi"] = rssi }
        if let normalized = normalizeHexColor(color) {
            payload["color"] = normalized
        }
        return try? JSONSerialization.data(withJSONObject: payload, options: [.sortedKeys])
    }

    public static func decodeDiscoveryHeartbeat(_ data: Data) -> DiscoveryHeartbeat? {
        guard data.count <= 4096,
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let version = (obj["v"] as? NSNumber)?.intValue,
              (version == AppConstants.protocolVersionV1 || version == AppConstants.protocolVersion),
              let type = (obj["t"] as? String)?.uppercased(), type == "HB",
              let uuid = nonEmpty(obj["uuid"])
        else { return nil }
        let name = nonEmpty(obj["name"]) ?? "HomeLine User"
        let portNum = (obj["port"] as? NSNumber)?.intValue ?? Int(AppConstants.tcpSignalingPort)
        guard (1...65535).contains(portNum) else { return nil }
        let ts = (obj["ts"] as? NSNumber)?.int64Value
        let rssi = (obj["rssi"] as? NSNumber)?.intValue
        let color = normalizeHexColor(obj["color"] as? String)
        return DiscoveryHeartbeat(
            type: type,
            version: version,
            uuid: uuid,
            name: name,
            port: UInt16(portNum),
            ts: ts,
            rssi: rssi,
            color: color
        )
    }

    private static func decodeCaps(_ dict: [String: Any]) -> CallCapabilities {
        let codecs = ((dict["codecs"] as? [String]) ?? []).map { $0.lowercased() }.filter { !$0.isEmpty }
        return CallCapabilities(
            codecs: codecs.isEmpty ? ["pcm16"] : codecs,
            fec: (dict["fec"] as? Bool) ?? false,
            relay: (dict["relay"] as? Bool) ?? false
        )
    }

    private static func nonEmpty(_ value: Any?) -> String? {
        guard let str = (value as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !str.isEmpty
        else { return nil }
        return str
    }
}

public enum PeerQrCodec {
    public static func encodeQrPayload(
        uuid: String,
        name: String,
        ip: String,
        port: UInt16 = AppConstants.tcpSignalingPort
    ) -> String {
        let dict: [String: Any] = [
            "app": "homeline",
            "v": AppConstants.protocolVersion,
            "uuid": uuid,
            "name": name,
            "ip": ip,
            "port": Int(port)
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: dict, options: [.sortedKeys]),
              let str = String(data: data, encoding: .utf8)
        else { return "" }
        return str
    }

    public static func parsePayload(_ raw: String) -> ManualPeerPayload? {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }

        if text.hasPrefix("{"),
           let data = text.data(using: .utf8),
           let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] {
            guard let ip = (obj["ip"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  isValidIPv4(ip)
            else { return nil }
            let uuid = (obj["uuid"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
            let rawName = (obj["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let resolvedName = rawName.isEmpty ? ip : rawName
            let portNum = (obj["port"] as? NSNumber)?.intValue ?? Int(AppConstants.tcpSignalingPort)
            let port = UInt16(min(max(portNum, 1), 65535))
            return ManualPeerPayload(
                uuid: (uuid?.isEmpty == false) ? uuid : nil,
                name: resolvedName,
                ip: ip,
                port: port
            )
        }

        if text.lowercased().hasPrefix("homeline://") || text.lowercased().hasPrefix("localcall://"),
           let comps = URLComponents(string: text) {
            let items = Dictionary(uniqueKeysWithValues: (comps.queryItems ?? []).map { ($0.name, $0.value ?? "") })
            guard let ip = items["ip"]?.trimmingCharacters(in: .whitespacesAndNewlines),
                  isValidIPv4(ip)
            else { return nil }
            let uuid = items["uuid"]?.trimmingCharacters(in: .whitespacesAndNewlines)
            let rawName = items["name"]?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
            let resolvedName = rawName.isEmpty ? ip : rawName
            let portInt = Int(items["port"] ?? "") ?? Int(AppConstants.tcpSignalingPort)
            let port = UInt16(min(max(portInt, 1), 65535))
            return ManualPeerPayload(
                uuid: (uuid?.isEmpty == false) ? uuid : nil,
                name: resolvedName,
                ip: ip,
                port: port
            )
        }

        let parts = text.split(separator: ":", maxSplits: 1).map(String.init)
        guard let firstPart = parts.first else { return nil }
        let ip = firstPart.trimmingCharacters(in: .whitespacesAndNewlines)
        guard isValidIPv4(ip) else { return nil }
        let portInt = parts.count > 1 ? (Int(parts[1].trimmingCharacters(in: .whitespacesAndNewlines)) ?? Int(AppConstants.tcpSignalingPort)) : Int(AppConstants.tcpSignalingPort)
        let port = UInt16(min(max(portInt, 1), 65535))
        return ManualPeerPayload(uuid: nil, name: ip, ip: ip, port: port)
    }

    public static func isValidIPv4(_ ip: String) -> Bool {
        var addr = in_addr()
        return ip.withCString { inet_pton(AF_INET, $0, &addr) } == 1
    }
}
