import Darwin
import dnssd
import Foundation
import Network
import SystemConfiguration
#if canImport(CoreWLAN)
import CoreWLAN
#endif

public enum NetworkInterfaceHelper {
    public static func activeIPv4Interfaces() -> [ActiveNetworkInterface] {
        var ifaddrPtr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddrPtr) == 0, let firstAddr = ifaddrPtr else {
            return []
        }
        defer { freeifaddrs(ifaddrPtr) }

        var list: [ActiveNetworkInterface] = []
        var seen = Set<String>()
        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            let iface = current.pointee
            let flags = Int32(iface.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0

            if isUp && !isLoopback, let sa = iface.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) {
                let name = String(cString: iface.ifa_name)
                let lower = name.lowercased()
                if !lower.hasPrefix("utun"), !lower.hasPrefix("ipsec"),
                   let ip = ipv4String(from: sa),
                   !ip.hasPrefix("169.254.") {
                    let key = "\(name):\(ip)"
                    if !seen.contains(key) {
                        seen.insert(key)
                        let isHotspot = lower.hasPrefix("bridge") || lower.hasPrefix("ap") || isHotspotIP(ip)
                        list.append(ActiveNetworkInterface(name: name, ip: ip, isHotspot: isHotspot))
                    }
                }
            }
            ptr = iface.ifa_next
        }
        return list.sorted { a, b in
            if a.name == "en0" && b.name != "en0" { return true }
            if b.name == "en0" && a.name != "en0" { return false }
            return a.name < b.name
        }
    }

    public static func isHotspotIP(_ ip: String) -> Bool {
        ip.hasPrefix("192.168.43.") ||
            ip.hasPrefix("192.168.49.") ||
            ip.hasPrefix("172.20.10.")
    }

    public static func currentWifiRssiDbm() -> Int? {
#if canImport(CoreWLAN)
        guard let iface = CWWiFiClient.shared().interface() else { return nil }
        let rssi = iface.rssiValue()
        if (-120 ... -1).contains(rssi) {
            return rssi
        }
#endif
        return nil
    }

    public static func localIPv4Address() -> String? {
        let interfaces = activeIPv4Interfaces()
        if let en0 = interfaces.first(where: { $0.name == "en0" }) {
            return en0.ip
        }
        if let en = interfaces.first(where: { $0.name.hasPrefix("en") }) {
            return en.ip
        }
        return interfaces.first?.ip
    }

    public static func allLocalIPv4Addresses() -> Set<String> {
        Set(activeIPv4Interfaces().map(\.ip))
    }

    public static func sockaddrIn(ip: String, port: UInt16 = AppConstants.udpDiscoveryPort) -> sockaddr_in? {
        var addr = in_addr()
        guard inet_pton(AF_INET, ip, &addr) == 1 else { return nil }
        var sin = sockaddr_in()
        sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        sin.sin_family = sa_family_t(AF_INET)
        sin.sin_port = port.bigEndian
        sin.sin_addr = addr
        return sin
    }

    /// Stage 2: broadcast addresses on EVERY active non-loopback IPv4 interface (including bridge/hotspot).
    public static func subnetBroadcastAddresses(port: UInt16 = AppConstants.udpDiscoveryPort) -> [sockaddr_in] {
        var ifaddrPtr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddrPtr) == 0, let firstAddr = ifaddrPtr else {
            return []
        }
        defer { freeifaddrs(ifaddrPtr) }

        var results: [sockaddr_in] = []
        var seen = Set<UInt32>()

        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            let iface = current.pointee
            let flags = Int32(iface.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            let hasBroadcast = (flags & IFF_BROADCAST) != 0
            let name = String(cString: iface.ifa_name).lowercased()

            if isUp && !isLoopback && !name.hasPrefix("utun") && !name.hasPrefix("ipsec"),
               let sa = iface.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET) {
                var targetSin: sockaddr_in?
                if hasBroadcast, let bcast = iface.ifa_dstaddr, bcast.pointee.sa_family == UInt8(AF_INET) {
                    var sin = bcast.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee }
                    sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    sin.sin_port = port.bigEndian
                    targetSin = sin
                } else if let maskPtr = iface.ifa_netmask, maskPtr.pointee.sa_family == UInt8(AF_INET) {
                    let ipAddr = sa.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr.s_addr }
                    let maskAddr = maskPtr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr.s_addr }
                    let bcastAddr = ipAddr | ~maskAddr
                    var sin = sockaddr_in()
                    sin.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
                    sin.sin_family = sa_family_t(AF_INET)
                    sin.sin_port = port.bigEndian
                    sin.sin_addr = in_addr(s_addr: bcastAddr)
                    targetSin = sin
                } else if let ip = ipv4String(from: sa) {
                    let parts = ip.split(separator: ".")
                    if parts.count == 4, let sin = sockaddrIn(ip: "\(parts[0]).\(parts[1]).\(parts[2]).255", port: port) {
                        targetSin = sin
                    }
                }

                if let sin = targetSin, sin.sin_addr.s_addr != 0 && !seen.contains(sin.sin_addr.s_addr) {
                    seen.insert(sin.sin_addr.s_addr)
                    results.append(sin)
                }
            }
            ptr = iface.ifa_next
        }
        return results
    }

    public static func defaultGatewayIPv4() -> String? {
        guard let storeValue = SCDynamicStoreCopyValue(nil, "State:/Network/Global/IPv4" as CFString) as? [String: Any],
              let router = storeValue["Router"] as? String,
              PeerQrCodec.isValidIPv4(router) else {
            return nil
        }
        return router
    }

    /// Stage 4: mobile hotspot AP gateways + system default gateway + active `.1` gateways.
    public static func hotspotAndGatewayAddresses(port: UInt16 = AppConstants.udpDiscoveryPort) -> [sockaddr_in] {
        let localIps = allLocalIPv4Addresses()
        var candidateIps = ["192.168.43.1", "192.168.49.1", "172.20.10.1"]
        if let gw = defaultGatewayIPv4() {
            candidateIps.append(gw)
        }
        for local in localIps {
            let parts = local.split(separator: ".")
            if parts.count == 4 {
                candidateIps.append("\(parts[0]).\(parts[1]).\(parts[2]).1")
            }
        }

        var results: [sockaddr_in] = []
        var seen = Set<UInt32>()
        for ip in candidateIps where !localIps.contains(ip) {
            if let sin = sockaddrIn(ip: ip, port: port), !seen.contains(sin.sin_addr.s_addr) {
                seen.insert(sin.sin_addr.s_addr)
                results.append(sin)
            }
        }
        return results
    }

    /// Stage 3: enumerated `/24` unicast targets across active IPv4 interfaces (excluding self).
    public static func subnetSlash24Addresses(port: UInt16 = AppConstants.udpDiscoveryPort, maxHosts: Int = 512) -> [sockaddr_in] {
        var ifaddrPtr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddrPtr) == 0, let firstAddr = ifaddrPtr else {
            return []
        }
        defer { freeifaddrs(ifaddrPtr) }

        let localIps = allLocalIPv4Addresses()
        var prefixes: [String] = []
        var seenPrefixes = Set<String>()

        var ptr: UnsafeMutablePointer<ifaddrs>? = firstAddr
        while let current = ptr {
            let iface = current.pointee
            let flags = Int32(iface.ifa_flags)
            let isUp = (flags & IFF_UP) != 0
            let isLoopback = (flags & IFF_LOOPBACK) != 0
            let name = String(cString: iface.ifa_name).lowercased()

            if isUp && !isLoopback && !name.hasPrefix("utun") && !name.hasPrefix("ipsec"),
               let sa = iface.ifa_addr, sa.pointee.sa_family == UInt8(AF_INET),
               let ip = ipv4String(from: sa), !ip.hasPrefix("169.254.") {
                var allow = true
                if let maskPtr = iface.ifa_netmask, maskPtr.pointee.sa_family == UInt8(AF_INET) {
                    let maskHost = UInt32(bigEndian: maskPtr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr.s_addr })
                    if maskHost.nonzeroBitCount < 20 {
                        allow = false
                    }
                }
                if allow {
                    let parts = ip.split(separator: ".")
                    if parts.count == 4 {
                        let prefix = "\(parts[0]).\(parts[1]).\(parts[2])"
                        if !seenPrefixes.contains(prefix) {
                            seenPrefixes.insert(prefix)
                            prefixes.append(prefix)
                        }
                    }
                }
            }
            ptr = iface.ifa_next
        }

        var results: [sockaddr_in] = []
        var seen = Set<UInt32>()
        for prefix in prefixes {
            for host in 1...254 {
                if results.count >= maxHosts { return results }
                let ip = "\(prefix).\(host)"
                if localIps.contains(ip) { continue }
                if let sin = sockaddrIn(ip: ip, port: port), !seen.contains(sin.sin_addr.s_addr) {
                    seen.insert(sin.sin_addr.s_addr)
                    results.append(sin)
                }
            }
        }
        return results
    }

    public static func ipv4String(from sockaddrPtr: UnsafePointer<sockaddr>) -> String? {
        guard sockaddrPtr.pointee.sa_family == UInt8(AF_INET) else { return nil }
        return sockaddrPtr.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { sin in
            var addr = sin.pointee.sin_addr
            var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            guard inet_ntop(AF_INET, &addr, &buf, socklen_t(INET_ADDRSTRLEN)) != nil else {
                return nil
            }
            return String(cString: buf)
        }
    }

    public static func normalizeIPv4Endpoint(_ endpoint: NWEndpoint?) -> (ip: String, port: UInt16)? {
        guard let endpoint else { return nil }
        if case let .hostPort(host, port) = endpoint {
            var raw: String
            switch host {
            case let .ipv4(addr):
                raw = addr.debugDescription
            case let .ipv6(addr):
                raw = addr.debugDescription
            case let .name(name, _):
                raw = name
            @unknown default:
                return nil
            }
            if let pct = raw.firstIndex(of: "%") {
                raw = String(raw[..<pct])
            }
            if raw.lowercased().hasPrefix("::ffff:") {
                raw = String(raw.dropFirst(7))
            }
            if PeerQrCodec.isValidIPv4(raw) {
                return (raw, port.rawValue)
            }
        }
        return nil
    }
}

