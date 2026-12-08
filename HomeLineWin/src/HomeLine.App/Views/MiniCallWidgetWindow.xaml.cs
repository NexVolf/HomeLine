using System.Windows;
using System.Windows.Input;
using HomeLine.App.Infrastructure;
using HomeLine.App.ViewModels;

namespace HomeLine.App.Views;

public partial class MiniCallWidgetWindow : Window
{
    private readonly MainController _controller;
    private readonly Action _onRestoreMainWindow;

    public MiniCallWidgetWindow(MainController controller, Action onRestoreMainWindow)
    {
        InitializeComponent();
        _controller = controller;
        _onRestoreMainWindow = onRestoreMainWindow;

        var wa = WindowsSystemIntegration.GetCursorMonitorWorkAreaDip(this);
        Left = wa.Right - Width - 20;
        Top = wa.Bottom - Height - 20;
        SyncState();
    }

    public void SyncState()
    {
        var snap = _controller.CallState;
        PeerText.Text = string.IsNullOrWhiteSpace(_controller.ActivePeerName) ? "HomeLine" : _controller.ActivePeerName;
        TimerText.Text = _controller.ActivePeerSubtitle;
        MuteLabel.Text = snap.IsMuted ? "Unmute" : "Mute";
    }

    private void Window_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        if (e.ButtonState == MouseButtonState.Pressed)
        {
            DragMove();
        }
    }

    private void MuteBtn_Click(object sender, RoutedEventArgs e)
    {
        _controller.Engine.ToggleMute();
        SyncState();
    }

    private void RestoreBtn_Click(object sender, RoutedEventArgs e) => _onRestoreMainWindow();

    private void EndBtn_Click(object sender, RoutedEventArgs e) => _controller.Engine.EndCurrentCall();
}
