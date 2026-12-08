using System.Windows;
using HomeLine.App.ViewModels;

namespace HomeLine.App.Views;

public partial class ContactCardWindow : Window
{
    private readonly MainController _controller;
    private readonly ContactRowItem _contact;

    public ContactCardWindow(MainController controller, ContactRowItem contact)
    {
        InitializeComponent();
        _controller = controller;
        _contact = contact;
        RefreshUi();
    }

    private void RefreshUi()
    {
        var saved = _controller.Storage.Contacts.FirstOrDefault(c => c.Uuid == _contact.Uuid);
        Avatar.DisplayName = _contact.DisplayName;
        Avatar.HexColor = _contact.InitialsColor;
        Avatar.ShowOnlineDot = _contact.IsOnline;
        NameText.Text = _contact.DisplayName;
        StatusText.Text = _contact.IsOnline ? "Online on WiFi" : "Offline";
        SignalBars.IsOnline = _contact.IsOnline;
        SignalBars.Bars = _contact.SignalBars;

        NicknameBox.Text = saved?.Nickname ?? "";
        FavBtn.Content = saved?.IsFavorite == true ? "Unfavorite" : "Favorite";
        MuteBtn.Content = saved?.IsMuted == true ? "Unmute" : "Mute";
        BlockBtn.Content = saved?.IsBlocked == true ? "Unblock" : "Block";

        PeerHistoryList.ItemsSource = _controller.Recents.Where(r => r.PeerUuid == _contact.Uuid).Take(15).ToList();
    }

    private async void CallBtn_Click(object sender, RoutedEventArgs e)
    {
        await _controller.CallContactOrPeerAsync(_contact.Uuid, _contact.DisplayName, _contact.LastKnownIp, _contact.LastKnownPort);
        Close();
    }

    private void FavBtn_Click(object sender, RoutedEventArgs e)
    {
        _controller.Storage.MutateContact(_contact.Uuid, c => c.IsFavorite = !c.IsFavorite);
        _controller.RefreshContactsAndRecents();
        RefreshUi();
    }

    private void MuteBtn_Click(object sender, RoutedEventArgs e)
    {
        _controller.Storage.MutateContact(_contact.Uuid, c => c.IsMuted = !c.IsMuted);
        _controller.RefreshContactsAndRecents();
        RefreshUi();
    }

    private void SaveNicknameBtn_Click(object sender, RoutedEventArgs e)
    {
        var nick = NicknameBox.Text.Trim();
        _controller.Storage.MutateContact(_contact.Uuid, c => c.Nickname = string.IsNullOrEmpty(nick) ? null : nick);
        _controller.RefreshContactsAndRecents();
        RefreshUi();
    }

    private void BlockBtn_Click(object sender, RoutedEventArgs e)
    {
        _controller.Storage.MutateContact(_contact.Uuid, c => c.IsBlocked = !c.IsBlocked);
        _controller.RefreshContactsAndRecents();
        RefreshUi();
    }

    private void DeleteBtn_Click(object sender, RoutedEventArgs e)
    {
        _controller.Storage.DeleteContact(_contact.Uuid);
        _controller.RefreshContactsAndRecents();
        Close();
    }
}
