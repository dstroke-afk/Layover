package com.intj.layover.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import com.intj.layover.diagnostics.LayoverFileLogger
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Distinct in-chat chime events played inside an active foreground ChatScreen.
 */
enum class ChatSoundEvent {
    SENT,
    RECEIVED
}

/**
 * Pure, testable gating rules for WhatsApp-style in-chat sent and received chimes.
 */
object ChatSoundPolicy {

    /**
     * Returns `true` when Android's audio mode indicates a cellular or VoIP call/ringing session
     * is active so in-chat chimes never clash with voice/video call audio.
     */
    fun isAudioModeInCall(audioMode: Int): Boolean {
        return audioMode == AudioManager.MODE_IN_CALL ||
            audioMode == AudioManager.MODE_IN_COMMUNICATION ||
            audioMode == AudioManager.MODE_RINGTONE
    }

    /**
     * Outgoing sent chime plays ONLY when:
     * - The app is in the foreground and viewing the target peer's chat,
     * - Peer is not blocked,
     * - Ringer mode is NORMAL (respects silent & vibrate modes),
     * - No Layover call or platform call audio mode is active.
     */
    fun shouldPlaySentChime(
        isAppInForeground: Boolean,
        isViewingTargetChat: Boolean,
        isBlockedOrBlockedByPeer: Boolean,
        ringerMode: Int,
        isCallActive: Boolean,
        audioMode: Int = AudioManager.MODE_NORMAL
    ): Boolean {
        if (!isAppInForeground || !isViewingTargetChat || isBlockedOrBlockedByPeer) return false
        if (isCallActive || isAudioModeInCall(audioMode)) return false
        return ringerMode == AudioManager.RINGER_MODE_NORMAL
    }

    /**
     * Incoming received chime plays ONLY when:
     * - The app is in the foreground and viewing the sender's chat (never in background),
     * - Message is an actual incoming, non-duplicate, non-missed-call chat message
     *   (never on outgoing messages or MESSAGE_DELIVERED / MESSAGE_SEEN ACKs),
     * - Peer is not blocked,
     * - Ringer mode is NORMAL (respects silent & vibrate modes),
     * - No Layover call or platform call audio mode is active.
     */
    fun shouldPlayReceivedChime(
        isAppInForeground: Boolean,
        isViewingSenderChat: Boolean,
        isOutgoingMessage: Boolean,
        isMissedCallEntry: Boolean,
        isDuplicateMessage: Boolean,
        isBlockedOrBlockedByPeer: Boolean,
        ringerMode: Int,
        isCallActive: Boolean,
        audioMode: Int = AudioManager.MODE_NORMAL
    ): Boolean {
        if (!isAppInForeground || !isViewingSenderChat) return false
        if (isOutgoingMessage || isMissedCallEntry || isDuplicateMessage || isBlockedOrBlockedByPeer) {
            return false
        }
        if (isCallActive || isAudioModeInCall(audioMode)) return false
        return ringerMode == AudioManager.RINGER_MODE_NORMAL
    }
}

/**
 * Pure PCM WAV synthesizer producing two crisp, pleasant, distinct WhatsApp-style in-chat chimes:
 * - Sent chime: brief rising tactile "pop" (~90 ms, 680 -> 960 Hz)
 * - Received chime: warm two-note ascending chime (~150 ms, G5 784 Hz -> C6 1046.5 Hz)
 */
internal object ChatChimeWaveGenerator {
    const val SAMPLE_RATE_HZ = 24_000
    const val SENT_DURATION_MS = 90
    const val RECEIVED_DURATION_MS = 150
    private const val WAV_HEADER_SIZE_BYTES = 44

    fun generateSentChimePcm(sampleRateHz: Int = SAMPLE_RATE_HZ): ShortArray {
        val totalSamples = (sampleRateHz * SENT_DURATION_MS) / 1000
        val attackSamples = (sampleRateHz * 6) / 1000
        val pcm = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val progress = i.toDouble() / totalSamples.toDouble()
            val freqHz = 680.0 + (280.0 * progress)
            phase += 2.0 * PI * freqHz / sampleRateHz.toDouble()
            val attack = if (attackSamples > 0 && i < attackSamples) {
                0.5 * (1.0 - cos(PI * i.toDouble() / attackSamples.toDouble()))
            } else {
                1.0
            }
            val decay = exp(-5.2 * progress)
            val tailFade = if (attackSamples > 0 && i >= totalSamples - attackSamples) {
                val rem = (totalSamples - 1 - i).coerceAtLeast(0)
                0.5 * (1.0 - cos(PI * rem.toDouble() / attackSamples.toDouble()))
            } else {
                1.0
            }
            val wave = (0.82 * sin(phase)) + (0.18 * sin(phase * 2.0))
            val sample = (wave * 0.28 * attack * decay * tailFade * Short.MAX_VALUE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = sample.toShort()
        }
        return pcm
    }

