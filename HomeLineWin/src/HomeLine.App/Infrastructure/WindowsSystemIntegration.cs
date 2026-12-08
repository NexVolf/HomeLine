using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using Microsoft.Extensions.Logging;
using Microsoft.Win32;

namespace HomeLine.App.Infrastructure;

public static partial class WindowsSystemIntegration
{
    public const string StartupRunRegistryKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
    public const string StartupValueName = "HomeLine";

    private const uint EsContinuous = 0x80000000;
    private const uint EsSystemRequired = 0x00000001;
    private const int ProcessPowerThrottling = 4;
    private const uint ProcessPowerThrottlingCurrentVersion = 1;
    private const uint ProcessPowerThrottlingExecutionSpeed = 0x1;

    private const uint SwpNoSize = 0x0001;
    private const uint SwpNoMove = 0x0002;
    private const uint SwpNoActivate = 0x0010;
    private const uint SwpShowWindow = 0x0040;
    private static readonly IntPtr HwndTopMost = new(-1);

    private const int GwlExStyle = -20;
    private const int WsExNoActivate = 0x08000000;
    private const int WsExToolWindow = 0x00000080;

    private static uint _timerPeriodActive;

    public static bool IsStartAtLoginEnabled()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(StartupRunRegistryKey, writable: false);
            return key?.GetValue(StartupValueName) is string val && !string.IsNullOrWhiteSpace(val);
        }
        catch
        {
            return false;
        }
    }

    public static bool SetStartAtLogin(bool enabled, ILogger? logger = null)
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(StartupRunRegistryKey, writable: true);
            if (key is null) return false;

            if (enabled)
            {
                var exePath = Environment.ProcessPath;
                if (string.IsNullOrEmpty(exePath)) return false;
                key.SetValue(StartupValueName, $"\"{exePath}\" --minimized", RegistryValueKind.String);
            }
            else
            {
                key.DeleteValue(StartupValueName, throwOnMissingValue: false);
            }
            return true;
        }
        catch (Exception ex)
        {
            logger?.LogWarning(ex, "Failed updating HKCU Run key for start-at-login={Enabled}", enabled);
            return false;
        }
    }

    public static bool IsBatterySaverActive()
    {
        if (!OperatingSystem.IsWindows())
        {
            return false;
        }

        try
        {
            if (GetSystemPowerStatus(out var status))
            {
                return (status.SystemStatusFlag & 1) != 0;
            }
        }
        catch
        {
            // Ignore
        }

        return false;
    }

    public static bool IsOnAcPower()
    {
        if (!OperatingSystem.IsWindows())
        {
            return true;
        }

        try
        {
            if (GetSystemPowerStatus(out var status))
            {
                return status.ACLineStatus == 1;
            }
        }
        catch
        {
            // Ignore
        }

        return true;
    }

    public static void BeginActiveCallPowerAndTiming(ILogger? logger = null)
    {
        if (!OperatingSystem.IsWindows()) return;

        try
        {
            SetThreadExecutionState(EsContinuous | EsSystemRequired);
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "SetThreadExecutionState failed");
        }

        try
        {
            var info = new ProcessPowerThrottlingState
            {
                Version = ProcessPowerThrottlingCurrentVersion,
                ControlMask = ProcessPowerThrottlingExecutionSpeed,
                StateMask = 0 // Explicitly disable EcoQoS / execution speed throttling
            };
            SetProcessInformation(GetCurrentProcess(), ProcessPowerThrottling, ref info, Marshal.SizeOf<ProcessPowerThrottlingState>());
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "SetProcessInformation(PROCESS_POWER_THROTTLING_EXECUTION_SPEED off) failed");
        }

        try
        {
            if (Interlocked.Exchange(ref _timerPeriodActive, 1) == 0)
            {
                TimeBeginPeriod(1);
            }
        }
        catch
        {
            // Ignore
        }
    }

    public static void EndActiveCallPowerAndTiming()
    {
        if (!OperatingSystem.IsWindows()) return;

        try { SetThreadExecutionState(EsContinuous); } catch { }

        try
        {
            var info = new ProcessPowerThrottlingState
            {
                Version = ProcessPowerThrottlingCurrentVersion,
                ControlMask = 0, // Restore default OS power throttling policy
                StateMask = 0
            };
            SetProcessInformation(GetCurrentProcess(), ProcessPowerThrottling, ref info, Marshal.SizeOf<ProcessPowerThrottlingState>());
        }
        catch
        {
            // Ignore
        }

        try
        {
            if (Interlocked.Exchange(ref _timerPeriodActive, 0) == 1)
            {
                TimeEndPeriod(1);
            }
        }
        catch
        {
            // Ignore
        }
    }

    public static Rect GetCursorMonitorWorkAreaDip(Window referenceWindow)
    {
        if (!OperatingSystem.IsWindows() || !GetCursorPos(out var pt))
        {
            return SystemParameters.WorkArea;
        }

        var hMon = MonitorFromPoint(pt, MonitorDefaultToNearest);
        var mi = new MonitorInfo { cbSize = Marshal.SizeOf<MonitorInfo>() };
        if (!GetMonitorInfo(hMon, ref mi))
        {
            return SystemParameters.WorkArea;
        }

        var source = PresentationSource.FromVisual(referenceWindow);
        var scaleX = source?.CompositionTarget?.TransformFromDevice.M11 ?? 1.0;
        var scaleY = source?.CompositionTarget?.TransformFromDevice.M22 ?? 1.0;

        if (scaleX <= 0 || scaleY <= 0)
        {
            var dpi = VisualTreeHelperDpiFallback(hMon);
            scaleX = 96.0 / dpi;
            scaleY = 96.0 / dpi;
        }

        return new Rect(
            mi.rcWork.left * scaleX,
            mi.rcWork.top * scaleY,
            (mi.rcWork.right - mi.rcWork.left) * scaleX,
            (mi.rcWork.bottom - mi.rcWork.top) * scaleY);
    }

    public static void ShowTopMostWithoutStealingFocus(Window window)
    {
        var hwnd = new WindowInteropHelper(window).EnsureHandle();
        var exStyle = GetWindowLong(hwnd, GwlExStyle);
        SetWindowLong(hwnd, GwlExStyle, exStyle | WsExNoActivate | WsExToolWindow);
        window.Show();
        SetWindowPos(hwnd, HwndTopMost, 0, 0, 0, 0, SwpNoMove | SwpNoSize | SwpNoActivate | SwpShowWindow);
    }

    public static void EnableActivationOnClick(Window window)
    {
        var hwnd = new WindowInteropHelper(window).Handle;
        if (hwnd == IntPtr.Zero) return;
        var exStyle = GetWindowLong(hwnd, GwlExStyle);
        SetWindowLong(hwnd, GwlExStyle, exStyle & ~WsExNoActivate);
    }

    private static double VisualTreeHelperDpiFallback(IntPtr hMon)
    {
        try
        {
            if (GetDpiForMonitor(hMon, 0, out var dpiX, out _) == 0 && dpiX > 0)
            {
                return dpiX;
            }
        }
        catch
        {
            // Older OS fallback
        }
        return 96.0;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct SystemPowerStatus
    {
        public byte ACLineStatus;
        public byte BatteryFlag;
        public byte BatteryLifePercent;
        public byte SystemStatusFlag;
        public uint BatteryLifeTime;
        public uint BatteryFullLifeTime;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessPowerThrottlingState
    {
        public uint Version;
        public uint ControlMask;
        public uint StateMask;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct PointStruct
    {
        public int X;
        public int Y;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct RectStruct
    {
        public int left;
        public int top;
        public int right;
        public int bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MonitorInfo
    {
        public int cbSize;
        public RectStruct rcMonitor;
        public RectStruct rcWork;
        public uint dwFlags;
    }

    private const uint MonitorDefaultToNearest = 2;

    [LibraryImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool GetSystemPowerStatus(out SystemPowerStatus status);

    [LibraryImport("kernel32.dll", SetLastError = true)]
    private static partial uint SetThreadExecutionState(uint esFlags);

    [LibraryImport("kernel32.dll")]
    private static partial IntPtr GetCurrentProcess();

    [LibraryImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool SetProcessInformation(
        IntPtr processHandle,
        int processInformationClass,
        ref ProcessPowerThrottlingState processInformation,
        int processInformationSize);

    [LibraryImport("winmm.dll", EntryPoint = "timeBeginPeriod")]
    private static partial uint TimeBeginPeriod(uint uPeriod);

    [LibraryImport("winmm.dll", EntryPoint = "timeEndPeriod")]
    private static partial uint TimeEndPeriod(uint uPeriod);

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool GetCursorPos(out PointStruct lpPoint);

    [LibraryImport("user32.dll")]
    private static partial IntPtr MonitorFromPoint(PointStruct pt, uint dwFlags);

    [LibraryImport("user32.dll", EntryPoint = "GetMonitorInfoW")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool GetMonitorInfo(IntPtr hMonitor, ref MonitorInfo lpmi);

    [LibraryImport("shcore.dll")]
    private static partial int GetDpiForMonitor(IntPtr hmonitor, int dpiType, out uint dpiX, out uint dpiY);

    [LibraryImport("user32.dll", EntryPoint = "GetWindowLongW")]
    private static partial int GetWindowLong(IntPtr hWnd, int nIndex);

    [LibraryImport("user32.dll", EntryPoint = "SetWindowLongW")]
    private static partial int SetWindowLong(IntPtr hWnd, int nIndex, int dwNewLong);

    [LibraryImport("user32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static partial bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int x, int y, int cx, int cy, uint uFlags);
}
