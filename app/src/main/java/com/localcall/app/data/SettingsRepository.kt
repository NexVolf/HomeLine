package com.localcall.app.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.localcall.app.model.BatteryMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

private val Context.localCallDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "localcall_settings"
)

data class UserSettings(
    val deviceUuid: String = "",
    val displayName: String = "",
    val onboardingCompleted: Boolean = false,
    val ringtoneEnabled: Boolean = true,
    val ringtoneUri: String = "",
    val ringtoneTitle: String = "Default Ringtone",
    val ringtoneVolume: Float = 0.85f,
    val vibrationEnabled: Boolean = true,
    val dndEnabled: Boolean = false,
    val batteryMode: BatteryMode = BatteryMode.BALANCED,
    val avatarColor: String = "#1C1C1E",
    val askBeforeRecording: Boolean = false,
    val lastUpdateCheckMs: Long = 0L,
    val dismissedUpdateVersion: String = ""
)

class SettingsRepository(context: Context) {
    private val appContext = context.applicationContext
    private val dataStore = appContext.localCallDataStore

    @Volatile
    private var memCache: UserSettings? = null

    private object Keys {
        val DEVICE_UUID = stringPreferencesKey("device_uuid")
        val DISPLAY_NAME = stringPreferencesKey("display_name")
        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val RINGTONE_ENABLED = booleanPreferencesKey("ringtone_enabled")
        val RINGTONE_URI = stringPreferencesKey("ringtone_uri")
        val RINGTONE_TITLE = stringPreferencesKey("ringtone_title")
        val RINGTONE_VOLUME = floatPreferencesKey("ringtone_volume")
        val VIBRATION_ENABLED = booleanPreferencesKey("vibration_enabled")
        val DND_ENABLED = booleanPreferencesKey("dnd_enabled")
        val BATTERY_MODE = stringPreferencesKey("battery_mode")
        val AVATAR_COLOR = stringPreferencesKey("avatar_color")
        val ASK_BEFORE_RECORDING = booleanPreferencesKey("ask_before_recording")
        val LAST_UPDATE_CHECK_MS = longPreferencesKey("last_update_check_ms")
        val DISMISSED_UPDATE_VERSION = stringPreferencesKey("dismissed_update_version")
    }

    val settingsFlow: Flow<UserSettings> = dataStore.data.map { prefs ->
        UserSettings(
            deviceUuid = prefs[Keys.DEVICE_UUID].orEmpty(),
            displayName = prefs[Keys.DISPLAY_NAME] ?: defaultDeviceName(),
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            ringtoneEnabled = prefs[Keys.RINGTONE_ENABLED] ?: true,
            ringtoneUri = prefs[Keys.RINGTONE_URI].orEmpty(),
            ringtoneTitle = prefs[Keys.RINGTONE_TITLE] ?: "Default Ringtone",
            ringtoneVolume = (prefs[Keys.RINGTONE_VOLUME] ?: 0.85f).coerceIn(0f, 1f),
            vibrationEnabled = prefs[Keys.VIBRATION_ENABLED] ?: true,
            dndEnabled = prefs[Keys.DND_ENABLED] ?: false,
            batteryMode = BatteryMode.fromStored(prefs[Keys.BATTERY_MODE]),
            avatarColor = normalizeHexColor(prefs[Keys.AVATAR_COLOR]) ?: "#1C1C1E",
            askBeforeRecording = prefs[Keys.ASK_BEFORE_RECORDING] ?: false,
            lastUpdateCheckMs = prefs[Keys.LAST_UPDATE_CHECK_MS] ?: 0L,
            dismissedUpdateVersion = prefs[Keys.DISMISSED_UPDATE_VERSION].orEmpty()
        )
    }.onEach { snapshot ->
        if (snapshot.deviceUuid.isNotBlank() || memCache == null) {
            memCache = snapshot
        }
    }

    /**
     * Zero-I/O in-memory snapshot for sub-millisecond INVITE popup dispatch (<200ms requirement).
     */
    fun fastCachedSettings(): UserSettings = memCache ?: UserSettings(displayName = defaultDeviceName())

    suspend fun ensureDeviceUuid(): String {
        memCache?.deviceUuid?.takeIf { it.isNotBlank() }?.let { return it }
        val current = dataStore.data.first()[Keys.DEVICE_UUID]
        if (!current.isNullOrBlank()) return current

        var resolved = ""
        dataStore.edit { prefs ->
            val existing = prefs[Keys.DEVICE_UUID]
            resolved = if (!existing.isNullOrBlank()) {
                existing
            } else {
                UUID.randomUUID().toString().also { prefs[Keys.DEVICE_UUID] = it }
            }
            if (prefs[Keys.DISPLAY_NAME].isNullOrBlank()) {
                prefs[Keys.DISPLAY_NAME] = defaultDeviceName()
            }
            if (prefs[Keys.AVATAR_COLOR].isNullOrBlank()) {
                prefs[Keys.AVATAR_COLOR] = defaultAvatarColorForUuid(resolved)
            }
        }
        return resolved
    }

