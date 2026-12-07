package com.localcall.app.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PopupDisplayStep
import com.localcall.app.service.NotificationHelper
import com.localcall.app.telecom.LocalCallTelecomManager
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.components.IosSectionHeader
import com.localcall.app.ui.theme.LocalCallColors
import kotlinx.coroutines.delay

@Composable
fun CallPopupHealthScreen(
    notificationHelper: NotificationHelper,
    onRequestRuntimeNotificationPermission: () -> Unit,
    onTriggerTestPopup: (modeLabel: String) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val popupDiag by AppLogger.popupDiagnostics.collectAsStateWithLifecycle()
    var refreshTick by remember { mutableIntStateOf(0) }
    var countdownSec by remember { mutableIntStateOf(0) }
    var countdownLabel by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(countdownSec) {
        if (countdownSec > 0) {
            delay(1_000L)
            countdownSec--
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalCallColors.Background)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = "Back",
                    tint = LocalCallColors.TextPrimary
                )
            }
            Text(
                text = "Call Popup Health",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 32.dp)
        ) {
            item {
                CallPopupHealthContent(
                    notificationHelper = notificationHelper,
                    refreshTick = refreshTick,
                    countdownSec = countdownSec,
                    countdownMode = countdownLabel,
                    popupStep = popupDiag.lastStepUsed,
                    popupDisplayed = popupDiag.activityDisplayed,
                    popupLatencyMs = popupDiag.latencyMs,
                    popupNote = popupDiag.note,
                    onFixNotifications = {
                        if (!notificationHelper.hasPostNotificationPermission()) {
                            onRequestRuntimeNotificationPermission()
                        } else {
                            runCatching { context.startActivity(notificationHelper.buildAppNotificationSettingsIntent()) }
                        }
                    },
                    onFixTelecomAccount = {
                        LocalCallTelecomManager.ensureRegistered(context)
                        refreshTick++
                        runCatching {
                            context.startActivity(LocalCallTelecomManager.buildCallingAccountsSettingsIntent())
                        }
                    },
                    onFixFullScreenIntent = {
                        runCatching { context.startActivity(notificationHelper.buildManageFullScreenIntentSettings()) }
                    },
                    onFixOverlay = {
                        runCatching { context.startActivity(notificationHelper.buildOverlayPermissionIntent()) }
                    },
                    onFixChannel = {
                        runCatching { context.startActivity(notificationHelper.buildAppNotificationSettingsIntent()) }
                    },
                    onFixBattery = {
                        val req = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(req) }.onFailure {
                            val appInfo = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:${context.packageName}")
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(appInfo) }
                        }
                    },
                    onOpenAppInfo = {
                        val appInfo = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        runCatching { context.startActivity(appInfo) }
                    },
                    onStartLockedTest = {
                        countdownLabel = 1
                        countdownSec = 5
                        onTriggerTestPopup("Locked Screen Test")
                    },
                    onStartBackgroundTest = {
                        countdownLabel = 2
                        countdownSec = 5
                        onTriggerTestPopup("Other App Test")
                    }
                )
            }
        }
    }
}