    fun generateReceivedChimePcm(sampleRateHz: Int = SAMPLE_RATE_HZ): ShortArray {
        val totalSamples = (sampleRateHz * RECEIVED_DURATION_MS) / 1000
        val note1Samples = (sampleRateHz * 65) / 1000
        val note2Samples = totalSamples - note1Samples
        val fadeSamples = (sampleRateHz * 7) / 1000
        val pcm = ShortArray(totalSamples)

        fun envelope(index: Int, length: Int, decayRate: Double): Double {
            if (length <= 0) return 0.0
            val progress = index.toDouble() / length.toDouble()
            val attack = if (index < fadeSamples && fadeSamples > 0) {
                0.5 * (1.0 - cos(PI * index.toDouble() / fadeSamples.toDouble()))
            } else {
                1.0
            }
            val release = if (index >= length - fadeSamples && fadeSamples > 0) {
                val rem = (length - 1 - index).coerceAtLeast(0)
                0.5 * (1.0 - cos(PI * rem.toDouble() / fadeSamples.toDouble()))
            } else {
                1.0
            }
            return attack * release * exp(-decayRate * progress)
        }

        // Note 1: G5 (784 Hz)
        for (i in 0 until note1Samples) {
            val t = i.toDouble() / sampleRateHz.toDouble()
            val wave = (0.85 * sin(2.0 * PI * 784.0 * t)) + (0.15 * sin(2.0 * PI * 1568.0 * t))
            val sample = (wave * 0.30 * envelope(i, note1Samples, 3.2) * Short.MAX_VALUE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[i] = sample.toShort()
        }

        // Note 2: C6 (1046.5 Hz)
        for (j in 0 until note2Samples) {
            val t = j.toDouble() / sampleRateHz.toDouble()
            val wave = (0.85 * sin(2.0 * PI * 1046.5 * t)) + (0.15 * sin(2.0 * PI * 2093.0 * t))
            val sample = (wave * 0.34 * envelope(j, note2Samples, 4.0) * Short.MAX_VALUE)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm[note1Samples + j] = sample.toShort()
        }

        return pcm
    }

    fun encodeMonoPcm16Wav(pcm: ShortArray, sampleRateHz: Int = SAMPLE_RATE_HZ): ByteArray {
        val dataSize = pcm.size * 2
        val byteRate = sampleRateHz * 2
        val out = ByteArrayOutputStream(WAV_HEADER_SIZE_BYTES + dataSize)

        fun writeAscii(text: String) {
            out.write(text.toByteArray(Charsets.US_ASCII))
        }

        fun writeIntLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }

        fun writeShortLE(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }

        writeAscii("RIFF")
        writeIntLE(36 + dataSize)
        writeAscii("WAVE")
        writeAscii("fmt ")
        writeIntLE(16) // PCM chunk size
        writeShortLE(1) // AudioFormat = PCM
        writeShortLE(1) // NumChannels = 1 (mono)
        writeIntLE(sampleRateHz)
        writeIntLE(byteRate)
        writeShortLE(2) // BlockAlign
        writeShortLE(16) // BitsPerSample
        writeAscii("data")
        writeIntLE(dataSize)

        for (sample in pcm) {
            writeShortLE(sample.toInt())
        }
        return out.toByteArray()
    }

    fun generateSentChimeWav(): ByteArray = encodeMonoPcm16Wav(generateSentChimePcm())

    fun generateReceivedChimeWav(): ByteArray = encodeMonoPcm16Wav(generateReceivedChimePcm())
}

/**
 * Lifecycle-safe `SoundPool` player for crisp in-chat sent and received chimes.
 * Respects device ringer mode and avoids clashing with active voice/video calls.
 */
class ChatSoundPlayer(context: Context) {
    private val appContext: Context = context.applicationContext
    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val lock = Any()

    private var soundPool: SoundPool? = null
    private var sentSoundId: Int = 0
    private var receivedSoundId: Int = 0
    private var sentLoaded: Boolean = false
    private var receivedLoaded: Boolean = false
    private var pendingEvent: ChatSoundEvent? = null
    private var pendingRequestedAtMs: Long = 0L

    @Volatile
    private var released: Boolean = false

