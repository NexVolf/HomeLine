using System.Collections.ObjectModel;
using System.IO;
using System.Windows;
using System.Windows.Threading;
using HomeLine.App.Audio;
using HomeLine.App.Infrastructure;
using HomeLine.Protocol;
using Microsoft.Extensions.Logging;
using Microsoft.Win32;

namespace HomeLine.App.ViewModels;

public sealed record ContactRowItem(
    string Uuid,
    string DisplayName,
    string InitialsColor,
    bool IsOnline,
    bool IsFavorite,
    bool IsBlocked,
    bool IsMuted,
    int SignalBars,
    string? LastKnownIp,
    ushort LastKnownPort,
    string SectionHeader);

public sealed record HistoryRowItem(
    string Id,
    string PeerUuid,
    string PeerName,
    string PeerIp,
    ushort PeerPort,
    CallDirection Direction,
    string DirectionLabel,
    string TimeLabel,
    string DurationLabel,
    bool IsMissed,
    bool IsOnline,
    int SignalBars,
    string AvatarColor);

public sealed record ConfParticipantRow(
    string Uuid,
    string Name,
    int SignalBars,
    bool CanRemove);

public sealed class MainController : ObservableObject, IDisposable
{
    private readonly Dispatcher _dispatcher;
    private readonly AppStorage _storage;
    private readonly RollingFileLoggerProvider _logProvider;
    private readonly ILogger _powerLogger;
    private readonly ILogger _popupLogger;
    private readonly WasapiAudioEngine _audioEngine;
    private readonly RingtoneAndTonePlayer _tonePlayer;
    private readonly CallRecorderService _recorder;
    private readonly ToastNotifierService _toastNotifier;
    private readonly HomeLineEngine _engine;
    private readonly DispatcherTimer _uiTickTimer;

    private CallStateSnapshot _callState;
    private SystemDiagnosticsStatus _diagStatus;
    private AvailableUpdateInfo? _availableUpdate;

    private int _selectedTabIndex; // 0=Recents, 1=Contacts, 2=Settings
    private bool _missedOnlyFilter;
    private string _contactSearch = string.Empty;
    private bool _isAddCallPickerVisible;
    private string? _audioBannerMessage;
    private string _callDurationText = "00:00";
    private double _testMicLevel;
    private bool _isMicTesting;
    private int _onlineCount;
    private bool _disposed;

    public ObservableCollection<HistoryRowItem> Recents { get; } = [];
    public ObservableCollection<ContactRowItem> GroupedContacts { get; } = [];
    public ObservableCollection<ContactRowItem> OnlineConferenceCandidates { get; } = [];
    public ObservableCollection<ConfParticipantRow> ConferenceParticipants { get; } = [];
    public ObservableCollection<AudioEndpointInfo> InputDevices { get; } = [];
    public ObservableCollection<AudioEndpointInfo> OutputDevices { get; } = [];
    public ObservableCollection<DiscoveredPeer> DebugPeers { get; } = [];
    public ObservableCollection<NetworkAdapterInfo> DebugAdapters { get; } = [];
    public ObservableCollection<string> RecentLogs { get; } = [];

    public event Action<CallStateSnapshot>? IncomingCallStarted;
    public event Action? IncomingCallDismissed;
    public event Action<CallStateSnapshot>? CallStateChangedForWindows;
    public event Action<int, bool>? TrayBadgeChanged;

    public AppStorage Storage => _storage;
    public HomeLineEngine Engine => _engine;
    public WasapiAudioEngine AudioEngine => _audioEngine;
    public CallRecorderService Recorder => _recorder;
    public RollingFileLoggerProvider LogProvider => _logProvider;

