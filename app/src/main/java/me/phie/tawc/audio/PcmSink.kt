package me.phie.tawc.audio

import android.media.AudioAttributes
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioTrack

/** Android-side PCM output, behind an interface so the reader loop is
 *  testable without `AudioTrack`. */
internal interface PcmSink {
    fun write(buf: ByteArray, offset: Int, length: Int): Int
    fun play()
    fun pause()
    fun setVolume(volume: Float)
    fun release()
    val underrunCount: Int
}

internal class AudioTrackSink : PcmSink {
    private val track: AudioTrack
    @Volatile private var released = false

    init {
        val min = AudioTrack.getMinBufferSize(
            AudioFormat.SAMPLE_RATE,
            AndroidAudioFormat.CHANNEL_OUT_STEREO,
            AndroidAudioFormat.ENCODING_PCM_16BIT,
        )
        val target = AudioFormat.SAMPLE_RATE * AudioFormat.BYTES_PER_FRAME *
            AudioFormat.TRACK_BUFFER_MS / 1000
        val bufferBytes = maxOf(min, target)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AndroidAudioFormat.Builder()
                    .setEncoding(AndroidAudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AudioFormat.SAMPLE_RATE)
                    .setChannelMask(AndroidAudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(bufferBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    override fun write(buf: ByteArray, offset: Int, length: Int): Int =
        if (released) -1 else track.write(buf, offset, length, AudioTrack.WRITE_BLOCKING)

    override fun play() {
        if (!released) track.play()
    }

    override fun pause() {
        if (!released && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
            try {
                track.pause()
            } catch (_: IllegalStateException) {
            }
        }
    }

    override fun setVolume(volume: Float) {
        if (!released) track.setVolume(volume)
    }

    override fun release() {
        if (released) return
        released = true
        try {
            track.stop()
        } catch (_: IllegalStateException) {
        }
        track.release()
    }

    override val underrunCount: Int
        get() = if (released) 0 else track.underrunCount
}