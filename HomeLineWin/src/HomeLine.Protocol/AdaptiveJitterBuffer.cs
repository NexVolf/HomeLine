using System.Buffers.Binary;

namespace HomeLine.Protocol;

public readonly record struct AudioQualitySnapshot(
    CallQuality Quality,
    float PacketLossPercent,
    float JitterMs,
    uint HighestSeqReceived,
    int TargetDepthMs)
{
    public static AudioQualitySnapshot Default { get; } = new(CallQuality.Good, 0f, 0f, 0u, 60);
}

public enum PoppedFrameKind
{
    Empty,
    Payload,
    FecPeek,
    PlcNeeded
}

public readonly record struct PoppedFrame(
    PoppedFrameKind Kind,
    uint Sequence,
    byte CodecByte,
    int Length,
    int DurationMs,
    bool IsRedRecovered,
    uint HighestSeqReceived);

/// <summary>
/// Fixed-allocation adaptive jitter buffer (60-200 ms) holding encoded Opus or PCM16 payloads.
/// Supports v1 644 B PCM16, v2 PCM16/Opus with RED-lite (seq - 1), Opus In-Band FEC lookahead (seq + 1),
/// RFC 3550 jitter estimation, 60-200 ms depth adaptation, and sequence-epoch reset recovery.
/// </summary>
public sealed class AdaptiveJitterBuffer
{
    private const int SlotCount = 64;
    private const int SlotMask = SlotCount - 1;
    private const int MinTargetDepthMs = 60;
    private const int MaxTargetDepthMs = 200;
    private const int MaxBufferHoldMs = 360;

    private readonly Lock _sync = new();
    private readonly byte[][] _slots = new byte[SlotCount][];
    private readonly int[] _slotLengths = new int[SlotCount];
    private readonly long[] _slotSeq = new long[SlotCount];
    private readonly bool[] _slotValid = new bool[SlotCount];
    private readonly byte[] _slotCodec = new byte[SlotCount];
    private readonly bool[] _slotIsRed = new bool[SlotCount];
    private readonly int[] _slotDurationMs = new int[SlotCount];

    private uint _nextPlaySeq;
    private uint _highestSeq;
    private bool _hasReceivedAny;
    private bool _primed;

    private int _targetDepthMs = MinTargetDepthMs;
    private int _stableReportsInRow;
    private int _lastFrameDurationMs = ProtocolConstants.BaseFrameMs;

    private long _lastArrivalMs = -1;
    private float _smoothedJitterMs;
    private float _lastLossPercent;
    private int _windowReceived;
    private int _windowLost;
    private int _lateDropCount;
    private int _backwardEpochStreak;
    private long _lastEpochCandidateSeq = -1;

    public AdaptiveJitterBuffer()
    {
        for (var i = 0; i < SlotCount; i++)
        {
            _slots[i] = new byte[ProtocolConstants.MaxFrameBytes];
            _slotSeq[i] = -1;
            _slotDurationMs[i] = ProtocolConstants.BaseFrameMs;
        }
    }

    public void Reset()
    {
        lock (_sync)
        {
            for (var i = 0; i < SlotCount; i++)
            {
                _slotValid[i] = false;
                _slotSeq[i] = -1;
                _slotLengths[i] = 0;
                _slotIsRed[i] = false;
                _slotDurationMs[i] = ProtocolConstants.BaseFrameMs;
            }

            _nextPlaySeq = 0;
            _highestSeq = 0;
            _hasReceivedAny = false;
            _primed = false;
            _targetDepthMs = MinTargetDepthMs;
            _stableReportsInRow = 0;
            _lastFrameDurationMs = ProtocolConstants.BaseFrameMs;
            _lastArrivalMs = -1;
            _smoothedJitterMs = 0f;
            _lastLossPercent = 0f;
            _windowReceived = 0;
            _windowLost = 0;
            _lateDropCount = 0;
            _backwardEpochStreak = 0;
            _lastEpochCandidateSeq = -1;
        }
    }

