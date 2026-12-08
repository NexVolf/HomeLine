using System.Collections.Concurrent;
using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging;

namespace HomeLine.Protocol;

/// <summary>
/// Transparent TCP signaling + UDP media forwarder ("via" relay bridge).
/// Forwards raw UDP datagrams between caller and callee without decoding or inspecting audio payloads.
/// </summary>
public sealed class RelayBridge : IDisposable
{
    private static readonly ConcurrentDictionary<string, RelayBridge> ActiveBridges = new(StringComparer.Ordinal);

    private readonly string _callId;
    private readonly SignalingSession _callerSession;
    private readonly string _callerIp;
    private volatile int _callerAudioPort;
    private readonly string _calleeIp;
    private readonly ushort _calleePort;
    private volatile int _calleeAudioPort;
    private readonly ILogger? _logger;
    private readonly CancellationTokenSource _cts = new();
    private readonly object _stateLock = new();

    private SignalingSession? _calleeSession;
    private Socket? _callerUdp;
    private Socket? _calleeUdp;
    private WindowsNetworkHelper.QosRegistration? _callerQos;
    private WindowsNetworkHelper.QosRegistration? _calleeQos;
    private bool _accepted;
    private bool _closed;

    private RelayBridge(
        string callId,
        SignalingSession callerSession,
        string callerIp,
        ushort callerAudioPort,
        string calleeIp,
        ushort calleePort,
        ILogger? logger)
    {
        _callId = callId;
        _callerSession = callerSession;
        _callerIp = callerIp;
        _callerAudioPort = callerAudioPort;
        _calleeIp = calleeIp;
        _calleePort = calleePort;
        _logger = logger;
    }

    public static void StartBridge(
        string callId,
        SignalingSession callerSession,
        string callerIp,
        InviteMessage invite,
        string targetIp,
        ushort targetPort,
        ILogger? logger = null)
    {
        if (string.IsNullOrEmpty(callerIp) || invite.AudioPort == 0 || string.IsNullOrEmpty(targetIp))
        {
            callerSession.SendAndForget(new RejectMessage(callId, invite.Version));
            callerSession.CloseAfterDelay();
            return;
        }

        var bridge = new RelayBridge(callId, callerSession, callerIp, invite.AudioPort, targetIp, targetPort, logger);
        if (ActiveBridges.TryGetValue(callId, out var oldBridge))
        {
            oldBridge.Stop();
        }
        ActiveBridges[callId] = bridge;

        _ = bridge.RunAsync(invite);
    }

    public static void StopAll()
    {
        foreach (var bridge in ActiveBridges.Values.ToArray())
        {
            bridge.Stop();
        }
    }

    private async Task RunAsync(InviteMessage originalInvite)
    {
        try
        {
            var callerUdp = CreateRelaySocket(out var callerRelayPort, out _callerQos);
            var calleeUdp = CreateRelaySocket(out var calleeRelayPort, out _calleeQos);
            _callerUdp = callerUdp;
            _calleeUdp = calleeUdp;

            var calleeSession = await SignalingClient.ConnectAsync(
                _calleeIp,
                _calleePort,
                ProtocolConstants.DirectConnectTimeoutMs,
                _logger,
                _cts.Token).ConfigureAwait(false);

            if (calleeSession is null)
            {
                _logger?.LogWarning("Relay bridge failed connecting to callee {CalleeIp}:{Port}", _calleeIp, _calleePort);
                await _callerSession.SendAsync(new RejectMessage(_callId, originalInvite.Version)).ConfigureAwait(false);
                _callerSession.CloseAfterDelay();
                Stop();
                return;
            }

            lock (_stateLock)
            {
                if (_closed)
                {
                    calleeSession.Close();
                    return;
                }
                _calleeSession = calleeSession;
            }

            _callerSession.MessageReceived += msg => ForwardFromCaller(msg);
            _callerSession.Disconnected += Stop;

            calleeSession.MessageReceived += msg => ForwardFromCallee(msg, callerRelayPort);
            calleeSession.Disconnected += Stop;

            _ = Task.Run(() => ForwardUdpLoopAsync(callerUdp, isCallerLeg: true, _cts.Token));
            _ = Task.Run(() => ForwardUdpLoopAsync(calleeUdp, isCallerLeg: false, _cts.Token));

            var forwardedInvite = new InviteMessage(
                originalInvite.Uuid,
                originalInvite.Name,
                calleeRelayPort,
                _callId,
                originalInvite.Caps,
                Via: null,
                TargetUuid: null,
                ConfId: originalInvite.ConfId,
                HostUuid: originalInvite.HostUuid,
                Version: originalInvite.Version);

            await calleeSession.SendAsync(forwardedInvite, _cts.Token).ConfigureAwait(false);

            _ = Task.Run(async () =>
            {
                try
                {
                    await Task.Delay(ProtocolConstants.AnswerTimeoutMs + 5_000, _cts.Token).ConfigureAwait(false);
                    var shouldAbort = false;
                    lock (_stateLock)
                    {
                        if (!_closed && !_accepted)
                        {
                            shouldAbort = true;
                        }
                    }

                    if (shouldAbort)
                    {
                        await _callerSession.SendAsync(new RejectMessage(_callId, originalInvite.Version)).ConfigureAwait(false);
                        Stop();
                    }
                }
                catch (OperationCanceledException)
                {
                    // Cancelled when call stops
                }
            });
        }
        catch (Exception ex)
        {
            _logger?.LogWarning(ex, "Relay bridge error on call {CallId}", _callId);
            await _callerSession.SendAsync(new RejectMessage(_callId, originalInvite.Version)).ConfigureAwait(false);
            Stop();
        }
    }

