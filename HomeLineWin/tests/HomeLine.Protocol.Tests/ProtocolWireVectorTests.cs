using System.Buffers.Binary;
using HomeLine.Protocol;
using Xunit;

namespace HomeLine.Protocol.Tests;

public class ProtocolWireVectorTests
{
    [Fact]
    public void V1MediaPacket_FixedByteVector_MatchesWireLayout()
    {
        // Fixed test vector: seq = 0x01020304 (16909060), 640-byte signed LE PCM16 ramp
        var pcm = new byte[640];
        pcm[0] = 0x34;
        pcm[1] = 0x12; // 0x1234
        pcm[638] = 0x80;
        pcm[639] = 0x7F; // 0x7F80

        Span<byte> buf = stackalloc byte[ProtocolConstants.V1PacketBytes];
        var written = MediaPacketCodec.EncodeV1Packet(0x01020304u, pcm, buf);

        Assert.Equal(644, written);
        Assert.Equal([0x01, 0x02, 0x03, 0x04], buf[..4].ToArray());
        Assert.Equal(0x34, buf[4]);
        Assert.Equal(0x12, buf[5]);
        Assert.Equal(0x80, buf[642]);
        Assert.Equal(0x7F, buf[643]);

        var parsed = MediaPacketCodec.ParsePacket(buf);
        Assert.Equal(IncomingMediaPacketKind.V1Media, parsed.Kind);
        Assert.Equal(0x01020304u, parsed.Sequence);
        Assert.Equal(ProtocolConstants.CodecPcm16Byte, parsed.CodecByte);
        Assert.Equal(4, parsed.PrimaryOffset);
        Assert.Equal(640, parsed.PrimaryLength);
        Assert.Equal(0, parsed.RedLength);
    }

    [Fact]
    public void V2MediaPacket_WithRedLite_FixedByteVector_MatchesAndroidAndMac()
    {
        // Exact wire format:
        // [0]=0x02, [1]=0x01 (OPUS), [2..5]=0x0000002A (seq=42), [6..7]=0x0004 (len=4),
        // [8..11]=DE AD BE EF, [12..13]=0x0003 (redLen=3), [14..16]=AA BB CC
        byte[] expectedWire =
        [
            0x02, 0x01,
            0x00, 0x00, 0x00, 0x2A,
            0x00, 0x04,
            0xDE, 0xAD, 0xBE, 0xEF,
            0x00, 0x03,
            0xAA, 0xBB, 0xCC
        ];

        var parsed = MediaPacketCodec.ParsePacket(expectedWire);
        Assert.Equal(IncomingMediaPacketKind.V2Media, parsed.Kind);
        Assert.Equal(42u, parsed.Sequence);
        Assert.Equal(ProtocolConstants.CodecOpusByte, parsed.CodecByte);
        Assert.Equal(new byte[] { 0xDE, 0xAD, 0xBE, 0xEF }, expectedWire.AsSpan(parsed.PrimaryOffset, parsed.PrimaryLength).ToArray());
        Assert.Equal(new byte[] { 0xAA, 0xBB, 0xCC }, expectedWire.AsSpan(parsed.RedOffset, parsed.RedLength).ToArray());

        var reEncoded = new byte[expectedWire.Length];
        var len = MediaPacketCodec.EncodeV2Packet(
            42u,
            ProtocolConstants.CodecOpusByte,
            new byte[] { 0xDE, 0xAD, 0xBE, 0xEF },
            new byte[] { 0xAA, 0xBB, 0xCC },
            reEncoded);

        Assert.Equal(expectedWire.Length, len);
        Assert.Equal(expectedWire, reEncoded);
    }

    [Fact]
    public void ReceiverReportPacket_FixedByteVector_Matches8Bytes()
    {
        // [0]=0x52 ('R'), [1]=0x0C (12% loss), [2..3]=0x0023 (35 ms jitter), [4..7]=0x00001001 (seq=4097)
        byte[] expectedRr = [0x52, 0x0C, 0x00, 0x23, 0x00, 0x00, 0x10, 0x01];

        var encoded = new byte[8];
        var n = MediaPacketCodec.EncodeReceiverReport(12, 35, 4097u, encoded);
        Assert.Equal(8, n);
        Assert.Equal(expectedRr, encoded);

        var parsed = MediaPacketCodec.ParsePacket(expectedRr);
        Assert.Equal(IncomingMediaPacketKind.ReceiverReport, parsed.Kind);
        Assert.Equal((byte)12, parsed.RrLossPercent);
        Assert.Equal((ushort)35, parsed.RrJitterMs);
        Assert.Equal(4097u, parsed.RrHighestSeq);
    }

