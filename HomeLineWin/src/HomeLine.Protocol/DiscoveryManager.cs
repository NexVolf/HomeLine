using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using Makaretu.Dns;
using Microsoft.Extensions.Logging;

namespace HomeLine.Protocol;

public static class DiscoveryPolicy
{
    public static double? HeartbeatIntervalSeconds(
        BatteryMode mode,
        bool isUiVisible,
        bool isBatterySaver,
        bool isSleeping)
    {
        if (isSleeping)
        {
            return null;
        }

        return mode switch
        {
            BatteryMode.Fast => isBatterySaver ? 15.0 : 5.0,
            BatteryMode.Balanced => isUiVisible ? 5.0 : (isBatterySaver ? 60.0 : 30.0),
            BatteryMode.Eco => isUiVisible ? 8.0 : (isBatterySaver ? 90.0 : 60.0),
            _ => 30.0
        };
    }

    public static double PeerStaleSeconds(double? heartbeatIntervalSeconds)
    {
        // Prompt specification: peer expiry = 3x active heartbeat interval
        return Math.Max((heartbeatIntervalSeconds ?? 60.0) * 3.0, 15.0);
    }
}

public sealed class DiscoveryManager : IDisposable
{
    private readonly ILogger? _logger;
    private readonly LinkQualityTracker _linkQuality;
    private readonly ConcurrentDictionary<string, DiscoveredPeer> _peers = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, long> _gossipTimestamps = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, DateTimeOffset> _bonjourResolveThrottle = new(StringComparer.Ordinal);
    private readonly ConcurrentDictionary<string, string> _knownColors = new(StringComparer.Ordinal);
    private readonly object _lifecycleLock = new();

    private CancellationTokenSource _rootCts = new();
    private CancellationTokenSource? _networkDebounceCts;
    private CancellationTokenSource? _heartbeatLoopCts;

    private Socket? _udpRxSocket;
    private MulticastService? _mdns;
    private ServiceDiscovery? _serviceDiscovery;
    private ServiceProfile? _activeProfile;

    private string _localUuid = string.Empty;
    private string _localName = ProtocolConstants.AppName;
    private string? _localColor;
    private ushort _signalingPort = ProtocolConstants.TcpSignalingPort;
    private BatteryMode _batteryMode = BatteryMode.Balanced;
    private AdapterPreferenceMode _adapterPreference = AdapterPreferenceMode.PhysicalFirst;
    private bool _isUiVisible;
    private bool _isBatterySaver;
    private bool _isSleeping;
    private bool _enableNetworkDiscovery = true;
    private IReadOnlyList<NetworkAdapterInfo> _activeAdapters = [];
    private IReadOnlyList<string> _cachedKnownIps = [];
    private int _discoveryLadderRunning;
    private bool _started;
    private bool _disposed;

    public event Action<IReadOnlyList<DiscoveredPeer>>? PeersChanged;
    public event Action<IReadOnlyList<NetworkAdapterInfo>>? AdaptersChanged;
    public event Action<string, string, string?>? PeerIdentityUpdated;

    public bool MdnsActive { get; private set; }
    public bool UdpActive { get; private set; }
    public string? LastMdnsError { get; private set; }
    public string? LastUdpError { get; private set; }
    public string? PrimaryLocalIp => _activeAdapters.FirstOrDefault()?.IpAddress;
    public IReadOnlyList<NetworkAdapterInfo> ActiveAdapters => _activeAdapters;
    public int? LatestRssiDbm { get; set; }

    public DiscoveryManager(LinkQualityTracker linkQuality, ILogger? logger = null)
    {
        _linkQuality = linkQuality;
        _logger = logger;
    }

