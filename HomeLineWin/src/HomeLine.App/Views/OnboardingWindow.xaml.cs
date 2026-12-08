using System.Windows;
using System.Windows.Threading;
using HomeLine.App.Infrastructure;
using HomeLine.App.ViewModels;

namespace HomeLine.App.Views;

public partial class OnboardingWindow : Window
{
    private readonly MainController _controller;
    private readonly DispatcherTimer _pollTimer;
    private int _step = 1;

    public OnboardingWindow(MainController controller)
    {
        InitializeComponent();
        _controller = controller;
        NameInputBox.Text = controller.Storage.Settings.DisplayName;
        StartAtLoginCheck.IsChecked = controller.Storage.Settings.StartAtLogin;

        _pollTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(150) };
        _pollTimer.Tick += (_, _) => UpdateLiveReadouts();
        _pollTimer.Start();

        Closed += (_, _) =>
        {
            _pollTimer.Stop();
            _controller.StopMicTest();
        };

        UpdateStepUi();
    }

    private void UpdateStepUi()
    {
        Step1Panel.Visibility = _step == 1 ? Visibility.Visible : Visibility.Collapsed;
        Step2Panel.Visibility = _step == 2 ? Visibility.Visible : Visibility.Collapsed;
        Step3Panel.Visibility = _step == 3 ? Visibility.Visible : Visibility.Collapsed;
        Step4Panel.Visibility = _step == 4 ? Visibility.Visible : Visibility.Collapsed;

        BackBtn.Visibility = _step > 1 ? Visibility.Visible : Visibility.Collapsed;
        NextBtn.Content = _step == 4 ? "Finish" : "Continue";
        StepProgressText.Text = $"Step {_step} of 4";
        StepTitleText.Text = _step switch
        {
            1 => "Choose your display name",
            2 => "Check microphone & speaker",
            3 => "WiFi & Firewall check",
            4 => "Background & startup",
            _ => "Welcome"
        };

        if (_step != 2) _controller.StopMicTest();
        if (_step == 2 || _step == 3) RefreshStepDiagnostics();
    }

    private void RefreshStepDiagnostics()
    {
        _controller.RefreshSystemDiagnostics();
        var st = _controller.DiagnosticsStatus;

        if (!st.MicrophonePrivacyAllowed)
        {
            MicPrivacyInfoText.Text = st.MicStatusDetail;
            OpenMicPrivacyBtn.Visibility = Visibility.Visible;
        }
        else
        {
            MicPrivacyInfoText.Text = st.HasCaptureDevice
                ? $"Speak normally to verify microphone level ({st.MicStatusDetail})."
                : st.MicStatusDetail;
            OpenMicPrivacyBtn.Visibility = Visibility.Collapsed;
        }

        FirewallStatusText.Text = st.FirewallRulesPresent
            ? $"Windows Firewall allow rule is active. Network profile: {st.NetworkProfileLabel}."
            : $"No Windows Firewall allow rule detected for HomeLine.exe. Profile: {st.NetworkProfileLabel}. Click Allow below if devices cannot connect.";
        AllowFirewallBtn.Visibility = st.FirewallRulesPresent ? Visibility.Collapsed : Visibility.Visible;
    }

    private void UpdateLiveReadouts()
    {
        MicLevelBar.Value = _controller.TestMicLevel;
        MicTestBtn.Content = _controller.IsMicTesting ? "Stop Mic Test" : "Test Microphone";
        DiscoveredPeersSummaryText.Text = $"Nearby HomeLine devices found: {_controller.OnlineCount}";
    }

    private void MicTestBtn_Click(object sender, RoutedEventArgs e) => _controller.ToggleMicTest();
    private void SpeakerTestBtn_Click(object sender, RoutedEventArgs e) => _controller.PlaySpeakerTestBeep();
    private void OpenMicPrivacyBtn_Click(object sender, RoutedEventArgs e) => FirewallAndPermissionsHelper.OpenWindowsMicrophonePrivacySettings();

    private void TestDiscoveryBtn_Click(object sender, RoutedEventArgs e)
    {
        _ = _controller.Engine.Discovery.RunDiscoveryLadderAsync(includeSlash24Probe: true);
    }

    private async void AllowFirewallBtn_Click(object sender, RoutedEventArgs e)
    {
        await _controller.FixFirewallAsync();
        RefreshStepDiagnostics();
    }

    private void BackBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_step > 1)
        {
            _step--;
            UpdateStepUi();
        }
    }

    private void NextBtn_Click(object sender, RoutedEventArgs e)
    {
        if (_step == 1)
        {
            var chosen = NameInputBox.Text.Trim();
            if (!string.IsNullOrEmpty(chosen))
            {
                _controller.ApplySettingsAndSync(s =>
                {
                    s.DisplayName = chosen;
                    s.HasCustomName = true;
                });
            }
        }

        if (_step < 4)
        {
            _step++;
            UpdateStepUi();
            return;
        }

        var startLogin = StartAtLoginCheck.IsChecked == true;
        _controller.ApplySettingsAndSync(s =>
        {
            s.StartAtLogin = startLogin;
            s.OnboardingCompleted = true;
        });

        DialogResult = true;
        Close();
    }
}
