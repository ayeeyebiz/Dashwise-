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
import kotlin.math.tanh

/**
 * Plays unmistakable, high-clarity audio alerts for incoming offers and automated actions
 * while preventing repetitive triggers for the same offer:
 * - Auto Accept: 44.1 kHz mechanical cash-register "KA-CHICK — CHINGGG!" (drawer slam +
 *   inharmonic brass register bell + coin clinks)
 * - Auto Decline: 44.1 kHz game-show negative failure buzzer ("ERR — ERRRRR!" harsh
 *   dissonant sawtooth buzzer stepping down)
 * - Monitoring alerts: positive chime (80+) / warning tone (<60)
 *
 * Uses USAGE_MEDIA so alerts play reliably over phone speakers and car Bluetooth without
 * being suppressed by Android notification throttling, on a dedicated background audio thread.
 */
class OfferSoundAlertManager {

    companion object {
        private const val SAMPLE_RATE = 44_100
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
                        toneGenerator = ToneGenerator(AudioManager.STREAM_MUSIC, volumeInt)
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
     * Plays a crisp mechanical cash-register "KA-CHICK — CHINGGG!" sound when Auto Accept executes.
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
     * Plays an unmistakable game-show negative failure buzzer ("ERR — ERRRRR!") when Auto Decline executes.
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
                                .setUsage(AudioAttributes.USAGE_MEDIA)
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

                    if (track.state != AudioTrack.STATE_INITIALIZED) {
                        track.release()
                        return@runCatching
                    }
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
     * Synthesizes a 920ms classic mechanical cash-register "KA-CHICK — CHINGGG!" waveform @ 44.1 kHz:
     * - 0..52ms ("KA-"): cash-drawer spring release thud + crisp metallic gear click
     * - 55..125ms ("-CHICK"): sliding steel drawer stop + latch snap
     * - 130..920ms ("CHINGGG!"): sharp hammer strike + true inharmonic brass register bell partials
     *   (1.0 : 2.0 : 2.756 : 4.07) with metallic beating + 3 staggered coin-clink sparkles.
     */
    internal fun buildCashRegisterPcm(): ShortArray {
        val durationSec = 0.92
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val samples = ShortArray(totalSamples)
        var rngState = 0x5EED1234L

        fun nextNoise(): Double {
            rngState = (rngState * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return ((rngState.toDouble() / 0xFFFFFFFFL.toDouble()) * 2.0) - 1.0
        }

        val bellStartSec = 0.130
        var prevNoise1 = 0.0
        var prevNoise2 = 0.0

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            val rawNoise = nextNoise()
            val hpNoise = rawNoise - 0.85 * prevNoise1
            val bpNoise = hpNoise - 0.45 * prevNoise2
            prevNoise2 = prevNoise1
            prevNoise1 = rawNoise

            var value = 0.0

            // Phase 1A (0..52ms): Mechanical key press & spring latch ("KA-")
            if (t < 0.052) {
                val clickEnv = exp(-t * 95.0)
                val springThud = sin(TWO_PI * (165.0 - 55.0 * (t / 0.052)) * t) * exp(-t * 70.0) * 0.48
                val metallicSnap = sin(TWO_PI * 3150.0 * t) * exp(-t * 140.0) * 0.28
                value += bpNoise * clickEnv * 0.58 + springThud + metallicSnap
            }

            // Phase 1B (55..125ms): Cash drawer sliding open & latching ("-CHICK")
            if (t in 0.055..0.125) {
                val dt = t - 0.055
                val latchEnv = (dt / 0.002).coerceIn(0.0, 1.0) * exp(-dt * 52.0)
                val drawerThump = sin(TWO_PI * 125.0 * dt) * exp(-dt * 65.0) * 0.42
                val railClack = sin(TWO_PI * 2420.0 * dt) * exp(-dt * 110.0) * 0.24
                val ratchet = bpNoise * latchEnv * 0.62
                value += drawerThump + railClack + ratchet
            }

            // Phase 2 (130..920ms): Authentic inharmonic brass cash-register bell ("CHINGGG!")
            if (t >= bellStartSec) {
                val bt = t - bellStartSec
                val attack = (bt / 0.0012).coerceIn(0.0, 1.0)

                // Sharp brass hammer impact transient at 130ms
                if (bt < 0.018) {
                    val strikeEnv = exp(-bt * 240.0)
                    value += (bpNoise * 0.55 + sin(TWO_PI * 7600.0 * bt) * 0.35) * strikeEnv
                }

                // True inharmonic brass bell modes (ratios 1.0, 2.0, 2.756, 4.07) with metallic beating
                val f0 = 2349.32 // D7 classic brass cash-register bell pitch
                val mode1 = (sin(TWO_PI * f0 * bt) * 0.42 + sin(TWO_PI * (f0 + 8.5) * bt) * 0.22) * exp(-bt * 4.1)
                val mode2 = (sin(TWO_PI * (f0 * 2.0) * bt) * 0.26 + sin(TWO_PI * (f0 * 2.0 + 13.0) * bt) * 0.14) * exp(-bt * 5.8)
                val mode3 = sin(TWO_PI * (f0 * 2.756) * bt) * 0.22 * exp(-bt * 8.2)
                val mode4 = sin(TWO_PI * (f0 * 4.07) * bt) * 0.15 * exp(-bt * 12.5)
                val warmBody = sin(TWO_PI * (f0 * 0.5) * bt) * 0.14 * exp(-bt * 7.5)

                value += attack * (mode1 + mode2 + mode3 + mode4 + warmBody)
            }

            // Phase 3: Subtle staggered metallic coin-jingle sparkles inside open drawer
            if (t >= 0.175) {
                val c1 = t - 0.175
                val e1 = (c1 / 0.001).coerceIn(0.0, 1.0) * exp(-c1 * 34.0)
                value += e1 * (sin(TWO_PI * 5873.0 * c1) * 0.14 + sin(TWO_PI * 8110.0 * c1) * 0.09)
            }
            if (t >= 0.245) {
                val c2 = t - 0.245
                val e2 = (c2 / 0.001).coerceIn(0.0, 1.0) * exp(-c2 * 30.0)
                value += e2 * (sin(TWO_PI * 6592.0 * c2) * 0.12 + sin(TWO_PI * 9120.0 * c2) * 0.08)
            }
            if (t >= 0.330) {
                val c3 = t - 0.330
                val e3 = (c3 / 0.001).coerceIn(0.0, 1.0) * exp(-c3 * 26.0)
                value += e3 * (sin(TWO_PI * 5274.0 * c3) * 0.10 + sin(TWO_PI * 7440.0 * c3) * 0.07)
            }

            val endFade = if (i > totalSamples - 900) (totalSamples - i) / 900.0 else 1.0
            val shaped = tanh(value * 1.15) * endFade * 0.94
            samples[i] = (shaped.coerceIn(-0.98, 0.98) * Short.MAX_VALUE).roundToInt().toShort()
        }
        return samples
    }

    /**
     * Synthesizes a 760ms unmistakable game-show negative failure buzzer ("ERR — ERRRRR!") @ 44.1 kHz:
     * - Note 1 (0..210ms): Harsh dissonant sawtooth/square buzzer (185 Hz F#3 + 196 Hz G3 rattle)
     * - Gap (210..255ms): Crisp silence for clear two-pulse negative cadence
     * - Note 2 (255..750ms): Longer descending failure buzzer (155.6 Hz -> 110 Hz paired with
     *   dissonant 164.8 Hz -> 116.5 Hz) through analog soft-clipping.
     */
    internal fun buildNegativeFailurePcm(): ShortArray {
        val durationSec = 0.76
        val totalSamples = (SAMPLE_RATE * durationSec).toInt()
        val samples = ShortArray(totalSamples)

        fun buzzerHarmonics(phase: Double): Double {
            // Rich band-limited sawtooth + square grit for an unmistakable buzzer rasp
            var acc = 0.0
            for (h in 1..9) {
                val amp = if (h % 2 == 1) 1.0 / h else 0.65 / h
                acc += sin(phase * h) * amp
            }
            return acc * 0.58
        }

        var p1a = 0.0
        var p1b = 0.0
        var p2a = 0.0
        var p2b = 0.0

        for (i in 0 until totalSamples) {
            val t = i.toDouble() / SAMPLE_RATE
            var value = 0.0

            // Note 1 (0..210ms): Short harsh wrong-answer buzz ("ERR!")
            if (t < 0.210) {
                p1a += TWO_PI * 185.0 / SAMPLE_RATE
                p1b += TWO_PI * 196.0 / SAMPLE_RATE
                val attack = (t / 0.005).coerceIn(0.0, 1.0)
                val release = ((0.210 - t) / 0.020).coerceIn(0.0, 1.0)
                val env = attack * release
                val raw = buzzerHarmonics(p1a) * 0.62 + buzzerHarmonics(p1b) * 0.55
                value = env * tanh(raw * 2.1) * 0.88
            }

            // Note 2 (255..750ms): Longer falling negative failure buzzer ("ERRRRR!")
            if (t in 0.255..0.750) {
                val nt = t - 0.255
                val progress = (nt / 0.495).coerceIn(0.0, 1.0)
                val fA = 155.56 - (45.56 * progress)
                val fB = 164.81 - (48.27 * progress)
                p2a += TWO_PI * fA / SAMPLE_RATE
                p2b += TWO_PI * fB / SAMPLE_RATE
                val attack = (nt / 0.006).coerceIn(0.0, 1.0)
                val release = ((0.495 - nt) / 0.070).coerceIn(0.0, 1.0)
                val decay = exp(-nt * 1.15)
                val env = attack * release * decay
                val raw = buzzerHarmonics(p2a) * 0.64 + buzzerHarmonics(p2b) * 0.56
                value = env * tanh(raw * 2.2) * 0.92
            }

            samples[i] = (value.coerceIn(-0.98, 0.98) * Short.MAX_VALUE).roundToInt().toShort()
        }
        return samples
    }
}
