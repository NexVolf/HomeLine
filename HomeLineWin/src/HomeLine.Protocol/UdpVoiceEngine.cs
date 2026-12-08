using System.Buffers;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using Microsoft.Extensions.Logging;

namespace HomeLine.Protocol;

public interface IPcmAudioBridge
{
    int ReadCapturedSamples(Span<short> destination, out float micLevelNormalized);
    void WritePlayoutSamples(ReadOnlySpan<short> samples);
    void WriteRecordingMixSamples(ReadOnlySpan<short> localSamples, ReadOnlySpan<short> remoteSamples);
}

public sealed record ConferenceEndpoint(
    string PeerUuid,
    string PeerIp,
    ushort PeerAudioPort,
    IReadOnlyList<string> PeerKnownIps,
    bool IsV2,
    string CodecName);

public sealed record VoiceRuntimeStats(
    long TxPackets,
    long RxPackets,
    CallQuality Quality,
    float PacketLossPercent,
    float JitterMs,
    int BitrateKbps,
    int FrameMs,
    string CodecName,
    int JitterTargetDepthMs,
    float MicLevel);

/// <summary>
/// Full-duplex UDP voice transport supporting v1 legacy PCM16, v2 Opus/PCM16 + In-Band FEC + RED-lite + PLC,
/// 1 Hz Receiver Reports, bitrate adaptation ladder, and 4-party star-topology host mix-minus mixing.
/// Binds ONE UDP socket per call for both TX and RX (required for Android/Mac source validation).
/// </summary>
public sealed class UdpVoiceEngine : IDisposable
{
    private sealed class RemotePeerStream : IDisposable
    {
        public required string PeerUuid { get; init; }
        public required string PeerIp { get; init; }
        public required ushort PeerAudioPort { get; set; }
        public required HashSet<string> AllowedIps { get; init; }
        public required bool IsV2 { get; init; }
        public required string CodecName { get; init; }

        public readonly AdaptiveJitterBuffer JitterBuffer = new();
        public readonly BitrateAdaptationLadder Ladder;
        public readonly CallQualityMonitor QualityMonitor = new();
        public readonly OpusDecoderWrapper? Decoder;
        public readonly OpusEncoderWrapper? Encoder;

        public uint SendSeq;
        public byte[] PrevEncoded = new byte[ProtocolConstants.MaxFrameBytes];
        public int PrevEncodedLen;
        public int AccumSamples;
        public readonly short[] AccumPcm = new short[ProtocolConstants.MaxFrameSamples];
        public readonly short[] Decoded20ms = new short[ProtocolConstants.BaseFrameSamples];
        public int HighestLossReported;

        public RemotePeerStream(bool isOpus)
        {
            Ladder = new BitrateAdaptationLadder(isOpus);
            if (isOpus)
            {
                Decoder = new OpusDecoderWrapper();
                Encoder = new OpusEncoderWrapper();
            }
        }

        public void Dispose()
        {
            Decoder?.Dispose();
            Encoder?.Dispose();
        }
    }

    private readonly ILogger? _logger;
    private readonly Lock _stateLock = new();

    private Socket? _udpSocket;
    private WindowsNetworkHelper.QosRegistration? _qos;
    private CancellationTokenSource? _loopCts;
    private IPcmAudioBridge? _audioBridge;

    private RemotePeerStream? _singlePeer;
    private readonly List<RemotePeerStream> _confStreams = [];
    private bool _isConferenceHost;
    private bool _isMuted;
    private bool _isOnHold;
    private float _micLevel;

    private long _txPackets;
    private long _rxPackets;
    private long _sessionStartMs;
    private int _preferredLocalPort;
    private bool _bindLoopbackOnly;

    public ushort LocalAudioPort { get; private set; }
    public bool IsRunning { get; private set; }

    public UdpVoiceEngine(ILogger? logger = null)
    {
        _logger = logger;
    }

