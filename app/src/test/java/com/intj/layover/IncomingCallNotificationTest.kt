package com.intj.layover

import com.intj.layover.calling.CallMediaType
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.notifications.IncomingCallNotificationAction
import com.intj.layover.notifications.IncomingCallNotificationCoordinator
import com.intj.layover.notifications.IncomingCallNotificationPolicy
import com.intj.layover.notifications.IncomingCallNotificationPresenter
import com.intj.layover.notifications.IncomingCallNotificationSpec
import com.intj.layover.notifications.LayoverNotificationManager
import com.intj.layover.notifications.NotificationDeepLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingCallNotificationTest {

    private class FakeIncomingCallNotificationPresenter : IncomingCallNotificationPresenter {
        val postedSpecs = mutableListOf<IncomingCallNotificationSpec>()
        var cancelCount = 0

        override fun showIncomingCallNotification(spec: IncomingCallNotificationSpec) {
            postedSpecs.add(spec)
        }

        override fun cancelIncomingCallNotification() {
            cancelCount++
        }
    }

    @Test
    fun backgroundIncomingVoiceAndVideoCall_postsNotificationWithSafeCallerNameAndMediaLabel() {
        val presenter = FakeIncomingCallNotificationPresenter()
        val coordinator = IncomingCallNotificationCoordinator(presenter)

        // Incoming voice call while app is minimized/closed
        val voiceSpec = coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-voice-101",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO
        )
        assertNotNull(voiceSpec)
        assertEquals("call-voice-101", voiceSpec!!.callId)
        assertEquals("Alex", voiceSpec.callerName)
        assertEquals("Incoming voice call", voiceSpec.bodyText)
        assertEquals(CallMediaType.AUDIO, voiceSpec.callMediaType)
        assertEquals(1, presenter.postedSpecs.size)

        // Repeated identical state update does not spam duplicate notifications
        coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-voice-101",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO
        )
        assertEquals(1, presenter.postedSpecs.size)

        // Incoming video call while app is minimized/closed
        val videoSpec = coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-video-202",
            callerName = "Maya",
            callMediaType = CallMediaType.VIDEO_ONE_WAY
        )
        assertNotNull(videoSpec)
        assertEquals("call-video-202", videoSpec!!.callId)
        assertEquals("Maya", videoSpec.callerName)
        assertEquals("Incoming video call", videoSpec.bodyText)
        assertEquals(CallMediaType.VIDEO_ONE_WAY, videoSpec.callMediaType)
        assertEquals(2, presenter.postedSpecs.size)
    }

    @Test
    fun callerNameSanitization_neverExposesOnlineKeyOrBlankNameInNotification() {
        assertEquals(
            IncomingCallNotificationPolicy.DEFAULT_CALLER_NAME,
            IncomingCallNotificationPolicy.sanitizeCallerDisplayName("alex_482910")
        )
        assertEquals(
            IncomingCallNotificationPolicy.DEFAULT_CALLER_NAME,
            IncomingCallNotificationPolicy.sanitizeCallerDisplayName("BALAZS_004219")
        )
        assertEquals(
            IncomingCallNotificationPolicy.DEFAULT_CALLER_NAME,
            IncomingCallNotificationPolicy.sanitizeCallerDisplayName("   ")
        )
        assertEquals(
            IncomingCallNotificationPolicy.DEFAULT_CALLER_NAME,
            IncomingCallNotificationPolicy.sanitizeCallerDisplayName(null)
        )
        assertEquals(
            "Balazs",
            IncomingCallNotificationPolicy.sanitizeCallerDisplayName("  Balazs  ")
        )

        val spec = IncomingCallNotificationPolicy.resolveDesiredNotification(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-safe-303",
            callerName = "peer_user_987654",
            callMediaType = CallMediaType.AUDIO
        )
        assertNotNull(spec)
        assertEquals("Layover Peer", spec!!.callerName)
        assertFalse(spec.callerName.contains("peer_user_987654", ignoreCase = true))
        assertFalse(spec.bodyText.contains("peer_user_987654", ignoreCase = true))
    }

    @Test
    fun foregroundIncomingCall_suppressesNotification_andBackgroundTransitionPostsThenDismisses() {
        val presenter = FakeIncomingCallNotificationPresenter()
        val coordinator = IncomingCallNotificationCoordinator(presenter)

        // App open in foreground -> in-app IncomingCallScreen handles it, no notification posted
        assertNull(
            coordinator.updateState(
                callPhase = VoiceCallPhase.INCOMING_RINGING,
                isAppInForeground = true,
                callId = "call-fg-404",
                callerName = "Sam",
                callMediaType = CallMediaType.VIDEO_ONE_WAY
            )
        )
        assertEquals(0, presenter.postedSpecs.size)
        assertEquals(0, presenter.cancelCount)

        // User minimizes app while still ringing -> notification pops up
        assertNotNull(
            coordinator.updateState(
                callPhase = VoiceCallPhase.INCOMING_RINGING,
                isAppInForeground = false,
                callId = "call-fg-404",
                callerName = "Sam",
                callMediaType = CallMediaType.VIDEO_ONE_WAY
            )
        )
        assertEquals(1, presenter.postedSpecs.size)

        // User taps notification / returns to foreground -> notification is canceled cleanly
        assertNull(
            coordinator.updateState(
                callPhase = VoiceCallPhase.INCOMING_RINGING,
                isAppInForeground = true,
                callId = "call-fg-404",
                callerName = "Sam",
                callMediaType = CallMediaType.VIDEO_ONE_WAY
            )
        )
        assertNull(coordinator.activeSpec)
        assertEquals(1, presenter.cancelCount)
    }

    @Test
    fun incomingCallNotification_cancelsImmediatelyOnAnswerDeclineCallerHangupTimeoutOrEnd() {
        val presenter = FakeIncomingCallNotificationPresenter()
        val coordinator = IncomingCallNotificationCoordinator(presenter)

        // 1. Answered -> transitions INCOMING_RINGING -> CONNECTING -> cancels immediately
        coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-ans-1",
            callerName = "Alex",
            callMediaType = CallMediaType.VIDEO_ONE_WAY
        )
        assertEquals(1, presenter.postedSpecs.size)
        coordinator.updateState(
            callPhase = VoiceCallPhase.CONNECTING,
            isAppInForeground = false,
            callId = "call-ans-1",
            callerName = "Alex",
            callMediaType = CallMediaType.VIDEO_ONE_WAY
        )
        assertNull(coordinator.activeSpec)
        assertEquals(1, presenter.cancelCount)

        // 2. Caller cancels / hangs up or incoming ring times out -> transitions to IDLE -> cancels immediately
        coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-hangup-2",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO
        )
        assertEquals(2, presenter.postedSpecs.size)
        coordinator.updateState(
            callPhase = VoiceCallPhase.IDLE,
            isAppInForeground = false,
            callId = null,
            callerName = null,
            callMediaType = CallMediaType.AUDIO
        )
        assertNull(coordinator.activeSpec)
        assertEquals(2, presenter.cancelCount)

        // 3. Declined from notification broadcast -> explicit cancel() clears notification
        coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-decline-3",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO
        )
        assertEquals(3, presenter.postedSpecs.size)
        coordinator.cancel()
        assertNull(coordinator.activeSpec)
        assertEquals(3, presenter.cancelCount)
    }

    @Test
    fun outgoingAndConnectedPhases_neverPostIncomingCallNotification() {
        val presenter = FakeIncomingCallNotificationPresenter()
        val coordinator = IncomingCallNotificationCoordinator(presenter)

        listOf(
            VoiceCallPhase.IDLE,
            VoiceCallPhase.OUTGOING_RINGING,
            VoiceCallPhase.CONNECTING,
            VoiceCallPhase.CONNECTED
        ).forEach { phase ->
            assertNull(
                coordinator.updateState(
                    callPhase = phase,
                    isAppInForeground = false,
                    callId = "call-non-incoming",
                    callerName = "Alex",
                    callMediaType = CallMediaType.VIDEO_ONE_WAY
                )
            )
        }
        assertEquals(0, presenter.postedSpecs.size)
    }

    @Test
    fun notificationIntentActionParsingAndCallIdValidation_handleAnswerDeclineOpenAndStaleIds() {
        val answerLink = IncomingCallNotificationPolicy.resolveActionFromIntentData(
            notificationType = LayoverNotificationManager.TYPE_INCOMING_CALL,
            callAction = LayoverNotificationManager.CALL_ACTION_ANSWER,
            callId = "call-999"
        )
        assertEquals(
            NotificationDeepLink.IncomingCallAction("call-999", IncomingCallNotificationAction.ANSWER),
            answerLink
        )

        val declineLink = IncomingCallNotificationPolicy.resolveActionFromIntentData(
            notificationType = LayoverNotificationManager.TYPE_INCOMING_CALL,
            callAction = LayoverNotificationManager.CALL_ACTION_DECLINE,
            callId = "call-999"
        )
        assertEquals(
            NotificationDeepLink.IncomingCallAction("call-999", IncomingCallNotificationAction.DECLINE),
            declineLink
        )

        val openLink = IncomingCallNotificationPolicy.resolveActionFromIntentData(
            notificationType = LayoverNotificationManager.TYPE_INCOMING_CALL,
            callAction = LayoverNotificationManager.CALL_ACTION_OPEN,
            callId = "call-999"
        )
        assertEquals(
            NotificationDeepLink.IncomingCallAction("call-999", IncomingCallNotificationAction.OPEN),
            openLink
        )

        assertNull(
            IncomingCallNotificationPolicy.resolveActionFromIntentData(
                notificationType = LayoverNotificationManager.TYPE_MESSAGE,
                callAction = LayoverNotificationManager.CALL_ACTION_ANSWER,
                callId = "call-999"
            )
        )

        // Matching callId while INCOMING_RINGING succeeds
        assertTrue(
            IncomingCallNotificationPolicy.matchesExpectedCallId(
                activeCallPhase = VoiceCallPhase.INCOMING_RINGING,
                activeCallId = "call-999",
                expectedCallId = "call-999"
            )
        )
        // Stale callId does NOT match a newer ringing call
        assertFalse(
            IncomingCallNotificationPolicy.matchesExpectedCallId(
                activeCallPhase = VoiceCallPhase.INCOMING_RINGING,
                activeCallId = "call-1000",
                expectedCallId = "call-999"
            )
        )
        // Already answered/ended call does NOT match
        assertFalse(
            IncomingCallNotificationPolicy.matchesExpectedCallId(
                activeCallPhase = VoiceCallPhase.CONNECTED,
                activeCallId = "call-999",
                expectedCallId = "call-999"
            )
        )
        assertFalse(
            IncomingCallNotificationPolicy.matchesExpectedCallId(
                activeCallPhase = VoiceCallPhase.IDLE,
                activeCallId = null,
                expectedCallId = "call-999"
            )
        )
    }

    @Test
    fun incomingCallNotification_uses30SecondTimeoutAndDedicatedNonOverlappingId() {
        assertEquals(30_000L, IncomingCallNotificationPolicy.INCOMING_CALL_TIMEOUT_MS)
        assertEquals(
            30_000L,
            com.intj.layover.calling.OnlineVoiceCallController.INCOMING_RING_TIMEOUT_MS
        )

        val voiceSpec = IncomingCallNotificationPolicy.resolveDesiredNotification(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-30s-voice",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO
        )
        assertNotNull(voiceSpec)
        assertEquals(30_000L, voiceSpec!!.timeoutAfterMs)

        val videoSpec = IncomingCallNotificationPolicy.resolveDesiredNotification(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-30s-video",
            callerName = "Maya",
            callMediaType = CallMediaType.VIDEO_ONE_WAY
        )
        assertNotNull(videoSpec)
        assertEquals(30_000L, videoSpec!!.timeoutAfterMs)

        // Incoming call notification ID must never collide with service, message, or connection request ID ranges
        val callId = LayoverNotificationManager.NOTIFICATION_ID_INCOMING_CALL
        assertTrue(callId != LayoverNotificationManager.NOTIFICATION_ID_SERVICE)
        val messageRange = LayoverNotificationManager.NOTIFICATION_ID_MESSAGE_BASE..(
            LayoverNotificationManager.NOTIFICATION_ID_MESSAGE_BASE + 0x7FFF
        )
        val requestRange = LayoverNotificationManager.NOTIFICATION_ID_REQUEST_BASE..(
            LayoverNotificationManager.NOTIFICATION_ID_REQUEST_BASE + 0x7FFF
        )
        assertFalse("Incoming call ID must not overlap message notification IDs", callId in messageRange)
        assertFalse("Incoming call ID must not overlap request notification IDs", callId in requestRange)

        // Incoming call channel is isolated from chat messages, connection requests, and background service
        val distinctChannels = setOf(
            LayoverNotificationManager.CHANNEL_ID_INCOMING_CALLS,
            LayoverNotificationManager.CHANNEL_ID_MESSAGES,
            LayoverNotificationManager.CHANNEL_ID_REQUESTS,
            LayoverNotificationManager.CHANNEL_ID_SERVICE
        )
        assertEquals(4, distinctChannels.size)
    }

    @Test
    fun whatsAppStyleCallNotification_setsCallStyleOngoingInsistentFlagsAndDeduplicatesAvatars() {
        val presenter = FakeIncomingCallNotificationPresenter()
        val coordinator = IncomingCallNotificationCoordinator(presenter)

        val avatarBytes1 = byteArrayOf(1, 2, 3, 4)
        val avatarBytesCopy = byteArrayOf(1, 2, 3, 4)

        val voiceSpec = coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-wa-voice",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO,
            callerAvatarBytes = avatarBytes1,
            callerCroppedAvatarPath = "/tmp/avatar.jpg"
        )
        assertNotNull(voiceSpec)
        assertTrue(voiceSpec!!.useCallStyle)
        assertTrue(voiceSpec.isOngoing)
        assertFalse(voiceSpec.autoCancel)
        assertTrue(voiceSpec.insistent)
        assertEquals(30_000L, voiceSpec.timeoutAfterMs)
        assertEquals(1, presenter.postedSpecs.size)

        // Equivalent avatar bytes do not cause redundant notification re-posts
        coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-wa-voice",
            callerName = "Alex",
            callMediaType = CallMediaType.AUDIO,
            callerAvatarBytes = avatarBytesCopy,
            callerCroppedAvatarPath = "/tmp/avatar.jpg"
        )
        assertEquals(1, presenter.postedSpecs.size)

        val flags = IncomingCallNotificationPolicy.applyIncomingCallFlags(
            existingFlags = android.app.Notification.FLAG_AUTO_CANCEL,
            spec = voiceSpec
        )
        assertTrue((flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0)
        assertTrue((flags and android.app.Notification.FLAG_INSISTENT) != 0)
        assertTrue((flags and android.app.Notification.FLAG_AUTO_CANCEL) != 0)

        // Video incoming call also receives full WhatsApp-style ongoing CallStyle spec
        val videoSpec = coordinator.updateState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            isAppInForeground = false,
            callId = "call-wa-video",
            callerName = "Maya",
            callMediaType = CallMediaType.VIDEO_ONE_WAY
        )
        assertNotNull(videoSpec)
        assertTrue(videoSpec!!.useCallStyle)
        assertTrue(videoSpec.isOngoing)
        assertFalse(videoSpec.autoCancel)
        assertTrue(videoSpec.insistent)
        assertEquals(30_000L, videoSpec.timeoutAfterMs)
        assertEquals(2, presenter.postedSpecs.size)
    }
}
