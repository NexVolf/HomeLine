using System.Buffers.Binary;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;

namespace HomeLine.Protocol;

public sealed partial class WindowsNetworkHelper
{
    private const int SioUdpConnReset = unchecked((int)0x9800000C);
    private const uint QosTrafficTypeVoice = 4;
    private const uint QosNonAdaptiveFlow = 0x00000002;

    private static readonly string[] VirtualAdapterKeywords =
    [
        "hyper-v",
        "vethernet",
        "wsl",
        "virtualbox",
        "vmware",
        "vmnet",
        "vboxnet",
        "tap-windows",
        "tun",
        "wintun",
        "wireguard",
        "openvpn",
        "zerotier",
        "tailscale",
        "nordlynx",
        "protonvpn",
        "cisco anyconnect",
        "fortinet",
        "bluetooth",
        "pan",
        "npcap",
        "loopback",
        "teredo",
        "isatap",
        "docker",
        "qemu",
        "km-test",
    ];

    public static IReadOnlyList<NetworkAdapterInfo> EnumerateActiveIPv4Adapters()
    {
        var results = new List<NetworkAdapterInfo>();
        NetworkInterface[] interfaces;
        try
        {
            interfaces = NetworkInterface.GetAllNetworkInterfaces();
        }
        catch
        {
            return results;
        }

        foreach (var nic in interfaces)
        {
            if (nic.OperationalStatus != OperationalStatus.Up ||
                nic.NetworkInterfaceType == NetworkInterfaceType.Loopback ||
                nic.NetworkInterfaceType == NetworkInterfaceType.Tunnel)
            {
                continue;
            }

            IPInterfaceProperties ipProps;
            try
            {
                ipProps = nic.GetIPProperties();
            }
            catch
            {
                continue;
            }

            var kind = ClassifyAdapter(nic.NetworkInterfaceType, nic.Name, nic.Description);
            var gateway = ipProps.GatewayAddresses
                .Select(static g => g.Address)
                .FirstOrDefault(static a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a))?
                .ToString();

            var speedMbps = nic.Speed > 0 ? (int?)(nic.Speed / 1_000_000L) : null;

            foreach (var unicast in ipProps.UnicastAddresses)
            {
                var addr = unicast.Address;
                if (addr.AddressFamily != AddressFamily.InterNetwork || IPAddress.IsLoopback(addr))
                {
                    continue;
                }

                var ipStr = addr.ToString();
                if (ipStr.StartsWith("169.254.", StringComparison.Ordinal))
                {
                    continue;
                }

                var mask = unicast.IPv4Mask;
                if (mask is null || mask.Equals(IPAddress.Any))
                {
                    mask = IPAddress.Parse("255.255.255.0");
                }

                var broadcast = ComputeDirectedBroadcast(addr, mask);
                var isHotspot = IsHotspotAddress(ipStr) ||
                                nic.Description.Contains("Wi-Fi Direct Virtual Adapter", StringComparison.OrdinalIgnoreCase);

                results.Add(new NetworkAdapterInfo(
                    nic.Id,
                    nic.Name,
                    nic.Description,
                    kind,
                    ipStr,
                    mask.ToString(),
                    broadcast.ToString(),
                    gateway,
                    isHotspot,
                    speedMbps));
            }
        }

