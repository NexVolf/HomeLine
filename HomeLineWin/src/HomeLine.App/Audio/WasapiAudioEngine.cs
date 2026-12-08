using System.Buffers.Binary;
using System.Runtime.InteropServices;
using HomeLine.Protocol;
using Microsoft.Extensions.Logging;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace HomeLine.App.Audio;

public sealed record AudioEndpointInfo(
    string Id,
    string FriendlyName,
    bool IsBluetoothHandsFree,
    bool IsBluetoothA2dp,
    int MixRateHz,
    int MixChannels,
    string DriverNotes);

public sealed class WasapiAudioEngine : IPcmAudioBridge, IDisposable
{
    // Windows Voice Capture DMO CLSID_CWMAudioAEC (probed for capability logging only; WASAPI AEC / Communications is primary)
    private static readonly Guid ClsidCwmAudioAec = new("745057C7-F353-4F2D-A7EE-58434477730E");

    private readonly ILogger? _logger;
    private readonly LockFreePcmRingBuffer _captureRing = new(16_384);
    private readonly LockFreePcmRingBuffer _playoutRing = new(16_384);
    private readonly object _deviceLock = new();
    private readonly MMDeviceEnumerator _enumerator = new();
    private readonly MMDeviceNotificationClient? _notificationClient;

    private WasapiRecorder? _recorderCapture;
    private IWaveIn? _captureDevice;
    private IWavePlayer? _renderDevice;
    private volatile bool _isRunning;
    private volatile bool _isMicTestRunning;
    private volatile bool _echoReductionEnabled = true;

    private string? _preferredInputId;
    private string? _preferredOutputId;
    private string? _activeCallInputId;
    private string? _activeCallOutputId;
    private bool _disposed;

    private float _farEndEnvelope;
    private bool _hardwareAecActive;
    private int _hotplugPending;
    private float _liveTestMicLevel;
    private readonly short[] _scratchCapture16k = new short[4096];
    private readonly float[] _scratchMonoFloat = new float[4096];

    // Pre-allocated capture resampler chain state (protected by _captureProcessLock)
    private readonly object _captureProcessLock = new();
    private ArraySampleProvider? _captureFloatSource;
    private WdlResamplingSampleProvider? _captureResampler;
    private float[] _captureResampleOut = new float[4096];

    public string ActiveInputName { get; private set; } = "Default";
    public string ActiveOutputName { get; private set; } = "Default";
    public string ActiveFormatSummary { get; private set; } = "Idle";
    public string EchoCancellationStatus { get; private set; } = "Communications / Software Fallback";
    public float LiveMicLevel => _liveTestMicLevel;

    public event Action<string>? AudioWarningRaised;
    public event Action<string>? AudioErrorRaised;
    public event Action<ReadOnlyMemory<short>, ReadOnlyMemory<short>>? RecordingMixProduced;
    public event Action? DevicesChanged;

    public WasapiAudioEngine(ILogger? logger = null)
    {
        _logger = logger;
        try
        {
            _notificationClient = _enumerator.CreateNotificationClient(true);
            _notificationClient.DeviceStateChanged += (_, _) => ScheduleHotplugRebuild();
            _notificationClient.DeviceAdded += (_, _) => ScheduleHotplugRebuild();
            _notificationClient.DeviceRemoved += (_, _) => ScheduleHotplugRebuild();
            _notificationClient.DefaultDeviceChanged += (_, args) =>
            {
                if (args.Role == Role.Communications || args.Role == Role.Multimedia)
                {
                    ScheduleHotplugRebuild();
                }
            };
        }
        catch (Exception ex)
        {
            _logger?.LogDebug(ex, "MMDeviceNotificationClient registration failed");
        }
    }

    public IReadOnlyList<AudioEndpointInfo> EnumerateCaptureDevices() => EnumerateEndpoints(DataFlow.Capture);
    public IReadOnlyList<AudioEndpointInfo> EnumerateRenderDevices() => EnumerateEndpoints(DataFlow.Render);

