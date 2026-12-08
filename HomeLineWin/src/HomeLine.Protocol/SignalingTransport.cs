using System.Collections.Concurrent;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using Microsoft.Extensions.Logging;

namespace HomeLine.Protocol;

public sealed class SignalingSession : IDisposable
{
    private readonly TcpClient _client;
    private readonly NetworkStream _stream;
    private readonly ILogger? _logger;
    private readonly CancellationTokenSource _cts = new();
    private readonly SemaphoreSlim _sendLock = new(1, 1);

    private int _closed;
    private bool _readLoopStarted;

    public string RemoteIp { get; }
    public ushort RemotePort { get; }

    public event Action<SignalingMessage>? MessageReceived;
    public event Action? Disconnected;

    internal SignalingSession(TcpClient client, string remoteIp, ushort remotePort, ILogger? logger = null)
    {
        _client = client;
        _client.NoDelay = true;
        _stream = client.GetStream();
        _logger = logger;
        RemoteIp = remoteIp;
        RemotePort = remotePort;
    }

    public void StartReceiving(int? handshakeTimeoutMs = null)
    {
        if (_readLoopStarted)
        {
            return;
        }
        _readLoopStarted = true;

        _ = Task.Run(() => ReadLoopAsync(handshakeTimeoutMs));
    }

    public async Task SendAsync(SignalingMessage message, CancellationToken ct = default)
    {
        if (Volatile.Read(ref _closed) != 0)
        {
            return;
        }

        var payload = SignalingCodec.EncodeMessageLine(message);
        await _sendLock.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (Volatile.Read(ref _closed) != 0)
            {
                return;
            }

            await _stream.WriteAsync(payload, ct).ConfigureAwait(false);
            await _stream.FlushAsync(ct).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is IOException or ObjectDisposedException or SocketException)
        {
            _logger?.LogDebug("Signaling write failed to {RemoteIp}: {Message}", RemoteIp, ex.Message);
            Close();
        }
        finally
        {
            _sendLock.Release();
        }
    }

    public void SendAndForget(SignalingMessage message)
    {
        _ = SendAsync(message, CancellationToken.None);
    }

    public void CloseAfterDelay(int delayMs = 150)
    {
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(delayMs).ConfigureAwait(false);
            }
            catch
            {
                // Ignore
            }
            Close();
        });
    }

    public void Close()
    {
        if (Interlocked.Exchange(ref _closed, 1) != 0)
        {
            return;
        }

        try { _cts.Cancel(); } catch { }
        try { _stream.Dispose(); } catch { }
        try { _client.Dispose(); } catch { }
        Disconnected?.Invoke();
    }

    private async Task ReadLoopAsync(int? handshakeTimeoutMs)
    {
        using var handshakeCts = handshakeTimeoutMs.HasValue
            ? CancellationTokenSource.CreateLinkedTokenSource(_cts.Token)
            : null;
        if (handshakeCts is not null && handshakeTimeoutMs.HasValue)
        {
            handshakeCts.CancelAfter(handshakeTimeoutMs.Value);
        }

        var activeToken = handshakeCts?.Token ?? _cts.Token;
        var seenFirstMessage = false;
        var recvChunk = new byte[4096];
        var lineBuf = new List<byte>(512);

        try
        {
            while (Volatile.Read(ref _closed) == 0)
            {
                var read = await _stream.ReadAsync(recvChunk, seenFirstMessage ? _cts.Token : activeToken).ConfigureAwait(false);
                if (read == 0)
                {
                    if (lineBuf.Count > 0)
                    {
                        var trailing = Encoding.UTF8.GetString(lineBuf.ToArray());
                        lineBuf.Clear();
                        if (SignalingCodec.DecodeMessageLine(trailing) is { } msg)
                        {
                            seenFirstMessage = true;
                            MessageReceived?.Invoke(msg);
                        }
                    }
                    break;
                }

                for (var i = 0; i < read; i++)
                {
                    var b = recvChunk[i];
                    if (b == (byte)'\n')
                    {
                        var line = Encoding.UTF8.GetString(lineBuf.ToArray());
                        lineBuf.Clear();
                        if (SignalingCodec.DecodeMessageLine(line) is { } msg)
                        {
                            if (!seenFirstMessage)
                            {
                                seenFirstMessage = true;
                                handshakeCts?.Dispose();
                            }
                            MessageReceived?.Invoke(msg);
                        }
                    }
                    else
                    {
                        lineBuf.Add(b);
                        if (lineBuf.Count > ProtocolConstants.MaxJsonLineBytes)
                        {
                            _logger?.LogWarning("Signaling line exceeded {MaxBytes}B from {RemoteIp}; closing", ProtocolConstants.MaxJsonLineBytes, RemoteIp);
                            Close();
                            return;
                        }
                    }
                }
            }
        }
        catch (OperationCanceledException) when (!seenFirstMessage && !_cts.IsCancellationRequested)
        {
            _logger?.LogDebug("Incoming signaling handshake timed out from {RemoteIp}", RemoteIp);
        }
        catch (Exception ex) when (ex is IOException or SocketException or ObjectDisposedException or OperationCanceledException)
        {
            // Expected on socket shutdown
        }
        finally
        {
            Close();
        }
    }

    public void Dispose()
    {
        Close();
        _cts.Dispose();
        _sendLock.Dispose();
    }
}

