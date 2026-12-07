package com.localcall.app.ui.history

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.CallMade
import androidx.compose.material.icons.automirrored.outlined.CallMissed
import androidx.compose.material.icons.automirrored.outlined.CallReceived
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.data.CallHistoryEntity
import com.localcall.app.data.ContactEntity
import com.localcall.app.model.CallDirection
import com.localcall.app.model.DiscoveredPeer
import com.localcall.app.net.UpdateChecker
import com.localcall.app.ui.components.InitialsAvatar
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.SignalBars
import com.localcall.app.ui.components.formatCallTimestamp
import com.localcall.app.ui.components.formatDuration
import com.localcall.app.ui.theme.LocalCallColors

private enum class RecentsFilter {
    ALL,
    MISSED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    history: List<CallHistoryEntity>,
    discoveredPeers: Map<String, DiscoveredPeer>,
    savedContacts: List<ContactEntity>,
    peerBars: Map<String, Int>,
    onCallBack: (CallHistoryEntity) -> Unit,
    onOpenContactCard: (uuid: String, networkName: String, ip: String, port: Int) -> Unit,
    onDeleteItem: (Long) -> Unit,
    onClearAll: () -> Unit,
    onOpenRecordings: () -> Unit = {},
    availableUpdate: UpdateChecker.Update? = null,
    dismissedUpdateVersion: String = "",
    onOpenUpdateUrl: (String) -> Unit = {},
    onDismissUpdate: (String) -> Unit = {}
) {
    var filter by remember { mutableStateOf(RecentsFilter.ALL) }
    var showClearDialog by remember { mutableStateOf(false) }

    val savedByUuid = remember(savedContacts) { savedContacts.associateBy { it.uuid } }

    val visibleItems = remember(history, filter) {
        if (filter == RecentsFilter.MISSED) {
            history.filter { it.direction == CallDirection.MISSED }
        } else {
            history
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
                .padding(start = 20.dp, end = 12.dp, top = 14.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Recents",
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onOpenRecordings) {
                Text("Recordings", color = LocalCallColors.Green, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            if (history.isNotEmpty()) {
                TextButton(onClick = { showClearDialog = true }) {
                    Text("Clear", color = LocalCallColors.TextSecondary, fontSize = 15.sp)
                }
            }
        }

        val visibleUpdate = availableUpdate?.takeIf {
            it.version.isNotBlank() && it.version != dismissedUpdateVersion
        }
        if (visibleUpdate != null) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                shape = RoundedCornerShape(10.dp),
                color = LocalCallColors.SecondarySurface,
                border = BorderStroke(0.5.dp, LocalCallColors.Hairline),
                shadowElevation = 0.dp,
                tonalElevation = 0.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Version ${visibleUpdate.version} available",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = LocalCallColors.TextPrimary,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    TextButton(onClick = { onOpenUpdateUrl(visibleUpdate.apkUrl) }) {
                        Text(
                            text = "Update",
                            color = LocalCallColors.Green,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onDismissUpdate(visibleUpdate.version) },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Dismiss update",
                            tint = LocalCallColors.TextTertiary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(10.dp),
            color = LocalCallColors.SecondarySurface,
            shadowElevation = 0.dp,
            tonalElevation = 0.dp
        ) {
            Row(modifier = Modifier.padding(3.dp)) {
                SegmentTab(
                    label = "All",
                    selected = filter == RecentsFilter.ALL,
                    onClick = { filter = RecentsFilter.ALL },
                    modifier = Modifier.weight(1f)
                )
                SegmentTab(
                    label = "Missed",
                    selected = filter == RecentsFilter.MISSED,
                    onClick = { filter = RecentsFilter.MISSED },
                    modifier = Modifier.weight(1f)
                )
            }
        }

        Spacer(Modifier.height(6.dp))

        if (visibleItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (filter == RecentsFilter.MISSED) {
                        "No missed calls"
                    } else {
                        "No recent calls yet.\nOpen Contacts to place a WiFi call."
                    },
                    color = LocalCallColors.TextSecondary,
                    fontSize = 15.sp
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 24.dp)
            ) {
                itemsIndexed(visibleItems, key = { _, it -> it.id }) { idx, entry ->
                    val saved = savedByUuid[entry.peerUuid]
                    val live = discoveredPeers[entry.peerUuid]
                    val isOnline = live != null
                    val displayName = saved?.effectiveDisplayName(live?.name ?: entry.peerName)
                        ?: live?.name
                        ?: entry.peerName
                    val avatarColor = saved?.avatarColor ?: live?.avatarColor
                    val bars = if (isOnline && saved?.isBlocked != true) (peerBars[entry.peerUuid] ?: 4) else null

                    val dismissState = rememberSwipeToDismissBoxState(
                        confirmValueChange = { value ->
                            if (value == SwipeToDismissBoxValue.EndToStart) {
                                onDeleteItem(entry.id)
                                true
                            } else {
                                false
                            }
                        }
                    )

                    SwipeToDismissBox(
                        state = dismissState,
                        enableDismissFromStartToEnd = false,
                        backgroundContent = {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(LocalCallColors.Red)
                                    .padding(end = 20.dp),
                                contentAlignment = Alignment.CenterEnd
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Delete,
                                    contentDescription = "Delete entry",
                                    tint = Color.White
                                )
                            }
                        }
                    ) {
                        Column(modifier = Modifier.background(LocalCallColors.Background)) {
                            HistoryRow(
                                entry = entry,
                                displayName = displayName,
                                isOnline = isOnline,
                                avatarColor = avatarColor,
                                signalBars = bars,
                                onAvatarClick = {
                                    onOpenContactCard(
                                        entry.peerUuid,
                                        live?.name ?: entry.peerName,
                                        live?.ip ?: entry.peerIp,
                                        live?.tcpPort ?: entry.peerPort
                                    )
                                },
                                onRowClick = { onCallBack(entry) }
                            )
                            if (idx < visibleItems.lastIndex) {
                                IosDivider(insetStart = 70.dp)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            containerColor = LocalCallColors.Background,
            tonalElevation = 0.dp,
            title = { Text("Clear Recents?", fontWeight = FontWeight.Bold, color = LocalCallColors.TextPrimary) },
            text = { Text("Remove all ${history.size} recent call entries?", color = LocalCallColors.TextSecondary) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        onClearAll()
                    }
                ) {
                    Text("Clear All", color = LocalCallColors.Red, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("Cancel", color = LocalCallColors.TextPrimary)
                }
            }
        )
    }
}

@Composable
private fun SegmentTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = if (selected) LocalCallColors.Background else Color.Transparent,
        border = if (selected) BorderStroke(0.5.dp, LocalCallColors.Hairline) else null,
        shadowElevation = 0.dp,
        tonalElevation = 0.dp
    ) {
        Box(
            modifier = Modifier.padding(vertical = 7.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) LocalCallColors.TextPrimary else LocalCallColors.TextSecondary
            )
        }
    }
}