    public MainController(Dispatcher dispatcher, RollingFileLoggerProvider logProvider, ILoggerFactory loggerFactory)
    {
        _dispatcher = dispatcher;
        _logProvider = logProvider;
        _powerLogger = loggerFactory.CreateLogger(ProtocolConstants.LogCategoryPower);
        _popupLogger = loggerFactory.CreateLogger(ProtocolConstants.LogCategoryPopup);

        _storage = new AppStorage();
        _audioEngine = new WasapiAudioEngine(_powerLogger);
        _tonePlayer = new RingtoneAndTonePlayer(_popupLogger);
        _recorder = new CallRecorderService(_storage.RecordingsDirectory, _powerLogger);
        _toastNotifier = new ToastNotifierService(_popupLogger);
        _engine = new HomeLineEngine(_powerLogger);

        _callState = _engine.SnapshotState();
        _diagStatus = new SystemDiagnosticsStatus(true, false, true, true, "Checking...", "Checking...");

        WireEvents();

        _uiTickTimer = new DispatcherTimer(DispatcherPriority.Background, _dispatcher)
        {
            Interval = TimeSpan.FromMilliseconds(500)
        };
        _uiTickTimer.Tick += (_, _) => OnUiTick();
        _uiTickTimer.Start();
    }

    public bool IsOnboardingRequired => !_storage.Settings.OnboardingCompleted;

    public int SelectedTabIndex
    {
        get => _selectedTabIndex;
        set { if (SetProperty(ref _selectedTabIndex, value)) RefreshContactsAndRecents(); }
    }

    public bool MissedOnlyFilter
    {
        get => _missedOnlyFilter;
        set { if (SetProperty(ref _missedOnlyFilter, value)) RefreshRecents(); }
    }

    public string ContactSearch
    {
        get => _contactSearch;
        set { if (SetProperty(ref _contactSearch, value)) RefreshContacts(); }
    }

    public bool IsAddCallPickerVisible
    {
        get => _isAddCallPickerVisible;
        set => SetProperty(ref _isAddCallPickerVisible, value);
    }

    public CallStateSnapshot CallState
    {
        get => _callState;
        private set
        {
            if (SetProperty(ref _callState, value))
            {
                OnPropertyChanged(nameof(IsInAnyCallFlow));
                OnPropertyChanged(nameof(IsIncoming));
                OnPropertyChanged(nameof(IsOutgoing));
                OnPropertyChanged(nameof(IsConnected));
                OnPropertyChanged(nameof(IsEnded));
                OnPropertyChanged(nameof(ActivePeerName));
                OnPropertyChanged(nameof(ActivePeerSubtitle));
                OnPropertyChanged(nameof(QualityLabel));
                OnPropertyChanged(nameof(HasCallWaiting));
                OnPropertyChanged(nameof(HasHeldCall));
                OnPropertyChanged(nameof(WaitingCallerName));
                OnPropertyChanged(nameof(HeldPeerName));
                OnPropertyChanged(nameof(HasConference));
            }
        }
    }

    public bool IsInAnyCallFlow => CallState.Stage != CallUiStage.Idle;
    public bool IsIncoming => CallState.Stage == CallUiStage.Incoming;
    public bool IsOutgoing => CallState.Stage == CallUiStage.Outgoing;
    public bool IsConnected => CallState.Stage == CallUiStage.Connected;
    public bool IsEnded => CallState.Stage == CallUiStage.Ended;
    public bool HasCallWaiting => CallState.WaitingLeg is not null;
    public bool HasHeldCall => CallState.HeldLeg is not null;
    public string WaitingCallerName => CallState.WaitingLeg?.PeerName ?? "";
    public string HeldPeerName => CallState.HeldLeg?.PeerName ?? "";
    public bool HasConference => CallState.IsConferenceHost || CallState.ConferenceMembers.Count > 1;
    public string ActivePeerName => CallState.ActiveLeg?.PeerName ?? CallState.PendingLeg?.PeerName ?? CallState.EndedPeerName ?? "";
    public string ActivePeerSubtitle => CallState.Stage switch
    {
        CallUiStage.Outgoing => CallState.RemoteIsOnOtherCall ? $"{ActivePeerName} is on another call" : "Calling...",
        CallUiStage.Incoming => "HomeLine Audio",
        CallUiStage.Connected => CallState.IsRemoteHold ? "Remote on Hold" : (CallState.IsLocalHold ? "On Hold" : CallDurationText),
        CallUiStage.Ended => CallState.EndReason?.GetLabel() ?? "Call Ended",
        _ => ""
    };
    public string QualityLabel => CallState.AudioStats.Quality.ToString();

