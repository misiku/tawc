package me.phie.tawc.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioFormatTest {
    @Test
    fun wholeFrameBytesIncludesCarry() {
        assertEquals(0, AudioFormat.wholeFrameBytes(0, 0))
        assertEquals(0, AudioFormat.wholeFrameBytes(0, 3))
        assertEquals(0, AudioFormat.wholeFrameBytes(3, 0))
        assertEquals(4, AudioFormat.wholeFrameBytes(4, 0))
        assertEquals(4, AudioFormat.wholeFrameBytes(5, 0))
        assertEquals(4, AudioFormat.wholeFrameBytes(1, 3))
        assertEquals(4, AudioFormat.wholeFrameBytes(2, 2))
        assertEquals(4, AudioFormat.wholeFrameBytes(3, 1))
        assertEquals(8, AudioFormat.wholeFrameBytes(8, 0))
        assertEquals(4, AudioFormat.wholeFrameBytes(4, 3))
    }

    @Test
    fun frameLayout() {
        assertEquals(4, AudioFormat.BYTES_PER_FRAME)
        assertEquals(48_000, AudioFormat.SAMPLE_RATE)
        assertEquals(2, AudioFormat.CHANNELS)
    }

    @Test
    fun backlogMsRoundTrips() {
        assertEquals(192_000, AudioFormat.bytesForMs(1_000))
        assertEquals(0, AudioFormat.bytesForMs(0))
        assertEquals(0L, AudioFormat.msForBytes(0))
        assertEquals(0L, AudioFormat.msForBytes(-4))
        assertEquals(250L, AudioFormat.msForBytes(AudioFormat.bytesForMs(250)))
        assertEquals(80L, AudioFormat.msForBytes(AudioFormat.bytesForMs(80)))
        assertEquals(15_360, AudioFormat.BACKLOG_TARGET_BYTES)
        assertEquals(48_000, AudioFormat.BACKLOG_HIGH_BYTES)
    }
}