public sealed class SignalingServer : IDisposable
{
    private readonly ILogger? _logger;
    private readonly ConcurrentDictionary<SignalingSession, byte> _activeSessions = new();
    private TcpListener? _listener;
    private CancellationTokenSource? _cts;
    private Task? _acceptTask;

    public ushort ListenPort { get; private set; }
    public bool IsListening { get; private set; }
    public string? LastError { get; private set; }

    public event Action<SignalingSession>? IncomingSessionAccepted;

    public SignalingServer(ILogger? logger = null)
    {
        _logger = logger;
    }

    public async Task<bool> StartAsync(ushort port = ProtocolConstants.TcpSignalingPort, CancellationToken ct = default)
    {
        await StopAsync().ConfigureAwait(false);

        const int maxAttempts = 6;
        for (var attempt = 1; attempt <= maxAttempts; attempt++)
        {
            ct.ThrowIfCancellationRequested();
            try
            {
                var listener = new TcpListener(IPAddress.Any, port);
                listener.Server.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                listener.Server.ExclusiveAddressUse = false;
                listener.Start(backlog: 32);

                _listener = listener;
                ListenPort = (ushort)((IPEndPoint)listener.LocalEndpoint).Port;
                IsListening = true;
                LastError = null;
                _cts = new CancellationTokenSource();
                _acceptTask = Task.Run(() => AcceptLoopAsync(listener, _cts.Token));

                _logger?.LogInformation("TCP signaling listener bound on 0.0.0.0:{Port}", ListenPort);
                return true;
            }
            catch (SocketException ex) when (attempt < maxAttempts)
            {
                LastError = ex.Message;
                var delayMs = ex.SocketErrorCode == SocketError.AddressAlreadyInUse
                    ? Math.Min(750 * attempt, 4000)
                    : Math.Min(1500 * attempt, 6000);
                _logger?.LogWarning("TCP bind attempt {Attempt}/{Max} on :{Port} failed ({Error}); retrying in {Delay}ms",
                    attempt, maxAttempts, port, ex.Message, delayMs);
                await Task.Delay(delayMs, ct).ConfigureAwait(false);
            }
            catch (Exception ex)
            {
                LastError = ex.Message;
                _logger?.LogError(ex, "TCP signaling listener failed to start on :{Port}", port);
                IsListening = false;
                return false;
            }
        }

        IsListening = false;
        return false;
    }

    public async Task StopAsync()
    {
        IsListening = false;
        var cts = Interlocked.Exchange(ref _cts, null);
        if (cts is not null)
        {
            try { cts.Cancel(); } catch { }
        }

        var listener = Interlocked.Exchange(ref _listener, null);
        if (listener is not null)
        {
            try { listener.Stop(); } catch { }
        }

        foreach (var session in _activeSessions.Keys)
        {
            session.Close();
        }
        _activeSessions.Clear();

        var acceptTask = Interlocked.Exchange(ref _acceptTask, null);
        if (acceptTask is not null)
        {
            try { await acceptTask.WaitAsync(TimeSpan.FromSeconds(2)).ConfigureAwait(false); } catch { }
        }

        cts?.Dispose();
    }