    public void ConfigureDevices(string? preferredInputId, string? preferredOutputId, bool echoReductionEnabled, bool perCallOverride = false)
    {
        lock (_deviceLock)
        {
            if (perCallOverride)
            {
                _activeCallInputId = preferredInputId;
                _activeCallOutputId = preferredOutputId;
            }
            else
            {
                _preferredInputId = preferredInputId;
                _preferredOutputId = preferredOutputId;
            }
            _echoReductionEnabled = echoReductionEnabled;
        }

        if (_isRunning)
        {
            RebuildDevicesSafely();
        }
    }

    public void ClearPerCallOverrides()
    {
        lock (_deviceLock)
        {
            _activeCallInputId = null;
            _activeCallOutputId = null;
        }
    }

    public bool StartCallAudio()
    {
        _isMicTestRunning = false;
        _isRunning = true;
        _captureRing.Clear();
        _playoutRing.Clear();
        return OpenAudioDevicesWithSingleRetry();
    }

    public void StopCallAudio()
    {
        _isRunning = false;
        _isMicTestRunning = false;
        CloseAudioDevices();
        _captureRing.Clear();
        _playoutRing.Clear();
        _liveTestMicLevel = 0f;
        ClearPerCallOverrides();
    }

    public bool StartMicTest()
    {
        if (_isRunning) return true;
        _isMicTestRunning = true;
        _captureRing.Clear();
        return OpenCaptureOnlyWithFallback();
    }

    public void StopMicTest()
    {
        _isMicTestRunning = false;
        if (!_isRunning)
        {
            CloseAudioDevices();
            _liveTestMicLevel = 0f;
        }
    }

    public int ReadCapturedSamples(Span<short> destination, out float micLevelNormalized)
    {
        var read = _captureRing.Read(destination);
        if (read <= 0)
        {
            micLevelNormalized = 0f;
            return 0;
        }

        double sumSq = 0;
        for (var i = 0; i < read; i++)
        {
            var v = destination[i] / 32768.0;
            sumSq += v * v;
        }

        var rms = Math.Sqrt(sumSq / read);
        micLevelNormalized = (float)Math.Clamp(rms * 4.5, 0.0, 1.0);
        return read;
    }

    public void WritePlayoutSamples(ReadOnlySpan<short> samples)
    {
        if (samples.IsEmpty) return;

        double sumSq = 0;
        for (var i = 0; i < samples.Length; i++)
        {
            var s = samples[i] / 32768.0;
            sumSq += s * s;
        }
        var farRms = (float)Math.Sqrt(sumSq / samples.Length);
        Volatile.Write(ref _farEndEnvelope, Volatile.Read(ref _farEndEnvelope) * 0.7f + farRms * 0.3f);

        _playoutRing.Write(samples);
    }

    public void WriteRecordingMixSamples(ReadOnlySpan<short> localSamples, ReadOnlySpan<short> remoteSamples)
    {
        var handler = RecordingMixProduced;
        if (handler is null) return;
        handler(localSamples.ToArray(), remoteSamples.ToArray());
    }

    private bool OpenAudioDevicesWithSingleRetry()
    {
        for (var attempt = 1; attempt <= 2; attempt++)
        {
            try
            {
                OpenAudioDevicesCore();
                return true;
            }
            catch (UnauthorizedAccessException)
            {
                AudioErrorRaised?.Invoke("Microphone access denied by Windows Privacy settings. Enable 'Let desktop apps access your microphone'.");
                return false;
            }
            catch (COMException ex)
            {
                _logger?.LogWarning(ex, "WASAPI open attempt {Attempt}/2 failed (HR=0x{Hr:X8})", attempt, ex.HResult);
                CloseAudioDevices();
                if (attempt == 1)
                {
                    Thread.Sleep(180);
                    continue;
                }
                AudioErrorRaised?.Invoke($"Audio device unavailable ({ex.Message}). Call kept alive muted.");
                return false;
            }
            catch (Exception ex)
            {
                _logger?.LogWarning(ex, "Audio init attempt {Attempt}/2 failed", attempt);
                CloseAudioDevices();
                if (attempt == 1)
                {
                    Thread.Sleep(180);
                    continue;
                }
                AudioErrorRaised?.Invoke($"Audio error ({ex.Message}). Call kept alive muted.");
                return false;
            }
        }
        return false;
    }

