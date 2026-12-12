package com.gwix.r30.camera

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.SoundPool
import android.util.Log
import com.gwix.r30.R

/**
 * Suara jepretan foto. Utama: SoundPool (tanpa jeda). Cadangan: MediaPlayer, dipakai jika SoundPool
 * belum siap atau gagal memutar. Memakai aliran media (USAGE_MEDIA) sehingga ikut volume media.
 */
class ShutterSound(context: Context) {
    private val appContext = context.applicationContext
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
    private val pool: SoundPool
    private val soundId: Int

    @Volatile
    private var ready = false

    init {
        pool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(attributes).build()
        pool.setOnLoadCompleteListener { _, _, status ->
            if (status == 0) ready = true else Log.w(TAG, "SoundPool gagal memuat suara, status=$status")
        }
        soundId = pool.load(appContext, R.raw.shutter, 1)
    }

    fun play() {
        val stream = if (ready) pool.play(soundId, 1f, 1f, 1, 0, 1f) else 0
        if (stream == 0) playFallback()
    }

    private fun playFallback() {
        try {
            val player = MediaPlayer.create(appContext, R.raw.shutter, attributes, AudioManager.AUDIO_SESSION_ID_GENERATE)
            if (player == null) {
                Log.w(TAG, "MediaPlayer gagal dibuat")
                return
            }
            player.setVolume(1f, 1f)
            player.setOnCompletionListener { it.release() }
            player.setOnErrorListener { mp, _, _ ->
                mp.release()
                true
            }
            player.start()
        } catch (error: Throwable) {
            Log.w(TAG, "Suara jepretan gagal diputar", error)
        }
    }

    fun release() {
        ready = false
        pool.release()
    }

    private companion object {
        const val TAG = "GwixShutter"
    }
}
