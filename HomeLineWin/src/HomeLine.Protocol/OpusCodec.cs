using Concentus;
using Concentus.Enums;
using Concentus.Structs;

namespace HomeLine.Protocol;

public static class OpusCapability
{
    public static bool IsSupported => true;

    public static IReadOnlyList<string> LocalSupportedCodecs { get; } = ["opus", "pcm16"];

    public static string GetVersionString()
    {
        using var dec = new OpusDecoder(ProtocolConstants.SampleRate, ProtocolConstants.Channels);
        return dec.GetVersionString() ?? "Concentus 2.2.3";
    }
}

public sealed class OpusEncoderWrapper : IDisposable
{
    private readonly object _sync = new();
    private readonly OpusEncoder _encoder;
    private int _currentBitrateBps;
    private int _currentExpectedLossPercent;
    private bool _disposed;

    public OpusEncoderWrapper(
        int sampleRate = ProtocolConstants.SampleRate,
        int channels = ProtocolConstants.Channels,
        int initialBitrateBps = 24_000)
    {
        var clamped = Math.Clamp(initialBitrateBps, 6_000, 64_000);
        _encoder = new OpusEncoder(sampleRate, channels, OpusApplication.OPUS_APPLICATION_VOIP)
        {
            Bitrate = clamped,
            UseVBR = true,
            UseInbandFEC = true,
            UseDTX = false,
            Complexity = 5,
            SignalType = OpusSignal.OPUS_SIGNAL_VOICE,
            PacketLossPercent = 5
        };
        _currentBitrateBps = clamped;
        _currentExpectedLossPercent = 5;
    }

    public int CurrentBitrateBps
    {
        get { lock (_sync) return _currentBitrateBps; }
    }

    public void SetBitrate(int bps)
    {
        lock (_sync)
        {
            if (_disposed) return;
            var clamped = Math.Clamp(bps, 6_000, 64_000);
            if (clamped == _currentBitrateBps) return;
            _currentBitrateBps = clamped;
            _encoder.Bitrate = clamped;
        }
    }

    public void SetExpectedPacketLoss(int lossPercent)
    {
        lock (_sync)
        {
            if (_disposed) return;
            var clamped = Math.Clamp(lossPercent, 0, 50);
            if (clamped == _currentExpectedLossPercent) return;
            _currentExpectedLossPercent = clamped;
            _encoder.PacketLossPercent = clamped;
        }
    }

    public int Encode(ReadOnlySpan<short> pcmSamples, int frameSamples, Span<byte> opusOutput)
    {
        lock (_sync)
        {
            if (_disposed || pcmSamples.Length < frameSamples || opusOutput.IsEmpty)
            {
                return 0;
            }

            return _encoder.Encode(pcmSamples[..frameSamples], frameSamples, opusOutput, opusOutput.Length);
        }
    }

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            _disposed = true;
            _encoder.ResetState();
        }
    }
}

public sealed class OpusDecoderWrapper : IDisposable
{
    private readonly object _sync = new();
    private readonly OpusDecoder _decoder;
    private bool _disposed;

    public OpusDecoderWrapper(
        int sampleRate = ProtocolConstants.SampleRate,
        int channels = ProtocolConstants.Channels)
    {
        _decoder = new OpusDecoder(sampleRate, channels);
    }

    public int DecodeFrame(ReadOnlySpan<byte> opusPayload, Span<short> pcmOut, int maxSamples = ProtocolConstants.MaxFrameSamples)
    {
        lock (_sync)
        {
            if (_disposed || opusPayload.IsEmpty || pcmOut.Length < maxSamples)
            {
                return 0;
            }

            try
            {
                var expectedSamples = OpusPacketInfo.GetNumSamples(_decoder, opusPayload);
                if (expectedSamples > 0 && expectedSamples <= pcmOut.Length)
                {
                    return _decoder.Decode(opusPayload, pcmOut, expectedSamples, decodeFec: false);
                }

                // Fallback stack buffer for packets larger than caller slice (up to 120 ms @ 16 kHz = 1920 samples)
                Span<short> scratch = stackalloc short[1920];
                var decoded = _decoder.Decode(opusPayload, scratch, scratch.Length, decodeFec: false);
                var copyCount = Math.Min(decoded, pcmOut.Length);
                scratch[..copyCount].CopyTo(pcmOut);
                return copyCount;
            }
            catch (OpusException)
            {
                return 0;
            }
        }
    }

    public int DecodeFec(ReadOnlySpan<byte> nextOpusPayload, Span<short> pcmOut, int targetFrameSamples)
    {
        lock (_sync)
        {
            if (_disposed || nextOpusPayload.IsEmpty)
            {
                return 0;
            }

            var target = Math.Clamp(targetFrameSamples, 160, ProtocolConstants.MaxFrameSamples);
            if (pcmOut.Length < target)
            {
                return 0;
            }

            try
            {
                return _decoder.Decode(nextOpusPayload, pcmOut, target, decodeFec: true);
            }
            catch (OpusException)
            {
                return 0;
            }
        }
    }

    public int ConcealLoss(Span<short> pcmOut, int targetFrameSamples)
    {
        lock (_sync)
        {
            if (_disposed)
            {
                return 0;
            }

            var target = Math.Clamp(targetFrameSamples, 160, ProtocolConstants.MaxFrameSamples);
            if (pcmOut.Length < target)
            {
                return 0;
            }

            try
            {
                return _decoder.Decode(ReadOnlySpan<byte>.Empty, pcmOut, target, decodeFec: false);
            }
            catch (OpusException)
            {
                pcmOut[..target].Clear();
                return target;
            }
        }
    }

    public void Dispose()
    {
        lock (_sync)
        {
            if (_disposed) return;
            _disposed = true;
            _decoder.Dispose();
        }
    }
}
