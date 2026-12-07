import SwiftUI

public struct ContactDetailSeed: Identifiable, Equatable {
    public var id: String { uuid }
    public let uuid: String
    public let networkName: String
    public let ip: String
    public let port: UInt16

    public init(uuid: String, networkName: String, ip: String, port: UInt16) {
        self.uuid = uuid
        self.networkName = networkName
        self.ip = ip
        self.port = port
    }
}

public struct ContactDetailSheet: View {
    public let seed: ContactDetailSeed
    @ObservedObject public var discoveryManager: DiscoveryManager
    @ObservedObject public var localStore: LocalStore
    @ObservedObject public var linkQualityTracker: LinkQualityTracker
    public let onCall: (String, String, String, UInt16) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var editingNickname = false
    @State private var nicknameDraft = ""
    @State private var confirmDelete = false

    private var savedContact: SavedContact? {
        localStore.savedContacts.first(where: { $0.uuid == seed.uuid })
    }

    private var livePeer: DiscoveredPeer? {
        discoveryManager.onlinePeers[seed.uuid]
    }

    private var networkName: String {
        livePeer?.name ?? savedContact?.displayName ?? seed.networkName
    }

    private var nickname: String {
        savedContact?.nickname ?? ""
    }

    private var effectiveName: String {
        let trim = nickname.trimmingCharacters(in: .whitespacesAndNewlines)
        return trim.isEmpty ? networkName : trim
    }

    private var resolvedIp: String {
        livePeer?.ip ?? savedContact?.lastKnownIp ?? seed.ip
    }

    private var resolvedPort: UInt16 {
        livePeer?.port ?? savedContact?.lastKnownPort ?? seed.port
    }

    private var isOnline: Bool {
        livePeer != nil
    }

    private var isStarred: Bool {
        savedContact?.isStarred == true
    }

    private var isMuted: Bool {
        savedContact?.isMuted == true
    }

    private var isBlocked: Bool {
        savedContact?.isBlocked == true
    }

    private var avatarColor: String? {
        savedContact?.avatarColor ?? livePeer?.avatarColor ?? localStore.resolvedAvatarColor(uuid: seed.uuid)
    }

    private var signalBars: Int? {
        guard isOnline && !isBlocked else { return nil }
        return linkQualityTracker.peerBars[seed.uuid] ?? 4
    }

    private var recentCalls: [CallHistoryEntry] {
        Array(localStore.recentCalls(forPeerUuid: seed.uuid).prefix(5))
    }

