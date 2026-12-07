package com.localcall.app.ui.settings

import android.content.Intent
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.localcall.app.data.AppLogger
import com.localcall.app.model.AudioDebugStats
import com.localcall.app.model.DiscoveredPeer
import com.localcall.app.net.WifiStatus
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.components.IosSectionHeader
import com.localcall.app.ui.theme.LocalCallColors
import java.util.Locale

@Composable
fun DebugScreen(
    localUuid: String,
    debugStats: AudioDebugStats,
    wifiStatus: WifiStatus,
    discoveredPeers: Map<String, DiscoveredPeer>,
    peerBars: Map<String, Int>,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var logRefreshTick by remember { mutableIntStateOf(0) }
    val popupLines by AppLogger.popupLinesFlow.collectAsStateWithLifecycle()
    val popupDiag by AppLogger.popupDiagnostics.collectAsStateWithLifecycle()
    val recentLogs = remember(logRefreshTick, debugStats.txPackets, debugStats.rxPackets) {
        AppLogger.getRecentLinesSnapshot().takeLast(25)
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
                text = "Diagnostics",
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
                IosSectionHeader("Device Identity (Diagnostics Only)")
                IosSectionCard {
                    DebugMetricRow("UUID", localUuid.ifBlank { "Pending" })
                    IosDivider()
                    DebugMetricRow("Local IP", wifiStatus.localIp ?: "Disconnected")
                }
            }

            item {
                Spacer(Modifier.height(12.dp))
                IosSectionHeader("Audio & RTP Telemetry")
                IosSectionCard {
                    DebugMetricRow("TX Packets / Bytes", "${debugStats.txPackets} pkts (${debugStats.txBytes} B)")
                    IosDivider()
                    DebugMetricRow("RX Packets / Bytes", "${debugStats.rxPackets} pkts (${debugStats.rxBytes} B)")
                    IosDivider()
                    DebugMetricRow("Codec / Bitrate / Frame", "${debugStats.codecName.uppercase()} • ${debugStats.bitrateKbps} kbps • ${debugStats.frameMs} ms")
                    IosDivider()
                    DebugMetricRow("Loss / RED-lite", String.format(Locale.US, "%.1f%% • red=%s", debugStats.lossPercent, debugStats.redEnabled))
                    IosDivider()
                    DebugMetricRow("Jitter / Target", String.format(Locale.US, "%.1f ms / %d ms", debugStats.jitterMs, debugStats.jitterTargetMs))
                }
            }

            item {
                Spacer(Modifier.height(12.dp))
                IosSectionHeader("Local Interfaces (${wifiStatus.interfaceIps.size})")
                IosSectionCard {
                    if (wifiStatus.interfaceIps.isEmpty()) {
                        DebugMetricRow("Status", "No active non-cellular interfaces")
                    } else {
                        wifiStatus.interfaceIps.forEachIndexed { idx, (iface, ip) ->
                            DebugMetricRow(iface, ip)
                            if (idx < wifiStatus.interfaceIps.lastIndex) IosDivider()
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(12.dp))
                IosSectionHeader("Discovered Peers (${discoveredPeers.size})")
                IosSectionCard {
                    val peers = discoveredPeers.values.sortedBy { it.name.lowercase() }
                    if (peers.isEmpty()) {
                        DebugMetricRow("Peers", "None currently discovered")
                    } else {
                        peers.forEachIndexed { idx, peer ->
                            val extras = if (peer.isHotspotPeer) "Hotspot" else peer.source.debugLabel
                            val barsText = peerBars[peer.uuid]?.let { " • ${it}bars" } ?: ""
                            val rssiText = peer.rssiDbm?.let { " • ${it}dBm" } ?: ""
                            DebugMetricRow(
                                label = "${peer.name} (v${peer.protocolVersion}, ${peer.uuid.take(6)})",
                                value = "${peer.ip}:${peer.tcpPort} [$extras$barsText$rssiText]"
                            )
                            if (idx < peers.lastIndex) IosDivider()
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(12.dp))
                IosSectionHeader("LocalCallPopup Trace (${popupLines.size} / 100)")
                IosSectionCard {
                    Column(modifier = Modifier.padding(14.dp)) {
                        if (popupDiag.lastTestCallId.isNotBlank()) {
                            DebugMetricRow("Last Popup Step", popupDiag.lastStepUsed.label)
                            IosDivider(insetStart = 0.dp)
                            DebugMetricRow("Activity Shown", popupDiag.activityDisplayed.toString())
                            Spacer(Modifier.height(8.dp))
                        }
                        if (popupLines.isEmpty()) {
                            Text(
                                text = "No popup events recorded yet.",
                                fontSize = 12.sp,
                                color = LocalCallColors.TextSecondary
                            )
                        } else {
                            popupLines.forEach { line ->
                                Text(
                                    text = line,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    color = LocalCallColors.TextSecondary
                                )
                            }
                        }
                    }
                }
            }

            item {
                Spacer(Modifier.height(12.dp))
                IosSectionHeader("Rolling Log (${AppLogger.getLogSizeBytes() / 1024} KB / 1024 KB max)")
                IosSectionCard {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Button(
                            onClick = {
                                logRefreshTick++
                                val uri = AppLogger.createShareUri(context)
                                if (uri != null) {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        putExtra(Intent.EXTRA_SUBJECT, "HomeLine Debug Logs")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching {
                                        context.startActivity(Intent.createChooser(send, "Share HomeLine Logs"))
                                    }
                                }
                            },
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Charcoal),
                            elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Outlined.Share, contentDescription = null, tint = Color.White)
                            Spacer(Modifier.width(8.dp))
                            Text("Share Logs", color = Color.White, fontWeight = FontWeight.SemiBold)
                        }
                        if (recentLogs.isNotEmpty()) {
                            Spacer(Modifier.height(10.dp))
                            recentLogs.forEach { line ->
                                Text(
                                    text = line,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    color = LocalCallColors.TextSecondary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DebugMetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 13.sp, color = LocalCallColors.TextSecondary)
        Spacer(Modifier.width(12.dp))
        Text(value, fontSize = 13.sp, color = LocalCallColors.TextPrimary, fontWeight = FontWeight.Medium)
    }
}