    private void OpenAudioDevicesCore()
    {
        lock (_deviceLock)
        {
            CloseAudioDevices();

            var renderDev = ResolveDevice(DataFlow.Render, _activeCallOutputId ?? _preferredOutputId);
            var capDev = ResolveDevice(DataFlow.Capture, _activeCallInputId ?? _preferredInputId, pairedRenderDevice: renderDev);

            if (renderDev is null)
            {
                throw new InvalidOperationException("No active playback speaker or headset detected.");
            }

            if (renderDev.FriendlyName.Contains("A2DP", StringComparison.OrdinalIgnoreCase) && capDev is null)
            {
                AudioWarningRaised?.Invoke("Bluetooth A2DP stereo output has no active microphone; switch output or select a mic.");
            }

            using var renderAc = renderDev.CreateAudioClient();
            var renderMix = renderAc.MixFormat;
            ActiveOutputName = renderDev.FriendlyName;

            var playoutProvider = new ResamplingPlayoutWaveProvider(_playoutRing, renderMix);
            IWavePlayer player;
            try
            {
                player = new WasapiPlayerBuilder()
                    .WithDevice(renderDev)
                    .WithSharedMode()
                    .WithEventSync()
                    .WithCategory(AudioStreamCategory.Communications)
                    .WithMmcssThreadPriority("Pro Audio")
                    .WithLatency(20)
                    .Build();
            }
            catch (Exception ex)
            {
                _logger?.LogDebug(ex, "WasapiPlayerBuilder Communications failed, falling back to standard shared WasapiPlayer");
                player = new WasapiPlayerBuilder()
                    .WithDevice(renderDev)
                    .WithSharedMode()
                    .WithLatency(40)
                    .Build();
            }

            player.Init(playoutProvider);
            player.PlaybackStopped += (_, args) =>
            {
                if (args.Exception is not null && _isRunning)
                {
                    _logger?.LogWarning(args.Exception, "WASAPI playback stopped unexpectedly");
                    ScheduleHotplugRebuild();
                }
            };
            player.Play();
            _renderDevice = player;

            if (capDev is null)
            {
                ActiveInputName = "Unavailable (Muted)";
                ActiveFormatSummary = $"OUT: {renderDev.FriendlyName} ({renderMix.SampleRate} Hz, {renderMix.Channels}ch {renderMix.Encoding}) | IN: None";
                AudioWarningRaised?.Invoke("No microphone detected — call running in listen-only muted mode.");
                _logger?.LogInformation("Audio initialized without capture device: {Summary}", ActiveFormatSummary);
                return;
            }

            StartCaptureInternal(capDev, renderDev, renderMix);
        }
    }

    private bool OpenCaptureOnlyWithFallback()
    {
        lock (_deviceLock)
        {
            try
            {
                CloseAudioDevices();
                var capDev = ResolveDevice(DataFlow.Capture, _preferredInputId);
                if (capDev is null)
                {
                    AudioErrorRaised?.Invoke("No microphone found.");
                    return false;
                }
                StartCaptureInternal(capDev, null, null);
                return true;
            }
            catch (UnauthorizedAccessException)
            {
                AudioErrorRaised?.Invoke("Windows blocked microphone access. Open Privacy Settings -> Microphone.");
                return false;
            }
            catch (Exception ex)
            {
                AudioErrorRaised?.Invoke($"Unable to open microphone: {ex.Message}");
                return false;
            }
        }
    }

