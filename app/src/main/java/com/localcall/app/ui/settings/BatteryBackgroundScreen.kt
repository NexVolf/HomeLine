package com.localcall.app.ui.settings

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.RadioButtonChecked
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import com.localcall.app.model.BatteryMode
import com.localcall.app.service.CallService
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.components.IosSectionHeader
import com.localcall.app.ui.theme.LocalCallColors

private data class OemGuide(val brand: String, val steps: String)

private val OemGuides = listOf(
    OemGuide(
        brand = "Xiaomi / Redmi / Poco (MIUI / HyperOS)",
        steps = "1. Open App Info -> Autostart -> Enable.\n2. Battery saver -> Select 'No restrictions'.\n3. Lock HomeLine in Recents if needed."
    ),
    OemGuide(
        brand = "Oppo / Realme (ColorOS / Realme UI)",
        steps = "1. Open App Info -> Battery usage -> Allow background activity & Auto-launch.\n2. Disable 'Pause app activity if unused'."
    ),
    OemGuide(
        brand = "Vivo / iQOO (FuntouchOS / OriginOS)",
        steps = "1. Open Settings -> Battery -> Background power consumption -> Select 'High background power usage' for HomeLine.\n2. Enable Autostart in iManager."
    ),
    OemGuide(
        brand = "Samsung (One UI)",
        steps = "1. Open App Info -> Battery -> Choose 'Unrestricted'.\n2. Settings -> Battery -> Background usage limits -> Add HomeLine to 'Never auto sleeping apps'."
    ),
    OemGuide(
        brand = "OnePlus (OxygenOS)",
        steps = "1. Open App Info -> Battery usage -> Enable 'Allow background activity' & 'Allow auto-launch'.\n2. Set Battery optimization to 'Don't optimize'."
    )
)

@Composable
fun BatteryBackgroundScreen(
    batteryMode: BatteryMode,
    onSelectBatteryMode: (BatteryMode) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val isBatteryExempt = remember(refreshTick) {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }
    val serviceActive = remember(refreshTick) { CallService.isRunning }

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
                text = "Battery & Background",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 28.dp)
        ) {
            item {
                IosSectionHeader("Status & System Controls")
                IosSectionCard {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = if (isBatteryExempt) Icons.Outlined.CheckCircle else Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = if (isBatteryExempt) LocalCallColors.Green else LocalCallColors.Red
                            )
                            Spacer(Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = if (isBatteryExempt) "Battery: Unrestricted" else "Battery: Optimized (May Sleep)",
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 15.sp,
                                    color = LocalCallColors.TextPrimary
                                )
                                Text(
                                    text = "Background listener: ${if (serviceActive) "Active" else "Standby"}",
                                    fontSize = 13.sp,
                                    color = LocalCallColors.TextSecondary
                                )
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        Button(
                            onClick = {
                                val direct = Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                )
                                val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                runCatching { context.startActivity(direct) }
                                    .onFailure { runCatching { context.startActivity(fallback) } }
                            },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Charcoal),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Outlined.BatteryChargingFull, contentDescription = null, tint = Color.White)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (isBatteryExempt) "Review Battery Exemption" else "Ignore Battery Optimizations",
                                color = Color.White
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                val info = Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:${context.packageName}")
                                )
                                runCatching { context.startActivity(info) }
                            },
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open App Info", color = LocalCallColors.TextPrimary)
                        }
                        if (!serviceActive) {
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    CallService.start(context)
                                    refreshTick++
                                },
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(0.5.dp, LocalCallColors.Green),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Start Background Listener", color = LocalCallColors.Green)
                            }
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(14.dp))
                IosSectionHeader("Current Power Mode")
                IosSectionCard {
                    BatteryMode.entries.forEachIndexed { idx, mode ->
                        val selected = batteryMode == mode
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
                }
            }

            item {
                Spacer(Modifier.height(14.dp))
                IosSectionHeader("OEM Autostart & Unrestricted Guides")
                IosSectionCard {
                    OemGuides.forEachIndexed { idx, guide ->
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text(
                                text = guide.brand,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp,
                                color = LocalCallColors.TextPrimary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = guide.steps,
                                fontSize = 13.sp,
                                color = LocalCallColors.TextSecondary,
                                lineHeight = 19.sp
                            )
                        }
                        if (idx < OemGuides.lastIndex) {
                            IosDivider()
                        }
                    }
                }
            }
        }
    }
}
