package com.localcall.app.ui.onboarding

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PhoneInTalk
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localcall.app.data.AppLogger
import com.localcall.app.service.NotificationHelper
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.settings.CallPopupHealthContent
import com.localcall.app.ui.theme.LocalCallColors
import kotlinx.coroutines.delay

@Composable
fun OnboardingScreen(
    initialName: String,
    deviceUuid: String,
    notificationHelper: NotificationHelper,
    onSaveName: (String) -> Unit,
    onTriggerTestPopup: (modeLabel: String) -> Unit,
    onComplete: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var step by remember { mutableIntStateOf(0) }
    var nameInput by remember(initialName) { mutableStateOf(initialName) }
    var permissionRefreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionRefreshTick++
    }

    val hasMic = remember(permissionRefreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }
    val hasNotifications = remember(permissionRefreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else true
    }
    val hasNearbyWifi = remember(permissionRefreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else true
    }
    val hasBluetooth = remember(permissionRefreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else true
    }
    val hasFullScreenIntent = remember(permissionRefreshTick) {
        notificationHelper.canUseFullScreenIntent()
    }
    val isBatteryExempt = remember(permissionRefreshTick) {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LocalCallColors.Background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            repeat(5) { idx ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(
                            if (idx <= step) LocalCallColors.TextPrimary else LocalCallColors.Hairline
                        )
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            when (step) {
                0 -> WelcomeStep()
                1 -> NameStep(
                    name = nameInput,
                    deviceUuid = deviceUuid,
                    onNameChange = { nameInput = it.take(32) }
                )
                2 -> PermissionsStep(
                    hasMic = hasMic,
                    hasNotifications = hasNotifications,
                    hasNearbyWifi = hasNearbyWifi,
                    hasFullScreenIntent = hasFullScreenIntent,
                    hasBluetooth = hasBluetooth,
                    onRequestRuntimePermissions = {
                        val list = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                add(Manifest.permission.POST_NOTIFICATIONS)
                                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                add(Manifest.permission.BLUETOOTH_CONNECT)
                            }
                        }
                        permLauncher.launch(list.toTypedArray())
                    },
                    onOpenFullScreenSettings = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                Uri.parse("package:${context.packageName}")
                            )
                            runCatching { context.startActivity(intent) }
                        }
                    }
                )
                3 -> KeepRunningStep(
                    isBatteryExempt = isBatteryExempt,
                    onRequestBatteryExemption = {
                        val direct = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}")
                        )
                        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        runCatching { context.startActivity(direct) }
                            .onFailure { runCatching { context.startActivity(fallback) } }
                    },
                    onOpenAppInfo = {
                        val info = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${context.packageName}")
                        )
                        runCatching { context.startActivity(info) }
                    }
                )
                4 -> DoneStep(
                    displayName = nameInput.trim().ifEmpty { "My Phone" },
                    isBatteryExempt = isBatteryExempt,
                    notificationHelper = notificationHelper,
                    permissionRefreshTick = permissionRefreshTick,
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
                        }
                    },
                    onTriggerTestPopup = onTriggerTestPopup
                )
            }
        }

        Column(modifier = Modifier.background(LocalCallColors.Background)) {
            HorizontalDivider(thickness = 0.5.dp, color = LocalCallColors.Hairline)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (step > 0 && step < 4) {
                    TextButton(onClick = { step-- }) {
                        Text("Back", color = LocalCallColors.TextSecondary, fontSize = 16.sp)
                    }
                } else {
                    Spacer(Modifier.width(4.dp))
                }

                if (step == 3) {
                    OutlinedButton(
                        onClick = { step = 4 },
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        modifier = Modifier.height(50.dp)
                    ) {
                        Text("Skip", color = LocalCallColors.TextSecondary)
                    }
                }

                Button(
                    onClick = {
                        when (step) {
                            0 -> step = 1
                            1 -> {
                                val trimmed = nameInput.trim()
                                if (trimmed.isNotEmpty()) {
                                    onSaveName(trimmed)
                                    step = 2
                                }
                            }
                            2 -> step = 3
                            3 -> step = 4
                            4 -> onComplete()
                        }
                    },
                    enabled = step != 1 || nameInput.trim().isNotEmpty(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (step == 4) LocalCallColors.Green else LocalCallColors.Charcoal
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                ) {
                    Text(
                        text = when (step) {
                            0 -> "Get Started"
                            4 -> "Start HomeLine"
                            else -> "Continue"
                        },
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun WelcomeStep() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(CircleShape)
                .background(LocalCallColors.SecondarySurface)
                .border(0.5.dp, LocalCallColors.Hairline, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Outlined.PhoneInTalk,
                contentDescription = null,
                tint = LocalCallColors.TextPrimary,
                modifier = Modifier.size(38.dp)
            )
        }

        Spacer(Modifier.height(24.dp))

        Text(
            text = "Welcome to HomeLine",
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold,
            color = LocalCallColors.TextPrimary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Real-time voice calls between phones on the same WiFi network — no internet, no SIM card, and no accounts.",
            fontSize = 16.sp,
            color = LocalCallColors.TextSecondary,
            textAlign = TextAlign.Center,
            lineHeight = 23.sp
        )

        Spacer(Modifier.height(28.dp))

        IosSectionCard {
            OnboardingInfoRow(
                icon = Icons.Outlined.Wifi,
                title = "Works on Offline WiFi & Hotspot",
                subtitle = "Discovers phones automatically over mDNS, UDP broadcast & relay"
            )
            IosDivider(insetStart = 52.dp)
            OnboardingInfoRow(
                icon = Icons.Outlined.NotificationsActive,
                title = "Rings Like a Real Phone",
                subtitle = "Full-screen lock-screen call screen and vibration"
            )
            IosDivider(insetStart = 52.dp)
            OnboardingInfoRow(
                icon = Icons.Outlined.BatteryChargingFull,
                title = "Gentle on Battery & RAM",
                subtitle = "Adaptive sleep intervals with zero wake locks while idle"
            )
        }
    }
}

@Composable
private fun NameStep(
    name: String,
    deviceUuid: String,
    onNameChange: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Choose Your Name",
            fontSize = 28.sp,
            fontWeight = FontWeight.Bold,
            color = LocalCallColors.TextPrimary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "Other people on your WiFi will see this name when calling you.",
            fontSize = 15.sp,
            color = LocalCallColors.TextSecondary,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))

        IosSectionCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Display Name",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = LocalCallColors.TextSecondary
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = name,
                    onValueChange = onNameChange,
                    singleLine = true,
                    placeholder = { Text("e.g., Alex's Phone") },
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = LocalCallColors.TextPrimary,
                        unfocusedBorderColor = LocalCallColors.Hairline,
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color.White
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Device ID: ${deviceUuid.take(8).ifEmpty { "Generating..." }}",
                    fontSize = 12.sp,
                    color = LocalCallColors.TextTertiary
                )
            }
        }
    }
}