@Composable
private fun HistoryRow(
    entry: CallHistoryEntity,
    displayName: String,
    isOnline: Boolean,
    avatarColor: String?,
    signalBars: Int?,
    onAvatarClick: () -> Unit,
    onRowClick: () -> Unit
) {
    val isMissed = entry.direction == CallDirection.MISSED
    val icon = when (entry.direction) {
        CallDirection.INCOMING -> Icons.AutoMirrored.Outlined.CallReceived
        CallDirection.OUTGOING -> Icons.AutoMirrored.Outlined.CallMade
        CallDirection.MISSED -> Icons.AutoMirrored.Outlined.CallMissed
    }
    val label = when (entry.direction) {
        CallDirection.INCOMING -> "Incoming"
        CallDirection.OUTGOING -> "Outgoing"
        CallDirection.MISSED -> "Missed"
    }
    val durationText = if (entry.durationSeconds > 0L) {
        " • ${formatDuration(entry.durationSeconds)}"
    } else {
        ""
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onRowClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InitialsAvatar(
            name = displayName,
            seed = entry.peerUuid,
            size = 42.dp,
            isOnline = if (isOnline) true else null,
            avatarColor = avatarColor,
            modifier = Modifier.clickable(onClick = onAvatarClick)
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = displayName,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (isMissed) LocalCallColors.Red else LocalCallColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isMissed) LocalCallColors.Red else LocalCallColors.TextTertiary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(5.dp))
                Text(
                    text = "$label$durationText",
                    fontSize = 13.sp,
                    color = LocalCallColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically
        ) {
            SignalBars(bars = signalBars)
            Spacer(Modifier.width(10.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = formatCallTimestamp(entry.timestampMs),
                    fontSize = 12.sp,
                    color = LocalCallColors.TextSecondary
                )
                Spacer(Modifier.height(4.dp))
                Icon(
                    imageVector = Icons.Outlined.Call,
                    contentDescription = "Call back",
                    tint = LocalCallColors.Green,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
