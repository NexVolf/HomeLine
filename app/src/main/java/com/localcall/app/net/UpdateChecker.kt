package com.localcall.app.net

import com.localcall.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub Releases for a newer HomeLine Android APK.
 * Only sends an unauthenticated GET request to api.github.com when the foreground UI
 * triggers a check; never runs in the background service and never transmits local user data.
 */
object UpdateChecker {
    private const val LATEST_RELEASE_URL =
        "https://api.github.com/repos/NexVolf/HomeLine/releases/latest"
    private const val TIMEOUT_MS = 5_000
    const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1_000L

    data class Update(
        val version: String,
        val apkUrl: String,
        val notes: String
    )

    suspend fun checkLatestUpdate(
        currentVersion: String = BuildConfig.VERSION_NAME
    ): Update? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(LATEST_RELEASE_URL)
            conn = (url.openConnection() as? HttpURLConnection) ?: return@withContext null
            conn.requestMethod = "GET"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.useCaches = false
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.setRequestProperty("User-Agent", "HomeLine-Android/$currentVersion")

            if (conn.responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext null
            }

            val bodyText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseReleaseJson(bodyText, currentVersion)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun parseReleaseJson(rawJson: String, currentVersion: String): Update? {
        return runCatching {
            val obj = JSONObject(rawJson)
            if (obj.optBoolean("draft", false) || obj.optBoolean("prerelease", false)) {
                return@runCatching null
            }
            val rawTag = obj.optString("tag_name").trim()
            val cleanVersion = rawTag.removePrefix("v").removePrefix("V").trim()
            if (cleanVersion.isEmpty() || !isNewerVersion(cleanVersion, currentVersion)) {
                return@runCatching null
            }

            val assets = obj.optJSONArray("assets") ?: return@runCatching null
            var apkUrl: String? = null
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name").trim()
                val downloadUrl = asset.optString("browser_download_url").trim()
                if (assetName.endsWith(".apk", ignoreCase = true) &&
                    downloadUrl.startsWith("https://", ignoreCase = true)
                ) {
                    apkUrl = downloadUrl
                    break
                }
            }
            val resolvedUrl = apkUrl ?: return@runCatching null
            val notes = obj.optString("body").trim()
            Update(version = cleanVersion, apkUrl = resolvedUrl, notes = notes)
        }.getOrNull()
    }

    internal fun isNewerVersion(candidate: String, current: String): Boolean {
        val candParts = parseVersionParts(candidate) ?: return false
        val currParts = parseVersionParts(current) ?: return false
        val maxLen = maxOf(candParts.size, currParts.size)
        for (i in 0 until maxLen) {
            val a = candParts.getOrElse(i) { 0 }
            val b = currParts.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }

    internal fun parseVersionParts(raw: String): List<Int>? {
        val core = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (core.isEmpty()) return null
        val segments = core.split('.')
        val parsed = ArrayList<Int>(segments.size)
        for (seg in segments) {
            val num = seg.toIntOrNull() ?: return null
            if (num < 0) return null
            parsed.add(num)
        }
        return parsed
    }
}
