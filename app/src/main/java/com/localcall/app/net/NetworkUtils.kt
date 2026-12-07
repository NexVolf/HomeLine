package com.localcall.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetworkPorts {
    const val UDP_DISCOVERY_PORT = 45454
    const val TCP_SIGNALING_PORT = 45455
    const val NSD_SERVICE_TYPE = "_localcall._tcp"
    const val DIRECT_CONNECT_TIMEOUT_MS = 3_000
    const val CALL_ANSWER_TIMEOUT_MS = 30_000L
    const val SIGNALING_PING_INTERVAL_MS = 5_000L
    const val SIGNALING_READ_TIMEOUT_MS = 15_000L
    const val GOSSIP_INTERVAL_MS = 30_000L
    const val GOSSIP_EXPIRY_MS = 5 * 60 * 1_000L
}

data class WifiStatus(
    val connected: Boolean = false,
    val localIp: String? = null,
    val isHotspotHost: Boolean = false,
    val interfaceIps: List<Pair<String, String>> = emptyList(),
    val networkHandle: Long = 0L
)

object WifiNetworkUtils {
    private val HOTSPOT_GATEWAYS = listOf("192.168.43.1", "192.168.49.1", "172.20.10.1")
    private val HOTSPOT_IFACE_PREFIXES = listOf("ap", "softap", "swlan", "p2p", "wlan", "rndis")

    /**
     * Returns all local active non-loopback non-cellular interface names paired with their IPv4 addresses.
     */
    fun getLocalInterfaceIps(): List<Pair<String, String>> {
        val result = ArrayList<Pair<String, String>>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name?.lowercase().orEmpty()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) continue
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) {
                            result.add(iface.name to ip)
                        }
                    }
                }
            }
        }
        return result
    }

    fun isHostingHotspot(interfaceIps: List<Pair<String, String>> = getLocalInterfaceIps()): Boolean {
        return interfaceIps.any { (iface, ip) ->
            val lower = iface.lowercase()
            lower.startsWith("ap") ||
                lower.startsWith("softap") ||
                lower.startsWith("swlan") ||
                lower.startsWith("p2p") ||
                ip == "192.168.43.1" ||
                ip == "192.168.49.1" ||
                ip == "172.20.10.1"
        }
    }

    fun isHotspotIp(ip: String): Boolean {
        return ip.startsWith("192.168.43.") ||
            ip.startsWith("192.168.49.") ||
            ip.startsWith("172.20.10.") ||
            getLocalInterfaceIps().any { (iface, localIp) ->
                val lower = iface.lowercase()
                val isHotspotIface = lower.startsWith("ap") || lower.startsWith("softap") || lower.startsWith("swlan")
                if (!isHotspotIface) return@any false
                val localPrefix = localIp.substringBeforeLast('.')
                localPrefix.isNotEmpty() && ip.startsWith("$localPrefix.")
            }
    }

    fun getLocalWifiIpv4(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            @Suppress("DEPRECATION")
            for (network in cm.allNetworks) {
                val caps = cm.getNetworkCapabilities(network) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val lp = cm.getLinkProperties(network) ?: continue
                val addr = lp.linkAddresses
                    .map { it.address }
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }
                    ?: lp.linkAddresses.map { it.address }
                        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                if (addr != null && !addr.hostAddress.isNullOrBlank()) {
                    return addr.hostAddress
                }
            }
        }
        return getAllLocalIpv4Addresses().firstOrNull()
    }

    fun getAllLocalIpv4Addresses(): Set<String> =
        getLocalInterfaceIps().map { it.second }.toSet()

    fun getAllActiveBroadcastAddresses(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name?.lowercase().orEmpty()
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun")) continue
                for (ifAddr in iface.interfaceAddresses) {
                    val addr = ifAddr.address
                    if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) continue
                    val bcast = ifAddr.broadcast
                    if (bcast is Inet4Address) {
                        targets.add(bcast)
                    } else {
                        // Compute /24 fallback broadcast for hotspot interfaces where broadcast() can be null
                        val ip = addr.hostAddress ?: continue
                        val prefix = ip.substringBeforeLast('.')
                        if (prefix.isNotEmpty()) {
                            runCatching { InetAddress.getByName("$prefix.255") }.getOrNull()?.let { targets.add(it) }
                        }
                    }
                }
            }
        }
        if (targets.isEmpty()) {
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        }
        return targets.toList()
    }

    fun getDefaultGatewayIpv4(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        @Suppress("DEPRECATION")
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val lp = cm.getLinkProperties(network) ?: continue
            val gw = lp.routes.firstOrNull { route ->
                route.isDefaultRoute && route.gateway is Inet4Address && !route.gateway!!.isAnyLocalAddress
            }?.gateway as? Inet4Address
            if (gw?.hostAddress != null) return gw.hostAddress
        }
        return null
    }

    fun getHotspotAndGatewayTargets(context: Context): List<InetAddress> {
        val ips = linkedSetOf<String>()
        ips.addAll(HOTSPOT_GATEWAYS)
        getDefaultGatewayIpv4(context)?.let { ips.add(it) }
        for (local in getAllLocalIpv4Addresses()) {
            val dot = local.lastIndexOf('.')
            if (dot > 0) {
                ips.add("${local.substring(0, dot)}.1")
            }
        }
        val self = getAllLocalIpv4Addresses()
        return ips.filter { it !in self }
            .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
    }

    fun getSubnetSlash24Targets(): List<InetAddress> {
        val self = getAllLocalIpv4Addresses()
        val prefixes = self.mapNotNull { ip ->
            val dot = ip.lastIndexOf('.')
            if (dot > 0) ip.substring(0, dot) else null
        }.distinct()

        val result = ArrayList<InetAddress>(prefixes.size * 254)
        for (prefix in prefixes) {
            for (host in 1..254) {
                val candidate = "$prefix.$host"
                if (candidate in self) continue
                runCatching { InetAddress.getByName(candidate) }.getOrNull()?.let { result.add(it) }
            }
        }
        return result
    }

    fun getBroadcastTargets(localIp: String?): List<InetAddress> = getAllActiveBroadcastAddresses()

    /**
     * Reads current WiFi RSSI in dBm (-120..-1) if available, without throwing or blocking.
     */
    fun getWifiRssiDbm(context: Context): Int? {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                @Suppress("DEPRECATION")
                for (network in cm?.allNetworks.orEmpty()) {
                    val caps = cm?.getNetworkCapabilities(network) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                    val info = caps.transportInfo as? WifiInfo
                    if (info != null && info.rssi in -120..-1) {
                        return info.rssi
                    }
                }
            }
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val rssi = wm?.connectionInfo?.rssi
            if (rssi != null && rssi in -120..-1) return rssi
        }
        return null
    }
}

class WifiNetworkMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val connectivityManager by lazy {
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }

    // Bug A.2 fix: start with empty state; populate strictly asynchronously on Dispatchers.IO
    private val _wifiStatus = MutableStateFlow(WifiStatus())
    val wifiStatus: StateFlow<WifiStatus> = _wifiStatus.asStateFlow()

    @Volatile
    private var registered = false
    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            monitorScope.launch { refreshStatus(network) }
        }

        override fun onLinkPropertiesChanged(
            network: Network,
            linkProperties: android.net.LinkProperties
        ) {
            monitorScope.launch { refreshStatus(network) }
        }

        override fun onLost(network: Network) {
            monitorScope.launch { _wifiStatus.value = readCurrentStatus() }
        }
    }

    fun start() {
        if (!registered) {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            runCatching {
                connectivityManager.registerNetworkCallback(request, callback)
                registered = true
            }
        }
        refreshNow()
    }

    fun stop() {
        if (!registered) return
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        registered = false
    }

    fun refreshNow() {
        monitorScope.launch {
            _wifiStatus.value = readCurrentStatus()
        }
    }

    private fun refreshStatus(network: Network) {
        val lp = connectivityManager.getLinkProperties(network)
        val ip = lp?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
            ?: WifiNetworkUtils.getLocalWifiIpv4(appContext)
        val ifaceIps = WifiNetworkUtils.getLocalInterfaceIps()
        _wifiStatus.value = WifiStatus(
            connected = ip != null || ifaceIps.isNotEmpty() || isAnyWifiNetworkPresent(),
            localIp = ip ?: ifaceIps.firstOrNull()?.second,
            isHotspotHost = WifiNetworkUtils.isHostingHotspot(ifaceIps),
            interfaceIps = ifaceIps,
            networkHandle = network.networkHandle
        )
    }

    private fun readCurrentStatus(): WifiStatus {
        val ifaceIps = WifiNetworkUtils.getLocalInterfaceIps()
        @Suppress("DEPRECATION")
        for (network in connectivityManager.allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val lp = connectivityManager.getLinkProperties(network)
            val ip = lp?.linkAddresses
                ?.map { it.address }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.hostAddress
                ?: WifiNetworkUtils.getLocalWifiIpv4(appContext)
            return WifiStatus(
                connected = true,
                localIp = ip ?: ifaceIps.firstOrNull()?.second,
                isHotspotHost = WifiNetworkUtils.isHostingHotspot(ifaceIps),
                interfaceIps = ifaceIps,
                networkHandle = network.networkHandle
            )
        }
        // Feature B.5: Support Phone Hosting Personal Hotspot (AP interface active even without client WiFi)
        if (ifaceIps.isNotEmpty()) {
            return WifiStatus(
                connected = true,
                localIp = ifaceIps.first().second,
                isHotspotHost = WifiNetworkUtils.isHostingHotspot(ifaceIps),
                interfaceIps = ifaceIps,
                networkHandle = 0L
            )
        }
        return WifiStatus(connected = false, localIp = null, isHotspotHost = false, interfaceIps = emptyList(), networkHandle = 0L)
    }

    private fun isAnyWifiNetworkPresent(): Boolean {
        @Suppress("DEPRECATION")
        return connectivityManager.allNetworks.any { network ->
            connectivityManager.getNetworkCapabilities(network)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }
}