    private void StartCaptureInternal(MMDevice capDev, MMDevice? renderDev, WaveFormat? renderMix)
    {
        using var capAc = capDev.CreateAudioClient();
        var capMix = capAc.MixFormat;
        ActiveInputName = capDev.FriendlyName;
        var driverNote = InspectDriverNotes(capDev.FriendlyName, renderDev?.FriendlyName);

        WasapiRecorder? recorder = null;
        IWaveIn? legacyCapture = null;
        _hardwareAecActive = false;

        if (_echoReductionEnabled && renderDev is not null)
        {
            try
            {
                recorder = new WasapiRecorderBuilder()
                    .WithDevice(capDev)
                    .WithSharedMode()
                    .WithEventSync()
                    .WithBufferLength(40)
                    .WithCommunicationsMode()
                    .WithMmcssThreadPriority("Pro Audio")
                    .WithEchoCancellationReferenceEndpoint(renderDev)
                    .Build();
                _hardwareAecActive = true;
                EchoCancellationStatus = "WASAPI Communications + OS/Hardware AEC";
            }
            catch (Exception ex)
            {
                _logger?.LogDebug(ex, "WASAPI AcousticEchoCancellationControl unavailable on '{Cap}'; falling back", capDev.FriendlyName);
                try { recorder?.Dispose(); } catch { }
                recorder = null;
            }
        }

        if (recorder is null)
        {
            try
            {
                recorder = new WasapiRecorderBuilder()
                    .WithDevice(capDev)
                    .WithSharedMode()
                    .WithEventSync()
                    .WithBufferLength(40)
                    .WithCommunicationsMode()
                    .WithMmcssThreadPriority("Pro Audio")
                    .Build();
                var hasDmo = ProbeVoiceCaptureDmoAvailable();
                EchoCancellationStatus = _echoReductionEnabled
                    ? (hasDmo
                        ? "WASAPI Communications + Software Echo Suppressor (Voice Capture DMO probed; headphones recommended)"
                        : "WASAPI Communications + Software Echo Suppressor (Headphones recommended)")
                    : "WASAPI Communications (Echo Reduction Off)";
            }
            catch (Exception ex)
            {
                _logger?.LogDebug(ex, "WasapiRecorderBuilder failed, using WasapiCapture");
                legacyCapture = new WasapiCapture(capDev, useEventSync: true, audioBufferMillisecondsLength: 40);
                EchoCancellationStatus = _echoReductionEnabled
                    ? "WASAPI Shared + Software Echo Suppressor (Headphones recommended)"
                    : "WASAPI Shared (Echo Reduction Off)";
            }
        }

        PrepareCaptureConverter(capMix);

        if (recorder is not null)
        {
            recorder.DataAvailable += (buffer, flags, _, _) =>
            {
                if ((flags & AudioClientBufferFlags.Silent) == 0)
                {
                    OnCaptureDataAvailable(buffer, capMix);
                }
            };
            recorder.RecordingStopped += (_, e) =>
            {
                if (e.Exception is not null && (_isRunning || _isMicTestRunning))
                {
                    _logger?.LogWarning(e.Exception, "WASAPI recorder stopped unexpectedly");
                    ScheduleHotplugRebuild();
                }
            };
            recorder.StartRecording();
            _recorderCapture = recorder;
        }
        else if (legacyCapture is not null)
        {
            legacyCapture.DataAvailable += (_, e) => OnCaptureDataAvailable(e.Buffer.AsSpan(0, e.BytesRecorded), capMix);
            legacyCapture.RecordingStopped += (_, e) =>
            {
                if (e.Exception is not null && (_isRunning || _isMicTestRunning))
                {
                    _logger?.LogWarning(e.Exception, "WASAPI capture stopped unexpectedly");
                    ScheduleHotplugRebuild();
                }
            };
            legacyCapture.StartRecording();
            _captureDevice = legacyCapture;
        }

        var outPart = renderMix is null ? "Test Mode" : $"{ActiveOutputName} ({renderMix.SampleRate}Hz {renderMix.Channels}ch {renderMix.Encoding})";
        ActiveFormatSummary = $"IN: {capDev.FriendlyName} ({capMix.SampleRate}Hz {capMix.Channels}ch {capMix.BitsPerSample}b {capMix.Encoding}) | OUT: {outPart} | AEC: {EchoCancellationStatus} | Driver: {driverNote}";
        _logger?.LogInformation("Audio initialized: {Summary}", ActiveFormatSummary);
    }