    public ushort PrepareUdpPort(int preferredPort = 0, bool loopbackOnly = false)
    {
        lock (_stateLock)
        {
            _bindLoopbackOnly = loopbackOnly;
            if (_udpSocket is not null && LocalAudioPort > 0)
            {
                if (preferredPort == 0 || LocalAudioPort == preferredPort)
                {
                    return LocalAudioPort;
                }
            }

            CloseSocketLocked();

            var sock = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
            sock.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
            var bindIp = loopbackOnly ? IPAddress.Loopback : IPAddress.Any;
            try
            {
                sock.Bind(new IPEndPoint(bindIp, preferredPort));
            }
            catch (SocketException) when (preferredPort > 0)
            {
                sock.Bind(new IPEndPoint(bindIp, 0));
            }

            _qos = WindowsNetworkHelper.ConfigureMediaSocket(sock, _logger);
            _udpSocket = sock;
            LocalAudioPort = (ushort)((IPEndPoint)sock.LocalEndPoint!).Port;
            _preferredLocalPort = LocalAudioPort;
            return LocalAudioPort;
        }
    }

    public void StartOneToOne(
        ConferenceEndpoint remote,
        IPcmAudioBridge audioBridge,
        bool loopbackOnly = false)
    {
        StopAudioLoopsOnly();

        lock (_stateLock)
        {
            PrepareUdpPort(_preferredLocalPort, loopbackOnly);
            _audioBridge = audioBridge;
            _isConferenceHost = false;
            ClearStreamsLocked();

            var isOpus = remote.IsV2 && string.Equals(remote.CodecName, "opus", StringComparison.OrdinalIgnoreCase);
            var stream = CreateStream(remote, isOpus);
            _singlePeer = stream;

            StartLoopsLocked();
        }
    }

    public void UpdateConferenceHostEndpoints(
        IReadOnlyList<ConferenceEndpoint> endpoints,
        IPcmAudioBridge audioBridge,
        bool loopbackOnly = false)
    {
        lock (_stateLock)
        {
            PrepareUdpPort(_preferredLocalPort, loopbackOnly);
            _audioBridge = audioBridge;
            _isConferenceHost = true;

            var byUuid = _confStreams.ToDictionary(static s => s.PeerUuid, StringComparer.Ordinal);
            if (_singlePeer is not null)
            {
                byUuid[_singlePeer.PeerUuid] = _singlePeer;
                _singlePeer = null;
            }

            var nextList = new List<RemotePeerStream>(ProtocolConstants.MaxConferenceParticipants);
            foreach (var ep in endpoints.Take(ProtocolConstants.MaxConferenceParticipants - 1))
            {
                if (byUuid.Remove(ep.PeerUuid, out var existing))
                {
                    existing.PeerAudioPort = ep.PeerAudioPort;
                    existing.AllowedIps.Add(ep.PeerIp);
                    foreach (var ip in ep.PeerKnownIps) existing.AllowedIps.Add(ip);
                    nextList.Add(existing);
                }
                else
                {
                    var isOpus = ep.IsV2 && string.Equals(ep.CodecName, "opus", StringComparison.OrdinalIgnoreCase);
                    nextList.Add(CreateStream(ep, isOpus));
                }
            }

            foreach (var leftover in byUuid.Values)
            {
                leftover.Dispose();
            }

            _confStreams.Clear();
            _confStreams.AddRange(nextList);

            if (!IsRunning)
            {
                StartLoopsLocked();
            }
        }
    }

    public void SetMuted(bool muted)
    {
        lock (_stateLock)
        {
            _isMuted = muted;
            if (muted) _micLevel = 0f;
        }
    }

    public void SetOnHold(bool hold)
    {
        lock (_stateLock)
        {
            _isOnHold = hold;
        }
    }

