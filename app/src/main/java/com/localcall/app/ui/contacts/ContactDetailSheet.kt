package com.localcall.app.ui.contacts

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallMade
import androidx.compose.material.icons.automirrored.outlined.CallMissed
import androidx.compose.material.icons.automirrored.outlined.CallReceived
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.data.CallHistoryEntity
import com.localcall.app.model.CallDirection
import com.localcall.app.ui.components.InitialsAvatar
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSectionCard
import com.localcall.app.ui.components.SignalBars
import com.localcall.app.ui.components.formatCallTimestamp
import com.localcall.app.ui.components.formatDuration
import com.localcall.app.ui.theme.LocalCallColors

data class ContactCardModel(
    val uuid: String,
    val networkName: String,
    val nickname: String,
    val ip: String,
    val port: Int,
    val isOnline: Boolean,
    val lastSeenAtMs: Long,
    val isStarred: Boolean,
    val isMuted: Boolean,
    val isBlocked: Boolean,
    val canDelete: Boolean,
    val avatarColor: String?,
    val signalBars: Int?
) {
    val effectiveName: String
        get() = nickname.trim().ifEmpty { networkName }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactDetailSheet(
    contact: ContactCardModel,
    peerHistory: List<CallHistoryEntity>,
    onDismiss: () -> Unit,
    onCall: () -> Unit,
    onToggleStar: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleBlocked: () -> Unit,
    onSaveNickname: (String) -> Unit,
    onDeleteContact: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showNicknameDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var nicknameInput by remember(contact.uuid, contact.nickname) { mutableStateOf(contact.nickname) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = LocalCallColors.Background,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(4.dp))
            InitialsAvatar(
                name = contact.effectiveName,
                seed = contact.uuid,
                size = 96.dp,
                fontSize = 34.sp,
                isOnline = contact.isOnline,
                avatarColor = contact.avatarColor
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = contact.effectiveName,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp)
            )
            if (contact.nickname.isNotBlank() && contact.networkName.isNotBlank() && contact.nickname != contact.networkName) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = contact.networkName,
                    fontSize = 13.sp,
                    color = LocalCallColors.TextSecondary
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val statusText = when {
                    contact.isBlocked -> "Blocked"
                    contact.isOnline -> "Online"
                    contact.lastSeenAtMs > 0L -> "Last seen ${formatCallTimestamp(contact.lastSeenAtMs)}"
                    else -> "Offline"
                }
                Text(
                    text = statusText,
                    fontSize = 13.sp,
                    color = when {
                        contact.isBlocked -> LocalCallColors.Red
                        contact.isOnline -> LocalCallColors.Green
                        else -> LocalCallColors.TextSecondary
                    },
                    fontWeight = FontWeight.Medium
                )
                SignalBars(bars = if (contact.isOnline && !contact.isBlocked) contact.signalBars else null)
            }

            Spacer(Modifier.height(20.dp))

            // Primary circular action strip: Call | Favorite | Mute
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 36.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ContactCircleAction(
                    icon = Icons.Outlined.Call,
                    label = "Call",
                    backgroundColor = if (contact.isBlocked) LocalCallColors.SurfaceMuted else LocalCallColors.Green,
                    iconTint = if (contact.isBlocked) LocalCallColors.TextTertiary else Color.White,
                    borderColor = null,
                    enabled = !contact.isBlocked,
                    onClick = {
                        onDismiss()
                        onCall()
                    }
                )
                ContactCircleAction(
                    icon = if (contact.isStarred) Icons.Outlined.Star else Icons.Outlined.StarBorder,
                    label = if (contact.isStarred) "Starred" else "Favorite",
                    backgroundColor = if (contact.isStarred) LocalCallColors.Charcoal else LocalCallColors.SecondarySurface,
                    iconTint = if (contact.isStarred) Color.White else LocalCallColors.TextPrimary,
                    borderColor = LocalCallColors.Hairline,
                    onClick = onToggleStar
                )
                ContactCircleAction(
                    icon = if (contact.isMuted) Icons.Outlined.NotificationsOff else Icons.Outlined.NotificationsActive,
                    label = if (contact.isMuted) "Muted" else "Mute",
                    backgroundColor = if (contact.isMuted) LocalCallColors.Charcoal else LocalCallColors.SecondarySurface,
                    iconTint = if (contact.isMuted) Color.White else LocalCallColors.TextPrimary,
                    borderColor = LocalCallColors.Hairline,
                    onClick = onToggleMute
                )
            }

            Spacer(Modifier.height(22.dp))

            // Local customization & safety options
            IosSectionCard {
                SheetActionRow(
                    icon = Icons.Outlined.Edit,
                    title = "Local Nickname",
                    value = contact.nickname.ifBlank { "Set nickname" },
                    tint = LocalCallColors.TextPrimary,
                    onClick = {
                        nicknameInput = contact.nickname
                        showNicknameDialog = true
                    }
                )
                IosDivider(insetStart = 48.dp)
                SheetActionRow(
                    icon = Icons.Outlined.Block,
                    title = if (contact.isBlocked) "Unblock Contact" else "Block Contact",
                    value = if (contact.isBlocked) "Calls are auto-rejected" else null,
                    tint = if (contact.isBlocked) LocalCallColors.TextPrimary else LocalCallColors.Red,
                    onClick = onToggleBlocked
                )
                if (contact.canDelete) {
                    IosDivider(insetStart = 48.dp)
                    SheetActionRow(
                        icon = Icons.Outlined.Delete,
                        title = "Delete Contact",
                        value = null,
                        tint = LocalCallColors.Red,
                        onClick = { showDeleteConfirm = true }
                    )
                }
            }

            // Recent calls with this contact (no IP / no UUID shown)
            Spacer(Modifier.height(16.dp))
            IosSectionCard {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "RECENT CALLS",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                        color = LocalCallColors.TextSecondary,
                        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 6.dp)
                    )
                    if (peerHistory.isEmpty()) {
                        Text(
                            text = "No recent calls with ${contact.effectiveName}",
                            fontSize = 14.sp,
                            color = LocalCallColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                        )
                    } else {
                        val preview = peerHistory.take(5)
                        preview.forEachIndexed { idx, entry ->
                            val isMissed = entry.direction == CallDirection.MISSED
                            val dirIcon = when (entry.direction) {
                                CallDirection.INCOMING -> Icons.AutoMirrored.Outlined.CallReceived
                                CallDirection.OUTGOING -> Icons.AutoMirrored.Outlined.CallMade
                                CallDirection.MISSED -> Icons.AutoMirrored.Outlined.CallMissed
                            }
                            val dirLabel = when (entry.direction) {
                                CallDirection.INCOMING -> "Incoming"
                                CallDirection.OUTGOING -> "Outgoing"
                                CallDirection.MISSED -> "Missed"
                            }
                            val duration = if (entry.durationSeconds > 0L) " • ${formatDuration(entry.durationSeconds)}" else ""
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = dirIcon,
                                    contentDescription = null,
                                    tint = if (isMissed) LocalCallColors.Red else LocalCallColors.TextSecondary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    text = "$dirLabel$duration",
                                    fontSize = 14.sp,
                                    color = if (isMissed) LocalCallColors.Red else LocalCallColors.TextPrimary,
                                    modifier = Modifier.weight(1f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = formatCallTimestamp(entry.timestampMs),
                                    fontSize = 12.sp,
                                    color = LocalCallColors.TextSecondary
                                )
                            }
                            if (idx < preview.lastIndex) {
                                IosDivider(insetStart = 42.dp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNicknameDialog) {
        AlertDialog(
            onDismissRequest = { showNicknameDialog = false },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Local Nickname", fontWeight = FontWeight.Bold, color = LocalCallColors.TextPrimary) },
            text = {
                Column {
                    Text(
                        text = "Shown only on this phone instead of ${contact.networkName}.",
                        fontSize = 13.sp,
                        color = LocalCallColors.TextSecondary
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = nicknameInput,
                        onValueChange = { nicknameInput = it.take(32) },
                        singleLine = true,
                        placeholder = { Text(contact.networkName) },
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = LocalCallColors.TextPrimary,
                            unfocusedBorderColor = LocalCallColors.Hairline,
                            focusedTextColor = LocalCallColors.TextPrimary,
                            unfocusedTextColor = LocalCallColors.TextPrimary
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showNicknameDialog = false
                        onSaveNickname(nicknameInput.trim())
                    }
                ) {
                    Text("Save", color = LocalCallColors.Green, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showNicknameDialog = false }) {
                    Text("Cancel", color = LocalCallColors.TextPrimary)
                }
            }
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Delete Contact?", fontWeight = FontWeight.Bold, color = LocalCallColors.TextPrimary) },
            text = {
                Text(
                    "Remove ${contact.effectiveName} from your saved contacts list?",
                    color = LocalCallColors.TextSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        onDeleteContact()
                        onDismiss()
                    }
                ) {
                    Text("Delete", color = LocalCallColors.Red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Cancel", color = LocalCallColors.TextPrimary)
                }
            }
        )
    }
}

@Composable
private fun ContactCircleAction(
    icon: ImageVector,
    label: String,
    backgroundColor: Color,
    iconTint: Color,
    borderColor: Color?,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Surface(
            modifier = Modifier
                .size(54.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled, onClick = onClick),
            shape = CircleShape,
            color = backgroundColor,
            shadowElevation = 0.dp,
            tonalElevation = 0.dp,
            border = borderColor?.let { BorderStroke(0.5.dp, it) }
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(23.dp)
                )
            }
        }
        Text(
            text = label,
            fontSize = 12.sp,
            color = LocalCallColors.TextSecondary,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun SheetActionRow(
    icon: ImageVector,
    title: String,
    value: String?,
    tint: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = title,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = tint,
            modifier = Modifier.weight(1f)
        )
        if (!value.isNullOrBlank()) {
            Text(
                text = value,
                fontSize = 13.sp,
                color = LocalCallColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
