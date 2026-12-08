using System.IO;
using System.Text.Json;
using System.Text.Json.Serialization;
using HomeLine.Protocol;

namespace HomeLine.App.Infrastructure;

public sealed class HomeLineSettingsData
{
    public int SchemaVersion { get; set; } = 1;
    public string DeviceUuid { get; set; } = string.Empty;
    public string DisplayName { get; set; } = string.Empty;
    public bool HasCustomName { get; set; }
    public string AvatarColor { get; set; } = "#1C1C1E";
    public bool OnboardingCompleted { get; set; }

    public bool RingtoneEnabled { get; set; } = true;
    public string RingtonePath { get; set; } = string.Empty;
    public string RingtoneTitle { get; set; } = "HomeLine Classic";
    public float RingtoneVolume { get; set; } = 0.85f;
    public bool RingtoneOnDefaultAndSelectedDevice { get; set; } = true;

    public bool DndEnabled { get; set; }
    public BatteryMode BatteryMode { get; set; } = BatteryMode.Balanced;
    public AdapterPreferenceMode AdapterPreference { get; set; } = AdapterPreferenceMode.PhysicalFirst;
    public bool EchoReductionEnabled { get; set; } = true;

    public string? PreferredInputDeviceId { get; set; }
    public string? PreferredOutputDeviceId { get; set; }
    public bool SlideToAnswerPopup { get; set; }
    public bool StartAtLogin { get; set; } = true;

    public long LastUpdateCheckEpochSeconds { get; set; }
    public string DismissedUpdateVersion { get; set; } = string.Empty;
}

public sealed class SavedContact
{
    public string Uuid { get; set; } = string.Empty;
    public string DisplayName { get; set; } = string.Empty;
    public string? Nickname { get; set; }
    public string? AvatarColor { get; set; }
    public bool IsFavorite { get; set; }
    public bool IsMuted { get; set; }
    public bool IsBlocked { get; set; }
    public string? LastKnownIp { get; set; }
    public ushort LastKnownPort { get; set; } = ProtocolConstants.TcpSignalingPort;
    public long LastSeenEpochMs { get; set; }
}

public sealed class ContactsStoreData
{
    public int SchemaVersion { get; set; } = 1;
    public List<SavedContact> Contacts { get; set; } = [];
}

public sealed class HistoryStoreData
{
    public int SchemaVersion { get; set; } = 1;
    public List<CallHistoryRecord> Entries { get; set; } = [];
}

public sealed class CachedPeerEntry
{
    public string Uuid { get; set; } = string.Empty;
    public string Name { get; set; } = string.Empty;
    public List<string> Ips { get; set; } = [];
    public ushort Port { get; set; } = ProtocolConstants.TcpSignalingPort;
    public long LastSeenEpochMs { get; set; }
}

public sealed class PeerCacheStoreData
{
    public int SchemaVersion { get; set; } = 1;
    public List<CachedPeerEntry> Peers { get; set; } = [];
}

