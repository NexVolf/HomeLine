package com.localcall.app.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PeerRepository
import com.localcall.app.model.BatteryMode
import com.localcall.app.model.DiscoveredPeer
import com.localcall.app.model.DiscoverySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

object DiscoveryPolicy {
    fun computeHeartbeatIntervalMs(
        mode: BatteryMode,
        isScreenOn: Boolean,
        isDeviceIdle: Boolean,
        isUiVisible: Boolean
    ): Long {
        return when (mode) {
            BatteryMode.FAST -> 5_000L
            BatteryMode.BALANCED -> when {
                isDeviceIdle -> 60_000L
                !isScreenOn -> 30_000L
                else -> 5_000L
            }
            BatteryMode.ECO -> when {
                isUiVisible && isScreenOn -> 15_000L
                else -> 60_000L
            }
        }
    }

    fun shouldHoldMulticastLock(
        mode: BatteryMode,
        isWifiConnected: Boolean,
        isScreenOn: Boolean,
        isManualRefreshActive: Boolean
    ): Boolean {
        if (!isWifiConnected) return false
        if (isManualRefreshActive) return true
        return when (mode) {
            BatteryMode.FAST, BatteryMode.BALANCED -> isScreenOn
            BatteryMode.ECO -> false
        }
    }

    fun shouldRunNsdDiscovery(
        mode: BatteryMode,
        isWifiConnected: Boolean,
        isUiVisible: Boolean,
        isManualRefreshActive: Boolean
    ): Boolean {
        if (!isWifiConnected) return false
        return when (mode) {
            BatteryMode.FAST, BatteryMode.BALANCED -> true
            BatteryMode.ECO -> isUiVisible || isManualRefreshActive
        }
    }

    fun computePeerExpiryMs(heartbeatIntervalMs: Long): Long = heartbeatIntervalMs * 3L
}

