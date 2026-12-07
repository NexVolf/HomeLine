package com.localcall.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ContactDao {
    @Query("SELECT * FROM contacts ORDER BY isStarred DESC, displayName COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<ContactEntity>>

    @Query("SELECT * FROM contacts")
    suspend fun getAllDirect(): List<ContactEntity>

    @Query("SELECT * FROM contacts WHERE uuid = :uuid LIMIT 1")
    suspend fun getByUuid(uuid: String): ContactEntity?

    @Query("SELECT * FROM contacts WHERE lastKnownIp = :ip LIMIT 1")
    suspend fun getByIp(ip: String): ContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(contact: ContactEntity)

    @Query("UPDATE contacts SET isStarred = :starred, updatedAtMs = :now WHERE uuid = :uuid")
    suspend fun setStarred(uuid: String, starred: Boolean, now: Long = System.currentTimeMillis())

    @Query("UPDATE contacts SET nickname = :nickname, updatedAtMs = :now WHERE uuid = :uuid")
    suspend fun setNickname(uuid: String, nickname: String, now: Long = System.currentTimeMillis())

    @Query("UPDATE contacts SET isMuted = :muted, updatedAtMs = :now WHERE uuid = :uuid")
    suspend fun setMuted(uuid: String, muted: Boolean, now: Long = System.currentTimeMillis())

    @Query("UPDATE contacts SET isBlocked = :blocked, updatedAtMs = :now WHERE uuid = :uuid")
    suspend fun setBlocked(uuid: String, blocked: Boolean, now: Long = System.currentTimeMillis())

    @Query("UPDATE contacts SET avatarColor = :color, updatedAtMs = :now WHERE uuid = :uuid")
    suspend fun setAvatarColor(uuid: String, color: String?, now: Long = System.currentTimeMillis())

    @Query(
        "UPDATE contacts SET displayName = :name, lastKnownIp = :ip, lastKnownPort = :port, " +
            "lastSeenAtMs = :seenAt, updatedAtMs = :seenAt, " +
            "avatarColor = COALESCE(:avatarColor, avatarColor) WHERE uuid = :uuid"
    )
    suspend fun updateFromDiscovery(
        uuid: String,
        name: String,
        ip: String,
        port: Int,
        seenAt: Long,
        avatarColor: String? = null
    )

    @Query("DELETE FROM contacts WHERE uuid = :uuid")
    suspend fun deleteByUuid(uuid: String)
}

@Dao
interface PeerCacheDao {
    @Query("SELECT * FROM peer_cache WHERE uuid = :uuid LIMIT 1")
    suspend fun getByUuid(uuid: String): PeerCacheEntity?

    @Query("SELECT * FROM peer_cache WHERE ip = :ip LIMIT 1")
    suspend fun getByIp(ip: String): PeerCacheEntity?

    @Query("SELECT * FROM peer_cache ORDER BY lastSeenAtMs DESC")
    suspend fun getAll(): List<PeerCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(peer: PeerCacheEntity)
}

@Dao
interface CallHistoryDao {
    @Query("SELECT * FROM call_history ORDER BY timestampMs DESC, id DESC LIMIT 200")
    fun observeRecent(): Flow<List<CallHistoryEntity>>

    @Query("SELECT * FROM call_history WHERE peerUuid = :peerUuid ORDER BY timestampMs DESC, id DESC LIMIT 50")
    fun observeForPeer(peerUuid: String): Flow<List<CallHistoryEntity>>

    @Insert
    suspend fun insert(entry: CallHistoryEntity)

    @Query("DELETE FROM call_history WHERE id NOT IN (SELECT id FROM call_history ORDER BY timestampMs DESC, id DESC LIMIT 200)")
    suspend fun trimTo200()

    @Transaction
    suspend fun insertAndTrim(entry: CallHistoryEntity) {
        insert(entry)
        trimTo200()
    }

    @Query("DELETE FROM call_history WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM call_history")
    suspend fun clearAll()
}
