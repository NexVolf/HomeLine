import Foundation

public struct AppUpdateInfo: Equatable, Sendable {
    public let version: String
    public let dmgUrl: String
    public let notes: String

    public init(version: String, dmgUrl: String, notes: String) {
        self.version = version
        self.dmgUrl = dmgUrl
        self.notes = notes
    }
}

/// Checks GitHub Releases for a newer HomeLine macOS DMG when triggered from the UI.
/// Never runs continuously in the background and sends no user, peer, or call data.
public enum UpdateChecker {
    private static let latestReleaseURL = "https://api.github.com/repos/NexVolf/HomeLine/releases/latest"
    public static let checkIntervalSeconds: TimeInterval = 24 * 60 * 60

    public static func currentAppVersion() -> String {
        let raw = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String
        let clean = raw?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return clean.isEmpty ? "1.0.0" : clean
    }

    public static func checkLatestUpdate(currentVersion: String = currentAppVersion()) async -> AppUpdateInfo? {
        guard let url = URL(string: latestReleaseURL) else { return nil }
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 5.0)
        req.httpMethod = "GET"
        req.setValue("application/vnd.github+json", forHTTPHeaderField: "Accept")
        req.setValue("HomeLine-macOS/\(currentVersion)", forHTTPHeaderField: "User-Agent")

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 5.0
        cfg.timeoutIntervalForResource = 5.0
        let session = URLSession(configuration: cfg)
        defer { session.finishTasksAndInvalidate() }

        do {
            let (data, response) = try await session.data(for: req)
            guard let http = response as? HTTPURLResponse, http.statusCode == 200 else {
                return nil
            }
            return parseReleaseData(data, currentVersion: currentVersion)
        } catch {
            return nil
        }
    }

    public static func parseReleaseData(_ data: Data, currentVersion: String) -> AppUpdateInfo? {
        guard let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }
        if (obj["draft"] as? Bool) == true || (obj["prerelease"] as? Bool) == true {
            return nil
        }
        guard let rawTag = obj["tag_name"] as? String else { return nil }
        let trimmed = rawTag.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanVersion: String
        if trimmed.hasPrefix("v") || trimmed.hasPrefix("V") {
            cleanVersion = String(trimmed.dropFirst()).trimmingCharacters(in: .whitespacesAndNewlines)
        } else {
            cleanVersion = trimmed
        }
        guard !cleanVersion.isEmpty, isNewerVersion(cleanVersion, than: currentVersion) else {
            return nil
        }

        guard let assets = obj["assets"] as? [[String: Any]] else { return nil }
        var dmgURL: String?
        for asset in assets {
            guard let name = (asset["name"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
                  let download = (asset["browser_download_url"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) else {
                continue
            }
            if name.lowercased().hasSuffix(".dmg"),
               download.lowercased().hasPrefix("https://") {
                dmgURL = download
                break
            }
        }
        guard let resolvedDmgURL = dmgURL else { return nil }
        let notes = (obj["body"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        return AppUpdateInfo(version: cleanVersion, dmgUrl: resolvedDmgURL, notes: notes)
    }

    public static func isNewerVersion(_ candidate: String, than current: String) -> Bool {
        guard let candParts = parseVersionParts(candidate),
              let currParts = parseVersionParts(current) else {
            return false
        }
        let maxLen = max(candParts.count, currParts.count)
        for idx in 0..<maxLen {
            let a = idx < candParts.count ? candParts[idx] : 0
            let b = idx < currParts.count ? currParts[idx] : 0
            if a != b { return a > b }
        }
        return false
    }

    public static func parseVersionParts(_ raw: String) -> [Int]? {
        var cleaned = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleaned.hasPrefix("v") || cleaned.hasPrefix("V") {
            cleaned = String(cleaned.dropFirst())
        }
        if let dash = cleaned.firstIndex(of: "-") {
            cleaned = String(cleaned[..<dash])
        }
        if let plus = cleaned.firstIndex(of: "+") {
            cleaned = String(cleaned[..<plus])
        }
        cleaned = cleaned.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleaned.isEmpty else { return nil }
        let parts = cleaned.split(separator: ".", omittingEmptySubsequences: false)
        var nums: [Int] = []
        nums.reserveCapacity(parts.count)
        for seg in parts {
            guard let val = Int(seg), val >= 0 else { return nil }
            nums.append(val)
        }
        return nums
    }
}