@Composable
private fun PermissionsStep(
    hasMic: Boolean,
    hasNotifications: Boolean,
    hasNearbyWifi: Boolean,
    hasFullScreenIntent: Boolean,
    hasBluetooth: Boolean,
    onRequestRuntimePermissions: () -> Unit,
    onOpenFullScreenSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 18.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 24.dp)) {
            Text(
                text = "Permissions",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "HomeLine needs microphone and alert permissions for voice calls.",
                fontSize = 15.sp,
                color = LocalCallColors.TextSecondary
            )
        }

        Spacer(Modifier.height(18.dp))

        IosSectionCard {
            PermissionRow(
                icon = Icons.Outlined.Mic,
                title = "Microphone",
                subtitle = "Transmit your voice during calls",
                granted = hasMic
            )
            IosDivider(insetStart = 52.dp)
            PermissionRow(
                icon = Icons.Outlined.NotificationsActive,
                title = "Notifications",
                subtitle = "Incoming call alerts and service status",
                granted = hasNotifications
            )
            IosDivider(insetStart = 52.dp)
            PermissionRow(
                icon = Icons.Outlined.Wifi,
                title = "Nearby WiFi Devices",
                subtitle = "Discover phones on the same WiFi network",
                granted = hasNearbyWifi
            )
            IosDivider(insetStart = 52.dp)
            PermissionRow(
                icon = Icons.Outlined.Fullscreen,
                title = "Full-Screen Call Alerts",
                subtitle = "Show incoming calls over lock screen",
                granted = hasFullScreenIntent,
                actionLabel = if (!hasFullScreenIntent) "Allow" else null,
                onAction = onOpenFullScreenSettings
            )
            IosDivider(insetStart = 52.dp)
            PermissionRow(
                icon = Icons.Outlined.Bluetooth,
                title = "Bluetooth Audio",
                subtitle = "Route calls to headsets when connected",
                granted = hasBluetooth
            )
        }

        Spacer(Modifier.height(18.dp))

        Button(
            onClick = onRequestRuntimePermissions,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Charcoal),
            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .height(48.dp)
        ) {
            Text("Grant Permissions", color = Color.White, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun KeepRunningStep(
    isBatteryExempt: Boolean,
    onRequestBatteryExemption: () -> Unit,
    onOpenAppInfo: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 18.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 24.dp)) {
            Text(
                text = "Keep HomeLine Running",
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Exempting HomeLine from battery optimization ensures incoming calls always ring when locked.",
                fontSize = 15.sp,
                color = LocalCallColors.TextSecondary
            )
        }

        Spacer(Modifier.height(16.dp))

        if (!isBatteryExempt) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                shape = RoundedCornerShape(12.dp),
                color = LocalCallColors.SecondarySurface,
                border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                shadowElevation = 0.dp,
                tonalElevation = 0.dp
            ) {
                Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Outlined.WarningAmber,
                        contentDescription = null,
                        tint = LocalCallColors.Red
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "Warning: if skipped, incoming calls may not ring when the phone is locked.",
                        color = LocalCallColors.TextPrimary,
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
        }

        IosSectionCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isBatteryExempt) Icons.Outlined.CheckCircle else Icons.Outlined.BatteryChargingFull,
                        contentDescription = null,
                        tint = if (isBatteryExempt) LocalCallColors.Green else LocalCallColors.TextPrimary
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isBatteryExempt) "Battery Optimization Disabled" else "Battery Optimization Active",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 16.sp,
                            color = LocalCallColors.TextPrimary
                        )
                        Text(
                            text = if (isBatteryExempt) {
                                "HomeLine can receive calls reliably."
                            } else {
                                "Tap below and choose Allow / Unrestricted."
                            },
                            fontSize = 13.sp,
                            color = LocalCallColors.TextSecondary
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onRequestBatteryExemption,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isBatteryExempt) LocalCallColors.Green else LocalCallColors.Charcoal
                    ),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (isBatteryExempt) "Unrestricted Enabled" else "Allow Unrestricted Battery",
                        color = Color.White
                    )
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        IosSectionCard {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Manufacturer Autostart Tips",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 15.sp,
                    color = LocalCallColors.TextPrimary
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "• Xiaomi / Redmi / Poco: Autostart ON & Battery = No restrictions.\n" +
                        "• Oppo / Realme / OnePlus: Allow background activity & Auto-launch.\n" +
                        "• Vivo: High background power usage & Autostart.\n" +
                        "• Samsung: Battery usage = Unrestricted.",
                    fontSize = 13.sp,
                    color = LocalCallColors.TextSecondary,
                    lineHeight = 19.sp
                )
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onOpenAppInfo,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open App Info Settings", color = LocalCallColors.TextPrimary)
                }
            }
        }
    }
}

