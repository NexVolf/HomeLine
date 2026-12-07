package com.localcall.app

import android.app.Application
import android.content.Context
import com.localcall.app.data.LocalCallDatabase
import com.localcall.app.data.PeerRepository
import com.localcall.app.data.SettingsRepository
import com.localcall.app.net.CallManager
import com.localcall.app.net.DiscoveryManager
import com.localcall.app.net.LinkQualityTracker
import com.localcall.app.net.NetworkPorts
import com.localcall.app.net.SignalingServer
import com.localcall.app.net.WifiNetworkMonitor
import com.localcall.app.service.IncomingAlertPlayer
import com.localcall.app.service.NotificationHelper

/**
 * Holds lazily-initialized singletons backed strictly by [applicationContext].
 * Never stores Activity, View, or Compose references.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(appContext)
    }

    val database: LocalCallDatabase by lazy {
        LocalCallDatabase.getInstance(appContext)
    }

    val peerRepository: PeerRepository by lazy {
        PeerRepository(
            contactDao = database.contactDao(),
            peerCacheDao = database.peerCacheDao(),
            callHistoryDao = database.callHistoryDao()
        )
    }

    val notificationHelper: NotificationHelper by lazy {
        NotificationHelper(appContext)
    }

    val alertPlayer: IncomingAlertPlayer by lazy {
        IncomingAlertPlayer(appContext)
    }

    val wifiMonitor: WifiNetworkMonitor by lazy {
        WifiNetworkMonitor(appContext)
    }

    val discoveryManager: DiscoveryManager by lazy {
        DiscoveryManager(appContext, peerRepository)
    }

    val linkQualityTracker: LinkQualityTracker by lazy {
        LinkQualityTracker()
    }

    val callManager: CallManager by lazy {
        CallManager(
            context = appContext,
            settingsRepository = settingsRepository,
            peerRepository = peerRepository,
            discoveryManager = discoveryManager,
            alertPlayer = alertPlayer,
            notificationHelper = notificationHelper,
            linkQualityTracker = linkQualityTracker
        )
    }

    val signalingServer: SignalingServer by lazy {
        SignalingServer(
            localIdentityProvider = {
                val s = settingsRepository.currentSettings()
                Triple(s.deviceUuid, s.displayName, s.avatarColor)
            },
            onIncomingInvite = { session, invite ->
                callManager.onIncomingSocketInvite(session, invite)
            },
            onRelayInvite = { scope, callerSession, invite ->
                val targetUuid = invite.targetUuid.orEmpty()
                val live = discoveryManager.peersFlow.value[targetUuid]
                val cached = peerRepository.resolveCachedEndpoint(targetUuid)
                val targetIp = live?.ip ?: cached?.first.orEmpty()
                val targetPort = live?.tcpPort ?: cached?.second ?: NetworkPorts.TCP_SIGNALING_PORT
                if (targetIp.isBlank()) {
                    callerSession.send(com.localcall.app.net.SignalingMessage.End(invite.callId, invite.protocolVersion))
                    callerSession.close()
                } else {
                    com.localcall.app.net.RelayBridge.startBridge(
                        scope = scope,
                        callerSession = callerSession,
                        invite = invite,
                        calleeIp = targetIp,
                        calleePort = targetPort
                    )
                }
            },
            onGossipReceived = { senderIp, gossip ->
                discoveryManager.onGossipReceived(senderIp, gossip)
            },
            onHelloReceived = { senderIp, hello ->
                discoveryManager.onHelloReceived(senderIp, hello)
            }
        )
    }

    fun startSignalingPort(): Int = NetworkPorts.TCP_SIGNALING_PORT
}

class LocalCallApp : Application() {
    val container: AppContainer by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { AppContainer(this) }
}

object AppVisibilityTracker {
    @Volatile
    var isForeground: Boolean = false
}
