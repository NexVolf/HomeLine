package com.localcall.app.ui.settings

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import com.localcall.app.ui.components.parseHexAvatarColor
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.RadioButtonChecked
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.SettingsVoice
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.BuildConfig
import com.localcall.app.data.UserSettings
import com.localcall.app.model.BatteryMode
import com.localcall.app.net.NetworkPorts
import com.localcall.app.net.PeerQrCodec
import com.localcall.app.net.UpdateChecker
import com.localcall.app.net.WifiStatus
import com.localcall.app.ui.components.InitialsAvatar
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.components.IosSectionHeader
import com.localcall.app.ui.theme.LocalCallColors
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: UserSettings,
    wifiStatus: WifiStatus,
    canUseFullScreenIntent: Boolean,
    popupIssuesCount: Int,
    onUpdateName: (String) -> Unit,
    onUpdateAvatarColor: (String) -> Unit,
    onToggleRingtone: (Boolean) -> Unit,
    onPickSystemRingtone: (uri: String, title: String) -> Unit,
    onPickCustomAudioUri: (Uri) -> Unit,
    onChangeRingtoneVolume: (Float) -> Unit,
    onTestRingtone: () -> Unit,
    onToggleVibration: (Boolean) -> Unit,
    onToggleDnd: (Boolean) -> Unit,
    onToggleAskBeforeRecording: (Boolean) -> Unit = {},
    onOpenRecordings: () -> Unit = {},
    onSelectBatteryMode: (BatteryMode) -> Unit,
    onOpenCallPopupHealth: () -> Unit,
    onOpenBatteryBackground: () -> Unit,
    onOpenAddManual: () -> Unit,
    onOpenDebugScreen: () -> Unit,
    availableUpdate: UpdateChecker.Update? = null,
    isCheckingUpdates: Boolean = false,
    updateStatusMessage: String? = null,
    onCheckForUpdates: () -> Unit = {},
    onOpenUpdateUrl: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var showRenameDialog by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }
    var copiedMessage by remember { mutableStateOf(false) }
    var versionTapCount by remember { mutableIntStateOf(0) }

    val ringtonePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        @Suppress("DEPRECATION")
        val pickedUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        } else {
            result.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        }
        if (pickedUri != null) {
            val title = runCatching {
                RingtoneManager.getRingtone(context, pickedUri)?.getTitle(context)
            }.getOrNull().orEmpty().ifBlank { "Selected Ringtone" }
            onPickSystemRingtone(pickedUri.toString(), title)
        } else {
            onPickSystemRingtone("", "Default Ringtone")
        }
    }

    val audioDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            onPickCustomAudioUri(uri)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalCallColors.Background),
        contentPadding = PaddingValues(bottom = 32.dp)
    ) {
        item {
            Text(
                text = "Settings",
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary,
                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 12.dp)
            )
        }

        // Identity + My QR + Manual Add
        item {
            IosSectionCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    InitialsAvatar(
                        name = settings.displayName,
                        seed = settings.deviceUuid,
                        size = 54.dp,
                        isOnline = wifiStatus.connected,
                        avatarColor = settings.avatarColor
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = settings.displayName,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = when {
                                wifiStatus.connected && wifiStatus.isHotspotHost -> "Hotspot active"
                                wifiStatus.connected -> "Connected over WiFi"
                                else -> "Not connected to WiFi"
                            },
                            fontSize = 13.sp,
                            color = if (wifiStatus.connected) LocalCallColors.TextSecondary else LocalCallColors.Red
                        )
                    }
                    IconButton(onClick = { showRenameDialog = true }) {
                        Icon(
                            imageVector = Icons.Outlined.Edit,
                            contentDescription = "Edit display name",
                            tint = LocalCallColors.TextPrimary
                        )
                    }
                }
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showQrDialog = true }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.QrCode2,
                        contentDescription = null,
                        tint = LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Show My QR Code",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = "Share Name, UUID & IP for manual setup",
                            fontSize = 12.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenAddManual)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.PersonAdd,
                        contentDescription = null,
                        tint = LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Add Contact Manually",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = "Connect by IP address or QR code payload",
                            fontSize = 12.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
            }
        }

        // Sounds, Ringtone Picker, Volume & Alerts
        item {
            Spacer(Modifier.height(14.dp))
            IosSectionHeader("Sounds & Incoming Calls")
            IosSectionCard {
                SettingsSwitchRow(
                    title = "Ringtone",
                    subtitle = settings.ringtoneTitle,
                    checked = settings.ringtoneEnabled,
                    onCheckedChange = onToggleRingtone
                )
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val currentUri = settings.ringtoneUri.takeIf { it.isNotBlank() }?.let {
                                runCatching { Uri.parse(it) }.getOrNull()
                            } ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
                            val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Select Call Ringtone")
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, currentUri)
                            }
                            runCatching { ringtonePickerLauncher.launch(intent) }
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MusicNote,
                        contentDescription = null,
                        tint = LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Choose Ringtone",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = settings.ringtoneTitle,
                            fontSize = 12.sp,
                            color = LocalCallColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { audioDocLauncher.launch(arrayOf("audio/*")) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AudioFile,
                        contentDescription = null,
                        tint = LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Choose Audio File",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = "Copied safely into app storage",
                            fontSize = 12.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
                IosDivider()
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Ringtone Volume",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = "${(settings.ringtoneVolume * 100f).roundToInt()}%",
                            fontSize = 13.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                    Slider(
                        value = settings.ringtoneVolume,
                        onValueChange = onChangeRingtoneVolume,
                        valueRange = 0.05f..1.0f,
                        colors = SliderDefaults.colors(
                            thumbColor = LocalCallColors.TextPrimary,
                            activeTrackColor = LocalCallColors.Green,
                            inactiveTrackColor = LocalCallColors.SurfaceMuted
                        )
                    )
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = onTestRingtone,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            tint = LocalCallColors.TextPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Test Ringtone", color = LocalCallColors.TextPrimary, fontWeight = FontWeight.Medium)
                    }
                }
                IosDivider()
                SettingsSwitchRow(
                    title = "Vibration",
                    subtitle = "Vibrate on calls even when phone is on silent",
                    checked = settings.vibrationEnabled,
                    onCheckedChange = onToggleVibration
                )
                IosDivider()
                SettingsSwitchRow(
                    title = "Do Not Disturb",
                    subtitle = "Reject incoming calls silently and log as missed",
                    checked = settings.dndEnabled,
                    onCheckedChange = onToggleDnd
                )
                IosDivider()
                SettingsSwitchRow(
                    title = "Ask Before Recording",
                    subtitle = "Show confirmation before recording a call",
                    checked = settings.askBeforeRecording,
                    onCheckedChange = onToggleAskBeforeRecording
                )
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenRecordings)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.SettingsVoice,
                        contentDescription = null,
                        tint = LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Call Recordings",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = "Play, rename, share, or delete saved recordings",
                            fontSize = 12.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenCallPopupHealth)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (popupIssuesCount > 0) Icons.Outlined.WarningAmber else Icons.Outlined.NotificationsActive,
                        contentDescription = null,
                        tint = if (popupIssuesCount > 0) LocalCallColors.Red else LocalCallColors.Green
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Call Popup Health",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = if (popupIssuesCount > 0) {
                                "$popupIssuesCount check(s) need attention • Run 5s test"
                            } else {
                                "Lock-screen & overlay permissions healthy"
                            },
                            fontSize = 12.sp,
                            color = if (popupIssuesCount > 0) LocalCallColors.Red else LocalCallColors.TextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
                if (!canUseFullScreenIntent && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    IosDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                    Uri.parse("package:${context.packageName}")
                                )
                                runCatching { context.startActivity(intent) }
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = LocalCallColors.Red
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Allow Lock-Screen Call Screen",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = LocalCallColors.TextPrimary
                            )
                            Text(
                                text = "Full-screen intent permission is off. Tap to enable.",
                                fontSize = 12.sp,
                                color = LocalCallColors.Red
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            tint = LocalCallColors.TextTertiary
                        )
                    }
                }
            }
        }

        // Battery Mode & Background
        item {
            Spacer(Modifier.height(14.dp))
            IosSectionHeader("Battery & Discovery")
            IosSectionCard {
                BatteryMode.entries.forEachIndexed { idx, mode ->
                    val selected = settings.batteryMode == mode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectBatteryMode(mode) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (selected) {
                                Icons.Outlined.RadioButtonChecked
                            } else {
                                Icons.Outlined.RadioButtonUnchecked
                            },
                            contentDescription = null,
                            tint = if (selected) LocalCallColors.Green else LocalCallColors.TextTertiary
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = mode.title,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = LocalCallColors.TextPrimary
                            )
                            Text(
                                text = mode.description,
                                fontSize = 12.sp,
                                color = LocalCallColors.TextSecondary
                            )
                        }
                    }
                    if (idx < BatteryMode.entries.lastIndex) {
                        IosDivider(insetStart = 52.dp)
                    }
                }
                IosDivider()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenBatteryBackground)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.BatteryChargingFull,
                        contentDescription = null,
                        tint = LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Battery & Background",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = "Battery exemption, App Info & OEM autostart tips",
                            fontSize = 12.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = null,
                        tint = LocalCallColors.TextTertiary
                    )
                }
            }
        }

        // Router troubleshooting note + Hidden debug screen (tap version 5 times)
        item {
            Spacer(Modifier.height(14.dp))
            IosSectionCard {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        tint = LocalCallColors.TextSecondary,
                        modifier = Modifier.size(19.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Turn OFF 'AP isolation / client isolation' in the router if devices don't appear.",
                        fontSize = 13.sp,
                        color = LocalCallColors.TextSecondary,
                        lineHeight = 19.sp
                    )
                }
            }

            Spacer(Modifier.height(14.dp))
            IosSectionHeader("Updates")
            IosSectionCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !isCheckingUpdates, onClick = onCheckForUpdates)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        tint = if (availableUpdate != null) LocalCallColors.Green else LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Check for updates",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                            color = LocalCallColors.TextPrimary
                        )
                        val subtitleText = when {
                            isCheckingUpdates -> "Checking GitHub Releases..."
                            availableUpdate != null -> "Version ${availableUpdate.version} available"
                            !updateStatusMessage.isNullOrBlank() -> updateStatusMessage
                            else -> "Checks GitHub Releases (no personal data sent)"
                        }
                        Text(
                            text = subtitleText,
                            fontSize = 12.sp,
                            color = if (availableUpdate != null) LocalCallColors.Green else LocalCallColors.TextSecondary
                        )
                    }
                    if (availableUpdate != null && !isCheckingUpdates) {
                        TextButton(onClick = { onOpenUpdateUrl(availableUpdate.apkUrl) }) {
                            Text(
                                text = "Update",
                                color = LocalCallColors.Green,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    } else {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                            contentDescription = null,
                            tint = LocalCallColors.TextTertiary
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        versionTapCount++
                        if (versionTapCount >= 5) {
                            versionTapCount = 0
                            onOpenDebugScreen()
                        }
                    }
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "Version ${BuildConfig.VERSION_NAME}",
                    fontSize = 12.sp,
                    color = LocalCallColors.TextTertiary
                )
            }
        }
    }

    if (showRenameDialog) {
        var draft by remember(settings.displayName) { mutableStateOf(settings.displayName) }
        var draftColor by remember(settings.avatarColor) { mutableStateOf(settings.avatarColor) }
        val colorPalette = listOf("#1C1C1E", "#3A3A3C", "#636366", "#28CD41", "#48484A", "#F2F2F7")
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Profile Appearance", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it.take(32) },
                        singleLine = true,
                        label = { Text("Display Name") }
                    )
                    Text(
                        text = "Avatar Color",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = LocalCallColors.TextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        colorPalette.forEach { hex ->
                            val selected = hex.equals(draftColor, ignoreCase = true)
                            val swatch = parseHexAvatarColor(hex) ?: LocalCallColors.SecondarySurface
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(swatch)
                                    .border(
                                        width = if (selected) 2.dp else 0.5.dp,
                                        color = if (selected) LocalCallColors.Green else LocalCallColors.Hairline,
                                        shape = CircleShape
                                    )
                                    .clickable { draftColor = hex }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = draft.trim()
                        if (trimmed.isNotEmpty()) {
                            onUpdateName(trimmed)
                            onUpdateAvatarColor(draftColor)
                            showRenameDialog = false
                        }
                    }
                ) {
                    Text("Save", color = LocalCallColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) {
                    Text("Cancel", color = LocalCallColors.TextSecondary)
                }
            }
        )
    }

    if (showQrDialog) {
        val currentIp = wifiStatus.localIp.orEmpty()
        val payload = remember(settings.deviceUuid, settings.displayName, currentIp) {
            PeerQrCodec.encodeQrPayload(
                uuid = settings.deviceUuid,
                name = settings.displayName,
                ip = if (currentIp.isNotBlank()) currentIp else "0.0.0.0",
                port = NetworkPorts.TCP_SIGNALING_PORT
            )
        }
        AlertDialog(
            onDismissRequest = {
                copiedMessage = false
                showQrDialog = false
            },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("My HomeLine QR", fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (currentIp.isBlank()) {
                        Text(
                            text = "Connect to WiFi first so your IP address can be included.",
                            color = LocalCallColors.Red,
                            fontSize = 13.sp
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    QrCodeCanvas(
                        payload = payload,
                        modifier = Modifier.size(210.dp)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "${settings.displayName} • ${currentIp.ifBlank { "No WiFi IP" }}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = LocalCallColors.TextSecondary
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(payload))
                            copiedMessage = true
                        },
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ContentCopy,
                            contentDescription = null,
                            tint = LocalCallColors.TextPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (copiedMessage) "Copied!" else "Copy Payload", color = LocalCallColors.TextPrimary)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        copiedMessage = false
                        showQrDialog = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Charcoal),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp)
                ) {
                    Text("Done", color = Color.White)
                }
            }
        )
    }
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = LocalCallColors.TextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = LocalCallColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = LocalCallColors.Green,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = LocalCallColors.SurfaceMuted,
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}
