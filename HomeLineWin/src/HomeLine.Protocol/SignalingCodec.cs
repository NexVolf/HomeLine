using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;

namespace HomeLine.Protocol;

public static class SignalingCodec
{
    public static string ChooseCodec(IReadOnlyList<string>? callerCodecs, IReadOnlyList<string>? calleeCodecs)
    {
        if (callerCodecs is null || calleeCodecs is null)
        {
            return "pcm16";
        }

        var calleeSet = new HashSet<string>(
            calleeCodecs.Select(static c => c.Trim().ToLowerInvariant()),
            StringComparer.Ordinal);

        foreach (var candidate in callerCodecs)
        {
            var normalized = candidate.Trim().ToLowerInvariant();
            if (calleeSet.Contains(normalized))
            {
                return normalized;
            }
        }

        return "pcm16";
    }

    public static byte[] EncodeMessageLine(SignalingMessage message)
    {
        var json = EncodeMessageJson(message);
        return Encoding.UTF8.GetBytes(json + "\n");
    }

    public static string EncodeMessageJson(SignalingMessage message)
    {
        using var stream = new MemoryStream(256);
        using (var writer = new Utf8JsonWriter(stream))
        {
            writer.WriteStartObject();
            writer.WriteNumber("v", message.Version);

            switch (message)
            {
                case InviteMessage m:
                    writer.WriteString("t", "INVITE");
                    writer.WriteString("uuid", m.Uuid);
                    writer.WriteString("name", m.Name);
                    writer.WriteNumber("audioPort", m.AudioPort);
                    writer.WriteString("callId", m.CallId);
                    if (m.Caps is not null)
                    {
                        WriteCaps(writer, m.Caps);
                    }
                    if (!string.IsNullOrEmpty(m.Via))
                    {
                        writer.WriteString("via", m.Via);
                    }
                    if (!string.IsNullOrEmpty(m.TargetUuid))
                    {
                        writer.WriteString("to", m.TargetUuid);
                    }
                    if (!string.IsNullOrEmpty(m.ConfId))
                    {
                        writer.WriteString("conf", m.ConfId);
                    }
                    if (!string.IsNullOrEmpty(m.HostUuid))
                    {
                        writer.WriteString("host", m.HostUuid);
                    }
                    break;

                case RingingMessage m:
                    writer.WriteString("t", "RINGING");
                    writer.WriteString("callId", m.CallId);
                    break;

                case WaitingMessage m:
                    writer.WriteString("t", "WAITING");
                    writer.WriteString("callId", m.CallId);
                    break;

                case AcceptMessage m:
                    writer.WriteString("t", "ACCEPT");
                    writer.WriteString("callId", m.CallId);
                    writer.WriteNumber("audioPort", m.AudioPort);
                    if (m.Caps is not null)
                    {
                        WriteCaps(writer, m.Caps);
                    }
                    break;

                case RejectMessage m:
                    writer.WriteString("t", "REJECT");
                    writer.WriteString("callId", m.CallId);
                    break;

                case BusyMessage m:
                    writer.WriteString("t", "BUSY");
                    writer.WriteString("callId", m.CallId);
                    break;

                case EndMessage m:
                    writer.WriteString("t", "END");
                    writer.WriteString("callId", m.CallId);
                    break;

                case HoldMessage m:
                    writer.WriteString("t", "HOLD");
                    writer.WriteString("callId", m.CallId);
                    break;

                case ResumeMessage m:
                    writer.WriteString("t", "RESUME");
                    writer.WriteString("callId", m.CallId);
                    break;

                case RecMessage m:
                    writer.WriteString("t", "REC");
                    writer.WriteString("callId", m.CallId);
                    writer.WriteBoolean("on", m.On);
                    break;

                case AddMessage m:
                    writer.WriteString("t", "ADD");
                    writer.WriteString("callId", m.CallId);
                    writer.WriteString("uuid", m.Uuid);
                    writer.WriteString("name", m.Name);
                    break;

                case ConfMessage m:
                    writer.WriteString("t", "CONF");
                    writer.WriteString("confId", m.ConfId);
                    writer.WriteStartArray("members");
                    var maxCount = Math.Min(m.Members.Count, ProtocolConstants.MaxConferenceWireMembers);
                    for (var i = 0; i < maxCount; i++)
                    {
                        writer.WriteStartObject();
                        writer.WriteString("uuid", m.Members[i].Uuid);
                        writer.WriteString("name", m.Members[i].Name);
                        writer.WriteEndObject();
                    }
                    writer.WriteEndArray();
                    break;

                case LeaveMessage m:
                    writer.WriteString("t", "LEAVE");
                    writer.WriteString("callId", m.CallId);
                    break;

                case PingMessage m:
                    writer.WriteString("t", "PING");
                    writer.WriteString("callId", m.CallId);
                    if (m.Ts.HasValue)
                    {
                        writer.WriteNumber("ts", m.Ts.Value);
                    }
                    break;

                case PongMessage m:
                    writer.WriteString("t", "PONG");
                    writer.WriteString("callId", m.CallId);
                    if (m.Ts.HasValue)
                    {
                        writer.WriteNumber("ts", m.Ts.Value);
                    }
                    break;

                case HelloMessage m:
                    writer.WriteString("t", "HELLO");
                    writer.WriteString("uuid", m.Uuid);
                    writer.WriteString("name", m.Name);
                    if (ProtocolConstants.NormalizeHexColor(m.Color) is { } normColor)
                    {
                        writer.WriteString("color", normColor);
                    }
                    break;

                case PeersMessage m:
                    writer.WriteString("t", "PEERS");
                    writer.WriteNumber("hop", Math.Clamp(m.Hop, 1, ProtocolConstants.MaxGossipHop));
                    writer.WriteStartArray("list");
                    var maxPeers = Math.Min(m.List.Count, 128);
                    for (var i = 0; i < maxPeers; i++)
                    {
                        var peer = m.List[i];
                        writer.WriteStartObject();
                        writer.WriteString("uuid", peer.Uuid);
                        writer.WriteString("name", peer.Name);
                        writer.WriteStartArray("ips");
                        foreach (var ip in peer.Ips)
                        {
                            writer.WriteStringValue(ip);
                        }
                        writer.WriteEndArray();
                        writer.WriteNumber("port", peer.Port);
                        writer.WriteNumber("ts", peer.Ts);
                        writer.WriteEndObject();
                    }
                    writer.WriteEndArray();
                    break;

                case WhoAmIMessage:
                    writer.WriteString("t", "WHOAMI");
                    break;

                case IAmMessage m:
                    writer.WriteString("t", "IAM");
                    writer.WriteString("uuid", m.Uuid);
                    writer.WriteString("name", m.Name);
                    writer.WriteNumber("port", m.Port);
                    break;

                default:
                    throw new ArgumentOutOfRangeException(nameof(message));
            }

            writer.WriteEndObject();
        }

        return Encoding.UTF8.GetString(stream.ToArray());
    }

