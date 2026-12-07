package com.localcall.app.telecom

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import com.localcall.app.IncomingCallActivity
import com.localcall.app.LocalCallApp
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PopupDisplayStep
import com.localcall.app.service.NotificationHelper
import java.util.concurrent.ConcurrentHashMap

class LocalCallConnectionService : ConnectionService() {

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        val extras = request?.extras
        val callId = extras?.getString(NotificationHelper.EXTRA_CALL_ID).orEmpty()
        val peerUuid = extras?.getString(NotificationHelper.EXTRA_PEER_UUID).orEmpty()
        val peerName = extras?.getString(NotificationHelper.EXTRA_PEER_NAME)?.takeIf { it.isNotBlank() } ?: "HomeLine"
        val peerIp = extras?.getString(NotificationHelper.EXTRA_PEER_IP).orEmpty()
        val inviteArrivalMs = extras?.getLong(NotificationHelper.EXTRA_INVITE_ARRIVAL_MS, SystemClock.elapsedRealtime())
            ?: SystemClock.elapsedRealtime()

        val conn = LocalCallConnection(
            app = application as? LocalCallApp,
            callId = callId,
            peerUuid = peerUuid,
            peerName = peerName,
            peerIp = peerIp,
            inviteArrivalMs = inviteArrivalMs
        ).apply {
            val safeUser = peerUuid.filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "peer" }
            setAddress(Uri.fromParts(PhoneAccount.SCHEME_SIP, "$safeUser@localcall.local", null), TelecomManager.PRESENTATION_ALLOWED)
            setCallerDisplayName(peerName, TelecomManager.PRESENTATION_ALLOWED)
            setConnectionProperties(Connection.PROPERTY_SELF_MANAGED)
            setConnectionCapabilities(
                Connection.CAPABILITY_HOLD or
                    Connection.CAPABILITY_SUPPORT_HOLD or
                    Connection.CAPABILITY_MUTE
            )
            setAudioModeIsVoip(true)
            setRinging()
        }

        if (callId.isNotBlank()) {
            activeConnections[callId]?.let { old ->
                runCatching {
                    old.setDisconnected(DisconnectCause(DisconnectCause.CANCELED))
                    old.destroy()
                }
            }
            activeConnections[callId] = conn
        }
        AppLogger.popup("Telecom Connection created (RINGING) callId=$callId caller=$peerName")
        return conn
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ) {
        val callId = request?.extras?.getString(NotificationHelper.EXTRA_CALL_ID).orEmpty()
        AppLogger.popup("Telecom onCreateIncomingConnectionFailed callId=$callId", isError = true)
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        val conn = LocalCallConnection(
            app = application as? LocalCallApp,
            callId = request?.extras?.getString(NotificationHelper.EXTRA_CALL_ID).orEmpty(),
            peerUuid = request?.extras?.getString(NotificationHelper.EXTRA_PEER_UUID).orEmpty(),
            peerName = request?.extras?.getString(NotificationHelper.EXTRA_PEER_NAME).orEmpty().ifBlank { "HomeLine" },
            peerIp = request?.extras?.getString(NotificationHelper.EXTRA_PEER_IP).orEmpty(),
            inviteArrivalMs = SystemClock.elapsedRealtime()
        ).apply {
            setConnectionProperties(Connection.PROPERTY_SELF_MANAGED)
            setAudioModeIsVoip(true)
            setDialing()
        }
        if (conn.callId.isNotBlank()) {
            activeConnections[conn.callId] = conn
        }
        return conn
    }

    inner class LocalCallConnection(
        private val app: LocalCallApp?,
        val callId: String,
        private val peerUuid: String,
        private val peerName: String,
        private val peerIp: String,
        private val inviteArrivalMs: Long
    ) : Connection() {

        override fun onShowIncomingCallUi() {
            AppLogger.popup("Telecom onShowIncomingCallUi() callId=$callId activityVisible=${IncomingCallActivity.isVisible}")
            val appCtx = app ?: return
            if (!IncomingCallActivity.isVisible) {
                val intent = Intent(appCtx, IncomingCallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NO_USER_ACTION
                    putExtra(NotificationHelper.EXTRA_CALL_ID, callId)
                    putExtra(NotificationHelper.EXTRA_PEER_UUID, peerUuid)
                    putExtra(NotificationHelper.EXTRA_PEER_NAME, peerName)
                    putExtra(NotificationHelper.EXTRA_PEER_IP, peerIp)
                    putExtra(NotificationHelper.EXTRA_INVITE_ARRIVAL_MS, inviteArrivalMs)
                    putExtra(NotificationHelper.EXTRA_LAUNCH_STEP, PopupDisplayStep.TELECOM_SELF_MANAGED.name)
                }
                runCatching { appCtx.startActivity(intent) }
                    .onFailure { AppLogger.popup("Telecom onShowIncomingCallUi startActivity failed: ${it.message}", isError = true) }
            }
        }

        override fun onAnswer(videoState: Int) {
            AppLogger.popup("Telecom Connection.onAnswer() callId=$callId")
            setActive()
            app?.container?.callManager?.acceptIncomingCall(requireVisibleUiLaunch = true)
        }

        override fun onAnswer() {
            onAnswer(0)
        }

        override fun onReject() {
            AppLogger.popup("Telecom Connection.onReject() callId=$callId")
            setDisconnected(DisconnectCause(DisconnectCause.REJECTED))
            destroy()
            activeConnections.remove(callId)
            app?.container?.callManager?.declineIncomingCall()
        }

        override fun onDisconnect() {
            AppLogger.popup("Telecom Connection.onDisconnect() callId=$callId")
            setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
            destroy()
            activeConnections.remove(callId)
            app?.container?.callManager?.endCall()
        }

        override fun onAbort() {
            onDisconnect()
        }

        override fun onHold() {
            setOnHold()
            app?.container?.callManager?.setHoldFromTelecom(true)
        }

        override fun onUnhold() {
            setActive()
            app?.container?.callManager?.setHoldFromTelecom(false)
        }
    }

    companion object {
        private val activeConnections = ConcurrentHashMap<String, LocalCallConnection>()

        fun markActive(callId: String) {
            if (callId.isBlank()) return
            activeConnections[callId]?.let { conn ->
                runCatching { conn.setActive() }
            }
        }

        fun markOnHold(callId: String, onHold: Boolean) {
            if (callId.isBlank()) return
            activeConnections[callId]?.let { conn ->
                runCatching {
                    if (onHold) conn.setOnHold() else conn.setActive()
                }
            }
        }

        fun markDisconnected(callId: String, causeCode: Int = DisconnectCause.LOCAL) {
            if (callId.isBlank()) return
            activeConnections.remove(callId)?.let { conn ->
                runCatching {
                    conn.setDisconnected(DisconnectCause(causeCode))
                    conn.destroy()
                }
            }
        }

        fun disconnectAll(causeCode: Int = DisconnectCause.LOCAL) {
            val keys = activeConnections.keys.toList()
            keys.forEach { markDisconnected(it, causeCode) }
        }
    }
}
