using System.IO;
using System.Windows;
using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace HomeLine.App.Audio;

public sealed class RingtoneAndTonePlayer : IDisposable
{
    private readonly ILogger? _logger;
    private readonly object _sync = new();
    private readonly List<IWavePlayer> _activePlayers = [];
    private readonly List<IDisposable> _activeStreams = [];
    private CancellationTokenSource? _loopCts;

    public RingtoneAndTonePlayer(ILogger? logger = null)
    {
        _logger = logger;
    }

    public void StartIncomingRingtone(
        string? customFilePath,
        float volume,
        string? selectedOutputDeviceId,
        bool playOnBothDefaultAndSelected)
    {
        StopAll();

        var cts = new CancellationTokenSource();
        lock (_sync)
        {
            _loopCts = cts;
        }

        _ = Task.Run(() => RunRingtoneLoopAsync(
            customFilePath,
            Math.Clamp(volume, 0f, 1f),
            selectedOutputDeviceId,
            playOnBothDefaultAndSelected,
            cts.Token));
    }

    public void StartOutgoingRingback(string? selectedOutputDeviceId)
    {
        StopAll();

        var cts = new CancellationTokenSource();
        lock (_sync)
        {
            _loopCts = cts;
        }

        _ = Task.Run(() => RunRingbackLoopAsync(selectedOutputDeviceId, cts.Token));
    }