    public string CallDurationText
    {
        get => _callDurationText;
        private set => SetProperty(ref _callDurationText, value);
    }

    public double TestMicLevel
    {
        get => _testMicLevel;
        private set => SetProperty(ref _testMicLevel, value);
    }

    public bool IsMicTesting
    {
        get => _isMicTesting;
        private set => SetProperty(ref _isMicTesting, value);
    }

    public int OnlineCount
    {
        get => _onlineCount;
        private set => SetProperty(ref _onlineCount, value);
    }

    public AvailableUpdateInfo? AvailableUpdate
    {
        get => _availableUpdate;
        private set => SetProperty(ref _availableUpdate, value);
    }

    public SystemDiagnosticsStatus DiagnosticsStatus
    {
        get => _diagStatus;
        private set => SetProperty(ref _diagStatus, value);
    }

    public string? AudioBannerMessage
    {
        get => _audioBannerMessage;
        set => SetProperty(ref _audioBannerMessage, value);
    }

    public string AppVersionText => $"v{ProtocolConstants.GetAppVersion()}";

    public void InitializeBackgroundStartup()
    {
        _ = Task.Run(async () =>
        {
            _powerLogger.LogInformation("Starting HomeLine Windows engine {Version}", ProtocolConstants.GetAppVersion());

            SystemEvents.PowerModeChanged += HandlePowerModeChanged;

            _audioEngine.ConfigureDevices(
                _storage.Settings.PreferredInputDeviceId,
                _storage.Settings.PreferredOutputDeviceId,
                _storage.Settings.EchoReductionEnabled);

            await _engine.StartAsync(
                _storage.Settings.DeviceUuid,
                _storage.Settings.DisplayName,
                _storage.Settings.AvatarColor,
                _audioEngine,
                ProtocolConstants.TcpSignalingPort,
                enableDiscovery: true,
                bindLoopbackOnly: false,
                isPeerBlocked: _storage.IsBlocked,
                isDndEnabled: () => _storage.Settings.DndEnabled).ConfigureAwait(false);

            UpdateDiscoveryEnvironment(isUiVisible: true);
            RefreshAudioDeviceLists();
            RefreshSystemDiagnostics();
            await _engine.Discovery.RunDiscoveryLadderAsync(includeSlash24Probe: true).ConfigureAwait(false);
            await CheckUpdatesIfDueAsync(manualForce: false).ConfigureAwait(false);
        });
    }

    public void OnMainWindowVisibilityChanged(bool isVisible)
    {
        UpdateDiscoveryEnvironment(isVisible);
        if (isVisible)
        {
            _ = _engine.Discovery.RunDiscoveryLadderAsync(includeSlash24Probe: false);
            _ = CheckUpdatesIfDueAsync(manualForce: false);
            RefreshContactsAndRecents();
            RefreshAudioDeviceLists();
        }
    }

    public void UpdateDiscoveryEnvironment(bool isUiVisible)
    {
        _engine.Discovery.UpdateEnvironment(
            _storage.Settings.BatteryMode,
            _storage.Settings.AdapterPreference,
            isUiVisible,
            WindowsSystemIntegration.IsBatterySaverActive(),
            _storage.GetAllKnownOfflineIps());
    }

    public void RefreshAudioDeviceLists()
    {
        var inputs = _audioEngine.EnumerateCaptureDevices();
        var outputs = _audioEngine.EnumerateRenderDevices();

        _dispatcher.BeginInvoke(() =>
        {
            InputDevices.Clear();
            foreach (var d in inputs) InputDevices.Add(d);

            OutputDevices.Clear();
            foreach (var d in outputs) OutputDevices.Add(d);
        });
    }

    public void RefreshSystemDiagnostics()
    {
        _ = Task.Run(() =>
        {
            var status = FirewallAndPermissionsHelper.InspectSystemHealth(_powerLogger);
            _dispatcher.BeginInvoke(() => DiagnosticsStatus = status);
        });
    }

