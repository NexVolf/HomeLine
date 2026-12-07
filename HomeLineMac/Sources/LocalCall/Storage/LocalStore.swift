import Foundation

@MainActor
public final class LocalStore: ObservableObject {
    @Published public private(set) var savedContacts: [SavedContact] = []
    @Published public private(set) var callHistory: [CallHistoryEntry] = []

    private var peerCache: [String: CachedPeer] = [:]

    private let baseDirectory: URL
    private let ioQueue = DispatchQueue(label: "com.localcall.mac.store", qos: .utility)

    private var contactsURL: URL { baseDirectory.appendingPathComponent("contacts.json") }
    private var peerCacheURL: URL { baseDirectory.appendingPathComponent("peer_cache.json") }
    private var historyURL: URL { baseDirectory.appendingPathComponent("history.json") }

    public init(baseDirectory: URL? = nil, loadSynchronously: Bool = false) {
        if let baseDirectory {
            self.baseDirectory = baseDirectory
        } else {
            let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
                ?? URL(fileURLWithPath: NSTemporaryDirectory())
            self.baseDirectory = appSupport.appendingPathComponent(AppConstants.storageDirectoryName, isDirectory: true)
        }
        if loadSynchronously {
            try? FileManager.default.createDirectory(at: self.baseDirectory, withIntermediateDirectories: true)
            let snapshot = Self.readSnapshot(contactsURL: contactsURL, peerCacheURL: peerCacheURL, historyURL: historyURL)
            self.savedContacts = snapshot.contacts
            self.peerCache = snapshot.peers
            self.callHistory = snapshot.history
            sortContacts()
        }
    }

    public func loadInitialDataAsync(completion: (([CachedPeer], [SavedContact]) -> Void)? = nil) {
        let dir = baseDirectory
        let cURL = contactsURL
        let pURL = peerCacheURL
        let hURL = historyURL

        ioQueue.async { [weak self] in
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let snapshot = Self.readSnapshot(contactsURL: cURL, peerCacheURL: pURL, historyURL: hURL)

            Task { @MainActor [weak self] in
                guard let self else { return }
                // Merge in case writes already started before async load completed
                if self.savedContacts.isEmpty && !snapshot.contacts.isEmpty {
                    self.savedContacts = snapshot.contacts
                    self.sortContacts()
                }
                for (uuid, cached) in snapshot.peers where self.peerCache[uuid] == nil {
                    self.peerCache[uuid] = cached
                }
                if self.callHistory.isEmpty && !snapshot.history.isEmpty {
                    self.callHistory = snapshot.history
                }
                completion?(Array(self.peerCache.values), self.savedContacts)
            }
        }
    }

    public func cacheDiscoveredPeer(_ peer: DiscoveredPeer) {
        let prevColor = peerCache[peer.uuid]?.avatarColor
        let mergedColor = peer.avatarColor ?? prevColor
        peerCache[peer.uuid] = CachedPeer(
            uuid: peer.uuid,
            displayName: peer.name,
            ip: peer.ip,
            port: peer.port,
            lastSeenAt: peer.lastSeenAt,
            avatarColor: mergedColor
        )
        persistPeerCache()

        if let idx = savedContacts.firstIndex(where: { $0.uuid == peer.uuid }) {
            var updated = savedContacts[idx]
            let changed = updated.displayName != peer.name ||
                updated.lastKnownIp != peer.ip ||
                updated.lastKnownPort != peer.port ||
                (mergedColor != nil && updated.avatarColor != mergedColor)
            updated.displayName = peer.name
            updated.lastKnownIp = peer.ip
            updated.lastKnownPort = peer.port
            updated.lastSeenAt = peer.lastSeenAt
            if let mergedColor { updated.avatarColor = mergedColor }
            updated.updatedAt = Date()
            savedContacts[idx] = updated
            if changed {
                persistContacts()
            }
        }
    }

    public func updateAvatarColor(uuid: String, color: String?) {
        guard let color, !color.isEmpty else { return }
        if var cached = peerCache[uuid], cached.avatarColor != color {
            cached.avatarColor = color
            peerCache[uuid] = cached
            persistPeerCache()
        }
        if let idx = savedContacts.firstIndex(where: { $0.uuid == uuid }),
           savedContacts[idx].avatarColor != color {
            savedContacts[idx].avatarColor = color
            persistContacts()
        }
    }

