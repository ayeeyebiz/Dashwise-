package com.example.dashwise.capture

import android.media.AudioManager
import android.media.ToneGenerator
import com.example.dashwise.model.DashWiseSettings

/**
 * Plays distinct, short audio alerts for high-quality vs poor offers while preventing
 * repetitive sound triggers for the same offer fingerprint.
 */
class OfferSoundAlertManager {
    private var lastAlertedFingerprint: String? = null

    fun reset() {
        lastAlertedFingerprint = null
    }

    fun playForOffer(
        fingerprint: String,
        smartRating: Int,
        settings: DashWiseSettings
    ): Boolean {
        if (lastAlertedFingerprint == fingerprint) return false

        val volumeInt = (settings.soundVolume.coerceIn(0f, 1f) * 100).toInt()
        if (volumeInt <= 0) return false

        val toneType = when {
            smartRating >= 80 && settings.offerSoundsEnabled -> ToneGenerator.TONE_PROP_ACK
            smartRating < 60 && settings.warningSoundsEnabled -> ToneGenerator.TONE_PROP_NACK
            else -> return false
        }

        lastAlertedFingerprint = fingerprint
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, volumeInt)
            tg.startTone(toneType, 180)
        }
        return true
    }
}
