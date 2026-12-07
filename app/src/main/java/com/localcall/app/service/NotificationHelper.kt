package com.localcall.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.localcall.app.IncomingCallActivity
import com.localcall.app.MainActivity
import com.localcall.app.R
import com.localcall.app.data.AppLogger
import com.localcall.app.data.PopupDisplayStep

class NotificationHelper(context: Context) {
    private val appContext = context.applicationContext
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    fun ensureChannels(ringtoneUriString: String = "") {
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            "HomeLine Background Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps HomeLine reachable for incoming WiFi calls"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }

        // Delete legacy/superseded incoming channels so "incoming_call_v3" is always clean and IMPORTANCE_HIGH
        runCatching {
            notificationManager.notificationChannels.orEmpty().forEach { existing ->
                if (existing.id == LEGACY_INCOMING_CHANNEL ||
                    existing.id == LEGACY_INCOMING_CHANNEL_V2 ||
                    existing.id == LEGACY_SERVICE_CHANNEL ||
                    existing.id == LEGACY_MISSED_CHANNEL ||
                    existing.id.startsWith(LEGACY_INCOMING_PREFIX)
                ) {
                    notificationManager.deleteNotificationChannel(existing.id)
                }
            }
        }

        val incomingChannel = NotificationChannel(
            CHANNEL_INCOMING,
            "Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Full-screen alerts and heads-up rings for incoming HomeLine calls"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setBypassDnd(false)
            // Audio ringtone & repeating vibration are driven directly by IncomingAlertPlayer
            // on USAGE_NOTIFICATION_RINGTONE so OEMs never mute or double-ring calls.
            setSound(null, null)
            enableVibration(false)
        }

        val missedChannel = NotificationChannel(
            CHANNEL_MISSED_CALL,
            "Missed Calls",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Notifications for missed HomeLine voice calls"
        }

