using System.Diagnostics;
using System.IO;
using System.Windows;
using HomeLine.App.Audio;
using HomeLine.App.ViewModels;

namespace HomeLine.App.Views;

public partial class RecordingsWindow : Window
{
    private readonly MainController _controller;

    public RecordingsWindow(MainController controller)
    {
        InitializeComponent();
        _controller = controller;
        FolderLabel.Text = controller.Storage.RecordingsDirectory;
        Reload();
        Closed += (_, _) => _controller.Recorder.StopPlayback();
    }

    private void Reload()
    {
        RecordingsList.ItemsSource = _controller.Recorder.ListRecordings();
    }

    private void OpenFolderBtn_Click(object sender, RoutedEventArgs e)
    {
        try
        {
            Process.Start(new ProcessStartInfo(_controller.Storage.RecordingsDirectory) { UseShellExecute = true });
        }
        catch
        {
            // Ignore
        }
    }

    private void PlayBtn_Click(object sender, RoutedEventArgs e)
    {
        if (RecordingsList.SelectedItem is RecordingItem item)
        {
            _controller.Recorder.PlayFile(item.FilePath);
        }
    }

    private void StopBtn_Click(object sender, RoutedEventArgs e) => _controller.Recorder.StopPlayback();

    private void RenameBtn_Click(object sender, RoutedEventArgs e)
    {
        if (RecordingsList.SelectedItem is not RecordingItem item) return;
        var current = Path.GetFileNameWithoutExtension(item.FileName);
        var dialog = new SimplePromptDialog("Rename Recording", "Enter a new name:", current) { Owner = this };
        if (dialog.ShowDialog() == true && !string.IsNullOrWhiteSpace(dialog.ResultText))
        {
            try
            {
                _controller.Recorder.RenameRecording(item.FilePath, dialog.ResultText);
                Reload();
            }
            catch (Exception ex)
            {
                MessageBox.Show(this, ex.Message, "Rename Failed", MessageBoxButton.OK, MessageBoxImage.Warning);
            }
        }
    }

    private void DeleteBtn_Click(object sender, RoutedEventArgs e)
    {
        if (RecordingsList.SelectedItem is not RecordingItem item) return;
        if (MessageBox.Show(this, $"Delete '{item.FileName}'?", "Delete Recording", MessageBoxButton.YesNo, MessageBoxImage.Warning) == MessageBoxResult.Yes)
        {
            _controller.Recorder.DeleteRecording(item.FilePath);
            Reload();
        }
    }
}

public sealed class SimplePromptDialog : Window
{
    private readonly System.Windows.Controls.TextBox _box;
    public string ResultText => _box.Text.Trim();

    public SimplePromptDialog(string title, string label, string initialValue)
    {
        Title = title;
        Width = 380;
        Height = 165;
        WindowStartupLocation = WindowStartupLocation.CenterOwner;
        ResizeMode = ResizeMode.NoResize;

        var root = new System.Windows.Controls.StackPanel { Margin = new Thickness(18) };
        root.Children.Add(new System.Windows.Controls.TextBlock { Text = label, Margin = new Thickness(0, 0, 0, 8) });
        _box = new System.Windows.Controls.TextBox { Text = initialValue, Padding = new Thickness(8, 6, 8, 6) };
        root.Children.Add(_box);

        var row = new System.Windows.Controls.StackPanel
        {
            Orientation = System.Windows.Controls.Orientation.Horizontal,
            HorizontalAlignment = HorizontalAlignment.Right,
            Margin = new Thickness(0, 14, 0, 0)
        };
        var ok = new System.Windows.Controls.Button { Content = "Save", Style = (Style)Application.Current.FindResource("PrimaryGreenButtonStyle"), Margin = new Thickness(0, 0, 8, 0) };
        ok.Click += (_, _) => { DialogResult = true; Close(); };
        var cancel = new System.Windows.Controls.Button { Content = "Cancel", Style = (Style)Application.Current.FindResource("SubtlePillButtonStyle") };
        cancel.Click += (_, _) => { DialogResult = false; Close(); };
        row.Children.Add(ok);
        row.Children.Add(cancel);
        root.Children.Add(row);

        Content = root;
    }
}
