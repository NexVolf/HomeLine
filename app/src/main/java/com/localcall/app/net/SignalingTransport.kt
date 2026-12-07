package com.localcall.app.net

import com.localcall.app.model.ManualPeerPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

class SignalingSession(
    private val socket: Socket
) {
    private val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
    private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
    private val writeMutex = Mutex()

    val remoteIp: String = socket.inetAddress?.hostAddress.orEmpty()

    val isClosed: Boolean
        get() = socket.isClosed

    fun setReadTimeout(timeoutMs: Int) {
        runCatching { socket.soTimeout = timeoutMs }
    }

    suspend fun send(message: SignalingMessage): Boolean = withContext(Dispatchers.IO) {
        writeMutex.withLock {
            runCatching {
                if (socket.isClosed) return@runCatching false
                writer.write(SignalingCodec.encode(message))
                writer.write("\n")
                writer.flush()
                true
            }.getOrDefault(false)
        }
    }

    suspend fun readNext(): SignalingMessage? = withContext(Dispatchers.IO) {
        while (!socket.isClosed) {
            val line = try {
                reader.readLine()
            } catch (_: Throwable) {
                return@withContext null
            } ?: return@withContext null

            val decoded = SignalingCodec.decode(line)
            if (decoded != null) {
                return@withContext decoded
            }
        }
        null
    }

    fun close() {
        runCatching { socket.close() }
    }
}

object SignalingClient {
    suspend fun connect(
        ip: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT,
        connectTimeoutMs: Int = NetworkPorts.DIRECT_CONNECT_TIMEOUT_MS
    ): SignalingSession? = withContext(Dispatchers.IO) {
        runCatching {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(ip, port), connectTimeoutMs)
            SignalingSession(socket)
        }.getOrNull()
    }

    suspend fun probePeer(
        ip: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT
    ): ManualPeerPayload? = withContext(Dispatchers.IO) {
        val session = connect(ip, port, connectTimeoutMs = 2_500) ?: return@withContext null
        try {
            session.setReadTimeout(2_500)
            if (!session.send(SignalingMessage.WhoAmI())) return@withContext null
            val reply = session.readNext() as? SignalingMessage.IAm ?: return@withContext null
            ManualPeerPayload(
                uuid = reply.uuid,
                name = reply.name,
                ip = ip,
                port = reply.port
            )
        } finally {
            session.close()
        }
    }

    /**
     * Measures TCP round-trip time to a peer by sending PING with sender timestamp "ts"
     * and waiting for PONG with echoed timestamp (no clock sync required).
     */
    suspend fun probeRttMs(
        ip: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT,
        timeoutMs: Int = 2_000
    ): Long? = withContext(Dispatchers.IO) {
        val session = connect(ip, port, connectTimeoutMs = timeoutMs) ?: return@withContext null
        try {
            session.setReadTimeout(timeoutMs)
            val wallTs = System.currentTimeMillis()
            val startNs = System.nanoTime()
            val callId = "probe-${UUID.randomUUID()}"
            if (!session.send(SignalingMessage.Ping(callId = callId, ts = wallTs))) return@withContext null
            val reply = session.readNext() as? SignalingMessage.Pong ?: return@withContext null
            if (reply.callId != callId) return@withContext null
            val rttMs = (System.nanoTime() - startNs) / 1_000_000L
            rttMs.coerceAtLeast(1L)
        } finally {
            session.close()
        }
    }

    suspend fun sendHello(
        ip: String,
        port: Int = NetworkPorts.TCP_SIGNALING_PORT,
        uuid: String,
        name: String,
        color: String?
    ): SignalingMessage.Hello? = withContext(Dispatchers.IO) {
        val session = connect(ip, port, connectTimeoutMs = 2_000) ?: return@withContext null
        try {
            session.setReadTimeout(2_000)
            if (!session.send(SignalingMessage.Hello(uuid, name, color))) return@withContext null
            session.readNext() as? SignalingMessage.Hello
        } finally {
            session.close()
        }
    }
}

class SignalingServer(
    private val localIdentityProvider: suspend () -> Triple<String, String, String?>,
    private val onIncomingInvite: suspend (SignalingSession, SignalingMessage.Invite) -> Unit,
    private val onRelayInvite: suspend (CoroutineScope, SignalingSession, SignalingMessage.Invite) -> Unit,
    private val onGossipReceived: suspend (String, SignalingMessage.Peers) -> Unit,
    private val onHelloReceived: suspend (String, SignalingMessage.Hello) -> Unit = { _, _ -> }
) {
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var serverScope: CoroutineScope? = null
    private var acceptJob: Job? = null

    fun start(port: Int = NetworkPorts.TCP_SIGNALING_PORT) {
        if (acceptJob?.isActive == true) return
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
        serverScope = scope
        acceptJob = scope.launch {
            while (isActive) {
                val server = runCatching {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                }.getOrNull()

                if (server == null) {
                    kotlinx.coroutines.delay(1_500L)
                    continue
                }
                serverSocket = server

                try {
                    while (isActive && !server.isClosed) {
                        val clientSocket = server.accept()
                        clientSocket.tcpNoDelay = true
                        launch {
                            handleClientSocket(scope, clientSocket)
                        }
                    }
                } catch (_: Throwable) {
                    // Socket closed on stop
                } finally {
                    runCatching { server.close() }
                    if (serverSocket === server) serverSocket = null
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        serverScope?.coroutineContext?.get(Job)?.cancel()
        serverScope = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleClientSocket(scope: CoroutineScope, clientSocket: Socket) {
        val session = SignalingSession(clientSocket)
        session.setReadTimeout(5_000)
        val firstMessage = session.readNext()
        val (localUuid, localName, localColor) = localIdentityProvider()

        when (firstMessage) {
            is SignalingMessage.WhoAmI -> {
                session.send(
                    SignalingMessage.IAm(
                        uuid = localUuid,
                        name = localName,
                        port = NetworkPorts.TCP_SIGNALING_PORT,
                        protocolVersion = firstMessage.protocolVersion
                    )
                )
                session.close()
            }
            is SignalingMessage.Ping -> {
                session.send(
                    SignalingMessage.Pong(
                        callId = firstMessage.callId,
                        protocolVersion = firstMessage.protocolVersion,
                        ts = firstMessage.ts
                    )
                )
                session.close()
            }
            is SignalingMessage.Hello -> {
                onHelloReceived(session.remoteIp, firstMessage)
                if (localUuid.isNotBlank()) {
                    session.send(
                        SignalingMessage.Hello(
                            uuid = localUuid,
                            name = localName,
                            color = localColor,
                            protocolVersion = firstMessage.protocolVersion
                        )
                    )
                }
                session.close()
            }
            is SignalingMessage.Peers -> {
                onGossipReceived(session.remoteIp, firstMessage)
                session.close()
            }
            is SignalingMessage.Invite -> {
                if (firstMessage.via == localUuid && !firstMessage.targetUuid.isNullOrBlank()) {
                    onRelayInvite(scope, session, firstMessage)
                } else {
                    session.setReadTimeout(NetworkPorts.CALL_ANSWER_TIMEOUT_MS.toInt() + 5_000)
                    onIncomingInvite(session, firstMessage)
                }
            }
            else -> session.close()
        }
    }
}