    public void PlaySpeakerTestBeep(string? selectedOutputDeviceId)
    {
        StopAll();

        var cts = new CancellationTokenSource();
        lock (_sync)
        {
            _loopCts = cts;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                var wavBytes = GenerateToneWavBytes(frequencyA: 523.25, frequencyB: 659.25, durationMs: 420, amplitude: 0.25);
                PlayOnceOnDevices(wavBytes, 0.85f, selectedOutputDeviceId, alsoDefault: false, cts.Token);
                await Task.Delay(500, cts.Token).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                // Stopped early
            }
            finally
            {
                StopAll();
            }
        });
    }

    public void StopAll()
    {
        CancellationTokenSource? cts;
        List<IWavePlayer> players;
        List<IDisposable> streams;

        lock (_sync)
        {
            cts = _loopCts;
            _loopCts = null;
            players = [.. _activePlayers];
            streams = [.. _activeStreams];
            _activePlayers.Clear();
            _activeStreams.Clear();
        }

        try { cts?.Cancel(); } catch { }
        cts?.Dispose();

        foreach (var p in players)
        {
            try { p.Stop(); } catch { }
            try { p.Dispose(); } catch { }
        }
        foreach (var s in streams)
        {
            try { s.Dispose(); } catch { }
        }
    }

    private async Task RunRingtoneLoopAsync(
        string? customFilePath,
        float volume,
        string? selectedOutputDeviceId,
        bool playOnBoth,
        CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                byte[]? bundledWav = null;
                var useCustomFile = !string.IsNullOrWhiteSpace(customFilePath) && File.Exists(customFilePath);
                if (!useCustomFile)
                {
                    bundledWav = ReadBundledRingtoneBytes() ?? GenerateToneWavBytes(440.0, 480.0, 1400, 0.30);
                }

                var durationMs = PlaySourceOnce(useCustomFile ? customFilePath : null, bundledWav, volume, selectedOutputDeviceId, playOnBoth);
                await Task.Delay(Math.Max(durationMs + 700, 1200), ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch (Exception ex)
            {
                _logger?.LogDebug(ex, "Ringtone playback iteration warning");
                try { await Task.Delay(1200, ct).ConfigureAwait(false); } catch { break; }
            }
        }
    }

    private async Task RunRingbackLoopAsync(string? selectedOutputDeviceId, CancellationToken ct)
    {
        var wav = GenerateToneWavBytes(440.0, 480.0, 1000, 0.16);
        while (!ct.IsCancellationRequested)
        {
            try
            {
                PlayOnceOnDevices(wav, 0.7f, selectedOutputDeviceId, alsoDefault: false, ct);
                await Task.Delay(3_000, ct).ConfigureAwait(false);
            }
            catch (OperationCanceledException)
            {
                break;
            }
            catch
            {
                try { await Task.Delay(1_500, ct).ConfigureAwait(false); } catch { break; }
            }
        }
    }

    private int PlaySourceOnce(
        string? filePath,
        byte[]? wavBytes,
        float volume,
        string? selectedOutputDeviceId,
        bool alsoDefault)
    {
        var devices = ResolveTargetRenderDevices(selectedOutputDeviceId, alsoDefault);
        if (devices.Count == 0)
        {
            return 1_500;
        }

        var maxDurationMs = 1_500;
        foreach (var dev in devices)
        {
            try
            {
                WaveStream reader = filePath is not null
                    ? (filePath.EndsWith(".wav", StringComparison.OrdinalIgnoreCase)
                        ? new WaveFileReader(filePath)
                        : new MediaFoundationReader(filePath))
                    : new WaveFileReader(new MemoryStream(wavBytes!));

                maxDurationMs = Math.Max(maxDurationMs, (int)reader.TotalTime.TotalMilliseconds);
                var player = new WasapiPlayerBuilder()
                    .WithDevice(dev)
                    .WithSharedMode()
                    .WithEventSync()
                    .WithLatency(60)
                    .Build();
                player.Init(reader);
                try { player.Volume = volume; } catch { }

                lock (_sync)
                {
                    if (_loopCts?.IsCancellationRequested == true)
                    {
                        player.Dispose();
                        reader.Dispose();
                        return maxDurationMs;
                    }
                    _activePlayers.Add(player);
                    _activeStreams.Add(reader);
                }

                player.Play();
            }
            catch (Exception ex)
            {
                _logger?.LogDebug(ex, "Failed starting ringtone output on '{Dev}'", dev.FriendlyName);
            }
        }

        return maxDurationMs;
    }

    private void PlayOnceOnDevices(byte[] wavBytes, float volume, string? selectedOutputDeviceId, bool alsoDefault, CancellationToken ct)
    {
        if (ct.IsCancellationRequested) return;
        PlaySourceOnce(null, wavBytes, volume, selectedOutputDeviceId, alsoDefault);
    }

    private List<MMDevice> ResolveTargetRenderDevices(string? selectedOutputDeviceId, bool alsoDefault)
    {
        var results = new List<MMDevice>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        try
        {
            using var enumerator = new MMDeviceEnumerator();
            if (!string.IsNullOrEmpty(selectedOutputDeviceId))
            {
                try
                {
                    var selected = enumerator.GetDevice(selectedOutputDeviceId);
                    if (selected.State == DeviceState.Active && seen.Add(selected.ID))
                    {
                        results.Add(selected);
                    }
                }
                catch
                {
                    // Device unplugged
                }
            }

            if (results.Count == 0 || alsoDefault)
            {
                try
                {
                    var def = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    if (seen.Add(def.ID))
                    {
                        results.Add(def);
                    }
                }
                catch
                {
                    // Ignore
                }
            }
        }
        catch
        {
            // Ignore
        }

        return results;
    }

    private static byte[]? ReadBundledRingtoneBytes()
    {
        try
        {
            var info = Application.GetResourceStream(new Uri("pack://application:,,,/Assets/homeline_ringtone.wav"));
            if (info?.Stream is null) return null;
            using var ms = new MemoryStream();
            info.Stream.CopyTo(ms);
            return ms.ToArray();
        }
        catch
        {
            return null;
        }
    }

    public static byte[] GenerateToneWavBytes(double frequencyA, double frequencyB, int durationMs, double amplitude)
    {
        const int sampleRate = 16_000;
        var sampleCount = sampleRate * durationMs / 1000;
        using var ms = new MemoryStream(44 + sampleCount * 2);
        using (var writer = new WaveFileWriter(ms, new WaveFormat(sampleRate, 16, 1)))
        {
            var samples = new short[sampleCount];
            var fadeSamples = Math.Min(320, sampleCount / 4);
            for (var i = 0; i < sampleCount; i++)
            {
                var env = 1.0;
                if (i < fadeSamples) env = i / (double)fadeSamples;
                else if (i > sampleCount - fadeSamples) env = (sampleCount - i) / (double)fadeSamples;

                var val = (Math.Sin(2.0 * Math.PI * frequencyA * i / sampleRate) +
                           Math.Sin(2.0 * Math.PI * frequencyB * i / sampleRate)) * 0.5 * amplitude * env;
                samples[i] = (short)Math.Clamp(val * 32767.0, short.MinValue, short.MaxValue);
            }
            writer.WriteSamples(samples, 0, samples.Length);
        }
        return ms.ToArray();
    }

    public void Dispose()
    {
        StopAll();
    }
}
