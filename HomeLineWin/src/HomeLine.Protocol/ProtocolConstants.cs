using System.Reflection;
using System.Text;
using System.Text.RegularExpressions;

namespace HomeLine.Protocol;

public static partial class ProtocolConstants
{
    public const string AppName = "HomeLine";
    public const string ProductName = "HomeLine";
    public const string CompanyName = "NexVolf";
    public const string CopyrightNotice = "Copyright (c) 2026 NexVolf / HomeLine Contributors";
    public const string GitHubOwner = "NexVolf";
    public const string GitHubRepo = "HomeLine";
    public const string LatestReleaseApiUrl = "https://api.github.com/repos/NexVolf/HomeLine/releases/latest";

    public const string NsdServiceType = "_homeline._tcp";
    public const string MdnsServiceDomain = "_homeline._tcp.local";

    public const ushort UdpDiscoveryPort = 45454;
    public const ushort TcpSignalingPort = 45455;

    public const int ProtocolVersionV1 = 1;
    public const int ProtocolVersion = 2;
    public const int MaxGossipHop = 2;
    public const long GossipExpiryMs = 300_000L;

    public const int DirectConnectTimeoutMs = 3_000;
    public const int AnswerTimeoutMs = 30_000;
    public const int SignalingPingIntervalMs = 5_000;
    public const int SignalingSilenceTimeoutMs = 15_000;
    public const int GossipIntervalMs = 30_000;
    public const int HandshakeTimeoutMs = 8_000;

    public const int MaxJsonLineBytes = 65_536;
    public const int MaxTxtNameBytes = 48;
    public const int MaxDisplayNameChars = 32;
    public const int MaxHistoryEntries = 200;
    public const int MaxConferenceParticipants = 4;
    public const int MaxConferenceWireMembers = 16;

    // Audio / Media constants (identical to Android AudioStreamer.kt & macOS AdaptiveJitterBuffer.swift)
    public const int SampleRate = 16_000;
    public const int Channels = 1;
    public const int BaseFrameMs = 20;
    public const int BaseFrameSamples = 320;
    public const int BaseFrameBytes = 640;
    public const int MaxFrameMs = 60;
    public const int MaxFrameSamples = 960;
    public const int MaxFrameBytes = 1920;

    public const int V1HeaderBytes = 4;
    public const int V1PacketBytes = V1HeaderBytes + BaseFrameBytes; // 644 bytes

    public const byte V2VersionByte = 0x02;
    public const byte CodecPcm16Byte = 0x00;
    public const byte CodecOpusByte = 0x01;
    public const int V2HeaderBytes = 8;

    public const byte RrPacketByte = 0x52; // 'R'
    public const int RrPacketBytes = 8;
    public const int RrIntervalMs = 1_000;
    public const int MaxRedLitePacketBytes = 1_400;

    public const int DscpEfTosByte = 0xB8;
    public const int DefaultSocketBufferBytes = 262_144; // 256 KB

    public const string LogCategoryPower = "HomeLinePower";
    public const string LogCategoryPopup = "HomeLinePopup";
    public const string FallbackUserName = "HomeLine User";

    public static readonly string[] AvatarPalette =
    [
        "#1C1C1E",
        "#3A3A3C",
        "#636366",
        "#34C759",
        "#48484A",
    ];

    public static string GetAppVersion()
    {
        var entry = Assembly.GetEntryAssembly() ?? Assembly.GetExecutingAssembly();
        var info = entry.GetCustomAttribute<AssemblyInformationalVersionAttribute>()?.InformationalVersion;
        if (!string.IsNullOrWhiteSpace(info))
        {
            var plusIdx = info.IndexOf('+');
            var clean = plusIdx >= 0 ? info[..plusIdx] : info;
            return clean.TrimStart('v', 'V');
        }

        var ver = entry.GetName().Version;
        return ver is null ? "1.0.0" : $"{ver.Major}.{ver.Minor}.{ver.Build}";
    }

    public static string? NormalizeHexColor(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw))
        {
            return null;
        }

        var trimmed = raw.Trim();
        return HexColorRegex().IsMatch(trimmed) ? trimmed.ToUpperInvariant() : null;
    }

    public static string DefaultAvatarColor(string uuid)
    {
        if (string.IsNullOrEmpty(uuid))
        {
            return AvatarPalette[0];
        }

        uint hash = 2166136261u;
        foreach (var ch in uuid)
        {
            hash ^= ch;
            hash *= 16777619u;
        }

        return AvatarPalette[(int)(hash % (uint)AvatarPalette.Length)];
    }

    public static string TruncateUtf8(string value, int maxBytes)
    {
        if (string.IsNullOrEmpty(value) || maxBytes <= 0)
        {
            return string.Empty;
        }

        var bytes = Encoding.UTF8.GetBytes(value);
        if (bytes.Length <= maxBytes)
        {
            return value;
        }

        var len = maxBytes;
        while (len > 0 && (bytes[len] & 0xC0) == 0x80)
        {
            len--;
        }

        return Encoding.UTF8.GetString(bytes, 0, len);
    }

    [GeneratedRegex("^#[0-9A-Fa-f]{6}$", RegexOptions.CultureInvariant)]
    private static partial Regex HexColorRegex();
}
