package com.example.dashwise.capture

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.ToneGenerator
import com.example.dashwise.model.DashWiseSettings
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Plays distinct, short audio alerts for incoming offers and automated actions while preventing
 * repetitive sound triggers for the same offer:
 * - Auto Accept: synthesized cash-register "ka-ching!" sound (drawer latch + brass bell shimmer)
 * - Auto Decline: synthesized descending negative failure buzzer sound
 * - Monitoring alerts: positive chime (80+) / warning tone (<60)
 *
 * Uses a single background audio worker and cleanly releases previous AudioTrack/ToneGenerator
 * handles so audio playback never blocks the UI thread or leaks native handles.
 */
class OfferSoundAlertManager {

    companion object {
        private const val SAMPLE_RATE = 22_050
        private const val TWO_PI = 2.0 * PI
    }

    private val lock = Any()
    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dashwise-sound-worker").apply { isDaemon = true }
    }

    private var lastAlertedFingerprint: String? = null
    private var lastAutoActionKey: String? = null
    private var toneGenerator: ToneGenerator? = null
    private var toneGeneratorVolume: Int = -1
    private var activeTrack: AudioTrack? = null

    private val cashRegisterPcm: ShortArray by lazy { buildCashRegisterPcm() }
    private val negativeFailurePcm: ShortArray by lazy { buildNegativeFailurePcm() }

    fun reset() {
        synchronized(lock) {
            lastAlertedFingerprint = null
            lastAutoActionKey = null
        }
    }

    fun release() {
        synchronized(lock) {
            runCatching { toneGenerator?.release() }
            toneGenerator = null
            toneGeneratorVolume = -1
            releaseActiveTrackLocked()
        }
    }

    fun playForOffer(
        fingerprint: String,
        smartRating: Int,
        settings: DashWiseSettings
    ): Boolean {
        val volumeInt = (settings.soundVolume.coerceIn(0f, 1f) * 100).toInt()
        if (volumeInt <= 0) return false

        val toneType = when {
            smartRating >= 80 && settings.offerSoundsEnabled -> ToneGenerator.TONE_PROP_ACK
            smartRating < 60 && settings.warningSoundsEnabled -> ToneGenerator.TONE_PROP_NACK
            else -> return false
        }

        synchronized(lock) {
            if (lastAlertedFingerprint == fingerprint) return false
            lastAlertedFingerprint = fingerprint
        }

        audioExecutor.execute {
            synchronized(lock) {
                runCatching {
                    if (toneGenerator == null || toneGeneratorVolume != volumeInt) {
                        runCatching { toneGenerator?.release() }
                        toneGenerator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, volumeInt)
                        toneGeneratorVolume = volumeInt
                    }
                    toneGenerator?.startTone(toneType, 180)
                }.onFailure {
                    runCatching { toneGenerator?.release() }
                    toneGenerator = null
                    toneGeneratorVolume = -1
                }
            }
        }
        return true
    }

    /**
     * Plays a crisp cash-register "ka-ching!" sound when Auto Accept executes.
     */
    fun playAutoAcceptCashRegister(
        offerId: String,
        settings: DashWiseSettings,
        bypassDedup: Boolean = false
    ): Boolean {
        val volume = settings.soundVolume.coerceIn(0f, 1f)
        if (!bypassDedup && (!settings.offerSoundsEnabled || volume <= 0f)) return false
        if (bypassDedup && volume <= 0f) return false

        val actionKey = "auto_accept|$offerId"
        if (!bypassDedup) {
            synchronized(lock) {
                if (lastAutoActionKey == actionKey) return false
                lastAutoActionKey = actionKey
            }
        }

        playPcmAsync(cashRegisterPcm, volume)
        return true
    }

    /**
     * Plays a descending negative failure buzzer sound when Auto Decline executes.
     */
    fun playAutoDeclineFailure(
        offerId: String,
        settings: DashWiseSettings,
        bypassDedup: Boolean = false
    ): Boolean {
        val volume = settings.soundVolume.coerceIn(0f, 1f)
        if (!bypassDedup && (!settings.warningSoundsEnabled || volume <= 0f)) return false
        if (bypassDedup && volume <= 0f) return false

        val actionKey = "auto_decline|$offerId"
        if (!bypassDedup) {
            synchronized(lock) {
                if (lastAutoActionKey == actionKey) return false
                lastAutoActionKey = actionKey
            }
        }

        playPcmAsync(negativeFailurePcm, volume)
        return true
    }

    private fun playPcmAsync(pcm: ShortArray, volume: Float) {
        audioExecutor.execute {
            synchronized(lock) {
                runCatching {
                    releaseActiveTrackLocked()
                    val bufferBytes = pcm.size * 2
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build()

                    val written = track.write(pcm, 0, pcm.size)
                    if (written > 0) {
                        track.setVolume(volume.coerceIn(0f, 1f))
                        track.play()
                        activeTrack = track
                    } else {
                        track.release()
                    }
                }.onFailure {
                    releaseActiveTrackLocked()
                }
            }
        }
    }

    private fun releaseActiveTrackLocked() {
        val current = activeTrack ?: return
        activeTrack = null
        runCatching {
            if (current.playState == AudioTrack.PLAYSTATE_PLAYING) {
                current.stop()
            }
        }
        runCatching { current.release() }
    }

    /**
     * Synthesizes a 540ms classic cash-register "KA-CHING!" waveform:
     * - 0..58ms: metallic drawer-slide click + mechanical latch thud
     * - 58..540ms: bright resonant brass bell chord with shimmering metallic overtones
     */
    internal fun buildCashRegisterPcm(): ShortArray {
        val durationSec = 0.54
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val samples = ShortArray(totalSamples)
        var rngState = 0x5EED1234L

        fun nextNoise(): Double {
            rngState = (rngState * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return ((rngState.toDouble() / 0xFFFFFFFFL.toDouble()) * 2.0) - 1.0
        }

        val bellStartSec = 0.058
        var prevNoise = 0.0

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var value = 0.0

            // Phase 1: Mechanical cash drawer latch + metallic click ("Ka-")
            if (t < 0.068) {
                val raw = nextNoise()
                val highPass = raw - 0.72 * prevNoise
                prevNoise = raw
                val clickEnv = exp(-t * 58.0)
                val secondClickEnv = if (t >= 0.028) exp(-(t - 0.028) * 95.0) else 0.0
                val mechThud = sin(TWO_PI * 255.0 * t) * exp(-t * 75.0) * 0.35
                val latchPing = sin(TWO_PI * 1680.0 * t) * secondClickEnv * 0.28
                value += highPass * clickEnv * 0.32 + mechThud + latchPing
            }

            // Phase 2: Bright brass cash-register bell ("-CHING!")
            if (t >= bellStartSec) {
                val bt = t - bellStartSec
                val attack = (bt / 0.0025).coerceIn(0.0, 1.0)
                val mainDecay = exp(-bt * 6.8)
                val highDecay = exp(-bt * 11.5)

                // Shimmering bell partials with slight metallic beating
                val f1 = sin(TWO_PI * 2093.0 * bt) * 0.36
                val f1Detune = sin(TWO_PI * 2103.5 * bt) * 0.14
                val f2 = sin(TWO_PI * 2637.0 * bt) * 0.22
                val f3 = sin(TWO_PI * 3135.96 * bt) * 0.20

                value += attack * mainDecay * (f1 + f1Detune + f2 + f3) +
                    attack * highDecay * (sin(TWO_PI * 4186.01 * bt) * 0.16 + sin(TWO_PI * 5274.0 * bt) * 0.11)
            }

            // Subtle secondary coin-clink sparkle at 110ms
            if (t >= 0.110) {
                val ct = t - 0.110
                val coinEnv = (ct / 0.002).coerceIn(0.0, 1.0) * exp(-ct * 22.0)
                value += coinEnv * (sin(TWO_PI * 3520.0 * ct) * 0.12 + sin(TWO_PI * 4698.6 * ct) * 0.08)
            }

            // Gentle end fade-out to prevent any click
            val endFade = if (i > totalSamples - 400) (totalSamples - i) / 400.0 else 1.0
            val clamped = (value * endFade * 0.92).coerceIn(-0.98, 0.98)
            samples[i] = (clamped * Short.MAX_VALUE).roundToInt().toShort()
        }
        return samples
    }

    /**
     * Synthesizes a 460ms unmistakable descending negative failure sound ("buh-buhhh")
     * using rich warm buzzer harmonics stepping down from D4 (293Hz) to a falling A3->E3 (220Hz->165Hz).
     */
    internal fun buildNegativeFailurePcm(): ShortArray {
        val durationSec = 0.46
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val samples = ShortArray(totalSamples)

        var phase2 = 0.0

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var value = 0.0

            // Note 1 (0..150ms): Short flat negative buzz at 293.66 Hz (D4)
            if (t < 0.150) {
                val attack = (t / 0.006).coerceIn(0.0, 1.0)
                val release = ((0.150 - t) / 0.022).coerceIn(0.0, 1.0)
                val env = attack * release
                val p = TWO_PI * 293.66 * t
                val wave = sin(p) * 0.52 +
                    sin(2.0 * p) * 0.28 +
                    sin(3.0 * p) * 0.18 +
                    sin(4.0 * p) * 0.10
                value = env * wave * 0.78
            }

            // Note 2 (180..455ms): Longer descending failure drop (220 Hz -> 162 Hz)
            if (t in 0.180..0.455) {
                val nt = t - 0.180
                val progress = (nt / 0.275).coerceIn(0.0, 1.0)
                val freq = 220.0 - (58.0 * progress)
                phase2 += TWO_PI * freq / SAMPLE_RATE
                val attack = (nt / 0.008).coerceIn(0.0, 1.0)
                val release = ((0.275 - nt) / 0.055).coerceIn(0.0, 1.0)
                val decay = exp(-nt * 2.1)
                val env = attack * release * decay
                val wave = sin(phase2) * 0.50 +
                    sin(2.0 * phase2) * 0.30 +
                    sin(3.0 * phase2) * 0.20 +
                    sin(4.0 * phase2) * 0.12
                value = env * wave * 0.85
            }

            val clamped = value.coerceIn(-0.98, 0.98)
            samples[i] = (clamped * Short.MAX_VALUE).roundToInt().toShort()
        }
        return samples
    }
}
