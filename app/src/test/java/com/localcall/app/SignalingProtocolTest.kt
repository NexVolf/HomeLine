package com.localcall.app

import com.localcall.app.net.CallCapabilities
import com.localcall.app.net.ConfMember
import com.localcall.app.net.GossipPeerEntry
import com.localcall.app.net.PeerQrCodec
import com.localcall.app.net.SignalingCodec
import com.localcall.app.net.SignalingMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalingProtocolTest {

    @Test
    fun `round trips all v2 signaling JSON messages including WAITING HOLD RESUME PEERS`() {
        val callId = "9f1c2b3a-4d5e-6f7a-8b9c-0d1e2f3a4b5c"
        val caps = CallCapabilities(codecs = listOf("opus", "pcm16"), fec = true, relay = true)
        val messages = listOf(
            SignalingMessage.Invite("uuid-1", "Alice", 51000, callId, caps, via = "bridge-1", targetUuid = "bob-1", confId = "conf-1", hostUuid = "uuid-1"),
            SignalingMessage.Ringing(callId),
            SignalingMessage.Waiting(callId),
            SignalingMessage.Accept(callId, 52000, CallCapabilities(listOf("opus"), fec = true, relay = true)),
            SignalingMessage.Reject(callId),
            SignalingMessage.Busy(callId),
            SignalingMessage.End(callId),
            SignalingMessage.Hold(callId),
            SignalingMessage.Resume(callId),
            SignalingMessage.Rec(callId, true),
            SignalingMessage.Rec(callId, false),
            SignalingMessage.Add(callId, "uuid-3", "Charlie"),
            SignalingMessage.Conf(
                confId = "conf-1",
                members = listOf(ConfMember("uuid-1", "Alice"), ConfMember("bob-1", "Bob"), ConfMember("uuid-3", "Charlie"))
            ),
            SignalingMessage.Leave(callId),
            SignalingMessage.Ping(callId, ts = 1733390001234L),
            SignalingMessage.Pong(callId, ts = 1733390001234L),
            SignalingMessage.Hello("uuid-1", "Alice", "#28CD41"),
            SignalingMessage.Peers(
                hop = 1,
                list = listOf(GossipPeerEntry("p-1", "Peer 1", listOf("192.168.1.50"), 45455, 1733390000000L))
            ),
            SignalingMessage.WhoAmI(),
            SignalingMessage.IAm("uuid-2", "Bob", 45455)
        )

        for (msg in messages) {
            val encoded = SignalingCodec.encode(msg)
            assertFalse("Encoded line must not contain newline", encoded.contains('\n'))
            val obj = JSONObject(encoded)
            assertEquals(2, obj.getInt("v"))
            assertTrue(obj.has("t"))
            val decoded = SignalingCodec.decode(encoded)
            assertEquals(msg, decoded)
        }
    }

    @Test
    fun `backward compatible with v1 messages and negotiates common codec in caller order`() {
        val v1Invite = SignalingCodec.decode(
            """{"t":"INVITE","v":1,"uuid":"old-1","name":"Legacy","audioPort":54321,"callId":"c-1"}"""
        ) as? SignalingMessage.Invite
        assertEquals(1, v1Invite?.protocolVersion)
        assertNull(v1Invite?.caps)

        assertEquals(
            "opus",
            SignalingCodec.chooseCodec(listOf("opus", "pcm16"), listOf("pcm16", "opus"))
        )
        assertEquals(
            "pcm16",
            SignalingCodec.chooseCodec(listOf("opus", "pcm16"), listOf("pcm16"))
        )
    }

    @Test
    fun `rejects malformed or out-of-range gossip hop safely`() {
        assertNull(SignalingCodec.decode(""))
        assertNull(SignalingCodec.decode("not json"))
        assertNull(SignalingCodec.decode("""{"t":"UNKNOWN","v":2}"""))
        assertNull(SignalingCodec.decode("""{"t":"RINGING","v":99,"callId":"c-1"}"""))
        assertNull(SignalingCodec.decode("""{"t":"PEERS","v":2,"hop":3,"list":[]}"""))
        assertNull(SignalingCodec.decode("""{"t":"END","v":2}"""))
    }

    @Test
    fun `round trips UDP HB discovery packet v2 and accepts v1`() {
        val bytes = SignalingCodec.encodeDiscoveryHeartbeat("dev-123", "Pixel", 45455, 2)
        val obj = JSONObject(String(bytes, Charsets.UTF_8))
        assertEquals("HB", obj.getString("t"))
        assertEquals(2, obj.getInt("v"))
        assertEquals("dev-123", obj.getString("uuid"))

        val parsed = SignalingCodec.decodeDiscovery(bytes, bytes.size)
        assertEquals(2, parsed?.version)
        assertEquals("HB", parsed?.type)

        val v1Bytes = """{"t":"HB","v":1,"uuid":"old","name":"Old","port":45455}""".toByteArray()
        assertEquals(1, SignalingCodec.decodeDiscovery(v1Bytes, v1Bytes.size)?.version)
    }

    @Test
    fun `parses QR JSON, share URI, and manual IP inputs`() {
        val qr = PeerQrCodec.encodeQrPayload("u-1", "Alice Phone", "192.168.1.42", 45455)
        val parsedQr = PeerQrCodec.parsePayload(qr)
        assertEquals("u-1", parsedQr?.uuid)
        assertEquals("Alice Phone", parsedQr?.name)
        assertEquals("192.168.1.42", parsedQr?.ip)
        assertEquals(45455, parsedQr?.port)

        val uri = PeerQrCodec.encodeShareUri("u-2", "Bob & Co", "10.0.0.15", 45456)
        val parsedUri = PeerQrCodec.parsePayload(uri)
        assertEquals("u-2", parsedUri?.uuid)
        assertEquals("Bob & Co", parsedUri?.name)

        assertTrue(PeerQrCodec.isValidIpv4("192.168.1.1"))
        assertFalse(PeerQrCodec.isValidIpv4("999.1.1.1"))
        assertNull(PeerQrCodec.parsePayload("not-an-ip"))
    }
}
