import AppKit
import SwiftUI

public enum RecentsFilter: String, CaseIterable {
    case all = "All"
    case missed = "Missed"
}

private struct ContactListItem: Identifiable {
    var id: String { uuid }
    let uuid: String
    let displayName: String
    let networkName: String
    let ip: String
    let port: UInt16
    let isOnline: Bool
    let lastSeenAt: Date?
    let isBlocked: Bool
    let avatarColor: String?
    let signalBars: Int?
}

public struct ContactsView: View {
    @ObservedObject public var discoveryManager: DiscoveryManager
    @ObservedObject public var localStore: LocalStore
    @ObservedObject public var linkQualityTracker: LinkQualityTracker
    public let onCallPeer: (String, String, String, UInt16) -> Void
    public let onOpenContactDetail: (ContactDetailSeed) -> Void
    public let onOpenAddManual: () -> Void

    @State private var searchText: String = ""

    private var normalizedQuery: String {
        searchText.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    private var onlineItems: [ContactListItem] {
        let savedByUuid = Dictionary(uniqueKeysWithValues: localStore.savedContacts.map { ($0.uuid, $0) })
        return discoveryManager.onlinePeers.values
            .compactMap { peer -> ContactListItem? in
                let saved = savedByUuid[peer.uuid]
                if saved?.isBlocked == true { return nil }
                let effName = saved?.effectiveDisplayName(networkName: peer.name) ?? peer.name
                let color = saved?.avatarColor ?? peer.avatarColor
                let bars = linkQualityTracker.peerBars[peer.uuid] ?? 4
                return ContactListItem(
                    uuid: peer.uuid,
                    displayName: effName,
                    networkName: peer.name,
                    ip: peer.ip,
                    port: peer.port,
                    isOnline: true,
                    lastSeenAt: peer.lastSeenAt,
                    isBlocked: false,
                    avatarColor: color,
                    signalBars: bars
                )
            }
            .filter {
                normalizedQuery.isEmpty ||
                    $0.displayName.lowercased().contains(normalizedQuery) ||
                    $0.networkName.lowercased().contains(normalizedQuery)
            }
            .sorted { $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending }
    }

    private var groupedAlphabetical: [(key: String, items: [ContactListItem])] {
        var merged: [String: ContactListItem] = [:]
        for saved in localStore.savedContacts {
            let live = discoveryManager.onlinePeers[saved.uuid]
            let networkName = live?.name ?? saved.displayName
            let effName = saved.effectiveDisplayName(networkName: networkName)
            let isOnline = live != nil
            let bars: Int? = (isOnline && !saved.isBlocked) ? (linkQualityTracker.peerBars[saved.uuid] ?? 4) : nil
            merged[saved.uuid] = ContactListItem(
                uuid: saved.uuid,
                displayName: effName,
                networkName: networkName,
                ip: live?.ip ?? saved.lastKnownIp,
                port: live?.port ?? saved.lastKnownPort,
                isOnline: isOnline,
                lastSeenAt: live?.lastSeenAt ?? saved.lastSeenAt,
                isBlocked: saved.isBlocked,
                avatarColor: saved.avatarColor ?? live?.avatarColor,
                signalBars: bars
            )
        }
        for peer in discoveryManager.onlinePeers.values where merged[peer.uuid] == nil {
            merged[peer.uuid] = ContactListItem(
                uuid: peer.uuid,
                displayName: peer.name,
                networkName: peer.name,
                ip: peer.ip,
                port: peer.port,
                isOnline: true,
                lastSeenAt: peer.lastSeenAt,
                isBlocked: false,
                avatarColor: peer.avatarColor,
                signalBars: linkQualityTracker.peerBars[peer.uuid] ?? 4
            )
        }

        let filtered = merged.values.filter {
            normalizedQuery.isEmpty ||
                $0.displayName.lowercased().contains(normalizedQuery) ||
                $0.networkName.lowercased().contains(normalizedQuery)
        }
        let sorted = filtered.sorted {
            $0.displayName.localizedCaseInsensitiveCompare($1.displayName) == .orderedAscending
        }

        var buckets: [String: [ContactListItem]] = [:]
        for item in sorted {
            let first = item.displayName.trimmingCharacters(in: .whitespacesAndNewlines).first?.uppercased() ?? "#"
            let key = (first >= "A" && first <= "Z") ? first : "#"
            buckets[key, default: []].append(item)
        }
        return buckets.keys.sorted().map { ($0, buckets[$0] ?? []) }
    }

    public var body: some View {
        VStack(spacing: 0) {
            HStack(alignment: .center) {
                Text("Contacts")
                    .font(.system(size: 28, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                Spacer()
                Button {
                    discoveryManager.triggerManualRefresh()
                } label: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 13, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)
                        .frame(width: 30, height: 30)
                        .background(LightPalette.secondary)
                        .clipShape(Circle())
                        .overlay(Circle().stroke(LightPalette.hairline, lineWidth: 0.5))
                }
                .buttonStyle(.plain)
                .help("Refresh discovery")

                Button(action: onOpenAddManual) {
                    Image(systemName: "plus")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundColor(LightPalette.textPrimary)
                        .frame(width: 30, height: 30)
                        .background(LightPalette.secondary)
                        .clipShape(Circle())
                        .overlay(Circle().stroke(LightPalette.hairline, lineWidth: 0.5))
                }
                .buttonStyle(.plain)
                .help("Add contact manually")
            }
            .padding(.horizontal, 16)
            .padding(.top, 10)
            .padding(.bottom, 8)

            HStack(spacing: 6) {
                Image(systemName: "magnifyingglass")
                    .foregroundColor(LightPalette.textSecondary)
                    .font(.system(size: 13))
                TextField("Search", text: $searchText)
                    .textFieldStyle(.plain)
                    .font(.system(size: 13))
                if !searchText.isEmpty {
                    Button {
                        searchText = ""
                    } label: {
                        Image(systemName: "xmark.circle")
                            .foregroundColor(LightPalette.textTertiary)
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(.horizontal, 10)
            .padding(.vertical, 7)
            .background(LightPalette.searchBg)
            .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
            .padding(.horizontal, 16)
            .padding(.bottom, 6)

            if !discoveryManager.isLocalNetworkReady {
                HStack(spacing: 8) {
                    Image(systemName: "wifi.slash")
                        .foregroundColor(LightPalette.red)
                    Text("Connect to WiFi or Hotspot to discover nearby devices.")
                        .font(.system(size: 12))
                        .foregroundColor(LightPalette.textSecondary)
                    Spacer()
                }
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .background(LightPalette.secondary)
            }

            ScrollView {
                LazyVStack(alignment: .leading, spacing: 0, pinnedViews: [.sectionHeaders]) {
                    if !onlineItems.isEmpty {
                        Section {
                            ForEach(Array(onlineItems.enumerated()), id: \.element.id) { idx, item in
                                MinimalContactRow(
                                    item: item,
                                    onTapRow: {
                                        onOpenContactDetail(
                                            ContactDetailSeed(uuid: item.uuid, networkName: item.networkName, ip: item.ip, port: item.port)
                                        )
                                    },
                                    onCall: {
                                        onCallPeer(item.uuid, item.displayName, item.ip, item.port)
                                    }
                                )
                                if idx < onlineItems.count - 1 {
                                    HairlineDivider(leadingPadding: 64)
                                }
                            }
                        } header: {
                            stickySectionHeader("Online")
                        }
                    }

                    if groupedAlphabetical.isEmpty && onlineItems.isEmpty {
                        VStack(spacing: 8) {
                            Text(normalizedQuery.isEmpty ? "No contacts or nearby devices yet." : "No matching contacts")
                                .font(.system(size: 13))
                                .foregroundColor(LightPalette.textSecondary)
                        }
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 44)
                    } else {
                        ForEach(groupedAlphabetical, id: \.key) { section in
                            Section {
                                ForEach(Array(section.items.enumerated()), id: \.element.id) { idx, item in
                                    MinimalContactRow(
                                        item: item,
                                        onTapRow: {
                                            onOpenContactDetail(
                                                ContactDetailSeed(uuid: item.uuid, networkName: item.networkName, ip: item.ip, port: item.port)
                                            )
                                        },
                                        onCall: {
                                            onCallPeer(item.uuid, item.displayName, item.ip, item.port)
                                        }
                                    )
                                    if idx < section.items.count - 1 {
                                        HairlineDivider(leadingPadding: 64)
                                    }
                                }
                            } header: {
                                stickySectionHeader(section.key)
                            }
                        }
                    }
                }
                .padding(.bottom, 16)
            }
        }
        .background(LightPalette.background)
    }

    private func stickySectionHeader(_ title: String) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(title)
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(LightPalette.textSecondary)
                .padding(.horizontal, 16)
                .padding(.vertical, 6)
                .frame(maxWidth: .infinity, alignment: .leading)
                .background(LightPalette.background.opacity(0.96))
            HairlineDivider(leadingPadding: 16)
        }
    }
}

private struct MinimalContactRow: View {
    let item: ContactListItem
    let onTapRow: () -> Void
    let onCall: () -> Void

