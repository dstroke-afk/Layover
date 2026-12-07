package com.intj.layover.notifications

import android.app.Notification
import android.content.Context
import com.intj.layover.calling.CallMediaType
import com.intj.layover.calling.OnlineIdentityRules
import com.intj.layover.calling.VoiceCallPhase

/**
 * User actions initiated from an incoming call notification.
 */
enum class IncomingCallNotificationAction {
    OPEN,
    ANSWER,
    DECLINE
}

/**
 * Immutable display and routing payload for a WhatsApp-style background incoming call notification.
 * Never holds or exposes an internal `online_key`.
 */
data class IncomingCallNotificationSpec(
    val callId: String,
    val callerName: String,
    val bodyText: String,
    val callMediaType: CallMediaType,
    val timeoutAfterMs: Long = IncomingCallNotificationPolicy.INCOMING_CALL_TIMEOUT_MS,
    val useCallStyle: Boolean = true,
    val isOngoing: Boolean = true,
    val autoCancel: Boolean = false,
    val insistent: Boolean = true,
    val callerAvatarBytes: ByteArray? = null,
    val callerCroppedAvatarPath: String? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IncomingCallNotificationSpec) return false
        if (callId != other.callId) return false
        if (callerName != other.callerName) return false
        if (bodyText != other.bodyText) return false
        if (callMediaType != other.callMediaType) return false
        if (timeoutAfterMs != other.timeoutAfterMs) return false
        if (useCallStyle != other.useCallStyle) return false
        if (isOngoing != other.isOngoing) return false
        if (autoCancel != other.autoCancel) return false
        if (insistent != other.insistent) return false
        if (callerAvatarBytes != null) {
            if (other.callerAvatarBytes == null) return false
            if (!callerAvatarBytes.contentEquals(other.callerAvatarBytes)) return false
        } else if (other.callerAvatarBytes != null) {
            return false
        }
        if (callerCroppedAvatarPath != other.callerCroppedAvatarPath) return false
        return true
    }

    override fun hashCode(): Int {
        var result = callId.hashCode()
        result = 31 * result + callerName.hashCode()
        result = 31 * result + bodyText.hashCode()
        result = 31 * result + callMediaType.hashCode()
        result = 31 * result + timeoutAfterMs.hashCode()
        result = 31 * result + useCallStyle.hashCode()
        result = 31 * result + isOngoing.hashCode()
        result = 31 * result + autoCancel.hashCode()
        result = 31 * result + insistent.hashCode()
        result = 31 * result + (callerAvatarBytes?.contentHashCode() ?: 0)
        result = 31 * result + (callerCroppedAvatarPath?.hashCode() ?: 0)
        return result
    }
}

/**
 * Pure policy determining when a background incoming call notification should be displayed,
 * how caller metadata is sanitized, how ongoing/insistent flags are applied, and how
 * notification actions validate `callId`.
 */
object IncomingCallNotificationPolicy {
    const val DEFAULT_CALLER_NAME = "Layover Peer"
    const val INCOMING_CALL_TIMEOUT_MS = 30_000L

    private val SERVER_HEX_ONLINE_ID_REGEX = Regex("^[0-9A-Fa-f]{12}$")

    /**
     * Returns a safe human-readable caller name for notifications and guarantees an internal
     * `online_key` or server-assigned hex Online ID is never displayed.
     */
    fun sanitizeCallerDisplayName(rawName: String?): String {
        val trimmed = rawName?.trim().orEmpty()
        if (trimmed.isEmpty()) return DEFAULT_CALLER_NAME
        if (OnlineIdentityRules.isLegacyOnlineKey(trimmed.lowercase()) ||
            SERVER_HEX_ONLINE_ID_REGEX.matches(trimmed)
        ) {
            return DEFAULT_CALLER_NAME
        }
        return trimmed
    }

    fun buildBodyText(callMediaType: CallMediaType): String {
        return if (callMediaType.isVideo) {
            "Incoming video call"
        } else {
            "Incoming voice call"
        }
    }

    /**
     * Applies ongoing and insistent notification flags so Android SystemUI keeps the incoming call
     * alert pinned like a WhatsApp call notification for up to 30 seconds instead of collapsing
     * after a few seconds like a regular chat message notification.
     */
    fun applyIncomingCallFlags(existingFlags: Int, spec: IncomingCallNotificationSpec): Int {
        var updated = existingFlags
        if (spec.isOngoing) {
            updated = updated or Notification.FLAG_ONGOING_EVENT
        }
        if (spec.insistent) {
            updated = updated or Notification.FLAG_INSISTENT
        }
        return updated
    }

