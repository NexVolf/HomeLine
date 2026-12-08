using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Threading;
using H.NotifyIcon;
using HomeLine.App.Infrastructure;
using HomeLine.App.ViewModels;
using HomeLine.App.Views;
using HomeLine.Protocol;
using Microsoft.Extensions.Logging;

namespace HomeLine.App;

public partial class App : Application
{
    private const string MutexName = @"Local\HomeLine_SingleInstance_Mutex";
    private const string ActivateEventName = @"Local\HomeLine_ActivateWindow_Event";

    private Mutex? _singleInstanceMutex;
    private EventWaitHandle? _activateEvent;
    private CancellationTokenSource? _activateWaitCts;

    private RollingFileLoggerProvider? _logProvider;
    private ILoggerFactory? _loggerFactory;
    private MainController? _controller;
    private MainWindow? _mainWindow;
    private IncomingCallWindow? _incomingWindow;
    private MiniCallWidgetWindow? _miniWidget;
    private TaskbarIcon? _trayIcon;
    private MenuItem? _trayDndItem;
    private System.Drawing.Icon? _currentTrayIcon;

    protected override void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _singleInstanceMutex = new Mutex(true, MutexName, out var createdNew);
        if (!createdNew)
        {
            try
            {
                using var ev = EventWaitHandle.OpenExisting(ActivateEventName);
                ev.Set();
            }
            catch
            {
                // Best-effort activation of existing instance
            }
            Shutdown(0);
            return;
        }

        _activateEvent = new EventWaitHandle(false, EventResetMode.AutoReset, ActivateEventName);
        StartSecondInstanceListener();

        _logProvider = new RollingFileLoggerProvider();
        _loggerFactory = LoggerFactory.Create(builder =>
        {
            builder.AddProvider(_logProvider);
            builder.SetMinimumLevel(LogLevel.Information);
        });

        RegisterGlobalCrashHandlers();

        _controller = new MainController(Dispatcher, _logProvider, _loggerFactory);
        _controller.IncomingCallStarted += ShowIncomingPopup;
        _controller.IncomingCallDismissed += CloseIncomingPopup;
        _controller.CallStateChangedForWindows += OnCallStateChanged;
        _controller.TrayBadgeChanged += UpdateTrayIconBadge;

        _mainWindow = new MainWindow(_controller, ShowMiniWidget);
        CreateSystemTrayIcon();
        UpdateTrayIconBadge(_controller.OnlineCount, _controller.Storage.Settings.DndEnabled);

        var startMinimized = e.Args.Any(static a => string.Equals(a, "--minimized", StringComparison.OrdinalIgnoreCase));
        if (_controller.IsOnboardingRequired)
        {
            ShowMainWindow();
            var onboarding = new OnboardingWindow(_controller) { Owner = _mainWindow };
            onboarding.ShowDialog();
            _mainWindow.SyncSettingsToUi();
        }
        else if (!startMinimized)
        {
            ShowMainWindow();
        }