    fun currentRingerMode(): Int {
        return runCatching { audioManager?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL }
            .getOrDefault(AudioManager.RINGER_MODE_NORMAL)
    }

    fun currentAudioMode(): Int {
        return runCatching { audioManager?.mode ?: AudioManager.MODE_NORMAL }
            .getOrDefault(AudioManager.MODE_NORMAL)
    }

    fun preload() {
        synchronized(lock) {
            released = false
            ensureInitializedLocked()
        }
    }

    fun playSent(isCallActive: Boolean = false): Boolean {
        return playEvent(ChatSoundEvent.SENT, isCallActive)
    }

    fun playReceived(isCallActive: Boolean = false): Boolean {
        return playEvent(ChatSoundEvent.RECEIVED, isCallActive)
    }

    private fun playEvent(event: ChatSoundEvent, isCallActive: Boolean): Boolean {
        val ringerMode = currentRingerMode()
        val audioMode = currentAudioMode()
        if (isCallActive ||
            ChatSoundPolicy.isAudioModeInCall(audioMode) ||
            ringerMode != AudioManager.RINGER_MODE_NORMAL
        ) {
            return false
        }

        synchronized(lock) {
            released = false
            val pool = ensureInitializedLocked() ?: return false
            val (soundId, isLoaded) = when (event) {
                ChatSoundEvent.SENT -> sentSoundId to sentLoaded
                ChatSoundEvent.RECEIVED -> receivedSoundId to receivedLoaded
            }
            if (soundId == 0) return false
            return if (isLoaded) {
                playLoadedSoundLocked(pool, soundId, event)
            } else {
                pendingEvent = event
                pendingRequestedAtMs = System.currentTimeMillis()
                true
            }
        }
    }

    private fun ensureInitializedLocked(): SoundPool? {
        soundPool?.let { return it }
        return runCatching {
            val sentFile = ensureWavCacheFile("layover_chat_sent_v1.wav") {
                ChatChimeWaveGenerator.generateSentChimeWav()
            }
            val receivedFile = ensureWavCacheFile("layover_chat_received_v1.wav") {
                ChatChimeWaveGenerator.generateReceivedChimeWav()
            }

            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val pool = SoundPool.Builder()
                .setMaxStreams(2)
                .setAudioAttributes(attrs)
                .build()

            pool.setOnLoadCompleteListener { sp, sampleId, status ->
                if (status != 0) return@setOnLoadCompleteListener
                synchronized(lock) {
                    if (released || soundPool !== sp) return@synchronized
                    when (sampleId) {
                        sentSoundId -> sentLoaded = true
                        receivedSoundId -> receivedLoaded = true
                    }
                    val queued = pendingEvent
                    val ageMs = System.currentTimeMillis() - pendingRequestedAtMs
                    if (queued != null && ageMs <= 750L) {
                        val readyForQueued = (queued == ChatSoundEvent.SENT && sampleId == sentSoundId) ||
                            (queued == ChatSoundEvent.RECEIVED && sampleId == receivedSoundId)
                        if (readyForQueued) {
                            pendingEvent = null
                            if (currentRingerMode() == AudioManager.RINGER_MODE_NORMAL &&
                                !ChatSoundPolicy.isAudioModeInCall(currentAudioMode())
                            ) {
                                playLoadedSoundLocked(sp, sampleId, queued)
                            }
                        }
                    }
                }
            }

            soundPool = pool
            sentSoundId = pool.load(sentFile.absolutePath, 1)
            receivedSoundId = pool.load(receivedFile.absolutePath, 1)
            pool
        }.onFailure { err ->
            LayoverFileLogger.logError("ChatSoundPlayer initialization failed", err)
        }.getOrNull()
    }

    private fun ensureWavCacheFile(fileName: String, wavProvider: () -> ByteArray): File {
        val file = File(appContext.cacheDir, fileName)
        if (!file.exists() || file.length() < 44L) {
            file.writeBytes(wavProvider())
        }
        return file
    }

    private fun playLoadedSoundLocked(pool: SoundPool, soundId: Int, event: ChatSoundEvent): Boolean {
        val volume = if (event == ChatSoundEvent.SENT) 0.55f else 0.65f
        val streamId = runCatching {
            pool.play(soundId, volume, volume, 1, 0, 1.0f)
        }.getOrDefault(0)
        return streamId != 0
    }

    fun release() {
        synchronized(lock) {
            released = true
            pendingEvent = null
            sentLoaded = false
            receivedLoaded = false
            sentSoundId = 0
            receivedSoundId = 0
            runCatching { soundPool?.release() }
            soundPool = null
        }
    }
}
