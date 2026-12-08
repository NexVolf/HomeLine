using System.IO;
using System.Text.RegularExpressions;
using HomeLine.Protocol;
using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.MediaFoundation;
using NAudio.Wave;

namespace HomeLine.App.Audio;

public sealed record RecordingItem(
    string FilePath,
    string FileName,
    DateTime LastModified,
    long SizeBytes);

public sealed partial class CallRecorderService : IDisposable
{
    private readonly string _recordingsDir;
    private readonly ILogger? _logger;
    private readonly object _sync = new();
    private readonly short[] _mixScratch = new short[1024];

    private WaveFileWriter? _tempWavWriter;
    private string? _tempWavPath;
    private string? _targetBasePath;
    private bool _isRecording;
    private IWavePlayer? _playbackOut;
    private WaveStream? _playbackReader;

    public bool IsRecording { get { lock (_sync) return _isRecording; } }
    public event Action<string>? RecordingSaved;

    public CallRecorderService(string recordingsDir, ILogger? logger = null)
    {
        _recordingsDir = recordingsDir;
        _logger = logger;
        Directory.CreateDirectory(_recordingsDir);

        try
        {
            MediaFoundationApi.Startup();
        }
        catch (Exception ex)
        {
            _logger?.LogDebug(ex, "MediaFoundation startup warning; recordings will fall back to WAV");
        }
    }

    public void StartRecording(string peerName)
    {
        StopRecording();

        var safePeer = SanitizeFileName(string.IsNullOrWhiteSpace(peerName) ? "Call" : peerName);
        var stamp = DateTime.Now.ToString("yyyyMMdd_HHmmss");
        var baseName = $"HomeLine_{safePeer}_{stamp}";
        var tmpWav = Path.Combine(Path.GetTempPath(), $"homeline_rec_{Guid.NewGuid():N}.wav");

        lock (_sync)
        {
            _tempWavPath = tmpWav;
            _targetBasePath = Path.Combine(_recordingsDir, baseName);
            _tempWavWriter = new WaveFileWriter(tmpWav, new WaveFormat(ProtocolConstants.SampleRate, 16, 1));
            _isRecording = true;
        }

        _logger?.LogInformation("Call recording started for {Peer}", peerName);
    }

    public void AppendMixFrame(ReadOnlyMemory<short> localSamples, ReadOnlyMemory<short> remoteSamples)
    {
        lock (_sync)
        {
            if (!_isRecording || _tempWavWriter is null) return;
            var local = localSamples.Span;
            var remote = remoteSamples.Span;
            var len = Math.Max(local.Length, remote.Length);
            var count = Math.Min(len, _mixScratch.Length);

            for (var i = 0; i < count; i++)
            {
                var l = i < local.Length ? local[i] : 0;
                var r = i < remote.Length ? remote[i] : 0;
                _mixScratch[i] = (short)Math.Clamp(l + r, short.MinValue, short.MaxValue);
            }

            _tempWavWriter.WriteSamples(_mixScratch, 0, count);
        }
    }

    public string? StopRecording()
    {
        string? tmpWav;
        string? targetBase;

        lock (_sync)
        {
            if (!_isRecording) return null;
            _isRecording = false;
            try { _tempWavWriter?.Flush(); } catch { }
            try { _tempWavWriter?.Dispose(); } catch { }
            _tempWavWriter = null;
            tmpWav = _tempWavPath;
            targetBase = _targetBasePath;
            _tempWavPath = null;
            _targetBasePath = null;
        }

        if (string.IsNullOrEmpty(tmpWav) || !File.Exists(tmpWav) || string.IsNullOrEmpty(targetBase))
        {
            return null;
        }

        var info = new FileInfo(tmpWav);
        if (info.Length <= 256)
        {
            try { File.Delete(tmpWav); } catch { }
            return null;
        }

        var m4aPath = targetBase + ".m4a";
        try
        {
            using var reader = new WaveFileReader(tmpWav);
            MediaFoundationEncoder.EncodeToAac(reader, m4aPath, desiredBitRate: 48_000);
            try { File.Delete(tmpWav); } catch { }
            _logger?.LogInformation("Saved AAC call recording: {Path}", m4aPath);
            RecordingSaved?.Invoke(m4aPath);
            return m4aPath;
        }
        catch (Exception ex)
        {
            _logger?.LogWarning(ex, "AAC MediaFoundation encode unavailable; saving recording as WAV");
            var wavPath = targetBase + ".wav";
            File.Move(tmpWav, wavPath, overwrite: true);
            RecordingSaved?.Invoke(wavPath);
            return wavPath;
        }
    }

    public IReadOnlyList<RecordingItem> ListRecordings()
    {
        Directory.CreateDirectory(_recordingsDir);
        return Directory.GetFiles(_recordingsDir)
            .Where(static f => f.EndsWith(".m4a", StringComparison.OrdinalIgnoreCase) ||
                               f.EndsWith(".wav", StringComparison.OrdinalIgnoreCase))
            .Select(static f => new FileInfo(f))
            .OrderByDescending(static fi => fi.LastWriteTimeUtc)
            .Select(static fi => new RecordingItem(fi.FullName, fi.Name, fi.LastWriteTime, fi.Length))
            .ToList();
    }

    public void PlayFile(string filePath)
    {
        StopPlayback();
        if (!File.Exists(filePath)) return;

        try
        {
            _playbackReader = filePath.EndsWith(".wav", StringComparison.OrdinalIgnoreCase)
                ? new WaveFileReader(filePath)
                : new MediaFoundationReader(filePath);
            _playbackOut = new WasapiPlayerBuilder()
                .WithDefaultDeviceStreamRouting()
                .WithSharedMode()
                .WithLatency(60)
                .Build();
            _playbackOut.Init(_playbackReader);
            _playbackOut.PlaybackStopped += (_, _) => StopPlayback();
            _playbackOut.Play();
        }
        catch (Exception ex)
        {
            _logger?.LogWarning(ex, "Failed playing recording {File}", filePath);
            StopPlayback();
        }
    }

    public void StopPlayback()
    {
        try { _playbackOut?.Stop(); } catch { }
        try { _playbackOut?.Dispose(); } catch { }
        _playbackOut = null;
        try { _playbackReader?.Dispose(); } catch { }
        _playbackReader = null;
    }

    public string RenameRecording(string oldPath, string newFileName)
    {
        var ext = Path.GetExtension(oldPath);
        var clean = SanitizeFileName(Path.GetFileNameWithoutExtension(newFileName));
        if (string.IsNullOrWhiteSpace(clean)) clean = "Recording";
        var dest = Path.Combine(_recordingsDir, clean + ext);
        if (!string.Equals(oldPath, dest, StringComparison.OrdinalIgnoreCase))
        {
            File.Move(oldPath, dest, overwrite: false);
        }
        return dest;
    }

    public void DeleteRecording(string path)
    {
        StopPlayback();
        if (File.Exists(path)) File.Delete(path);
    }

    private static string SanitizeFileName(string raw)
    {
        return InvalidCharsRegex().Replace(raw.Trim(), "_");
    }

    public void Dispose()
    {
        StopRecording();
        StopPlayback();
    }

    [GeneratedRegex(@"[^a-zA-Z0-9_\- ]+")]
    private static partial Regex InvalidCharsRegex();
}
