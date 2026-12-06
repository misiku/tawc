package me.phie.tawc.audio

/**
 * The one PCM contract between the rootfs and Android. PulseAudio's
 * `module-pipe-sink` writes this format into the per-distro FIFO; the
 * Android bridge reads the same bytes. Keep these values in sync with
 * the `-L module-pipe-sink format=… rate=… channels=…` arguments in
 * [GuestAudio].
 */
internal object AudioFormat {
    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2
    const val BYTES_PER_SAMPLE = 2
    const val BYTES_PER_FRAME = CHANNELS * BYTES_PER_SAMPLE

    /** One `read(2)` worth of audio. */
    const val READ_CHUNK_BYTES = 4 * 1024

    /** Stop driving AudioTrack after this much silence. */
    const val IDLE_STOP_MS = 2_000L

    /** poll(2) slice; bounds how long a stop waits for the reader. */
    const val POLL_TIMEOUT_MS = 500

    /** AudioTrack's stream buffer. Small enough to keep A/V latency
     *  low; the FIFO queue below absorbs stalls instead. */
    const val TRACK_BUFFER_MS = 150

    /**
     * FIFO backlog bounds. The pipe is enlarged so a scheduler stall
     * cannot make PulseAudio drop audio, but whatever it queues during
     * a stall would otherwise stay queued forever: the producer writes
     * at system-clock speed and the consumer drains at AudioTrack speed,
     * so the backlog never shrinks. Above [BACKLOG_HIGH_MS] the reader
     * skips the oldest audio down to [BACKLOG_TARGET_MS], trading one
     * discontinuity for permanent A/V desync.
     */
    const val BACKLOG_HIGH_MS = 250L
    const val BACKLOG_TARGET_MS = 80L

    val BACKLOG_HIGH_BYTES: Int = bytesForMs(BACKLOG_HIGH_MS)
    val BACKLOG_TARGET_BYTES: Int = bytesForMs(BACKLOG_TARGET_MS)

    fun bytesForMs(ms: Long): Int =
        (SAMPLE_RATE.toLong() * BYTES_PER_FRAME * ms / 1000L).toInt()

    fun msForBytes(bytes: Int): Long =
        if (bytes <= 0) 0L else bytes.toLong() * 1000L / (SAMPLE_RATE.toLong() * BYTES_PER_FRAME)

    /** Volume while another app has audio focus with ducking. */
    const val DUCK_VOLUME = 0.2f

    /**
     * Bytes from the front of the combined `carry + available` buffer
     * that form whole frames. FIFO reads are arbitrary byte counts, so a
     * read can split a frame; the leftover is prepended to the next
     * read. Returns 0 when the combined data is shorter than one frame.
     * The caller writes this many bytes starting at the buffer's carry
     * offset (this includes the carried bytes).
     */
    fun wholeFrameBytes(available: Int, carry: Int): Int {
        if (available <= 0 && carry <= 0) return 0
        val total = available + carry
        return (total / BYTES_PER_FRAME) * BYTES_PER_FRAME
    }
}