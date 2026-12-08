namespace HomeLine.Protocol;

/// <summary>
/// Tracks 0-4 signal strength bars per peer from 15s TCP PING/PONG RTT probes
/// and live in-call loss/jitter metrics using identical EMA (0.45) and 3s hysteresis rules.
/// </summary>
public sealed class LinkQualityTracker
{
    public const int ProbeIntervalMs = 15_000;
    public const int ProbeTimeoutMs = 2_000;

    private sealed class PeerState
    {
        public readonly List<bool> Outcomes = new(10);
        public int ConsecutiveMisses;
        public float EmaRawScore = 4.0f;
        public bool EmaInitialized;
        public int DisplayedBars = 4;
        public int? PendingBars;
        public long PendingSinceMs;
        public int? LastRttMs;
        public bool InCallOverride;
    }

    private readonly Lock _sync = new();
    private readonly Dictionary<string, PeerState> _states = new(StringComparer.Ordinal);
    private readonly float _emaAlpha;
    private readonly long _hysteresisMs;
    private readonly Func<long> _clockMs;

    public LinkQualityTracker(
        float emaAlpha = 0.45f,
        long hysteresisMs = 3_000L,
        Func<long>? clockMs = null)
    {
        _emaAlpha = emaAlpha;
        _hysteresisMs = hysteresisMs;
        _clockMs = clockMs ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    public int GetBars(string peerUuid)
    {
        lock (_sync)
        {
            return _states.TryGetValue(peerUuid, out var state) ? state.DisplayedBars : 4;
        }
    }

    public IReadOnlyDictionary<string, int> SnapshotAllBars()
    {
        lock (_sync)
        {
            var dict = new Dictionary<string, int>(_states.Count, StringComparer.Ordinal);
            foreach (var (uuid, st) in _states)
            {
                dict[uuid] = st.DisplayedBars;
            }
            return dict;
        }
    }

    public void PruneOfflinePeers(IReadOnlySet<string> activeUuids)
    {
        lock (_sync)
        {
            var toRemove = _states.Keys.Where(u => !activeUuids.Contains(u)).ToList();
            foreach (var u in toRemove)
            {
                _states.Remove(u);
            }
        }
    }

    public int RecordProbeSample(string peerUuid, int? rttMs)
    {
        var now = _clockMs();
        lock (_sync)
        {
            if (!_states.TryGetValue(peerUuid, out var st))
            {
                st = new PeerState();
                _states[peerUuid] = st;
            }

            if (st.InCallOverride)
            {
                return st.DisplayedBars;
            }

            st.Outcomes.Add(rttMs.HasValue);
            if (st.Outcomes.Count > 10)
            {
                st.Outcomes.RemoveAt(0);
            }

            if (rttMs.HasValue)
            {
                st.ConsecutiveMisses = 0;
                st.LastRttMs = rttMs;
            }
            else
            {
                st.ConsecutiveMisses++;
            }

            if (st.ConsecutiveMisses >= 2)
            {
                st.EmaRawScore = 0f;
                st.EmaInitialized = true;
                st.DisplayedBars = 0;
                st.PendingBars = null;
                return 0;
            }

            var misses = st.Outcomes.Count(static ok => !ok);
            var lossPercent = st.Outcomes.Count == 0 ? 0f : misses * 100f / st.Outcomes.Count;
            var raw = ScoreProbeSample(rttMs, lossPercent, st.ConsecutiveMisses);
            return ApplyEmaAndHysteresisLocked(st, raw, now);
        }
    }

    public int UpdateFromActiveCall(string peerUuid, float lossPercent, float jitterMs)
    {
        var now = _clockMs();
        lock (_sync)
        {
            if (!_states.TryGetValue(peerUuid, out var st))
            {
                st = new PeerState();
                _states[peerUuid] = st;
            }

            st.InCallOverride = true;
            var raw = ScoreCallMetrics(lossPercent, jitterMs);
            return ApplyEmaAndHysteresisLocked(st, raw, now);
        }
    }

    public void ClearInCallOverride(string peerUuid)
    {
        lock (_sync)
        {
            if (_states.TryGetValue(peerUuid, out var st))
            {
                st.InCallOverride = false;
            }
        }
    }

    private int ApplyEmaAndHysteresisLocked(PeerState st, int rawScore, long now)
    {
        if (!st.EmaInitialized)
        {
            st.EmaRawScore = rawScore;
            st.EmaInitialized = true;
            st.DisplayedBars = Math.Clamp(rawScore, 0, 4);
            st.PendingBars = null;
            return st.DisplayedBars;
        }

        st.EmaRawScore += (rawScore - st.EmaRawScore) * _emaAlpha;
        var candidate = Math.Clamp((int)MathF.Round(st.EmaRawScore), 0, 4);

        if (candidate == st.DisplayedBars)
        {
            st.PendingBars = null;
        }
        else if (st.PendingBars != candidate)
        {
            st.PendingBars = candidate;
            st.PendingSinceMs = now;
        }
        else if (now - st.PendingSinceMs >= _hysteresisMs)
        {
            st.DisplayedBars = candidate;
            st.PendingBars = null;
        }

        return st.DisplayedBars;
    }

    public static int ScoreProbeSample(int? rttMs, float lossPercent, int consecutiveMisses)
    {
        if (consecutiveMisses >= 2)
        {
            return 0;
        }

        var score = 4;
        if (rttMs.HasValue)
        {
            var rtt = rttMs.Value;
            if (rtt < 40)
            {
                score -= 0;
            }
            else if (rtt <= 100)
            {
                score -= 1;
            }
            else if (rtt <= 250)
            {
                score -= 2;
            }
            else
            {
                score -= 3;
            }
        }
        else
        {
            score -= 1;
        }

        if (lossPercent > 30f)
        {
            score -= 2;
        }
        else if (lossPercent > 10f)
        {
            score -= 1;
        }

        return Math.Clamp(score, 0, 4);
    }

    public static int ScoreCallMetrics(float lossPercent, float jitterMs)
    {
        if (lossPercent > 15f || jitterMs > 120f)
        {
            return 1;
        }

        if (lossPercent > 10f || jitterMs > 90f)
        {
            return 2;
        }

        if (lossPercent >= 3f || jitterMs > 45f)
        {
            return 3;
        }

        return 4;
    }
}
