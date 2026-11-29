package com.intj.layover

import com.intj.layover.calling.CallMediaType
import com.intj.layover.calling.CallToneCoordinator
import com.intj.layover.calling.CallToneMode
import com.intj.layover.calling.CallTonePcmGenerator
import com.intj.layover.calling.CallTonePlayer
import com.intj.layover.calling.CallTonePolicy
import com.intj.layover.calling.OneWayVideoCallPolicy
import com.intj.layover.calling.VoiceCallPhase
import com.intj.layover.calling.VoiceCallRole
import com.intj.layover.calling.VoiceCallUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CallToneControllerTest {

    private class FakeCallTonePlayer : CallTonePlayer {
        val events = mutableListOf<String>()
        var outgoingStarts = 0
        var outgoingStops = 0
        var incomingStarts = 0
        var incomingStops = 0
        var releases = 0

        override fun startOutgoingRingback() {
            outgoingStarts++
            events.add("start_outgoing")
        }

        override fun stopOutgoingRingback() {
            outgoingStops++
            events.add("stop_outgoing")
        }

        override fun startIncomingRingtone() {
            incomingStarts++
            events.add("start_incoming")
        }

        override fun stopIncomingRingtone() {
            incomingStops++
            events.add("stop_incoming")
        }

        override fun release() {
            releases++
            events.add("release")
        }
    }

    @Test
    fun outgoingCallerRingbackStartsOnOutgoingRingingAndStopsOnAnswerHangupOrFailure() {
        val player = FakeCallTonePlayer()
        val coordinator = CallToneCoordinator(player)

        // Start outgoing voice or video call -> ringback begins immediately
        assertEquals(
            CallToneMode.OUTGOING_RINGBACK,
            coordinator.updateState(VoiceCallPhase.OUTGOING_RINGING, isAppInForeground = true)
        )
        assertEquals(1, player.outgoingStarts)
        assertEquals(0, player.outgoingStops)

        // Repeated update or minimizing while ringing keeps ringback alive without restarting
        assertEquals(
            CallToneMode.OUTGOING_RINGBACK,
            coordinator.updateState(VoiceCallPhase.OUTGOING_RINGING, isAppInForeground = false)
        )
        assertEquals(1, player.outgoingStarts)
        assertEquals(0, player.outgoingStops)

        // Remote peer answers (CALL_ANSWER -> CONNECTING) -> ringback stops immediately
        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(VoiceCallPhase.CONNECTING, isAppInForeground = true)
        )
        assertEquals(1, player.outgoingStops)
        assertEquals(CallToneMode.NONE, coordinator.activeMode)

        // Active CONNECTED call stays silent for tones
        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(VoiceCallPhase.CONNECTED, isAppInForeground = true)
        )
        assertEquals(1, player.outgoingStarts)
        assertEquals(1, player.outgoingStops)

        // Second outgoing call aborted/hung up/offline/timeout -> IDLE stops ringback immediately
        assertEquals(
            CallToneMode.OUTGOING_RINGBACK,
            coordinator.updateState(VoiceCallPhase.OUTGOING_RINGING, isAppInForeground = true)
        )
        assertEquals(2, player.outgoingStarts)

        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(VoiceCallPhase.IDLE, isAppInForeground = true)
        )
        assertEquals(2, player.outgoingStops)
        assertEquals(0, player.incomingStarts)
    }

    @Test
    fun incomingVoiceAndVideoRingtoneIsSilentInForegroundAndRingsInBackgroundOrMinimized() {
        val player = FakeCallTonePlayer()
        val coordinator = CallToneCoordinator(player)

        // App open in foreground -> NO incoming ringtone for both audio and video calls
        assertEquals(
            CallToneMode.NONE,
            CallTonePolicy.resolveDesiredToneMode(VoiceCallPhase.INCOMING_RINGING, isAppInForeground = true)
        )
        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(VoiceCallPhase.INCOMING_RINGING, isAppInForeground = true)
        )
        assertEquals(0, player.incomingStarts)

        // App minimized/backgrounded -> incoming ringtone starts
        assertEquals(
            CallToneMode.INCOMING_RINGTONE,
            coordinator.updateState(VoiceCallPhase.INCOMING_RINGING, isAppInForeground = false)
        )
        assertEquals(1, player.incomingStarts)
        assertEquals(0, player.incomingStops)

        // Idempotent while still background ringing
        assertEquals(
            CallToneMode.INCOMING_RINGTONE,
            coordinator.updateState(VoiceCallPhase.INCOMING_RINGING, isAppInForeground = false)
        )
        assertEquals(1, player.incomingStarts)

        // User opens app to foreground -> incoming ringtone stops cleanly
        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(VoiceCallPhase.INCOMING_RINGING, isAppInForeground = true)
        )
        assertEquals(1, player.incomingStops)
    }

    @Test
    fun incomingRingtoneStopsCleanlyOnAnswerDeclineHangupAndReleaseForAudioAndVideoCalls() {
        val player = FakeCallTonePlayer()
        val coordinator = CallToneCoordinator(player)

        // Scenario 1: Background incoming VIDEO call answered -> stops ringtone
        val incomingVideo = VoiceCallUiState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            callMediaType = CallMediaType.VIDEO_ONE_WAY,
            callRole = VoiceCallRole.CALLEE,
            remotePeerName = "Samira"
        )
        assertEquals(
            CallToneMode.INCOMING_RINGTONE,
            coordinator.updateState(incomingVideo.callPhase, isAppInForeground = false)
        )
        val answered = OneWayVideoCallPolicy.transitionOnIncomingAnswer(incomingVideo)
        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(answered.callPhase, isAppInForeground = false)
        )
        assertEquals(1, player.incomingStarts)
        assertEquals(1, player.incomingStops)

        // Scenario 2: Background incoming AUDIO call declined -> stops ringtone
        val incomingAudio = VoiceCallUiState(
            callPhase = VoiceCallPhase.INCOMING_RINGING,
            callMediaType = CallMediaType.AUDIO,
            callRole = VoiceCallRole.CALLEE,
            remotePeerName = "Balaji"
        )
        assertEquals(
            CallToneMode.INCOMING_RINGTONE,
            coordinator.updateState(incomingAudio.callPhase, isAppInForeground = false)
        )
        val declined = OneWayVideoCallPolicy.transitionOnIncomingDecline(incomingAudio)
        assertEquals(
            CallToneMode.NONE,
            coordinator.updateState(declined.callPhase, isAppInForeground = false)
        )
        assertEquals(2, player.incomingStarts)
        assertEquals(2, player.incomingStops)

        // Scenario 3: Background incoming call torn down via stopAll / release
        coordinator.updateState(VoiceCallPhase.INCOMING_RINGING, isAppInForeground = false)
        assertEquals(3, player.incomingStarts)
        coordinator.stopAll()
        assertEquals(3, player.incomingStops)
        assertEquals(CallToneMode.NONE, coordinator.activeMode)

        coordinator.updateState(VoiceCallPhase.OUTGOING_RINGING, isAppInForeground = true)
        assertEquals(1, player.outgoingStarts)
        coordinator.release()
        assertEquals(1, player.outgoingStops)
        assertEquals(1, player.releases)
        assertEquals(CallToneMode.NONE, coordinator.activeMode)
    }

    @Test
    fun ringtoneCandidateSelectionFallsBackSafelyAndRingbackPcmIsValid() {
        assertEquals(
            "content://ringtone",
            CallTonePolicy.selectRingtoneCandidate("content://ringtone", "content://notif", "content://alarm")
        )
        assertEquals(
            "content://notif",
            CallTonePolicy.selectRingtoneCandidate(null, "content://notif", "content://alarm")
        )
        assertEquals(
            "content://alarm",
            CallTonePolicy.selectRingtoneCandidate(null, null, "content://alarm")
        )
        assertNull(CallTonePolicy.selectRingtoneCandidate<String>(null, null, null))

        val pcm = CallTonePcmGenerator.generateRingbackPcm()
        val expectedSamples = (CallTonePcmGenerator.SAMPLE_RATE_HZ *
            (CallTonePcmGenerator.TONE_DURATION_MS + CallTonePcmGenerator.SILENCE_DURATION_MS)) / 1000
        assertEquals(expectedSamples, pcm.size)

        val toneSamples = (CallTonePcmGenerator.SAMPLE_RATE_HZ * CallTonePcmGenerator.TONE_DURATION_MS) / 1000
        var maxToneAmp = 0
        for (i in 0 until toneSamples) {
            val amp = abs(pcm[i].toInt())
            if (amp > maxToneAmp) maxToneAmp = amp
        }
        assertTrue("Expected audible non-zero ringback waveform", maxToneAmp > 5_000)
        assertTrue("Expected non-clipping ringback amplitude", maxToneAmp < Short.MAX_VALUE)

        // Silence tail must be strictly zero
        var maxSilenceAmp = 0
        for (i in toneSamples until pcm.size) {
            val amp = abs(pcm[i].toInt())
            if (amp > maxSilenceAmp) maxSilenceAmp = amp
        }
        assertEquals(0, maxSilenceAmp)
    }

    @Test
    fun outgoingVoiceAndVideoRingbackStartsOnlyAfterCallInviteSentAndStopsOnEveryExitPath() {
        val player = FakeCallTonePlayer()
        val coordinator = CallToneCoordinator(player)

        // Verify both AUDIO (voice) and VIDEO_ONE_WAY outgoing calls follow the exact same invite-gated ringback flow
        listOf(CallMediaType.AUDIO, CallMediaType.VIDEO_ONE_WAY).forEachIndexed { idx, mediaType ->
            val outgoingState = VoiceCallUiState(
                callPhase = VoiceCallPhase.OUTGOING_RINGING,
                callMediaType = mediaType,
                callRole = VoiceCallRole.CALLER,
                remotePeerName = "Alex"
            )

            // Before CALL_INVITE is dispatched on the wire (while WebRTC configures MODE_IN_COMMUNICATION): silent
            assertEquals(
                CallToneMode.NONE,
                coordinator.updateState(
                    callPhase = outgoingState.callPhase,
                    isAppInForeground = true,
                    outgoingInviteSent = false
                )
            )
            assertEquals(idx, player.outgoingStarts)

            // Immediately after CALL_INVITE is sent: ringback starts for BOTH voice (AUDIO) and video
            assertEquals(
                CallToneMode.OUTGOING_RINGBACK,
                coordinator.updateState(
                    callPhase = outgoingState.callPhase,
                    isAppInForeground = true,
                    outgoingInviteSent = true
                )
            )
            assertEquals(idx + 1, player.outgoingStarts)

            // Stops immediately when answered (CONNECTING) or hung up / timed out / failed (IDLE)
            val exitPhase = if (mediaType == CallMediaType.AUDIO) VoiceCallPhase.CONNECTING else VoiceCallPhase.IDLE
            assertEquals(
                CallToneMode.NONE,
                coordinator.updateState(
                    callPhase = exitPhase,
                    isAppInForeground = true,
                    outgoingInviteSent = false
                )
            )
            assertEquals(idx + 1, player.outgoingStops)
        }
    }
}