        // Start network & audio engines asynchronously after window appears cleanly
        _controller.InitializeBackgroundStartup();
    }

    private void CreateSystemTrayIcon()
    {
        if (_controller is null) return;

        var menu = new ContextMenu();
        var openItem = new MenuItem { Header = "Open HomeLine", FontWeight = FontWeights.SemiBold };
        openItem.Click += (_, _) => ShowMainWindow();

        _trayDndItem = new MenuItem
        {
            Header = "Do Not Disturb",
            IsCheckable = true,
            IsChecked = _controller.Storage.Settings.DndEnabled
        };
        _trayDndItem.Click += (_, _) =>
        {
            _controller.ApplySettingsAndSync(s => s.DndEnabled = _trayDndItem.IsChecked);
            _mainWindow?.SyncSettingsToUi();
        };

        var settingsItem = new MenuItem { Header = "Settings" };
        settingsItem.Click += (_, _) =>
        {
            _controller.SelectedTabIndex = 2;
            ShowMainWindow();
        };

        var updateItem = new MenuItem { Header = "Check for updates" };
        updateItem.Click += (_, _) =>
        {
            ShowMainWindow();
            _ = _controller.CheckUpdatesIfDueAsync(manualForce: true);
        };

        var logsItem = new MenuItem { Header = "Open logs folder" };
        logsItem.Click += (_, _) =>
        {
            try
            {
                if (_logProvider is not null)
                {
                    Process.Start(new ProcessStartInfo(_logProvider.LogDirectory) { UseShellExecute = true });
                }
            }
            catch
            {
                // Ignore
            }
        };

        var debugItem = new MenuItem { Header = "Diagnostics (Ctrl+Shift+D)" };
        debugItem.Click += (_, _) => new DebugWindow(_controller).Show();

        var quitItem = new MenuItem { Header = "Quit HomeLine" };
        quitItem.Click += (_, _) => ExitApplicationCleanly();

        menu.Items.Add(openItem);
        menu.Items.Add(_trayDndItem);
        menu.Items.Add(new Separator());
        menu.Items.Add(settingsItem);
        menu.Items.Add(updateItem);
        menu.Items.Add(logsItem);
        menu.Items.Add(debugItem);
        menu.Items.Add(new Separator());
        menu.Items.Add(quitItem);

        _trayIcon = new TaskbarIcon
        {
            ToolTipText = "HomeLine — WiFi Audio",
            ContextMenu = menu,
            NoLeftClickDelay = true
        };
        _trayIcon.TrayLeftMouseUp += (_, _) =>
        {
            if (Keyboard.Modifiers.HasFlag(ModifierKeys.Shift))
            {
                new DebugWindow(_controller).Show();
            }
            else
            {
                ShowMainWindow();
            }
        };
        _trayIcon.ForceCreate(enablesEfficiencyMode: false);
    }

    private void UpdateTrayIconBadge(int onlineCount, bool isDnd)
    {
        if (_trayIcon is null) return;

        var oldIcon = _currentTrayIcon;
        _currentTrayIcon = TrayBadgeHelper.CreateTrayIconWithBadge(onlineCount, isDnd);
        _trayIcon.UpdateIcon(_currentTrayIcon);
        oldIcon?.Dispose();

        _trayIcon.ToolTipText = isDnd
            ? "HomeLine — Do Not Disturb"
            : $"HomeLine — {onlineCount} online on WiFi";

        if (_trayDndItem is not null)
        {
            _trayDndItem.IsChecked = isDnd;
        }
    }

    private void ShowMainWindow()
    {
        CloseMiniWidget();
        if (_mainWindow is null) return;

        if (!_mainWindow.IsVisible) _mainWindow.Show();
        if (_mainWindow.WindowState == WindowState.Minimized) _mainWindow.WindowState = WindowState.Normal;
        _mainWindow.Activate();
        _mainWindow.Focus();
    }

    private void ShowMiniWidget()
    {
        if (_controller is null || _controller.CallState.Stage != CallUiStage.Connected) return;
        if (_miniWidget is null)
        {
            _miniWidget = new MiniCallWidgetWindow(_controller, ShowMainWindow);
            _miniWidget.Closed += (_, _) => _miniWidget = null;
            _miniWidget.Show();
        }
    }

    private void CloseMiniWidget()
    {
        if (_miniWidget is not null)
        {
            try { _miniWidget.Close(); } catch { }
            _miniWidget = null;
        }
    }

    private void ShowIncomingPopup(CallStateSnapshot snap)
    {
        if (_controller is null || snap.PendingLeg is null) return;

        CloseIncomingPopup();
        var peer = snap.PendingLeg;
        var color = ProtocolConstants.DefaultAvatarColor(peer.PeerUuid);
        var bars = _controller.Engine.LinkQualityTracker.GetBars(peer.PeerUuid);

        _incomingWindow = new IncomingCallWindow(
            peer.PeerName,
            color,
            bars,
            _controller.Storage.Settings.SlideToAnswerPopup,
            onAccept: () =>
            {
                CloseIncomingPopup();
                ShowMainWindow();
                _ = _controller.Engine.AcceptIncomingAsync();
            },
            onDecline: () =>
            {
                CloseIncomingPopup();
                _controller.Engine.DeclineIncoming();
            });

        _incomingWindow.ShowOnCursorMonitor();
    }

    private void CloseIncomingPopup()
    {
        if (_incomingWindow is not null)
        {
            try { _incomingWindow.Close(); } catch { }
            _incomingWindow = null;
        }
    }

    private void OnCallStateChanged(CallStateSnapshot snap)
    {
        if (snap.Stage != CallUiStage.Connected)
        {
            CloseMiniWidget();
        }
        else
        {
            _miniWidget?.SyncState();
        }
    }

    private void StartSecondInstanceListener()
    {
        _activateWaitCts = new CancellationTokenSource();
        var ct = _activateWaitCts.Token;
        _ = Task.Run(() =>
        {
            while (!ct.IsCancellationRequested && _activateEvent is not null)
            {
                if (_activateEvent.WaitOne(500))
                {
                    Dispatcher.BeginInvoke(ShowMainWindow);
                }
            }
        });
    }

    private void RegisterGlobalCrashHandlers()
    {
        DispatcherUnhandledException += (_, args) =>
        {
            HandleFatalOrUnhandled("DispatcherUnhandledException", args.Exception);
            args.Handled = true;
        };

        AppDomain.CurrentDomain.UnhandledException += (_, args) =>
        {
            if (args.ExceptionObject is Exception ex)
            {
                HandleFatalOrUnhandled("AppDomain.UnhandledException", ex);
            }
        };

        TaskScheduler.UnobservedTaskException += (_, args) =>
        {
            _loggerFactory?.CreateLogger(ProtocolConstants.LogCategoryPower)
                .LogError(args.Exception, "UnobservedTaskException");
            args.SetObserved();
        };
    }

    private void HandleFatalOrUnhandled(string source, Exception ex)
    {
        _loggerFactory?.CreateLogger(ProtocolConstants.LogCategoryPower)
            .LogCritical(ex, "Unhandled exception from {Source}", source);

        try
        {
            MessageBox.Show(
                $"HomeLine ran into an unexpected error and saved details to logs:\n\n{ex.Message}",
                "HomeLine Error",
                MessageBoxButton.OK,
                MessageBoxImage.Warning);
        }
        catch
        {
            // Ignore UI error during shutdown
        }
    }

    private void ExitApplicationCleanly()
    {
        CloseIncomingPopup();
        CloseMiniWidget();
        _mainWindow?.PrepareForAppQuit();
        try { _mainWindow?.Close(); } catch { }
        try { _trayIcon?.Dispose(); } catch { }
        _currentTrayIcon?.Dispose();
        _controller?.Dispose();
        _loggerFactory?.Dispose();
        try { _activateWaitCts?.Cancel(); } catch { }
        _activateEvent?.Dispose();
        _singleInstanceMutex?.Dispose();
        Shutdown(0);
    }

    protected override void OnExit(ExitEventArgs e)
    {
        try { _trayIcon?.Dispose(); } catch { }
        _currentTrayIcon?.Dispose();
        _controller?.Dispose();
        _loggerFactory?.Dispose();
        base.OnExit(e);
    }
}
