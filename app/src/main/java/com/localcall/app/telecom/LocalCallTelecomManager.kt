package com.localcall.app.telecom

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import com.localcall.app.data.AppLogger
import com.localcall.app.service.NotificationHelper

/**
 * Registers and wraps Android TelecomManager with CAPABILITY_SELF_MANAGED so
 * incoming VoIP calls gain OS-level full-screen / lock-screen wake & audio privileges.
 * Never blocks or interrupts fallback Layers 2-4 if registration or OEM Telecom fails.
 */
object LocalCallTelecomManager {
    private const val ACCOUNT_ID = "localcall_self_managed"

    @Volatile
    private var lastRegisterError: String? = null

    fun accountHandle(context: Context): PhoneAccountHandle {
        val component = ComponentName(context.applicationContext, LocalCallConnectionService::class.java)
        return PhoneAccountHandle(component, ACCOUNT_ID)
    }

    fun ensureRegistered(context: Context): Boolean {
        val appCtx = context.applicationContext
        val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        return runCatching {
            val handle = accountHandle(appCtx)
            val capabilities = PhoneAccount.CAPABILITY_SELF_MANAGED
            val account = PhoneAccount.builder(handle, "HomeLine")
                .setCapabilities(capabilities)
                .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
                .build()
            tm.registerPhoneAccount(account)
            lastRegisterError = null
            true
        }.getOrElse { err ->
            lastRegisterError = err.message ?: err.javaClass.simpleName
            AppLogger.popup("Telecom PhoneAccount registration failed: ${lastRegisterError}", isError = true)
            false
        }
    }

    fun isPhoneAccountHealthy(context: Context): Boolean {
        val appCtx = context.applicationContext
        val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        ensureRegistered(appCtx)
        return runCatching {
            val acct = tm.getPhoneAccount(accountHandle(appCtx))
            acct != null && acct.hasCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
        }.getOrDefault(false)
    }

    fun statusDescription(context: Context): String {
        if (isPhoneAccountHealthy(context)) return "Self-managed VoIP PhoneAccount registered"
        return lastRegisterError ?: "Calling account not registered"
    }

    fun buildCallingAccountsSettingsIntent(): Intent {
        return Intent(TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
    }

    fun addIncomingCall(
        context: Context,
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        inviteArrivalMs: Long
    ): Boolean {
        val appCtx = context.applicationContext
        val tm = appCtx.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager ?: return false
        if (!ensureRegistered(appCtx)) return false

        return runCatching {
            val handle = accountHandle(appCtx)
            val safeUser = peerUuid.filter { it.isLetterOrDigit() || it == '-' }.ifEmpty { "peer" }
            val uri = Uri.fromParts(PhoneAccount.SCHEME_SIP, "$safeUser@localcall.local", null)
            val extras = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, uri)
                putString(NotificationHelper.EXTRA_CALL_ID, callId)
                putString(NotificationHelper.EXTRA_PEER_UUID, peerUuid)
                putString(NotificationHelper.EXTRA_PEER_NAME, peerName)
                putString(NotificationHelper.EXTRA_PEER_IP, peerIp)
                putLong(NotificationHelper.EXTRA_INVITE_ARRIVAL_MS, inviteArrivalMs)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !tm.isIncomingCallPermitted(handle)
            ) {
                AppLogger.popup("Telecom isIncomingCallPermitted=false for handle; attempting anyway")
            }
            tm.addNewIncomingCall(handle, extras)
            AppLogger.popup("Layer 1 Telecom addNewIncomingCall dispatched callId=$callId")
            true
        }.getOrElse { err ->
            AppLogger.popup("Layer 1 Telecom addNewIncomingCall failed: ${err.message}", isError = true)
            false
        }
    }
}
