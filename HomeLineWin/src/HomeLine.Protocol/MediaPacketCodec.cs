using System.Buffers.Binary;

namespace HomeLine.Protocol;

public enum IncomingMediaPacketKind
{
    Invalid,
    ReceiverReport,
    V1Media,
    V2Media
}

public readonly record struct ParsedMediaPacket(
    IncomingMediaPacketKind Kind,
    uint Sequence,
    byte CodecByte,
    int PrimaryOffset,
    int PrimaryLength,
    int RedOffset,
    int RedLength,
    byte RrLossPercent,
    ushort RrJitterMs,
    uint RrHighestSeq);

public static class MediaPacketCodec
{
    public static int EncodeV1Packet(uint seq, ReadOnlySpan<byte> pcm16Le640, Span<byte> destination)
    {
        if (pcm16Le640.Length < ProtocolConstants.BaseFrameBytes ||
            destination.Length < ProtocolConstants.V1PacketBytes)
        {
            return 0;
        }

        BinaryPrimitives.WriteUInt32BigEndian(destination[..4], seq);
        pcm16Le640[..ProtocolConstants.BaseFrameBytes].CopyTo(destination[4..]);
        return ProtocolConstants.V1PacketBytes;
    }

    public static int EncodeV2Packet(
        uint seq,
        byte codecByte,
        ReadOnlySpan<byte> primaryPayload,
        ReadOnlySpan<byte> redPreviousPayload,
        Span<byte> destination)
    {
        if (primaryPayload.IsEmpty || primaryPayload.Length > ushort.MaxValue)
        {
            return 0;
        }

        var baseLen = ProtocolConstants.V2HeaderBytes + primaryPayload.Length;
        if (destination.Length < baseLen)
        {
            return 0;
        }

        destination[0] = ProtocolConstants.V2VersionByte;
        destination[1] = codecByte;
        BinaryPrimitives.WriteUInt32BigEndian(destination.Slice(2, 4), seq);
        BinaryPrimitives.WriteUInt16BigEndian(destination.Slice(6, 2), (ushort)primaryPayload.Length);
        primaryPayload.CopyTo(destination[ProtocolConstants.V2HeaderBytes..]);

        var totalLen = baseLen;
        if (!redPreviousPayload.IsEmpty &&
            redPreviousPayload.Length <= ushort.MaxValue &&
            totalLen + 2 + redPreviousPayload.Length <= ProtocolConstants.MaxRedLitePacketBytes &&
            destination.Length >= totalLen + 2 + redPreviousPayload.Length)
        {
            BinaryPrimitives.WriteUInt16BigEndian(destination.Slice(totalLen, 2), (ushort)redPreviousPayload.Length);
            redPreviousPayload.CopyTo(destination[(totalLen + 2)..]);
            totalLen += 2 + redPreviousPayload.Length;
        }

        return totalLen;
    }

    public static int EncodeReceiverReport(
        byte lossPercent,
        ushort jitterMs,
        uint highestSeqReceived,
        Span<byte> destination)
    {
        if (destination.Length < ProtocolConstants.RrPacketBytes)
        {
            return 0;
        }

        destination[0] = ProtocolConstants.RrPacketByte;
        destination[1] = Math.Clamp(lossPercent, (byte)0, (byte)100);
        BinaryPrimitives.WriteUInt16BigEndian(destination.Slice(2, 2), jitterMs);
        BinaryPrimitives.WriteUInt32BigEndian(destination.Slice(4, 4), highestSeqReceived);
        return ProtocolConstants.RrPacketBytes;
    }

    public static ParsedMediaPacket ParsePacket(ReadOnlySpan<byte> data)
    {
        if (data.Length == ProtocolConstants.RrPacketBytes && data[0] == ProtocolConstants.RrPacketByte)
        {
            var loss = Math.Min(data[1], (byte)100);
            var jitter = BinaryPrimitives.ReadUInt16BigEndian(data.Slice(2, 2));
            var highestSeq = BinaryPrimitives.ReadUInt32BigEndian(data.Slice(4, 4));
            return new ParsedMediaPacket(
                IncomingMediaPacketKind.ReceiverReport,
                0,
                0,
                0,
                0,
                0,
                0,
                loss,
                jitter,
                highestSeq);
        }

        if (data.Length >= ProtocolConstants.V2HeaderBytes && data[0] == ProtocolConstants.V2VersionByte)
        {
            var codec = data[1];
            if (codec != ProtocolConstants.CodecPcm16Byte && codec != ProtocolConstants.CodecOpusByte)
            {
                return default;
            }

            var seq = BinaryPrimitives.ReadUInt32BigEndian(data.Slice(2, 4));
            int primaryLen = BinaryPrimitives.ReadUInt16BigEndian(data.Slice(6, 2));
            if (primaryLen <= 0 || ProtocolConstants.V2HeaderBytes + primaryLen > data.Length)
            {
                return default;
            }

            var redOffset = 0;
            var redLength = 0;
            var redStart = ProtocolConstants.V2HeaderBytes + primaryLen;
            if (redStart + 2 <= data.Length)
            {
                int candidateRedLen = BinaryPrimitives.ReadUInt16BigEndian(data.Slice(redStart, 2));
                if (candidateRedLen > 0 && redStart + 2 + candidateRedLen <= data.Length)
                {
                    redOffset = redStart + 2;
                    redLength = candidateRedLen;
                }
            }

            return new ParsedMediaPacket(
                IncomingMediaPacketKind.V2Media,
                seq,
                codec,
                ProtocolConstants.V2HeaderBytes,
                primaryLen,
                redOffset,
                redLength,
                0,
                0,
                0);
        }

        if (data.Length == ProtocolConstants.V1PacketBytes)
        {
            var seq = BinaryPrimitives.ReadUInt32BigEndian(data[..4]);
            return new ParsedMediaPacket(
                IncomingMediaPacketKind.V1Media,
                seq,
                ProtocolConstants.CodecPcm16Byte,
                ProtocolConstants.V1HeaderBytes,
                ProtocolConstants.BaseFrameBytes,
                0,
                0,
                0,
                0,
                0);
        }

        return default;
    }
}
