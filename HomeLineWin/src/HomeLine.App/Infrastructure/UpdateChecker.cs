using System.Diagnostics;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Runtime.InteropServices;
using System.Text.Json;
using HomeLine.Protocol;

namespace HomeLine.App.Infrastructure;

public sealed record AvailableUpdateInfo(
    string VersionName,
    string DownloadUrl,
    string? AssetName);

public static class UpdateChecker
{
    private const long CheckCooldownSeconds = 24L * 60L * 60L;

    public static async Task<AvailableUpdateInfo?> CheckIfDueAsync(
        AppStorage storage,
        bool manualForce,
        CancellationToken ct = default)
    {
        var nowSec = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        if (!manualForce && nowSec - storage.Settings.LastUpdateCheckEpochSeconds < CheckCooldownSeconds)
        {
            return null;
        }

        storage.UpdateSettings(s => s.LastUpdateCheckEpochSeconds = nowSec);

        try
        {
            using var client = new HttpClient
            {
                Timeout = TimeSpan.FromSeconds(5)
            };
            client.DefaultRequestHeaders.UserAgent.Add(
                new ProductInfoHeaderValue("HomeLine-Windows", ProtocolConstants.GetAppVersion()));
            client.DefaultRequestHeaders.Accept.Add(
                new MediaTypeWithQualityHeaderValue("application/vnd.github+json"));

            using var resp = await client.GetAsync(ProtocolConstants.LatestReleaseApiUrl, ct).ConfigureAwait(false);
            if (!resp.IsSuccessStatusCode)
            {
                return null;
            }

            var json = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
            using var doc = JsonDocument.Parse(json);
            var root = doc.RootElement;
            if (!root.TryGetProperty("tag_name", out var tagEl) || tagEl.ValueKind != JsonValueKind.String)
            {
                return null;
            }

            var tagName = (tagEl.GetString() ?? string.Empty).Trim();
            var remoteVersion = tagName.TrimStart('v', 'V');
            var localVersion = ProtocolConstants.GetAppVersion();

            if (!IsNewerSemVer(remoteVersion, localVersion))
            {
                return null;
            }

            if (!manualForce &&
                string.Equals(storage.Settings.DismissedUpdateVersion, remoteVersion, StringComparison.OrdinalIgnoreCase))
            {
                return null;
            }

            var htmlUrl = root.TryGetProperty("html_url", out var htmlEl) && htmlEl.ValueKind == JsonValueKind.String
                ? htmlEl.GetString()
                : $"https://github.com/{ProtocolConstants.GitHubOwner}/{ProtocolConstants.GitHubRepo}/releases/latest";

            string? bestUrl = null;
            string? bestAsset = null;
            var isArm64 = RuntimeInformation.ProcessArchitecture == Architecture.Arm64;
            var archHint = isArm64 ? "-windows-arm64-" : "-windows-x64-";

            if (root.TryGetProperty("assets", out var assetsEl) && assetsEl.ValueKind == JsonValueKind.Array)
            {
                foreach (var asset in assetsEl.EnumerateArray())
                {
                    var name = asset.TryGetProperty("name", out var nEl) ? nEl.GetString() : null;
                    var dl = asset.TryGetProperty("browser_download_url", out var dEl) ? dEl.GetString() : null;
                    if (string.IsNullOrEmpty(name) || string.IsNullOrEmpty(dl))
                    {
                        continue;
                    }

                    if (name.EndsWith("-setup.exe", StringComparison.OrdinalIgnoreCase))
                    {
                        if (name.Contains(archHint, StringComparison.OrdinalIgnoreCase))
                        {
                            bestUrl = dl;
                            bestAsset = name;
                            break;
                        }

                        bestUrl ??= dl;
                        bestAsset ??= name;
                    }
                }
            }

            return new AvailableUpdateInfo(remoteVersion, bestUrl ?? htmlUrl!, bestAsset);
        }
        catch
        {
            // Expected on offline local WiFi networks
            return null;
        }
    }

    public static bool IsNewerSemVer(string remote, string current)
    {
        var r = ParseSemVer(remote);
        var c = ParseSemVer(current);
        if (r.Major != c.Major) return r.Major > c.Major;
        if (r.Minor != c.Minor) return r.Minor > c.Minor;
        return r.Patch > c.Patch;
    }

    private static (int Major, int Minor, int Patch) ParseSemVer(string version)
    {
        var core = version.TrimStart('v', 'V').Split('-', '+')[0];
        var parts = core.Split('.');
        var maj = parts.Length > 0 && int.TryParse(parts[0], out var a) ? a : 0;
        var min = parts.Length > 1 && int.TryParse(parts[1], out var b) ? b : 0;
        var pat = parts.Length > 2 && int.TryParse(parts[2], out var c) ? c : 0;
        return (maj, min, pat);
    }

    public static void OpenDownloadUrl(string url)
    {
        try
        {
            Process.Start(new ProcessStartInfo(url) { UseShellExecute = true });
        }
        catch
        {
            // Ignore
        }
    }
}