    private void PrepareCaptureConverter(WaveFormat capFormat)
    {
        lock (_captureProcessLock)
        {
            _captureFloatSource = new ArraySampleProvider(capFormat.SampleRate);
            _captureResampler = capFormat.SampleRate == ProtocolConstants.SampleRate
                ? null
                : new WdlResamplingSampleProvider(_captureFloatSource, ProtocolConstants.SampleRate);
        }
    }

    private void OnCaptureDataAvailable(ReadOnlySpan<byte> buffer, WaveFormat fmt)
    {
        if (buffer.IsEmpty || fmt.BlockAlign <= 0)
        {
            return;
        }

        var frameCount = buffer.Length / fmt.BlockAlign;
        if (frameCount <= 0 || frameCount > _scratchMonoFloat.Length)
        {
            frameCount = Math.Min(frameCount, _scratchMonoFloat.Length);
        }

        ExtractMonoFloat(buffer, frameCount, fmt, _scratchMonoFloat.AsSpan(0, frameCount));

        int outSamples;
        Span<float> resampledFloat;
        lock (_captureProcessLock)
        {
            if (_captureResampler is not null && _captureFloatSource is not null)
            {
                _captureFloatSource.SetBuffer(_scratchMonoFloat, frameCount);
                var expectedOut = (int)Math.Ceiling(frameCount * (ProtocolConstants.SampleRate / (double)fmt.SampleRate)) + 8;
                if (expectedOut > _captureResampleOut.Length)
                {
                    _captureResampleOut = new float[expectedOut];
                }
                outSamples = _captureResampler.Read(_captureResampleOut, 0, Math.Min(expectedOut, _captureResampleOut.Length));
                resampledFloat = _captureResampleOut.AsSpan(0, outSamples);
            }
            else
            {
                outSamples = frameCount;
                resampledFloat = _scratchMonoFloat.AsSpan(0, outSamples);
            }
        }

        if (outSamples <= 0) return;

        // Lightweight software echo-suppression attenuation when OS/driver AEC is absent
        var attenuation = 1.0f;
        if (_echoReductionEnabled && !_hardwareAecActive && _isRunning)
        {
            var far = Volatile.Read(ref _farEndEnvelope);
            if (far > 0.08f)
            {
                attenuation = Math.Clamp(1.0f - (far - 0.08f) * 2.2f, 0.25f, 1.0f);
            }
        }

        var destCount = Math.Min(outSamples, _scratchCapture16k.Length);
        double sumSq = 0;
        for (var i = 0; i < destCount; i++)
        {
            var f = Math.Clamp(resampledFloat[i] * attenuation, -1.0f, 1.0f);
            sumSq += f * f;
            _scratchCapture16k[i] = (short)(f * 32767f);
        }

        _liveTestMicLevel = (float)Math.Clamp(Math.Sqrt(sumSq / destCount) * 4.5, 0.0, 1.0);
        if (_isRunning)
        {
            _captureRing.Write(_scratchCapture16k.AsSpan(0, destCount));
        }
    }

    private static void ExtractMonoFloat(ReadOnlySpan<byte> raw, int frames, WaveFormat fmt, Span<float> monoOut)
    {
        var ch = Math.Max(1, fmt.Channels);
        var bytesPerSample = fmt.BitsPerSample / 8;

        for (var f = 0; f < frames; f++)
        {
            double sum = 0;
            var frameOffset = f * fmt.BlockAlign;
            for (var c = 0; c < ch; c++)
            {
                var off = frameOffset + c * bytesPerSample;
                if (off + bytesPerSample > raw.Length) break;

                float sample;
                if (fmt.Encoding == WaveFormatEncoding.IeeeFloat ||
                    (fmt is WaveFormatExtensible ext && ext.SubFormat == new Guid("00000003-0000-0010-8000-00aa00389b71")))
                {
                    sample = BitConverter.ToSingle(raw.Slice(off, 4));
                }
                else if (fmt.BitsPerSample == 16)
                {
                    sample = BinaryPrimitives.ReadInt16LittleEndian(raw.Slice(off, 2)) / 32768f;
                }
                else if (fmt.BitsPerSample == 24)
                {
                    var s24 = (raw[off] << 8) | (raw[off + 1] << 16) | (raw[off + 2] << 24);
                    sample = (s24 >> 8) / 8388608f;
                }
                else if (fmt.BitsPerSample == 32)
                {
                    sample = BinaryPrimitives.ReadInt32LittleEndian(raw.Slice(off, 4)) / 2147483648f;
                }
                else
                {
                    sample = 0f;
                }

                sum += sample;
            }
            monoOut[f] = (float)(sum / ch);
        }
    }