    public VoiceRuntimeStats GetStatsSnapshot()
    {
        lock (_stateLock)
        {
            var tx = Interlocked.Read(ref _txPackets);
            var rx = Interlocked.Read(ref _rxPackets);

            if (!_isConferenceHost && _singlePeer is not null)
            {
                var snap = _singlePeer.JitterBuffer.SnapshotStats();
                var step = _singlePeer.Ladder.CurrentStep;
                return new VoiceRuntimeStats(
                    tx,
                    rx,
                    _singlePeer.QualityMonitor.DisplayedQuality,
                    snap.PacketLossPercent,
                    snap.JitterMs,
                    step.BitrateBps / 1000,
                    step.FrameMs,
                    _singlePeer.CodecName,
                    snap.TargetDepthMs,
                    _micLevel);
            }

            if (_confStreams.Count > 0)
            {
                var worstLoss = 0f;
                var worstJitter = 0f;
                var maxDepth = 60;
                var worstQuality = CallQuality.Good;
                foreach (var s in _confStreams)
                {
                    var snap = s.JitterBuffer.SnapshotStats();
                    worstLoss = MathF.Max(worstLoss, snap.PacketLossPercent);
                    worstJitter = MathF.Max(worstJitter, snap.JitterMs);
                    maxDepth = Math.Max(maxDepth, snap.TargetDepthMs);
                    var q = s.QualityMonitor.DisplayedQuality;
                    if (q == CallQuality.Poor || (q == CallQuality.Fair && worstQuality == CallQuality.Good))
                    {
                        worstQuality = q;
                    }
                }

                return new VoiceRuntimeStats(
                    tx,
                    rx,
                    worstQuality,
                    worstLoss,
                    worstJitter,
                    24,
                    20,
                    "opus",
                    maxDepth,
                    _micLevel);
            }

            return new VoiceRuntimeStats(tx, rx, CallQuality.Good, 0f, 0f, 24, 20, "opus", 60, _micLevel);
        }
    }

    public bool IsFirewallLikelyBlockingInbound(long elapsedMs)
    {
        return elapsedMs >= 5_000 &&
               Interlocked.Read(ref _txPackets) >= 25 &&
               Interlocked.Read(ref _rxPackets) == 0;
    }

    public void Stop(bool keepPreparedSocket = false)
    {
        StopAudioLoopsOnly();

        lock (_stateLock)
        {
            ClearStreamsLocked();
            _isConferenceHost = false;
            _audioBridge = null;
            if (!keepPreparedSocket)
            {
                CloseSocketLocked();
            }
        }
    }

    private void StopAudioLoopsOnly()
    {
        var cts = Interlocked.Exchange(ref _loopCts, null);
        if (cts is not null)
        {
            try { cts.Cancel(); } catch { }
            cts.Dispose();
        }
        IsRunning = false;
    }

    private void StartLoopsLocked()
    {
        _loopCts = new CancellationTokenSource();
        Interlocked.Exchange(ref _txPackets, 0);
        Interlocked.Exchange(ref _rxPackets, 0);
        _sessionStartMs = Environment.TickCount64;
        IsRunning = true;

        var token = _loopCts.Token;
        _ = Task.Factory.StartNew(() => ReceiveLoopAsync(token), token, TaskCreationOptions.LongRunning, TaskScheduler.Default);
        _ = Task.Factory.StartNew(() => SendAndPlayoutLoopAsync(token), token, TaskCreationOptions.LongRunning, TaskScheduler.Default);
        _ = Task.Factory.StartNew(() => ReceiverReportLoopAsync(token), token, TaskCreationOptions.LongRunning, TaskScheduler.Default);
    }