    public IReadOnlyList<DiscoveredPeer> SnapshotPeers()
    {
        return _peers.Values
            .OrderByDescending(static p => p.LastSeenAt)
            .ThenBy(static p => p.Name, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public DiscoveredPeer? GetPeer(string uuid)
    {
        return _peers.TryGetValue(uuid, out var peer) ? peer : null;
    }

    public DiscoveredPeer? FindRelayCandidate(string excludingUuid)
    {
        return _peers.Values
            .Where(p => !string.Equals(p.Uuid, excludingUuid, StringComparison.Ordinal) &&
                        (p.Source == DiscoverySource.Mdns || p.Source == DiscoverySource.Udp))
            .OrderByDescending(p => _linkQuality.GetBars(p.Uuid))
            .ThenByDescending(p => p.LastSeenAt)
            .FirstOrDefault();
    }

    public void UpdateIdentity(string uuid, string name, string? color, ushort signalingPort = ProtocolConstants.TcpSignalingPort)
    {
        _localUuid = uuid;
        _localName = string.IsNullOrWhiteSpace(name) ? ProtocolConstants.AppName : name.Trim();
        _localColor = ProtocolConstants.NormalizeHexColor(color);
        _signalingPort = signalingPort;

        if (_started && _enableNetworkDiscovery)
        {
            RestartMdnsAdvertisement();
            _ = SendHeartbeatBurstAsync(CancellationToken.None);
        }
    }

    public void UpdateEnvironment(
        BatteryMode mode,
        AdapterPreferenceMode adapterPreference,
        bool isUiVisible,
        bool isBatterySaver,
        IReadOnlyList<string>? cachedKnownIps = null)
    {
        var adapterChanged = _adapterPreference != adapterPreference;
        var intervalBefore = DiscoveryPolicy.HeartbeatIntervalSeconds(_batteryMode, _isUiVisible, _isBatterySaver, _isSleeping);

        _batteryMode = mode;
        _adapterPreference = adapterPreference;
        _isUiVisible = isUiVisible;
        _isBatterySaver = isBatterySaver;
        if (cachedKnownIps is not null)
        {
            _cachedKnownIps = cachedKnownIps;
        }

        var intervalAfter = DiscoveryPolicy.HeartbeatIntervalSeconds(_batteryMode, _isUiVisible, _isBatterySaver, _isSleeping);
        if (_started && _enableNetworkDiscovery)
        {
            if (adapterChanged)
            {
                ScheduleNetworkRebuild(immediate: true);
            }
            else if (intervalBefore != intervalAfter)
            {
                RestartHeartbeatTimer(immediateSend: isUiVisible);
            }
        }
    }

    public void Start(bool enableNetworkDiscovery = true)
    {
        lock (_lifecycleLock)
        {
            if (_disposed || _started)
            {
                return;
            }

            _started = true;
            _enableNetworkDiscovery = enableNetworkDiscovery;
            _rootCts = new CancellationTokenSource();
        }

        if (!_enableNetworkDiscovery)
        {
            return;
        }

        NetworkChange.NetworkAddressChanged += HandleNetworkChanged;
        NetworkChange.NetworkAvailabilityChanged += HandleNetworkAvailabilityChanged;

        RebuildNetworkListeners();
        RestartHeartbeatTimer(immediateSend: true);
        StartBackgroundMaintenanceLoops(_rootCts.Token);
    }

    public void Stop()
    {
        lock (_lifecycleLock)
        {
            if (!_started)
            {
                return;
            }
            _started = false;
        }

        NetworkChange.NetworkAddressChanged -= HandleNetworkChanged;
        NetworkChange.NetworkAvailabilityChanged -= HandleNetworkAvailabilityChanged;

        try { _networkDebounceCts?.Cancel(); } catch { }
        try { _heartbeatLoopCts?.Cancel(); } catch { }
        try { _rootCts.Cancel(); } catch { }

        TeardownNetworkListeners();
    }

    public void OnSystemSuspend()
    {
        _isSleeping = true;
        RestartHeartbeatTimer(immediateSend: false);
        _logger?.LogInformation("System entering suspend; discovery heartbeat paused");
    }

    public void OnSystemResume()
    {
        _isSleeping = false;
        _peers.Clear();
        PeersChanged?.Invoke([]);
        if (_started && _enableNetworkDiscovery)
        {
            ScheduleNetworkRebuild(immediate: true);
        }
        _logger?.LogInformation("System resumed; cleared stale peers and re-announcing discovery");
    }

    public async Task RunDiscoveryLadderAsync(bool includeSlash24Probe, CancellationToken ct = default)
    {
        if (!_enableNetworkDiscovery || Interlocked.CompareExchange(ref _discoveryLadderRunning, 1, 0) != 0)
        {
            return;
        }

        try
        {
            var adapters = _activeAdapters;
            if (adapters.Count == 0)
            {
                return;
            }

            // Stage 1: Re-query mDNS
            try
            {
                _serviceDiscovery?.QueryServiceInstances(ProtocolConstants.NsdServiceType);
            }
            catch (Exception ex)
            {
                _logger?.LogDebug(ex, "mDNS query error");
            }

            // Stage 2 + 4: Directed UDP broadcasts + Gateway/Hotspot targets + Known IPs
            await SendHeartbeatBurstAsync(ct).ConfigureAwait(false);

            // Stage 4b: TCP WHOAMI probe on cached offline IPs when performing thorough discovery
            if (includeSlash24Probe && _cachedKnownIps.Count > 0)
            {
                foreach (var ip in _cachedKnownIps.Take(32))
                {
                    if (ct.IsCancellationRequested) break;
                    _ = ProbeWhoAmIAndUpsertAsync(ip, DiscoverySource.Cache, ct);
                }
            }

            // Stage 3: /24 unicast HB sweep if peer list is still empty or manual scan requested
            if (includeSlash24Probe)
            {
                await Task.Delay(500, ct).ConfigureAwait(false);
                if (_peers.IsEmpty || includeSlash24Probe)
                {
                    var targets = WindowsNetworkHelper.BuildSlash24SweepTargets(adapters, maxHosts: 512);
                    var hb = BuildHeartbeatBytes();
                    using var probeSocket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                    WindowsNetworkHelper.DisableUdpConnReset(probeSocket);

                    for (var i = 0; i < targets.Count; i += 32)
                    {
                        if (ct.IsCancellationRequested) break;
                        var batch = targets.Skip(i).Take(32);
                        foreach (var targetIp in batch)
                        {
                            if (IPAddress.TryParse(targetIp, out var addr))
                            {
                                try
                                {
                                    await probeSocket.SendToAsync(hb, SocketFlags.None,
                                        new IPEndPoint(addr, ProtocolConstants.UdpDiscoveryPort), ct).ConfigureAwait(false);
                                }
                                catch
                                {
                                    // Ignore unreachable subnet hosts
                                }
                            }
                        }
                        await Task.Delay(4, ct).ConfigureAwait(false);
                    }
                }
            }

            // Stage 5: Trigger gossip if peers exist
            if (!_peers.IsEmpty)
            {
                _ = BroadcastGossipAsync(ct);
            }
        }
        catch (OperationCanceledException)
        {
            // Cancelled
        }
        finally
        {
            Interlocked.Exchange(ref _discoveryLadderRunning, 0);
        }
    }

    public async Task<DiscoveredPeer?> ProbeManualPeerAsync(ManualPeerPayload payload, CancellationToken ct = default)
    {
        var iam = await SignalingClient.ProbeWhoAmIAsync(payload.Ip, payload.Port, 2_500, _logger, ct).ConfigureAwait(false);
        if (iam is not null && !string.Equals(iam.Uuid, _localUuid, StringComparison.Ordinal))
        {
            var peer = UpsertPeer(
                iam.Uuid,
                iam.Name,
                payload.Ip,
                iam.Port,
                DiscoverySource.Manual,
                iam.Version,
                avatarColor: null,
                rssiDbm: null,
                bridgeUuid: null,
                bridgeName: null);
            return peer;
        }

        if (!string.IsNullOrEmpty(payload.Uuid) && !string.Equals(payload.Uuid, _localUuid, StringComparison.Ordinal))
        {
            return UpsertPeer(
                payload.Uuid,
                payload.Name,
                payload.Ip,
                payload.Port,
                DiscoverySource.Manual,
                ProtocolConstants.ProtocolVersion,
                avatarColor: null,
                rssiDbm: null,
                bridgeUuid: null,
                bridgeName: null);
        }

        return null;
    }

    public void HandleIncomingPeersMessage(PeersMessage msg, string senderIp)
    {
        var senderPeer = _peers.Values.FirstOrDefault(p =>
            string.Equals(p.Ip, senderIp, StringComparison.Ordinal) ||
            p.AllIps.Contains(senderIp, StringComparer.Ordinal));

        var forwardCandidates = new List<GossipPeerEntry>();
        var adapters = _activeAdapters;
        var selfIps = new HashSet<string>(adapters.Select(static a => a.IpAddress), StringComparer.Ordinal);
        var hb = BuildHeartbeatBytes(includeExtras: false);

        foreach (var entry in msg.List)
        {
            if (string.Equals(entry.Uuid, _localUuid, StringComparison.Ordinal))
            {
                continue;
            }

            var validIps = entry.Ips.Where(ip => SignalingCodec.IsValidIPv4(ip) && !selfIps.Contains(ip)).ToList();
            if (validIps.Count == 0)
            {
                continue;
            }

            var prevTs = _gossipTimestamps.TryGetValue(entry.Uuid, out var existingTs) ? existingTs : 0L;
            if (entry.Ts < prevTs)
            {
                continue;
            }

            if (entry.Ts > prevTs)
            {
                _gossipTimestamps[entry.Uuid] = entry.Ts;
                forwardCandidates.Add(entry);
            }

            if (senderPeer is not null)
            {
                UpsertPeer(
                    entry.Uuid,
                    entry.Name,
                    validIps[0],
                    entry.Port,
                    DiscoverySource.Gossip,
                    ProtocolConstants.ProtocolVersion,
                    avatarColor: null,
                    rssiDbm: null,
                    bridgeUuid: senderPeer.Uuid,
                    bridgeName: senderPeer.Name,
                    extraIps: validIps);
            }

            // Probe discovered gossip IPs directly with UDP HB
            _ = SendDirectUdpProbeAsync(validIps, hb);
        }

        if (forwardCandidates.Count > 0 && msg.Hop < ProtocolConstants.MaxGossipHop)
        {
            var nextMsg = new PeersMessage(msg.Hop + 1, forwardCandidates, ProtocolConstants.ProtocolVersion);
            foreach (var peer in _peers.Values)
            {
                if (peer.Source == DiscoverySource.Gossip ||
                    string.Equals(peer.Ip, senderIp, StringComparison.Ordinal))
                {
                    continue;
                }

                _ = SendSingleShotSignalingAsync(peer.Ip, peer.Port, nextMsg);
            }
        }
    }

    public void HandleIncomingHello(HelloMessage msg, string senderIp, SignalingSession session)
    {
        if (string.Equals(msg.Uuid, _localUuid, StringComparison.Ordinal))
        {
            session.Close();
            return;
        }

        var color = ProtocolConstants.NormalizeHexColor(msg.Color);
        if (color is not null)
        {
            _knownColors[msg.Uuid] = color;
        }

        UpsertPeer(
            msg.Uuid,
            msg.Name,
            senderIp,
            ProtocolConstants.TcpSignalingPort,
            DiscoverySource.Udp,
            msg.Version,
            color,
            rssiDbm: null,
            bridgeUuid: null,
            bridgeName: null);

        PeerIdentityUpdated?.Invoke(msg.Uuid, msg.Name, color);

        session.SendAndForget(new HelloMessage(_localUuid, _localName, _localColor, ProtocolConstants.ProtocolVersion));
        session.CloseAfterDelay();
    }

    private void HandleNetworkChanged(object? sender, EventArgs e) => ScheduleNetworkRebuild(immediate: false);
    private void HandleNetworkAvailabilityChanged(object? sender, NetworkAvailabilityEventArgs e) => ScheduleNetworkRebuild(immediate: false);

    private void ScheduleNetworkRebuild(bool immediate)
    {
        if (!_started || !_enableNetworkDiscovery || _disposed)
        {
            return;
        }

        var cts = new CancellationTokenSource();
        var old = Interlocked.Exchange(ref _networkDebounceCts, cts);
        try { old?.Cancel(); } catch { }
        old?.Dispose();

        _ = Task.Run(async () =>
        {
            try
            {
                if (!immediate)
                {
                    await Task.Delay(1_000, cts.Token).ConfigureAwait(false);
                }

                RebuildNetworkListeners();
                RestartHeartbeatTimer(immediateSend: true);
                await RunDiscoveryLadderAsync(includeSlash24Probe: false, cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // Debounced
            }
        });
    }

    private void RebuildNetworkListeners()
    {
        TeardownNetworkListeners();

        var all = WindowsNetworkHelper.EnumerateActiveIPv4Adapters();
        var selected = WindowsNetworkHelper.SelectAdaptersForDiscovery(all, _adapterPreference);
        _activeAdapters = selected;
        AdaptersChanged?.Invoke(all);

        _logger?.LogInformation("Enumerated {Total} IPv4 adapters ({Selected} selected under {Mode})",
            all.Count, selected.Count, _adapterPreference);

        if (selected.Count == 0)
        {
            return;
        }

        StartUdpDiscoverySocket();
        StartMdnsDiscovery(selected);
    }

    private void TeardownNetworkListeners()
    {
        MdnsActive = false;
        UdpActive = false;

        try { _serviceDiscovery?.Unadvertise(); } catch { }
        try { _serviceDiscovery?.Dispose(); } catch { }
        _serviceDiscovery = null;
        _activeProfile = null;

        try { _mdns?.Stop(); } catch { }
        try { _mdns?.Dispose(); } catch { }
        _mdns = null;

        try { _udpRxSocket?.Dispose(); } catch { }
        _udpRxSocket = null;
    }

    private void StartUdpDiscoverySocket()
    {
        try
        {
            var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            sock.ExclusiveAddressUse = false;
            sock.EnableBroadcast = true;
            WindowsNetworkHelper.DisableUdpConnReset(sock);
            sock.Bind(new IPEndPoint(IPAddress.Any, ProtocolConstants.UdpDiscoveryPort));

            _udpRxSocket = sock;
            UdpActive = true;
            LastUdpError = null;
            _ = Task.Run(() => UdpReceiveLoopAsync(sock, _rootCts.Token));
            _logger?.LogInformation("UDP discovery listening on 0.0.0.0:{Port}", ProtocolConstants.UdpDiscoveryPort);
        }
        catch (Exception ex)
        {
            UdpActive = false;
            LastUdpError = ex.Message;
            _logger?.LogWarning(ex, "Failed to bind UDP discovery socket on :{Port}", ProtocolConstants.UdpDiscoveryPort);
        }
    }

    private async Task UdpReceiveLoopAsync(Socket sock, CancellationToken ct)
    {
        var buffer = new byte[2048];
        EndPoint remoteEp = new IPEndPoint(IPAddress.Any, 0);

        try
        {
            while (!ct.IsCancellationRequested)
            {
                var res = await sock.ReceiveFromAsync(buffer, SocketFlags.None, remoteEp, ct).ConfigureAwait(false);
                if (res.ReceivedBytes <= 0)
                {
                    continue;
                }

                var senderIp = WindowsNetworkHelper.NormalizeIPv4(res.RemoteEndPoint);
                if (string.IsNullOrEmpty(senderIp))
                {
                    continue;
                }

                var hb = SignalingCodec.DecodeHeartbeatBytes(buffer.AsSpan(0, res.ReceivedBytes));
                if (hb is null || string.Equals(hb.Uuid, _localUuid, StringComparison.Ordinal))
                {
                    continue;
                }

                UpsertPeer(
                    hb.Uuid,
                    hb.Name,
                    senderIp,
                    hb.Port,
                    DiscoverySource.Udp,
                    hb.Version,
                    hb.Color,
                    hb.Rssi,
                    bridgeUuid: null,
                    bridgeName: null);
            }
        }
        catch (OperationCanceledException)
        {
            // Expected on rebuild/shutdown
        }
        catch (ObjectDisposedException)
        {
            // Expected on rebuild/shutdown
        }
        catch (Exception ex)
        {
            _logger?.LogDebug(ex, "UDP discovery receive loop terminated");
        }
    }

    private void StartMdnsDiscovery(IReadOnlyList<NetworkAdapterInfo> selected)
    {
        try
        {
            var selectedIds = new HashSet<string>(selected.Select(static a => a.Id), StringComparer.OrdinalIgnoreCase);
            var mdns = new MulticastService(nics => nics.Where(n =>
                n.OperationalStatus == OperationalStatus.Up &&
                selectedIds.Contains(n.Id)))
            {
                UseIpv4 = true,
                UseIpv6 = false,
                IgnoreDuplicateMessages = true
            };

            var sd = new ServiceDiscovery(mdns);
            sd.ServiceInstanceDiscovered += OnMdnsServiceInstanceDiscovered;
            sd.ServiceInstanceShutdown += OnMdnsServiceInstanceShutdown;

            mdns.Start();
            _mdns = mdns;
            _serviceDiscovery = sd;

            RestartMdnsAdvertisement();
            sd.QueryServiceInstances(ProtocolConstants.NsdServiceType);
            MdnsActive = true;
            LastMdnsError = null;
            _logger?.LogInformation("mDNS service discovery active for {Type}", ProtocolConstants.NsdServiceType);
        }
        catch (Exception ex)
        {
            MdnsActive = false;
            LastMdnsError = ex.Message;
            _logger?.LogWarning(ex, "Failed to initialize mDNS service discovery");
        }
    }

    private void RestartMdnsAdvertisement()
    {
        var sd = _serviceDiscovery;
        if (sd is null || string.IsNullOrEmpty(_localUuid))
        {
            return;
        }

        try
        {
            if (_activeProfile is not null)
            {
                sd.Unadvertise(_activeProfile);
            }

            var ips = _activeAdapters
                .Select(static a => IPAddress.TryParse(a.IpAddress, out var ip) ? ip : null)
                .Where(static ip => ip is not null)
                .Cast<IPAddress>()
                .ToList();

            var profile = new ServiceProfile(
                _localUuid,
                ProtocolConstants.NsdServiceType,
                _signalingPort,
                ips);

            profile.AddProperty("uuid", _localUuid);
            profile.AddProperty("name", ProtocolConstants.TruncateUtf8(_localName, ProtocolConstants.MaxTxtNameBytes));
            profile.AddProperty("port", _signalingPort.ToString());
            profile.AddProperty("v", ProtocolConstants.ProtocolVersion.ToString());
            if (_localColor is not null)
            {
                profile.AddProperty("color", _localColor);
            }

            sd.Advertise(profile);
            _activeProfile = profile;
        }
        catch (Exception ex)
        {
            _logger?.LogWarning(ex, "Unable to advertise mDNS profile");
        }
    }

    private void OnMdnsServiceInstanceDiscovered(object? sender, ServiceInstanceDiscoveryEventArgs e)
    {
        var instanceFullName = e.ServiceInstanceName.ToString();
        if (!instanceFullName.Contains(ProtocolConstants.NsdServiceType, StringComparison.OrdinalIgnoreCase))
        {
            return;
        }

        var allRecords = e.Message.Answers.Concat(e.Message.AdditionalRecords).ToList();
        var srv = allRecords.OfType<SRVRecord>().FirstOrDefault();
        var txtRecords = allRecords.OfType<TXTRecord>().ToList();
        var txtDict = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);

        foreach (var txt in txtRecords)
        {
            foreach (var entry in txt.Strings)
            {
                var eq = entry.IndexOf('=');
                if (eq > 0)
                {
                    var key = entry[..eq].Trim();
                    var val = entry[(eq + 1)..].Trim();
                    txtDict[key] = val;
                }
            }
        }

        var uuid = txtDict.TryGetValue("uuid", out var u) && !string.IsNullOrEmpty(u)
            ? u
            : e.ServiceInstanceName.Labels.FirstOrDefault() ?? string.Empty;

        if (string.IsNullOrEmpty(uuid) || string.Equals(uuid, _localUuid, StringComparison.Ordinal))
        {
            return;
        }

        var now = DateTimeOffset.UtcNow;
        if (_peers.TryGetValue(uuid, out var existing) &&
            existing.Source == DiscoverySource.Mdns &&
            (now - existing.LastSeenAt).TotalSeconds < 10.0)
        {
            return;
        }

        if (_bonjourResolveThrottle.TryGetValue(uuid, out var lastQuery) &&
            (now - lastQuery).TotalSeconds < 2.0)
        {
            return;
        }

        var aRecord = allRecords.OfType<ARecord>()
            .Select(static r => r.Address)
            .FirstOrDefault(static a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a));

        var resolvedIp = aRecord?.ToString()
                         ?? WindowsNetworkHelper.NormalizeIPv4(e.RemoteEndPoint);

        if (string.IsNullOrEmpty(resolvedIp) || resolvedIp.StartsWith("169.254.", StringComparison.Ordinal))
        {
            if (srv is not null)
            {
                _bonjourResolveThrottle[uuid] = now;
                try { _mdns?.SendQuery(srv.Target, DnsClass.IN, DnsType.A); } catch { }
            }
            return;
        }

        var port = ProtocolConstants.TcpSignalingPort;
        if (txtDict.TryGetValue("port", out var portTxt) && int.TryParse(portTxt, out var pt) && pt is >= 1 and <= 65535)
        {
            port = (ushort)pt;
        }
        else if (srv is not null && srv.Port > 0)
        {
            port = srv.Port;
        }

        var protoVer = ProtocolConstants.ProtocolVersionV1;
        if (txtDict.TryGetValue("v", out var verTxt) && int.TryParse(verTxt, out var vParsed))
        {
            if (vParsed != 1 && vParsed != 2) return;
            protoVer = vParsed;
        }

        var name = txtDict.TryGetValue("name", out var nVal) && !string.IsNullOrEmpty(nVal)
            ? nVal
            : ProtocolConstants.FallbackUserName;
        var color = txtDict.TryGetValue("color", out var cVal) ? ProtocolConstants.NormalizeHexColor(cVal) : null;

        UpsertPeer(
            uuid,
            name,
            resolvedIp,
            port,
            DiscoverySource.Mdns,
            protoVer,
            color,
            rssiDbm: null,
            bridgeUuid: null,
            bridgeName: null);
    }

    private void OnMdnsServiceInstanceShutdown(object? sender, ServiceInstanceShutdownEventArgs e)
    {
        var labelUuid = e.ServiceInstanceName.Labels.FirstOrDefault();
        if (string.IsNullOrEmpty(labelUuid))
        {
            return;
        }

        if (_peers.TryGetValue(labelUuid, out var existing) && existing.Source == DiscoverySource.Mdns)
        {
            _peers.TryRemove(labelUuid, out _);
            PeersChanged?.Invoke(SnapshotPeers());
        }
    }

    private DiscoveredPeer UpsertPeer(
        string uuid,
        string name,
        string ip,
        ushort port,
        DiscoverySource source,
        int protocolVersion,
        string? avatarColor,
        int? rssiDbm,
        string? bridgeUuid,
        string? bridgeName,
        IReadOnlyList<string>? extraIps = null)
    {
        var now = DateTimeOffset.UtcNow;
        var normColor = ProtocolConstants.NormalizeHexColor(avatarColor);
        if (normColor is not null)
        {
            _knownColors[uuid] = normColor;
        }
        else if (_knownColors.TryGetValue(uuid, out var cachedColor))
        {
            normColor = cachedColor;
        }

        var isNewPeer = !_peers.ContainsKey(uuid);
        var updated = _peers.AddOrUpdate(
            uuid,
            _ =>
            {
                var ips = BuildMergedIps(ip, extraIps, []);
                return new DiscoveredPeer
                {
                    Uuid = uuid,
                    Name = name,
                    Ip = ip,
                    Port = port,
                    LastSeenAt = now,
                    Source = source,
                    AllIps = ips,
                    ProtocolVersion = protocolVersion,
                    BridgeUuid = source is DiscoverySource.Mdns or DiscoverySource.Udp ? null : bridgeUuid,
                    BridgeName = source is DiscoverySource.Mdns or DiscoverySource.Udp ? null : bridgeName,
                    IsHotspotPeer = WindowsNetworkHelper.IsHotspotAddress(ip),
                    AvatarColor = normColor,
                    RssiDbm = rssiDbm
                };
            },
            (_, existing) =>
            {
                var keepDirect = (existing.Source == DiscoverySource.Mdns || existing.Source == DiscoverySource.Udp) &&
                                 source is not DiscoverySource.Mdns and not DiscoverySource.Udp;

                var chosenSource = keepDirect ? existing.Source : source;
                var chosenIp = keepDirect ? existing.Ip : ip;
                var chosenPort = keepDirect ? existing.Port : port;
                var ips = BuildMergedIps(chosenIp, extraIps, existing.AllIps, ip);

                return existing with
                {
                    Name = string.IsNullOrWhiteSpace(name) ? existing.Name : name,
                    Ip = chosenIp,
                    Port = chosenPort,
                    LastSeenAt = now,
                    Source = chosenSource,
                    AllIps = ips,
                    ProtocolVersion = Math.Max(existing.ProtocolVersion, protocolVersion),
                    BridgeUuid = chosenSource is DiscoverySource.Mdns or DiscoverySource.Udp ? null : bridgeUuid ?? existing.BridgeUuid,
                    BridgeName = chosenSource is DiscoverySource.Mdns or DiscoverySource.Udp ? null : bridgeName ?? existing.BridgeName,
                    IsHotspotPeer = WindowsNetworkHelper.IsHotspotAddress(chosenIp),
                    AvatarColor = normColor ?? existing.AvatarColor,
                    RssiDbm = rssiDbm ?? existing.RssiDbm
                };
            });

        PeersChanged?.Invoke(SnapshotPeers());

        // Exchange HELLO automatically if avatar color is missing and peer is directly reachable
        if (updated.AvatarColor is null && source != DiscoverySource.Gossip)
        {
            _ = ExchangeHelloColorAsync(uuid, updated.Ip, updated.Port);
        }

        if (isNewPeer && source != DiscoverySource.Gossip)
        {
            _ = Task.Run(async () =>
            {
                await Task.Delay(1_000).ConfigureAwait(false);
                await BroadcastGossipAsync(_rootCts.Token).ConfigureAwait(false);
            });
        }

        return updated;
    }

    private static List<string> BuildMergedIps(
        string primaryIp,
        IReadOnlyList<string>? extraIps,
        IReadOnlyList<string> existingIps,
        string? secondIp = null)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var list = new List<string>();

        void AddIfValid(string? s)
        {
            if (!string.IsNullOrEmpty(s) && SignalingCodec.IsValidIPv4(s) && seen.Add(s))
            {
                list.Add(s);
            }
        }

        AddIfValid(primaryIp);
        AddIfValid(secondIp);
        if (extraIps is not null)
        {
            foreach (var ip in extraIps) AddIfValid(ip);
        }
        foreach (var ip in existingIps) AddIfValid(ip);
        return list;
    }

