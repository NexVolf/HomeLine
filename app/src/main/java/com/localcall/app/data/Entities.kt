package com.localcall.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.localcall.app.model.CallDirection

@Entity(tableName = "contacts")
data class ContactEntity(
    @PrimaryKey val uuid: String,
    val displayName: String,
    val lastKnownIp: String,
    val lastKnownPort: Int = 45455,
    val isStarred: Boolean = false,
    val isManual: Boolean = false,
    val lastSeenAtMs: Long = 0L,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val nickname: String = "",
    val isMuted: Boolean = false,
    val isBlocked: Boolean = false,
    val avatarColor: String? = null
) {
    fun effectiveDisplayName(networkName: String = displayName): String {
        val localNickname = nickname.trim()
        if (localNickname.isNotEmpty()) return localNickname
        return networkName.ifBlank { displayName }
    }
}

@Entity(tableName = "peer_cache")
data class PeerCacheEntity(
    @PrimaryKey val uuid: String,
    val displayName: String,
    val ip: String,
    val tcpPort: Int = 45455,
    val lastSeenAtMs: Long = System.currentTimeMillis(),
    val avatarColor: String? = null
)

@Entity(tableName = "call_history")
data class CallHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val peerUuid: String,
    val peerName: String,
    val peerIp: String,
    val peerPort: Int = 45455,
    val direction: CallDirection,
    val timestampMs: Long,
    val durationSeconds: Long = 0L
)
