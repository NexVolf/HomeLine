namespace HomeLine.App.Audio;

/// <summary>
/// Wait-free single-producer / single-consumer (SPSC) ring buffer for 16-bit PCM samples.
/// Performs zero heap allocations in Read/Write hot paths.
/// </summary>
public sealed class LockFreePcmRingBuffer
{
    private readonly short[] _buffer;
    private readonly int _capacityMask;
    private int _writeIndex;
    private int _readIndex;

    public LockFreePcmRingBuffer(int powerOfTwoCapacity = 16_384)
    {
        if (powerOfTwoCapacity <= 0 || (powerOfTwoCapacity & (powerOfTwoCapacity - 1)) != 0)
        {
            throw new ArgumentException("Capacity must be a power of two.", nameof(powerOfTwoCapacity));
        }

        _buffer = new short[powerOfTwoCapacity];
        _capacityMask = powerOfTwoCapacity - 1;
    }

    public int Capacity => _buffer.Length - 1;

    public int BufferedSamples
    {
        get
        {
            var w = Volatile.Read(ref _writeIndex);
            var r = Volatile.Read(ref _readIndex);
            return (w - r) & _capacityMask;
        }
    }

    public void Clear()
    {
        Volatile.Write(ref _writeIndex, 0);
        Volatile.Write(ref _readIndex, 0);
    }

    public int Write(ReadOnlySpan<short> samples)
    {
        var w = Volatile.Read(ref _writeIndex);
        var r = Volatile.Read(ref _readIndex);
        var available = _buffer.Length - 1 - ((w - r) & _capacityMask);
        var count = Math.Min(samples.Length, available);

        for (var i = 0; i < count; i++)
        {
            _buffer[(w + i) & _capacityMask] = samples[i];
        }

        Volatile.Write(ref _writeIndex, (w + count) & _capacityMask);
        return count;
    }

    public int Read(Span<short> destination)
    {
        var w = Volatile.Read(ref _writeIndex);
        var r = Volatile.Read(ref _readIndex);
        var available = (w - r) & _capacityMask;
        var count = Math.Min(destination.Length, available);

        for (var i = 0; i < count; i++)
        {
            destination[i] = _buffer[(r + i) & _capacityMask];
        }

        Volatile.Write(ref _readIndex, (r + count) & _capacityMask);
        return count;
    }
}