    private async Task ExchangeHelloColorAsync(string peerUuid, string ip, ushort port)
    {
        var color = await SignalingClient.SendHelloAsync(ip, port, _localUuid, _localName, _localColor, _logger)
            .ConfigureAwait(false);
        if (color is not null)
        {
            _knownColors[peerUuid] = color;
            if (_peers.TryGetValue(peerUuid, out var peer))
            {
                _peers[peerUuid] = peer with { AvatarColor = color };
                PeersChanged?.Invoke(SnapshotPeers());
                PeerIdentityUpdated?.Invoke(peerUuid, peer.Name, color);
            }
        }
    }

    private async Task ProbeWhoAmIAndUpsertAsync(string ip, DiscoverySource source, CancellationToken ct)
    {
        if (_activeAdapters.Any(a => string.Equals(a.IpAddress, ip, StringComparison.Ordinal)))
        {
            return;
        }

        var iam = await SignalingClient.ProbeWhoAmIAsync(ip, ProtocolConstants.TcpSignalingPort, 1_500, _logger, ct)
            .ConfigureAwait(false);
        if (iam is not null && !string.Equals(iam.Uuid, _localUuid, StringComparison.Ordinal))
        {
            UpsertPeer(iam.Uuid, iam.Name, ip, iam.Port, source, iam.Version, null, null, null, null);
        }
    }