    public async Task<bool> FixFirewallAsync()
    {
        var ok = await FirewallAndPermissionsHelper.AddFirewallRulesElevatedAsync(_powerLogger).ConfigureAwait(false);
        RefreshSystemDiagnostics();
        return ok;
    }

    public async Task CheckUpdatesIfDueAsync(bool manualForce)
    {
        var update = await UpdateChecker.CheckIfDueAsync(_storage, manualForce).ConfigureAwait(false);
        await _dispatcher.InvokeAsync(() =>
        {
            if (update is not null)
            {
                AvailableUpdate = update;
            }
            else if (manualForce)
            {
                AudioBannerMessage = $"HomeLine {AppVersionText} is up to date.";
            }
        });
    }

    public void DismissUpdateBanner()
    {
        if (AvailableUpdate is not null)
        {
            _storage.UpdateSettings(s => s.DismissedUpdateVersion = AvailableUpdate.VersionName);
            AvailableUpdate = null;
        }
    }

    public void ApplySettingsAndSync(Action<HomeLineSettingsData> mutate)
    {
        _storage.UpdateSettings(mutate);
        _engine.UpdateIdentity(_storage.Settings.DisplayName, _storage.Settings.AvatarColor);
        _audioEngine.ConfigureDevices(
            _storage.Settings.PreferredInputDeviceId,
            _storage.Settings.PreferredOutputDeviceId,
            _storage.Settings.EchoReductionEnabled);
        UpdateDiscoveryEnvironment(isUiVisible: true);
        WindowsSystemIntegration.SetStartAtLogin(_storage.Settings.StartAtLogin, _powerLogger);
        TrayBadgeChanged?.Invoke(OnlineCount, _storage.Settings.DndEnabled);
        OnPropertyChanged(nameof(Storage));
    }

    public void SetPerCallOutputDevice(string? deviceId)
    {
        _audioEngine.ConfigureDevices(
            _storage.Settings.PreferredInputDeviceId,
            deviceId,
            _storage.Settings.EchoReductionEnabled,
            perCallOverride: true);
    }

    public void ToggleMicTest()
    {
        if (IsMicTesting)
        {
            _audioEngine.StopMicTest();
            IsMicTesting = false;
            TestMicLevel = 0;
        }
        else
        {
            IsMicTesting = _audioEngine.StartMicTest();
        }
    }

    public void StopMicTest()
    {
        if (IsMicTesting)
        {
            _audioEngine.StopMicTest();
            IsMicTesting = false;
            TestMicLevel = 0;
        }
    }

    public void PlaySpeakerTestBeep() => _tonePlayer.PlaySpeakerTestBeep(_storage.Settings.PreferredOutputDeviceId);

    public void PreviewRingtone()
    {
        _tonePlayer.StartIncomingRingtone(
            _storage.Settings.RingtonePath,
            _storage.Settings.RingtoneVolume,
            _storage.Settings.PreferredOutputDeviceId,
            _storage.Settings.RingtoneOnDefaultAndSelectedDevice);

        _ = Task.Delay(3_000).ContinueWith(_ => _tonePlayer.StopAll());
    }

    public async Task CallContactOrPeerAsync(string uuid, string name, string? ip, ushort port)
    {
        var online = _engine.Discovery.GetPeer(uuid);
        var targetIp = online?.Ip ?? ip;
        var targetPort = online?.Port ?? (port > 0 ? port : ProtocolConstants.TcpSignalingPort);
        var v2 = online is null || online.ProtocolVersion >= 2;

        if (string.IsNullOrWhiteSpace(targetIp))
        {
            AudioBannerMessage = $"{name} is not currently reachable on local WiFi.";
            return;
        }

        await _engine.StartCallAsync(uuid, name, targetIp, targetPort, v2).ConfigureAwait(false);
    }

    public async Task<bool> AddManualOrQrPeerAsync(string rawPayload)
    {
        var parsed = PeerQrCodec.ParsePayload(rawPayload);
        if (parsed is null)
        {
            return false;
        }

        var peer = await _engine.Discovery.ProbeManualPeerAsync(parsed).ConfigureAwait(false);
        return peer is not null;
    }

