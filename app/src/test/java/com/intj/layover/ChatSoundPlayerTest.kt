package com.intj.layover

import android.media.AudioManager
import com.intj.layover.audio.ChatChimeWaveGenerator
import com.intj.layover.audio.ChatSoundPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSoundPlayerTest {

    @Test
    fun sentChimePolicy_playsOnlyInForegroundActiveChat_whenRingerNormalAndNoCallActive() {
        // Allowed in active foreground chat with normal ringer and no active call
        assertTrue(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = true,
                isViewingTargetChat = true,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false,
                audioMode = AudioManager.MODE_NORMAL
            )
        )

        // Suppressed when backgrounded, not viewing chat, or peer blocked
        assertFalse(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = false,
                isViewingTargetChat = true,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )
        assertFalse(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = true,
                isViewingTargetChat = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )
        assertFalse(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = true,
                isViewingTargetChat = true,
                isBlockedOrBlockedByPeer = true,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )

        // Respects silent & vibrate ringer modes
        assertFalse(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = true,
                isViewingTargetChat = true,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_SILENT,
                isCallActive = false
            )
        )
        assertFalse(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = true,
                isViewingTargetChat = true,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_VIBRATE,
                isCallActive = false
            )
        )

        // Never clashes with active Layover call or platform call audio modes
        assertFalse(
            ChatSoundPolicy.shouldPlaySentChime(
                isAppInForeground = true,
                isViewingTargetChat = true,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = true
            )
        )
        listOf(
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_RINGTONE
        ).forEach { callAudioMode ->
            assertFalse(
                ChatSoundPolicy.shouldPlaySentChime(
                    isAppInForeground = true,
                    isViewingTargetChat = true,
                    isBlockedOrBlockedByPeer = false,
                    ringerMode = AudioManager.RINGER_MODE_NORMAL,
                    isCallActive = false,
                    audioMode = callAudioMode
                )
            )
        }
    }

    @Test
    fun receivedChimePolicy_playsOnlyForNewIncomingActiveChatMessage_andNeverInBackgroundOrDuringCalls() {
        // Allowed for fresh incoming message in active foreground chat
        assertTrue(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = true,
                isOutgoingMessage = false,
                isMissedCallEntry = false,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false,
                audioMode = AudioManager.MODE_NORMAL
            )
        )

        // Suppressed in background (system notification handles background messages)
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = false,
                isViewingSenderChat = true,
                isOutgoingMessage = false,
                isMissedCallEntry = false,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )

        // Suppressed when viewing a different chat or People Around
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = false,
                isOutgoingMessage = false,
                isMissedCallEntry = false,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )

        // Suppressed for outgoing messages, missed call entries, duplicates, or blocked peers
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = true,
                isOutgoingMessage = true,
                isMissedCallEntry = false,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = true,
                isOutgoingMessage = false,
                isMissedCallEntry = true,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = true,
                isOutgoingMessage = false,
                isMissedCallEntry = false,
                isDuplicateMessage = true,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = false
            )
        )

        // Suppressed on silent/vibrate or during voice/video call
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = true,
                isOutgoingMessage = false,
                isMissedCallEntry = false,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_VIBRATE,
                isCallActive = false
            )
        )
        assertFalse(
            ChatSoundPolicy.shouldPlayReceivedChime(
                isAppInForeground = true,
                isViewingSenderChat = true,
                isOutgoingMessage = false,
                isMissedCallEntry = false,
                isDuplicateMessage = false,
                isBlockedOrBlockedByPeer = false,
                ringerMode = AudioManager.RINGER_MODE_NORMAL,
                isCallActive = true
            )
        )
    }

    @Test
    fun waveGenerator_producesValidDistinctSentAndReceivedPcm16Wavs() {
        val sentWav = ChatChimeWaveGenerator.generateSentChimeWav()
        val receivedWav = ChatChimeWaveGenerator.generateReceivedChimeWav()

        fun assertValidWavHeader(wav: ByteArray, expectedSamples: Int) {
            assertEquals(44 + expectedSamples * 2, wav.size)
            assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
            assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
            assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
            // Ensure non-silent waveform
            val hasNonZero = wav.drop(44).any { it != 0.toByte() }
            assertTrue("Expected audible non-zero PCM payload", hasNonZero)
        }

        val expectedSentSamples = (ChatChimeWaveGenerator.SAMPLE_RATE_HZ * ChatChimeWaveGenerator.SENT_DURATION_MS) / 1000
        val expectedRecvSamples = (ChatChimeWaveGenerator.SAMPLE_RATE_HZ * ChatChimeWaveGenerator.RECEIVED_DURATION_MS) / 1000
        assertValidWavHeader(sentWav, expectedSentSamples)
        assertValidWavHeader(receivedWav, expectedRecvSamples)
        assertFalse("Sent and received chimes must be acoustically distinct", sentWav.contentEquals(receivedWav))
    }
}