    private var subtitleText: String? {
        if item.isBlocked { return "Blocked" }
        if item.isOnline { return "online" }
        if let seen = item.lastSeenAt {
            return "last seen \(formatCallTimestamp(seen))"
        }
        return nil
    }

    var body: some View {
        HStack(spacing: 12) {
            InitialsAvatar(
                name: item.displayName,
                seed: item.uuid,
                size: 40,
                isOnline: item.isOnline ? true : nil,
                avatarColor: item.avatarColor
            )

            VStack(alignment: .leading, spacing: 2) {
                Text(item.displayName)
                    .font(.system(size: 14, weight: .medium))
                    .foregroundColor(item.isBlocked ? LightPalette.textTertiary : LightPalette.textPrimary)
                    .lineLimit(1)

                if let subtitleText {
                    Text(subtitleText)
                        .font(.system(size: 11))
                        .foregroundColor(item.isBlocked ? LightPalette.red : LightPalette.textTertiary)
                        .lineLimit(1)
                }
            }

            Spacer()

            SignalBarsView(bars: item.signalBars)

            if !item.isBlocked {
                Button(action: onCall) {
                    Image(systemName: "phone")
                        .font(.system(size: 14, weight: .regular))
                        .foregroundColor(LightPalette.green)
                        .frame(width: 28, height: 28)
                }
                .buttonStyle(.plain)
                .disabled(item.ip.isEmpty && !item.isOnline)
                .help("Call \(item.displayName)")
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .contentShape(Rectangle())
        .onTapGesture(perform: onTapRow)
    }
}

public struct HistoryView: View {
    @ObservedObject public var discoveryManager: DiscoveryManager
    @ObservedObject public var localStore: LocalStore
    @ObservedObject public var linkQualityTracker: LinkQualityTracker
    public let onCallBack: (CallHistoryEntry) -> Void
    public let onOpenContactDetail: (ContactDetailSeed) -> Void
    public var onOpenRecordings: () -> Void = {}

    @State private var filter: RecentsFilter = .all

    private var displayedEntries: [CallHistoryEntry] {
        switch filter {
        case .all:
            return localStore.callHistory
        case .missed:
            return localStore.callHistory.filter { $0.direction == .missed }
        }
    }

    public var body: some View {
        let savedByUuid = Dictionary(uniqueKeysWithValues: localStore.savedContacts.map { ($0.uuid, $0) })

        VStack(spacing: 0) {
            HStack {
                Text("Recents")
                    .font(.system(size: 28, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                Spacer()
                Button("Recordings") {
                    onOpenRecordings()
                }
                .buttonStyle(.plain)
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(LightPalette.green)
                .padding(.trailing, 8)
                if !localStore.callHistory.isEmpty {
                    Button("Clear") {
                        localStore.clearHistory()
                    }
                    .buttonStyle(.plain)
                    .font(.system(size: 13, weight: .medium))
                    .foregroundColor(LightPalette.textSecondary)
                }
            }
            .padding(.horizontal, 16)
            .padding(.top, 10)
            .padding(.bottom, 8)

            HStack(spacing: 3) {
                ForEach(RecentsFilter.allCases, id: \.self) { tab in
                    Button {
                        filter = tab
                    } label: {
                        Text(tab.rawValue)
                            .font(.system(size: 12, weight: filter == tab ? .semibold : .medium))
                            .foregroundColor(filter == tab ? LightPalette.textPrimary : LightPalette.textSecondary)
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 5)
                            .background(filter == tab ? LightPalette.background : Color.clear)
                            .clipShape(RoundedRectangle(cornerRadius: 7, style: .continuous))
                    }
                    .buttonStyle(.plain)
                }
            }
            .padding(3)
            .background(LightPalette.secondary)
            .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
            .padding(.horizontal, 16)
            .padding(.bottom, 8)

            if displayedEntries.isEmpty {
                Spacer()
                VStack(spacing: 6) {
                    Text(filter == .missed ? "No missed calls" : "No recent calls yet")
                        .font(.system(size: 14, weight: .medium))
                        .foregroundColor(LightPalette.textSecondary)
                    Text("Switch to Contacts to call a device on your WiFi.")
                        .font(.system(size: 12))
                        .foregroundColor(LightPalette.textTertiary)
                }
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(spacing: 0) {
                        ForEach(Array(displayedEntries.enumerated()), id: \.element.id) { idx, entry in
                            let saved = savedByUuid[entry.peerUuid]
                            let live = discoveryManager.onlinePeers[entry.peerUuid]
                            let isOnline = live != nil
                            let displayName = saved?.effectiveDisplayName(networkName: live?.name ?? entry.peerName)
                                ?? live?.name
                                ?? entry.peerName
                            let avatarColor = saved?.avatarColor ?? live?.avatarColor
                            let bars: Int? = (isOnline && saved?.isBlocked != true)
                                ? (linkQualityTracker.peerBars[entry.peerUuid] ?? 4)
                                : nil

                            HistoryEntryRow(
                                entry: entry,
                                displayName: displayName,
                                isOnline: isOnline,
                                avatarColor: avatarColor,
                                signalBars: bars,
                                onAvatarTap: {
                                    onOpenContactDetail(
                                        ContactDetailSeed(
                                            uuid: entry.peerUuid,
                                            networkName: live?.name ?? entry.peerName,
                                            ip: live?.ip ?? entry.peerIp,
                                            port: live?.port ?? entry.peerPort
                                        )
                                    )
                                },
                                onCallBack: { onCallBack(entry) },
                                onDelete: { localStore.deleteHistoryEntry(id: entry.id) }
                            )
                            if idx < displayedEntries.count - 1 {
                                HairlineDivider(leadingPadding: 64)
                            }
                        }
                    }
                    .padding(.bottom, 16)
                }
            }
        }
        .background(LightPalette.background)
    }
}

private struct HistoryEntryRow: View {
    let entry: CallHistoryEntry
    let displayName: String
    let isOnline: Bool
    let avatarColor: String?
    let signalBars: Int?
    let onAvatarTap: () -> Void
    let onCallBack: () -> Void
    let onDelete: () -> Void

    private var iconName: String {
        switch entry.direction {
        case .incoming: return "phone.arrow.down.left"
        case .outgoing: return "phone.arrow.up.right"
        case .missed: return "phone.down"
        }
    }

    private var label: String {
        let dir: String
        switch entry.direction {
        case .incoming: dir = "Incoming"
        case .outgoing: dir = "Outgoing"
        case .missed: dir = "Missed"
        }
        if entry.durationSeconds > 0 {
            return "\(dir) • \(formatDuration(entry.durationSeconds))"
        }
        return dir
    }

    var body: some View {
        HStack(spacing: 10) {
            InitialsAvatar(
                name: displayName,
                seed: entry.peerUuid,
                size: 38,
                isOnline: isOnline ? true : nil,
                avatarColor: avatarColor
            )
            .onTapGesture(perform: onAvatarTap)

            VStack(alignment: .leading, spacing: 2) {
                Text(displayName)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(entry.direction == .missed ? LightPalette.red : LightPalette.textPrimary)
                HStack(spacing: 4) {
                    Image(systemName: iconName)
                        .font(.system(size: 10))
                        .foregroundColor(entry.direction == .missed ? LightPalette.red : LightPalette.textTertiary)
                    Text(label)
                        .font(.system(size: 11))
                        .foregroundColor(LightPalette.textSecondary)
                }
            }

            Spacer()

            SignalBarsView(bars: signalBars)

            VStack(alignment: .trailing, spacing: 4) {
                Text(formatCallTimestamp(entry.timestamp))
                    .font(.system(size: 11))
                    .foregroundColor(LightPalette.textSecondary)
                HStack(spacing: 8) {
                    Button(action: onDelete) {
                        Image(systemName: "trash")
                            .font(.system(size: 11))
                            .foregroundColor(LightPalette.textTertiary)
                    }
                    .buttonStyle(.plain)
                    .help("Delete entry")

                    Button(action: onCallBack) {
                        Image(systemName: "phone")
                            .font(.system(size: 12, weight: .medium))
                            .foregroundColor(LightPalette.green)
                    }
                    .buttonStyle(.plain)
                    .help("Call back")
                }
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 9)
        .contentShape(Rectangle())
        .onTapGesture(perform: onCallBack)
        .contextMenu {
            Button("Contact Card", action: onAvatarTap)
            Button("Call Back", action: onCallBack)
            Divider()
            Button("Delete", role: .destructive, action: onDelete)
        }
    }
}