/// Resolves a Bonjour service endpoint purely via mDNSResponder (without opening a TCP socket).
public final class BonjourIPv4Resolver: @unchecked Sendable {
    private final class ContextBox {
        let queue: DispatchQueue
        var resolveRef: DNSServiceRef?
        var addrRef: DNSServiceRef?
        var completed = false
        var timeoutItem: DispatchWorkItem?
        let completion: (String?, UInt16?) -> Void
        var resolvedPort: UInt16 = AppConstants.tcpSignalingPort
        var selfRetain: Unmanaged<ContextBox>?

        init(queue: DispatchQueue, completion: @escaping (String?, UInt16?) -> Void) {
            self.queue = queue
            self.completion = completion
        }

        func finish(ip: String?, port: UInt16?) {
            guard !completed else { return }
            completed = true
            timeoutItem?.cancel()
            timeoutItem = nil
            if let addrRef {
                DNSServiceRefDeallocate(addrRef)
                self.addrRef = nil
            }
            if let resolveRef {
                DNSServiceRefDeallocate(resolveRef)
                self.resolveRef = nil
            }
            completion(ip, port)
            let held = selfRetain
            selfRetain = nil
            held?.release()
        }
    }

    private let queue = DispatchQueue(label: "com.localcall.mac.dnssd", qos: .utility)

