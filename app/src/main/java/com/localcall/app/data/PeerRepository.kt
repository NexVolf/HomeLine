package com.localcall.app.data

import com.localcall.app.model.CallDirection
import com.localcall.app.model.DiscoveredPeer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import java.util.concurrent.ConcurrentHashMap

class PeerRepository(
    private val contactDao: ContactDao,
    private val peerCacheDao: PeerCacheDao,
    private val callHistoryDao: CallHistoryDao
) {
    private val cachedContactsByUuid = ConcurrentHashMap<String, ContactEntity>()

    val savedContactsFlow: Flow<List<ContactEntity>> = contactDao.observeAll().onEach { list ->
        val next = HashMap<String, ContactEntity>(list.size)
        list.forEach { next[it.uuid] = it }
        cachedContactsByUuid.clear()
        cachedContactsByUuid.putAll(next)
    }

    val callHistoryFlow: Flow<List<CallHistoryEntity>> = callHistoryDao.observeRecent()

    /**
     * Loads contacts into the in-memory lookup map on IO startup so INVITE dispatch never waits on Room.
     */
    suspend fun preloadContactCache() {
        runCatching {
            contactDao.getAllDirect().forEach { contact ->
                cachedContactsByUuid[contact.uuid] = contact
            }
        }
    }

    fun findNameCached(uuid: String): String? = cachedContactsByUuid[uuid]?.effectiveDisplayName()

    fun isBlockedCached(uuid: String): Boolean = cachedContactsByUuid[uuid]?.isBlocked == true

    fun isMutedCached(uuid: String): Boolean = cachedContactsByUuid[uuid]?.isMuted == true

    fun avatarColorCached(uuid: String): String? = cachedContactsByUuid[uuid]?.avatarColor

    suspend fun cacheDiscoveredPeer(peer: DiscoveredPeer) {
        peerCacheDao.upsert(
            PeerCacheEntity(
                uuid = peer.uuid,
                displayName = peer.name,
                ip = peer.ip,
                tcpPort = peer.tcpPort,
                lastSeenAtMs = peer.lastSeenAtMs,
                avatarColor = peer.avatarColor
            )
        )
        val existing = contactDao.getByUuid(peer.uuid)
        if (existing != null) {
            contactDao.updateFromDiscovery(
                uuid = peer.uuid,
                name = peer.name,
                ip = peer.ip,
                port = peer.tcpPort,
                seenAt = peer.lastSeenAtMs,
                avatarColor = peer.avatarColor
            )
            cachedContactsByUuid[peer.uuid] = existing.copy(
                displayName = peer.name,
                lastKnownIp = peer.ip,
                lastKnownPort = peer.tcpPort,
                lastSeenAtMs = peer.lastSeenAtMs,
                avatarColor = peer.avatarColor ?: existing.avatarColor
            )
        }
    }

    suspend fun resolveCachedEndpoint(uuid: String): Pair<String, Int>? {
        val contact = contactDao.getByUuid(uuid)
        if (contact != null && contact.lastKnownIp.isNotBlank()) {
            return contact.lastKnownIp to contact.lastKnownPort
        }
        val cached = peerCacheDao.getByUuid(uuid)
        if (cached != null && cached.ip.isNotBlank()) {
            return cached.ip to cached.tcpPort
        }
        return null
    }

    suspend fun getAllCachedEndpoints(): List<Pair<String, Int>> {
        val unique = linkedMapOf<String, Int>()
        contactDao.getAllDirect().forEach { entry ->
            if (entry.lastKnownIp.isNotBlank()) unique[entry.lastKnownIp] = entry.lastKnownPort
        }
        peerCacheDao.getAll().forEach { entry ->
            if (entry.ip.isNotBlank()) unique[entry.ip] = entry.tcpPort
        }
        return unique.entries.map { it.key to it.value }
    }

    suspend fun findNameForUuid(uuid: String): String? {
        val contact = contactDao.getByUuid(uuid)
        if (contact != null) {
            cachedContactsByUuid[uuid] = contact
            return contact.effectiveDisplayName()
        }
        return peerCacheDao.getByUuid(uuid)?.displayName
    }

    suspend fun getContact(uuid: String): ContactEntity? = contactDao.getByUuid(uuid)?.also {
        cachedContactsByUuid[uuid] = it
    }

    suspend fun resolveAvatarColor(uuid: String): String? =
        contactDao.getByUuid(uuid)?.avatarColor ?: peerCacheDao.getByUuid(uuid)?.avatarColor

    suspend fun isBlocked(uuid: String): Boolean {
        val contact = contactDao.getByUuid(uuid)
        if (contact != null) cachedContactsByUuid[uuid] = contact
        return contact?.isBlocked == true
    }

    suspend fun isMuted(uuid: String): Boolean {
        val contact = contactDao.getByUuid(uuid)
        if (contact != null) cachedContactsByUuid[uuid] = contact
        return contact?.isMuted == true
    }

    fun observeHistoryForPeer(peerUuid: String): Flow<List<CallHistoryEntity>> =
        callHistoryDao.observeForPeer(peerUuid)

    suspend fun updateAvatarColor(uuid: String, color: String?) {
        if (color.isNullOrBlank()) return
        val existingCached = peerCacheDao.getByUuid(uuid)
        if (existingCached != null) {
            peerCacheDao.upsert(existingCached.copy(avatarColor = color))
        }
        val existingContact = contactDao.getByUuid(uuid)
        if (existingContact != null) {
            contactDao.setAvatarColor(uuid, color)
            cachedContactsByUuid[uuid] = existingContact.copy(avatarColor = color)
        }
    }

    suspend fun saveOrToggleStar(
        uuid: String,
        name: String,
        ip: String,
        port: Int,
        starred: Boolean,
        isManual: Boolean = false,
        avatarColor: String? = null
    ) {
        val existing = contactDao.getByUuid(uuid)
        val resolvedColor = avatarColor ?: resolveAvatarColor(uuid)
        val now = System.currentTimeMillis()
        val next = if (existing != null) {
            existing.copy(
                displayName = name.ifBlank { existing.displayName },
                lastKnownIp = ip.ifBlank { existing.lastKnownIp },
                lastKnownPort = if (port > 0) port else existing.lastKnownPort,
                isStarred = starred,
                isManual = existing.isManual || isManual,
                avatarColor = resolvedColor ?: existing.avatarColor,
                updatedAtMs = now
            )
        } else {
            ContactEntity(
                uuid = uuid,
                displayName = name,
                lastKnownIp = ip,
                lastKnownPort = port,
                isStarred = starred,
                isManual = isManual,
                lastSeenAtMs = now,
                updatedAtMs = now,
                avatarColor = resolvedColor
            )
        }
        contactDao.upsert(next)
        cachedContactsByUuid[uuid] = next
    }

    suspend fun setNickname(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: Int,
        nickname: String
    ) {
        val clean = nickname.trim().take(32)
        val existing = ensureContactRow(uuid, nameHint, ipHint, portHint)
        contactDao.setNickname(existing.uuid, clean)
        cachedContactsByUuid[existing.uuid] = existing.copy(nickname = clean)
    }

    suspend fun setMuted(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: Int,
        muted: Boolean
    ) {
        val existing = ensureContactRow(uuid, nameHint, ipHint, portHint)
        contactDao.setMuted(existing.uuid, muted)
        cachedContactsByUuid[existing.uuid] = existing.copy(isMuted = muted)
    }

    suspend fun setBlocked(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: Int,
        blocked: Boolean
    ) {
        val existing = ensureContactRow(uuid, nameHint, ipHint, portHint)
        contactDao.setBlocked(existing.uuid, blocked)
        cachedContactsByUuid[existing.uuid] = existing.copy(isBlocked = blocked)
    }

    private suspend fun ensureContactRow(
        uuid: String,
        nameHint: String,
        ipHint: String,
        portHint: Int
    ): ContactEntity {
        val existing = contactDao.getByUuid(uuid)
        if (existing != null) return existing
        val cached = peerCacheDao.getByUuid(uuid)
        val now = System.currentTimeMillis()
        val created = ContactEntity(
            uuid = uuid,
            displayName = nameHint.ifBlank { cached?.displayName.orEmpty() }.ifBlank { "Device" },
            lastKnownIp = ipHint.ifBlank { cached?.ip.orEmpty() },
            lastKnownPort = if (portHint > 0) portHint else (cached?.tcpPort ?: 45455),
            isStarred = false,
            isManual = false,
            lastSeenAtMs = cached?.lastSeenAtMs ?: now,
            updatedAtMs = now,
            avatarColor = cached?.avatarColor
        )
        contactDao.upsert(created)
        cachedContactsByUuid[uuid] = created
        return created
    }

    suspend fun setStarred(uuid: String, starred: Boolean) {
        contactDao.setStarred(uuid, starred)
        cachedContactsByUuid[uuid]?.let { cachedContactsByUuid[uuid] = it.copy(isStarred = starred) }
    }

    suspend fun deleteSavedContact(uuid: String) {
        contactDao.deleteByUuid(uuid)
        cachedContactsByUuid.remove(uuid)
    }

    suspend fun logCall(
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: Int,
        direction: CallDirection,
        durationSeconds: Long = 0L
    ) {
        callHistoryDao.insert(
            CallHistoryEntity(
                peerUuid = peerUuid,
                peerName = peerName,
                peerIp = peerIp,
                peerPort = peerPort,
                direction = direction,
                timestampMs = System.currentTimeMillis(),
                durationSeconds = durationSeconds
            )
        )
    }

    suspend fun deleteHistoryItem(id: Long) {
        callHistoryDao.deleteById(id)
    }

    suspend fun clearHistory() {
        callHistoryDao.clearAll()
    }
}