    public func cachedPeerList() -> [CachedPeer] {
        Array(peerCache.values)
    }

    public func resolveEndpoint(uuid: String) -> (ip: String, port: UInt16, name: String)? {
        if let contact = savedContacts.first(where: { $0.uuid == uuid }), !contact.lastKnownIp.isEmpty {
            return (contact.lastKnownIp, contact.lastKnownPort, contact.displayName)
        }
        if let cached = peerCache[uuid], !cached.ip.isEmpty {
            return (cached.ip, cached.port, cached.displayName)
        }
        return nil
    }

    public func saveOrToggleStar(
        uuid: String,
        name: String,
        ip: String,
        port: UInt16,
        starred: Bool,
        isManual: Bool = false,
        avatarColor: String? = nil
    ) {
        let now = Date()
        let resolvedColor = avatarColor ?? peerCache[uuid]?.avatarColor
        if let idx = savedContacts.firstIndex(where: { $0.uuid == uuid }) {
            var existing = savedContacts[idx]
            if !name.isEmpty { existing.displayName = name }
            if !ip.isEmpty { existing.lastKnownIp = ip }
            if port > 0 { existing.lastKnownPort = port }
            existing.isStarred = starred
            existing.isManual = existing.isManual || isManual
            if let resolvedColor { existing.avatarColor = resolvedColor }
            existing.updatedAt = now
            savedContacts[idx] = existing
        } else {
            savedContacts.append(
                SavedContact(
                    uuid: uuid,
                    displayName: name,
                    lastKnownIp: ip,
                    lastKnownPort: port,
                    isStarred: starred,
                    isManual: isManual,
                    lastSeenAt: now,
                    updatedAt: now,
                    avatarColor: resolvedColor
                )
            )
        }
        sortContacts()
        persistContacts()
    }

    public func setNickname(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: UInt16,
        nickname: String
    ) {
        var contact = ensureSavedContact(uuid: uuid, nameHint: nameHint, ipHint: ipHint, portHint: portHint)
        contact.nickname = String(nickname.trimmingCharacters(in: .whitespacesAndNewlines).prefix(32))
        contact.updatedAt = Date()
        replaceContact(contact)
    }

    public func setMuted(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: UInt16,
        muted: Bool
    ) {
        var contact = ensureSavedContact(uuid: uuid, nameHint: nameHint, ipHint: ipHint, portHint: portHint)
        contact.isMuted = muted
        contact.updatedAt = Date()
        replaceContact(contact)
    }

    public func setBlocked(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: UInt16,
        blocked: Bool
    ) {
        var contact = ensureSavedContact(uuid: uuid, nameHint: nameHint, ipHint: ipHint, portHint: portHint)
        contact.isBlocked = blocked
        contact.updatedAt = Date()
        replaceContact(contact)
    }

    public func isBlocked(uuid: String) -> Bool {
        savedContacts.first(where: { $0.uuid == uuid })?.isBlocked == true
    }

    public func isMuted(uuid: String) -> Bool {
        savedContacts.first(where: { $0.uuid == uuid })?.isMuted == true
    }

    public func effectiveName(uuid: String, networkName: String) -> String {
        if let saved = savedContacts.first(where: { $0.uuid == uuid }) {
            return saved.effectiveDisplayName(networkName: networkName)
        }
        return networkName
    }

    public func resolvedAvatarColor(uuid: String) -> String? {
        savedContacts.first(where: { $0.uuid == uuid })?.avatarColor
            ?? peerCache[uuid]?.avatarColor
    }

    public func recentCalls(forPeerUuid uuid: String) -> [CallHistoryEntry] {
        Array(callHistory.filter { $0.peerUuid == uuid }.prefix(20))
    }

