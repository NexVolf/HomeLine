using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using Microsoft.Extensions.Logging;
using Microsoft.Win32;
using NAudio.CoreAudioApi;

namespace HomeLine.App.Infrastructure;

public sealed record SystemDiagnosticsStatus(
    bool FirewallRulesPresent,
    bool IsPublicNetworkProfile,
    bool MicrophonePrivacyAllowed,
    bool HasCaptureDevice,
    string MicStatusDetail,
    string NetworkProfileLabel);

public static class FirewallAndPermissionsHelper
{
    public const string RuleNameInboundProgram = "HomeLine Inbound (Program)";
    public const string RuleNameOutboundProgram = "HomeLine Outbound (Program)";
    public const string RuleNameInboundTcp = "HomeLine Signaling TCP 45455";
    public const string RuleNameInboundUdp = "HomeLine Discovery UDP 45454";

    public static SystemDiagnosticsStatus InspectSystemHealth(ILogger? logger = null)
    {
        var fwPresent = CheckFirewallRulesPresent();
        var (isPublic, netLabel) = DetectNetworkProfileCategory();
        var (micPrivacyOk, hasCapDevice, micDetail) = CheckMicrophonePermissionAndDevices(logger);
        return new SystemDiagnosticsStatus(fwPresent, isPublic, micPrivacyOk, hasCapDevice, micDetail, netLabel);
    }

    public static bool CheckFirewallRulesPresent()
    {
        if (!OperatingSystem.IsWindows())
        {
            return true;
        }

        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "netsh",
                Arguments = $"advfirewall firewall show rule name=\"{RuleNameInboundProgram}\"",
                RedirectStandardOutput = true,
                RedirectStandardError = true,
                UseShellExecute = false,
                CreateNoWindow = true
            };

