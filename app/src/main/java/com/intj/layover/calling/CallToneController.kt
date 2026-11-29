package com.intj.layover.calling

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.Uri
import com.intj.layover.diagnostics.LayoverFileLogger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Active call-signaling audio mode controlled by [CallToneCoordinator].
 */
enum class CallToneMode {
    NONE,
    OUTGOING_RINGBACK,
    INCOMING_RINGTONE
}

/**
 * Pure policy resolving whether outgoing caller ringback or incoming call ringtone should play.
 */
object CallTonePolicy {

    /**
     * Resolves the desired [CallToneMode] from the current [callPhase], app foreground state, and
     * whether the outgoing `CALL_INVITE` has been dispatched:
     * - [VoiceCallPhase.OUTGOING_RINGING] (both `AUDIO` and `VIDEO_ONE_WAY`):
     *   - [CallToneMode.OUTGOING_RINGBACK] once `outgoingInviteSent == true`.
     *   - [CallToneMode.NONE] before `CALL_INVITE` is sent (so ringback starts cleanly after
     *     WebRTC configures communication audio mode and the invite is on the wire).
     * - [VoiceCallPhase.INCOMING_RINGING] (both `AUDIO` and `VIDEO_ONE_WAY`):
     *   - Silent ([CallToneMode.NONE]) while the app is open in the foreground (`isAppInForeground == true`).
     *   - Ringing ([CallToneMode.INCOMING_RINGTONE]) while the app is minimized/backgrounded (`isAppInForeground == false`).
     * - All other phases (`CONNECTING`, `CONNECTED`, `IDLE`): [CallToneMode.NONE].
     */
    fun resolveDesiredToneMode(
        callPhase: VoiceCallPhase,
        isAppInForeground: Boolean,
        outgoingInviteSent: Boolean = true
    ): CallToneMode = when (callPhase) {
        VoiceCallPhase.OUTGOING_RINGING -> {
            if (outgoingInviteSent) CallToneMode.OUTGOING_RINGBACK else CallToneMode.NONE
        }
        VoiceCallPhase.INCOMING_RINGING -> {
            if (isAppInForeground) CallToneMode.NONE else CallToneMode.INCOMING_RINGTONE
        }
        VoiceCallPhase.CONNECTING,
        VoiceCallPhase.CONNECTED,
        VoiceCallPhase.IDLE -> CallToneMode.NONE
    }

    /**
     * Selects the first non-null candidate ringtone URI in priority order:
     * default ringtone -> notification -> alarm.
     */
    fun <T> selectRingtoneCandidate(
        ringtoneUri: T?,
        notificationUri: T?,
        alarmUri: T?
    ): T? = ringtoneUri ?: notificationUri ?: alarmUri
}

/**
 * Pure PCM synthesizer for the outgoing caller dual-tone ringback signal (440 Hz + 480 Hz,
 * 1.8 s on / 2.2 s silence, 20 ms cosine fade-in/out to prevent clicks).
 */
internal object CallTonePcmGenerator {
    const val SAMPLE_RATE_HZ = 16_000
    const val TONE_DURATION_MS = 1_800
    const val SILENCE_DURATION_MS = 2_200
    private const val FADE_DURATION_MS = 20
    private const val FREQ_1_HZ = 440.0
    private const val FREQ_2_HZ = 480.0
    private const val PEAK_AMPLITUDE = 0.32 // Per-tone amplitude (0.64 combined) for clear earpiece & speaker ringback without clipping

