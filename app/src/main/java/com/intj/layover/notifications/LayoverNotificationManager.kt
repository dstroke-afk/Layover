package com.intj.layover.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import com.intj.layover.MainActivity
import com.intj.layover.R
import com.intj.layover.ble.BlePermissionHelper
import com.intj.layover.ble.PeerAliasRegistry
import com.intj.layover.diagnostics.LayoverFileLogger
import java.io.File

sealed class NotificationDeepLink {
    data class OpenChat(val peerId: String) : NotificationDeepLink()
    data class OpenConnectionRequest(val peerId: String, val displayName: String) : NotificationDeepLink()
    data class IncomingCallAction(
        val callId: String,
        val action: IncomingCallNotificationAction
    ) : NotificationDeepLink()
}

object LayoverNotificationManager {
    const val CHANNEL_ID_MESSAGES = "layover_messages"
    const val CHANNEL_ID_REQUESTS = "layover_requests"
    private const val LEGACY_CHANNEL_ID_INCOMING_CALLS = "layover_incoming_calls"
    const val CHANNEL_ID_INCOMING_CALLS = "layover_incoming_calls_v2"
    const val CHANNEL_ID_SERVICE = "layover_background_service"

    const val NOTIFICATION_ID_SERVICE = 1001
    // Dedicated ID strictly outside message (20_000..52_767) and connection-request (60_000..92_767) ranges
    // so generic notifications can never overwrite or dismiss an active incoming call notification.
    const val NOTIFICATION_ID_INCOMING_CALL = 99_001
    internal const val NOTIFICATION_ID_MESSAGE_BASE = 20_000
    internal const val NOTIFICATION_ID_REQUEST_BASE = 60_000

    private const val REQUEST_CODE_CALL_OPEN = 99_101
    private const val REQUEST_CODE_CALL_ANSWER = 99_102
    private const val REQUEST_CODE_CALL_DECLINE = 99_103
    private const val REQUEST_CODE_CALL_DISMISS = 99_104

    const val EXTRA_NOTIFICATION_TYPE = "com.intj.layover.extra.NOTIFICATION_TYPE"
    const val EXTRA_PEER_ID = "com.intj.layover.extra.PEER_ID"
    const val EXTRA_PEER_NAME = "com.intj.layover.extra.PEER_NAME"
    const val EXTRA_CALL_ID = "com.intj.layover.extra.CALL_ID"
    const val EXTRA_CALL_ACTION = "com.intj.layover.extra.CALL_ACTION"

    const val TYPE_MESSAGE = "message"
    const val TYPE_CONNECTION_REQUEST = "connection_request"
    const val TYPE_INCOMING_CALL = "incoming_call"

    const val CALL_ACTION_OPEN = "open"
    const val CALL_ACTION_ANSWER = "answer"
    const val CALL_ACTION_DECLINE = "decline"

    const val ACTION_OPEN_INCOMING_CALL = "com.intj.layover.action.OPEN_INCOMING_CALL"
    const val ACTION_ANSWER_INCOMING_CALL = "com.intj.layover.action.ANSWER_INCOMING_CALL"
    const val ACTION_DECLINE_INCOMING_CALL = "com.intj.layover.action.DECLINE_INCOMING_CALL"
    const val ACTION_DISMISS_INCOMING_CALL = "com.intj.layover.action.DISMISS_INCOMING_CALL"