            using var proc = Process.Start(psi);
            if (proc is null) return false;
            var output = proc.StandardOutput.ReadToEnd();
            proc.WaitForExit(1500);
            return proc.ExitCode == 0 && output.Contains("Enabled:", StringComparison.OrdinalIgnoreCase);
        }
        catch
        {
            return false;
        }
    }

    public static (bool IsPublic, string Label) DetectNetworkProfileCategory()
    {
        if (!OperatingSystem.IsWindows())
        {
            return (false, "Private");
        }

        try
        {
            // NLM NetworkListManager CLSID: {DCB00C01-570F-4A9B-8D69-199FDBA5723B}
            var nlmType = Type.GetTypeFromCLSID(new Guid("DCB00C01-570F-4A9B-8D69-199FDBA5723B"));
            if (nlmType is not null)
            {
                dynamic? nlm = Activator.CreateInstance(nlmType);
                if (nlm is not null)
                {
                    try
                    {
                        var hasPublic = false;
                        var hasPrivate = false;
                        var hasDomain = false;
                        var networks = nlm.GetNetworks(1); // NLM_ENUM_NETWORK_CONNECTED = 1
                        foreach (var net in networks)
                        {
                            int cat = (int)net.GetCategory();
                            if (cat == 0) hasPublic = true;
                            else if (cat == 1) hasPrivate = true;
                            else if (cat == 2) hasDomain = true;
                        }

                        if (hasDomain) return (false, "Domain");
                        if (hasPrivate && !hasPublic) return (false, "Private");
                        if (hasPublic) return (true, "Public (Firewall rules cover all profiles)");
                    }
                    finally
                    {
                        Marshal.ReleaseComObject(nlm);
                    }
                }
            }
        }
        catch
        {
            // Fallback gracefully
        }

        return (false, "Unknown");
    }

    public static (bool PrivacyAllowed, bool HasCaptureDevice, string Detail) CheckMicrophonePermissionAndDevices(ILogger? logger = null)
    {
        if (!OperatingSystem.IsWindows())
        {
            return (true, true, "OK");
        }

        var privacyAllowed = true;
        try
        {
            using var hklm = Registry.LocalMachine.OpenSubKey(@"SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone");
            var machineVal = hklm?.GetValue("Value")?.ToString();
            if (string.Equals(machineVal, "Deny", StringComparison.OrdinalIgnoreCase))
            {
                privacyAllowed = false;
            }

            using var hkcu = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone");
            var userVal = hkcu?.GetValue("Value")?.ToString();
            if (string.Equals(userVal, "Deny", StringComparison.OrdinalIgnoreCase))
            {
                privacyAllowed = false;
            }

            using var nonPackaged = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone\NonPackaged");
            var desktopVal = nonPackaged?.GetValue("Value")?.ToString();
            if (string.Equals(desktopVal, "Deny", StringComparison.OrdinalIgnoreCase))
            {
                privacyAllowed = false;
            }
        }
        catch
        {
            // Continue with live WASAPI probe
        }

        if (!privacyAllowed)
        {
            return (false, true, "Windows Microphone privacy blocks desktop apps. Enable \"Let desktop apps access your microphone\".");
        }

        try
        {
            using var enumerator = new MMDeviceEnumerator();
            var devices = enumerator.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active);
            if (devices.Count == 0)
            {
                return (true, false, "No active microphone detected. Plug in a microphone or headset.");
            }

            // Probe opening shared-mode AudioClient on default communications capture device to catch silent access denials
            var def = enumerator.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Communications);
            using var client = def.CreateAudioClient();
            _ = client.MixFormat;
            return (true, true, $"Ready ({def.FriendlyName})");
        }
        catch (UnauthorizedAccessException)
        {
            return (false, true, "Windows blocked microphone access for desktop apps. Open Microphone privacy settings to allow access.");
        }
        catch (COMException ex) when (ex.HResult == unchecked((int)0x80070005) || ex.HResult == unchecked((int)0x88890004))
        {
            logger?.LogWarning(ex, "WASAPI microphone check failed");
            return (false, true, "Microphone access denied by Windows privacy policy.");
        }
        catch (Exception ex)
        {
            logger?.LogDebug(ex, "Microphone probe warning");
            return (true, false, $"Microphone not ready: {ex.Message}");
        }
    }

    public static async Task<bool> AddFirewallRulesElevatedAsync(ILogger? logger = null)
    {
        var exePath = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exePath) || !OperatingSystem.IsWindows())
        {
            return false;
        }

        var safeExe = exePath.Replace("\"", "\\\"");
        var commands = string.Join(" & ",
            $"netsh advfirewall firewall delete rule name=\"{RuleNameInboundProgram}\"",
            $"netsh advfirewall firewall delete rule name=\"{RuleNameOutboundProgram}\"",
            $"netsh advfirewall firewall delete rule name=\"{RuleNameInboundTcp}\"",
            $"netsh advfirewall firewall delete rule name=\"{RuleNameInboundUdp}\"",
            $"netsh advfirewall firewall add rule name=\"{RuleNameInboundProgram}\" dir=in action=allow program=\"{safeExe}\" enable=yes profile=any",
            $"netsh advfirewall firewall add rule name=\"{RuleNameOutboundProgram}\" dir=out action=allow program=\"{safeExe}\" enable=yes profile=any",
            $"netsh advfirewall firewall add rule name=\"{RuleNameInboundTcp}\" dir=in action=allow protocol=TCP localport=45455 enable=yes profile=any",
            $"netsh advfirewall firewall add rule name=\"{RuleNameInboundUdp}\" dir=in action=allow protocol=UDP localport=45454 enable=yes profile=any");

        try
        {
            var psi = new ProcessStartInfo
            {
                FileName = "cmd.exe",
                Arguments = $"/c \"{commands}\"",
                UseShellExecute = true,
                Verb = "runas",
                WindowStyle = ProcessWindowStyle.Hidden
            };

            using var proc = Process.Start(psi);
            if (proc is null) return false;
            await proc.WaitForExitAsync().ConfigureAwait(false);
            logger?.LogInformation("Elevated firewall configuration exited with code {Code}", proc.ExitCode);
            return CheckFirewallRulesPresent();
        }
        catch (Exception ex)
        {
            logger?.LogWarning(ex, "User cancelled or failed elevated Windows Firewall setup");
            return false;
        }
    }

    public static void OpenWindowsMicrophonePrivacySettings()
    {
        try
        {
            Process.Start(new ProcessStartInfo("ms-settings:privacy-microphone") { UseShellExecute = true });
        }
        catch
        {
            // Ignore on older Windows
        }
    }
}
