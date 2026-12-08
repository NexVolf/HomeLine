using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace HomeLine.App.Views.Controls;

public partial class SignalBarsControl : UserControl
{
    private static readonly SolidColorBrush ActiveBrush = new(Color.FromRgb(40, 205, 65));
    private static readonly SolidColorBrush WeakBrush = new(Color.FromRgb(255, 59, 48));
    private static readonly SolidColorBrush InactiveBrush = new(Color.FromRgb(209, 209, 214));

    public static readonly DependencyProperty BarsProperty = DependencyProperty.Register(
        nameof(Bars),
        typeof(int),
        typeof(SignalBarsControl),
        new PropertyMetadata(4, OnBarsChanged));

    public static readonly DependencyProperty IsOnlineProperty = DependencyProperty.Register(
        nameof(IsOnline),
        typeof(bool),
        typeof(SignalBarsControl),
        new PropertyMetadata(true, OnBarsChanged));

    public int Bars
    {
        get => (int)GetValue(BarsProperty);
        set => SetValue(BarsProperty, value);
    }

    public bool IsOnline
    {
        get => (bool)GetValue(IsOnlineProperty);
        set => SetValue(IsOnlineProperty, value);
    }

    public SignalBarsControl()
    {
        InitializeComponent();
        UpdateVisual();
    }

    private static void OnBarsChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is SignalBarsControl ctrl)
        {
            ctrl.UpdateVisual();
        }
    }

    private void UpdateVisual()
    {
        var count = IsOnline ? Math.Clamp(Bars, 0, 4) : 0;
        var lit = count <= 1 && IsOnline ? WeakBrush : ActiveBrush;

        Bar1.Background = count >= 1 ? lit : InactiveBrush;
        Bar2.Background = count >= 2 ? lit : InactiveBrush;
        Bar3.Background = count >= 3 ? lit : InactiveBrush;
        Bar4.Background = count >= 4 ? lit : InactiveBrush;
    }
}