        notificationManager.createNotificationChannel(serviceChannel)
        notificationManager.createNotificationChannel(incomingChannel)
        notificationManager.createNotificationChannel(missedChannel)
        AppLogger.d(
            IncomingAlertPlayer.TAG,
            "Ensured channels ($CHANNEL_INCOMING importance=${getIncomingChannelImportanceLabel()})"
        )
    }

    fun buildIdleNotification(wifiConnected: Boolean): Notification {
        val openAppIntent = PendingIntent.getActivity(
            appContext,
            10,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = if (wifiConnected) {
            "Listening for WiFi calls"
        } else {
            "Waiting for WiFi or Hotspot connection"
        }

        return NotificationCompat.Builder(appContext, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification_call)
            .setContentTitle("HomeLine is ready")
            .setContentText(subtitle)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openAppIntent)
            .build()
    }

    fun buildActiveCallNotification(peerName: String, isMuted: Boolean = false): Notification {
        val openCallIntent = PendingIntent.getActivity(
            appContext,
            11,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_CALL, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val muteCallIntent = PendingIntent.getBroadcast(
            appContext,
            13,
            Intent(appContext, CallActionReceiver::class.java).apply {
                action = CallActionReceiver.ACTION_TOGGLE_MUTE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val endCallIntent = PendingIntent.getBroadcast(
            appContext,
            12,
            Intent(appContext, CallActionReceiver::class.java).apply {
                action = CallActionReceiver.ACTION_END_CALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(appContext, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification_call)
            .setContentTitle(peerName)
            .setContentText(if (isMuted) "HomeLine Audio • Muted" else "HomeLine Audio in progress")
            .setOngoing(true)
            .setSilent(true)
            .setUsesChronometer(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(openCallIntent)
            .addAction(R.drawable.ic_notification_call, if (isMuted) "Unmute" else "Mute", muteCallIntent)
            .addAction(R.drawable.ic_notification_call, "End", endCallIntent)
            .build()
    }

    fun updateActiveCallNotification(peerName: String, isMuted: Boolean) {
        if (!hasPostNotificationPermission()) return
        runCatching {
            NotificationManagerCompat.from(appContext)
                .notify(NOTIFICATION_ID_SERVICE, buildActiveCallNotification(peerName, isMuted))
        }
    }

    fun buildIncomingCallNotification(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        inviteArrivalMs: Long = SystemClock.elapsedRealtime()
    ): Notification {
        ensureChannels()

        // Unique PendingIntent requestCodes per callId so stale Intents are never reused
        val baseReq = 4000 + ((callId.hashCode() and 0x7FFF) * 4)

        val fullScreenIntent = Intent(appContext, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(EXTRA_CALL_ID, callId)
            putExtra(EXTRA_PEER_UUID, peerUuid)
            putExtra(EXTRA_PEER_NAME, peerName)
            putExtra(EXTRA_PEER_IP, peerIp)
            putExtra(EXTRA_INVITE_ARRIVAL_MS, inviteArrivalMs)
            putExtra(EXTRA_LAUNCH_STEP, PopupDisplayStep.FULL_SCREEN_INTENT.name)
        }
        val fullScreenPendingIntent = PendingIntent.getActivity(
            appContext,
            baseReq,
            fullScreenIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val acceptIntent = Intent(appContext, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION
            putExtra(EXTRA_CALL_ID, callId)
            putExtra(EXTRA_PEER_UUID, peerUuid)
            putExtra(EXTRA_PEER_NAME, peerName)
            putExtra(EXTRA_PEER_IP, peerIp)
            putExtra(EXTRA_INVITE_ARRIVAL_MS, inviteArrivalMs)
            putExtra(EXTRA_AUTO_ACCEPT, true)
            putExtra(EXTRA_LAUNCH_STEP, PopupDisplayStep.HEADS_UP_NOTIFICATION.name)
        }
        val acceptPendingIntent = PendingIntent.getActivity(
            appContext,
            baseReq + 1,
            acceptIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val declinePendingIntent = PendingIntent.getBroadcast(
            appContext,
            baseReq + 2,
            Intent(appContext, CallActionReceiver::class.java).apply {
                action = CallActionReceiver.ACTION_DECLINE_CALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appContext, CHANNEL_INCOMING)
            .setSmallIcon(R.drawable.ic_notification_call)
            .setContentTitle(peerName)
            .setContentText("Incoming HomeLine Audio")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(false)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setContentIntent(fullScreenPendingIntent)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(peerName)
                .setImportant(true)
                .build()
            builder.setStyle(
                NotificationCompat.CallStyle.forIncomingCall(
                    caller,
                    declinePendingIntent,
                    acceptPendingIntent
                )
            )
        } else {
            // Plain actions fallback below API 31 for universal OEM compatibility
            builder
                .addAction(R.drawable.ic_notification_call, "Decline", declinePendingIntent)
                .addAction(R.drawable.ic_notification_call, "Answer", acceptPendingIntent)
        }

        return builder.build()
    }

    fun showIncomingCallNotification(
        callId: String,
        peerUuid: String,
        peerName: String,
        peerIp: String,
        inviteArrivalMs: Long = SystemClock.elapsedRealtime()
    ) {
        val notification = buildIncomingCallNotification(callId, peerUuid, peerName, peerIp, inviteArrivalMs)
        if (!hasPostNotificationPermission()) {
            AppLogger.popup("POST_NOTIFICATIONS missing; cannot notify incoming notification", isError = true)
            return
        }
        runCatching {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID_INCOMING, notification)
            AppLogger.popup("Posted incoming notification on $CHANNEL_INCOMING (id=$NOTIFICATION_ID_INCOMING)")
        }.onFailure {
            AppLogger.popup("Failed to notify incoming notification: ${it.message}", isError = true)
        }
    }

    fun cancelIncomingCallNotification() {
        runCatching {
            NotificationManagerCompat.from(appContext).cancel(NOTIFICATION_ID_INCOMING)
        }
    }

    fun showMissedCallNotification(
        peerUuid: String,
        peerName: String,
        peerIp: String,
        peerPort: Int,
        isCallWaitingBusy: Boolean = false
    ) {
        if (!hasPostNotificationPermission()) return

        val callbackIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            action = MainActivity.ACTION_CALLBACK_PEER
            putExtra(EXTRA_PEER_UUID, peerUuid)
            putExtra(EXTRA_PEER_NAME, peerName)
            putExtra(EXTRA_PEER_IP, peerIp)
            putExtra(EXTRA_PEER_PORT, peerPort)
        }
        val callbackPendingIntent = PendingIntent.getActivity(
            appContext,
            (peerUuid.hashCode() and 0x7FFF) + 3000,
            callbackIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openHistoryIntent = PendingIntent.getActivity(
            appContext,
            200,
            Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(EXTRA_OPEN_HISTORY, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (isCallWaitingBusy) "Missed call while busy" else "Missed call"
        val body = "$peerName tried to reach you on HomeLine"

        val notification = NotificationCompat.Builder(appContext, CHANNEL_MISSED_CALL)
            .setSmallIcon(R.drawable.ic_notification_call)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setContentIntent(openHistoryIntent)
            .addAction(R.drawable.ic_notification_call, "Call back", callbackPendingIntent)
            .build()

        val id = NOTIFICATION_ID_MISSED_BASE + (peerUuid.hashCode() and 0x03FF)
        runCatching {
            NotificationManagerCompat.from(appContext).notify(id, notification)
        }
    }

    fun canUseFullScreenIntent(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            notificationManager.canUseFullScreenIntent()
        } else {
            true
        }
    }

    fun canDrawOverlays(): Boolean {
        return Settings.canDrawOverlays(appContext)
    }

    fun areNotificationsEnabled(): Boolean {
        return hasPostNotificationPermission() &&
            NotificationManagerCompat.from(appContext).areNotificationsEnabled()
    }

    fun isIncomingChannelHealthy(): Boolean {
        ensureChannels()
        val channel = notificationManager.getNotificationChannel(CHANNEL_INCOMING) ?: return false
        return channel.importance >= NotificationManager.IMPORTANCE_HIGH
    }

    fun getIncomingChannelImportanceLabel(): String {
        val ch = notificationManager.getNotificationChannel(CHANNEL_INCOMING) ?: return "MISSING"
        return when (ch.importance) {
            NotificationManager.IMPORTANCE_NONE -> "BLOCKED"
            NotificationManager.IMPORTANCE_MIN -> "MIN"
            NotificationManager.IMPORTANCE_LOW -> "LOW"
            NotificationManager.IMPORTANCE_DEFAULT -> "DEFAULT"
            NotificationManager.IMPORTANCE_HIGH -> "HIGH"
            NotificationManager.IMPORTANCE_MAX -> "MAX"
            else -> ch.importance.toString()
        }
    }

    fun isBatteryOptimizationIgnored(): Boolean {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(appContext.packageName)
    }

    fun hasPostNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun buildManageFullScreenIntentSettings(): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(
                Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                Uri.parse("package:${appContext.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            buildAppNotificationSettingsIntent()
        }
    }

    fun buildOverlayPermissionIntent(): Intent {
        return Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${appContext.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun buildAppNotificationSettingsIntent(): Intent {
        return Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, appContext.packageName)
            putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_INCOMING)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    companion object {
        const val CHANNEL_SERVICE = "homeline_service"
        const val CHANNEL_INCOMING = "incoming_call_v3"
        private const val LEGACY_SERVICE_CHANNEL = "localcall_service"
        private const val LEGACY_MISSED_CHANNEL = "localcall_missed_call"
        private const val LEGACY_INCOMING_CHANNEL = "localcall_incoming_call"
        private const val LEGACY_INCOMING_CHANNEL_V2 = "incoming_call_v2"
        private const val LEGACY_INCOMING_PREFIX = "localcall_incoming_call_v2_"
        const val CHANNEL_MISSED_CALL = "homeline_missed_call"

        const val NOTIFICATION_ID_SERVICE = 1001
        const val NOTIFICATION_ID_INCOMING = 1002
        const val NOTIFICATION_ID_MISSED_BASE = 2000

        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_PEER_UUID = "extra_peer_uuid"
        const val EXTRA_PEER_NAME = "extra_peer_name"
        const val EXTRA_PEER_IP = "extra_peer_ip"
        const val EXTRA_PEER_PORT = "extra_peer_port"
        const val EXTRA_AUTO_ACCEPT = "extra_auto_accept"
        const val EXTRA_LAUNCH_STEP = "extra_launch_step"
        const val EXTRA_INVITE_ARRIVAL_MS = "extra_invite_arrival_ms"
        const val EXTRA_OPEN_CALL = "extra_open_call"
        const val EXTRA_OPEN_HISTORY = "extra_open_history"
    }
}
