package com.localcall.app.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

/**
 * Non-decoding transparent relay bridge for peers reachable via an intermediary node.
 * Forwards TCP signaling lines between Caller <-> Bridge <-> Callee and raw UDP audio packets.
 */
object RelayBridge {
    fun startBridge(
        scope: CoroutineScope,
        callerSession: SignalingSession,
        invite: SignalingMessage.Invite,
        calleeIp: String,
        calleePort: Int
    ) {
        scope.launch(Dispatchers.IO) {
            val calleeSession = SignalingClient.connect(calleeIp, calleePort, NetworkPorts.DIRECT_CONNECT_TIMEOUT_MS)
            if (calleeSession == null) {
                callerSession.send(SignalingMessage.End(invite.callId, invite.protocolVersion))
                callerSession.close()
                return@launch
            }

            val sockCallerSide = runCatching { DatagramSocket(0) }.getOrNull()
            val sockCalleeSide = runCatching { DatagramSocket(0) }.getOrNull()
            if (sockCallerSide == null || sockCalleeSide == null) {
                runCatching { sockCallerSide?.close() }
                runCatching { sockCalleeSide?.close() }
                callerSession.send(SignalingMessage.End(invite.callId, invite.protocolVersion))
                callerSession.close()
                calleeSession.close()
                return@launch
            }

            val relayPortForCaller = sockCallerSide.localPort
            val relayPortForCallee = sockCalleeSide.localPort

            val callerAudioAddr = AtomicReference<InetSocketAddress?>(
                runCatching { InetSocketAddress(InetAddress.getByName(callerSession.remoteIp), invite.audioPort) }.getOrNull()
            )
            val calleeAudioAddr = AtomicReference<InetSocketAddress?>(null)

            val forwardedInvite = SignalingMessage.Invite(
                uuid = invite.uuid,
                name = invite.name,
                audioPort = relayPortForCallee,
                callId = invite.callId,
                caps = invite.caps,
                via = null,
                targetUuid = null,
                confId = invite.confId,
                hostUuid = invite.hostUuid,
                protocolVersion = invite.protocolVersion
            )
            if (!calleeSession.send(forwardedInvite)) {
                callerSession.close()
                calleeSession.close()
                sockCallerSide.close()
                sockCalleeSide.close()
                return@launch
            }

            val udpJobA = launch(Dispatchers.IO) {
                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    while (isActive && !sockCallerSide.isClosed) {
                        pkt.length = buf.size
                        sockCallerSide.receive(pkt)
                        callerAudioAddr.set(InetSocketAddress(pkt.address, pkt.port))
                        val dst = calleeAudioAddr.get() ?: continue
                        val out = DatagramPacket(buf, pkt.length, dst.address, dst.port)
                        runCatching { sockCalleeSide.send(out) }
                    }
                } catch (_: Throwable) {}
            }

            val udpJobB = launch(Dispatchers.IO) {
                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    while (isActive && !sockCalleeSide.isClosed) {
                        pkt.length = buf.size
                        sockCalleeSide.receive(pkt)
                        calleeAudioAddr.set(InetSocketAddress(pkt.address, pkt.port))
                        val dst = callerAudioAddr.get() ?: continue
                        val out = DatagramPacket(buf, pkt.length, dst.address, dst.port)
                        runCatching { sockCallerSide.send(out) }
                    }
                } catch (_: Throwable) {}
            }

            callerSession.setReadTimeout(NetworkPorts.CALL_ANSWER_TIMEOUT_MS.toInt() + 5_000)
            calleeSession.setReadTimeout(NetworkPorts.CALL_ANSWER_TIMEOUT_MS.toInt() + 5_000)

            val tcpAtoB = launch(Dispatchers.IO) {
                while (isActive) {
                    val msg = callerSession.readNext() ?: break
                    calleeSession.send(msg)
                    if (msg is SignalingMessage.End || msg is SignalingMessage.Reject) break
                }
            }

            val tcpBtoA = launch(Dispatchers.IO) {
                while (isActive) {
                    val msg = calleeSession.readNext() ?: break
                    val outgoing = if (msg is SignalingMessage.Accept) {
                        calleeAudioAddr.set(runCatching {
                            InetSocketAddress(InetAddress.getByName(calleeIp), msg.audioPort)
                        }.getOrNull())
                        callerSession.setReadTimeout(NetworkPorts.SIGNALING_READ_TIMEOUT_MS.toInt())
                        calleeSession.setReadTimeout(NetworkPorts.SIGNALING_READ_TIMEOUT_MS.toInt())
                        msg.copy(audioPort = relayPortForCaller)
                    } else {
                        msg
                    }
                    callerSession.send(outgoing)
                    if (msg is SignalingMessage.End || msg is SignalingMessage.Reject || msg is SignalingMessage.Busy) break
                }
            }

            // Wait until either TCP leg finishes, then tear down everything
            kotlinx.coroutines.selects.select<Unit> {
                tcpAtoB.onJoin {}
                tcpBtoA.onJoin {}
            }

            tcpAtoB.cancel()
            tcpBtoA.cancel()
            udpJobA.cancel()
            udpJobB.cancel()
            callerSession.close()
            calleeSession.close()
            runCatching { sockCallerSide.close() }
            runCatching { sockCalleeSide.close() }
        }
    }
}
