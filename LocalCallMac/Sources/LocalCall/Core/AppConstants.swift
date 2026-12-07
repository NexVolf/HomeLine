import Foundation

public enum AppConstants {
    public static let appName = "HomeLine"
    /// Preserves existing local contacts, UUID, settings, and logs across the app display rename.
    public static let storageDirectoryName = "LocalCall"
    public static let bundleIdentifier = "com.localcall.mac"
    public static let bonjourServiceType = "_localcall._tcp"
    public static let protocolVersionV1 = 1
    public static let protocolVersion = 2
    public static let maxGossipHop = 2
    public static let udpDiscoveryPort: UInt16 = 45454
    public static let tcpSignalingPort: UInt16 = 45455
    public static let directConnectTimeoutSeconds: TimeInterval = 3.0
    public static let answerTimeoutSeconds: TimeInterval = 30.0
    public static let signalingPingIntervalSeconds: TimeInterval = 5.0
    public static let signalingSilenceTimeoutSeconds: TimeInterval = 15.0
    public static let gossipIntervalSeconds: TimeInterval = 30.0
    public static let gossipExpirySeconds: TimeInterval = 300.0
    public static let maxHistoryEntries = 200
}