    private MMDevice? ResolveDevice(DataFlow flow, string? preferredId, MMDevice? pairedRenderDevice = null)
    {
        var active = _enumerator.EnumerateAudioEndPoints(flow, DeviceState.Active);
        if (active.Count == 0)
        {
            return null;
        }

        if (!string.IsNullOrEmpty(preferredId))
        {
            var match = active.FirstOrDefault(d => string.Equals(d.ID, preferredId, StringComparison.OrdinalIgnoreCase));
            if (match is not null)
            {
                return match;
            }
        }

        // Bluetooth smart pairing: match same headset name across HFP capture/render when user selected a Bluetooth endpoint
        if (flow == DataFlow.Capture && pairedRenderDevice is not null && IsBluetoothDeviceName(pairedRenderDevice.FriendlyName))
        {
            var baseToken = ExtractBluetoothDeviceRoot(pairedRenderDevice.FriendlyName);
            var hfpMic = active.FirstOrDefault(d =>
                d.FriendlyName.Contains(baseToken, StringComparison.OrdinalIgnoreCase) &&
                IsBluetoothDeviceName(d.FriendlyName));
            if (hfpMic is not null)
            {
                return hfpMic;
            }
        }

        try
        {
            return _enumerator.GetDefaultAudioEndpoint(flow, Role.Communications);
        }
        catch
        {
            try
            {
                return _enumerator.GetDefaultAudioEndpoint(flow, Role.Multimedia);
            }
            catch
            {
                return active.FirstOrDefault();
            }
        }
    }

    private IReadOnlyList<AudioEndpointInfo> EnumerateEndpoints(DataFlow flow)
    {
        var list = new List<AudioEndpointInfo>();
        try
        {
            foreach (var dev in _enumerator.EnumerateAudioEndPoints(flow, DeviceState.Active))
            {
                try
                {
                    using var ac = dev.CreateAudioClient();
                    var fmt = ac.MixFormat;
                    var name = dev.FriendlyName;
                    var isHfp = name.Contains("Hands-Free", StringComparison.OrdinalIgnoreCase) ||
                                name.Contains("HFP", StringComparison.OrdinalIgnoreCase);
                    var isA2dp = IsBluetoothDeviceName(name) && !isHfp;
                    list.Add(new AudioEndpointInfo(
                        dev.ID,
                        name,
                        isHfp,
                        isA2dp,
                        fmt.SampleRate,
                        fmt.Channels,
                        InspectDriverNotes(name, null)));
                }
                catch
                {
                    // Skip busy exclusive-mode device gracefully
                }
            }
        }
        catch (Exception ex)
        {
            _logger?.LogDebug(ex, "EnumerateAudioEndPoints({Flow}) failed", flow);
        }
        return list;
    }

    private static bool IsBluetoothDeviceName(string name)
    {
        return name.Contains("Bluetooth", StringComparison.OrdinalIgnoreCase) ||
               name.Contains("Hands-Free", StringComparison.OrdinalIgnoreCase) ||
               name.Contains("Headset", StringComparison.OrdinalIgnoreCase) ||
               name.Contains("AirPods", StringComparison.OrdinalIgnoreCase) ||
               name.Contains("Buds", StringComparison.OrdinalIgnoreCase);
    }

    private static string ExtractBluetoothDeviceRoot(string name)
    {
        var idx = name.IndexOf('(');
        if (idx > 0 && idx < name.Length - 2)
        {
            var inside = name[(idx + 1)..].TrimEnd(')');
            if (!string.IsNullOrWhiteSpace(inside)) return inside;
        }
        return name;
    }

