using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Threading;
using HomeLine.App.ViewModels;
using HomeLine.Protocol;

namespace HomeLine.App.Views;

public partial class DebugWindow : Window
{
    private readonly MainController _controller;
    private readonly DispatcherTimer _timer;

    public DebugWindow(MainController controller)
    {
        InitializeComponent();
        _controller = controller;
        UuidSubtitle.Text = $"UUID: {controller.Storage.Settings.DeviceUuid}  |  TCP :{_controller.Engine.SignalingServer.ListenPort}  |  Version: {controller.AppVersionText}";

        _timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
        _timer.Tick += (_, _) => RefreshTelemetry();
        _timer.Start();

        Closed += (_, _) => _timer.Stop();
        RefreshTelemetry();
    }

    private void RefreshTelemetry()
    {
        var st = _controller.CallState.AudioStats;
        VoiceMetricsLine.Text =
            $"Stage={_controller.CallState.Stage} | TX={st.TxPackets} RX={st.RxPackets} | " +
            $"Loss={st.PacketLossPercent:F1}% | Jitter={st.JitterMs:F1}ms | JB={st.JitterTargetDepthMs}ms | " +
            $"Codec={st.CodecName} {st.BitrateKbps}kbps/{st.FrameMs}ms | Quality={st.Quality}";
        AudioDeviceLine.Text = $"WASAPI: {_controller.AudioEngine.ActiveFormatSummary}";
        DebugMicBar.Value = Math.Max(st.MicLevel, _controller.TestMicLevel);

        _controller.AudioEngine.ToString();
        AdaptersBox.ItemsSource = WindowsNetworkHelper.EnumerateActiveIPv4Adapters()
            .Select(a => $"[{a.Kind}] {a.Name} | {a.IpAddress} | Bcast {a.DirectedBroadcast} | GW {a.GatewayIp ?? "-"}")
            .ToList();
        PeersBox.ItemsSource = _controller.Engine.Discovery.SnapshotPeers()
            .Select(p => $"{p.Name} | {p.Ip}:{p.Port} | v{p.ProtocolVersion} | src={p.Source} | bars={_controller.Engine.LinkQualityTracker.GetBars(p.Uuid)}")
            .ToList();
        LogsBox.ItemsSource = _controller.LogProvider.GetRecentLines().Reverse().ToList();
    }

    private void CopyMyLink_Click(object sender, RoutedEventArgs e)
    {
        var ip = _controller.Engine.Discovery.PrimaryLocalIp ?? "127.0.0.1";
        var link = PeerQrCodec.EncodeShareUri(_controller.Storage.Settings.DeviceUuid, _controller.Storage.Settings.DisplayName, ip);
        Clipboard.SetText(link);
        MessageBox.Show(this, $"Copied share link to clipboard:\n{link}", "HomeLine", MessageBoxButton.OK, MessageBoxImage.Information);
    }

    private async void AddPeerBtn_Click(object sender, RoutedEventArgs e)
    {
        var raw = ManualPeerBox.Text.Trim();
        if (string.IsNullOrEmpty(raw)) return;

        var ok = await _controller.AddManualOrQrPeerAsync(raw);
        if (ok)
        {
            ManualPeerBox.Clear();
            RefreshTelemetry();
        }
        else
        {
            MessageBox.Show(this, "Could not parse IP/QR/URI or peer did not respond on TCP 45455.", "Add Peer", MessageBoxButton.OK, MessageBoxImage.Warning);
        }
    }

    private void ShareLogs_Click(object sender, RoutedEventArgs e)
    {
        var desktop = Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory);
        var zipPath = Path.Combine(desktop, $"HomeLine-Logs-{DateTime.Now:yyyyMMdd-HHmmss}.zip");
        _controller.LogProvider.ExportLogsZip(zipPath);
        Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{zipPath}\"") { UseShellExecute = true });
    }
}
