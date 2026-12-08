using System.Diagnostics;
using CommunityToolkit.WinUI.Notifications;
using Microsoft.Extensions.Logging;

namespace HomeLine.App.Infrastructure;

public sealed class ToastNotifierService : IDisposable
{
    public const string IncomingToastTag = "homeline-incoming-call";
    public const string IncomingToastGroup = "calls";

    private readonly ILogger? _logger;

    public event Action<string>? CallActionRequested; // "accept", "decline", "open"

    public ToastNotifierService(ILogger? logger = null)
    {
        _logger = logger;
        try
        {
            ToastNotificationManagerCompat.OnActivated += HandleToastActivated;
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "ToastNotificationManagerCompat.OnActivated unavailable (unpackaged without shortcut AUMID)");
        }
    }

    public void ShowIncomingCallToast(string callerName, string callId)
    {
        if (!OperatingSystem.IsWindows()) return;

        try
        {
            new ToastContentBuilder()
                .SetToastScenario(ToastScenario.IncomingCall)
                .AddArgument("action", "open")
                .AddArgument("callId", callId)
                .AddText(callerName)
                .AddText("HomeLine Audio")
                .AddButton(new ToastButton()
                    .SetContent("Accept")
                    .AddArgument("action", "accept")
                    .AddArgument("callId", callId)
                    .SetActivationType(ToastActivationType.Foreground))
                .AddButton(new ToastButton()
                    .SetContent("Decline")
                    .AddArgument("action", "decline")
                    .AddArgument("callId", callId)
                    .SetActivationType(ToastActivationType.Foreground))
                .Show(toast =>
                {
                    toast.Tag = IncomingToastTag;
                    toast.Group = IncomingToastGroup;
                });
        }
        catch (Exception ex)
        {
            // Unpackaged execution without Start Menu AUMID shortcut or Focus Assist active; popup window works independently.
            _logger?.LogDebug(ex, "Windows toast unavailable; popup window active independently");
        }
    }

    public void DismissIncomingCallToast()
    {
        if (!OperatingSystem.IsWindows()) return;

        try
        {
            ToastNotificationManagerCompat.History.Remove(IncomingToastTag, IncomingToastGroup);
        }
        catch
        {
            // Ignore when running portable without registered AUMID
        }
    }

    private void HandleToastActivated(ToastNotificationActivatedEventArgsCompat e)
    {
        try
        {
            var args = ToastArguments.Parse(e.Argument);
            if (args.TryGetValue("action", out var action))
            {
                CallActionRequested?.Invoke(action);
            }
            else
            {
                CallActionRequested?.Invoke("open");
            }
        }
        catch
        {
            CallActionRequested?.Invoke("open");
        }
    }

    public void Dispose()
    {
        try
        {
            ToastNotificationManagerCompat.OnActivated -= HandleToastActivated;
        }
        catch
        {
            // Ignore
        }
    }
}
