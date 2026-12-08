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
        OpusCodecFactory.AttemptToUseNativeLibrary = false;
        var dec = OpusCodecFactory.CreateDecoder(ProtocolConstants.SampleRate, ProtocolConstants.Channels);
        try
        {
            return dec.GetVersionString() ?? "Concentus 2.2.3";
        }
        finally
        {
            (dec as IDisposable)?.Dispose();
        }
    }
}

public sealed class OpusEncoderWrapper : IDisposable
{
    private readonly object _sync = new();
    private readonly IOpusEncoder _encoder;
    private int _currentBitrateBps;
    private int _currentExpectedLossPercent;
    private bool _disposed;

    public OpusEncoderWrapper(
        int sampleRate = ProtocolConstants.SampleRate,
        int channels = ProtocolConstants.Channels,
        int initialBitrateBps = 24_000)
    {
        OpusCodecFactory.AttemptToUseNativeLibrary = false;
        var clamped = Math.Clamp(initialBitrateBps, 6_000, 64_000);
        _encoder = OpusCodecFactory.CreateEncoder(sampleRate, channels, OpusApplication.OPUS_APPLICATION_VOIP);
        _encoder.Bitrate = clamped;
        _encoder.UseVBR = true;
        _encoder.UseInbandFEC = true;
        _encoder.UseDTX = false;
        _encoder.Complexity = 5;
        _encoder.SignalType = OpusSignal.OPUS_SIGNAL_VOICE;
        _encoder.PacketLossPercent = 5;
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
            (_encoder as IDisposable)?.Dispose();
        }
    }
}

public sealed class OpusDecoderWrapper : IDisposable
{
    private readonly object _sync = new();
    private readonly IOpusDecoder _decoder;
    private readonly int _sampleRate;
    private bool _disposed;

    public OpusDecoderWrapper(
        int sampleRate = ProtocolConstants.SampleRate,
        int channels = ProtocolConstants.Channels)
    {
        OpusCodecFactory.AttemptToUseNativeLibrary = false;
        _sampleRate = sampleRate;
        _decoder = OpusCodecFactory.CreateDecoder(sampleRate, channels);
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
                var expectedSamples = OpusPacketInfo.GetNumSamples(opusPayload, _sampleRate);
                if (expectedSamples > 0 && expectedSamples <= pcmOut.Length)
                {
                    return _decoder.Decode(opusPayload, pcmOut, expectedSamples, decode_fec: false);
                }

                // Fallback stack buffer for packets larger than caller slice (up to 120 ms @ 16 kHz = 1920 samples)
                Span<short> scratch = stackalloc short[1920];
                var decoded = _decoder.Decode(opusPayload, scratch, scratch.Length, decode_fec: false);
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
                return _decoder.Decode(nextOpusPayload, pcmOut, target, decode_fec: true);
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
                return _decoder.Decode(ReadOnlySpan<byte>.Empty, pcmOut, target, decode_fec: false);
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
            (_decoder as IDisposable)?.Dispose();
        }
    }
}
