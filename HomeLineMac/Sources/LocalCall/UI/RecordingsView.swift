import AVFoundation
import AppKit
import SwiftUI

public struct RecordingsView: View {
    public let directoryURL: URL
    public let onBack: () -> Void

    @State private var recordings: [SavedRecordingItem] = []
    @State private var playingURL: URL?
    @State private var isPaused = false
    @State private var progress: Double = 0
    @State private var playerDelegateHolder = PlayerBox()
    @State private var pollTimer: Timer?
    @State private var renameTarget: SavedRecordingItem?
    @State private var renameDraft: String = ""

    public init(directoryURL: URL, onBack: @escaping () -> Void) {
        self.directoryURL = directoryURL
        self.onBack = onBack
    }

    public var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 10) {
                Button(action: {
                    stopPlayback()
                    onBack()
                }) {
                    Image(systemName: "chevron.left")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(LightPalette.textPrimary)
                        .frame(width: 28, height: 28)
                        .background(LightPalette.secondary)
                        .clipShape(Circle())
                }
                .buttonStyle(.plain)

                Text("Recordings")
                    .font(.system(size: 20, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)

                Spacer()

                Button("Open Folder") {
                    try? FileManager.default.createDirectory(at: directoryURL, withIntermediateDirectories: true)
                    NSWorkspace.shared.open(directoryURL)
                }
                .buttonStyle(.plain)
                .font(.system(size: 11, weight: .medium))
                .foregroundColor(LightPalette.textSecondary)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)

            HairlineDivider()

            if recordings.isEmpty {
                Spacer()
                VStack(spacing: 6) {
                    Text("No call recordings yet")
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(LightPalette.textPrimary)
                    Text("Click Record during a call to save audio.")
                        .font(.system(size: 12))
                        .foregroundColor(LightPalette.textSecondary)
                }
                .padding(24)
                Spacer()
            } else {
                ScrollView {
                    LazyVStack(spacing: 8) {
                        ForEach(recordings) { item in
                            recordingRow(item)
                        }
                    }
                    .padding(14)
                }
            }
        }
        .background(LightPalette.background)
        .onAppear { reloadList() }
        .onDisappear { stopPlayback() }
        .sheet(item: $renameTarget) { target in
            VStack(alignment: .leading, spacing: 12) {
                Text("Rename Recording")
                    .font(.system(size: 16, weight: .bold))
                    .foregroundColor(LightPalette.textPrimary)
                TextField("Name", text: $renameDraft)
                    .textFieldStyle(.roundedBorder)
                HStack {
                    Spacer()
                    Button("Cancel") { renameTarget = nil }
                    Button("Save") {
                        if playingURL == target.url { stopPlayback() }
                        _ = CallRecorder.renameRecording(at: target.url, to: renameDraft)
                        renameTarget = nil
                        reloadList()
                    }
                    .buttonStyle(.borderedProminent)
                }
            }
            .padding(18)
            .frame(width: 300)
            .preferredColorScheme(.light)
        }
    }

    private func recordingRow(_ item: SavedRecordingItem) -> some View {
        let isCurrent = playingURL == item.url
        let isPlayingNow = isCurrent && !isPaused

        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                Button {
                    togglePlay(item)
                } label: {
                    Image(systemName: isPlayingNow ? "pause.fill" : "play.fill")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundColor(.white)
                        .frame(width: 30, height: 30)
                        .background(isPlayingNow ? LightPalette.red : LightPalette.green)
                        .clipShape(Circle())
                }
                .buttonStyle(.plain)

                VStack(alignment: .leading, spacing: 2) {
                    Text(item.displayName)
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(LightPalette.textPrimary)
                        .lineLimit(1)
                    Text("\(formatCallTimestamp(item.createdAt)) • \(formatDuration(item.durationSeconds)) • \(formatSize(item.sizeBytes))")
                        .font(.system(size: 11))
                        .foregroundColor(LightPalette.textSecondary)
                }

                Spacer()

                Button {
                    CallRecorder.revealInFinder(url: item.url)
                } label: {
                    Image(systemName: "folder")
                        .font(.system(size: 12))
                        .foregroundColor(LightPalette.textSecondary)
                }
                .buttonStyle(.plain)
                .help("Reveal in Finder")

                Button {
                    renameDraft = item.displayName
                    renameTarget = item
                } label: {
                    Image(systemName: "pencil")
                        .font(.system(size: 12))
                        .foregroundColor(LightPalette.textSecondary)
                }
                .buttonStyle(.plain)
                .help("Rename")

                Button {
                    if playingURL == item.url { stopPlayback() }
                    _ = CallRecorder.deleteRecording(at: item.url)
                    reloadList()
                } label: {
                    Image(systemName: "trash")
                        .font(.system(size: 12))
                        .foregroundColor(LightPalette.red)
                }
                .buttonStyle(.plain)
                .help("Delete")
            }

            if isCurrent {
                ProgressView(value: progress)
                    .tint(LightPalette.green)
            }
        }
        .padding(10)
        .background(LightPalette.secondary)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .stroke(LightPalette.hairline, lineWidth: 0.5)
        )
    }

    private func reloadList() {
        recordings = CallRecorder.listRecordings(in: directoryURL)
    }

    private func togglePlay(_ item: SavedRecordingItem) {
        if playingURL == item.url, let p = playerDelegateHolder.player {
            if p.isPlaying {
                p.pause()
                isPaused = true
            } else {
                p.play()
                isPaused = false
            }
            return
        }

        stopPlayback()
        guard let player = try? AVAudioPlayer(contentsOf: item.url) else { return }
        playerDelegateHolder.onFinished = {
            DispatchQueue.main.async {
                stopPlayback()
            }
        }
        player.delegate = playerDelegateHolder
        player.prepareToPlay()
        player.play()
        playerDelegateHolder.player = player
        playingURL = item.url
        isPaused = false
        progress = 0

        pollTimer = Timer.scheduledTimer(withTimeInterval: 0.2, repeats: true) { _ in
            guard let p = playerDelegateHolder.player, p.duration > 0 else { return }
            progress = min(max(p.currentPositionCompat / p.duration, 0), 1)
        }
    }

    private func stopPlayback() {
        pollTimer?.invalidate()
        pollTimer = nil
        playerDelegateHolder.player?.stop()
        playerDelegateHolder.player = nil
        playingURL = nil
        isPaused = false
        progress = 0
    }

    private func formatSize(_ bytes: Int64) -> String {
        let kb = Double(bytes) / 1024.0
        if kb >= 1024.0 {
            return String(format: "%.1f MB", kb / 1024.0)
        }
        return String(format: "%.0f KB", max(1, kb))
    }

    private final class PlayerBox: NSObject, AVAudioPlayerDelegate {
        var player: AVAudioPlayer?
        var onFinished: (() -> Void)?

        func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
            onFinished?()
        }
    }
}

private extension AVAudioPlayer {
    var currentPositionCompat: TimeInterval { currentTime }
}