    private Socket CreateRelaySocket(out ushort port, out WindowsNetworkHelper.QosRegistration? qos)
    {
        var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
        sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
        sock.Bind(new IPEndPoint(IPAddress.Any, 0));
        qos = WindowsNetworkHelper.ConfigureMediaSocket(sock, _logger);
        port = (ushort)((IPEndPoint)sock.LocalEndPoint!).Port;
        return sock;
    }

    private void ForwardFromCaller(SignalingMessage msg)
    {
        var callee = _calleeSession;
        if (callee is null)
        {
            return;
        }

        callee.SendAndForget(msg);
        if (msg is EndMessage or LeaveMessage)
        {
            _ = Task.Delay(200).ContinueWith(_ => Stop());
        }
    }

    private void ForwardFromCallee(SignalingMessage msg, ushort callerRelayPort)
    {
        if (msg is AcceptMessage accept)
        {
            lock (_stateLock)
            {
                _accepted = true;
                _calleeAudioPort = accept.AudioPort;
            }

            var rewritten = accept with { AudioPort = callerRelayPort };
            _callerSession.SendAndForget(rewritten);
            return;
        }

        _callerSession.SendAndForget(msg);
        if (msg is RejectMessage or BusyMessage or EndMessage)
        {
            _ = Task.Delay(200).ContinueWith(_ => Stop());
        }
    }

    private async Task ForwardUdpLoopAsync(Socket socket, bool isCallerLeg, CancellationToken ct)
    {
        var buffer = new byte[4096];
        EndPoint remoteEp = new IPEndPoint(IPAddress.Any, 0);

        try
        {
            while (!ct.IsCancellationRequested)
            {
                var res = await socket.ReceiveFromAsync(buffer, SocketFlags.None, remoteEp, ct).ConfigureAwait(false);
                if (res.ReceivedBytes <= 0 || res.RemoteEndPoint is not IPEndPoint srcEp)
                {
                    continue;
                }

                var srcIp = WindowsNetworkHelper.NormalizeIPv4(srcEp);
                if (string.IsNullOrEmpty(srcIp))
                {
                    continue;
                }

                var expectedIp = isCallerLeg ? _callerIp : _calleeIp;
                var expectedPort = isCallerLeg ? _callerAudioPort : _calleeAudioPort;
                if (!string.Equals(srcIp, expectedIp, StringComparison.Ordinal) &&
                    (expectedPort <= 0 || srcEp.Port != expectedPort))
                {
                    continue;
                }

                if (isCallerLeg)
                {
                    _callerAudioPort = srcEp.Port;
                }
                else if (srcEp.Port > 0)
                {
                    _calleeAudioPort = srcEp.Port;
                }

                var outSock = isCallerLeg ? _calleeUdp : _callerUdp;
                var destIp = isCallerLeg ? _calleeIp : _callerIp;
                var destPort = isCallerLeg ? _calleeAudioPort : _callerAudioPort;
                if (outSock is null || destPort <= 0 || !IPAddress.TryParse(destIp, out var destAddr))
                {
                    continue;
                }

                await outSock.SendToAsync(
                    new ReadOnlyMemory<byte>(buffer, 0, res.ReceivedBytes),
                    SocketFlags.None,
                    new IPEndPoint(destAddr, destPort),
                    ct).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException)
        {
            // Normal shutdown
        }
        catch (ObjectDisposedException)
        {
            // Normal shutdown
        }
        catch (Exception ex)
        {
            _logger?.LogDebug(ex, "Relay UDP loop stopped for {CallId}", _callId);
        }
    }

    public void Stop()
    {
        lock (_stateLock)
        {
            if (_closed) return;
            _closed = true;
        }

        ActiveBridges.TryRemove(_callId, out _);

        try { _cts.Cancel(); } catch { }
        try { _callerQos?.Dispose(); } catch { }
        try { _calleeQos?.Dispose(); } catch { }
        try { _callerUdp?.Dispose(); } catch { }
        try { _calleeUdp?.Dispose(); } catch { }
        try { _callerSession.Close(); } catch { }
        try { _calleeSession?.Close(); } catch { }
    }

    public void Dispose()
    {
        Stop();
        _cts.Dispose();
    }
}