    suspend fun currentSettings(): UserSettings {
        val uuid = ensureDeviceUuid()
        return settingsFlow.first().let {
            if (it.deviceUuid.isBlank()) it.copy(deviceUuid = uuid) else it
        }.also { memCache = it }
    }

    suspend fun setDisplayName(name: String) {
        val clean = name.trim().take(32)
        if (clean.isEmpty()) return
        ensureDeviceUuid()
        dataStore.edit { it[Keys.DISPLAY_NAME] = clean }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        ensureDeviceUuid()
        dataStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setRingtoneEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.RINGTONE_ENABLED] = enabled }
    }

    suspend fun setRingtoneSelection(uri: String, title: String) {
        dataStore.edit {
            it[Keys.RINGTONE_URI] = uri
            it[Keys.RINGTONE_TITLE] = title.ifBlank { "Custom Ringtone" }
            it[Keys.RINGTONE_ENABLED] = true
        }
    }

    suspend fun setRingtoneVolume(volume: Float) {
        dataStore.edit { it[Keys.RINGTONE_VOLUME] = volume.coerceIn(0f, 1f) }
    }

    suspend fun setVibrationEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.VIBRATION_ENABLED] = enabled }
    }

    suspend fun setDndEnabled(enabled: Boolean) {
        memCache = memCache?.copy(dndEnabled = enabled)
        dataStore.edit { it[Keys.DND_ENABLED] = enabled }
    }

    suspend fun setBatteryMode(mode: BatteryMode) {
        dataStore.edit { it[Keys.BATTERY_MODE] = mode.name }
    }

    suspend fun setAvatarColor(colorHex: String) {
        val clean = normalizeHexColor(colorHex) ?: return
        dataStore.edit { it[Keys.AVATAR_COLOR] = clean }
    }

    suspend fun setAskBeforeRecording(enabled: Boolean) {
        memCache = memCache?.copy(askBeforeRecording = enabled)
        dataStore.edit { it[Keys.ASK_BEFORE_RECORDING] = enabled }
    }

    suspend fun recordUpdateCheck(timestampMs: Long = System.currentTimeMillis()) {
        memCache = memCache?.copy(lastUpdateCheckMs = timestampMs)
        dataStore.edit { it[Keys.LAST_UPDATE_CHECK_MS] = timestampMs }
    }

    suspend fun setDismissedUpdateVersion(version: String) {
        val clean = version.trim()
        memCache = memCache?.copy(dismissedUpdateVersion = clean)
        dataStore.edit { it[Keys.DISMISSED_UPDATE_VERSION] = clean }
    }

    private fun normalizeHexColor(raw: String?): String? {
        val trimmed = raw?.trim()?.uppercase() ?: return null
        return if (Regex("^#[0-9A-F]{6}$").matches(trimmed)) trimmed else null
    }

    private fun defaultAvatarColorForUuid(uuid: String): String {
        val palette = listOf("#1C1C1E", "#3A3A3C", "#636366", "#28CD41", "#48484A")
        val idx = (uuid.hashCode() and 0x7fffffff) % palette.size
        return palette[idx]
    }

    /**
     * Copies a user-picked audio document into internal app storage so lock-screen ringtone
     * playback never loses SAF URI permission after reboot or process restart.
     */
    suspend fun copyPickedAudioToAppStorage(sourceUri: Uri): Pair<String, String>? =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = appContext.contentResolver
                val displayName = resolveDocumentDisplayName(sourceUri) ?: "Custom Audio"
                val ext = displayName.substringAfterLast('.', "m4a")
                    .filter { it.isLetterOrDigit() }
                    .take(6)
                    .ifEmpty { "audio" }
                val dir = File(appContext.filesDir, "ringtones")
                if (!dir.exists()) dir.mkdirs()
                dir.listFiles()?.forEach { old -> old.delete() }

                val targetFile = File(dir, "custom_ringtone_${System.currentTimeMillis()}.$ext")
                resolver.openInputStream(sourceUri)?.use { input ->
                    FileOutputStream(targetFile).use { output ->
                        input.copyTo(output)
                    }
                } ?: return@withContext null

                if (targetFile.length() <= 0L) {
                    targetFile.delete()
                    return@withContext null
                }
                Uri.fromFile(targetFile).toString() to displayName
            }.getOrNull()
        }

    private fun resolveDocumentDisplayName(uri: Uri): String? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx)
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return when {
            model.isEmpty() -> "Android Phone"
            model.startsWith(manufacturer, ignoreCase = true) -> model.take(32)
            else -> "$manufacturer $model".trim().take(32)
        }
    }
}