    private static string InspectDriverNotes(string inputName, string? outputName)
    {
        var combined = $"{inputName} {outputName}";
        var tags = new List<string>();
        if (combined.Contains("Voicemeeter", StringComparison.OrdinalIgnoreCase)) tags.Add("Voicemeeter Virtual");
        if (combined.Contains("VB-Audio", StringComparison.OrdinalIgnoreCase) || combined.Contains("CABLE", StringComparison.OrdinalIgnoreCase)) tags.Add("VB-Cable Virtual");
        if (combined.Contains("Nahimic", StringComparison.OrdinalIgnoreCase)) tags.Add("Nahimic APO");
        if (combined.Contains("Dolby", StringComparison.OrdinalIgnoreCase)) tags.Add("Dolby APO");
        if (combined.Contains("Waves", StringComparison.OrdinalIgnoreCase)) tags.Add("Waves MaxxAudio APO");
        if (combined.Contains("Realtek", StringComparison.OrdinalIgnoreCase)) tags.Add("Realtek HD Audio");
        return tags.Count == 0 ? "Standard Windows Audio" : string.Join(", ", tags);
    }

    private static bool ProbeVoiceCaptureDmoAvailable()
    {
        if (!OperatingSystem.IsWindows()) return false;
        try
        {
            var type = Type.GetTypeFromCLSID(ClsidCwmAudioAec);
            return type is not null;
        }
        catch
        {
            return false;
        }
    }

    private void RebuildDevicesSafely()
    {
        _ = Task.Run(() =>
        {
            if (_isRunning)
            {
                OpenAudioDevicesWithSingleRetry();
            }
            else if (_isMicTestRunning)
            {
                OpenCaptureOnlyWithFallback();
            }
        });
    }