    fun generateRingbackPcm(
        sampleRateHz: Int = SAMPLE_RATE_HZ,
        toneDurationMs: Int = TONE_DURATION_MS,
        silenceDurationMs: Int = SILENCE_DURATION_MS
    ): ShortArray {
        val toneSamples = (sampleRateHz * toneDurationMs) / 1000
        val silenceSamples = (sampleRateHz * silenceDurationMs) / 1000
        val totalSamples = toneSamples + silenceSamples
        val fadeSamples = ((sampleRateHz * FADE_DURATION_MS) / 1000).coerceAtMost(toneSamples / 2)
        val pcm = ShortArray(totalSamples)

        for (i in 0 until toneSamples) {
            val t = i.toDouble() / sampleRateHz.toDouble()
            val envelope = when {
                fadeSamples > 0 && i < fadeSamples -> {
                    0.5 * (1.0 - cos(PI * i.toDouble() / fadeSamples.toDouble()))
                }
                fadeSamples > 0 && i >= toneSamples - fadeSamples -> {
                    val tailIdx = (toneSamples - 1 - i).coerceAtLeast(0)
                    0.5 * (1.0 - cos(PI * tailIdx.toDouble() / fadeSamples.toDouble()))
                }
                else -> 1.0
            }
            val wave = sin(2.0 * PI * FREQ_1_HZ * t) + sin(2.0 * PI * FREQ_2_HZ * t)
            val scaled = (wave * PEAK_AMPLITUDE * envelope * Short.MAX_VALUE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = scaled.toShort()
        }
        return pcm
    }
}

/**
 * Platform audio abstraction for outgoing ringback and incoming ringtone playback.
 */
interface CallTonePlayer {
    fun startOutgoingRingback()
    fun stopOutgoingRingback()
    fun startIncomingRingtone()
    fun stopIncomingRingtone()
    fun release()
}

/**
 * Thread-safe state machine coordinating [CallTonePolicy] transitions against a [CallTonePlayer].
 * Guarantees idempotent start/stop calls and deterministic cleanup across call & lifecycle changes.
 */
class CallToneCoordinator(
    private val player: CallTonePlayer
) {
    private val lock = Any()

    @Volatile
    private var currentMode: CallToneMode = CallToneMode.NONE

    val activeMode: CallToneMode
        get() = currentMode

    fun updateState(
        callPhase: VoiceCallPhase,
        isAppInForeground: Boolean,
        outgoingInviteSent: Boolean = true
    ): CallToneMode {
        val desired = CallTonePolicy.resolveDesiredToneMode(
            callPhase = callPhase,
            isAppInForeground = isAppInForeground,
            outgoingInviteSent = outgoingInviteSent
        )
        synchronized(lock) {
            if (desired == currentMode) {
                return currentMode
            }
            stopModeLocked(currentMode)
            currentMode = desired
            when (desired) {
                CallToneMode.NONE -> Unit
                CallToneMode.OUTGOING_RINGBACK -> player.startOutgoingRingback()
                CallToneMode.INCOMING_RINGTONE -> player.startIncomingRingtone()
            }
            return currentMode
        }
    }

    fun stopAll() {
        synchronized(lock) {
            stopModeLocked(currentMode)
            currentMode = CallToneMode.NONE
        }
    }

    fun release() {
        synchronized(lock) {
            stopModeLocked(currentMode)
            currentMode = CallToneMode.NONE
            player.release()
        }
    }

    private fun stopModeLocked(mode: CallToneMode) {
        when (mode) {
            CallToneMode.NONE -> Unit
            CallToneMode.OUTGOING_RINGBACK -> player.stopOutgoingRingback()
            CallToneMode.INCOMING_RINGTONE -> player.stopIncomingRingtone()
        }
    }
}

/**
 * Android implementation of [CallTonePlayer]:
 * - Outgoing caller ringback: looping `MODE_STREAM` [AudioTrack] routed with
 *   [AudioAttributes.USAGE_VOICE_COMMUNICATION] in [AudioManager.MODE_IN_COMMUNICATION] (follows
 *   WebRTC earpiece/speaker routing cleanly for both voice and video calls), with safe
 *   [ToneGenerator] fallback.
 * - Incoming call ringtone: system default ringtone via [RingtoneManager] (`TYPE_RINGTONE` ->
 *   `TYPE_NOTIFICATION` -> `TYPE_ALARM` fallback) with looping enabled and transient ringtone
 *   [AudioFocusRequest] management.
 */
class AndroidCallTonePlayer(
    private val appContext: Context
) : CallTonePlayer {

    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val lock = Any()

    private var ringbackAudioTrack: AudioTrack? = null
    private var ringbackPlaybackThread: Thread? = null
    @Volatile
    private var ringbackPlaybackActive: Boolean = false
    private var ringbackAudioFocusRequest: AudioFocusRequest? = null
    private var ringbackFallbackToneGenerator: ToneGenerator? = null
    private var activeIncomingRingtone: Ringtone? = null
    private var ringtoneAudioFocusRequest: AudioFocusRequest? = null

    override fun startOutgoingRingback() {
        synchronized(lock) {
            stopOutgoingRingbackLocked()
            val startedAudioTrack = startSynthesizedRingbackLocked()
            if (!startedAudioTrack) {
                startToneGeneratorFallbackLocked()
            }
        }
    }

    override fun stopOutgoingRingback() {
        synchronized(lock) {
            stopOutgoingRingbackLocked()
        }
    }

    override fun startIncomingRingtone() {
        synchronized(lock) {
            stopIncomingRingtoneLocked()
            val ringerMode = runCatching { audioManager.ringerMode }.getOrDefault(AudioManager.RINGER_MODE_NORMAL)
            if (ringerMode == AudioManager.RINGER_MODE_SILENT || ringerMode == AudioManager.RINGER_MODE_VIBRATE) {
                LayoverFileLogger.log("CallTone: skipping audible incoming ringtone (ringerMode=$ringerMode)")
                return
            }

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val candidateUris = buildIncomingRingtoneCandidateUris()
            if (candidateUris.isEmpty()) {
                LayoverFileLogger.logError("CallTone: no default ringtone/notification/alarm URI available")
                return
            }

            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener {}
                .build()
            runCatching { audioManager.requestAudioFocus(focusReq) }
            ringtoneAudioFocusRequest = focusReq

            for (uri in candidateUris) {
                val started = runCatching {
                    val ringtone = RingtoneManager.getRingtone(appContext, uri) ?: return@runCatching false
                    ringtone.audioAttributes = attrs
                    ringtone.isLooping = true
                    ringtone.play()
                    activeIncomingRingtone = ringtone
                    LayoverFileLogger.log("CallTone: started looping incoming call ringtone (uri=$uri)")
                    true
                }.onFailure { err ->
                    LayoverFileLogger.logError("CallTone: failed starting ringtone for uri=$uri", err)
                }.getOrDefault(false)
                if (started) return
            }

            // If every URI candidate failed to play, abandon focus cleanly.
            abandonRingtoneAudioFocusLocked()
        }
    }

    override fun stopIncomingRingtone() {
        synchronized(lock) {
            stopIncomingRingtoneLocked()
        }
    }

    override fun release() {
        synchronized(lock) {
            stopOutgoingRingbackLocked()
            stopIncomingRingtoneLocked()
        }
    }

    private fun startSynthesizedRingbackLocked(): Boolean {
        return runCatching {
            // Ensure communication mode and non-evicting call audio focus are active before opening
            // the voice-communication AudioTrack (works cleanly on both earpiece and loudspeaker).
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
            }

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener {}
                .build()
            runCatching { audioManager.requestAudioFocus(focusReq) }
            ringbackAudioFocusRequest = focusReq

            val pcm = CallTonePcmGenerator.generateRingbackPcm()
            val format = AudioFormat.Builder()
                .setSampleRate(CallTonePcmGenerator.SAMPLE_RATE_HZ)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()

            val chunkSamples = (CallTonePcmGenerator.SAMPLE_RATE_HZ * 40) / 1000 // 40ms slices
            val minBufBytes = AudioTrack.getMinBufferSize(
                CallTonePcmGenerator.SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(chunkSamples * 2)
            val bufferBytes = maxOf(minBufBytes, chunkSamples * 4)

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                abandonRingbackAudioFocusLocked()
                return@runCatching false
            }

            runCatching { track.setVolume(AudioTrack.getMaxVolume()) }
            track.play()
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.release()
                abandonRingbackAudioFocusLocked()
                return@runCatching false
            }

            ringbackAudioTrack = track
            ringbackPlaybackActive = true
            val thread = Thread({
                var offset = 0
                while (ringbackPlaybackActive && !Thread.currentThread().isInterrupted) {
                    val count = minOf(chunkSamples, pcm.size - offset)
                    val written = runCatching {
                        track.write(pcm, offset, count, AudioTrack.WRITE_BLOCKING)
                    }.getOrDefault(-1)
                    if (written < 0) break
                    offset += count
                    if (offset >= pcm.size) {
                        offset = 0
                    }
                }
            }, "LayoverRingbackTone").apply {
                isDaemon = true
                start()
            }
            ringbackPlaybackThread = thread
            LayoverFileLogger.log(
                "CallTone: started streaming outgoing caller ringback AudioTrack " +
                    "(mode=${audioManager.mode}, frames=${pcm.size}, bufBytes=$bufferBytes)"
            )
            true
        }.onFailure { err ->
            LayoverFileLogger.logError("CallTone: synthesized ringback AudioTrack failed; will try ToneGenerator", err)
            abandonRingbackAudioFocusLocked()
        }.getOrDefault(false)
    }

    private fun startToneGeneratorFallbackLocked() {
        runCatching {
            if (audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
            }
            val toneGen = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 80)
            toneGen.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            ringbackFallbackToneGenerator = toneGen
            LayoverFileLogger.log("CallTone: started fallback outgoing ringback ToneGenerator")
        }.onFailure { err ->
            LayoverFileLogger.logError("CallTone: fallback ToneGenerator failed", err)
        }
    }

    private fun stopOutgoingRingbackLocked() {
        ringbackPlaybackActive = false
        val threadToStop = ringbackPlaybackThread
        ringbackPlaybackThread = null
        ringbackAudioTrack?.let { track ->
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                track.flush()
                track.stop()
            }
            runCatching { threadToStop?.interrupt() }
            runCatching { threadToStop?.join(120L) }
            runCatching { track.release() }
            ringbackAudioTrack = null
            LayoverFileLogger.log("CallTone: stopped and released outgoing caller ringback AudioTrack")
        } ?: run {
            runCatching { threadToStop?.interrupt() }
        }
        ringbackFallbackToneGenerator?.let { toneGen ->
            runCatching { toneGen.stopTone() }
            runCatching { toneGen.release() }
            ringbackFallbackToneGenerator = null
            LayoverFileLogger.log("CallTone: stopped and released fallback ringback ToneGenerator")
        }
        abandonRingbackAudioFocusLocked()
    }

    private fun abandonRingbackAudioFocusLocked() {
        ringbackAudioFocusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
            ringbackAudioFocusRequest = null
        }
    }

    private fun stopIncomingRingtoneLocked() {
        activeIncomingRingtone?.let { ringtone ->
            runCatching {
                if (ringtone.isPlaying) {
                    ringtone.stop()
                } else {
                    ringtone.stop()
                }
            }
            activeIncomingRingtone = null
            LayoverFileLogger.log("CallTone: stopped incoming call ringtone")
        }
        abandonRingtoneAudioFocusLocked()
    }

    private fun abandonRingtoneAudioFocusLocked() {
        ringtoneAudioFocusRequest?.let { req ->
            runCatching { audioManager.abandonAudioFocusRequest(req) }
            ringtoneAudioFocusRequest = null
        }
    }

    private fun buildIncomingRingtoneCandidateUris(): List<Uri> {
        val ringtone = runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull()
        val notification = runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }.getOrNull()
        val alarm = runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) }.getOrNull()
        val primary = CallTonePolicy.selectRingtoneCandidate(ringtone, notification, alarm)
        return listOfNotNull(primary, ringtone, notification, alarm).distinct()
    }
}
