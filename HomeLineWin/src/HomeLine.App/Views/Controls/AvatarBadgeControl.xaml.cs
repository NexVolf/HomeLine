using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace HomeLine.App.Views.Controls;

public partial class AvatarBadgeControl : UserControl
{
    public static readonly DependencyProperty DisplayNameProperty = DependencyProperty.Register(
        nameof(DisplayName),
        typeof(string),
        typeof(AvatarBadgeControl),
        new PropertyMetadata("?", OnVisualChanged));

    public static readonly DependencyProperty HexColorProperty = DependencyProperty.Register(
        nameof(HexColor),
        typeof(string),
        typeof(AvatarBadgeControl),
        new PropertyMetadata("#1C1C1E", OnVisualChanged));

    public static readonly DependencyProperty BadgeSizeProperty = DependencyProperty.Register(
        nameof(BadgeSize),
        typeof(double),
        typeof(AvatarBadgeControl),
        new PropertyMetadata(40.0, OnVisualChanged));

    public static readonly DependencyProperty ShowOnlineDotProperty = DependencyProperty.Register(
        nameof(ShowOnlineDot),
        typeof(bool),
        typeof(AvatarBadgeControl),
        new PropertyMetadata(false, OnVisualChanged));

    public string DisplayName
    {
        get => (string)GetValue(DisplayNameProperty);
        set => SetValue(DisplayNameProperty, value);
    }

    public string HexColor
    {
        get => (string)GetValue(HexColorProperty);
        set => SetValue(HexColorProperty, value);
    }

    public double BadgeSize
    {
        get => (double)GetValue(BadgeSizeProperty);
        set => SetValue(BadgeSizeProperty, value);
    }

    public bool ShowOnlineDot
    {
        get => (bool)GetValue(ShowOnlineDotProperty);
        set => SetValue(ShowOnlineDotProperty, value);
    }

    public AvatarBadgeControl()
    {
        InitializeComponent();
        UpdateVisual();
    }

    private static void OnVisualChanged(DependencyObject d, DependencyPropertyChangedEventArgs e)
    {
        if (d is AvatarBadgeControl ctrl)
        {
            ctrl.UpdateVisual();
        }
    }

    private void UpdateVisual()
    {
        RootGrid.Width = BadgeSize;
        RootGrid.Height = BadgeSize;
        InitialsText.FontSize = Math.Max(11, BadgeSize * 0.37);
        InitialsText.Text = ExtractInitials(DisplayName);

        try
        {
            var col = (Color)ColorConverter.ConvertFromString(string.IsNullOrWhiteSpace(HexColor) ? "#1C1C1E" : HexColor);
            BgEllipse.Fill = new SolidColorBrush(col);
        }
        catch
        {
            BgEllipse.Fill = new SolidColorBrush(Color.FromRgb(28, 28, 30));
        }

        var dotSize = Math.Clamp(BadgeSize * 0.28, 9, 14);
        OnlineDot.Width = dotSize;
        OnlineDot.Height = dotSize;
        OnlineDot.Visibility = ShowOnlineDot ? Visibility.Visible : Visibility.Collapsed;
    }

    private static string ExtractInitials(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "?";
        var parts = raw.Trim().Split(' ', StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length >= 2)
        {
            return $"{char.ToUpperInvariant(parts[0][0])}{char.ToUpperInvariant(parts[^1][0])}";
        }
        return char.ToUpperInvariant(parts[0][0]).ToString();
    }
}