    private async Task ReceiveLoopAsync(CancellationToken ct)
    {
        var sock = _udpSocket;
        if (sock is null) return;

        var buffer = ArrayPool<byte>.Shared.Rent(4096);
        EndPoint remoteEp = new IPEndPoint(IPAddress.Any, 0);

        try
        {
            while (!ct.IsCancellationRequested)
            {
                var res = await sock.ReceiveFromAsync(buffer, SocketFlags.None, remoteEp, ct).ConfigureAwait(false);
                if (res.ReceivedBytes <= 0 || res.RemoteEndPoint is not IPEndPoint srcEp)
                {
                    continue;
                }

                var srcIp = WindowsNetworkHelper.NormalizeIPv4(srcEp);
                if (string.IsNullOrEmpty(srcIp))
                {
                    continue;
                }

                var packet = buffer.AsSpan(0, res.ReceivedBytes);
                var nowMs = Environment.TickCount64;

                lock (_stateLock)
                {
                    if (_isOnHold)
                    {
                        continue;
                    }

                    RemotePeerStream? matched = null;
                    if (!_isConferenceHost && _singlePeer is not null)
                    {
                        if (_singlePeer.AllowedIps.Contains(srcIp) ||
                            (_singlePeer.PeerAudioPort > 0 && srcEp.Port == _singlePeer.PeerAudioPort))
                        {
                            _singlePeer.AllowedIps.Add(srcIp);
                            matched = _singlePeer;
                        }
                    }
                    else
                    {
                        matched = _confStreams.FirstOrDefault(s => s.AllowedIps.Contains(srcIp) && srcEp.Port == s.PeerAudioPort)
                                  ?? _confStreams.FirstOrDefault(s => s.AllowedIps.Contains(srcIp))
                                  ?? _confStreams.FirstOrDefault(s => s.PeerAudioPort > 0 && srcEp.Port == s.PeerAudioPort);
                    }

                    if (matched is null)
                    {
                        continue;
                    }

                    var parsed = MediaPacketCodec.ParsePacket(packet);
                    if (parsed.Kind == IncomingMediaPacketKind.ReceiverReport)
                    {
                        var nextStep = matched.Ladder.OnReceiverReport(parsed.RrLossPercent, parsed.RrJitterMs);
                        matched.Encoder?.SetBitrate(nextStep.BitrateBps);
                        matched.Encoder?.SetExpectedPacketLoss(Math.Clamp(Math.Max((int)parsed.RrLossPercent, 5), 0, 50));
                        continue;
                    }

                    if (parsed.Kind is IncomingMediaPacketKind.V1Media or IncomingMediaPacketKind.V2Media)
                    {
                        Interlocked.Increment(ref _rxPackets);
                        matched.JitterBuffer.PushPacket(packet, nowMs);
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal stop
        }
        catch (ObjectDisposedException)
        {
            // Normal stop
        }
        catch (Exception ex)
        {
            _logger?.LogDebug(ex, "UDP voice receive loop ended");
        }
        finally
        {
            ArrayPool<byte>.Shared.Return(buffer);
        }
    }

    private void SendAndPlayoutLoopAsync(CancellationToken ct)
    {
        var pcmScratch = ArrayPool<short>.Shared.Rent(ProtocolConstants.MaxFrameSamples);
        var encodedScratch = ArrayPool<byte>.Shared.Rent(ProtocolConstants.MaxFrameBytes + 64);
        var txPacketBuf = ArrayPool<byte>.Shared.Rent(2048);
        var rxPayloadBuf = ArrayPool<byte>.Shared.Rent(ProtocolConstants.MaxFrameBytes);
        var decodedScratch = ArrayPool<short>.Shared.Rent(ProtocolConstants.MaxFrameSamples);
        var mixAccum = ArrayPool<int>.Shared.Rent(ProtocolConstants.BaseFrameSamples);
        var hostPlayOut = ArrayPool<short>.Shared.Rent(ProtocolConstants.BaseFrameSamples);
        var confSendOut = ArrayPool<short>.Shared.Rent(ProtocolConstants.BaseFrameSamples);

        try
        {
            var sw = Stopwatch.StartNew();
            var nextTickMs = 0L;

            while (!ct.IsCancellationRequested)
            {
                nextTickMs += ProtocolConstants.BaseFrameMs;
                var bridge = _audioBridge;
                var sock = _udpSocket;
                if (bridge is not null && sock is not null)
                {
                    var captureSpan = pcmScratch.AsSpan(0, ProtocolConstants.BaseFrameSamples);
                    var read = bridge.ReadCapturedSamples(captureSpan, out var micLevel);

                    lock (_stateLock)
                    {
                        var mutedOrHold = _isMuted || _isOnHold;
                        _micLevel = mutedOrHold ? 0f : micLevel;
                        if (mutedOrHold || read < ProtocolConstants.BaseFrameSamples)
                        {
                            captureSpan.Clear();
                        }

                        if (!_isConferenceHost && _singlePeer is not null)
                        {
                            if (!_isOnHold)
                            {
                                ProcessOneToOneTxLocked(_singlePeer, sock, captureSpan, encodedScratch, txPacketBuf);
                                ProcessOneToOneRxLocked(_singlePeer, bridge, captureSpan, rxPayloadBuf, decodedScratch);
                            }
                        }
                        else if (_isConferenceHost && _confStreams.Count > 0 && !_isOnHold)
                        {
                            ProcessConferenceHostTickLocked(
                                sock,
                                bridge,
                                captureSpan,
                                rxPayloadBuf,
                                decodedScratch,
                                encodedScratch,
                                txPacketBuf,
                                mixAccum.AsSpan(0, ProtocolConstants.BaseFrameSamples),
                                hostPlayOut.AsSpan(0, ProtocolConstants.BaseFrameSamples),
                                confSendOut.AsSpan(0, ProtocolConstants.BaseFrameSamples));
                        }
                    }
                }

                var remainingMs = nextTickMs - sw.ElapsedMilliseconds;
                if (remainingMs > 1)
                {
                    Thread.Sleep((int)(remainingMs - 1));
                }

                while (sw.ElapsedMilliseconds < nextTickMs && !ct.IsCancellationRequested)
                {
                    Thread.SpinWait(64);
                }

                // Prevent drift buildup if OS stalled > 120ms
                if (sw.ElapsedMilliseconds - nextTickMs > 120)
                {
                    nextTickMs = sw.ElapsedMilliseconds;
                }
            }
        }
        catch (Exception ex) when (!ct.IsCancellationRequested)
        {
            _logger?.LogWarning(ex, "Voice TX/RX 20ms pacing loop faulted");
        }
        finally
        {
            ArrayPool<short>.Shared.Return(pcmScratch);
            ArrayPool<byte>.Shared.Return(encodedScratch);
            ArrayPool<byte>.Shared.Return(txPacketBuf);
            ArrayPool<byte>.Shared.Return(rxPayloadBuf);
            ArrayPool<short>.Shared.Return(decodedScratch);
            ArrayPool<int>.Shared.Return(mixAccum);
            ArrayPool<short>.Shared.Return(hostPlayOut);
            ArrayPool<short>.Shared.Return(confSendOut);
        }
    }

    private void ProcessOneToOneTxLocked(
        RemotePeerStream peer,
        Socket sock,
        ReadOnlySpan<short> cap20ms,
        byte[] encodedScratch,
        byte[] txPacketBuf)
    {
        cap20ms.CopyTo(peer.AccumPcm.AsSpan(peer.AccumSamples));
        peer.AccumSamples += cap20ms.Length;

        var targetSamples = peer.Ladder.CurrentStep.FrameMs switch
        {
            60 => 960,
            40 => 640,
            _ => 320
        };

        if (peer.AccumSamples < targetSamples)
        {
            return;
        }

        SendStreamFrameLocked(peer, sock, peer.AccumPcm.AsSpan(0, targetSamples), encodedScratch, txPacketBuf);

        var leftover = peer.AccumSamples - targetSamples;
        if (leftover > 0)
        {
            peer.AccumPcm.AsSpan(targetSamples, leftover).CopyTo(peer.AccumPcm);
        }
        peer.AccumSamples = leftover;
    }

    private void ProcessOneToOneRxLocked(
        RemotePeerStream peer,
        IPcmAudioBridge bridge,
        ReadOnlySpan<short> local20ms,
        byte[] rxPayloadBuf,
        short[] decodedScratch)
    {
        var popped = peer.JitterBuffer.PopFrame(rxPayloadBuf);
        if (popped.Kind == PoppedFrameKind.Empty)
        {
            return;
        }

        var decodedCount = DecodePoppedFrame(peer, popped, rxPayloadBuf, decodedScratch);
        if (decodedCount > 0)
        {
            var playSpan = decodedScratch.AsSpan(0, decodedCount);
            bridge.WritePlayoutSamples(playSpan);
            bridge.WriteRecordingMixSamples(local20ms, playSpan[..Math.Min(local20ms.Length, playSpan.Length)]);
        }
    }

    private void ProcessConferenceHostTickLocked(
        Socket sock,
        IPcmAudioBridge bridge,
        ReadOnlySpan<short> local20ms,
        byte[] rxPayloadBuf,
        short[] decodedScratch,
        byte[] encodedScratch,
        byte[] txPacketBuf,
        Span<int> mixTotal,
        Span<short> hostOut,
        Span<short> peerOut)
    {
        mixTotal.Clear();
        for (var i = 0; i < ProtocolConstants.BaseFrameSamples; i++)
        {
            mixTotal[i] = local20ms[i];
        }

        foreach (var stream in _confStreams)
        {
            Array.Clear(stream.Decoded20ms, 0, ProtocolConstants.BaseFrameSamples);
            var popped = stream.JitterBuffer.PopFrame(rxPayloadBuf);
            if (popped.Kind != PoppedFrameKind.Empty)
            {
                var count = DecodePoppedFrame(stream, popped, rxPayloadBuf, decodedScratch);
                if (count > 0)
                {
                    var copyLen = Math.Min(count, ProtocolConstants.BaseFrameSamples);
                    decodedScratch.AsSpan(0, copyLen).CopyTo(stream.Decoded20ms);
                }
            }

            for (var i = 0; i < ProtocolConstants.BaseFrameSamples; i++)
            {
                mixTotal[i] += stream.Decoded20ms[i];
            }
        }

        // Host hears mix minus host's own mic
        for (var i = 0; i < ProtocolConstants.BaseFrameSamples; i++)
        {
            hostOut[i] = (short)Math.Clamp(mixTotal[i] - local20ms[i], short.MinValue, short.MaxValue);
        }
        bridge.WritePlayoutSamples(hostOut);
        bridge.WriteRecordingMixSamples(local20ms, hostOut);

        // Each remote participant receives mix minus their own stream (20ms frames for Android/Mac parity)
        foreach (var stream in _confStreams)
        {
            for (var i = 0; i < ProtocolConstants.BaseFrameSamples; i++)
            {
                peerOut[i] = (short)Math.Clamp(mixTotal[i] - stream.Decoded20ms[i], short.MinValue, short.MaxValue);
            }
            SendStreamFrameLocked(stream, sock, peerOut, encodedScratch, txPacketBuf);
        }
    }

    private void SendStreamFrameLocked(
        RemotePeerStream peer,
        Socket sock,
        ReadOnlySpan<short> pcmSamples,
        byte[] encodedScratch,
        byte[] txPacketBuf)
    {
        int payloadLen;
        byte codecByte;

        if (peer.IsV2 && peer.Encoder is not null)
        {
            payloadLen = peer.Encoder.Encode(pcmSamples, pcmSamples.Length, encodedScratch);
            if (payloadLen <= 0)
            {
                return;
            }
            codecByte = ProtocolConstants.CodecOpusByte;
        }
        else
        {
            payloadLen = pcmSamples.Length * 2;
            WriteLittleEndianPcm16(pcmSamples, encodedScratch);
            codecByte = ProtocolConstants.CodecPcm16Byte;
        }

        int packetLen;
        if (peer.IsV2)
        {
            var redSlice = peer.Ladder.ShouldEnableRedLite && peer.PrevEncodedLen > 0
                ? peer.PrevEncoded.AsSpan(0, peer.PrevEncodedLen)
                : ReadOnlySpan<byte>.Empty;

            packetLen = MediaPacketCodec.EncodeV2Packet(
                peer.SendSeq,
                codecByte,
                encodedScratch.AsSpan(0, payloadLen),
                redSlice,
                txPacketBuf);

            if (payloadLen <= peer.PrevEncoded.Length)
            {
                encodedScratch.AsSpan(0, payloadLen).CopyTo(peer.PrevEncoded);
                peer.PrevEncodedLen = payloadLen;
            }
        }
        else
        {
            packetLen = MediaPacketCodec.EncodeV1Packet(peer.SendSeq, encodedScratch.AsSpan(0, payloadLen), txPacketBuf);
        }

        peer.SendSeq = unchecked(peer.SendSeq + 1);
        if (packetLen <= 0 || !IPAddress.TryParse(peer.PeerIp, out var destAddr))
        {
            return;
        }

        try
        {
            sock.SendTo(txPacketBuf, 0, packetLen, SocketFlags.None, new IPEndPoint(destAddr, peer.PeerAudioPort));
            Interlocked.Increment(ref _txPackets);
        }
        catch (SocketException ex)
        {
            _logger?.LogDebug("UDP send error to {Ip}:{Port}: {Err}", peer.PeerIp, peer.PeerAudioPort, ex.Message);
        }
    }

    private async Task ReceiverReportLoopAsync(CancellationToken ct)
    {
        var rrBuf = new byte[ProtocolConstants.RrPacketBytes];
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(ProtocolConstants.RrIntervalMs));

        try
        {
            while (await timer.WaitForNextTickAsync(ct).ConfigureAwait(false))
            {
                var sock = _udpSocket;
                if (sock is null) continue;

                lock (_stateLock)
                {
                    if (_isOnHold) continue;

                    if (!_isConferenceHost && _singlePeer is not null)
                    {
                        EmitReceiverReportLocked(_singlePeer, sock, rrBuf);
                    }
                    else
                    {
                        foreach (var stream in _confStreams)
                        {
                            EmitReceiverReportLocked(stream, sock, rrBuf);
                        }
                    }
                }
            }
        }
        catch (OperationCanceledException)
        {
            // Normal stop
        }
    }

    private void EmitReceiverReportLocked(RemotePeerStream stream, Socket sock, byte[] rrBuf)
    {
        var snap = stream.JitterBuffer.SnapshotStats();
        stream.QualityMonitor.Update(snap.PacketLossPercent, snap.JitterMs);

        if (!stream.IsV2 || !IPAddress.TryParse(stream.PeerIp, out var destAddr))
        {
            return;
        }

        var len = stream.JitterBuffer.BuildReceiverReport(rrBuf);
        if (len == ProtocolConstants.RrPacketBytes)
        {
            try
            {
                sock.SendTo(rrBuf, 0, len, SocketFlags.None, new IPEndPoint(destAddr, stream.PeerAudioPort));
            }
            catch
            {
                // Ignore transient send failure
            }
        }
    }

    private static int DecodePoppedFrame(
        RemotePeerStream peer,
        PoppedFrame popped,
        byte[] payloadBuf,
        short[] decodedScratch)
    {
        if (popped.Kind == PoppedFrameKind.Payload)
        {
            if (popped.CodecByte == ProtocolConstants.CodecPcm16Byte)
            {
                return ReadLittleEndianPcm16(payloadBuf.AsSpan(0, popped.Length), decodedScratch);
            }

            if (peer.Decoder is not null)
            {
                return peer.Decoder.DecodeFrame(payloadBuf.AsSpan(0, popped.Length), decodedScratch);
            }
        }
        else if (popped.Kind == PoppedFrameKind.FecPeek && peer.Decoder is not null)
        {
            var targetSamples = Math.Clamp(popped.DurationMs * 16, 160, ProtocolConstants.MaxFrameSamples);
            return peer.Decoder.DecodeFec(payloadBuf.AsSpan(0, popped.Length), decodedScratch, targetSamples);
        }
        else if (popped.Kind == PoppedFrameKind.PlcNeeded && peer.Decoder is not null && popped.HighestSeqReceived > 0)
        {
            var targetSamples = Math.Clamp(popped.DurationMs * 16, 160, ProtocolConstants.MaxFrameSamples);
            return peer.Decoder.ConcealLoss(decodedScratch, targetSamples);
        }

        return 0;
    }

    private static RemotePeerStream CreateStream(ConferenceEndpoint ep, bool isOpus)
    {
        var ips = new HashSet<string>(StringComparer.Ordinal) { ep.PeerIp };
        foreach (var ip in ep.PeerKnownIps) ips.Add(ip);

        return new RemotePeerStream(isOpus)
        {
            PeerUuid = ep.PeerUuid,
            PeerIp = ep.PeerIp,
            PeerAudioPort = ep.PeerAudioPort,
            AllowedIps = ips,
            IsV2 = ep.IsV2,
            CodecName = isOpus ? "opus" : "pcm16"
        };
    }

    private static int WriteLittleEndianPcm16(ReadOnlySpan<short> samples, byte[] dest)
    {
        for (var i = 0; i < samples.Length; i++)
        {
            var s = samples[i];
            dest[i * 2] = (byte)(s & 0xFF);
            dest[i * 2 + 1] = (byte)((s >> 8) & 0xFF);
        }
        return samples.Length * 2;
    }

    private static int ReadLittleEndianPcm16(ReadOnlySpan<byte> bytes, short[] dest)
    {
        var samples = Math.Min(bytes.Length / 2, dest.Length);
        for (var i = 0; i < samples; i++)
        {
            dest[i] = (short)(bytes[i * 2] | (bytes[i * 2 + 1] << 8));
        }
        return samples;
    }

    private void ClearStreamsLocked()
    {
        _singlePeer?.Dispose();
        _singlePeer = null;
        foreach (var s in _confStreams) s.Dispose();
        _confStreams.Clear();
    }

    private void CloseSocketLocked()
    {
        _qos?.Dispose();
        _qos = null;
        try { _udpSocket?.Dispose(); } catch { }
        _udpSocket = null;
        LocalAudioPort = 0;
    }

    public void Dispose()
    {
        Stop();
    }
}
