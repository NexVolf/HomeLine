package com.localcall.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.localcall.app.LocalCallApp

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? LocalCallApp ?: return
        when (intent?.action) {
            ACTION_DECLINE_CALL -> app.container.callManager.declineIncomingCall()
            ACTION_TOGGLE_MUTE -> app.container.callManager.toggleMute()
            ACTION_END_CALL -> app.container.callManager.endCall()
        }
    }

    companion object {
        const val ACTION_DECLINE_CALL = "com.localcall.app.action.DECLINE_CALL"
        const val ACTION_TOGGLE_MUTE = "com.localcall.app.action.TOGGLE_MUTE"
        const val ACTION_END_CALL = "com.localcall.app.action.END_CALL"
    }
}