    public var body: some View {
        VStack(spacing: 0) {
            HStack {
                Spacer()
                Button("Done") { dismiss() }
                    .buttonStyle(.plain)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(LightPalette.textPrimary)
            }
            .padding(.horizontal, 16)
            .padding(.top, 12)
            .padding(.bottom, 4)

            ScrollView {
                VStack(spacing: 16) {
                    VStack(spacing: 8) {
                        InitialsAvatar(
                            name: effectiveName,
                            seed: seed.uuid,
                            size: 86,
                            isOnline: isOnline,
                            avatarColor: avatarColor
                        )
                        Text(effectiveName)
                            .font(.system(size: 22, weight: .bold))
                            .foregroundColor(LightPalette.textPrimary)
                            .multilineTextAlignment(.center)

                        if !nickname.isEmpty && nickname != networkName {
                            Text(networkName)
                                .font(.system(size: 12))
                                .foregroundColor(LightPalette.textSecondary)
                        }

                        HStack(spacing: 8) {
                            let statusLabel: String = {
                                if isBlocked { return "Blocked" }
                                if isOnline { return "Online" }
                                if let seen = savedContact?.lastSeenAt {
                                    return "Last seen \(formatCallTimestamp(seen))"
                                }
                                return "Offline"
                            }()
                            Text(statusLabel)
                                .font(.system(size: 12, weight: .medium))
                                .foregroundColor(isBlocked ? LightPalette.red : (isOnline ? LightPalette.green : LightPalette.textSecondary))
                            SignalBarsView(bars: signalBars)
                        }
                    }

                    HStack(spacing: 28) {
                        circleAction(
                            systemImage: "phone",
                            label: "Call",
                            background: isBlocked ? LightPalette.secondary : LightPalette.green,
                            foreground: isBlocked ? LightPalette.textTertiary : .white,
                            disabled: isBlocked || (resolvedIp.isEmpty && !isOnline)
                        ) {
                            dismiss()
                            onCall(seed.uuid, effectiveName, resolvedIp, resolvedPort)
                        }

                        circleAction(
                            systemImage: isStarred ? "star.fill" : "star",
                            label: isStarred ? "Starred" : "Favorite",
                            background: isStarred ? LightPalette.textPrimary : LightPalette.secondary,
                            foreground: isStarred ? .white : LightPalette.textPrimary
                        ) {
                            localStore.saveOrToggleStar(
                                uuid: seed.uuid,
                                name: networkName,
                                ip: resolvedIp,
                                port: resolvedPort,
                                starred: !isStarred,
                                avatarColor: avatarColor
                            )
                        }

                        circleAction(
                            systemImage: isMuted ? "bell.slash" : "bell",
                            label: isMuted ? "Muted" : "Mute",
                            background: isMuted ? LightPalette.textPrimary : LightPalette.secondary,
                            foreground: isMuted ? .white : LightPalette.textPrimary
                        ) {
                            localStore.setMuted(
                                uuid: seed.uuid,
                                nameHint: networkName,
                                ipHint: resolvedIp,
                                portHint: resolvedPort,
                                muted: !isMuted
                            )
                        }
                    }

                    LightCard {
                        if editingNickname {
                            HStack(spacing: 8) {
                                TextField("Local nickname", text: $nicknameDraft)
                                    .textFieldStyle(.plain)
                                    .font(.system(size: 13))
                                    .padding(.horizontal, 8)
                                    .padding(.vertical, 5)
                                    .background(Color.white)
                                    .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
                                    .overlay(RoundedRectangle(cornerRadius: 6).stroke(LightPalette.hairline, lineWidth: 0.5))
                                    .onSubmit { saveNickname() }

                                Button("Save") { saveNickname() }
                                    .buttonStyle(.plain)
                                    .font(.system(size: 12, weight: .semibold))
                                    .foregroundColor(LightPalette.green)

                                Button("Cancel") { editingNickname = false }
                                    .buttonStyle(.plain)
                                    .font(.system(size: 12))
                                    .foregroundColor(LightPalette.textSecondary)
                            }
                            .padding(.horizontal, 14)
                            .padding(.vertical, 10)
                        } else {
                            Button {
                                nicknameDraft = nickname
                                editingNickname = true
                            } label: {
                                rowLabel(
                                    icon: "pencil",
                                    title: "Local Nickname",
                                    trailing: nickname.isEmpty ? "Set nickname" : nickname,
                                    tint: LightPalette.textPrimary
                                )
                            }
                            .buttonStyle(.plain)
                        }

                        HairlineDivider(leadingPadding: 42)

                        Button {
                            localStore.setBlocked(
                                uuid: seed.uuid,
                                nameHint: networkName,
                                ipHint: resolvedIp,
                                portHint: resolvedPort,
                                blocked: !isBlocked
                            )
                        } label: {
                            rowLabel(
                                icon: "hand.raised",
                                title: isBlocked ? "Unblock Contact" : "Block Contact",
                                trailing: isBlocked ? "Auto-rejected" : nil,
                                tint: isBlocked ? LightPalette.textPrimary : LightPalette.red
                            )
                        }
                        .buttonStyle(.plain)

                        if savedContact != nil {
                            HairlineDivider(leadingPadding: 42)
                            Button {
                                confirmDelete = true
                            } label: {
                                rowLabel(
                                    icon: "trash",
                                    title: "Delete Contact",
                                    trailing: nil,
                                    tint: LightPalette.red
                                )
                            }
                            .buttonStyle(.plain)
                        }
                    }

                    LightCard {
                        VStack(alignment: .leading, spacing: 0) {
                            Text("RECENT CALLS")
                                .font(.system(size: 10, weight: .semibold))
                                .foregroundColor(LightPalette.textSecondary)
                                .padding(.horizontal, 14)
                                .padding(.top, 10)
                                .padding(.bottom, 6)

                            if recentCalls.isEmpty {
                                Text("No recent calls with \(effectiveName)")
                                    .font(.system(size: 12))
                                    .foregroundColor(LightPalette.textSecondary)
                                    .padding(.horizontal, 14)
                                    .padding(.bottom, 12)
                            } else {
                                ForEach(Array(recentCalls.enumerated()), id: \.element.id) { idx, entry in
                                    let isMissed = entry.direction == .missed
                                    HStack {
                                        Text(historyText(entry))
                                            .font(.system(size: 12))
                                            .foregroundColor(isMissed ? LightPalette.red : LightPalette.textPrimary)
                                        Spacer()
                                        Text(formatCallTimestamp(entry.timestamp))
                                            .font(.system(size: 11))
                                            .foregroundColor(LightPalette.textSecondary)
                                    }
                                    .padding(.horizontal, 14)
                                    .padding(.vertical, 8)
                                    if idx < recentCalls.count - 1 {
                                        HairlineDivider(leadingPadding: 14)
                                    }
                                }
                            }
                        }
                    }
                }
                .padding(.horizontal, 16)
                .padding(.bottom, 20)
            }
        }
        .frame(width: 340, height: 470)
        .background(LightPalette.background)
        .preferredColorScheme(.light)
        .alert("Delete Contact?", isPresented: $confirmDelete) {
            Button("Delete", role: .destructive) {
                localStore.deleteSavedContact(uuid: seed.uuid)
                dismiss()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("Remove \(effectiveName) from your saved contacts list?")
        }
    }

    private func saveNickname() {
        localStore.setNickname(
            uuid: seed.uuid,
            nameHint: networkName,
            ipHint: resolvedIp,
            portHint: resolvedPort,
            nickname: nicknameDraft
        )
        editingNickname = false
    }

    private func historyText(_ entry: CallHistoryEntry) -> String {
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

    private func circleAction(
        systemImage: String,
        label: String,
        background: Color,
        foreground: Color,
        disabled: Bool = false,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            VStack(spacing: 5) {
                Circle()
                    .fill(background)
                    .frame(width: 44, height: 44)
                    .overlay(Circle().stroke(LightPalette.hairline, lineWidth: 0.5))
                    .overlay(
                        Image(systemName: systemImage)
                            .font(.system(size: 17, weight: .medium))
                            .foregroundColor(foreground)
                    )
                Text(label)
                    .font(.system(size: 11, weight: .medium))
                    .foregroundColor(LightPalette.textSecondary)
            }
        }
        .buttonStyle(.plain)
        .disabled(disabled)
    }

    private func rowLabel(icon: String, title: String, trailing: String?, tint: Color) -> some View {
        HStack(spacing: 10) {
            Image(systemName: icon)
                .font(.system(size: 13))
                .foregroundColor(tint)
                .frame(width: 18)
            Text(title)
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(tint)
            Spacer()
            if let trailing, !trailing.isEmpty {
                Text(trailing)
                    .font(.system(size: 12))
                    .foregroundColor(LightPalette.textSecondary)
                    .lineLimit(1)
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 11)
        .contentShape(Rectangle())
    }
}
