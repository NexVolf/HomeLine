using System.ComponentModel;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Data;
using System.Windows.Input;
using System.Windows.Media;
using HomeLine.App.Audio;
using HomeLine.App.Infrastructure;
using HomeLine.App.ViewModels;
using HomeLine.Protocol;
using Microsoft.Win32;

namespace HomeLine.App.Views;

public partial class MainWindow : Window
{
    private readonly MainController _controller;
    private readonly Action _onMinimizeToWidget;
    private readonly System.Windows.Threading.DispatcherTimer _micUiTimer;
    private bool _loadingSettingsUi;
    private bool _allowClose;

    public MainWindow(MainController controller, Action onMinimizeToWidget)
    {
        InitializeComponent();
        _controller = controller;
        _onMinimizeToWidget = onMinimizeToWidget;

        RecentsList.ItemsSource = _controller.Recents;
        ConfMembersList.ItemsSource = _controller.ConferenceParticipants;
        AddCallCandidatesList.ItemsSource = _controller.OnlineConferenceCandidates;
        InCallOutputList.ItemsSource = _controller.OutputDevices;
        InputDeviceCombo.ItemsSource = _controller.InputDevices;
        OutputDeviceCombo.ItemsSource = _controller.OutputDevices;

        BatteryModeCombo.ItemsSource = Enum.GetValues<BatteryMode>();
        AdapterPrefCombo.ItemsSource = Enum.GetValues<AdapterPreferenceMode>();

        // Configure grouped sticky section Contacts view
        var contactsView = CollectionViewSource.GetDefaultView(_controller.GroupedContacts);
        contactsView.GroupDescriptions.Clear();
        contactsView.GroupDescriptions.Add(new PropertyGroupDescription(nameof(ContactRowItem.SectionHeader)));
        ContactsList.ItemsSource = contactsView;

        BuildAvatarColorSwatches();
        SyncSettingsToUi();

        _controller.PropertyChanged += Controller_PropertyChanged;
        _controller.CallStateChangedForWindows += _ => SyncCallOverlay();

        _micUiTimer = new System.Windows.Threading.DispatcherTimer
        {
            Interval = TimeSpan.FromMilliseconds(150)
        };
        _micUiTimer.Tick += (_, _) =>
        {
            SettingsMicBar.Value = _controller.TestMicLevel;
            SettingsMicTestBtn.Content = _controller.IsMicTesting ? "Stop Mic Test" : "Test Microphone";
        };
        _micUiTimer.Start();

        Activated += (_, _) => _controller.OnMainWindowVisibilityChanged(true);
        IsVisibleChanged += (_, _) => _controller.OnMainWindowVisibilityChanged(IsVisible);

        UpdateTabStyles();
        SyncBannersAndHeader();
        SyncCallOverlay();
    }

    public void PrepareForAppQuit() => _allowClose = true;

    private void Window_Closing(object? sender, CancelEventArgs e)
    {
        _controller.StopMicTest();
        if (!_allowClose)
        {
            e.Cancel = true;
            Hide();
            _controller.OnMainWindowVisibilityChanged(false);
        }
    }

