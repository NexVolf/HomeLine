using System.Windows;
using System.Windows.Input;
using HomeLine.App.Infrastructure;
using HomeLine.Protocol;

namespace HomeLine.App.Views;

public partial class IncomingCallWindow : Window
{
    private readonly Action _onAccept;
    private readonly Action _onDecline;
    private bool _draggingThumb;
    private double _dragStartX;
    private bool _activatedOnce;

    public IncomingCallWindow(
        string callerName,
        string avatarColor,
        int signalBars,
        bool showSlideToAnswer,
        Action onAccept,
        Action onDecline)
    {
        InitializeComponent();
        _onAccept = onAccept;
        _onDecline = onDecline;

        CallerNameText.Text = callerName;
        CallerAvatar.DisplayName = callerName;
        CallerAvatar.HexColor = avatarColor;
        CallerSignalBars.Bars = signalBars;
        SlideTrackBorder.Visibility = showSlideToAnswer ? Visibility.Visible : Visibility.Collapsed;
        AcceptButton.Visibility = showSlideToAnswer ? Visibility.Collapsed : Visibility.Visible;
    }

    public void ShowOnCursorMonitor()
    {
        var workArea = WindowsSystemIntegration.GetCursorMonitorWorkAreaDip(this);
        UpdateLayout();
        var w = ActualWidth > 0 ? ActualWidth : Width;
        Left = Math.Max(workArea.Left + 12, workArea.Right - w - 20);
        Top = workArea.Top + 20;

        WindowsSystemIntegration.ShowTopMostWithoutStealingFocus(this);
        // Re-clamp with measured dimensions
        Left = Math.Max(workArea.Left + 12, workArea.Right - ActualWidth - 20);
    }

    private void Window_PreviewMouseDown(object sender, MouseButtonEventArgs e)
    {
        if (!_activatedOnce)
        {
            _activatedOnce = true;
            WindowsSystemIntegration.EnableActivationOnClick(this);
        }
    }

    private void DeclineButton_Click(object sender, RoutedEventArgs e) => _onDecline();
    private void AcceptButton_Click(object sender, RoutedEventArgs e) => _onAccept();

    private void SlideThumb_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
    {
        _draggingThumb = true;
        _dragStartX = e.GetPosition(SlideTrackGrid).X - ThumbTransform.X;
        SlideThumb.CaptureMouse();
    }

    private void SlideThumb_MouseMove(object sender, MouseEventArgs e)
    {
        if (!_draggingThumb) return;
        var maxTravel = Math.Max(0, SlideTrackGrid.ActualWidth - SlideThumb.Width);
        var x = Math.Clamp(e.GetPosition(SlideTrackGrid).X - _dragStartX, 0, maxTravel);
        ThumbTransform.X = x;

        if (maxTravel > 10 && x >= maxTravel * 0.85)
        {
            _draggingThumb = false;
            SlideThumb.ReleaseMouseCapture();
            _onAccept();
        }
    }

    private void SlideThumb_MouseLeftButtonUp(object sender, MouseButtonEventArgs e)
    {
        if (!_draggingThumb) return;
        _draggingThumb = false;
        SlideThumb.ReleaseMouseCapture();
        ThumbTransform.X = 0;
    }
}