@Composable
fun CallPopupHealthContent(
    notificationHelper: NotificationHelper,
    refreshTick: Int,
    countdownSec: Int,
    countdownMode: Int,
    popupStep: PopupDisplayStep,
    popupDisplayed: Boolean,
    popupLatencyMs: Long? = null,
    popupNote: String,
    onFixNotifications: () -> Unit,
    onFixTelecomAccount: () -> Unit = {},
    onFixFullScreenIntent: () -> Unit,
    onFixOverlay: () -> Unit,
    onFixChannel: () -> Unit,
    onFixBattery: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onStartLockedTest: () -> Unit,
    onStartBackgroundTest: () -> Unit
) {
    val context = LocalContext.current
    val telecomOk = remember(refreshTick) { LocalCallTelecomManager.isPhoneAccountHealthy(context) }
    val telecomSub = remember(refreshTick) { LocalCallTelecomManager.statusDescription(context) }
    val notifOk = remember(refreshTick) { notificationHelper.areNotificationsEnabled() }
    val fsiOk = remember(refreshTick) { notificationHelper.canUseFullScreenIntent() }
    val overlayOk = remember(refreshTick) { notificationHelper.canDrawOverlays() }
    val channelOk = remember(refreshTick) { notificationHelper.isIncomingChannelHealthy() }
    val channelImportance = remember(refreshTick) { notificationHelper.getIncomingChannelImportanceLabel() }
    val batteryOk = remember(refreshTick) { notificationHelper.isBatteryOptimizationIgnored() }

    val manufacturer = remember { Build.MANUFACTURER.trim() }
    val oemHighlight = remember(manufacturer) { detectOemGuide(manufacturer) }

    Column(modifier = Modifier.fillMaxWidth()) {
        IosSectionHeader("Required Permissions & Layers")
        IosSectionCard {
            HealthCheckRow(
                title = "Telecom VoIP Account",
                subtitle = telecomSub,
                healthy = telecomOk,
                onFix = onFixTelecomAccount
            )
            IosDivider()
            HealthCheckRow(
                title = "Notifications",
                subtitle = if (notifOk) "Enabled" else "Required to ring and show incoming call UI",
                healthy = notifOk,
                onFix = onFixNotifications
            )
            IosDivider()
            HealthCheckRow(
                title = "Full-Screen Call Alerts",
                subtitle = if (fsiOk) "Allowed on lock screen" else "Allow HomeLine to display over lock screen",
                healthy = fsiOk,
                onFix = onFixFullScreenIntent
            )
            IosDivider()
            HealthCheckRow(
                title = "Display Over Other Apps",
                subtitle = if (overlayOk) "Granted (reliable instant overlay fallback)" else "Required so incoming calls pop up over unlocked apps",
                healthy = overlayOk,
                onFix = onFixOverlay
            )
            IosDivider()
            HealthCheckRow(
                title = "Incoming Channel (${NotificationHelper.CHANNEL_INCOMING})",
                subtitle = "Importance: $channelImportance",
                healthy = channelOk,
                onFix = onFixChannel
            )
            IosDivider()
            HealthCheckRow(
                title = "Unrestricted Battery",
                subtitle = if (batteryOk) "Battery optimization disabled" else "Recommended to prevent OEM killing",
                healthy = batteryOk,
                onFix = onFixBattery
            )
        }

        Spacer(Modifier.height(14.dp))
        IosSectionHeader("5-Second Popup Self-Test")
        IosSectionCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Tests all 4 layers (Telecom, FSI, direct launch, and overlay) after 5 seconds.",
                    fontSize = 13.sp,
                    color = LocalCallColors.TextSecondary,
                    lineHeight = 18.sp
                )
                Spacer(Modifier.height(12.dp))

                if (countdownSec > 0) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = LocalCallColors.Background,
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.NotificationsActive,
                                contentDescription = null,
                                tint = LocalCallColors.Green,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = if (countdownMode == 1) {
                                    "Lock your screen now — test call in ${countdownSec}s"
                                } else {
                                    "Switch to Home/another app — test call in ${countdownSec}s"
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = LocalCallColors.TextPrimary
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                if (popupNote.isNotBlank() || popupDisplayed) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                        color = LocalCallColors.Background,
                        border = BorderStroke(
                            0.5.dp,
                            if (popupDisplayed) LocalCallColors.Green else LocalCallColors.Hairline
                        ),
                        shadowElevation = 0.dp,
                        tonalElevation = 0.dp
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            val latencySuffix = popupLatencyMs?.let { " • ${it}ms" }.orEmpty()
                            Text(
                                text = if (popupDisplayed) {
                                    "Last Test Result: Shown (${popupStep.label}$latencySuffix)"
                                } else {
                                    "Status: $popupNote"
                                },
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (popupDisplayed) LocalCallColors.Green else LocalCallColors.TextPrimary
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }

                Button(
                    onClick = onStartLockedTest,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Green),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Test with Screen Locked (5s)", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onStartBackgroundTest,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Test Over Another App (5s)", color = LocalCallColors.TextPrimary, fontWeight = FontWeight.Medium)
                }
            }
        }

        Spacer(Modifier.height(14.dp))
        IosSectionHeader("Your Device (${oemHighlight.deviceLabel})")
        IosSectionCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = LocalCallColors.Background,
                    border = BorderStroke(1.dp, LocalCallColors.Green),
                    shadowElevation = 0.dp,
                    tonalElevation = 0.dp
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = oemHighlight.title,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = LocalCallColors.TextPrimary
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = oemHighlight.steps,
                            fontSize = 13.sp,
                            color = LocalCallColors.TextSecondary,
                            lineHeight = 18.sp
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Other manufacturers:\n" +
                        "• Vivo / iQOO: App Info > Permissions > Display on Lock Screen + Floating Window + Autostart.\n" +
                        "• Xiaomi / Redmi / Poco: App Info > Other permissions > Show on Lock screen + Background pop-ups + Autostart.\n" +
                        "• Oppo / Realme / OnePlus: App Info > Display over other apps + Allow background activity + Auto-launch.\n" +
                        "• Samsung: App Info > Appear on top ON + Battery = Unrestricted.",
                    fontSize = 12.sp,
                    color = LocalCallColors.TextSecondary,
                    lineHeight = 18.sp
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(
                    onClick = onOpenAppInfo,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open App Info Settings", color = LocalCallColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private data class OemGuideInfo(
    val deviceLabel: String,
    val title: String,
    val steps: String
)