    private void RestartHeartbeatTimer(bool immediateSend)
    {
        var newCts = CancellationTokenSource.CreateLinkedTokenSource(_rootCts.Token);
        var oldCts = Interlocked.Exchange(ref _heartbeatLoopCts, newCts);
        try { oldCts?.Cancel(); } catch { }
        oldCts?.Dispose();

        var intervalSec = DiscoveryPolicy.HeartbeatIntervalSeconds(_batteryMode, _isUiVisible, _isBatterySaver, _isSleeping);
        if (!intervalSec.HasValue || !_enableNetworkDiscovery)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            if (immediateSend)
            {
                await SendHeartbeatBurstAsync(newCts.Token).ConfigureAwait(false);
            }

            using var timer = new PeriodicTimer(TimeSpan.FromSeconds(intervalSec.Value));
            try
            {
                while (await timer.WaitForNextTickAsync(newCts.Token).ConfigureAwait(false))
                {
                    await SendHeartbeatBurstAsync(newCts.Token).ConfigureAwait(false);
                }
            }
            catch (OperationCanceledException)
            {
                // Normal on mode switch or stop
            }
        });
    }

    private void StartBackgroundMaintenanceLoops(CancellationToken ct)
    {
        // Prune stale peers + probe link quality + send periodic gossip
        _ = Task.Run(async () =>
        {
            using var timer = new PeriodicTimer(TimeSpan.FromSeconds(15));
            var tickCount = 0;
            try
            {
                while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
                {
                    tickCount++;
                    PruneStalePeers();

                    if (_isUiVisible && _activeAdapters.Count > 0)
                    {
                        _ = ProbeAllLinkQualitiesAsync(ct);
                    }

                    if (tickCount % 2 == 0 && !_peers.IsEmpty)
                    {
                        _ = BroadcastGossipAsync(ct);
                    }
                }
            }
            catch (OperationCanceledException)
            {
                // Expected on shutdown
            }
        });
    }

    private void PruneStalePeers()
    {
        var intervalSec = DiscoveryPolicy.HeartbeatIntervalSeconds(_batteryMode, _isUiVisible, _isBatterySaver, _isSleeping);
        var staleSec = DiscoveryPolicy.PeerStaleSeconds(intervalSec);
        var now = DateTimeOffset.UtcNow;
        var removed = false;

        foreach (var (uuid, peer) in _peers)
        {
            var limit = peer.Source == DiscoverySource.Gossip ? ProtocolConstants.GossipExpiryMs / 1000.0 : staleSec;
            if ((now - peer.LastSeenAt).TotalSeconds > limit)
            {
                if (_peers.TryRemove(uuid, out _))
                {
                    removed = true;
                }
            }
        }

        if (removed)
        {
            PeersChanged?.Invoke(SnapshotPeers());
        }
        _linkQuality.PruneOfflinePeers(_peers.Keys.ToHashSet(StringComparer.Ordinal));
    }

    private async Task ProbeAllLinkQualitiesAsync(CancellationToken ct)
    {
        var tasks = _peers.Values.Select(async peer =>
        {
            var rtt = await SignalingClient.ProbeRttMsAsync(peer.Ip, peer.Port, LinkQualityTracker.ProbeTimeoutMs, _logger, ct)
                .ConfigureAwait(false);
            _linkQuality.RecordProbeSample(peer.Uuid, rtt);
        });

        await Task.WhenAll(tasks).ConfigureAwait(false);
    }

    private async Task BroadcastGossipAsync(CancellationToken ct)
    {
        var selfIps = _activeAdapters.Select(static a => a.IpAddress).ToList();
        if (selfIps.Count == 0 || string.IsNullOrEmpty(_localUuid))
        {
            return;
        }

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var list = new List<GossipPeerEntry>
        {
            new(_localUuid, _localName, selfIps, _signalingPort, nowMs)
        };

        foreach (var peer in _peers.Values)
        {
            if (peer.Source == DiscoverySource.Gossip)
            {
                continue;
            }

            list.Add(new GossipPeerEntry(
                peer.Uuid,
                peer.Name,
                peer.AllIps.Count > 0 ? peer.AllIps : [peer.Ip],
                peer.Port,
                nowMs));
        }

        var msg = new PeersMessage(1, list, ProtocolConstants.ProtocolVersion);
        foreach (var peer in _peers.Values)
        {
            if (peer.Source == DiscoverySource.Gossip || ct.IsCancellationRequested)
            {
                continue;
            }

            await SendSingleShotSignalingAsync(peer.Ip, peer.Port, msg, ct).ConfigureAwait(false);
        }
    }

    private async Task SendSingleShotSignalingAsync(string ip, ushort port, SignalingMessage msg, CancellationToken ct = default)
    {
        using var session = await SignalingClient.ConnectAsync(ip, port, 2_000, _logger, ct).ConfigureAwait(false);
        if (session is null)
        {
            return;
        }

        await session.SendAsync(msg, ct).ConfigureAwait(false);
        await Task.Delay(150, ct).ConfigureAwait(false);
        session.Close();
    }

    private async Task SendDirectUdpProbeAsync(IEnumerable<string> ips, byte[] payload)
    {
        using var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        WindowsNetworkHelper.DisableUdpConnReset(sock);
        foreach (var ip in ips)
        {
            if (IPAddress.TryParse(ip, out var addr))
            {
                try
                {
                    await sock.SendToAsync(payload, SocketFlags.None,
                        new IPEndPoint(addr, ProtocolConstants.UdpDiscoveryPort)).ConfigureAwait(false);
                }
                catch
                {
                    // Ignore
                }
            }
        }
    }

    private async Task SendHeartbeatBurstAsync(CancellationToken ct)
    {
        if (string.IsNullOrEmpty(_localUuid))
        {
            return;
        }

        var adapters = _activeAdapters;
        if (adapters.Count == 0)
        {
            return;
        }

        var payload = BuildHeartbeatBytes();
        var gwTargets = WindowsNetworkHelper.BuildGatewayAndHotspotTargets(adapters);

        foreach (var adapter in adapters)
        {
            if (ct.IsCancellationRequested) break;
            if (!IPAddress.TryParse(adapter.IpAddress, out var localAddr) ||
                !IPAddress.TryParse(adapter.DirectedBroadcast, out var bcastAddr))
            {
                continue;
            }

            try
            {
                using var txSocket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                txSocket.EnableBroadcast = true;
                WindowsNetworkHelper.DisableUdpConnReset(txSocket);
                txSocket.Bind(new IPEndPoint(localAddr, 0));

                // Directed subnet broadcast per adapter (critical on Windows multi-homed machines)
                await txSocket.SendToAsync(payload, SocketFlags.None,
                    new IPEndPoint(bcastAddr, ProtocolConstants.UdpDiscoveryPort), ct).ConfigureAwait(false);

                foreach (var gw in gwTargets)
                {
                    if (IPAddress.TryParse(gw, out var gwAddr))
                    {
                        try
                        {
                            await txSocket.SendToAsync(payload, SocketFlags.None,
                                new IPEndPoint(gwAddr, ProtocolConstants.UdpDiscoveryPort), ct).ConfigureAwait(false);
                        }
                        catch
                        {
                            // Ignore unreachable gateway candidate
                        }
                    }
                }
            }
            catch (Exception ex) when (ex is not OperationCanceledException)
            {
                _logger?.LogDebug(ex, "Directed UDP broadcast failed on adapter {Name} ({Ip})", adapter.Name, adapter.IpAddress);
            }
        }
    }

    private byte[] BuildHeartbeatBytes(bool includeExtras = true)
    {
        var ts = includeExtras ? DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() : (long?)null;
        var rssi = includeExtras ? LatestRssiDbm : null;
        var color = includeExtras ? _localColor : null;
        return SignalingCodec.EncodeHeartbeatBytes(new HeartbeatPacket(
            ProtocolConstants.ProtocolVersion,
            _localUuid,
            _localName,
            _signalingPort,
            ts,
            rssi,
            color));
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        Stop();
        _networkDebounceCts?.Dispose();
        _heartbeatLoopCts?.Dispose();
        _rootCts.Dispose();
    }
}