    public void PushPacket(ReadOnlySpan<byte> packet, long arrivalMs)
    {
        var parsed = MediaPacketCodec.ParsePacket(packet);
        if (parsed.Kind == IncomingMediaPacketKind.V2Media)
        {
            var primary = packet.Slice(parsed.PrimaryOffset, parsed.PrimaryLength);
            var red = parsed.RedLength > 0
                ? packet.Slice(parsed.RedOffset, parsed.RedLength)
                : ReadOnlySpan<byte>.Empty;

            PushDecodedPayloads(parsed.Sequence, parsed.CodecByte, primary, red, arrivalMs);
        }
        else if (parsed.Kind == IncomingMediaPacketKind.V1Media)
        {
            var primary = packet.Slice(parsed.PrimaryOffset, parsed.PrimaryLength);
            PushDecodedPayloads(parsed.Sequence, ProtocolConstants.CodecPcm16Byte, primary, ReadOnlySpan<byte>.Empty, arrivalMs);
        }
    }

    private void PushDecodedPayloads(
        uint seq,
        byte codec,
        ReadOnlySpan<byte> primaryPayload,
        ReadOnlySpan<byte> redPayload,
        long arrivalMs)
    {
        if (primaryPayload.IsEmpty || primaryPayload.Length > ProtocolConstants.MaxFrameBytes)
        {
            return;
        }

        lock (_sync)
        {
            InsertLocked(seq, codec, primaryPayload, isRedRecovery: false, arrivalMs);

            if (!redPayload.IsEmpty && redPayload.Length <= ProtocolConstants.MaxFrameBytes && seq > 0)
            {
                var redSeq = unchecked(seq - 1);
                var redIdx = (int)(redSeq & SlotMask);
                if (!_slotValid[redIdx] || _slotSeq[redIdx] != redSeq)
                {
                    if (SeqDiff(redSeq, _nextPlaySeq) >= 0)
                    {
                        InsertLocked(redSeq, codec, redPayload, isRedRecovery: true, arrivalMs);
                    }
                }
            }
        }
    }

    private void InsertLocked(uint seq, byte codec, ReadOnlySpan<byte> payload, bool isRedRecovery, long arrivalMs)
    {
        var durationMs = InferDurationMs(codec, payload.Length, _lastFrameDurationMs);

        if (!_hasReceivedAny)
        {
            _hasReceivedAny = true;
            _nextPlaySeq = seq;
            _highestSeq = seq;
        }
        else
        {
            var behindGap = SeqDiff(seq, _nextPlaySeq);
            if (behindGap < 0)
            {
                // Tolerate peer conference promotion epoch reset (e.g. Android sendSeq reset to 0)
                if (behindGap < -50)
                {
                    if (_lastEpochCandidateSeq >= 0 && SeqDiff(seq, (uint)_lastEpochCandidateSeq) is >= 1 and <= 4)
                    {
                        _backwardEpochStreak++;
                    }
                    else
                    {
                        _backwardEpochStreak = 1;
                    }
                    _lastEpochCandidateSeq = seq;

                    if (_backwardEpochStreak >= 3)
                    {
                        ResetForEpochLocked(seq);
                    }
                    else
                    {
                        _lateDropCount++;
                        return;
                    }
                }
                else
                {
                    _lateDropCount++;
                    return;
                }
            }
            else
            {
                _backwardEpochStreak = 0;
                _lastEpochCandidateSeq = -1;
            }
        }

        if (!isRedRecovery)
        {
            if (_lastArrivalMs >= 0)
            {
                var delta = arrivalMs - _lastArrivalMs;
                var transitDelta = MathF.Abs(delta - _lastFrameDurationMs);
                _smoothedJitterMs += (transitDelta - _smoothedJitterMs) / 16f;
            }

            _lastArrivalMs = arrivalMs;
            _lastFrameDurationMs = durationMs;

            if (SeqDiff(seq, _highestSeq) > 0)
            {
                _highestSeq = seq;
            }

            UpdateTargetDepthLocked();
        }

        var idx = (int)(seq & SlotMask);
        if (_slotValid[idx] && _slotSeq[idx] == seq)
        {
            return;
        }

        payload.CopyTo(_slots[idx]);
        _slotLengths[idx] = payload.Length;
        _slotSeq[idx] = seq;
        _slotValid[idx] = true;
        _slotCodec[idx] = codec;
        _slotIsRed[idx] = isRedRecovery;
        _slotDurationMs[idx] = durationMs;
        if (!isRedRecovery)
        {
            _windowReceived++;
        }

        TrimOverrunLocked();
    }

