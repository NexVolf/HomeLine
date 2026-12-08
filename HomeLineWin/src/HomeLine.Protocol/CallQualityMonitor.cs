namespace HomeLine.Protocol;

public sealed record BitrateStep(int BitrateBps, int FrameMs);

/// <summary>
/// Smoothed quality indicator (5s EMA window, 3s hysteresis) identical to Android/macOS.
/// </summary>
public sealed class CallQualityMonitor
{
    private const float WindowSeconds = 5.0f;
    private const long HysteresisMs = 3_000L;

    private readonly Lock _sync = new();
    private readonly Func<long> _clockMs;

    private bool _hasSample;
    private long _lastUpdateMs;
    private float _emaLossPercent;
    private float _emaJitterMs;
    private CallQuality _displayedQuality = CallQuality.Good;
    private CallQuality? _pendingQuality;
    private long _pendingSinceMs;

    public CallQualityMonitor(Func<long>? clockMs = null)
    {
        _clockMs = clockMs ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    public void Reset()
    {
        lock (_sync)
        {
            _hasSample = false;
            _lastUpdateMs = 0;
            _emaLossPercent = 0f;
            _emaJitterMs = 0f;
            _displayedQuality = CallQuality.Good;
            _pendingQuality = null;
            _pendingSinceMs = 0;
        }
    }

    public CallQuality Update(float lossPercent, float jitterMs)
    {
        var now = _clockMs();
        lock (_sync)
        {
            if (!_hasSample)
            {
                _hasSample = true;
                _lastUpdateMs = now;
                _emaLossPercent = lossPercent;
                _emaJitterMs = jitterMs;
                _displayedQuality = Classify(lossPercent, jitterMs);
                _pendingQuality = null;
                return _displayedQuality;
            }

            var dtSec = Math.Clamp((now - _lastUpdateMs) / 1000f, 0.1f, WindowSeconds);
            _lastUpdateMs = now;
            var alpha = Math.Clamp(dtSec / WindowSeconds, 0.05f, 1.0f);

            _emaLossPercent += (lossPercent - _emaLossPercent) * alpha;
            _emaJitterMs += (jitterMs - _emaJitterMs) * alpha;

            var candidate = Classify(_emaLossPercent, _emaJitterMs);
            if (candidate == _displayedQuality)
            {
                _pendingQuality = null;
            }
            else if (_pendingQuality != candidate)
            {
                _pendingQuality = candidate;
                _pendingSinceMs = now;
            }
            else if (now - _pendingSinceMs >= HysteresisMs)
            {
                _displayedQuality = candidate;
                _pendingQuality = null;
            }

            return _displayedQuality;
        }
    }

    public CallQuality DisplayedQuality
    {
        get { lock (_sync) return _displayedQuality; }
    }

    public static CallQuality Classify(float lossPercent, float jitterMs)
    {
        if (lossPercent > 10.0f || jitterMs > 90.0f)
        {
            return CallQuality.Poor;
        }

        if (lossPercent >= 3.0f || jitterMs > 45.0f)
        {
            return CallQuality.Fair;
        }

        return CallQuality.Good;
    }
}

/// <summary>
/// 6-step Opus and 3-step PCM16 adaptive bitrate/packetization ladder driven by 1 Hz Receiver Reports.
/// Step down after 1 bad RR (loss >= 5% or jitter >= 45 ms);
/// Step up after 10 consecutive good RRs (loss &lt; 2% and jitter &lt; 25 ms);
/// Enables RED-lite trailing redundancy when reported loss &gt; 5%.
/// </summary>
public sealed class BitrateAdaptationLadder
{
    public static readonly IReadOnlyList<BitrateStep> OpusLadder =
    [
        new(24_000, 20),
        new(16_000, 20),
        new(12_000, 20),
        new(8_000, 20),
        new(8_000, 40),
        new(8_000, 60),
    ];

    public static readonly IReadOnlyList<BitrateStep> PcmLadder =
    [
        new(256_000, 20),
        new(256_000, 40),
        new(256_000, 60),
    ];

    private readonly Lock _sync = new();
    private readonly IReadOnlyList<BitrateStep> _steps;
    private int _stepIndex;
    private int _goodStreak;
    private float _lastLossPercent;

    public BitrateAdaptationLadder(bool isOpus = true)
    {
        _steps = isOpus ? OpusLadder : PcmLadder;
    }

    public BitrateStep CurrentStep
    {
        get { lock (_sync) return _steps[_stepIndex]; }
    }

    public int StepIndex
    {
        get { lock (_sync) return _stepIndex; }
    }

    public bool ShouldEnableRedLite
    {
        get { lock (_sync) return _lastLossPercent > 5.0f; }
    }

    public float LastLossPercent
    {
        get { lock (_sync) return _lastLossPercent; }
    }

    public BitrateStep OnReceiverReport(int lossPercent, int jitterMs)
    {
        lock (_sync)
        {
            _lastLossPercent = lossPercent;

            if (lossPercent >= 5 || jitterMs >= 45)
            {
                _goodStreak = 0;
                if (_stepIndex < _steps.Count - 1)
                {
                    _stepIndex++;
                }
            }
            else if (lossPercent < 2 && jitterMs < 25)
            {
                _goodStreak++;
                if (_goodStreak >= 10 && _stepIndex > 0)
                {
                    _stepIndex--;
                    _goodStreak = 0;
                }
            }
            else
            {
                _goodStreak = 0;
            }

            return _steps[_stepIndex];
        }
    }

    public void Reset()
    {
        lock (_sync)
        {
            _stepIndex = 0;
            _goodStreak = 0;
            _lastLossPercent = 0f;
        }
    }
}