        return results
            .OrderBy(static a => a.Kind switch
            {
                AdapterKind.Wifi => 0,
                AdapterKind.Ethernet => 1,
                _ => 2
            })
            .ThenBy(static a => a.Name, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static IReadOnlyList<NetworkAdapterInfo> SelectAdaptersForDiscovery(
        IReadOnlyList<NetworkAdapterInfo> allAdapters,
        AdapterPreferenceMode preference)
    {
        var physical = allAdapters.Where(static a => a.Kind != AdapterKind.Virtual).ToList();

        return preference switch
        {
            AdapterPreferenceMode.PhysicalOnly => physical,
            AdapterPreferenceMode.AllInterfaces => allAdapters,
            _ => physical.Count > 0 ? physical : allAdapters
        };
    }

    public static AdapterKind ClassifyAdapter(NetworkInterfaceType type, string? name, string? description)
    {
        var combined = $"{name} {description}".ToLowerInvariant();
        foreach (var kw in VirtualAdapterKeywords)
        {
            if (combined.Contains(kw, StringComparison.Ordinal))
            {
                return AdapterKind.Virtual;
            }
        }

        if (type == NetworkInterfaceType.Wireless80211 ||
            combined.Contains("wi-fi", StringComparison.Ordinal) ||
            combined.Contains("wifi", StringComparison.Ordinal) ||
            combined.Contains("802.11", StringComparison.Ordinal) ||
            combined.Contains("wlan", StringComparison.Ordinal))
        {
            return AdapterKind.Wifi;
        }

        return AdapterKind.Ethernet;
    }

    public static IPAddress ComputeDirectedBroadcast(IPAddress ip, IPAddress mask)
    {
        Span<byte> ipBytes = stackalloc byte[4];
        Span<byte> maskBytes = stackalloc byte[4];
        Span<byte> bcastBytes = stackalloc byte[4];

        ip.TryWriteBytes(ipBytes, out _);
        mask.TryWriteBytes(maskBytes, out _);

        for (var i = 0; i < 4; i++)
        {
            bcastBytes[i] = (byte)(ipBytes[i] | ~maskBytes[i]);
        }

        return new IPAddress(bcastBytes);
    }

    public static bool IsHotspotAddress(string ip)
    {
        return ip.StartsWith("192.168.43.", StringComparison.Ordinal) ||
               ip.StartsWith("192.168.49.", StringComparison.Ordinal) ||
               ip.StartsWith("172.20.10.", StringComparison.Ordinal) ||
               ip.StartsWith("192.168.137.", StringComparison.Ordinal); // Windows Mobile Hotspot
    }

    public static IReadOnlyList<string> BuildGatewayAndHotspotTargets(IEnumerable<NetworkAdapterInfo> adapters)
    {
        var targets = new HashSet<string>(StringComparer.Ordinal)
        {
            "192.168.43.1",
            "192.168.49.1",
            "172.20.10.1",
            "192.168.137.1"
        };

        var selfIps = new HashSet<string>(StringComparer.Ordinal);
        foreach (var adapter in adapters)
        {
            selfIps.Add(adapter.IpAddress);
            if (!string.IsNullOrEmpty(adapter.GatewayIp) && SignalingCodec.IsValidIPv4(adapter.GatewayIp))
            {
                targets.Add(adapter.GatewayIp);
            }

            var lastDot = adapter.IpAddress.LastIndexOf('.');
            if (lastDot > 0)
            {
                targets.Add(string.Concat(adapter.IpAddress.AsSpan(0, lastDot + 1), "1"));
            }
        }

        targets.ExceptWith(selfIps);
        return targets.ToList();
    }

    public static IReadOnlyList<string> BuildSlash24SweepTargets(IEnumerable<NetworkAdapterInfo> adapters, int maxHosts = 512)
    {
        var selfIps = new HashSet<string>(adapters.Select(static a => a.IpAddress), StringComparer.Ordinal);
        var targets = new List<string>(256);

        foreach (var adapter in adapters)
        {
            if (targets.Count >= maxHosts)
            {
                break;
            }

            if (!IPAddress.TryParse(adapter.SubnetMask, out var maskIp) ||
                !IPAddress.TryParse(adapter.IpAddress, out var localIp))
            {
                continue;
            }

            Span<byte> m = stackalloc byte[4];
            maskIp.TryWriteBytes(m, out _);
            var maskBits = BinaryPrimitives.ReadUInt32BigEndian(m);
            var prefixLen = uint.PopCount(maskBits);
            if (prefixLen < 20)
            {
                continue;
            }

            var lastDot = adapter.IpAddress.LastIndexOf('.');
            if (lastDot <= 0)
            {
                continue;
            }

            var prefix = adapter.IpAddress[..(lastDot + 1)];
            for (var host = 1; host <= 254 && targets.Count < maxHosts; host++)
            {
                var candidate = $"{prefix}{host}";
                if (!selfIps.Contains(candidate))
                {
                    targets.Add(candidate);
                }
            }
        }

        return targets;
    }

    public static void DisableUdpConnReset(Socket socket)
    {
        if (!OperatingSystem.IsWindows())
        {
            return;
        }

        try
        {
            socket.IOControl(SioUdpConnReset, new byte[4], null);
        }
        catch
        {
            // Ignore on unsupported virtual sockets
        }
    }

    public static QosRegistration? ConfigureMediaSocket(Socket socket, ILogger? logger = null)
    {
        try
        {
            socket.SendBufferSize = ProtocolConstants.DefaultSocketBufferBytes;
            socket.ReceiveBufferSize = ProtocolConstants.DefaultSocketBufferBytes;
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "Unable to set 256 KB UDP socket buffers");
        }

        DisableUdpConnReset(socket);

        try
        {
            socket.SetSocketOption(SocketOptionLevel.IP, SocketOptionName.TypeOfService, ProtocolConstants.DscpEfTosByte);
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "Unable to set IP_TOS DSCP 0xB8 directly");
        }

