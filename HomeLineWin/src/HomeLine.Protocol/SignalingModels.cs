using System.Text.Json.Serialization;

namespace HomeLine.Protocol;

[JsonConverter(typeof(JsonStringEnumConverter<BatteryMode>))]
public enum BatteryMode
{
    Fast,
    Balanced,
    Eco
}

[JsonConverter(typeof(JsonStringEnumConverter<AdapterPreferenceMode>))]
public enum AdapterPreferenceMode
{
    PhysicalFirst,
    PhysicalOnly,
    AllInterfaces
}

[JsonConverter(typeof(JsonStringEnumConverter<CallQuality>))]
public enum CallQuality
{
    Good,
    Fair,
    Poor
}

[JsonConverter(typeof(JsonStringEnumConverter<CallDirection>))]
public enum CallDirection
{
    Incoming,
    Outgoing,
    Missed
}

public enum CallEndReason
{
    Normal,
    Declined,
    Busy,
    MissedTimeout,
    DndSilenced,
    ConnectionLost,
    Failed
}

public static class CallEndReasonExtensions
{
    public static string GetLabel(this CallEndReason reason) => reason switch
    {
        CallEndReason.Normal => "Call Ended",
        CallEndReason.Declined => "Call Declined",
        CallEndReason.Busy => "Line Busy",
        CallEndReason.MissedTimeout => "No Answer",
        CallEndReason.DndSilenced => "Silenced (DND)",
        CallEndReason.ConnectionLost => "Connection Lost",
        CallEndReason.Failed => "Could Not Connect",
        _ => "Call Ended"
    };
}

[JsonConverter(typeof(JsonStringEnumConverter<DiscoverySource>))]
public enum DiscoverySource
{
    Mdns,
    Udp,
    Gossip,
    Manual,
    Cache,
    Scan
}

public enum AdapterKind
{
    Wifi,
    Ethernet,
    Virtual
}

public sealed record NetworkAdapterInfo(
    string Id,
    string Name,
    string Description,
    AdapterKind Kind,
    string IpAddress,
    string SubnetMask,
    string DirectedBroadcast,
    string? GatewayIp,
    bool IsHotspot,
    int? LinkSpeedMbps);

public sealed record CallCapabilities(
    IReadOnlyList<string> Codecs,
    bool Fec = true,
    bool Relay = true)
{
    public static CallCapabilities DefaultV2 { get; } = new(["opus", "pcm16"], Fec: true, Relay: true);
    public static CallCapabilities LegacyV1 { get; } = new(["pcm16"], Fec: false, Relay: false);

    public bool Equals(CallCapabilities? other) =>
        other is not null &&
        Fec == other.Fec &&
        Relay == other.Relay &&
        Codecs.SequenceEqual(other.Codecs, StringComparer.Ordinal);

    public override int GetHashCode()
    {
        var hc = new HashCode();
        hc.Add(Fec);
        hc.Add(Relay);
        foreach (var c in Codecs) hc.Add(c, StringComparer.Ordinal);
        return hc.ToHashCode();
    }
}

public sealed record ConfMember(string Uuid, string Name);

public sealed record GossipPeerEntry(
    string Uuid,
    string Name,
    IReadOnlyList<string> Ips,
    ushort Port,
    long Ts)
{
    public bool Equals(GossipPeerEntry? other) =>
        other is not null &&
        string.Equals(Uuid, other.Uuid, StringComparison.Ordinal) &&
        string.Equals(Name, other.Name, StringComparison.Ordinal) &&
        Port == other.Port &&
        Ts == other.Ts &&
        Ips.SequenceEqual(other.Ips, StringComparer.Ordinal);

    public override int GetHashCode()
    {
        var hc = new HashCode();
        hc.Add(Uuid, StringComparer.Ordinal);
        hc.Add(Name, StringComparer.Ordinal);
        hc.Add(Port);
        hc.Add(Ts);
        foreach (var ip in Ips) hc.Add(ip, StringComparer.Ordinal);
        return hc.ToHashCode();
    }
}

public sealed record DiscoveredPeer
{
    public required string Uuid { get; init; }
    public required string Name { get; init; }
    public required string Ip { get; init; }
    public ushort Port { get; init; } = ProtocolConstants.TcpSignalingPort;
    public DateTimeOffset LastSeenAt { get; init; } = DateTimeOffset.UtcNow;
    public DiscoverySource Source { get; init; } = DiscoverySource.Udp;
    public IReadOnlyList<string> AllIps { get; init; } = [];
    public int ProtocolVersion { get; init; } = ProtocolConstants.ProtocolVersion;
    public string? BridgeUuid { get; init; }
    public string? BridgeName { get; init; }
    public bool IsHotspotPeer { get; init; }
    public string? AvatarColor { get; init; }
    public int? RssiDbm { get; init; }
}

public sealed record ManualPeerPayload(
    string? Uuid,
    string Name,
    string Ip,
    ushort Port);

public abstract record SignalingMessage(int Version);

public sealed record HeartbeatPacket(
    int Version,
    string Uuid,
    string Name,
    ushort Port,
    long? Ts = null,
    int? Rssi = null,
    string? Color = null);

public sealed record InviteMessage(
    string Uuid,
    string Name,
    ushort AudioPort,
    string CallId,
    CallCapabilities? Caps,
    string? Via = null,
    string? TargetUuid = null,
    string? ConfId = null,
    string? HostUuid = null,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record RingingMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record WaitingMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record AcceptMessage(
    string CallId,
    ushort AudioPort,
    CallCapabilities? Caps = null,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record RejectMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record BusyMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record EndMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record HoldMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record ResumeMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record RecMessage(
    string CallId,
    bool On,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record AddMessage(
    string CallId,
    string Uuid,
    string Name,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record ConfMessage(
    string ConfId,
    IReadOnlyList<ConfMember> Members,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version)
{
    public bool Equals(ConfMessage? other) =>
        other is not null &&
        Version == other.Version &&
        string.Equals(ConfId, other.ConfId, StringComparison.Ordinal) &&
        Members.SequenceEqual(other.Members);

    public override int GetHashCode()
    {
        var hc = new HashCode();
        hc.Add(Version);
        hc.Add(ConfId, StringComparer.Ordinal);
        foreach (var m in Members) hc.Add(m);
        return hc.ToHashCode();
    }
}

public sealed record LeaveMessage(
    string CallId,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record PingMessage(
    string CallId,
    long? Ts = null,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record PongMessage(
    string CallId,
    long? Ts = null,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record HelloMessage(
    string Uuid,
    string Name,
    string? Color = null,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record PeersMessage(
    int Hop,
    IReadOnlyList<GossipPeerEntry> List,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version)
{
    public bool Equals(PeersMessage? other) =>
        other is not null &&
        Version == other.Version &&
        Hop == other.Hop &&
        List.SequenceEqual(other.List);

    public override int GetHashCode()
    {
        var hc = new HashCode();
        hc.Add(Version);
        hc.Add(Hop);
        foreach (var p in List) hc.Add(p);
        return hc.ToHashCode();
    }
}

public sealed record WhoAmIMessage(
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);

public sealed record IAmMessage(
    string Uuid,
    string Name,
    ushort Port,
    int Version = ProtocolConstants.ProtocolVersion) : SignalingMessage(Version);