    public void RefreshContactsAndRecents()
    {
        _dispatcher.BeginInvoke(() =>
        {
            RefreshContacts();
            RefreshRecents();
            RefreshDebugLists();
        });
    }

    private void RefreshContacts()
    {
        var peers = _engine.Discovery.SnapshotPeers().ToDictionary(static p => p.Uuid, StringComparer.Ordinal);
        OnlineCount = peers.Count;
        TrayBadgeChanged?.Invoke(OnlineCount, _storage.Settings.DndEnabled);

        var combinedUuids = new HashSet<string>(peers.Keys, StringComparer.Ordinal);
        foreach (var c in _storage.Contacts) combinedUuids.Add(c.Uuid);

        var rows = new List<ContactRowItem>();
        var filter = ContactSearch.Trim();

        foreach (var uuid in combinedUuids)
        {
            peers.TryGetValue(uuid, out var online);
            var saved = _storage.Contacts.FirstOrDefault(c => string.Equals(c.Uuid, uuid, StringComparison.Ordinal));
            var displayName = !string.IsNullOrWhiteSpace(saved?.Nickname)
                ? saved!.Nickname!
                : (online?.Name ?? saved?.DisplayName ?? "HomeLine User");

            if (!string.IsNullOrEmpty(filter) &&
                !displayName.Contains(filter, StringComparison.OrdinalIgnoreCase))
            {
                continue;
            }

            var isOnline = online is not null;
            var firstChar = char.ToUpperInvariant(displayName.FirstOrDefault('#'));
            var letter = char.IsLetter(firstChar) ? firstChar.ToString() : "#";
            var section = isOnline ? "Online" : letter;
            var color = online?.AvatarColor ?? saved?.AvatarColor ?? ProtocolConstants.DefaultAvatarColor(uuid);
            var bars = isOnline ? _engine.LinkQualityTracker.GetBars(uuid) : 0;

            rows.Add(new ContactRowItem(
                uuid,
                displayName,
                color,
                isOnline,
                saved?.IsFavorite == true,
                saved?.IsBlocked == true,
                saved?.IsMuted == true,
                bars,
                online?.Ip ?? saved?.LastKnownIp,
                online?.Port ?? saved?.LastKnownPort ?? ProtocolConstants.TcpSignalingPort,
                section));
        }

        var ordered = rows
            .OrderByDescending(static r => r.IsOnline)
            .ThenByDescending(static r => r.IsFavorite)
            .ThenBy(static r => r.DisplayName, StringComparer.OrdinalIgnoreCase)
            .ToList();

        GroupedContacts.Clear();
        foreach (var r in ordered) GroupedContacts.Add(r);

        OnlineConferenceCandidates.Clear();
        var activeUuids = ConferenceParticipants.Select(static c => c.Uuid).ToHashSet(StringComparer.Ordinal);
        foreach (var r in ordered.Where(r => r.IsOnline && !r.IsBlocked && !activeUuids.Contains(r.Uuid)))
        {
            OnlineConferenceCandidates.Add(r);
        }
    }

    private void RefreshRecents()
    {
        var peers = _engine.Discovery.SnapshotPeers().ToDictionary(static p => p.Uuid, StringComparer.Ordinal);
        Recents.Clear();

        foreach (var entry in _storage.History)
        {
            if (MissedOnlyFilter && entry.Direction != CallDirection.Missed)
            {
                continue;
            }

            var isMissed = entry.Direction == CallDirection.Missed;
            var isOnline = peers.TryGetValue(entry.PeerUuid, out var online);
            var bars = isOnline ? _engine.LinkQualityTracker.GetBars(entry.PeerUuid) : 0;
            var dirLabel = entry.WasConference
                ? "Group Call"
                : entry.Direction switch
                {
                    CallDirection.Incoming => "Incoming",
                    CallDirection.Outgoing => "Outgoing",
                    CallDirection.Missed => "Missed",
                    _ => "Call"
                };

            var dt = DateTimeOffset.FromUnixTimeMilliseconds(entry.TimestampMs).ToLocalTime();
            var timeStr = dt.Date == DateTime.Today ? dt.ToString("HH:mm") : dt.ToString("MMM d, HH:mm");
            var durStr = entry.DurationSeconds > 0
                ? TimeSpan.FromSeconds(entry.DurationSeconds).ToString(@"mm\:ss")
                : "";

            var color = online?.AvatarColor
                        ?? _storage.Contacts.FirstOrDefault(c => c.Uuid == entry.PeerUuid)?.AvatarColor
                        ?? ProtocolConstants.DefaultAvatarColor(entry.PeerUuid);

            Recents.Add(new HistoryRowItem(
                entry.Id,
                entry.PeerUuid,
                _storage.ResolveContactDisplayName(entry.PeerUuid, entry.PeerName),
                online?.Ip ?? entry.PeerIp,
                online?.Port ?? entry.PeerPort,
                entry.Direction,
                dirLabel,
                timeStr,
                durStr,
                isMissed,
                isOnline,
                bars,
                color));
        }
    }

