package me.phie.tawc.audio

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** Blocking-ish PCM input for one distro's audio endpoint. */
internal interface PcmSource : Closeable {
    /**
     * Read into `buf` starting at [offset]. Returns the byte count, 0
     * on a poll timeout, or -1 after [close].
     */
    fun read(buf: ByteArray, offset: Int): Int

    /** Bytes queued ahead of the reader, or -1 when unknown. */
    fun backlogBytes(): Int = -1

    /**
     * Skip the oldest queued audio when the backlog exceeds
     * [highBytes], bringing it down to [targetBytes] (both
     * frame-aligned). Returns the number of bytes dropped.
     */
    fun trim(highBytes: Int, targetBytes: Int): Int = 0
}

/**
 * The host side of `/usr/share/tawc/audio-out-<id>`.
 *
 * Opened `O_RDWR` (via [ParcelFileDescriptor.MODE_READ_WRITE]): the
 * reader owns a writer reference too, so a not-yet-started or restarted
 * PulseAudio endpoint does not turn the fd into a permanent EOF/HUP.
 * `poll` waits for data and lets [close] stop the reader promptly.
 */
internal class FifoPcmSource(
    private val path: File,
    private val log: (String) -> Unit,
) : PcmSource {
    private var pfd: ParcelFileDescriptor? = null
    private var probe: FileInputStream? = null
    private var closed = false
    private val discard = ByteArray(DISCARD_CHUNK_BYTES)

    init {
        val deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS
        while (!path.exists() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25)
        }
        if (!path.exists()) throw IOException("audio endpoint not created: $path")
        pfd = try {
            ParcelFileDescriptor.open(path, ParcelFileDescriptor.MODE_READ_WRITE)
        } catch (e: Exception) {
            throw IOException("cannot open audio endpoint $path: $e", e)
        }
        // A separate fd on the same FIFO; FIONREAD (via
        // FileInputStream.available) reports the queued byte count.
        probe = try {
            FileInputStream(Os.dup(pfd!!.fileDescriptor))
        } catch (_: Exception) {
            null
        }
        // The default pipe is 64 KiB (~85 ms of stereo s16). One stalled
        // read then makes the guest's pipe sink drop audio. Grow the pipe
        // to the kernel limit (1 MiB by default; EPERM just leaves it).
        // trim() brings the backlog back down, so the extra room costs
        // latency only after a stall, not for the whole session. Without
        // a probe there is no way to trim, so keep the small pipe and
        // its bounded latency.
        if (probe != null) try {
            val size = Os.fcntlInt(pfd!!.fileDescriptor, F_SETPIPE_SZ, PIPE_SIZE)
            if (size < PIPE_SIZE) log("audio pipe size $size < $PIPE_SIZE")
        } catch (_: Exception) {
        }
    }

    override fun backlogBytes(): Int {
        val stream = probe ?: return -1
        return try {
            stream.available()
        } catch (_: Exception) {
            -1
        }
    }

    override fun trim(highBytes: Int, targetBytes: Int): Int {
        if (closed) return 0
        val fd = pfd ?: return 0
        val stream = probe ?: return 0
        val queued = try {
            stream.available()
        } catch (_: Exception) {
            return 0
        }
        if (queued <= highBytes) return 0
        // Whole frames only: a partial frame would swap the channels.
        var excess = queued - targetBytes
        excess -= excess % AudioFormat.BYTES_PER_FRAME
        var dropped = 0
        while (excess >= AudioFormat.BYTES_PER_FRAME) {
            val got = try {
                Os.read(fd.fileDescriptor, discard, 0, minOf(excess, discard.size))
            } catch (_: Exception) {
                -1
            }
            if (got <= 0) break
            dropped += got
            excess -= got
        }
        if (dropped > 0) log("audio skipped ${AudioFormat.msForBytes(dropped)} ms of backlog")
        return dropped
    }

    override fun read(buf: ByteArray, offset: Int): Int {
        if (closed) return -1
        val fd = pfd ?: return -1
        return try {
            val pollFds = arrayOf(StructPollfd().apply {
                this.fd = fd.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            val n = Os.poll(pollFds, AudioFormat.POLL_TIMEOUT_MS)
            if (n <= 0) return 0
            val revents = pollFds[0].revents.toInt()
            if (revents and OsConstants.POLLIN == 0) {
                if (revents and (OsConstants.POLLHUP or OsConstants.POLLERR or OsConstants.POLLNVAL) != 0) {
                    Thread.sleep(100)
                }
                return 0
            }
            val got = Os.read(fd.fileDescriptor, buf, offset, buf.size - offset)
            if (got < 0) 0 else got
        } catch (e: ErrnoException) {
            when (e.errno) {
                OsConstants.EAGAIN -> 0
                OsConstants.EBADF, OsConstants.EINVAL -> -1
                else -> {
                    log("audio read failed: $e")
                    -1
                }
            }
        } catch (e: InterruptedException) {
            -1
        } catch (e: Exception) {
            if (!closed) log("audio read failed: $e")
            -1
        }
    }

    override fun close() {
        closed = true
        val oldProbe = probe
        probe = null
        try {
            oldProbe?.close()
        } catch (_: Exception) {
        }
        val old = pfd
        pfd = null
        try {
            old?.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val OPEN_TIMEOUT_MS = 5_000L
        private const val F_SETPIPE_SZ = 1031
        private const val PIPE_SIZE = 1 shl 20
        private const val DISCARD_CHUNK_BYTES = 4 * 1024
    }
}