    private void ScheduleHotplugRebuild()
    {
        if (Interlocked.CompareExchange(ref _hotplugPending, 1, 0) != 0)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(250).ConfigureAwait(false);
                if (_isRunning)
                {
                    _logger?.LogInformation("Audio device hot-plug detected; rebuilding WASAPI streams");
                    OpenAudioDevicesWithSingleRetry();
                }
                DevicesChanged?.Invoke();
            }
            finally
            {
                Interlocked.Exchange(ref _hotplugPending, 0);
            }
        });
    }

    private void CloseAudioDevices()
    {
        try { _recorderCapture?.StopRecording(); } catch { }
        try { _recorderCapture?.Dispose(); } catch { }
        _recorderCapture = null;

        try { _captureDevice?.StopRecording(); } catch { }
        try { _captureDevice?.Dispose(); } catch { }
        _captureDevice = null;

        try { _renderDevice?.Stop(); } catch { }
        try { _renderDevice?.Dispose(); } catch { }
        _renderDevice = null;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        StopCallAudio();
        try { _notificationClient?.Dispose(); } catch { }
        _enumerator.Dispose();
    }

    private sealed class ArraySampleProvider(int sampleRate) : ISampleProvider
    {
        private float[] _source = [];
        private int _length;
        private int _pos;

        public WaveFormat WaveFormat { get; } = WaveFormat.CreateIeeeFloatWaveFormat(sampleRate, 1);

        public void SetBuffer(float[] source, int length)
        {
            _source = source;
            _length = length;
            _pos = 0;
        }

        public int Read(float[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));

        public int Read(Span<float> buffer)
        {
            var avail = Math.Min(buffer.Length, _length - _pos);
            if (avail > 0)
            {
                _source.AsSpan(_pos, avail).CopyTo(buffer);
                _pos += avail;
            }
            return avail;
        }
    }

    private sealed class ResamplingPlayoutWaveProvider : IWaveProvider
    {
        private readonly LockFreePcmRingBuffer _ring;
        private readonly short[] _pcmIn = new short[2048];
        private readonly float[] _floatIn = new float[2048];
        private readonly float[] _floatOut = new float[8192];
        private readonly ArraySampleProvider _monoSource = new(ProtocolConstants.SampleRate);
        private readonly WdlResamplingSampleProvider? _resampler;
        private readonly bool _outputFloat;
        private readonly int _outputChannels;

        public WaveFormat WaveFormat { get; }

        public ResamplingPlayoutWaveProvider(LockFreePcmRingBuffer ring, WaveFormat targetMixFormat)
        {
            _ring = ring;
            _outputChannels = Math.Max(1, targetMixFormat.Channels);
            _outputFloat = targetMixFormat.Encoding == WaveFormatEncoding.IeeeFloat ||
                           (targetMixFormat is WaveFormatExtensible ext &&
                            ext.SubFormat == new Guid("00000003-0000-0010-8000-00aa00389b71"));

            WaveFormat = _outputFloat
                ? WaveFormat.CreateIeeeFloatWaveFormat(targetMixFormat.SampleRate, _outputChannels)
                : new WaveFormat(targetMixFormat.SampleRate, 16, _outputChannels);

            if (targetMixFormat.SampleRate != ProtocolConstants.SampleRate)
            {
                _resampler = new WdlResamplingSampleProvider(_monoSource, targetMixFormat.SampleRate);
            }
        }

        public int Read(byte[] buffer, int offset, int count) => Read(buffer.AsSpan(offset, count));

        public int Read(Span<byte> buffer)
        {
            var bytesPerFrame = _outputChannels * (_outputFloat ? 4 : 2);
            var outFramesNeeded = buffer.Length / bytesPerFrame;
            if (outFramesNeeded <= 0) return 0;

            var ratio = ProtocolConstants.SampleRate / (double)WaveFormat.SampleRate;
            var inSamplesNeeded = Math.Clamp((int)Math.Ceiling(outFramesNeeded * ratio), 1, _pcmIn.Length);

            var read = _ring.Read(_pcmIn.AsSpan(0, inSamplesNeeded));
            if (read < inSamplesNeeded)
            {
                _pcmIn.AsSpan(read, inSamplesNeeded - read).Clear();
            }

            for (var i = 0; i < inSamplesNeeded; i++)
            {
                _floatIn[i] = _pcmIn[i] / 32768f;
            }

            int generatedFrames;
            Span<float> monoFrames;
            if (_resampler is not null)
            {
                _monoSource.SetBuffer(_floatIn, inSamplesNeeded);
                generatedFrames = _resampler.Read(_floatOut, 0, Math.Min(outFramesNeeded, _floatOut.Length));
                monoFrames = _floatOut.AsSpan(0, generatedFrames);
            }
            else
            {
                generatedFrames = Math.Min(outFramesNeeded, inSamplesNeeded);
                monoFrames = _floatIn.AsSpan(0, generatedFrames);
            }

            if (generatedFrames < outFramesNeeded)
            {
                _floatOut.AsSpan(generatedFrames, outFramesNeeded - generatedFrames).Clear();
                if (monoFrames.Length < outFramesNeeded)
                {
                    monoFrames.CopyTo(_floatOut);
                    monoFrames = _floatOut.AsSpan(0, outFramesNeeded);
                }
            }

            var writePos = 0;
            for (var f = 0; f < outFramesNeeded; f++)
            {
                var sample = Math.Clamp(monoFrames[f], -1.0f, 1.0f);
                if (_outputFloat)
                {
                    var bits = BitConverter.SingleToInt32Bits(sample);
                    for (var c = 0; c < _outputChannels; c++)
                    {
                        buffer[writePos++] = (byte)(bits & 0xFF);
                        buffer[writePos++] = (byte)((bits >> 8) & 0xFF);
                        buffer[writePos++] = (byte)((bits >> 16) & 0xFF);
                        buffer[writePos++] = (byte)((bits >> 24) & 0xFF);
                    }
                }
                else
                {
                    var s16 = (short)(sample * 32767f);
                    for (var c = 0; c < _outputChannels; c++)
                    {
                        buffer[writePos++] = (byte)(s16 & 0xFF);
                        buffer[writePos++] = (byte)((s16 >> 8) & 0xFF);
                    }
                }
            }

            return outFramesNeeded * bytesPerFrame;
        }
    }
}