    /**
     * Resolves whether an incoming call notification should currently be posted:
     * - Shown ONLY when `callPhase == INCOMING_RINGING`, `isAppInForeground == false`, and `callId` is non-blank.
     * - Configured as a WhatsApp-style ongoing, insistent `CallStyle` notification that stays active
     *   for up to [INCOMING_CALL_TIMEOUT_MS] (30 seconds) while ringing.
     * - Returns `null` when the app is open in the foreground or when the call leaves `INCOMING_RINGING`
     *   (answered, declined, hung up, timed out, or ended).
     */
    fun resolveDesiredNotification(
        callPhase: VoiceCallPhase,
        isAppInForeground: Boolean,
        callId: String?,
        callerName: String?,
        callMediaType: CallMediaType,
        callerAvatarBytes: ByteArray? = null,
        callerCroppedAvatarPath: String? = null
    ): IncomingCallNotificationSpec? {
        if ((callPhase != VoiceCallPhase.INCOMING_RINGING) || isAppInForeground) {
            return null
        }
        val cleanCallId = callId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return IncomingCallNotificationSpec(
            callId = cleanCallId,
            callerName = sanitizeCallerDisplayName(callerName),
            bodyText = buildBodyText(callMediaType),
            callMediaType = callMediaType,
            timeoutAfterMs = INCOMING_CALL_TIMEOUT_MS,
            useCallStyle = true,
            isOngoing = true,
            autoCancel = false,
            insistent = true,
            callerAvatarBytes = callerAvatarBytes,
            callerCroppedAvatarPath = callerCroppedAvatarPath?.trim()?.takeIf { it.isNotEmpty() }
        )
    }

    /**
     * Pure parser for incoming call notification intent extras.
     */
    fun resolveActionFromIntentData(
        notificationType: String?,
        callAction: String?,
        callId: String?
    ): NotificationDeepLink.IncomingCallAction? {
        if (notificationType?.trim() != LayoverNotificationManager.TYPE_INCOMING_CALL) {
            return null
        }
        val cleanCallId = callId?.trim().orEmpty()
        val parsedAction = when (callAction?.trim()?.lowercase()) {
            LayoverNotificationManager.CALL_ACTION_ANSWER -> IncomingCallNotificationAction.ANSWER
            LayoverNotificationManager.CALL_ACTION_DECLINE -> IncomingCallNotificationAction.DECLINE
            LayoverNotificationManager.CALL_ACTION_OPEN, "" -> IncomingCallNotificationAction.OPEN
            else -> IncomingCallNotificationAction.OPEN
        }
        return NotificationDeepLink.IncomingCallAction(
            callId = cleanCallId,
            action = parsedAction
        )
    }

    /**
     * Validates that an action triggered for [expectedCallId] still targets the currently ringing call.
     */
    fun matchesExpectedCallId(
        activeCallPhase: VoiceCallPhase,
        activeCallId: String?,
        expectedCallId: String?
    ): Boolean {
        if (activeCallPhase != VoiceCallPhase.INCOMING_RINGING) return false
        val cleanExpected = expectedCallId?.trim().orEmpty()
        if (cleanExpected.isEmpty()) return true
        val cleanActive = activeCallId?.trim().orEmpty()
        return cleanActive.isNotEmpty() && cleanActive == cleanExpected
    }
}

/**
 * Platform notification abstraction for showing and dismissing incoming call notifications.
 */
interface IncomingCallNotificationPresenter {
    fun showIncomingCallNotification(spec: IncomingCallNotificationSpec)
    fun cancelIncomingCallNotification()
}

/**
 * Android implementation delegating to [LayoverNotificationManager].
 */
class AndroidIncomingCallNotificationPresenter(
    private val appContext: Context
) : IncomingCallNotificationPresenter {
    override fun showIncomingCallNotification(spec: IncomingCallNotificationSpec) {
        LayoverNotificationManager.showIncomingCallNotification(appContext, spec)
    }

    override fun cancelIncomingCallNotification() {
        LayoverNotificationManager.cancelIncomingCallNotification(appContext)
    }
}

/**
 * Thread-safe stateful coordinator that posts, deduplicates, and cancels background incoming call
 * notifications strictly in sync with [VoiceCallPhase] and app foreground state.
 */
class IncomingCallNotificationCoordinator(
    private val presenter: IncomingCallNotificationPresenter
) {
    private val lock = Any()

    @Volatile
    var activeSpec: IncomingCallNotificationSpec? = null
        private set

    fun updateState(
        callPhase: VoiceCallPhase,
        isAppInForeground: Boolean,
        callId: String?,
        callerName: String?,
        callMediaType: CallMediaType,
        callerAvatarBytes: ByteArray? = null,
        callerCroppedAvatarPath: String? = null
    ): IncomingCallNotificationSpec? {
        val desired = IncomingCallNotificationPolicy.resolveDesiredNotification(
            callPhase = callPhase,
            isAppInForeground = isAppInForeground,
            callId = callId,
            callerName = callerName,
            callMediaType = callMediaType,
            callerAvatarBytes = callerAvatarBytes,
            callerCroppedAvatarPath = callerCroppedAvatarPath
        )
        synchronized(lock) {
            if (desired == activeSpec) {
                return activeSpec
            }
            if (desired != null) {
                activeSpec = desired
                presenter.showIncomingCallNotification(desired)
            } else {
                activeSpec = null
                presenter.cancelIncomingCallNotification()
            }
            return activeSpec
        }
    }

    fun cancel() {
        synchronized(lock) {
            activeSpec = null
            presenter.cancelIncomingCallNotification()
        }
    }
}
