using System.Net;
using HomeLine.Protocol;
using Xunit;

namespace HomeLine.Protocol.Tests;

public class AudioAndQualityBehaviorTests
{
    [Fact]
    public void OpusCodec_PureCSharp_EncodesDecodesAndConceals16kHzMono()
    {
        using var encoder = new OpusEncoderWrapper();
        using var decoder = new OpusDecoderWrapper();

        var input = new short[320];
        for (var i = 0; i < input.Length; i++)
        {
            input[i] = (short)(Math.Sin(2 * Math.PI * 440.0 * i / 16000.0) * 12_000);
        }

        var encoded = new byte[512];
        var len = encoder.Encode(input, 320, encoded);
        Assert.True(len > 2);

        var decoded = new short[960];
        var samples = decoder.DecodeFrame(encoded.AsSpan(0, len), decoded);
        Assert.Equal(320, samples);

        // Verify PLC generates 320 samples without throwing
        var plc = new short[320];
        var plcSamples = decoder.ConcealLoss(plc, 320);
        Assert.Equal(320, plcSamples);
    }

    [Fact]
    public void AdaptiveJitterBuffer_ExpandsOnJitter_RecoversRedLite_AndPeeksFec()
    {
        var jb = new AdaptiveJitterBuffer();

        // Prime first 3 packets (0, 1, 2) with 100ms jitter spike -> targetDepth jumps toward 200ms
        var pkt = new byte[128];
        var len0 = MediaPacketCodec.EncodeV2Packet(0, ProtocolConstants.CodecOpusByte, [1, 2, 3], [], pkt);
        jb.PushPacket(pkt.AsSpan(0, len0), 1000);

        // Packet 1 missed on wire, packet 2 carries RED-lite for seq 1 + primary seq 2
        var len2 = MediaPacketCodec.EncodeV2Packet(2, ProtocolConstants.CodecOpusByte, [7, 8, 9], [4, 5, 6], pkt);
        jb.PushPacket(pkt.AsSpan(0, len2), 1140);

        // Fill more frames to meet priming depth
        for (uint seq = 3; seq <= 12; seq++)
        {
            if (seq == 5) continue; // drop seq 5 deliberately without RED-lite to trigger FEC peek from seq 6
            var l = MediaPacketCodec.EncodeV2Packet(seq, ProtocolConstants.CodecOpusByte, [(byte)seq, 10], [], pkt);
            jb.PushPacket(pkt.AsSpan(0, l), 1000 + seq * 20);
        }

        var snap = jb.SnapshotStats();
        Assert.InRange(snap.TargetDepthMs, 60, 200);

        var outPayload = new byte[1920];
        var p0 = jb.PopFrame(outPayload);
        Assert.Equal(PoppedFrameKind.Payload, p0.Kind);
        Assert.Equal(0u, p0.Sequence);

        // seq 1 recovered via RED-lite carried inside seq 2
        var p1 = jb.PopFrame(outPayload);
        Assert.Equal(PoppedFrameKind.Payload, p1.Kind);
        Assert.Equal(1u, p1.Sequence);
        Assert.True(p1.IsRedRecovered);

        var p2 = jb.PopFrame(outPayload);
        var p3 = jb.PopFrame(outPayload);
        var p4 = jb.PopFrame(outPayload);
        Assert.Equal(4u, p4.Sequence);

        // seq 5 missing, seq 6 present -> returns FecPeek carrying seq 6 bytes while preserving seq 6 for next pop
        var p5 = jb.PopFrame(outPayload);
        Assert.Equal(PoppedFrameKind.FecPeek, p5.Kind);
        Assert.Equal(5u, p5.Sequence);

        var p6 = jb.PopFrame(outPayload);
        Assert.Equal(PoppedFrameKind.Payload, p6.Kind);
        Assert.Equal(6u, p6.Sequence);
    }

    [Fact]
    public void BitrateLadder_StepsDownFast_AndRecoversAfterTenGoodRrs()
    {
        var ladder = new BitrateAdaptationLadder(isOpus: true);
        Assert.Equal(new BitrateStep(24_000, 20), ladder.CurrentStep);
        Assert.False(ladder.ShouldEnableRedLite);

        var down = ladder.OnReceiverReport(lossPercent: 8, jitterMs: 20);
        Assert.Equal(new BitrateStep(16_000, 20), down);
        Assert.True(ladder.ShouldEnableRedLite); // > 5% loss enables RED-lite

        for (var i = 0; i < 9; i++)
        {
            Assert.Equal(1, ladder.StepIndex);
            ladder.OnReceiverReport(lossPercent: 0, jitterMs: 10);
        }

        var recovered = ladder.OnReceiverReport(lossPercent: 0, jitterMs: 10);
        Assert.Equal(new BitrateStep(24_000, 20), recovered);
        Assert.False(ladder.ShouldEnableRedLite);
    }

    [Fact]
    public void LinkQualityTracker_And_NetworkHelpers_FollowExactRules()
    {
        Assert.Equal(4, LinkQualityTracker.ScoreProbeSample(20, 0f, 0));
        Assert.Equal(3, LinkQualityTracker.ScoreProbeSample(75, 0f, 0));
        Assert.Equal(2, LinkQualityTracker.ScoreProbeSample(180, 0f, 0));
        Assert.Equal(0, LinkQualityTracker.ScoreProbeSample(20, 0f, 2)); // 2 consecutive misses = 0 immediately

        Assert.Equal(1, LinkQualityTracker.ScoreCallMetrics(18f, 10f));
        Assert.Equal(4, LinkQualityTracker.ScoreCallMetrics(0.5f, 12f));

        var bcast = WindowsNetworkHelper.ComputeDirectedBroadcast(
            IPAddress.Parse("192.168.1.45"),
            IPAddress.Parse("255.255.255.0"));
        Assert.Equal("192.168.1.255", bcast.ToString());

        Assert.Equal(AdapterKind.Virtual, WindowsNetworkHelper.ClassifyAdapter(
            System.Net.NetworkInformation.NetworkInterfaceType.Ethernet,
            "vEthernet (WSL (Hyper-V firewall))",
            "Hyper-V Virtual Ethernet Adapter"));
        Assert.Equal(AdapterKind.Wifi, WindowsNetworkHelper.ClassifyAdapter(
            System.Net.NetworkInformation.NetworkInterfaceType.Wireless80211,
            "Wi-Fi",
            "Intel(R) Wi-Fi 6E AX211"));
    }
}