    private void ResetForEpochLocked(uint newSeq)
    {
        for (var i = 0; i < SlotCount; i++)
        {
            _slotValid[i] = false;
            _slotSeq[i] = -1;
            _slotLengths[i] = 0;
        }

        _nextPlaySeq = newSeq;
        _highestSeq = newSeq;
        _primed = false;
        _backwardEpochStreak = 0;
        _lastEpochCandidateSeq = -1;
    }

    public PoppedFrame PopFrame(Span<byte> outPayload)
    {
        lock (_sync)
        {
            if (!_hasReceivedAny)
            {
                return new PoppedFrame(PoppedFrameKind.Empty, 0, ProtocolConstants.CodecOpusByte, 0, _lastFrameDurationMs, false, 0);
            }

            if (!_primed)
            {
                var bufferedMs = BufferedDurationMsLocked();
                if (bufferedMs < _targetDepthMs)
                {
                    return new PoppedFrame(PoppedFrameKind.Empty, 0, ProtocolConstants.CodecOpusByte, 0, _lastFrameDurationMs, false, _highestSeq);
                }
                _primed = true;
            }

            if (SeqDiff(_nextPlaySeq, _highestSeq) > 0)
            {
                _primed = false;
                return new PoppedFrame(PoppedFrameKind.Empty, 0, ProtocolConstants.CodecOpusByte, 0, _lastFrameDurationMs, false, _highestSeq);
            }

            var seq = _nextPlaySeq;
            var idx = (int)(seq & SlotMask);
            if (_slotValid[idx] && _slotSeq[idx] == seq)
            {
                var len = _slotLengths[idx];
                var codec = _slotCodec[idx];
                var durationMs = _slotDurationMs[idx];
                var isRed = _slotIsRed[idx];
                if (len <= outPayload.Length)
                {
                    _slots[idx].AsSpan(0, len).CopyTo(outPayload);
                }

                _slotValid[idx] = false;
                _slotSeq[idx] = -1;
                _nextPlaySeq = unchecked(_nextPlaySeq + 1);

                return new PoppedFrame(
                    PoppedFrameKind.Payload,
                    seq,
                    codec,
                    len,
                    durationMs,
                    isRed,
                    _highestSeq);
            }

            // Missing slot: advance past lost sequence
            _windowLost++;
            RecomputeLossLocked();
            _nextPlaySeq = unchecked(_nextPlaySeq + 1);

            // Peek next slot (seq + 1) for Opus In-Band FEC without consuming it
            var nextSeq = unchecked(seq + 1);
            var nextIdx = (int)(nextSeq & SlotMask);
            if (_slotValid[nextIdx] &&
                _slotSeq[nextIdx] == nextSeq &&
                _slotCodec[nextIdx] == ProtocolConstants.CodecOpusByte)
            {
                var nextLen = _slotLengths[nextIdx];
                if (nextLen <= outPayload.Length)
                {
                    _slots[nextIdx].AsSpan(0, nextLen).CopyTo(outPayload);
                }

                return new PoppedFrame(
                    PoppedFrameKind.FecPeek,
                    seq,
                    ProtocolConstants.CodecOpusByte,
                    nextLen,
                    _lastFrameDurationMs,
                    false,
                    _highestSeq);
            }

            return new PoppedFrame(
                PoppedFrameKind.PlcNeeded,
                seq,
                ProtocolConstants.CodecOpusByte,
                0,
                _lastFrameDurationMs,
                false,
                _highestSeq);
        }
    }

    public int BuildReceiverReport(Span<byte> destination)
    {
        var snap = SnapshotStats();
        var lossByte = (byte)Math.Clamp((int)MathF.Round(snap.PacketLossPercent), 0, 100);
        var jitterU16 = (ushort)Math.Clamp((int)MathF.Round(snap.JitterMs), 0, ushort.MaxValue);
        return MediaPacketCodec.EncodeReceiverReport(lossByte, jitterU16, snap.HighestSeqReceived, destination);
    }