    fun ensureChannelsCreated(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

        val messagesChannel = NotificationChannel(
            CHANNEL_ID_MESSAGES,
            "Messages",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Incoming encrypted chat messages from connected peers"
            enableVibration(true)
            enableLights(true)
            setShowBadge(true)
        }

        val requestsChannel = NotificationChannel(
            CHANNEL_ID_REQUESTS,
            "Connection Requests",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Incoming connection requests from nearby Layover peers"
            enableVibration(true)
            enableLights(true)
            setShowBadge(true)
        }

        // Remove legacy channel so existing installs pick up the updated high-importance call channel settings.
        runCatching { manager.deleteNotificationChannel(LEGACY_CHANNEL_ID_INCOMING_CALLS) }

        val incomingCallsChannel = NotificationChannel(
            CHANNEL_ID_INCOMING_CALLS,
            "Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Incoming voice and video calls when Layover is minimized or closed"
            // Incoming ringtone playback is managed by CallToneController; keep channel sound silent
            // so the heads-up call notification never clashes with or double-plays over the call ringtone.
            setSound(null, null)
            enableVibration(true)
            vibrationPattern = longArrayOf(0L, 600L, 400L, 600L, 400L)
            enableLights(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            setShowBadge(true)
        }

        val serviceChannel = NotificationChannel(
            CHANNEL_ID_SERVICE,
            "Layover Background Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Layover connected for incoming online and nearby messages and calls"
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }

        manager.createNotificationChannels(
            listOf(messagesChannel, requestsChannel, incomingCallsChannel, serviceChannel)
        )
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return BlePermissionHelper.hasNotificationPermission(context)
    }

    fun parseDeepLink(intent: Intent?): NotificationDeepLink? {
        if (intent == null) return null
        val type = intent.getStringExtra(EXTRA_NOTIFICATION_TYPE)?.trim().orEmpty()
        val peerId = intent.getStringExtra(EXTRA_PEER_ID)?.trim().orEmpty()
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME)?.trim().orEmpty()

        return when (type) {
            TYPE_MESSAGE -> peerId.takeIf { it.isNotEmpty() }?.let { NotificationDeepLink.OpenChat(it) }
            TYPE_CONNECTION_REQUEST -> NotificationDeepLink.OpenConnectionRequest(
                peerId = peerId,
                displayName = peerName.ifEmpty {
                    if (peerId.isNotEmpty()) "Peer (${peerId.takeLast(4)})" else "Nearby Peer"
                }
            )
            TYPE_INCOMING_CALL -> IncomingCallNotificationPolicy.resolveActionFromIntentData(
                notificationType = type,
                callAction = intent.getStringExtra(EXTRA_CALL_ACTION),
                callId = intent.getStringExtra(EXTRA_CALL_ID)
            )
            else -> null
        }
    }

    fun clearDeepLinkExtras(intent: Intent?) {
        intent?.removeExtra(EXTRA_NOTIFICATION_TYPE)
        intent?.removeExtra(EXTRA_PEER_ID)
        intent?.removeExtra(EXTRA_PEER_NAME)
        intent?.removeExtra(EXTRA_CALL_ID)
        intent?.removeExtra(EXTRA_CALL_ACTION)
    }

    private fun canonicalNotificationKey(peerId: String): String {
        val aliases = PeerAliasRegistry.resolveAliases(peerId)
        return (aliases.firstOrNull { it.startsWith("dev_", ignoreCase = true) }
            ?: aliases.firstOrNull()
            ?: peerId.trim().ifEmpty { "default" }).lowercase()
    }

    private fun messageNotificationId(peerId: String): Int {
        return NOTIFICATION_ID_MESSAGE_BASE + (canonicalNotificationKey(peerId).hashCode() and 0x7FFF)
    }

    private fun requestNotificationId(peerId: String): Int {
        return NOTIFICATION_ID_REQUEST_BASE + (canonicalNotificationKey(peerId).hashCode() and 0x7FFF)
    }

