package me.phie.tawc.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import java.util.concurrent.CopyOnWriteArraySet

/**
 * One audio-focus request shared by every per-distro player. Media
 * playback is the only use; focus loss pauses the readers (they keep
 * draining and discarding so the guest's pipe is never back-pressured),
 * ducking lowers the volume.
 */
internal object AudioFocusController {
    private val lock = Any()
    private val listeners = CopyOnWriteArraySet<(Int) -> Unit>()
    private var manager: AudioManager? = null
    private var request: AudioFocusRequest? = null

    /** Returns true when the app now holds (or has asked for) focus. */
    fun acquire(context: Context, listener: (Int) -> Unit): Boolean {
        synchronized(lock) {
            listeners.add(listener)
            if (request != null) return true
            val am = context.applicationContext.getSystemService(AudioManager::class.java)
                ?: return false
            manager = am
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { change ->
                    for (l in listeners) l(change)
                }
                .build()
            request = req
            // A failed request (eg. an active call) must not stop us
            // from trying: Android simply won't send GAIN later, and
            // the reader keeps draining. The common path is GRANTED.
            am.requestAudioFocus(req)
            return true
        }
    }

    fun release(listener: (Int) -> Unit) {
        synchronized(lock) {
            listeners.remove(listener)
            if (listeners.isNotEmpty()) return
            request?.let { manager?.abandonAudioFocusRequest(it) }
            request = null
            manager = null
        }
    }
}