    private func ensureSavedContact(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: UInt16
    ) -> SavedContact {
        if let existing = savedContacts.first(where: { $0.uuid == uuid }) {
            return existing
        }
        let cached = peerCache[uuid]
        let now = Date()
        let created = SavedContact(
            uuid: uuid,
            displayName: nameHint.isEmpty ? (cached?.displayName ?? "Device") : nameHint,
            lastKnownIp: ipHint.isEmpty ? (cached?.ip ?? "") : ipHint,
            lastKnownPort: portHint > 0 ? portHint : (cached?.port ?? AppConstants.tcpSignalingPort),
            isStarred: false,
            isManual: false,
            lastSeenAt: cached?.lastSeenAt ?? now,
            updatedAt: now,
            avatarColor: cached?.avatarColor
        )
        savedContacts.append(created)
        return created
    }

    private func replaceContact(_ updated: SavedContact) {
        if let idx = savedContacts.firstIndex(where: { $0.uuid == updated.uuid }) {
            savedContacts[idx] = updated
        } else {
            savedContacts.append(updated)
        }
        sortContacts()
        persistContacts()
    }

    public func deleteSavedContact(uuid: String) {
        savedContacts.removeAll { $0.uuid == uuid }
        persistContacts()
    }

    public func logCall(
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: UInt16,
        direction: CallDirection,
        durationSeconds: Int = 0
    ) {
        let entry = CallHistoryEntry(
            peerUuid: peerUuid,
            peerName: peerName,
            peerIp: peerIp,
            peerPort: peerPort,
            direction: direction,
            timestamp: Date(),
            durationSeconds: durationSeconds
        )
        callHistory.insert(entry, at: 0)
        if callHistory.count > AppConstants.maxHistoryEntries {
            callHistory = Array(callHistory.prefix(AppConstants.maxHistoryEntries))
        }
        persistHistory()
    }

    public func deleteHistoryEntry(id: UUID) {
        callHistory.removeAll { $0.id == id }
        persistHistory()
    }

    public func clearHistory() {
        callHistory.removeAll()
        persistHistory()
    }

    private func sortContacts() {
        savedContacts.sort {
            if $0.isStarred != $1.isStarred {
                return $0.isStarred && !$1.isStarred
            }
            return $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending
        }
    }

    private struct LoadedSnapshot {
        let contacts: [SavedContact]
        let peers: [String: CachedPeer]
        let history: [CallHistoryEntry]
    }

    nonisolated private static func readSnapshot(contactsURL: URL, peerCacheURL: URL, historyURL: URL) -> LoadedSnapshot {
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601

        let contacts: [SavedContact]
        if let data = try? Data(contentsOf: contactsURL),
           let decoded = try? decoder.decode([SavedContact].self, from: data) {
            contacts = decoded
        } else {
            contacts = []
        }

        let peers: [String: CachedPeer]
        if let data = try? Data(contentsOf: peerCacheURL),
           let decoded = try? decoder.decode([CachedPeer].self, from: data) {
            var dict: [String: CachedPeer] = [:]
            for item in decoded {
                dict[item.uuid] = item
            }
            peers = dict
        } else {
            peers = [:]
        }

        let history: [CallHistoryEntry]
        if let data = try? Data(contentsOf: historyURL),
           let decoded = try? decoder.decode([CallHistoryEntry].self, from: data) {
            history = Array(decoded.prefix(AppConstants.maxHistoryEntries))
        } else {
            history = []
        }

        return LoadedSnapshot(contacts: contacts, peers: peers, history: history)
    }

    private func persistContacts() {
        let snapshot = savedContacts
        let url = contactsURL
        ioQueue.async {
            Self.writeJSON(snapshot, to: url)
        }
    }

    private func persistPeerCache() {
        let snapshot = Array(peerCache.values)
        let url = peerCacheURL
        ioQueue.async {
            Self.writeJSON(snapshot, to: url)
        }
    }

    private func persistHistory() {
        let snapshot = callHistory
        let url = historyURL
        ioQueue.async {
            Self.writeJSON(snapshot, to: url)
        }
    }

    nonisolated private static func writeJSON<T: Encodable>(_ value: T, to url: URL) {
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .iso8601
        guard let data = try? encoder.encode(value) else { return }
        try? data.write(to: url, options: .atomic)
    }
}