public sealed class AppStorage
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = true,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull
    };

    private readonly object _sync = new();
    private readonly string _baseDir;

    public string SettingsPath { get; }
    public string ContactsPath { get; }
    public string HistoryPath { get; }
    public string PeerCachePath { get; }
    public string RecordingsDirectory { get; }

    public HomeLineSettingsData Settings { get; private set; } = new();
    public List<SavedContact> Contacts { get; private set; } = [];
    public List<CallHistoryRecord> History { get; private set; } = [];
    public List<CachedPeerEntry> CachedPeers { get; private set; } = [];

    public AppStorage(string? appDataOverride = null)
    {
        _baseDir = appDataOverride ?? Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
            "HomeLine");
        Directory.CreateDirectory(_baseDir);

        SettingsPath = Path.Combine(_baseDir, "settings.json");
        ContactsPath = Path.Combine(_baseDir, "contacts.json");
        HistoryPath = Path.Combine(_baseDir, "history.json");
        PeerCachePath = Path.Combine(_baseDir, "peer_cache.json");

        var musicDir = Environment.GetFolderPath(Environment.SpecialFolder.MyMusic);
        if (string.IsNullOrWhiteSpace(musicDir))
        {
            musicDir = _baseDir;
        }
        RecordingsDirectory = Path.Combine(musicDir, "HomeLine Recordings");
        Directory.CreateDirectory(RecordingsDirectory);

        LoadAll();
    }

    public void LoadAll()
    {
        lock (_sync)
        {
            Settings = LoadJsonOrDefault<HomeLineSettingsData>(SettingsPath) ?? new HomeLineSettingsData();
            MigrateSettings(Settings);

            if (string.IsNullOrWhiteSpace(Settings.DeviceUuid))
            {
                Settings.DeviceUuid = Guid.NewGuid().ToString("D").ToLowerInvariant();
            }

            if (string.IsNullOrWhiteSpace(Settings.DisplayName))
            {
                Settings.DisplayName = SanitizeDisplayName(Environment.MachineName, "Windows PC");
            }

            if (ProtocolConstants.NormalizeHexColor(Settings.AvatarColor) is null)
            {
                Settings.AvatarColor = ProtocolConstants.DefaultAvatarColor(Settings.DeviceUuid);
            }

            var contactsWrapper = LoadJsonOrDefault<ContactsStoreData>(ContactsPath);
            Contacts = contactsWrapper?.Contacts ?? [];

            var historyWrapper = LoadJsonOrDefault<HistoryStoreData>(HistoryPath);
            History = (historyWrapper?.Entries ?? [])
                .OrderByDescending(static e => e.TimestampMs)
                .Take(ProtocolConstants.MaxHistoryEntries)
                .ToList();

            var cacheWrapper = LoadJsonOrDefault<PeerCacheStoreData>(PeerCachePath);
            CachedPeers = cacheWrapper?.Peers ?? [];

            SaveAtomicLocked(SettingsPath, Settings);
        }
    }

    public void UpdateSettings(Action<HomeLineSettingsData> mutate)
    {
        lock (_sync)
        {
            mutate(Settings);
            Settings.DisplayName = SanitizeDisplayName(Settings.DisplayName, "Windows PC");
            Settings.RingtoneVolume = Math.Clamp(Settings.RingtoneVolume, 0f, 1f);
            SaveAtomicLocked(SettingsPath, Settings);
        }
    }

    public void AddOrUpdateContactFromDiscovery(DiscoveredPeer peer)
    {
        lock (_sync)
        {
            var existing = Contacts.FirstOrDefault(c => string.Equals(c.Uuid, peer.Uuid, StringComparison.Ordinal));
            if (existing is null)
            {
                Contacts.Add(new SavedContact
                {
                    Uuid = peer.Uuid,
                    DisplayName = peer.Name,
                    AvatarColor = peer.AvatarColor ?? ProtocolConstants.DefaultAvatarColor(peer.Uuid),
                    LastKnownIp = peer.Ip,
                    LastKnownPort = peer.Port,
                    LastSeenEpochMs = peer.LastSeenAt.ToUnixTimeMilliseconds()
                });
            }
            else
            {
                existing.DisplayName = peer.Name;
                if (!string.IsNullOrEmpty(peer.AvatarColor))
                {
                    existing.AvatarColor = peer.AvatarColor;
                }
                existing.LastKnownIp = peer.Ip;
                existing.LastKnownPort = peer.Port;
                existing.LastSeenEpochMs = peer.LastSeenAt.ToUnixTimeMilliseconds();
            }

            SaveAtomicLocked(ContactsPath, new ContactsStoreData { Contacts = Contacts });
            UpsertPeerCacheLocked(peer);
        }
    }

    public void MutateContact(string uuid, Action<SavedContact> mutate)
    {
        lock (_sync)
        {
            var contact = Contacts.FirstOrDefault(c => string.Equals(c.Uuid, uuid, StringComparison.Ordinal));
            if (contact is null)
            {
                contact = new SavedContact
                {
                    Uuid = uuid,
                    DisplayName = "Unknown Peer",
                    AvatarColor = ProtocolConstants.DefaultAvatarColor(uuid)
                };
                Contacts.Add(contact);
            }

            mutate(contact);
            SaveAtomicLocked(ContactsPath, new ContactsStoreData { Contacts = Contacts });
        }
    }

    public void DeleteContact(string uuid)
    {
        lock (_sync)
        {
            if (Contacts.RemoveAll(c => string.Equals(c.Uuid, uuid, StringComparison.Ordinal)) > 0)
            {
                SaveAtomicLocked(ContactsPath, new ContactsStoreData { Contacts = Contacts });
            }
        }
    }

    public bool IsBlocked(string uuid)
    {
        lock (_sync)
        {
            return Contacts.Any(c => string.Equals(c.Uuid, uuid, StringComparison.Ordinal) && c.IsBlocked);
        }
    }

    public bool IsMutedContact(string uuid)
    {
        lock (_sync)
        {
            return Contacts.Any(c => string.Equals(c.Uuid, uuid, StringComparison.Ordinal) && c.IsMuted);
        }
    }

    public string ResolveContactDisplayName(string uuid, string fallback)
    {
        lock (_sync)
        {
            var contact = Contacts.FirstOrDefault(c => string.Equals(c.Uuid, uuid, StringComparison.Ordinal));
            if (contact is not null && !string.IsNullOrWhiteSpace(contact.Nickname))
            {
                return contact.Nickname;
            }
            return string.IsNullOrWhiteSpace(fallback) ? (contact?.DisplayName ?? "HomeLine User") : fallback;
        }
    }

    public void AddHistoryEntry(CallHistoryRecord record)
    {
        lock (_sync)
        {
            History.Insert(0, record);
            if (History.Count > ProtocolConstants.MaxHistoryEntries)
            {
                History.RemoveRange(ProtocolConstants.MaxHistoryEntries, History.Count - ProtocolConstants.MaxHistoryEntries);
            }

            SaveAtomicLocked(HistoryPath, new HistoryStoreData { Entries = History });
        }
    }

    public void DeleteHistoryEntry(string entryId)
    {
        lock (_sync)
        {
            if (History.RemoveAll(h => string.Equals(h.Id, entryId, StringComparison.Ordinal)) > 0)
            {
                SaveAtomicLocked(HistoryPath, new HistoryStoreData { Entries = History });
            }
        }
    }

    public void ClearHistory()
    {
        lock (_sync)
        {
            History.Clear();
            SaveAtomicLocked(HistoryPath, new HistoryStoreData { Entries = History });
        }
    }

    public IReadOnlyList<string> GetAllKnownOfflineIps()
    {
        lock (_sync)
        {
            var ips = new HashSet<string>(StringComparer.Ordinal);
            foreach (var c in Contacts)
            {
                if (SignalingCodec.IsValidIPv4(c.LastKnownIp)) ips.Add(c.LastKnownIp!);
            }
            foreach (var p in CachedPeers)
            {
                foreach (var ip in p.Ips)
                {
                    if (SignalingCodec.IsValidIPv4(ip)) ips.Add(ip);
                }
            }
            return ips.ToList();
        }
    }

    private void UpsertPeerCacheLocked(DiscoveredPeer peer)
    {
        var entry = CachedPeers.FirstOrDefault(p => string.Equals(p.Uuid, peer.Uuid, StringComparison.Ordinal));
        var ips = peer.AllIps.Count > 0 ? peer.AllIps.ToList() : [peer.Ip];
        if (entry is null)
        {
            CachedPeers.Add(new CachedPeerEntry
            {
                Uuid = peer.Uuid,
                Name = peer.Name,
                Ips = ips,
                Port = peer.Port,
                LastSeenEpochMs = peer.LastSeenAt.ToUnixTimeMilliseconds()
            });
        }
        else
        {
            entry.Name = peer.Name;
            entry.Ips = ips;
            entry.Port = peer.Port;
            entry.LastSeenEpochMs = peer.LastSeenAt.ToUnixTimeMilliseconds();
        }

        if (CachedPeers.Count > 100)
        {
            CachedPeers = CachedPeers.OrderByDescending(static p => p.LastSeenEpochMs).Take(100).ToList();
        }

        SaveAtomicLocked(PeerCachePath, new PeerCacheStoreData { Peers = CachedPeers });
    }

    private static void MigrateSettings(HomeLineSettingsData settings)
    {
        if (settings.SchemaVersion < 1)
        {
            settings.SchemaVersion = 1;
        }
    }

    private static string SanitizeDisplayName(string raw, string fallback)
    {
        var cleaned = (raw ?? string.Empty).Replace(".local", "", StringComparison.OrdinalIgnoreCase).Trim();
        if (string.IsNullOrEmpty(cleaned))
        {
            cleaned = fallback;
        }
        return cleaned.Length > ProtocolConstants.MaxDisplayNameChars
            ? cleaned[..ProtocolConstants.MaxDisplayNameChars]
            : cleaned;
    }

    private static T? LoadJsonOrDefault<T>(string path) where T : class
    {
        if (!File.Exists(path))
        {
            return null;
        }

        try
        {
            var json = File.ReadAllText(path);
            return JsonSerializer.Deserialize<T>(json, JsonOptions);
        }
        catch
        {
            return null;
        }
    }

    private static void SaveAtomicLocked<T>(string targetPath, T value)
    {
        var tmpPath = targetPath + ".tmp";
        var bakPath = targetPath + ".bak";
        var json = JsonSerializer.Serialize(value, JsonOptions);
        File.WriteAllText(tmpPath, json);

        if (File.Exists(targetPath))
        {
            try
            {
                File.Replace(tmpPath, targetPath, bakPath, ignoreMetadataErrors: true);
                if (File.Exists(bakPath))
                {
                    File.Delete(bakPath);
                }
                return;
            }
            catch
            {
                // Fallback to overwrite move
            }
        }

        File.Move(tmpPath, targetPath, overwrite: true);
    }
}