    public static SignalingMessage? DecodeMessageLine(string? line)
    {
        if (string.IsNullOrWhiteSpace(line))
        {
            return null;
        }

        var trimmed = line.Trim();
        if (Encoding.UTF8.GetByteCount(trimmed) > ProtocolConstants.MaxJsonLineBytes)
        {
            return null;
        }

        try
        {
            using var doc = JsonDocument.Parse(trimmed);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                return null;
            }

            if (!TryGetRequiredString(root, "t", out var rawType))
            {
                return null;
            }

            var version = ProtocolConstants.ProtocolVersionV1;
            if (root.TryGetProperty("v", out var vProp))
            {
                if (!vProp.TryGetInt32(out version) || (version != 1 && version != 2))
                {
                    return null;
                }
            }
            else
            {
                return null;
            }

            var type = rawType.Trim().ToUpperInvariant();
            switch (type)
            {
                case "INVITE":
                {
                    if (!TryGetRequiredString(root, "uuid", out var uuid) ||
                        !TryGetRequiredString(root, "callId", out var callId) ||
                        !TryGetValidPort(root, "audioPort", out var audioPort))
                    {
                        return null;
                    }

                    var name = GetOptionalString(root, "name") ?? ProtocolConstants.FallbackUserName;
                    var caps = DecodeCapabilities(root);
                    var via = GetOptionalString(root, "via");
                    var to = GetOptionalString(root, "to");
                    var conf = GetOptionalString(root, "conf");
                    var host = GetOptionalString(root, "host");
                    return new InviteMessage(uuid, name, audioPort, callId, caps, via, to, conf, host, version);
                }

                case "RINGING":
                    return TryGetRequiredString(root, "callId", out var rcId) ? new RingingMessage(rcId, version) : null;

                case "WAITING":
                    return TryGetRequiredString(root, "callId", out var wcId) ? new WaitingMessage(wcId, version) : null;

                case "ACCEPT":
                {
                    if (!TryGetRequiredString(root, "callId", out var callId) ||
                        !TryGetValidPort(root, "audioPort", out var audioPort))
                    {
                        return null;
                    }

                    var caps = DecodeCapabilities(root);
                    return new AcceptMessage(callId, audioPort, caps, version);
                }

                case "REJECT":
                    return TryGetRequiredString(root, "callId", out var rejId) ? new RejectMessage(rejId, version) : null;

                case "BUSY":
                    return TryGetRequiredString(root, "callId", out var bId) ? new BusyMessage(bId, version) : null;

                case "END":
                    return TryGetRequiredString(root, "callId", out var endId) ? new EndMessage(endId, version) : null;

                case "HOLD":
                    return TryGetRequiredString(root, "callId", out var holdId) ? new HoldMessage(holdId, version) : null;

                case "RESUME":
                    return TryGetRequiredString(root, "callId", out var resId) ? new ResumeMessage(resId, version) : null;

                case "REC":
                {
                    if (!TryGetRequiredString(root, "callId", out var callId) ||
                        !root.TryGetProperty("on", out var onEl) ||
                        (onEl.ValueKind != JsonValueKind.True && onEl.ValueKind != JsonValueKind.False))
                    {
                        return null;
                    }

                    return new RecMessage(callId, onEl.GetBoolean(), version);
                }

                case "ADD":
                {
                    if (!TryGetRequiredString(root, "callId", out var callId) ||
                        !TryGetRequiredString(root, "uuid", out var uuid))
                    {
                        return null;
                    }

                    var name = GetOptionalString(root, "name") ?? ProtocolConstants.FallbackUserName;
                    return new AddMessage(callId, uuid, name, version);
                }

                case "CONF":
                {
                    if (!TryGetRequiredString(root, "confId", out var confId) ||
                        !root.TryGetProperty("members", out var membersEl) ||
                        membersEl.ValueKind != JsonValueKind.Array)
                    {
                        return null;
                    }

                    var members = new List<ConfMember>();
                    foreach (var item in membersEl.EnumerateArray())
                    {
                        if (members.Count >= ProtocolConstants.MaxConferenceWireMembers)
                        {
                            break;
                        }

                        if (item.ValueKind != JsonValueKind.Object)
                        {
                            continue;
                        }

                        if (TryGetRequiredString(item, "uuid", out var mUuid))
                        {
                            var mName = GetOptionalString(item, "name") ?? ProtocolConstants.FallbackUserName;
                            members.Add(new ConfMember(mUuid, mName));
                        }
                    }

                    return new ConfMessage(confId, members, version);
                }

                case "LEAVE":
                    return TryGetRequiredString(root, "callId", out var leaveId) ? new LeaveMessage(leaveId, version) : null;

                case "PING":
                {
                    if (!TryGetRequiredString(root, "callId", out var callId))
                    {
                        return null;
                    }

                    return new PingMessage(callId, GetOptionalInt64(root, "ts"), version);
                }

                case "PONG":
                {
                    if (!TryGetRequiredString(root, "callId", out var callId))
                    {
                        return null;
                    }

                    return new PongMessage(callId, GetOptionalInt64(root, "ts"), version);
                }

                case "HELLO":
                {
                    if (!TryGetRequiredString(root, "uuid", out var uuid))
                    {
                        return null;
                    }

                    var name = GetOptionalString(root, "name") ?? ProtocolConstants.FallbackUserName;
                    var color = ProtocolConstants.NormalizeHexColor(GetOptionalString(root, "color"));
                    return new HelloMessage(uuid, name, color, version);
                }

                case "PEERS":
                {
                    if (!root.TryGetProperty("hop", out var hopEl) || !hopEl.TryGetInt32(out var hop) ||
                        hop < 1 || hop > ProtocolConstants.MaxGossipHop ||
                        !root.TryGetProperty("list", out var listEl) ||
                        listEl.ValueKind != JsonValueKind.Array)
                    {
                        return null;
                    }

                    var entries = new List<GossipPeerEntry>();
                    foreach (var item in listEl.EnumerateArray())
                    {
                        if (entries.Count >= 128)
                        {
                            break;
                        }

                        if (item.ValueKind != JsonValueKind.Object ||
                            !TryGetRequiredString(item, "uuid", out var pUuid) ||
                            !item.TryGetProperty("ips", out var ipsEl) ||
                            ipsEl.ValueKind != JsonValueKind.Array ||
                            !item.TryGetProperty("ts", out var tsEl) ||
                            !tsEl.TryGetInt64(out var ts) || ts <= 0)
                        {
                            continue;
                        }

                        var ips = new List<string>();
                        foreach (var ipItem in ipsEl.EnumerateArray())
                        {
                            if (ipItem.ValueKind == JsonValueKind.String)
                            {
                                var candidate = ipItem.GetString()?.Trim();
                                if (!string.IsNullOrEmpty(candidate) && IsValidIPv4(candidate))
                                {
                                    ips.Add(candidate);
                                }
                            }
                        }

                        if (ips.Count == 0)
                        {
                            continue;
                        }

                        var port = ProtocolConstants.TcpSignalingPort;
                        if (item.TryGetProperty("port", out _))
                        {
                            if (!TryGetValidPort(item, "port", out port))
                            {
                                continue;
                            }
                        }

                        var pName = GetOptionalString(item, "name") ?? ProtocolConstants.FallbackUserName;
                        entries.Add(new GossipPeerEntry(pUuid, pName, ips, port, ts));
                    }

                    return new PeersMessage(hop, entries, version);
                }

                case "WHOAMI":
                    return new WhoAmIMessage(version);

                case "IAM":
                {
                    if (!TryGetRequiredString(root, "uuid", out var uuid))
                    {
                        return null;
                    }

                    var name = GetOptionalString(root, "name") ?? ProtocolConstants.FallbackUserName;
                    var port = ProtocolConstants.TcpSignalingPort;
                    if (root.TryGetProperty("port", out _))
                    {
                        if (!TryGetValidPort(root, "port", out port))
                        {
                            return null;
                        }
                    }

                    return new IAmMessage(uuid, name, port, version);
                }

                default:
                    return null;
            }
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static byte[] EncodeHeartbeatBytes(HeartbeatPacket packet)
    {
        using var stream = new MemoryStream(160);
        using (var writer = new Utf8JsonWriter(stream))
        {
            writer.WriteStartObject();
            writer.WriteString("t", "HB");
            writer.WriteNumber("v", packet.Version);
            writer.WriteString("uuid", packet.Uuid);
            writer.WriteString("name", packet.Name);
            writer.WriteNumber("port", packet.Port);
            if (packet.Ts.HasValue)
            {
                writer.WriteNumber("ts", packet.Ts.Value);
            }
            if (packet.Rssi.HasValue)
            {
                writer.WriteNumber("rssi", packet.Rssi.Value);
            }
            if (ProtocolConstants.NormalizeHexColor(packet.Color) is { } normColor)
            {
                writer.WriteString("color", normColor);
            }
            writer.WriteEndObject();
        }

        return stream.ToArray();
    }

    public static HeartbeatPacket? DecodeHeartbeatBytes(ReadOnlySpan<byte> payload)
    {
        if (payload.IsEmpty || payload.Length > 4096)
        {
            return null;
        }

        try
        {
            var json = Encoding.UTF8.GetString(payload).Trim();
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                return null;
            }

            if (!TryGetRequiredString(root, "t", out var t) ||
                !string.Equals(t.Trim(), "HB", StringComparison.OrdinalIgnoreCase) ||
                !root.TryGetProperty("v", out var vEl) ||
                !vEl.TryGetInt32(out var version) ||
                (version != 1 && version != 2) ||
                !TryGetRequiredString(root, "uuid", out var uuid))
            {
                return null;
            }

            var name = GetOptionalString(root, "name") ?? ProtocolConstants.FallbackUserName;
            var port = ProtocolConstants.TcpSignalingPort;
            if (root.TryGetProperty("port", out _))
            {
                if (!TryGetValidPort(root, "port", out port))
                {
                    return null;
                }
            }

            var ts = GetOptionalInt64(root, "ts");
            int? rssi = null;
            if (root.TryGetProperty("rssi", out var rssiEl) && rssiEl.TryGetInt32(out var rssiVal))
            {
                rssi = rssiVal;
            }

            var color = ProtocolConstants.NormalizeHexColor(GetOptionalString(root, "color"));
            return new HeartbeatPacket(version, uuid, name, port, ts, rssi, color);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    public static bool IsValidIPv4(string? ip)
    {
        if (string.IsNullOrWhiteSpace(ip))
        {
            return false;
        }

        return IPAddress.TryParse(ip.Trim(), out var addr) &&
               addr.AddressFamily == AddressFamily.InterNetwork &&
               ip.Trim().Split('.').Length == 4;
    }

    private static void WriteCaps(Utf8JsonWriter writer, CallCapabilities caps)
    {
        writer.WriteStartObject("caps");
        writer.WriteStartArray("codecs");
        foreach (var codec in caps.Codecs)
        {
            writer.WriteStringValue(codec);
        }
        writer.WriteEndArray();
        writer.WriteBoolean("fec", caps.Fec);
        writer.WriteBoolean("relay", caps.Relay);
        writer.WriteEndObject();
    }

    private static CallCapabilities? DecodeCapabilities(JsonElement root)
    {
        if (!root.TryGetProperty("caps", out var capsEl) || capsEl.ValueKind != JsonValueKind.Object)
        {
            return null;
        }

        var codecs = new List<string>();
        if (capsEl.TryGetProperty("codecs", out var codecsEl) && codecsEl.ValueKind == JsonValueKind.Array)
        {
            foreach (var c in codecsEl.EnumerateArray())
            {
                if (c.ValueKind == JsonValueKind.String)
                {
                    var val = c.GetString()?.Trim().ToLowerInvariant();
                    if (!string.IsNullOrEmpty(val))
                    {
                        codecs.Add(val);
                    }
                }
            }
        }

        if (codecs.Count == 0)
        {
            codecs.Add("pcm16");
        }

        var fec = capsEl.TryGetProperty("fec", out var fecEl) && fecEl.ValueKind == JsonValueKind.True;
        var relay = capsEl.TryGetProperty("relay", out var relayEl) && relayEl.ValueKind == JsonValueKind.True;
        return new CallCapabilities(codecs, fec, relay);
    }

    private static bool TryGetRequiredString(JsonElement obj, string propName, out string value)
    {
        value = string.Empty;
        if (!obj.TryGetProperty(propName, out var el) || el.ValueKind != JsonValueKind.String)
        {
            return false;
        }

        var str = el.GetString()?.Trim();
        if (string.IsNullOrEmpty(str))
        {
            return false;
        }

        value = str;
        return true;
    }

    private static string? GetOptionalString(JsonElement obj, string propName)
    {
        if (!obj.TryGetProperty(propName, out var el) || el.ValueKind != JsonValueKind.String)
        {
            return null;
        }

        var str = el.GetString()?.Trim();
        return string.IsNullOrEmpty(str) ? null : str;
    }

    private static long? GetOptionalInt64(JsonElement obj, string propName)
    {
        if (!obj.TryGetProperty(propName, out var el) || el.ValueKind != JsonValueKind.Number)
        {
            return null;
        }

        return el.TryGetInt64(out var val) ? val : null;
    }

    private static bool TryGetValidPort(JsonElement obj, string propName, out ushort port)
    {
        port = 0;
        if (!obj.TryGetProperty(propName, out var el) || !el.TryGetInt32(out var val) || val < 1 || val > 65535)
        {
            return false;
        }

        port = (ushort)val;
        return true;
    }
}

public static class PeerQrCodec
{
    public static string EncodeQrPayload(string uuid, string name, string ip, ushort port = ProtocolConstants.TcpSignalingPort)
    {
        using var stream = new MemoryStream(160);
        using (var writer = new Utf8JsonWriter(stream))
        {
            writer.WriteStartObject();
            writer.WriteString("app", "homeline");
            writer.WriteNumber("v", ProtocolConstants.ProtocolVersion);
            writer.WriteString("uuid", uuid);
            writer.WriteString("name", name);
            writer.WriteString("ip", ip);
            writer.WriteNumber("port", port);
            writer.WriteEndObject();
        }

        return Encoding.UTF8.GetString(stream.ToArray());
    }

    /// <summary>
    /// Emits percent-encoded spaces (%20) rather than '+' so both Android URLDecoder
    /// and macOS URLComponents.queryItems decode names containing spaces accurately.
    /// </summary>
    public static string EncodeShareUri(string uuid, string name, string ip, ushort port = ProtocolConstants.TcpSignalingPort)
    {
        return $"homeline://peer?uuid={Uri.EscapeDataString(uuid)}" +
               $"&name={Uri.EscapeDataString(name)}" +
               $"&ip={Uri.EscapeDataString(ip)}" +
               $"&port={port}";
    }

    public static ManualPeerPayload? ParsePayload(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return null;
        }

        var text = raw.Trim();
        if (text.StartsWith('{'))
        {
            try
            {
                using var doc = JsonDocument.Parse(text);
                var root = doc.RootElement;
                if (root.ValueKind != JsonValueKind.Object)
                {
                    return null;
                }

                if (!root.TryGetProperty("ip", out var ipEl) || ipEl.ValueKind != JsonValueKind.String)
                {
                    return null;
                }

                var ip = ipEl.GetString()?.Trim();
                if (!SignalingCodec.IsValidIPv4(ip))
                {
                    return null;
                }

                var uuid = root.TryGetProperty("uuid", out var uEl) && uEl.ValueKind == JsonValueKind.String
                    ? uEl.GetString()?.Trim()
                    : null;
                var name = root.TryGetProperty("name", out var nEl) && nEl.ValueKind == JsonValueKind.String
                    ? nEl.GetString()?.Trim()
                    : null;
                var portVal = ProtocolConstants.TcpSignalingPort;
                if (root.TryGetProperty("port", out var pEl) && pEl.TryGetInt32(out var p))
                {
                    portVal = (ushort)Math.Clamp(p, 1, 65535);
                }

                return new ManualPeerPayload(
                    string.IsNullOrEmpty(uuid) ? null : uuid,
                    string.IsNullOrEmpty(name) ? ip! : name,
                    ip!,
                    portVal);
            }
            catch (JsonException)
            {
                return null;
            }
        }

        if (text.StartsWith("homeline://", StringComparison.OrdinalIgnoreCase) ||
            text.StartsWith("localcall://", StringComparison.OrdinalIgnoreCase))
        {
            if (!Uri.TryCreate(text, UriKind.Absolute, out var uri))
            {
                return null;
            }

            var query = ParseQueryString(uri.Query);
            if (!query.TryGetValue("ip", out var ip) || !SignalingCodec.IsValidIPv4(ip))
            {
                return null;
            }

            query.TryGetValue("uuid", out var uuid);
            query.TryGetValue("name", out var rawName);
            var portVal = ProtocolConstants.TcpSignalingPort;
            if (query.TryGetValue("port", out var portStr) && int.TryParse(portStr, out var parsedPort))
            {
                portVal = (ushort)Math.Clamp(parsedPort, 1, 65535);
            }

            return new ManualPeerPayload(
                string.IsNullOrWhiteSpace(uuid) ? null : uuid.Trim(),
                string.IsNullOrWhiteSpace(rawName) ? ip.Trim() : rawName.Trim(),
                ip.Trim(),
                portVal);
        }

        var parts = text.Split(':', 2);
        var hostIp = parts[0].Trim();
        if (!SignalingCodec.IsValidIPv4(hostIp))
        {
            return null;
        }

        var port = ProtocolConstants.TcpSignalingPort;
        if (parts.Length > 1 && int.TryParse(parts[1].Trim(), out var customPort))
        {
            port = (ushort)Math.Clamp(customPort, 1, 65535);
        }

        return new ManualPeerPayload(null, hostIp, hostIp, port);
    }

    private static Dictionary<string, string> ParseQueryString(string query)
    {
        var dict = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        if (string.IsNullOrEmpty(query))
        {
            return dict;
        }

        var span = query.AsSpan();
        if (span[0] == '?')
        {
            span = span[1..];
        }

        foreach (var part in span.ToString().Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var kv = part.Split('=', 2);
            var key = Uri.UnescapeDataString(kv[0].Replace('+', ' '));
            var val = kv.Length > 1 ? Uri.UnescapeDataString(kv[1].Replace('+', ' ')) : string.Empty;
            dict[key] = val;
        }

        return dict;
    }
}
