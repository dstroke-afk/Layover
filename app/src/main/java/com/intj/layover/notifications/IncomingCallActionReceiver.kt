package com.intj.layover.notifications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.diagnostics.LayoverFileLogger

/**
 * Non-exported receiver handling background incoming call notification actions (such as Decline)
 * without forcing [com.intj.layover.MainActivity] into the foreground.
 */
class IncomingCallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val callId = intent.getStringExtra(LayoverNotificationManager.EXTRA_CALL_ID)?.trim()

        when (action) {
            LayoverNotificationManager.ACTION_DECLINE_INCOMING_CALL -> {
                LayoverFileLogger.log("IncomingCallActionReceiver: Decline action received (callId=$callId)")
                LayoverNotificationManager.cancelIncomingCallNotification(appContext)
                runCatching {
                    val runtime = LayoverAppRuntime.getInstance(appContext)
                    runtime.onlineVoiceCallController.rejectIncomingCall(expectedCallId = callId)
                }.onFailure { err ->
                    LayoverFileLogger.logError("IncomingCallActionReceiver: failed to decline incoming call", err)
                }
            }
            LayoverNotificationManager.ACTION_DISMISS_INCOMING_CALL -> {
                LayoverFileLogger.log("IncomingCallActionReceiver: Incoming call notification dismissed (callId=$callId)")
                LayoverNotificationManager.cancelIncomingCallNotification(appContext)
                runCatching {
                    val runtime = LayoverAppRuntime.getInstance(appContext)
                    runtime.onlineVoiceCallController.onIncomingCallNotificationDismissed(expectedCallId = callId)
                }.onFailure { err ->
                    LayoverFileLogger.logError("IncomingCallActionReceiver: failed to handle notification dismissal", err)
                }
            }
        }
    }
}