    private async Task AcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        try
        {
            while (!ct.IsCancellationRequested)
            {
                var client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
                var ip = WindowsNetworkHelper.NormalizeIPv4(client.Client.RemoteEndPoint);
                var port = (client.Client.RemoteEndPoint as IPEndPoint)?.Port ?? 0;
                if (string.IsNullOrEmpty(ip) || port <= 0)
                {
                    client.Dispose();
                    continue;
                }

                var session = new SignalingSession(client, ip, (ushort)port, _logger);
                _activeSessions.TryAdd(session, 0);
                session.Disconnected += () => _activeSessions.TryRemove(session, out _);

                try
                {
                    IncomingSessionAccepted?.Invoke(session);
                    session.StartReceiving(ProtocolConstants.HandshakeTimeoutMs);
                }
                catch (Exception ex)
                {
                    _logger?.LogDebug(ex, "Error dispatching accepted signaling session from {Ip}", ip);
                    session.Close();
                }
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
        catch (SocketException ex) when (ct.IsCancellationRequested)
        {
            _logger?.LogDebug("Accept loop stopped: {Message}", ex.Message);
        }
    }

    public void Dispose()
    {
        StopAsync().GetAwaiter().GetResult();
    }
}

public static class SignalingClient
{
    public static async Task<SignalingSession?> ConnectAsync(
        string ip,
        ushort port = ProtocolConstants.TcpSignalingPort,
        int timeoutMs = ProtocolConstants.DirectConnectTimeoutMs,
        ILogger? logger = null,
        CancellationToken ct = default)
    {
        if (!IPAddress.TryParse(ip, out var address) || address.AddressFamily != AddressFamily.InterNetwork)
        {
            return null;
        }

        var client = new TcpClient(AddressFamily.InterNetwork) { NoDelay = true };
        using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        timeoutCts.CancelAfter(timeoutMs);

        try
        {
            await client.ConnectAsync(address, port, timeoutCts.Token).ConfigureAwait(false);
            var session = new SignalingSession(client, ip, port, logger);
            session.StartReceiving();
            return session;
        }
        catch
        {
            client.Dispose();
            return null;
        }
    }

    public static async Task<int?> ProbeRttMsAsync(
        string ip,
        ushort port = ProtocolConstants.TcpSignalingPort,
        int timeoutMs = LinkQualityTracker.ProbeTimeoutMs,
        ILogger? logger = null,
        CancellationToken ct = default)
    {
        using var session = await ConnectAsync(ip, port, timeoutMs, logger, ct).ConfigureAwait(false);
        if (session is null)
        {
            return null;
        }

        var callId = $"probe-{Guid.NewGuid().ToString("N")[..12]}";
        var tcs = new TaskCompletionSource<int?>(TaskCreationOptions.RunContinuationsAsynchronously);
        var sw = Stopwatch.StartNew();

        session.MessageReceived += msg =>
        {
            if (msg is PongMessage pong && string.Equals(pong.CallId, callId, StringComparison.Ordinal))
            {
                tcs.TrySetResult(Math.Max(1, (int)sw.ElapsedMilliseconds));
            }
        };
        session.Disconnected += () => tcs.TrySetResult(null);

        using var reg = CancellationTokenSource.CreateLinkedTokenSource(ct);
        reg.CancelAfter(timeoutMs);
        using var _ = reg.Token.Register(() => tcs.TrySetResult(null));

        var ts = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        await session.SendAsync(new PingMessage(callId, ts), reg.Token).ConfigureAwait(false);
        return await tcs.Task.ConfigureAwait(false);
    }

    public static async Task<IAmMessage?> ProbeWhoAmIAsync(
        string ip,
        ushort port = ProtocolConstants.TcpSignalingPort,
        int timeoutMs = 2_000,
        ILogger? logger = null,
        CancellationToken ct = default)
    {
        using var session = await ConnectAsync(ip, port, timeoutMs, logger, ct).ConfigureAwait(false);
        if (session is null)
        {
            return null;
        }

        var tcs = new TaskCompletionSource<IAmMessage?>(TaskCreationOptions.RunContinuationsAsynchronously);
        session.MessageReceived += msg =>
        {
            if (msg is IAmMessage iam)
            {
                tcs.TrySetResult(iam);
            }
        };
        session.Disconnected += () => tcs.TrySetResult(null);

        using var reg = CancellationTokenSource.CreateLinkedTokenSource(ct);
        reg.CancelAfter(timeoutMs);
        using var _ = reg.Token.Register(() => tcs.TrySetResult(null));

        await session.SendAsync(new WhoAmIMessage(), reg.Token).ConfigureAwait(false);
        return await tcs.Task.ConfigureAwait(false);
    }

    public static async Task<string?> SendHelloAsync(
        string ip,
        ushort port,
        string localUuid,
        string localName,
        string? localColor,
        ILogger? logger = null,
        CancellationToken ct = default)
    {
        using var session = await ConnectAsync(ip, port, 2_000, logger, ct).ConfigureAwait(false);
        if (session is null)
        {
            return null;
        }

        var tcs = new TaskCompletionSource<string?>(TaskCreationOptions.RunContinuationsAsynchronously);
        session.MessageReceived += msg =>
        {
            if (msg is HelloMessage hello)
            {
                tcs.TrySetResult(ProtocolConstants.NormalizeHexColor(hello.Color));
            }
        };
        session.Disconnected += () => tcs.TrySetResult(null);

        using var reg = CancellationTokenSource.CreateLinkedTokenSource(ct);
        reg.CancelAfter(2_000);
        using var _ = reg.Token.Register(() => tcs.TrySetResult(null));

        await session.SendAsync(new HelloMessage(localUuid, localName, localColor), reg.Token).ConfigureAwait(false);
        return await tcs.Task.ConfigureAwait(false);
    }
}