    private void Window_PreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.D && Keyboard.Modifiers == (ModifierKeys.Control | ModifierKeys.Shift))
        {
            new DebugWindow(_controller).Show();
            e.Handled = true;
        }
    }

    private void Controller_PropertyChanged(object? sender, PropertyChangedEventArgs e)
    {
        SyncBannersAndHeader();
        if (e.PropertyName == nameof(MainController.CallState) || e.PropertyName == nameof(MainController.CallDurationText))
        {
            SyncCallOverlay();
        }
    }

    private void SyncBannersAndHeader()
    {
        if (_controller.AvailableUpdate is { } upd)
        {
            UpdateBanner.Visibility = Visibility.Visible;
            UpdateBannerText.Text = $"Version {upd.VersionName} available";
        }
        else
        {
            UpdateBanner.Visibility = Visibility.Collapsed;
        }

        var diag = _controller.DiagnosticsStatus;
        FirewallAlertBanner.Visibility = (!diag.FirewallRulesPresent || _controller.CallState.FirewallBlockedHint)
            ? Visibility.Visible
            : Visibility.Collapsed;
        MicAlertBanner.Visibility = !diag.MicrophonePrivacyAllowed ? Visibility.Visible : Visibility.Collapsed;

        if (!string.IsNullOrEmpty(_controller.AudioBannerMessage))
        {
            SoftAudioBanner.Visibility = Visibility.Visible;
            SoftAudioBannerText.Text = _controller.AudioBannerMessage;
        }
        else
        {
            SoftAudioBanner.Visibility = Visibility.Collapsed;
        }

        if (_controller.Storage.Settings.DndEnabled)
        {
            HeaderOnlineDot.Fill = new SolidColorBrush(Color.FromRgb(255, 59, 48));
            HeaderStatusText.Text = $"Do Not Disturb · {_controller.OnlineCount} online";
        }
        else
        {
            HeaderOnlineDot.Fill = new SolidColorBrush(Color.FromRgb(40, 205, 65));
            HeaderStatusText.Text = $"{_controller.OnlineCount} online on WiFi";
        }
    }

    private void SyncCallOverlay()
    {
        var snap = _controller.CallState;
        var showCall = snap.Stage is CallUiStage.Outgoing or CallUiStage.Connected or CallUiStage.Ended;
        CallOverlayView.Visibility = showCall ? Visibility.Visible : Visibility.Collapsed;
        TabsHeaderBorder.Visibility = showCall ? Visibility.Collapsed : Visibility.Visible;

        if (!showCall) return;

        CallHeroAvatar.DisplayName = _controller.ActivePeerName;
        CallHeroAvatar.HexColor = ProtocolConstants.DefaultAvatarColor(snap.ActiveLeg?.PeerUuid ?? snap.PendingLeg?.PeerUuid ?? "");
        CallHeroName.Text = _controller.ActivePeerName;
        CallHeroSubtitle.Text = _controller.ActivePeerSubtitle;

        CallWaitingBanner.Visibility = snap.WaitingLeg is not null ? Visibility.Visible : Visibility.Collapsed;
        CallWaitingText.Text = $"{snap.WaitingLeg?.PeerName} is calling";

        HeldBanner.Visibility = snap.HeldLeg is not null ? Visibility.Visible : Visibility.Collapsed;
        HeldBannerText.Text = $"{snap.HeldLeg?.PeerName} on Hold";

        RecordingPill.Visibility = (snap.IsLocalRecording || snap.IsRemoteRecording) ? Visibility.Visible : Visibility.Collapsed;

        var q = snap.AudioStats.Quality;
        QualityPillText.Text = q.ToString();
        QualityPill.Background = q == CallQuality.Poor
            ? new SolidColorBrush(Color.FromRgb(255, 236, 235))
            : new SolidColorBrush(Color.FromRgb(233, 249, 236));
        QualityPillText.Foreground = q == CallQuality.Poor
            ? new SolidColorBrush(Color.FromRgb(255, 59, 48))
            : new SolidColorBrush(Color.FromRgb(34, 181, 56));

        CallMuteIcon.Text = snap.IsMuted ? "Muted" : "Mic On";
        CallMuteBtn.Background = snap.IsMuted
            ? new SolidColorBrush(Color.FromRgb(255, 236, 235))
            : (Brush)FindResource("SurfaceGroupBrush");

        CallRecordText.Text = snap.IsLocalRecording ? "Stop Rec" : "Record";
        CallRecordBtn.Background = snap.IsLocalRecording
            ? new SolidColorBrush(Color.FromRgb(255, 236, 235))
            : (Brush)FindResource("SurfaceGroupBrush");

        CallHoldText.Text = snap.IsLocalHold ? "Resume" : "Hold";
        CallHoldBtn.Background = snap.IsLocalHold
            ? new SolidColorBrush(Color.FromRgb(233, 249, 236))
            : (Brush)FindResource("SurfaceGroupBrush");

        var hasConf = _controller.HasConference;
        if (OutputPickerBox.Visibility != Visibility.Visible && AddCallPickerBox.Visibility != Visibility.Visible)
        {
            ConfMembersBox.Visibility = hasConf ? Visibility.Visible : Visibility.Collapsed;
        }
    }

    private void UpdateTabStyles()
    {
        var idx = _controller.SelectedTabIndex;
        RecentsView.Visibility = idx == 0 ? Visibility.Visible : Visibility.Collapsed;
        ContactsView.Visibility = idx == 1 ? Visibility.Visible : Visibility.Collapsed;
        SettingsView.Visibility = idx == 2 ? Visibility.Visible : Visibility.Collapsed;

        StyleTab(TabRecentsBtn, idx == 0);
        StyleTab(TabContactsBtn, idx == 1);
        StyleTab(TabSettingsBtn, idx == 2);

        FilterAllBtn.FontWeight = !_controller.MissedOnlyFilter ? FontWeights.Bold : FontWeights.Normal;
        FilterMissedBtn.FontWeight = _controller.MissedOnlyFilter ? FontWeights.Bold : FontWeights.Normal;
    }

    private static void StyleTab(Button btn, bool active)
    {
        btn.Background = active ? Brushes.White : Brushes.Transparent;
        btn.FontWeight = active ? FontWeights.SemiBold : FontWeights.Normal;
        btn.Foreground = active ? Brushes.Black : new SolidColorBrush(Color.FromRgb(110, 110, 115));
    }

    private void BuildAvatarColorSwatches()
    {
        ColorSwatchesPanel.Children.Clear();
        foreach (var hex in ProtocolConstants.AvatarPalette)
        {
            var col = (Color)ColorConverter.ConvertFromString(hex);
            var btn = new Button
            {
                Width = 28,
                Height = 28,
                Margin = new Thickness(0, 0, 8, 0),
                Background = new SolidColorBrush(col),
                BorderThickness = new Thickness(2),
                BorderBrush = string.Equals(_controller.Storage.Settings.AvatarColor, hex, StringComparison.OrdinalIgnoreCase)
                    ? new SolidColorBrush(Color.FromRgb(40, 205, 65))
                    : Brushes.White,
                Tag = hex
            };
            btn.Click += (_, _) =>
            {
                _controller.ApplySettingsAndSync(s => s.AvatarColor = hex);
                BuildAvatarColorSwatches();
            };
            ColorSwatchesPanel.Children.Add(btn);
        }
    }

    public void SyncSettingsToUi()
    {
        _loadingSettingsUi = true;
        try
        {
            var s = _controller.Storage.Settings;
            SettingsNameBox.Text = s.DisplayName;
            DndCheck.IsChecked = s.DndEnabled;
            SlideToAnswerCheck.IsChecked = s.SlideToAnswerPopup;
            RingtoneEnabledCheck.IsChecked = s.RingtoneEnabled;
            RingtoneBothCheck.IsChecked = s.RingtoneOnDefaultAndSelectedDevice;
            RingtoneFileLabel.Text = s.RingtoneTitle;
            RingtoneVolumeSlider.Value = s.RingtoneVolume;
            EchoReductionCheck.IsChecked = s.EchoReductionEnabled;
            BatteryModeCombo.SelectedItem = s.BatteryMode;
            AdapterPrefCombo.SelectedItem = s.AdapterPreference;
            StartAtLoginCheck.IsChecked = s.StartAtLogin;
            InputDeviceCombo.SelectedValue = s.PreferredInputDeviceId;
            OutputDeviceCombo.SelectedValue = s.PreferredOutputDeviceId;
            VersionAboutText.Text = $"HomeLine {_controller.AppVersionText}";
        }
        finally
        {
            _loadingSettingsUi = false;
        }
    }

    private void TabRecents_Click(object sender, RoutedEventArgs e) { _controller.SelectedTabIndex = 0; UpdateTabStyles(); }
    private void TabContacts_Click(object sender, RoutedEventArgs e) { _controller.SelectedTabIndex = 1; UpdateTabStyles(); }
    private void TabSettings_Click(object sender, RoutedEventArgs e) { _controller.SelectedTabIndex = 2; UpdateTabStyles(); SyncSettingsToUi(); }

    private void FilterAll_Click(object sender, RoutedEventArgs e) { _controller.MissedOnlyFilter = false; UpdateTabStyles(); }
    private void FilterMissed_Click(object sender, RoutedEventArgs e) { _controller.MissedOnlyFilter = true; UpdateTabStyles(); }
    private void ClearHistory_Click(object sender, RoutedEventArgs e) { _controller.Storage.ClearHistory(); _controller.RefreshContactsAndRecents(); }

    private async void RecentCallBack_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: HistoryRowItem row })
        {
            await _controller.CallContactOrPeerAsync(row.PeerUuid, row.PeerName, row.PeerIp, row.PeerPort);
        }
    }

    private async void RecentsList_MouseDoubleClick(object sender, MouseButtonEventArgs e)
    {
        if (RecentsList.SelectedItem is HistoryRowItem row)
        {
            await _controller.CallContactOrPeerAsync(row.PeerUuid, row.PeerName, row.PeerIp, row.PeerPort);
        }
    }

    private void RecentDelete_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: HistoryRowItem row })
        {
            _controller.Storage.DeleteHistoryEntry(row.Id);
            _controller.RefreshContactsAndRecents();
        }
    }

    private void SearchContactsBox_TextChanged(object sender, TextChangedEventArgs e)
    {
        _controller.ContactSearch = SearchContactsBox.Text;
    }

    private async void ScanPeers_Click(object sender, RoutedEventArgs e)
    {
        await _controller.Engine.Discovery.RunDiscoveryLadderAsync(includeSlash24Probe: true);
    }

    private void OpenContactCard_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: ContactRowItem row })
        {
            new ContactCardWindow(_controller, row) { Owner = this }.ShowDialog();
        }
    }

    private async void CallContact_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: ContactRowItem row })
        {
            await _controller.CallContactOrPeerAsync(row.Uuid, row.DisplayName, row.LastKnownIp, row.LastKnownPort);
        }
    }

    private void SaveDisplayName_Click(object sender, RoutedEventArgs e)
    {
        var txt = SettingsNameBox.Text.Trim();
        if (!string.IsNullOrEmpty(txt))
        {
            _controller.ApplySettingsAndSync(s =>
            {
                s.DisplayName = txt;
                s.HasCustomName = true;
            });
        }
    }

    private void SettingsCheck_Changed(object sender, RoutedEventArgs e)
    {
        if (_loadingSettingsUi) return;
        _controller.ApplySettingsAndSync(s =>
        {
            s.DndEnabled = DndCheck.IsChecked == true;
            s.SlideToAnswerPopup = SlideToAnswerCheck.IsChecked == true;
            s.RingtoneEnabled = RingtoneEnabledCheck.IsChecked == true;
            s.RingtoneOnDefaultAndSelectedDevice = RingtoneBothCheck.IsChecked == true;
            s.EchoReductionEnabled = EchoReductionCheck.IsChecked == true;
            s.StartAtLogin = StartAtLoginCheck.IsChecked == true;
        });
    }

    private void PolicyCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loadingSettingsUi) return;
        _controller.ApplySettingsAndSync(s =>
        {
            if (BatteryModeCombo.SelectedItem is BatteryMode bm) s.BatteryMode = bm;
            if (AdapterPrefCombo.SelectedItem is AdapterPreferenceMode ap) s.AdapterPreference = ap;
        });
    }

    private void DeviceCombo_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (_loadingSettingsUi) return;
        _controller.ApplySettingsAndSync(s =>
        {
            s.PreferredInputDeviceId = InputDeviceCombo.SelectedValue as string;
            s.PreferredOutputDeviceId = OutputDeviceCombo.SelectedValue as string;
        });
    }

    private void RingtoneVolumeSlider_ValueChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
    {
        if (_loadingSettingsUi) return;
        _controller.ApplySettingsAndSync(s => s.RingtoneVolume = (float)e.NewValue);
    }

    private void PickRingtone_Click(object sender, RoutedEventArgs e)
    {
        var dlg = new OpenFileDialog
        {
            Filter = "Audio Files (*.wav;*.mp3;*.m4a)|*.wav;*.mp3;*.m4a|All Files (*.*)|*.*",
            Title = "Choose Custom Ringtone"
        };
        if (dlg.ShowDialog() == true)
        {
            _controller.ApplySettingsAndSync(s =>
            {
                s.RingtonePath = dlg.FileName;
                s.RingtoneTitle = System.IO.Path.GetFileNameWithoutExtension(dlg.FileName);
            });
            SyncSettingsToUi();
        }
    }

    private void PreviewRingtone_Click(object sender, RoutedEventArgs e) => _controller.PreviewRingtone();
    private void SettingsMicTest_Click(object sender, RoutedEventArgs e) => _controller.ToggleMicTest();
    private void SettingsSpeakerTest_Click(object sender, RoutedEventArgs e) => _controller.PlaySpeakerTestBeep();

    private void UpdateBannerDownload_Click(object sender, RoutedEventArgs e)
    {
        if (_controller.AvailableUpdate is { } upd) UpdateChecker.OpenDownloadUrl(upd.DownloadUrl);
    }

    private void UpdateBannerDismiss_Click(object sender, RoutedEventArgs e) => _controller.DismissUpdateBanner();
    private async void FixFirewallQuick_Click(object sender, RoutedEventArgs e) => await _controller.FixFirewallAsync();
    private void OpenMicPrivacyQuick_Click(object sender, RoutedEventArgs e) => FirewallAndPermissionsHelper.OpenWindowsMicrophonePrivacySettings();
    private void DismissSoftAudioBanner_Click(object sender, RoutedEventArgs e) => _controller.AudioBannerMessage = null;

    private void OpenRecordings_Click(object sender, RoutedEventArgs e) => new RecordingsWindow(_controller) { Owner = this }.Show();
    private void OpenFixConnection_Click(object sender, RoutedEventArgs e) => new FixConnectionWindow(_controller) { Owner = this }.Show();
    private void OpenDebugWindow_Click(object sender, RoutedEventArgs e) => new DebugWindow(_controller).Show();
    private async void CheckUpdatesManual_Click(object sender, RoutedEventArgs e) => await _controller.CheckUpdatesIfDueAsync(manualForce: true);

    // Call controls
    private void CallMute_Click(object sender, RoutedEventArgs e) => _controller.Engine.ToggleMute();
    private void CallRecord_Click(object sender, RoutedEventArgs e) => _controller.Engine.SetLocalRecording(!_controller.CallState.IsLocalRecording);
    private void CallHold_Click(object sender, RoutedEventArgs e) => _controller.Engine.ToggleHold();
    private void CallEnd_Click(object sender, RoutedEventArgs e) => _controller.Engine.EndCurrentCall();
    private void SwapHeld_Click(object sender, RoutedEventArgs e) => _controller.Engine.SwapHeldAndActive();
    private void MergeHeld_Click(object sender, RoutedEventArgs e) => _controller.Engine.MergeHeldIntoConference();
    private void WaitDecline_Click(object sender, RoutedEventArgs e) => _controller.Engine.DeclineWaiting();
    private async void WaitHoldAccept_Click(object sender, RoutedEventArgs e) => await _controller.Engine.AcceptWaitingHoldCurrentAsync();
    private async void WaitEndAccept_Click(object sender, RoutedEventArgs e) => await _controller.Engine.AcceptWaitingEndCurrentAsync();

    private void CallAdd_Click(object sender, RoutedEventArgs e)
    {
        OutputPickerBox.Visibility = Visibility.Collapsed;
        AddCallPickerBox.Visibility = AddCallPickerBox.Visibility == Visibility.Visible ? Visibility.Collapsed : Visibility.Visible;
        ConfMembersBox.Visibility = AddCallPickerBox.Visibility == Visibility.Visible || !_controller.HasConference
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private void CallOutput_Click(object sender, RoutedEventArgs e)
    {
        AddCallPickerBox.Visibility = Visibility.Collapsed;
        OutputPickerBox.Visibility = OutputPickerBox.Visibility == Visibility.Visible ? Visibility.Collapsed : Visibility.Visible;
        ConfMembersBox.Visibility = OutputPickerBox.Visibility == Visibility.Visible || !_controller.HasConference
            ? Visibility.Collapsed
            : Visibility.Visible;
    }

    private void CloseSubPickers_Click(object sender, RoutedEventArgs e)
    {
        AddCallPickerBox.Visibility = Visibility.Collapsed;
        OutputPickerBox.Visibility = Visibility.Collapsed;
        ConfMembersBox.Visibility = _controller.HasConference ? Visibility.Visible : Visibility.Collapsed;
    }

    private async void AddParticipantPick_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: ContactRowItem peer })
        {
            await _controller.Engine.AddConferenceParticipantAsync(
                peer.Uuid,
                peer.DisplayName,
                peer.LastKnownIp ?? "",
                peer.LastKnownPort);
            CloseSubPickers_Click(sender, e);
        }
    }

    private void InCallOutputList_SelectionChanged(object sender, SelectionChangedEventArgs e)
    {
        if (InCallOutputList.SelectedItem is AudioEndpointInfo dev)
        {
            _controller.SetPerCallOutputDevice(dev.Id);
            CloseSubPickers_Click(sender, e);
        }
    }

    private void RemoveConfMember_Click(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { DataContext: ConfParticipantRow row })
        {
            _controller.Engine.RemoveConferenceParticipant(row.Uuid);
        }
    }

    private void MinimizeWidget_Click(object sender, RoutedEventArgs e)
    {
        Hide();
        _onMinimizeToWidget();
    }
}