        if (!OperatingSystem.IsWindows())
        {
            return null;
        }

        try
        {
            var version = new QosVersion { MajorVersion = 1, MinorVersion = 0 };
            if (!NativeQos.QOSCreateHandle(ref version, out var qosHandle) || qosHandle == IntPtr.Zero)
            {
                logger?.LogDebug("qWAVE QOSCreateHandle failed (Win32={Error}); continuing with IP_TOS only", Marshal.GetLastWin32Error());
                return null;
            }

            uint flowId = 0;
            var sockHandle = socket.Handle;
            if (!NativeQos.QOSAddSocketToFlow(qosHandle, sockHandle, IntPtr.Zero, QosTrafficTypeVoice, QosNonAdaptiveFlow, ref flowId))
            {
                var err = Marshal.GetLastWin32Error();
                NativeQos.QOSCloseHandle(qosHandle);
                logger?.LogDebug("qWAVE QOSAddSocketToFlow failed (Win32={Error}); continuing with IP_TOS only", err);
                return null;
            }

            return new QosRegistration(qosHandle, sockHandle, flowId);
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "qWAVE unavailable; continuing with IP_TOS DSCP 0xB8 fallback");
            return null;
        }
    }

    public static string? NormalizeIPv4(EndPoint? endPoint)
    {
        if (endPoint is not IPEndPoint ipEp)
        {
            return null;
        }

        var addr = ipEp.Address.IsIPv4MappedToIPv6 ? ipEp.Address.MapToIPv4() : ipEp.Address;
        return addr.AddressFamily == AddressFamily.InterNetwork ? addr.ToString() : null;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct QosVersion
    {
        public ushort MajorVersion;
        public ushort MinorVersion;
    }

    private static partial class NativeQos
    {
        [LibraryImport("qwave.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static partial bool QOSCreateHandle(ref QosVersion version, out IntPtr qosHandle);

        [LibraryImport("qwave.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static partial bool QOSCloseHandle(IntPtr qosHandle);

        [LibraryImport("qwave.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static partial bool QOSAddSocketToFlow(
            IntPtr qosHandle,
            IntPtr socket,
            IntPtr destAddr,
            uint trafficType,
            uint flags,
            ref uint flowId);

        [LibraryImport("qwave.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        public static partial bool QOSRemoveSocketFromFlow(
            IntPtr qosHandle,
            IntPtr socket,
            uint flowId,
            uint reserved);
    }

    public sealed class QosRegistration : IDisposable
    {
        private IntPtr _handle;
        private readonly IntPtr _socketHandle;
        private readonly uint _flowId;

        internal QosRegistration(IntPtr handle, IntPtr socketHandle, uint flowId)
        {
            _handle = handle;
            _socketHandle = socketHandle;
            _flowId = flowId;
        }

        public void Dispose()
        {
            var handle = Interlocked.Exchange(ref _handle, IntPtr.Zero);
            if (handle == IntPtr.Zero)
            {
                return;
            }

            try
            {
                NativeQos.QOSRemoveSocketFromFlow(handle, _socketHandle, _flowId, 0);
            }
            catch
            {
                // Ignore during socket teardown
            }

            try
            {
                NativeQos.QOSCloseHandle(handle);
            }
            catch
            {
                // Ignore
            }
        }
    }
}
