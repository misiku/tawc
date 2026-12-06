package me.phie.tawc.audio

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One distro's FIFO → AudioTrack thread.
 *
 * Reads are frame-aligned (a FIFO read can split a 4-byte sample frame),
 * the track is only created when audio actually arrives, and the track
 * is released after [AudioFormat.IDLE_STOP_MS] of silence so an idle
 * session doesn't accumulate underruns. Focus loss pauses playback but
 * the reader keeps draining, which keeps PulseAudio's pipe moving.
 */
internal class PcmPlayer(
    private val context: Context,
    val distroId: String,
    private val sourceFactory: () -> PcmSource,
    private val sinkFactory: () -> PcmSink,
    private val log: (String) -> Unit,
) {
    @Volatile private var running = true
    @Volatile private var paused = false
    @Volatile private var ducked = false
    @Volatile private var track: PcmSink? = null
    @Volatile var state: String = "starting"
        private set

    val bytesRead = AtomicLong()
    val framesWritten = AtomicLong()
    val underruns = AtomicInteger()
    val droppedBytes = AtomicLong()
    @Volatile private var backlogBytes = -1
    private val started = AtomicBoolean()
    private val focusListener: (Int) -> Unit = { change -> onFocus(change) }

    private val thread = Thread({ run() }, "tawc-audio-$distroId").apply { isDaemon = true }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        thread.start()
    }

    fun stop() {
        running = false
        track?.let { releaseTrack(it) }
        thread.join(1_500)
    }

    fun snapshot(): String =
        "id=$distroId state=$state bytes=${bytesRead.get()} " +
            "frames=${framesWritten.get()} underruns=${underruns.get()} " +
            "paused=$paused queued_ms=${AudioFormat.msForBytes(backlogBytes)} " +
            "dropped=${droppedBytes.get()}"

    private fun run() {
        // The reader must beat UI/GC work; a delayed read lets the
        // 64 KiB pipe fill and makes the guest drop or stall.
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
        } catch (_: Exception) {
        }
        val source = try {
            sourceFactory()
        } catch (e: Exception) {
            if (running) log("audio source failed: ${e.message}")
            state = "unavailable"
            return
        }
        val buf = ByteArray(AudioFormat.READ_CHUNK_BYTES + AudioFormat.BYTES_PER_FRAME)
        var carry = 0
        var lastAudio = SystemClock.elapsedRealtime()
        try {
            while (running) {
                // A trim needs a frame-aligned stream; with a carried
                // partial frame, wait for the next read to complete it.
                if (carry == 0) {
                    val dropped = source.trim(
                        AudioFormat.BACKLOG_HIGH_BYTES,
                        AudioFormat.BACKLOG_TARGET_BYTES,
                    )
                    if (dropped > 0) droppedBytes.addAndGet(dropped.toLong())
                }
                val n = source.read(buf, carry)
                backlogBytes = source.backlogBytes()
                if (n < 0) break
                if (n == 0) {
                    maybeIdle(lastAudio)
                    continue
                }
                val whole = AudioFormat.wholeFrameBytes(n, carry)
                if (whole > 0) {
                    bytesRead.addAndGet(whole.toLong())
                    // The pipe sink renders silence continuously, even
                    // with no client. Don't start or feed AudioTrack for
                    // it: that would hold audio focus forever and keep
                    // the track busy.
                    if (isSilent(buf, whole)) {
                        maybeIdle(lastAudio)
                    } else {
                        lastAudio = SystemClock.elapsedRealtime()
                        deliver(buf, whole)
                    }
                    val leftover = carry + n - whole
                    if (leftover > 0) {
                        System.arraycopy(buf, whole, buf, 0, leftover)
                    }
                    carry = leftover
                } else {
                    carry += n
                }
            }
        } finally {
            track?.let { releaseTrack(it) }
            track = null
            try {
                source.close()
            } catch (_: Exception) {
            }
            AudioFocusController.release(focusListener)
            state = "stopped"
        }
    }

    private fun deliver(buf: ByteArray, length: Int) {
        if (paused) return
        var sink = track
        if (sink == null) {
            sink = try {
                sinkFactory().also {
                    track = it
                    it.setVolume(if (ducked) AudioFormat.DUCK_VOLUME else 1f)
                    it.play()
                    state = "playing"
                }
            } catch (e: Exception) {
                log("AudioTrack create failed: ${e.message}")
                state = "error"
                return
            }
            AudioFocusController.acquire(context, focusListener)
        }
        val written = try {
            sink.write(buf, 0, length)
        } catch (e: Exception) {
            log("AudioTrack write failed: ${e.message}")
            -1
        }
        if (written < 0) {
            releaseTrack(sink)
            track = null
            state = "error"
            return
        }
        framesWritten.addAndGet((written / AudioFormat.BYTES_PER_FRAME).toLong())
        underruns.set(sink.underrunCount)
    }

    /** Release the track once only silence has arrived for a while. */
    private fun maybeIdle(lastAudio: Long) {
        val sink = track ?: return
        if (SystemClock.elapsedRealtime() - lastAudio <= AudioFormat.IDLE_STOP_MS) return
        releaseTrack(sink)
        track = null
        AudioFocusController.release(focusListener)
        state = "idle"
    }

    private fun isSilent(buf: ByteArray, length: Int): Boolean {
        for (i in 0 until length) {
            if (buf[i].toInt() != 0) return false
        }
        return true
    }

    private fun onFocus(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                paused = false
                ducked = false
                track?.setVolume(1f)
                track?.play()
                if (track != null) state = "playing"
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                ducked = true
                track?.setVolume(AudioFormat.DUCK_VOLUME)
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                paused = true
                track?.pause()
                if (track != null) state = "paused"
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                paused = true
                track?.pause()
                if (track != null) state = "paused"
            }
        }
    }

    private fun releaseTrack(sink: PcmSink) {
        try {
            sink.release()
        } catch (_: Exception) {
        }
    }
}