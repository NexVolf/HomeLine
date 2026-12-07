package com.localcall.app.net

import com.localcall.app.model.ManualPeerPayload
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

data class CallCapabilities(
    val codecs: List<String> = listOf("pcm16"),
    val fec: Boolean = true,
    val relay: Boolean = true
)

data class GossipPeerEntry(
    val uuid: String,
    val name: String,
    val ips: List<String>,
    val port: Int,
    val ts: Long
)

data class ConfMember(
    val uuid: String,
    val name: String
)

sealed interface SignalingMessage {
    val protocolVersion: Int

    data class Invite(
        val uuid: String,
        val name: String,
        val audioPort: Int,
        val callId: String,
        val caps: CallCapabilities? = null,
        val via: String? = null,
        val targetUuid: String? = null,
        val confId: String? = null,
        val hostUuid: String? = null,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Ringing(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Waiting(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Accept(
        val callId: String,
        val audioPort: Int,
        val caps: CallCapabilities? = null,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Reject(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Busy(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class End(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Hold(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Resume(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Rec(
        val callId: String,
        val on: Boolean,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Add(
        val callId: String,
        val uuid: String,
        val name: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Conf(
        val confId: String,
        val members: List<ConfMember>,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Leave(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Ping(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2,
        val ts: Long? = null
    ) : SignalingMessage

    data class Pong(
        val callId: String,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2,
        val ts: Long? = null
    ) : SignalingMessage

    data class Hello(
        val uuid: String,
        val name: String,
        val color: String? = null,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class Peers(
        val hop: Int,
        val list: List<GossipPeerEntry>,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class WhoAmI(
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage

    data class IAm(
        val uuid: String,
        val name: String,
        val port: Int = NetworkPorts.TCP_SIGNALING_PORT,
        override val protocolVersion: Int = SignalingCodec.PROTOCOL_VERSION_V2
    ) : SignalingMessage
}

data class DiscoveryPacket(
    val type: String,
    val version: Int,
    val uuid: String,
    val name: String,
    val port: Int,
    val ts: Long? = null,
    val rssi: Int? = null,
    val color: String? = null
)

object SignalingCodec {
    const val PROTOCOL_VERSION_V1 = 1
    const val PROTOCOL_VERSION_V2 = 2
    const val MAX_GOSSIP_HOP = 2

    private val HEX_COLOR_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    fun normalizeHexColor(raw: String?): String? {
        val trimmed = raw?.trim() ?: return null
        return if (HEX_COLOR_REGEX.matches(trimmed)) trimmed.uppercase() else null
    }

    fun chooseCodec(callerCodecs: List<String>, calleeCodecs: List<String>): String {
        val normalizedCallee = calleeCodecs.map { it.lowercase() }.toSet()
        for (codec in callerCodecs) {
            val lower = codec.lowercase()
            if (lower in normalizedCallee) return lower
        }
        return "pcm16"
    }

    fun encode(message: SignalingMessage): String {
        val obj = JSONObject()
        obj.put("v", message.protocolVersion)
        when (message) {
            is SignalingMessage.Invite -> {
                obj.put("t", "INVITE")
                obj.put("uuid", message.uuid)
                obj.put("name", message.name)
                obj.put("audioPort", message.audioPort)
                obj.put("callId", message.callId)
                message.caps?.let { obj.put("caps", encodeCaps(it)) }
                message.via?.takeIf { it.isNotBlank() }?.let { obj.put("via", it) }
                message.targetUuid?.takeIf { it.isNotBlank() }?.let { obj.put("to", it) }
                message.confId?.takeIf { it.isNotBlank() }?.let { obj.put("conf", it) }
                message.hostUuid?.takeIf { it.isNotBlank() }?.let { obj.put("host", it) }
            }
            is SignalingMessage.Ringing -> {
                obj.put("t", "RINGING")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Waiting -> {
                obj.put("t", "WAITING")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Accept -> {
                obj.put("t", "ACCEPT")
                obj.put("callId", message.callId)
                obj.put("audioPort", message.audioPort)
                message.caps?.let { obj.put("caps", encodeCaps(it)) }
            }
            is SignalingMessage.Reject -> {
                obj.put("t", "REJECT")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Busy -> {
                obj.put("t", "BUSY")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.End -> {
                obj.put("t", "END")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Hold -> {
                obj.put("t", "HOLD")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Resume -> {
                obj.put("t", "RESUME")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Rec -> {
                obj.put("t", "REC")
                obj.put("callId", message.callId)
                obj.put("on", message.on)
            }
            is SignalingMessage.Add -> {
                obj.put("t", "ADD")
                obj.put("callId", message.callId)
                obj.put("uuid", message.uuid)
                obj.put("name", message.name)
            }
            is SignalingMessage.Conf -> {
                obj.put("t", "CONF")
                obj.put("confId", message.confId)
                val arr = JSONArray()
                for (member in message.members.take(16)) {
                    arr.put(
                        JSONObject()
                            .put("uuid", member.uuid)
                            .put("name", member.name)
                    )
                }
                obj.put("members", arr)
            }
            is SignalingMessage.Leave -> {
                obj.put("t", "LEAVE")
                obj.put("callId", message.callId)
            }
            is SignalingMessage.Ping -> {
                obj.put("t", "PING")
                obj.put("callId", message.callId)
                message.ts?.let { obj.put("ts", it) }
            }
            is SignalingMessage.Pong -> {
                obj.put("t", "PONG")
                obj.put("callId", message.callId)
                message.ts?.let { obj.put("ts", it) }
            }
            is SignalingMessage.Hello -> {
                obj.put("t", "HELLO")
                obj.put("uuid", message.uuid)
                obj.put("name", message.name)
                normalizeHexColor(message.color)?.let { obj.put("color", it) }
            }
            is SignalingMessage.Peers -> {
                obj.put("t", "PEERS")
                obj.put("hop", message.hop)
                val arr = JSONArray()
                for (entry in message.list) {
                    val item = JSONObject()
                        .put("uuid", entry.uuid)
                        .put("name", entry.name)
                        .put("port", entry.port)
                        .put("ts", entry.ts)
                    val ipArr = JSONArray()
                    entry.ips.forEach { ipArr.put(it) }
                    item.put("ips", ipArr)
                    arr.put(item)
                }
                obj.put("list", arr)
            }
            is SignalingMessage.WhoAmI -> {
                obj.put("t", "WHOAMI")
            }
            is SignalingMessage.IAm -> {
                obj.put("t", "IAM")
                obj.put("uuid", message.uuid)
                obj.put("name", message.name)
                obj.put("port", message.port)
            }
        }
        return obj.toString()
    }

    fun decode(line: String): SignalingMessage? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return null
        return runCatching {
            val obj = JSONObject(trimmed)
            val version = obj.optInt("v", -1)
            if (version != PROTOCOL_VERSION_V1 && version != PROTOCOL_VERSION_V2) {
                return@runCatching null
            }
            when (obj.optString("t").uppercase()) {
                "INVITE" -> {
                    val uuid = obj.optString("uuid").trim()
                    val name = obj.optString("name").trim().ifEmpty { "HomeLine User" }
                    val audioPort = obj.optInt("audioPort", 0)
                    val callId = obj.optString("callId").trim()
                    val caps = obj.optJSONObject("caps")?.let { decodeCaps(it) }
                    val via = optNonEmptyString(obj, "via")
                    val targetUuid = optNonEmptyString(obj, "to")
                    val confId = optNonEmptyString(obj, "conf")
                    val hostUuid = optNonEmptyString(obj, "host")
                    if (uuid.isEmpty() || callId.isEmpty() || audioPort !in 1..65535) null
                    else SignalingMessage.Invite(uuid, name, audioPort, callId, caps, via, targetUuid, confId, hostUuid, version)
                }
                "RINGING" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Ringing(callId, version)
                }
                "WAITING" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Waiting(callId, version)
                }
                "ACCEPT" -> {
                    val callId = obj.optString("callId").trim()
                    val audioPort = obj.optInt("audioPort", 0)
                    val caps = obj.optJSONObject("caps")?.let { decodeCaps(it) }
                    if (callId.isEmpty() || audioPort !in 1..65535) null
                    else SignalingMessage.Accept(callId, audioPort, caps, version)
                }
                "REJECT" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Reject(callId, version)
                }
                "BUSY" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Busy(callId, version)
                }
                "END" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.End(callId, version)
                }
                "HOLD" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Hold(callId, version)
                }
                "RESUME" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Resume(callId, version)
                }
                "REC" -> {
                    val callId = obj.optString("callId").trim()
                    val on = if (obj.has("on") && !obj.isNull("on")) obj.optBoolean("on", false) else return@runCatching null
                    if (callId.isEmpty() || !obj.has("on")) null else SignalingMessage.Rec(callId, on, version)
                }
                "ADD" -> {
                    val callId = obj.optString("callId").trim()
                    val uuid = obj.optString("uuid").trim()
                    val name = obj.optString("name").trim().ifEmpty { "HomeLine User" }
                    if (callId.isEmpty() || uuid.isEmpty()) null else SignalingMessage.Add(callId, uuid, name, version)
                }
                "CONF" -> {
                    val confId = obj.optString("confId").trim()
                    val arr = obj.optJSONArray("members") ?: return@runCatching null
                    if (confId.isEmpty()) return@runCatching null
                    val members = ArrayList<ConfMember>(arr.length().coerceAtMost(16))
                    for (i in 0 until arr.length().coerceAtMost(16)) {
                        val item = arr.optJSONObject(i) ?: continue
                        val uuid = item.optString("uuid").trim()
                        val name = item.optString("name").trim().ifEmpty { "HomeLine User" }
                        if (uuid.isNotEmpty()) members.add(ConfMember(uuid, name))
                    }
                    SignalingMessage.Conf(confId, members, version)
                }
                "LEAVE" -> {
                    val callId = obj.optString("callId").trim()
                    if (callId.isEmpty()) null else SignalingMessage.Leave(callId, version)
                }
                "PING" -> {
                    val callId = obj.optString("callId").trim()
                    val ts = if (obj.has("ts") && !obj.isNull("ts")) obj.optLong("ts") else null
                    if (callId.isEmpty()) null else SignalingMessage.Ping(callId, version, ts)
                }
                "PONG" -> {
                    val callId = obj.optString("callId").trim()
                    val ts = if (obj.has("ts") && !obj.isNull("ts")) obj.optLong("ts") else null
                    if (callId.isEmpty()) null else SignalingMessage.Pong(callId, version, ts)
                }
                "HELLO" -> {
                    val uuid = obj.optString("uuid").trim()
                    val name = obj.optString("name").trim().ifEmpty { "HomeLine User" }
                    val color = normalizeHexColor(if (obj.has("color") && !obj.isNull("color")) obj.optString("color") else null)
                    if (uuid.isEmpty()) null else SignalingMessage.Hello(uuid, name, color, version)
                }
                "PEERS" -> {
                    val hop = obj.optInt("hop", 1)
                    if (hop < 1 || hop > MAX_GOSSIP_HOP) return@runCatching null
                    val arr = obj.optJSONArray("list") ?: return@runCatching null
                    val list = ArrayList<GossipPeerEntry>(arr.length())
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val uuid = item.optString("uuid").trim()
                        val name = item.optString("name").trim().ifEmpty { "HomeLine User" }
                        val port = item.optInt("port", NetworkPorts.TCP_SIGNALING_PORT)
                        val ts = item.optLong("ts", 0L)
                        val ipsArr = item.optJSONArray("ips")
                        val ips = ArrayList<String>()
                        if (ipsArr != null) {
                            for (j in 0 until ipsArr.length()) {
                                val ip = ipsArr.optString(j).trim()
                                if (PeerQrCodec.isValidIpv4(ip)) ips.add(ip)
                            }
                        }
                        if (uuid.isNotEmpty() && ips.isNotEmpty() && port in 1..65535 && ts > 0L) {
                            list.add(GossipPeerEntry(uuid, name, ips, port, ts))
                        }
                    }
                    SignalingMessage.Peers(hop, list, version)
                }
                "WHOAMI" -> SignalingMessage.WhoAmI(version)
                "IAM" -> {
                    val uuid = obj.optString("uuid").trim()
                    val name = obj.optString("name").trim().ifEmpty { "HomeLine User" }
                    val port = obj.optInt("port", NetworkPorts.TCP_SIGNALING_PORT)
                    if (uuid.isEmpty() || port !in 1..65535) null
                    else SignalingMessage.IAm(uuid, name, port, version)
                }
                else -> null
            }
        }.getOrNull()
    }

    fun encodeDiscoveryHeartbeat(
        uuid: String,
        name: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT,
        version: Int = PROTOCOL_VERSION_V2,
        ts: Long? = null,
        rssi: Int? = null,
        color: String? = null
    ): ByteArray {
        val json = JSONObject()
            .put("t", "HB")
            .put("v", version)
            .put("uuid", uuid)
            .put("name", name)
            .put("port", port)
        ts?.let { json.put("ts", it) }
        rssi?.let { json.put("rssi", it) }
        normalizeHexColor(color)?.let { json.put("color", it) }
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeDiscovery(data: ByteArray, length: Int): DiscoveryPacket? {
        if (length <= 0) return null
        return runCatching {
            val text = String(data, 0, length, Charsets.UTF_8).trim()
            val obj = JSONObject(text)
            val version = obj.optInt("v", -1)
            val type = obj.optString("t").uppercase()
            val uuid = obj.optString("uuid").trim()
            val name = obj.optString("name").trim().ifEmpty { "HomeLine User" }
            val port = obj.optInt("port", NetworkPorts.TCP_SIGNALING_PORT)
            val ts = if (obj.has("ts") && !obj.isNull("ts")) obj.optLong("ts") else null
            val rssi = if (obj.has("rssi") && !obj.isNull("rssi")) obj.optInt("rssi") else null
            val color = normalizeHexColor(
                if (obj.has("color") && !obj.isNull("color")) obj.optString("color") else null
            )
            if ((version == PROTOCOL_VERSION_V1 || version == PROTOCOL_VERSION_V2) &&
                type == "HB" && uuid.isNotEmpty() && port in 1..65535
            ) {
                DiscoveryPacket(type, version, uuid, name, port, ts, rssi, color)
            } else {
                null
            }
        }.getOrNull()
    }

    private fun encodeCaps(caps: CallCapabilities): JSONObject {
        val arr = JSONArray()
        caps.codecs.forEach { arr.put(it) }
        return JSONObject()
            .put("codecs", arr)
            .put("fec", caps.fec)
            .put("relay", caps.relay)
    }

    private fun optNonEmptyString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key).trim().ifEmpty { null }
    }

    private fun decodeCaps(obj: JSONObject): CallCapabilities {
        val arr = obj.optJSONArray("codecs")
        val codecs = ArrayList<String>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val c = arr.optString(i).trim().lowercase()
                if (c.isNotEmpty()) codecs.add(c)
            }
        }
        return CallCapabilities(
            codecs = if (codecs.isEmpty()) listOf("pcm16") else codecs,
            fec = obj.optBoolean("fec", false),
            relay = obj.optBoolean("relay", false)
        )
    }
}

object PeerQrCodec {
    fun encodeQrPayload(
        uuid: String,
        name: String,
        ip: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT
    ): String {
        return JSONObject()
            .put("app", "homeline")
            .put("v", SignalingCodec.PROTOCOL_VERSION_V2)
            .put("uuid", uuid)
            .put("name", name)
            .put("ip", ip)
            .put("port", port)
            .toString()
    }

    fun encodeShareUri(
        uuid: String,
        name: String,
        ip: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT
    ): String {
        val encName = URLEncoder.encode(name, "UTF-8")
        return "homeline://peer?uuid=$uuid&name=$encName&ip=$ip&port=$port"
    }

    fun parsePayload(raw: String): ManualPeerPayload? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        if (text.startsWith("{")) {
            return runCatching {
                val obj = JSONObject(text)
                val ip = obj.optString("ip").trim()
                if (!isValidIpv4(ip)) return@runCatching null
                val uuid = obj.optString("uuid").trim().ifEmpty { null }
                val name = obj.optString("name").trim().ifEmpty { ip }
                val port = obj.optInt("port", NetworkPorts.TCP_SIGNALING_PORT).coerceIn(1, 65535)
                ManualPeerPayload(uuid = uuid, name = name, ip = ip, port = port)
            }.getOrNull()
        }

        if (text.startsWith("homeline://", ignoreCase = true) ||
            text.startsWith("localcall://", ignoreCase = true)
        ) {
            val query = text.substringAfter('?', "")
            if (query.isEmpty()) return null
            val params = query.split('&').mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) null
                else pair.substring(0, idx) to runCatching {
                    URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }.getOrDefault(pair.substring(idx + 1))
            }.toMap()
            val ip = params["ip"]?.trim().orEmpty()
            if (!isValidIpv4(ip)) return null
            val uuid = params["uuid"]?.trim()?.ifEmpty { null }
            val name = params["name"]?.trim()?.ifEmpty { ip } ?: ip
            val port = params["port"]?.toIntOrNull()?.coerceIn(1, 65535) ?: NetworkPorts.TCP_SIGNALING_PORT
            return ManualPeerPayload(uuid = uuid, name = name, ip = ip, port = port)
        }

        val parts = text.split(':')
        val ip = parts[0].trim()
        if (!isValidIpv4(ip)) return null
        val port = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(1, 65535) ?: NetworkPorts.TCP_SIGNALING_PORT
        return ManualPeerPayload(uuid = null, name = ip, ip = ip, port = port)
    }

    fun isValidIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3) return@all false
            val num = part.toIntOrNull() ?: return@all false
            num in 0..255
        }
    }
}
