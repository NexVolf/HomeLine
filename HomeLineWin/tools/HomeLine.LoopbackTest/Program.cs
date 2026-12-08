using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using HomeLine.Protocol;
using Microsoft.Extensions.Logging;

namespace HomeLine.LoopbackTest;

internal sealed class SyntheticToneAudioBridge : IPcmAudioBridge
{
    private readonly double _frequencyHz;
    private int _samplePhase;
    private long _playedFrames;
    private long _playedEnergy;
    private readonly object _rxLock = new();
    private double _rxPeak;

    public long PlayedFrames => Interlocked.Read(ref _playedFrames);
    public double RxPeakNormalized { get { lock (_rxLock) return _rxPeak; } }

    public SyntheticToneAudioBridge(double frequencyHz)
    {
        _frequencyHz = frequencyHz;
    }

    public int ReadCapturedSamples(Span<short> destination, out float micLevelNormalized)
    {
        for (var i = 0; i < destination.Length; i++)
        {
            destination[i] = (short)(Math.Sin(2.0 * Math.PI * _frequencyHz * _samplePhase / ProtocolConstants.SampleRate) * 10_000.0);
            _samplePhase = (_samplePhase + 1) % ProtocolConstants.SampleRate;
        }
        micLevelNormalized = 0.55f;
        return destination.Length;
    }

    public void WritePlayoutSamples(ReadOnlySpan<short> samples)
    {
        Interlocked.Increment(ref _playedFrames);
        long peak = 0;
        for (var i = 0; i < samples.Length; i++)
        {
            var abs = Math.Abs((int)samples[i]);
            if (abs > peak) peak = abs;
        }

        if (peak > 0)
        {
            Interlocked.Add(ref _playedEnergy, peak);
            lock (_rxLock)
            {
                _rxPeak = Math.Max(_rxPeak, peak / 32768.0);
            }
        }
    }

    public void WriteRecordingMixSamples(ReadOnlySpan<short> localSamples, ReadOnlySpan<short> remoteSamples)
    {
        // Unused in synthetic loopback tool
    }
}

internal static class Program
{
    private static ushort GetFreeTcpPort()
    {
        using var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        return (ushort)((IPEndPoint)listener.LocalEndpoint).Port;
    }

    public static async Task<int> Main()
    {
        using var loggerFactory = LoggerFactory.Create(builder => builder.SetMinimumLevel(LogLevel.Warning));
        var logger = loggerFactory.CreateLogger("HomeLine.LoopbackTest");

        using var peerA = new HomeLineEngine(logger);
        using var peerB = new HomeLineEngine(logger);

        var bridgeA = new SyntheticToneAudioBridge(440.0);
        var bridgeB = new SyntheticToneAudioBridge(660.0);

        var portA = GetFreeTcpPort();
        var portB = GetFreeTcpPort();

        var incomingTcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var connectedATcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var endedBTcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        var peerBConnectedOnce = false;

        peerB.CallStateChanged += snap =>
        {
            if (snap.Stage == CallUiStage.Incoming) incomingTcs.TrySetResult(true);
            if (snap.Stage == CallUiStage.Connected) peerBConnectedOnce = true;
            if (peerBConnectedOnce && (snap.Stage == CallUiStage.Ended || snap.Stage == CallUiStage.Idle))
            {
                endedBTcs.TrySetResult(true);
            }
        };
        peerA.CallStateChanged += snap =>
        {
            if (snap.Stage == CallUiStage.Connected) connectedATcs.TrySetResult(true);
        };

        await peerA.StartAsync("loop-peer-a", "WinPeerA", "#1C1C1E", bridgeA, portA, enableDiscovery: false, bindLoopbackOnly: true);
        await peerB.StartAsync("loop-peer-b", "WinPeerB", "#34C759", bridgeB, portB, enableDiscovery: false, bindLoopbackOnly: true);

        Console.WriteLine($"[LoopbackTest] Started PeerA (127.0.0.1:{portA}) and PeerB (127.0.0.1:{portB})");

        var dialOk = await peerA.StartCallAsync("loop-peer-b", "WinPeerB", "127.0.0.1", portB, peerSupportsV2: true);
        if (!dialOk)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: PeerA failed to initiate call to PeerB.");
            return 1;
        }

        if (await Task.WhenAny(incomingTcs.Task, Task.Delay(3_000)) != incomingTcs.Task)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: PeerB did not receive INVITE within 3s.");
            return 2;
        }

        await peerB.AcceptIncomingAsync();
        if (await Task.WhenAny(connectedATcs.Task, Task.Delay(3_000)) != connectedATcs.Task)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: PeerA did not receive ACCEPT within 3s.");
            return 3;
        }

        Console.WriteLine("[LoopbackTest] Call connected! Streaming Opus 16 kHz mono synthetic audio for 1.5s...");
        await Task.Delay(1_500);

        // Verify HOLD / RESUME and REC signaling
        peerA.ToggleHold();
        await Task.Delay(150);
        if (!peerB.SnapshotState().IsRemoteHold)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: Hold state did not propagate to PeerB.");
            return 4;
        }
        peerA.ToggleHold();
        peerA.SetLocalRecording(true);
        await Task.Delay(150);
        if (!peerB.SnapshotState().IsRemoteRecording)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: REC indicator did not propagate to PeerB.");
            return 5;
        }

        var statsA = peerA.VoiceEngine.GetStatsSnapshot();
        var statsB = peerB.VoiceEngine.GetStatsSnapshot();
        Console.WriteLine($"[LoopbackTest] PeerA TX={statsA.TxPackets} RX={statsA.RxPackets} Codec={statsA.CodecName} PlayedFrames={bridgeA.PlayedFrames} Peak={bridgeA.RxPeakNormalized:F2}");
        Console.WriteLine($"[LoopbackTest] PeerB TX={statsB.TxPackets} RX={statsB.RxPackets} Codec={statsB.CodecName} PlayedFrames={bridgeB.PlayedFrames} Peak={bridgeB.RxPeakNormalized:F2}");

        if (statsA.TxPackets < 20 || statsA.RxPackets < 20 || statsB.TxPackets < 20 || statsB.RxPackets < 20 ||
            bridgeA.PlayedFrames < 10 || bridgeB.PlayedFrames < 10 ||
            bridgeA.RxPeakNormalized < 0.05 || bridgeB.RxPeakNormalized < 0.05)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: Audio packet exchange or Opus decode verification failed.");
            return 6;
        }

        peerA.EndCurrentCall();
        if (await Task.WhenAny(endedBTcs.Task, Task.Delay(2_000)) != endedBTcs.Task)
        {
            Console.Error.WriteLine("[LoopbackTest] FAIL: Clean END hangup did not propagate to PeerB.");
            return 7;
        }

        Console.WriteLine("[LoopbackTest] PASS: Full signaling + Opus audio + Hold + REC + END verified in-process.");
        return 0;
    }
}