private fun detectOemGuide(manufacturer: String): OemGuideInfo {
    val lower = manufacturer.lowercase()
    return when {
        "vivo" in lower || "iqoo" in lower -> OemGuideInfo(
            deviceLabel = manufacturer,
            title = "Vivo / iQOO Popup & Autostart Checklist",
            steps = "1. Open App Info > Permissions > enable Display on Lock Screen and Floating Window.\n" +
                "2. Enable Autostart in iManager / Battery Settings.\n" +
                "3. Set Battery usage to Unrestricted."
        )
        "xiaomi" in lower || "redmi" in lower || "poco" in lower -> OemGuideInfo(
            deviceLabel = manufacturer,
            title = "Xiaomi / MIUI / HyperOS Checklist",
            steps = "1. Open App Info > Other permissions > enable Show on Lock screen AND Display pop-up windows while running in the background.\n" +
                "2. Enable Autostart and set Battery saver to No restrictions."
        )
        "oppo" in lower || "realme" in lower || "oneplus" in lower -> OemGuideInfo(
            deviceLabel = manufacturer,
            title = "Oppo / Realme / OnePlus Checklist",
            steps = "1. Enable Display over other apps and Auto-launch in App Info.\n" +
                "2. Under Battery usage, enable Allow background activity."
        )
        "samsung" in lower -> OemGuideInfo(
            deviceLabel = manufacturer,
            title = "Samsung One UI Checklist",
            steps = "1. Open App Info > Appear on top = ON.\n" +
                "2. Open Battery > Unrestricted (not Sleeping)."
        )
        else -> OemGuideInfo(
            deviceLabel = manufacturer.ifEmpty { "Android" },
            title = "Standard Android / Pixel Checklist",
            steps = "Grant Notifications, Display over other apps, Full-Screen Call Alerts, and Unrestricted Battery above for instant popups everywhere."
        )
    }
}

@Composable
private fun HealthCheckRow(
    title: String,
    subtitle: String,
    healthy: Boolean,
    onFix: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = if (healthy) Icons.Outlined.CheckCircle else Icons.Outlined.WarningAmber,
            contentDescription = null,
            tint = if (healthy) LocalCallColors.Green else LocalCallColors.Red,
            modifier = Modifier.size(20.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = LocalCallColors.TextPrimary
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = LocalCallColors.TextSecondary
            )
        }
        if (healthy) {
            Text(
                text = "OK",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = LocalCallColors.Green
            )
        } else {
            TextButton(onClick = onFix) {
                Text("Fix", color = LocalCallColors.Red, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