class DiscoveryManager(
    context: Context,
    private val peerRepository: PeerRepository
) {
    private val appContext = context.applicationContext

    // Bug A.2 fix: strictly lazy NSD / WifiManager initialization (never touches binder on constructor)
    private val nsdManager: NsdManager by lazy {
        appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    }
    private val wifiManager: WifiManager by lazy {
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    }
    private val multicastLock: WifiManager.MulticastLock by lazy {
        wifiManager.createMulticastLock("LocalCall:Discovery").apply { setReferenceCounted(false) }
    }

    private val peersMap = ConcurrentHashMap<String, DiscoveredPeer>()
    private val scannedIpsWindow = ConcurrentHashMap<String, Long>()
    private val _peersFlow = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    val peersFlow: StateFlow<Map<String, DiscoveredPeer>> = _peersFlow.asStateFlow()

    @Volatile private var localUuid: String = ""
    @Volatile private var localName: String = "HomeLine"
    @Volatile private var localAvatarColor: String? = null
    @Volatile private var wifiConnected: Boolean = false
    @Volatile private var localIp: String? = null
    @Volatile private var batteryMode: BatteryMode = BatteryMode.BALANCED
    @Volatile private var isScreenOn: Boolean = true
    @Volatile private var isDeviceIdle: Boolean = false
    @Volatile private var isUiVisible: Boolean = false
    @Volatile private var isManualRefreshActive: Boolean = false

    @Volatile private var registeredServiceName: String? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    private var activeScope: CoroutineScope? = null
    private val resolveQueue = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    private var resolveWorkerJob: Job? = null
    private var udpSocket: DatagramSocket? = null
    private var udpListenJob: Job? = null
    private var heartbeatJob: Job? = null
    private var gossipJob: Job? = null
    private var debouncedGossipJob: Job? = null
    private var subnetProbeJob: Job? = null
    private var refreshPulseJob: Job? = null

    private fun ensureScope(): CoroutineScope {
        val current = activeScope
        if (current != null && current.isActive) return current
        return CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO).also {
            activeScope = it
        }
    }

    fun start(uuid: String, name: String, mode: BatteryMode, avatarColor: String? = null) {
        localUuid = uuid
        localName = name
        localAvatarColor = SignalingCodec.normalizeHexColor(avatarColor)
        batteryMode = mode
        val scope = ensureScope()

        if (resolveWorkerJob?.isActive != true) {
            resolveWorkerJob = scope.launch(Dispatchers.IO) {
                for (info in resolveQueue) {
                    if (!isActive) break
                    resolveServiceSequentially(info)
                }
            }
        }
        syncDiscoveryState(restartRegistration = true)
    }

    fun updateIdentity(uuid: String, name: String, avatarColor: String? = localAvatarColor) {
        val normalizedColor = SignalingCodec.normalizeHexColor(avatarColor)
        val nameChanged = localName != name || localUuid != uuid || localAvatarColor != normalizedColor
        localUuid = uuid
        localName = name
        localAvatarColor = normalizedColor
        if (nameChanged && wifiConnected) {
            ensureScope().launch(Dispatchers.IO) {
                restartNsdRegistration()
                sendDiscoveryLadderHeartbeat(includeSubnetProbe = false)
            }
        }
    }

    fun updatePowerState(
        mode: BatteryMode = batteryMode,
        screenOn: Boolean = isScreenOn,
        deviceIdle: Boolean = isDeviceIdle,
        uiVisible: Boolean = isUiVisible
    ) {
        val previousMode = batteryMode
        val previousUi = isUiVisible
        batteryMode = mode
        isScreenOn = screenOn
        isDeviceIdle = deviceIdle
        isUiVisible = uiVisible

        ensureScope().launch(Dispatchers.IO) {
            updateMulticastLock()
            updateNsdDiscoveryState()

            if (screenOn || (uiVisible && !previousUi) || mode != previousMode) {
                pruneExpiredPeers()
                restartHeartbeatLoop()
            }
        }
    }

    fun onWifiStateChanged(connected: Boolean, ip: String?) {
        val ipChanged = localIp != ip
        val connChanged = wifiConnected != connected
        wifiConnected = connected
        localIp = ip

        if (!connected) {
            stopAllNetworkActivity()
            return
        }

        if (connChanged || ipChanged) {
            ensureScope().launch(Dispatchers.IO) {
                syncDiscoveryState(restartRegistration = true)
                probeCachedPeersOnce()
                sendDiscoveryLadderHeartbeat(includeSubnetProbe = peersMap.isEmpty())
            }
        }
    }

    fun triggerManualRefresh() {
        if (!wifiConnected) return
        refreshPulseJob?.cancel()
        refreshPulseJob = ensureScope().launch(Dispatchers.IO) {
            isManualRefreshActive = true
            updateMulticastLock()
            stopNsdDiscovery()
            startNsdDiscovery()
            probeCachedPeersOnce()
            sendDiscoveryLadderHeartbeat(includeSubnetProbe = true)
            delay(8_000L)
            isManualRefreshActive = false
            updateMulticastLock()
            updateNsdDiscoveryState()
        }
    }

    suspend fun sendDirectProbe(ip: String) {
        if (!wifiConnected || localUuid.isBlank()) return
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            runCatching {
                val payload = SignalingCodec.encodeDiscoveryHeartbeat(
                    uuid = localUuid,
                    name = localName,
                    port = NetworkPorts.TCP_SIGNALING_PORT,
                    version = SignalingCodec.PROTOCOL_VERSION_V2,
                    ts = System.currentTimeMillis(),
                    rssi = WifiNetworkUtils.getWifiRssiDbm(appContext),
                    color = localAvatarColor
                )
                val target = InetAddress.getByName(ip)
                val packet = DatagramPacket(payload, payload.size, target, NetworkPorts.UDP_DISCOVERY_PORT)
                (udpSocket ?: DatagramSocket()).let { sock ->
                    val temp = sock !== udpSocket
                    sock.send(packet)
                    if (temp) sock.close()
                }
            }
        }
    }

    fun isHotspotIp(ip: String): Boolean = WifiNetworkUtils.isHotspotIp(ip)

    fun onGossipReceived(senderIp: String, gossip: SignalingMessage.Peers) {
        if (gossip.hop < 1 || gossip.hop > SignalingCodec.MAX_GOSSIP_HOP) return
        val senderPeer = peersMap.values.firstOrNull { it.ip == senderIp || senderIp in it.allIps }
        val now = System.currentTimeMillis()
        val updatedEntries = ArrayList<GossipPeerEntry>()

        for (entry in gossip.list) {
            if (entry.uuid == localUuid) continue
            if (now - entry.ts > NetworkPorts.GOSSIP_EXPIRY_MS) continue
            val existing = peersMap[entry.uuid]
            val primaryIp = entry.ips.firstOrNull() ?: continue

            val shouldMerge = existing == null ||
                (existing.source == DiscoverySource.GOSSIP && entry.ts > existing.lastSeenAtMs)
            if (shouldMerge) {
                val merged = DiscoveredPeer(
                    uuid = entry.uuid,
                    name = entry.name,
                    ip = primaryIp,
                    tcpPort = entry.port,
                    lastSeenAtMs = entry.ts,
                    source = DiscoverySource.GOSSIP,
                    allIps = entry.ips,
                    protocolVersion = gossip.protocolVersion,
                    bridgeUuid = senderPeer?.uuid ?: existing?.bridgeUuid,
                    bridgeName = senderPeer?.name ?: existing?.bridgeName,
                    isHotspotPeer = isHotspotIp(primaryIp)
                )
                peersMap[entry.uuid] = merged
                updatedEntries.add(entry)
                ensureScope().launch(Dispatchers.IO) {
                    peerRepository.cacheDiscoveredPeer(merged)
                    sendDirectProbe(primaryIp)
                }
            }
        }

        if (updatedEntries.isNotEmpty()) {
            _peersFlow.value = peersMap.toMap()
            AppLogger.i(TAG, "Gossip hop=${gossip.hop} from $senderIp merged=${updatedEntries.size} peers")
            if (gossip.hop < SignalingCodec.MAX_GOSSIP_HOP) {
                forwardGossip(hop = gossip.hop + 1, entries = updatedEntries, excludeIp = senderIp)
            }
        }
    }

    fun findRelayCandidate(targetUuid: String): DiscoveredPeer? {
        val target = peersMap[targetUuid]
        val preferredBridge = target?.bridgeUuid?.let { peersMap[it] }
        if (preferredBridge != null && preferredBridge.source != DiscoverySource.GOSSIP) {
            return preferredBridge
        }
        return peersMap.values.firstOrNull {
            it.uuid != targetUuid && it.source != DiscoverySource.GOSSIP
        }
    }

    fun stop() {
        refreshPulseJob?.cancel()
        refreshPulseJob = null
        stopAllNetworkActivity()
        resolveWorkerJob?.cancel()
        resolveWorkerJob = null
        activeScope?.coroutineContext?.get(Job)?.cancel()
        activeScope = null
    }

    private fun syncDiscoveryState(restartRegistration: Boolean) {
        if (!wifiConnected || localUuid.isBlank()) return
        if (restartRegistration) restartNsdRegistration()
        startUdpListener()
        updateMulticastLock()
        updateNsdDiscoveryState()
        restartHeartbeatLoop()
        restartGossipLoop()
    }

    private fun stopAllNetworkActivity() {
        heartbeatJob?.cancel(); heartbeatJob = null
        gossipJob?.cancel(); gossipJob = null
        debouncedGossipJob?.cancel(); debouncedGossipJob = null
        subnetProbeJob?.cancel(); subnetProbeJob = null
        stopNsdDiscovery()
        stopNsdRegistration()
        stopUdpListener()
        releaseMulticastLock()
        peersMap.clear()
        _peersFlow.value = emptyMap()
    }

    private fun updateMulticastLock() {
        val shouldHold = DiscoveryPolicy.shouldHoldMulticastLock(
            mode = batteryMode,
            isWifiConnected = wifiConnected,
            isScreenOn = isScreenOn,
            isManualRefreshActive = isManualRefreshActive
        )
        if (shouldHold) {
            if (!multicastLock.isHeld) runCatching { multicastLock.acquire() }
        } else {
            releaseMulticastLock()
        }
    }

    private fun releaseMulticastLock() {
        runCatching { if (multicastLock.isHeld) multicastLock.release() }
    }

    private fun updateNsdDiscoveryState() {
        val shouldDiscover = DiscoveryPolicy.shouldRunNsdDiscovery(
            mode = batteryMode,
            isWifiConnected = wifiConnected,
            isUiVisible = isUiVisible,
            isManualRefreshActive = isManualRefreshActive
        )
        if (shouldDiscover) startNsdDiscovery() else stopNsdDiscovery()
    }

    private fun restartNsdRegistration() {
        stopNsdRegistration()
        if (!wifiConnected || localUuid.isBlank()) return

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = localUuid
            serviceType = NetworkPorts.NSD_SERVICE_TYPE
            port = NetworkPorts.TCP_SIGNALING_PORT
            setAttribute("uuid", localUuid)
            setAttribute("name", localName.toByteArray(Charsets.UTF_8).take(48).toByteArray().toString(Charsets.UTF_8))
            setAttribute("port", NetworkPorts.TCP_SIGNALING_PORT.toString())
            setAttribute("v", SignalingCodec.PROTOCOL_VERSION_V2.toString())
            localAvatarColor?.let { setAttribute("color", it) }
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                registeredServiceName = nsdServiceInfo.serviceName
                AppLogger.d(TAG, "NSD registered ${nsdServiceInfo.serviceName}")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                registeredServiceName = null
            }
            override fun onServiceUnregistered(arg0: NsdServiceInfo) {
                registeredServiceName = null
            }
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                registeredServiceName = null
            }
        }
        registrationListener = listener
        runCatching { nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private fun stopNsdRegistration() {
        registrationListener?.let { runCatching { nsdManager.unregisterService(it) } }
        registrationListener = null
        registeredServiceName = null
    }

    private fun startNsdDiscovery() {
        if (discoveryListener != null || !wifiConnected) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit

            override fun onServiceFound(service: NsdServiceInfo) {
                val type = service.serviceType.trimEnd('.')
                if (type != NetworkPorts.NSD_SERVICE_TYPE.trimEnd('.')) return
                if (service.serviceName == localUuid) return
                if (registeredServiceName != null && service.serviceName == registeredServiceName) return
                resolveQueue.trySend(service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val existing = peersMap[service.serviceName]
                if (existing?.source == DiscoverySource.MDNS) {
                    peersMap.remove(service.serviceName)
                    _peersFlow.value = peersMap.toMap()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) = Unit

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                runCatching { nsdManager.stopServiceDiscovery(this) }
                if (discoveryListener === this) discoveryListener = null
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                if (discoveryListener === this) discoveryListener = null
            }
        }
        discoveryListener = listener
        runCatching {
            nsdManager.discoverServices(NetworkPorts.NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { discoveryListener = null }
    }

    private fun stopNsdDiscovery() {
        discoveryListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        discoveryListener = null
    }

    private suspend fun resolveServiceSequentially(service: NsdServiceInfo) {
        val resolved = withTimeoutOrNull(4_000L) {
            suspendCancellableCoroutine<NsdServiceInfo?> { cont ->
                val listener = object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        if (cont.isActive) cont.resume(serviceInfo)
                    }
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    nsdManager.resolveService(service, listener)
                }.onFailure { if (cont.isActive) cont.resume(null) }
            }
        } ?: return

        @Suppress("DEPRECATION")
        val hostIp = resolved.host?.hostAddress ?: return
        val attrs = resolved.attributes
        val protoVersion = attrs["v"]?.toString(Charsets.UTF_8)?.trim()?.toIntOrNull() ?: 1
        if (protoVersion != 1 && protoVersion != 2) return
        val uuid = attrs["uuid"]?.toString(Charsets.UTF_8)?.trim()?.ifEmpty { resolved.serviceName } ?: resolved.serviceName
        val name = attrs["name"]?.toString(Charsets.UTF_8)?.trim().orEmpty().ifEmpty { resolved.serviceName }
        val tcpPort = attrs["port"]?.toString(Charsets.UTF_8)?.toIntOrNull()
            ?: resolved.port.takeIf { it > 0 }
            ?: NetworkPorts.TCP_SIGNALING_PORT
        val avatarColor = SignalingCodec.normalizeHexColor(attrs["color"]?.toString(Charsets.UTF_8))

        if (uuid.isEmpty() || uuid == localUuid) return
        recordDiscoveredPeer(
            DiscoveredPeer(
                uuid = uuid,
                name = name,
                ip = hostIp,
                tcpPort = tcpPort,
                lastSeenAtMs = System.currentTimeMillis(),
                source = DiscoverySource.MDNS,
                protocolVersion = protoVersion,
                isHotspotPeer = isHotspotIp(hostIp),
                avatarColor = avatarColor
            )
        )
    }

    private fun startUdpListener() {
        if (udpListenJob?.isActive == true) return
        udpListenJob = ensureScope().launch(Dispatchers.IO) {
            val sock = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(NetworkPorts.UDP_DISCOVERY_PORT))
                }
            }.getOrNull() ?: return@launch

            udpSocket = sock
            val buf = ByteArray(1024)
            val packet = DatagramPacket(buf, buf.size)

            try {
                while (isActive && !sock.isClosed) {
                    packet.length = buf.size
                    sock.receive(packet)
                    val senderIp = packet.address?.hostAddress ?: continue
                    val parsed = SignalingCodec.decodeDiscovery(buf, packet.length) ?: continue
                    if (parsed.uuid == localUuid) continue

                    val existing = peersMap[parsed.uuid]
                    val scannedRecently = (System.currentTimeMillis() - (scannedIpsWindow[senderIp] ?: 0L)) < 12_000L
                    val source = when {
                        existing?.source == DiscoverySource.MDNS -> DiscoverySource.MDNS
                        existing == null && scannedRecently -> DiscoverySource.SCAN
                        else -> DiscoverySource.UDP
                    }

                    recordDiscoveredPeer(
                        DiscoveredPeer(
                            uuid = parsed.uuid,
                            name = parsed.name,
                            ip = senderIp,
                            tcpPort = parsed.port,
                            lastSeenAtMs = System.currentTimeMillis(),
                            source = source,
                            protocolVersion = parsed.version,
                            isHotspotPeer = isHotspotIp(senderIp),
                            avatarColor = parsed.color,
                            rssiDbm = parsed.rssi
                        )
                    )
                }
            } catch (_: Throwable) {
                // Closed on WiFi loss/stop
            } finally {
                runCatching { sock.close() }
                if (udpSocket === sock) udpSocket = null
            }
        }
    }

    private fun stopUdpListener() {
        udpListenJob?.cancel(); udpListenJob = null
        runCatching { udpSocket?.close() }
        udpSocket = null
    }

    private fun restartHeartbeatLoop() {
        heartbeatJob?.cancel()
        if (!wifiConnected || localUuid.isBlank()) return
        heartbeatJob = ensureScope().launch(Dispatchers.IO) {
            while (isActive && wifiConnected) {
                sendDiscoveryLadderHeartbeat(includeSubnetProbe = peersMap.isEmpty())
                val intervalMs = currentHeartbeatIntervalMs()
                pruneExpiredPeers(intervalMs)
                delay(intervalMs)
            }
        }
    }

    private fun restartGossipLoop() {
        gossipJob?.cancel()
        if (!wifiConnected || localUuid.isBlank()) return
        gossipJob = ensureScope().launch(Dispatchers.IO) {
            while (isActive && wifiConnected) {
                delay(NetworkPorts.GOSSIP_INTERVAL_MS)
                broadcastGossipToPeers()
            }
        }
    }

    private fun probeCachedPeersOnce() {
        if (!wifiConnected || localUuid.isBlank()) return
        ensureScope().launch(Dispatchers.IO) {
            val cachedEndpoints = peerRepository.getAllCachedEndpoints()
            val payload = SignalingCodec.encodeDiscoveryHeartbeat(
                uuid = localUuid,
                name = localName,
                port = NetworkPorts.TCP_SIGNALING_PORT,
                version = SignalingCodec.PROTOCOL_VERSION_V2,
                ts = System.currentTimeMillis(),
                rssi = WifiNetworkUtils.getWifiRssiDbm(appContext),
                color = localAvatarColor
            )
            val sock = udpSocket ?: return@launch
            for ((ip, _) in cachedEndpoints) {
                runCatching {
                    val target = InetAddress.getByName(ip)
                    sock.send(DatagramPacket(payload, payload.size, target, NetworkPorts.UDP_DISCOVERY_PORT))
                }
            }
        }
    }

    private fun sendDiscoveryLadderHeartbeat(includeSubnetProbe: Boolean) {
        if (!wifiConnected || localUuid.isBlank()) return
        val sock = udpSocket ?: return
        val payload = SignalingCodec.encodeDiscoveryHeartbeat(
            uuid = localUuid,
            name = localName,
            port = NetworkPorts.TCP_SIGNALING_PORT,
            version = SignalingCodec.PROTOCOL_VERSION_V2,
            ts = System.currentTimeMillis(),
            rssi = WifiNetworkUtils.getWifiRssiDbm(appContext),
            color = localAvatarColor
        )

        // Stage 2: UDP broadcast on EVERY active interface (including hotspot AP interfaces)
        for (target in WifiNetworkUtils.getAllActiveBroadcastAddresses()) {
            val packet = DatagramPacket(payload, payload.size, target, NetworkPorts.UDP_DISCOVERY_PORT)
            runCatching { sock.send(packet) }
        }

        // Stage 4: Hotspot gateway & default gateway probe
        for (gw in WifiNetworkUtils.getHotspotAndGatewayTargets(appContext)) {
            val packet = DatagramPacket(payload, payload.size, gw, NetworkPorts.UDP_DISCOVERY_PORT)
            runCatching { sock.send(packet) }
        }

        // Stage 3: Rate-limited /24 unicast probe when peer list is empty or on manual refresh
        if (includeSubnetProbe && (subnetProbeJob == null || subnetProbeJob?.isActive == false)) {
            subnetProbeJob = ensureScope().launch(Dispatchers.IO) {
                val hosts = WifiNetworkUtils.getSubnetSlash24Targets()
                val now = System.currentTimeMillis()
                var batch = 0
                for (host in hosts) {
                    if (!isActive || !wifiConnected || udpSocket == null) break
                    host.hostAddress?.let { scannedIpsWindow[it] = now }
                    val pkt = DatagramPacket(payload, payload.size, host, NetworkPorts.UDP_DISCOVERY_PORT)
                    runCatching { sock.send(pkt) }
                    batch++
                    if (batch % 16 == 0) {
                        delay(15L)
                    }
                }
            }
        }
    }

    private fun currentHeartbeatIntervalMs(): Long {
        return DiscoveryPolicy.computeHeartbeatIntervalMs(
            mode = batteryMode,
            isScreenOn = isScreenOn,
            isDeviceIdle = isDeviceIdle,
            isUiVisible = isUiVisible
        )
    }

    private fun pruneExpiredPeers(intervalMs: Long = currentHeartbeatIntervalMs()) {
        val now = System.currentTimeMillis()
        val directExpiryMs = DiscoveryPolicy.computePeerExpiryMs(intervalMs)
        var changed = false
        val iterator = peersMap.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val limit = if (entry.value.source == DiscoverySource.GOSSIP) {
                NetworkPorts.GOSSIP_EXPIRY_MS
            } else {
                directExpiryMs
            }
            if (now - entry.value.lastSeenAtMs > limit) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) _peersFlow.value = peersMap.toMap()
    }

    fun onHelloReceived(senderIp: String, hello: SignalingMessage.Hello) {
        if (hello.uuid == localUuid) return
        val existing = peersMap[hello.uuid]
        val resolvedColor = SignalingCodec.normalizeHexColor(hello.color) ?: existing?.avatarColor
        if (existing != null) {
            recordDiscoveredPeer(
                existing.copy(
                    name = hello.name.ifBlank { existing.name },
                    avatarColor = resolvedColor,
                    lastSeenAtMs = System.currentTimeMillis()
                )
            )
        } else {
            ensureScope().launch(Dispatchers.IO) {
                peerRepository.updateAvatarColor(hello.uuid, resolvedColor)
            }
        }
    }

    private fun recordDiscoveredPeer(peer: DiscoveredPeer) {
        val prev = peersMap[peer.uuid]
        val mergedIps = ((prev?.allIps.orEmpty()) + peer.ip).distinct()
        val updated = peer.copy(
            allIps = mergedIps,
            bridgeUuid = null,
            bridgeName = null,
            avatarColor = peer.avatarColor ?: prev?.avatarColor,
            rssiDbm = peer.rssiDbm ?: prev?.rssiDbm
        )
        peersMap[peer.uuid] = updated
        _peersFlow.value = peersMap.toMap()
        if (prev == null || prev.source != updated.source || prev.ip != updated.ip) {
            AppLogger.i(TAG, "Peer ${updated.name} (${updated.ip}) via ${updated.source.debugLabel}")
        }
        ensureScope().launch(Dispatchers.IO) {
            peerRepository.cacheDiscoveredPeer(updated)
            if (updated.avatarColor == null && wifiConnected && localUuid.isNotBlank()) {
                val reply = SignalingClient.sendHello(
                    ip = updated.ip,
                    port = updated.tcpPort,
                    uuid = localUuid,
                    name = localName,
                    color = localAvatarColor
                )
                if (reply != null) {
                    val color = SignalingCodec.normalizeHexColor(reply.color)
                    if (color != null) {
                        peersMap[updated.uuid] = updated.copy(avatarColor = color)
                        _peersFlow.value = peersMap.toMap()
                        peerRepository.updateAvatarColor(updated.uuid, color)
                    }
                }
            }
        }
        if (prev == null || prev.ip != peer.ip) {
            scheduleDebouncedGossip()
        }
    }

    private fun scheduleDebouncedGossip() {
        debouncedGossipJob?.cancel()
        debouncedGossipJob = ensureScope().launch(Dispatchers.IO) {
            delay(1_500L)
            broadcastGossipToPeers()
        }
    }

    private suspend fun broadcastGossipToPeers() {
        if (!wifiConnected || peersMap.isEmpty()) return
        val now = System.currentTimeMillis()
        val list = buildList {
            val myIps = WifiNetworkUtils.getAllLocalIpv4Addresses().toList()
            if (myIps.isNotEmpty() && localUuid.isNotBlank()) {
                add(GossipPeerEntry(localUuid, localName, myIps, NetworkPorts.TCP_SIGNALING_PORT, now))
            }
            peersMap.values.filter { it.source != DiscoverySource.GOSSIP }.forEach { peer ->
                add(GossipPeerEntry(peer.uuid, peer.name, peer.allIps, peer.tcpPort, peer.lastSeenAtMs))
            }
        }
        if (list.isEmpty()) return
        val msg = SignalingMessage.Peers(hop = 1, list = list)

        val directPeers = peersMap.values.filter { it.source != DiscoverySource.GOSSIP }.toList()
        for (target in directPeers) {
            ensureScope().launch(Dispatchers.IO) {
                val session = SignalingClient.connect(target.ip, target.tcpPort, connectTimeoutMs = 2_000)
                    ?: return@launch
                try {
                    session.send(msg)
                } finally {
                    session.close()
                }
            }
        }
    }

    private fun forwardGossip(hop: Int, entries: List<GossipPeerEntry>, excludeIp: String) {
        val msg = SignalingMessage.Peers(hop = hop, list = entries)
        val targets = peersMap.values.filter {
            it.source != DiscoverySource.GOSSIP && it.ip != excludeIp
        }.toList()
        for (target in targets) {
            ensureScope().launch(Dispatchers.IO) {
                val session = SignalingClient.connect(target.ip, target.tcpPort, connectTimeoutMs = 2_000)
                    ?: return@launch
                try {
                    session.send(msg)
                } finally {
                    session.close()
                }
            }
        }
    }

    companion object {
        private const val TAG = "LocalCallDisc"
    }
}
