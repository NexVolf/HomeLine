package com.localcall.app.ui.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.model.ManualPeerPayload
import com.localcall.app.net.NetworkPorts
import com.localcall.app.net.PeerQrCodec
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.components.IosSectionHeader
import com.localcall.app.ui.theme.LocalCallColors
import kotlinx.coroutines.launch

@Composable
fun AddManualScreen(
    onProbePeer: suspend (ip: String, port: Int) -> ManualPeerPayload?,
    onSaveContact: (uuid: String, name: String, ip: String, port: Int) -> Unit,
    onSaveAndCall: (uuid: String, name: String, ip: String, port: Int) -> Unit,
    onBack: () -> Unit
) {
    val scope = rememberCoroutineScope()

    var ipInput by remember { mutableStateOf("") }
    var portInput by remember { mutableStateOf(NetworkPorts.TCP_SIGNALING_PORT.toString()) }
    var nameInput by remember { mutableStateOf("") }
    var uuidInput by remember { mutableStateOf("") }
    var qrPasteInput by remember { mutableStateOf("") }
    var isProbing by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    fun resolvedPort(): Int =
        portInput.trim().toIntOrNull()?.coerceIn(1, 65535) ?: NetworkPorts.TCP_SIGNALING_PORT

    fun resolvedUuid(ip: String, port: Int): String =
        uuidInput.trim().ifEmpty { "manual-$ip-$port" }

    fun resolvedName(ip: String): String =
        nameInput.trim().ifEmpty { ip }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = LocalCallColors.TextPrimary,
        unfocusedBorderColor = LocalCallColors.Hairline,
        focusedContainerColor = Color.White,
        unfocusedContainerColor = Color.White
    )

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
                text = "Add Contact Manually",
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 28.dp)
        ) {
            IosSectionHeader("By WiFi IP Address")
            IosSectionCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = ipInput,
                        onValueChange = {
                            ipInput = it.trim()
                            statusText = null
                        },
                        label = { Text("Peer IP Address (e.g. 192.168.1.42)") },
                        singleLine = true,
                        colors = fieldColors,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it.take(32) },
                            label = { Text("Name (optional)") },
                            singleLine = true,
                            colors = fieldColors,
                            modifier = Modifier.weight(1.7f)
                        )
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = { portInput = it.filter(Char::isDigit).take(5) },
                            label = { Text("Port") },
                            singleLine = true,
                            colors = fieldColors,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            val ip = ipInput.trim()
                            if (!PeerQrCodec.isValidIpv4(ip)) {
                                statusText = "Enter a valid IPv4 address first."
                                statusIsError = true
                                return@OutlinedButton
                            }
                            isProbing = true
                            statusText = null
                            scope.launch {
                                val probed = onProbePeer(ip, resolvedPort())
                                isProbing = false
                                if (probed != null) {
                                    nameInput = probed.name
                                    uuidInput = probed.uuid.orEmpty()
                                    portInput = probed.port.toString()
                                    statusText = "Found \"${probed.name}\" on $ip!"
                                    statusIsError = false
                                } else {
                                    statusText = "No reply yet on $ip:${resolvedPort()}. You can still save and call directly."
                                    statusIsError = false
                                }
                            }
                        },
                        enabled = !isProbing,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isProbing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = LocalCallColors.TextPrimary
                            )
                        } else {
                            Icon(
                                Icons.Outlined.Search,
                                contentDescription = null,
                                tint = LocalCallColors.TextPrimary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text("Check Device & Fetch Name", color = LocalCallColors.TextPrimary)
                    }

                    statusText?.let { msg ->
                        Text(
                            text = msg,
                            fontSize = 13.sp,
                            color = if (statusIsError) LocalCallColors.Red else LocalCallColors.TextSecondary
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            IosSectionHeader("Or Paste QR Code Data")
            IosSectionCard {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = qrPasteInput,
                        onValueChange = { raw ->
                            qrPasteInput = raw
                            PeerQrCodec.parsePayload(raw)?.let { parsed ->
                                ipInput = parsed.ip
                                portInput = parsed.port.toString()
                                nameInput = parsed.name
                                uuidInput = parsed.uuid.orEmpty()
                                statusText = "Parsed ${parsed.name} (${parsed.ip})"
                                statusIsError = false
                            }
                        },
                        label = { Text("Paste HomeLine QR payload or link") },
                        colors = fieldColors,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "Tip: Open Settings > Show My QR Code on the other phone to copy their Name, UUID & IP.",
                        fontSize = 12.sp,
                        color = LocalCallColors.TextSecondary
                    )
                }
            }

            Spacer(Modifier.height(22.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val ip = ipInput.trim()
                        if (!PeerQrCodec.isValidIpv4(ip)) {
                            statusText = "Please enter a valid IPv4 address."
                            statusIsError = true
                            return@OutlinedButton
                        }
                        val port = resolvedPort()
                        onSaveContact(resolvedUuid(ip, port), resolvedName(ip), ip, port)
                    },
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                ) {
                    Text("Save Contact", color = LocalCallColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                }

                Button(
                    onClick = {
                        val ip = ipInput.trim()
                        if (!PeerQrCodec.isValidIpv4(ip)) {
                            statusText = "Please enter a valid IPv4 address."
                            statusIsError = true
                            return@Button
                        }
                        val port = resolvedPort()
                        onSaveAndCall(resolvedUuid(ip, port), resolvedName(ip), ip, port)
                    },
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = LocalCallColors.Green),
                    elevation = ButtonDefaults.buttonElevation(0.dp, 0.dp, 0.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                ) {
                    Icon(Icons.Outlined.Call, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Save & Call", color = Color.White, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