    private void RefreshDebugLists()
    {
        DebugPeers.Clear();
        foreach (var p in _engine.Discovery.SnapshotPeers()) DebugPeers.Add(p);

        DebugAdapters.Clear();
        foreach (var a in WindowsNetworkHelper.EnumerateActiveIPv4Adapters()) DebugAdapters.Add(a);

        RecentLogs.Clear();
        foreach (var l in _logProvider.GetRecentLines().Reverse()) RecentLogs.Add(l);
    }

    private void WireEvents()
    {
        _engine.Discovery.PeersChanged += peers =>
        {
            foreach (var p in peers)
            {
                _storage.AddOrUpdateContactFromDiscovery(p);
            }
            RefreshContactsAndRecents();
        };

        _engine.Discovery.PeerIdentityUpdated += (uuid, name, color) =>
        {
            _storage.MutateContact(uuid, c =>
            {
                c.DisplayName = name;
                if (color is not null) c.AvatarColor = color;
            });
            RefreshContactsAndRecents();
        };

        _engine.CallLogged += record =>
        {
            _storage.AddHistoryEntry(record);
            RefreshContactsAndRecents();
        };

        _engine.FirewallBlockedDetected += () =>
        {
            _dispatcher.BeginInvoke(() =>
            {
                RefreshSystemDiagnostics();
                AudioBannerMessage = "Windows Firewall is blocking incoming audio. Allow HomeLine in Firewall or keep call relayed.";
            });
        };

        _engine.RecordingRequestedByUserOrEngine += on =>
        {
            if (on)
            {
                _recorder.StartRecording(ActivePeerName);
            }
            else
            {
                _recorder.StopRecording();
            }
        };

        _audioEngine.RecordingMixProduced += (local, remote) =>
        {
            _recorder.AppendMixFrame(local, remote);
        };

        _audioEngine.AudioWarningRaised += msg => _dispatcher.BeginInvoke(() => AudioBannerMessage = msg);
        _audioEngine.AudioErrorRaised += msg => _dispatcher.BeginInvoke(() => AudioBannerMessage = msg);
        _audioEngine.DevicesChanged += RefreshAudioDeviceLists;

        _toastNotifier.CallActionRequested += action =>
        {
            _dispatcher.BeginInvoke(() =>
            {
                if (string.Equals(action, "accept", StringComparison.OrdinalIgnoreCase))
                {
                    _ = _engine.AcceptIncomingAsync();
                }
                else if (string.Equals(action, "decline", StringComparison.OrdinalIgnoreCase))
                {
                    _engine.DeclineIncoming();
                }
                else
                {
                    IncomingCallStarted?.Invoke(CallState);
                }
            });
        };

        _engine.CallStateChanged += snap =>
        {
            _dispatcher.BeginInvoke(() => HandleCallStateTransition(snap));
        };
    }