    fun buildForegroundServiceNotification(
        context: Context,
        bluetoothActive: Boolean = true
    ): Notification {
        ensureChannelsCreated(context)

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_SERVICE,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (bluetoothActive) {
            "Layover is active"
        } else {
            "Layover is connected online"
        }
        val text = if (bluetoothActive) {
            "Listening for nearby & online messages and calls"
        } else {
            "Connected for online messages and calls (Bluetooth off)"
        }

        return NotificationCompat.Builder(context, CHANNEL_ID_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_layover)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(contentPendingIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .build()
    }

    @SuppressLint("MissingPermission")
    fun showIncomingMessageNotification(
        context: Context,
        peerId: String,
        senderName: String,
        messageText: String
    ) {
        if (!hasNotificationPermission(context)) {
            LayoverFileLogger.log("Skipping message notification: POST_NOTIFICATIONS not granted.")
            return
        }
        ensureChannelsCreated(context)

        val notificationId = messageNotificationId(peerId)
        val openChatIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.intj.layover.action.OPEN_CHAT_${canonicalNotificationKey(peerId)}"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_NOTIFICATION_TYPE, TYPE_MESSAGE)
            putExtra(EXTRA_PEER_ID, peerId)
            putExtra(EXTRA_PEER_NAME, senderName)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openChatIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = senderName.ifBlank {
            if (peerId.isNotBlank()) "Peer (${peerId.takeLast(4)})" else "Nearby Peer"
        }
        val preview = messageText.ifBlank { "New encrypted message" }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID_MESSAGES)
            .setSmallIcon(R.drawable.ic_stat_layover)
            .setContentTitle(title)
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            LayoverFileLogger.log("Posted message notification: id=$notificationId, peerId=$peerId, title=$title")
        }.onFailure { err ->
            LayoverFileLogger.logError("Failed to post message notification for peerId=$peerId", err)
        }
    }

    @SuppressLint("MissingPermission")
    fun showConnectionRequestNotification(
        context: Context,
        peerId: String,
        requesterName: String
    ) {
        if (!hasNotificationPermission(context)) {
            LayoverFileLogger.log("Skipping connection request notification: POST_NOTIFICATIONS not granted.")
            return
        }
        ensureChannelsCreated(context)

        val notificationId = requestNotificationId(peerId)
        val resolvedName = requesterName.ifBlank {
            if (peerId.isNotBlank()) "Peer (${peerId.takeLast(4)})" else "Nearby Peer"
        }
        val openRequestIntent = Intent(context, MainActivity::class.java).apply {
            action = "com.intj.layover.action.OPEN_REQUEST_${canonicalNotificationKey(peerId)}"
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_NOTIFICATION_TYPE, TYPE_CONNECTION_REQUEST)
            putExtra(EXTRA_PEER_ID, peerId)
            putExtra(EXTRA_PEER_NAME, resolvedName)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId,
            openRequestIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val bodyText = "$resolvedName sent a connection request"

        val notification = NotificationCompat.Builder(context, CHANNEL_ID_REQUESTS)
            .setSmallIcon(R.drawable.ic_stat_layover)
            .setContentTitle("Connection Request")
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
            LayoverFileLogger.log("Posted connection request notification: id=$notificationId, peerId=$peerId, requester=$resolvedName")
        }.onFailure { err ->
            LayoverFileLogger.logError("Failed to post connection request notification for peerId=$peerId", err)
        }
    }

    fun cancelMessageNotification(context: Context, peerId: String) {
        if (peerId.isBlank()) return
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(messageNotificationId(peerId))
        PeerAliasRegistry.resolveAliases(peerId).forEach { alias ->
            manager.cancel(NOTIFICATION_ID_MESSAGE_BASE + (alias.lowercase().hashCode() and 0x7FFF))
        }
    }

    /**
     * Dismisses any chat/missed-call notifications associated with [peerId] (or its aliases)
     * when the user opens that peer's chat, without touching an unrelated active incoming call
     * notification ([NOTIFICATION_ID_INCOMING_CALL]).
     */
    fun cancelMissedCallNotification(context: Context, peerId: String) {
        cancelMessageNotification(context, peerId)
    }

    fun cancelConnectionRequestNotification(context: Context, peerId: String) {
        if (peerId.isBlank()) return
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(requestNotificationId(peerId))
        PeerAliasRegistry.resolveAliases(peerId).forEach { alias ->
            manager.cancel(NOTIFICATION_ID_REQUEST_BASE + (alias.lowercase().hashCode() and 0x7FFF))
        }
    }

    private const val CALLER_AVATAR_ICON_MAX_PX = 192

    private fun decodeCallerAvatarIcon(spec: IncomingCallNotificationSpec): IconCompat? {
        return runCatching {
            val rawBitmap: Bitmap? = spec.callerCroppedAvatarPath
                ?.takeIf { it.isNotBlank() }
                ?.let { path ->
                    val file = File(path)
                    if (file.exists() && file.isFile) {
                        decodeSampledBitmap(filePath = path, bytes = null)
                    } else {
                        null
                    }
                }
                ?: spec.callerAvatarBytes
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { bytes ->
                        decodeSampledBitmap(filePath = null, bytes = bytes)
                    }
            rawBitmap?.let { IconCompat.createWithBitmap(it) }
        }.getOrNull()
    }

    private fun decodeSampledBitmap(
        filePath: String?,
        bytes: ByteArray?
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        if (filePath != null) {
            BitmapFactory.decodeFile(filePath, bounds)
        } else if (bytes != null) {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } else {
            return null
        }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        var sampleSize = 1
        while ((width / sampleSize) > CALLER_AVATAR_ICON_MAX_PX * 2 || (height / sampleSize) > CALLER_AVATAR_ICON_MAX_PX * 2) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize.coerceAtLeast(1)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = if (filePath != null) {
            BitmapFactory.decodeFile(filePath, decodeOpts)
        } else {
            BitmapFactory.decodeByteArray(bytes!!, 0, bytes.size, decodeOpts)
        } ?: return null

        val maxSide = maxOf(decoded.width, decoded.height)
        if (maxSide <= CALLER_AVATAR_ICON_MAX_PX) return decoded
        val scale = CALLER_AVATAR_ICON_MAX_PX.toFloat() / maxSide.toFloat()
        val targetW = (decoded.width * scale).toInt().coerceAtLeast(1)
        val targetH = (decoded.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
            if (it !== decoded) decoded.recycle()
        }
    }

    private fun buildBaseIncomingCallNotificationBuilder(
        context: Context,
        safeCallerName: String,
        spec: IncomingCallNotificationSpec,
        timeoutMs: Long,
        openCallPendingIntent: PendingIntent,
        dismissPendingIntent: PendingIntent
    ): NotificationCompat.Builder {
        return NotificationCompat.Builder(context, CHANNEL_ID_INCOMING_CALLS)
            .setSmallIcon(R.drawable.ic_stat_layover)
            .setContentTitle(safeCallerName)
            .setContentText(spec.bodyText)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(spec.isOngoing)
            .setAutoCancel(spec.autoCancel)
            .setOnlyAlertOnce(false)
            .setTimeoutAfter(timeoutMs)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setContentIntent(openCallPendingIntent)
            .setFullScreenIntent(openCallPendingIntent, true)
            .setDeleteIntent(dismissPendingIntent)
    }

    @SuppressLint("MissingPermission")
    fun showIncomingCallNotification(
        context: Context,
        spec: IncomingCallNotificationSpec
    ) {
        if (!hasNotificationPermission(context)) {
            LayoverFileLogger.log("Skipping incoming call notification: POST_NOTIFICATIONS not granted.")
            return
        }
        ensureChannelsCreated(context)

        val safeCallerName = IncomingCallNotificationPolicy.sanitizeCallerDisplayName(spec.callerName)
        val openCallIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_INCOMING_CALL
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_NOTIFICATION_TYPE, TYPE_INCOMING_CALL)
            putExtra(EXTRA_CALL_ACTION, CALL_ACTION_OPEN)
            putExtra(EXTRA_CALL_ID, spec.callId)
        }
        val openCallPendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_CALL_OPEN,
            openCallIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val answerIntent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_ANSWER_INCOMING_CALL
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_NOTIFICATION_TYPE, TYPE_INCOMING_CALL)
            putExtra(EXTRA_CALL_ACTION, CALL_ACTION_ANSWER)
            putExtra(EXTRA_CALL_ID, spec.callId)
        }
        val answerPendingIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE_CALL_ANSWER,
            answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val declineIntent = Intent(context, IncomingCallActionReceiver::class.java).apply {
            action = ACTION_DECLINE_INCOMING_CALL
            putExtra(EXTRA_CALL_ID, spec.callId)
        }
        val declinePendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_CALL_DECLINE,
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dismissIntent = Intent(context, IncomingCallActionReceiver::class.java).apply {
            action = ACTION_DISMISS_INCOMING_CALL
            putExtra(EXTRA_CALL_ID, spec.callId)
        }
        val dismissPendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_CALL_DISMISS,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val timeoutMs = spec.timeoutAfterMs.coerceAtLeast(1_000L)
        val manager = NotificationManagerCompat.from(context)

        val primaryNotification: Notification = if (spec.useCallStyle) {
            val callerIcon = decodeCallerAvatarIcon(spec)
            val callerPerson = Person.Builder()
                .setName(safeCallerName)
                .setImportant(true)
                .apply {
                    if (callerIcon != null) {
                        setIcon(callerIcon)
                    }
                }
                .build()
            val callStyle = NotificationCompat.CallStyle
                .forIncomingCall(callerPerson, declinePendingIntent, answerPendingIntent)
                .setIsVideo(spec.callMediaType.isVideo)

            buildBaseIncomingCallNotificationBuilder(
                context = context,
                safeCallerName = safeCallerName,
                spec = spec,
                timeoutMs = timeoutMs,
                openCallPendingIntent = openCallPendingIntent,
                dismissPendingIntent = dismissPendingIntent
            )
                .setStyle(callStyle)
                .build()
                .apply {
                    flags = IncomingCallNotificationPolicy.applyIncomingCallFlags(flags, spec)
                }
        } else {
            buildBaseIncomingCallNotificationBuilder(
                context = context,
                safeCallerName = safeCallerName,
                spec = spec,
                timeoutMs = timeoutMs,
                openCallPendingIntent = openCallPendingIntent,
                dismissPendingIntent = dismissPendingIntent
            )
                .addAction(0, "Decline", declinePendingIntent)
                .addAction(0, "Answer", answerPendingIntent)
                .build()
                .apply {
                    flags = IncomingCallNotificationPolicy.applyIncomingCallFlags(flags, spec)
                }
        }

        try {
            manager.notify(NOTIFICATION_ID_INCOMING_CALL, primaryNotification)
            LayoverFileLogger.log(
                "Posted WhatsApp-style incoming call notification: id=$NOTIFICATION_ID_INCOMING_CALL, " +
                    "callStyle=${spec.useCallStyle}, callId=${spec.callId}, caller=$safeCallerName, " +
                    "media=${spec.callMediaType}, timeoutMs=$timeoutMs"
            )
        } catch (iae: IllegalArgumentException) {
            // Defensive fallback if an OEM / OS policy rejects CallStyle without an active call foreground service.
            LayoverFileLogger.logError(
                "CallStyle incoming call notification rejected; falling back to ongoing CATEGORY_CALL notification",
                iae
            )
            val fallbackNotification = buildBaseIncomingCallNotificationBuilder(
                context = context,
                safeCallerName = safeCallerName,
                spec = spec,
                timeoutMs = timeoutMs,
                openCallPendingIntent = openCallPendingIntent,
                dismissPendingIntent = dismissPendingIntent
            )
                .addAction(0, "Decline", declinePendingIntent)
                .addAction(0, "Answer", answerPendingIntent)
                .build()
                .apply {
                    flags = IncomingCallNotificationPolicy.applyIncomingCallFlags(flags, spec)
                }
            runCatching {
                manager.notify(NOTIFICATION_ID_INCOMING_CALL, fallbackNotification)
                LayoverFileLogger.log(
                    "Posted fallback ongoing incoming call notification: id=$NOTIFICATION_ID_INCOMING_CALL, " +
                        "callId=${spec.callId}, caller=$safeCallerName, media=${spec.callMediaType}, timeoutMs=$timeoutMs"
                )
            }.onFailure { fallbackErr ->
                LayoverFileLogger.logError(
                    "Failed to post fallback incoming call notification (callId=${spec.callId})",
                    fallbackErr
                )
            }
        } catch (se: SecurityException) {
            LayoverFileLogger.logError("SecurityException posting incoming call notification (POST_NOTIFICATIONS missing)", se)
        } catch (err: Throwable) {
            LayoverFileLogger.logError("Failed to post incoming call notification (callId=${spec.callId})", err)
        }
    }

    fun cancelIncomingCallNotification(context: Context) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_INCOMING_CALL)
        }.onFailure { err ->
            LayoverFileLogger.logError("Failed to cancel incoming call notification", err)
        }
    }
}