    public func resolve(
        name: String,
        type: String,
        domain: String,
        timeout: TimeInterval = 4.0,
        completion: @escaping (String?, UInt16?) -> Void
    ) {
        queue.async {
            let box = ContextBox(queue: self.queue, completion: completion)
            let retained = Unmanaged.passRetained(box)
            box.selfRetain = retained
            let boxPtr = retained.toOpaque()

            let work = DispatchWorkItem { [weak box] in
                box?.finish(ip: nil, port: nil)
            }
            box.timeoutItem = work
            self.queue.asyncAfter(deadline: .now() + timeout, execute: work)

            var ref: DNSServiceRef?
            let err = DNSServiceResolve(
                &ref,
                0,
                0,
                name,
                type,
                domain,
                { _, _, interfaceIndex, errorCode, _, hostTarget, portBigEndian, _, _, context in
                    guard let context else { return }
                    let box = Unmanaged<ContextBox>.fromOpaque(context).takeUnretainedValue()
                    guard !box.completed, errorCode == kDNSServiceErr_NoError, let hostTarget else {
                        box.finish(ip: nil, port: nil)
                        return
                    }
                    let port = UInt16(bigEndian: portBigEndian)
                    box.resolvedPort = port > 0 ? port : AppConstants.tcpSignalingPort
                    let targetHost = String(cString: hostTarget)

                    if let rRef = box.resolveRef {
                        DNSServiceRefDeallocate(rRef)
                        box.resolveRef = nil
                    }

                    var addrRef: DNSServiceRef?
                    let addrErr = DNSServiceGetAddrInfo(
                        &addrRef,
                        0,
                        interfaceIndex,
                        DNSServiceProtocol(kDNSServiceProtocol_IPv4),
                        targetHost,
                        { _, flags, _, errCode, _, sockaddrPtr, _, ctx in
                            guard let ctx else { return }
                            let innerBox = Unmanaged<ContextBox>.fromOpaque(ctx).takeUnretainedValue()
                            guard !innerBox.completed else { return }
                            guard errCode == kDNSServiceErr_NoError, let sockaddrPtr else {
                                if (flags & UInt32(kDNSServiceFlagsMoreComing)) == 0 {
                                    innerBox.finish(ip: nil, port: nil)
                                }
                                return
                            }
                            if let ip = NetworkInterfaceHelper.ipv4String(from: sockaddrPtr) {
                                innerBox.finish(ip: ip, port: innerBox.resolvedPort)
                            } else if (flags & UInt32(kDNSServiceFlagsMoreComing)) == 0 {
                                innerBox.finish(ip: nil, port: nil)
                            }
                        },
                        context
                    )
                    if addrErr == kDNSServiceErr_NoError, let addrRef {
                        box.addrRef = addrRef
                        DNSServiceSetDispatchQueue(addrRef, box.queue)
                    } else {
                        box.finish(ip: nil, port: nil)
                    }
                },
                boxPtr
            )

            if err == kDNSServiceErr_NoError, let ref {
                box.resolveRef = ref
                DNSServiceSetDispatchQueue(ref, self.queue)
            } else {
                box.finish(ip: nil, port: nil)
            }
        }
    }
}
