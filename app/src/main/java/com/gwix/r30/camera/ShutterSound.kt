package com.gwix.r30.camera

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import com.gwix.r30.R

/**
 * Suara jepretan. Memakai SoundPool agar tanpa jeda, dan aliran media (USAGE_MEDIA) agar tetap
 * terdengar walau HP dalam mode senyap/getar (ikut volume media).
 */
class ShutterSound(context: Context) {
    private val pool: SoundPool
    private val soundId: Int

    @Volatile
    private var ready = false

    init {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        pool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attributes).build()
        pool.setOnLoadCompleteListener { _, _, status -> if (status == 0) ready = true }
        soundId = pool.load(context.applicationContext, R.raw.shutter, 1)
    }

    fun play() {
        if (ready) pool.play(soundId, 1f, 1f, 1, 0, 1f)
    }

    fun release() {
        ready = false
        pool.release()
    }

    companion object {
        /** Lama suara (ms); video mulai merekam setelah suara selesai agar klik tidak ikut terekam. */
        const val DURATION_MS = 480L
    }
}
