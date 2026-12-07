package com.localcall.app.ui.contacts

import androidx.compose.foundation.ExperimentalFoundationApi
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.localcall.app.data.ContactEntity
import com.localcall.app.model.DiscoveredPeer
import com.localcall.app.net.NetworkPorts
import com.localcall.app.net.WifiStatus
import com.localcall.app.ui.components.InitialsAvatar
import com.localcall.app.ui.components.IosDivider
import com.localcall.app.ui.components.IosSearchBar
import com.localcall.app.ui.components.SignalBars
import com.localcall.app.ui.components.formatCallTimestamp
import com.localcall.app.ui.theme.LocalCallColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private data class ContactListEntry(
    val uuid: String,
    val displayName: String,
    val networkName: String,
    val ip: String,
    val port: Int,
    val isOnline: Boolean,
    val lastSeenAtMs: Long,
    val isBlocked: Boolean,
    val avatarColor: String?,
    val signalBars: Int?
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ContactsScreen(
    wifiStatus: WifiStatus,
    discoveredPeers: Map<String, DiscoveredPeer>,
    savedContacts: List<ContactEntity>,
    peerBars: Map<String, Int>,
    onRefreshDiscovery: () -> Unit,
    onCallPeer: (uuid: String, name: String, ip: String, port: Int) -> Unit,
    onOpenContactCard: (uuid: String, networkName: String, ip: String, port: Int) -> Unit,
    onOpenAddManual: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var isRefreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val savedByUuid = remember(savedContacts) { savedContacts.associateBy { it.uuid } }
    val normalizedQuery = searchQuery.trim().lowercase()

    val onlineEntries = remember(discoveredPeers, savedByUuid, peerBars, normalizedQuery) {
        discoveredPeers.values
            .filter { !savedByUuid[it.uuid]?.isBlocked.let { blk -> blk == true } }
            .map { peer ->
                val saved = savedByUuid[peer.uuid]
                val effectiveName = saved?.effectiveDisplayName(peer.name) ?: peer.name
                ContactListEntry(
                    uuid = peer.uuid,
                    displayName = effectiveName,
                    networkName = peer.name,
                    ip = peer.ip,
                    port = peer.tcpPort,
                    isOnline = true,
                    lastSeenAtMs = peer.lastSeenAtMs,
                    isBlocked = saved?.isBlocked == true,
                    avatarColor = saved?.avatarColor ?: peer.avatarColor,
                    signalBars = peerBars[peer.uuid] ?: 4
                )
            }
            .filter {
                normalizedQuery.isEmpty() ||
                    it.displayName.lowercase().contains(normalizedQuery) ||
                    it.networkName.lowercase().contains(normalizedQuery)
            }
            .sortedBy { it.displayName.lowercase() }
    }

    // All known / saved contacts organized A-Z
    val groupedAz = remember(savedContacts, discoveredPeers, peerBars, normalizedQuery) {
        val merged = LinkedHashMap<String, ContactListEntry>()
        for (saved in savedContacts) {
            val live = discoveredPeers[saved.uuid]
            val networkName = live?.name ?: saved.displayName
            val effectiveName = saved.effectiveDisplayName(networkName)
            merged[saved.uuid] = ContactListEntry(
                uuid = saved.uuid,
                displayName = effectiveName,
                networkName = networkName,
                ip = live?.ip ?: saved.lastKnownIp,
                port = live?.tcpPort ?: saved.lastKnownPort,
                isOnline = live != null,
                lastSeenAtMs = live?.lastSeenAtMs ?: saved.lastSeenAtMs,
                isBlocked = saved.isBlocked,
                avatarColor = saved.avatarColor ?: live?.avatarColor,
                signalBars = if (live != null && !saved.isBlocked) (peerBars[saved.uuid] ?: 4) else null
            )
        }
        for (peer in discoveredPeers.values) {
            if (peer.uuid !in merged) {
                merged[peer.uuid] = ContactListEntry(
                    uuid = peer.uuid,
                    displayName = peer.name,
                    networkName = peer.name,
                    ip = peer.ip,
                    port = peer.tcpPort,
                    isOnline = true,
                    lastSeenAtMs = peer.lastSeenAtMs,
                    isBlocked = false,
                    avatarColor = peer.avatarColor,
                    signalBars = peerBars[peer.uuid] ?: 4
                )
            }
        }

        merged.values
            .filter {
                normalizedQuery.isEmpty() ||
                    it.displayName.lowercase().contains(normalizedQuery) ||
                    it.networkName.lowercase().contains(normalizedQuery)
            }
            .sortedBy { it.displayName.lowercase() }
            .groupBy { entry ->
                val ch = entry.displayName.trim().firstOrNull()?.uppercaseChar()
                if (ch != null && ch in 'A'..'Z') ch.toString() else "#"
            }
            .toSortedMap()
    }

    fun triggerRefresh() {
        isRefreshing = true
        onRefreshDiscovery()
        scope.launch {
            delay(1_200L)
            isRefreshing = false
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
                .padding(start = 20.dp, end = 10.dp, top = 14.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Contacts",
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold,
                color = LocalCallColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { triggerRefresh() }) {
                Icon(
                    imageVector = Icons.Outlined.Refresh,
                    contentDescription = "Refresh discovery",
                    tint = LocalCallColors.TextPrimary
                )
            }
            IconButton(onClick = onOpenAddManual) {
                Icon(
                    imageVector = Icons.Outlined.Add,
                    contentDescription = "Add contact",
                    tint = LocalCallColors.TextPrimary
                )
            }
        }

        IosSearchBar(
            query = searchQuery,
            onQueryChange = { searchQuery = it },
            placeholder = "Search"
        )
        Spacer(Modifier.height(6.dp))

        if (!wifiStatus.connected) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LocalCallColors.SecondarySurface)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Outlined.WifiOff,
                    contentDescription = null,
                    tint = LocalCallColors.Red,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Connect to WiFi or Hotspot to discover nearby devices",
                    color = LocalCallColors.TextSecondary,
                    fontSize = 13.sp
                )
            }
        }

        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = { triggerRefresh() },
            modifier = Modifier.weight(1f)
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 28.dp)
            ) {
                if (onlineEntries.isNotEmpty()) {
                    stickyHeader(key = "header-online") {
                        StickySectionHeader(title = "Online")
                    }
                    itemsIndexed(
                        items = onlineEntries,
                        key = { _, item -> "online-${item.uuid}" }
                    ) { index, item ->
                        MinimalContactRow(
                            entry = item,
                            onRowClick = {
                                onOpenContactCard(item.uuid, item.networkName, item.ip, item.port)
                            },
                            onCallClick = {
                                onCallPeer(item.uuid, item.displayName, item.ip, item.port)
                            }
                        )
                        if (index < onlineEntries.lastIndex) {
                            IosDivider(insetStart = 68.dp)
                        }
                    }
                }

                if (groupedAz.isEmpty() && onlineEntries.isEmpty()) {
                    item(key = "empty-contacts") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 28.dp, vertical = 48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (normalizedQuery.isNotEmpty()) {
                                    "No matching contacts"
                                } else {
                                    "No devices found yet.\nPull down to refresh or tap + to add."
                                },
                                fontSize = 14.sp,
                                color = LocalCallColors.TextSecondary,
                                textAlign = TextAlign.Center,
                                lineHeight = 20.sp
                            )
                        }
                    }
                } else {
                    groupedAz.forEach { (letter, list) ->
                        stickyHeader(key = "header-az-$letter") {
                            StickySectionHeader(title = letter)
                        }
                        itemsIndexed(
                            items = list,
                            key = { _, item -> "az-$letter-${item.uuid}" }
                        ) { index, item ->
                            MinimalContactRow(
                                entry = item,
                                onRowClick = {
                                    onOpenContactCard(item.uuid, item.networkName, item.ip, item.port)
                                },
                                onCallClick = {
                                    onCallPeer(item.uuid, item.displayName, item.ip, item.port)
                                }
                            )
                            if (index < list.lastIndex) {
                                IosDivider(insetStart = 68.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StickySectionHeader(title: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LocalCallColors.Background.copy(alpha = 0.96f))
    ) {
        Text(
            text = title,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = LocalCallColors.TextSecondary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 7.dp)
        )
        IosDivider(insetStart = 16.dp)
    }
}

@Composable
private fun MinimalContactRow(
    entry: ContactListEntry,
    onRowClick: () -> Unit,
    onCallClick: () -> Unit
) {
    val subtitle = when {
        entry.isBlocked -> "Blocked"
        entry.isOnline -> "online"
        entry.lastSeenAtMs > 0L -> "last seen ${formatCallTimestamp(entry.lastSeenAtMs)}"
        else -> null
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onRowClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        InitialsAvatar(
            name = entry.displayName,
            seed = entry.uuid,
            size = 40.dp,
            isOnline = if (entry.isOnline) true else null,
            avatarColor = entry.avatarColor
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.displayName,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = if (entry.isBlocked) LocalCallColors.TextTertiary else LocalCallColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    color = if (entry.isBlocked) LocalCallColors.Red else LocalCallColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        SignalBars(
            bars = if (entry.isOnline && !entry.isBlocked) entry.signalBars else null,
            modifier = Modifier.padding(end = 6.dp)
        )
        if (!entry.isBlocked) {
            IconButton(
                onClick = onCallClick,
                enabled = entry.ip.isNotBlank() || entry.isOnline,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Call,
                    contentDescription = "Call ${entry.displayName}",
                    tint = LocalCallColors.Green,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