@Composable
private fun DoneStep(
    displayName: String,
    isBatteryExempt: Boolean,
    notificationHelper: NotificationHelper,
    permissionRefreshTick: Int,
    onRequestNotificationPermission: () -> Unit,
    onTriggerTestPopup: (String) -> Unit
) {
    val context = LocalContext.current
    val popupDiag by AppLogger.popupDiagnostics.collectAsStateWithLifecycle()
    var countdownSec by remember { mutableIntStateOf(0) }
    var countdownMode by remember { mutableIntStateOf(0) }

    LaunchedEffect(countdownSec) {
        if (countdownSec > 0) {
            delay(1_000L)
            countdownSec--
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Outlined.CheckCircle,
            contentDescription = null,
            tint = LocalCallColors.Green,
            modifier = Modifier.size(56.dp)
        )
        Spacer(Modifier.height(14.dp))
        Text(
            text = "Verify Incoming Call Popup, $displayName",
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold,
            color = LocalCallColors.TextPrimary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp)
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Ensure calls reliably appear over the lock screen and other apps.",
            fontSize = 14.sp,
            color = LocalCallColors.TextSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 24.dp)
        )
        Spacer(Modifier.height(14.dp))
        CallPopupHealthContent(
            notificationHelper = notificationHelper,
            refreshTick = permissionRefreshTick,
            countdownSec = countdownSec,
            countdownMode = countdownMode,
            popupStep = popupDiag.lastStepUsed,
            popupDisplayed = popupDiag.activityDisplayed,
            popupNote = popupDiag.note,
            onFixNotifications = {
                if (!notificationHelper.hasPostNotificationPermission()) {
                    onRequestNotificationPermission()
                } else {
                    runCatching { context.startActivity(notificationHelper.buildAppNotificationSettingsIntent()) }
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
                val direct = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")
                )
                runCatching { context.startActivity(direct) }
            },
            onOpenAppInfo = {
                val info = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
                runCatching { context.startActivity(info) }
            },
            onStartLockedTest = {
                countdownMode = 1
                countdownSec = 5
                onTriggerTestPopup("Locked Screen Test")
            },
            onStartBackgroundTest = {
                countdownMode = 2
                countdownSec = 5
                onTriggerTestPopup("Other App Test")
            }
        )
        if (!isBatteryExempt) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Reminder: Battery optimization is still enabled. You can disable it anytime in Settings > Battery & Background.",
                fontSize = 12.sp,
                color = LocalCallColors.TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp)
            )
        }
    }
}

@Composable
private fun OnboardingInfoRow(
    icon: ImageVector,
    title: String,
    subtitle: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = LocalCallColors.TextPrimary, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = LocalCallColors.TextPrimary)
            Text(subtitle, fontSize = 13.sp, color = LocalCallColors.TextSecondary)
        }
    }
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (granted) LocalCallColors.Green else LocalCallColors.TextPrimary,
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = LocalCallColors.TextPrimary)
            Text(subtitle, fontSize = 12.sp, color = LocalCallColors.TextSecondary)
        }
        Spacer(Modifier.width(8.dp))
        if (granted) {
            Text(
                text = "Granted",
                color = LocalCallColors.Green,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        } else if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction) {
                Text(actionLabel, color = LocalCallColors.TextPrimary, fontWeight = FontWeight.SemiBold)
            }
        } else {
            Text(
                text = "Needed",
                color = LocalCallColors.TextSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}
