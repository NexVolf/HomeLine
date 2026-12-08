using System.Windows;
using System.Windows.Media;
using HomeLine.App.Infrastructure;
using HomeLine.App.ViewModels;
using HomeLine.Protocol;

namespace HomeLine.App.Views;

public partial class FixConnectionWindow : Window
{
    private static readonly SolidColorBrush GreenText = new(Color.FromRgb(40, 205, 65));
    private static readonly SolidColorBrush RedText = new(Color.FromRgb(255, 59, 48));

    private readonly MainController _controller;

    public FixConnectionWindow(MainController controller)
    {
        InitializeComponent();
        _controller = controller;
        RefreshStatus();
    }

    private void RefreshStatus()
    {
        _controller.RefreshSystemDiagnostics();
        var st = _controller.DiagnosticsStatus;

        FwBadge.Text = st.FirewallRulesPresent ? "Allowed" : "Missing Rule";
        FwBadge.Foreground = st.FirewallRulesPresent ? GreenText : RedText;
        FixFwBtn.Content = st.FirewallRulesPresent ? "Re-apply Firewall Rule (Admin)" : "Allow HomeLine in Windows Firewall (Admin)";

        NetProfBadge.Text = st.IsPublicNetworkProfile ? "Public" : st.NetworkProfileLabel;
        NetProfBadge.Foreground = st.IsPublicNetworkProfile && !st.FirewallRulesPresent ? RedText : GreenText;
        NetProfDesc.Text = st.IsPublicNetworkProfile
            ? (st.FirewallRulesPresent
                ? "Public WiFi profile detected. HomeLine's Public-profile firewall rules are active — nothing needs to change."
                : "Public WiFi profile detected! Click 'Allow HomeLine in Windows Firewall' above so inbound WiFi calls are not blocked.")
            : $"Network profile is {st.NetworkProfileLabel}.";

        MicBadge.Text = st.MicrophonePrivacyAllowed && st.HasCaptureDevice ? "Ready" : "Attention Needed";
        MicBadge.Foreground = st.MicrophonePrivacyAllowed && st.HasCaptureDevice ? GreenText : RedText;
        MicDesc.Text = st.MicStatusDetail;

        var disc = _controller.Engine.Discovery;
        DiscoverySummary.Text =
            $"mDNS (_homeline._tcp): {(disc.MdnsActive ? "Active" : disc.LastMdnsError ?? "Inactive")}  |  " +
            $"UDP 45454: {(disc.UdpActive ? "Active" : disc.LastUdpError ?? "Inactive")}  |  " +
            $"TCP 45455: {(_controller.Engine.SignalingServer.IsListening ? "Listening" : _controller.Engine.SignalingServer.LastError ?? "Stopped")}";

        var adapters = WindowsNetworkHelper.EnumerateActiveIPv4Adapters();
        AdapterSummary.Text = adapters.Count == 0
            ? "No active WiFi/Ethernet IPv4 adapter found."
            : string.Join(Environment.NewLine, adapters.Select(a => $"• [{a.Kind}] {a.Name}: {a.IpAddress} (Bcast {a.DirectedBroadcast})"));
    }

    private async void FixFwBtn_Click(object sender, RoutedEventArgs e)
    {
        await _controller.FixFirewallAsync();
        RefreshStatus();
    }

    private void MicSettingsBtn_Click(object sender, RoutedEventArgs e)
    {
        FirewallAndPermissionsHelper.OpenWindowsMicrophonePrivacySettings();
    }

    private async void ScanBtn_Click(object sender, RoutedEventArgs e)
    {
        await _controller.Engine.Discovery.RunDiscoveryLadderAsync(includeSlash24Probe: true);
        RefreshStatus();
    }
}