    [Theory]
    [InlineData("""{"v":2,"t":"INVITE","uuid":"u1","name":"Phone","audioPort":50010,"callId":"c1","caps":{"codecs":["opus","pcm16"],"fec":true,"relay":true}}""")]
    [InlineData("""{"v":2,"t":"RINGING","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"WAITING","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"ACCEPT","callId":"c1","audioPort":50020,"caps":{"codecs":["opus","pcm16"],"fec":true,"relay":true}}""")]
    [InlineData("""{"v":2,"t":"REJECT","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"BUSY","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"END","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"HOLD","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"RESUME","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"REC","callId":"c1","on":true}""")]
    [InlineData("""{"v":2,"t":"ADD","callId":"c1","uuid":"u3","name":"Mac"}""")]
    [InlineData("""{"v":2,"t":"CONF","confId":"cfg1","members":[{"uuid":"u1","name":"Phone"},{"uuid":"u2","name":"Win"}]}""")]
    [InlineData("""{"v":2,"t":"LEAVE","callId":"c1"}""")]
    [InlineData("""{"v":2,"t":"PING","callId":"c1","ts":1760000000123}""")]
    [InlineData("""{"v":2,"t":"PONG","callId":"c1","ts":1760000000123}""")]
    [InlineData("""{"v":2,"t":"HELLO","uuid":"u1","name":"Phone","color":"#34C759"}""")]
    [InlineData("""{"v":2,"t":"PEERS","hop":1,"list":[{"uuid":"u1","name":"Phone","ips":["192.168.1.20"],"port":45455,"ts":1760000000000}]}""")]
    [InlineData("""{"v":2,"t":"WHOAMI"}""")]
    [InlineData("""{"v":2,"t":"IAM","uuid":"u1","name":"Phone","port":45455}""")]
    public void SignalingMessages_AllWireTypes_DecodeAndReEncode(string jsonLine)
    {
        var msg = SignalingCodec.DecodeMessageLine(jsonLine);
        Assert.NotNull(msg);
        var encoded = SignalingCodec.EncodeMessageJson(msg!);
        var roundTrip = SignalingCodec.DecodeMessageLine(encoded);
        Assert.Equal(msg, roundTrip);
    }

    [Fact]
    public void HeartbeatPacket_EncodeDecode_MatchesWireVector()
    {
        var hb = new HeartbeatPacket(2, "dev-123", "Living Room PC", 45455, 1760000000123L, -52, "#1C1C1E");
        var bytes = SignalingCodec.EncodeHeartbeatBytes(hb);
        var decoded = SignalingCodec.DecodeHeartbeatBytes(bytes);

        Assert.Equal(hb, decoded);
    }

    [Fact]
    public void PeerQrCodec_CrossPlatformUri_HandlesBothPlusAndPercent20()
    {
        var uri = PeerQrCodec.EncodeShareUri("uuid-1", "John's PC", "192.168.1.44", 45455);
        Assert.StartsWith("homeline://peer?", uri);
        Assert.DoesNotContain("+", uri); // Safe for macOS URLComponents

        var parsedWin = PeerQrCodec.ParsePayload(uri);
        Assert.NotNull(parsedWin);
        Assert.Equal("John's PC", parsedWin!.Name);
        Assert.Equal("192.168.1.44", parsedWin.Ip);

        // Also accept Android URLEncoder '+' style and legacy localcall:// scheme
        var androidUri = "localcall://peer?uuid=u9&name=Alice+Phone&ip=192.168.1.55&port=45455";
        var parsedAndroid = PeerQrCodec.ParsePayload(androidUri);
        Assert.NotNull(parsedAndroid);
        Assert.Equal("Alice Phone", parsedAndroid!.Name);
        Assert.Equal((ushort)45455, parsedAndroid.Port);
    }
}