    public AudioQualitySnapshot SnapshotStats()
    {
        lock (_sync)
        {
            RecomputeLossLocked();
            var quality = _lastLossPercent > 10f || _smoothedJitterMs > 90f
                ? CallQuality.Poor
                : (_lastLossPercent >= 3f || _smoothedJitterMs > 45f ? CallQuality.Fair : CallQuality.Good);

            return new AudioQualitySnapshot(
                quality,
                _lastLossPercent,
                _smoothedJitterMs,
                _highestSeq,
                _targetDepthMs);
        }
    }

    public int LateDropCount
    {
        get { lock (_sync) return _lateDropCount; }
    }

    private void RecomputeLossLocked()
    {
        var total = _windowReceived + _windowLost;
        if (total >= 25)
        {
            _lastLossPercent = _windowLost * 100f / total;
            if (total >= 100)
            {
                _windowReceived /= 2;
                _windowLost /= 2;
            }
        }
    }

    private void TrimOverrunLocked()
    {
        var maxAllowedSpan = Math.Clamp(_targetDepthMs + 200, 300, MaxBufferHoldMs);
        while (BufferedSpanMsLocked() > maxAllowedSpan && SeqDiff(_highestSeq, _nextPlaySeq) > 2)
        {
            var idx = (int)(_nextPlaySeq & SlotMask);
            _slotValid[idx] = false;
            _slotSeq[idx] = -1;
            _nextPlaySeq = unchecked(_nextPlaySeq + 1);
        }
    }

    private void UpdateTargetDepthLocked()
    {
        int desired;
        if (_smoothedJitterMs >= 90f || _lastLossPercent >= 20f)
        {
            desired = 200;
        }
        else if (_smoothedJitterMs >= 55f || _lastLossPercent >= 12f)
        {
            desired = 160;
        }
        else if (_smoothedJitterMs >= 32f || _lastLossPercent >= 6f)
        {
            desired = 120;
        }
        else if (_smoothedJitterMs >= 16f || _lastLossPercent >= 3f)
        {
            desired = 80;
        }
        else
        {
            desired = MinTargetDepthMs;
        }

        if (desired > _targetDepthMs)
        {
            _targetDepthMs = Math.Min(desired, MaxTargetDepthMs);
            _stableReportsInRow = 0;
        }
        else if (desired < _targetDepthMs)
        {
            _stableReportsInRow++;
            if (_stableReportsInRow >= 40)
            {
                _stableReportsInRow = 0;
                _targetDepthMs = Math.Max(_targetDepthMs - 20, MinTargetDepthMs);
            }
        }
        else
        {
            _stableReportsInRow = 0;
        }
    }

    private int BufferedDurationMsLocked()
    {
        var totalMs = 0;
        var seq = _nextPlaySeq;
        var guard = 0;
        while (SeqDiff(seq, _highestSeq) <= 0 && guard++ < SlotCount)
        {
            var idx = (int)(seq & SlotMask);
            if (_slotValid[idx] && _slotSeq[idx] == seq)
            {
                totalMs += _slotDurationMs[idx];
            }
            seq = unchecked(seq + 1);
        }
        return totalMs;
    }

    private int BufferedSpanMsLocked()
    {
        var diff = SeqDiff(_highestSeq, _nextPlaySeq);
        if (diff < 0)
        {
            return 0;
        }

        var spanCount = Math.Min(SlotCount, diff + 1);
        return spanCount * Math.Max(_lastFrameDurationMs, ProtocolConstants.BaseFrameMs);
    }

    private static int InferDurationMs(byte codec, int payloadLength, int fallbackMs)
    {
        if (codec == ProtocolConstants.CodecPcm16Byte)
        {
            return payloadLength switch
            {
                640 => 20,
                1280 => 40,
                1920 => 60,
                _ => Math.Clamp(payloadLength / 32, 10, 60)
            };
        }

        return fallbackMs is 20 or 40 or 60 ? fallbackMs : 20;
    }

    private static int SeqDiff(uint a, uint b) => unchecked((int)(a - b));
}