    private void HandleCallStateTransition(CallStateSnapshot next)
    {
        var prevStage = _callState.Stage;
        CallState = next;

        ConferenceParticipants.Clear();
        if (next.ConferenceMembers.Count > 0)
        {
            foreach (var m in next.ConferenceMembers)
            {
                var isSelf = string.Equals(m.Uuid, _storage.Settings.DeviceUuid, StringComparison.Ordinal);
                var bars = isSelf ? 4 : _engine.LinkQualityTracker.GetBars(m.Uuid);
                ConferenceParticipants.Add(new ConfParticipantRow(m.Uuid, m.Name, bars, next.IsConferenceHost && !isSelf));
            }
        }

        if (next.Stage == CallUiStage.Incoming && prevStage != CallUiStage.Incoming)
        {
            StopMicTest();
            var mutedContact = next.PendingLeg is not null && _storage.IsMutedContact(next.PendingLeg.PeerUuid);
            if (_storage.Settings.RingtoneEnabled && !mutedContact)
            {
                _tonePlayer.StartIncomingRingtone(
                    _storage.Settings.RingtonePath,
                    _storage.Settings.RingtoneVolume,
                    _storage.Settings.PreferredOutputDeviceId,
                    _storage.Settings.RingtoneOnDefaultAndSelectedDevice);
            }

            if (next.PendingLeg is not null)
            {
                _toastNotifier.ShowIncomingCallToast(next.PendingLeg.PeerName, next.PendingLeg.CallId);
            }
            IncomingCallStarted?.Invoke(next);
        }
        else if (next.Stage != CallUiStage.Incoming && prevStage == CallUiStage.Incoming)
        {
            _tonePlayer.StopAll();
            _toastNotifier.DismissIncomingCallToast();
            IncomingCallDismissed?.Invoke();
        }

        if (next.Stage == CallUiStage.Outgoing && prevStage != CallUiStage.Outgoing)
        {
            StopMicTest();
            _tonePlayer.StartOutgoingRingback(_storage.Settings.PreferredOutputDeviceId);
        }
        else if (next.Stage != CallUiStage.Outgoing && prevStage == CallUiStage.Outgoing)
        {
            _tonePlayer.StopAll();
        }

        if (next.Stage == CallUiStage.Connected && prevStage != CallUiStage.Connected)
        {
            StopMicTest();
            _tonePlayer.StopAll();
            _toastNotifier.DismissIncomingCallToast();
            WindowsSystemIntegration.BeginActiveCallPowerAndTiming(_powerLogger);
            _ = Task.Run(() => _audioEngine.StartCallAudio());
        }
        else if (next.Stage != CallUiStage.Connected && prevStage == CallUiStage.Connected)
        {
            _recorder.StopRecording();
            _audioEngine.StopCallAudio();
            WindowsSystemIntegration.EndActiveCallPowerAndTiming();
            IsAddCallPickerVisible = false;
            RefreshContactsAndRecents();
        }

        CallStateChangedForWindows?.Invoke(next);
    }

    private void OnUiTick()
    {
        if (IsMicTesting)
        {
            TestMicLevel = _audioEngine.LiveMicLevel;
        }

        if (CallState.Stage == CallUiStage.Connected && CallState.ConnectedSinceMs > 0)
        {
            var elapsed = TimeSpan.FromMilliseconds(Math.Max(0, Environment.TickCount64 - CallState.ConnectedSinceMs));
            CallDurationText = elapsed.TotalHours >= 1 ? elapsed.ToString(@"hh\:mm\:ss") : elapsed.ToString(@"mm\:ss");
            // Pull live audio stats onto UI cleanly every 500ms
            CallState = _engine.SnapshotState();
        }
        else if (CallDurationText != "00:00")
        {
            CallDurationText = "00:00";
        }
    }

    private void HandlePowerModeChanged(object sender, PowerModeChangedEventArgs e)
    {
        if (e.Mode == PowerModes.Suspend)
        {
            _engine.Discovery.OnSystemSuspend();
        }
        else if (e.Mode == PowerModes.Resume)
        {
            _engine.Discovery.OnSystemResume();
            RefreshSystemDiagnostics();
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        SystemEvents.PowerModeChanged -= HandlePowerModeChanged;
        _uiTickTimer.Stop();
        _recorder.Dispose();
        _tonePlayer.Dispose();
        _toastNotifier.Dispose();
        _audioEngine.Dispose();
        _engine.Dispose();
        WindowsSystemIntegration.EndActiveCallPowerAndTiming();
    }
}
