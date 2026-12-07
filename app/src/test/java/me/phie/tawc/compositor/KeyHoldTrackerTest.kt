package me.phie.tawc.compositor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyHoldTrackerTest {
    private val calls = mutableListOf<String>()
    private val tracker = KeyHoldTracker<String> { keycode, pressed ->
        calls += "$keycode${if (pressed) "+" else "-"}"
    }

    @Test
    fun pressSendsModifiersThenKeyOnce() {
        assertTrue(tracker.press("up", 103, listOf(29, 56)))
        assertEquals(listOf("29+", "56+", "103+"), calls)
        assertTrue(tracker.isHeld("up"))

        // A duplicate down (e.g. a second pointer on the same button) is
        // a no-op and must not consume another set of modifiers.
        assertFalse(tracker.press("up", 103, listOf(29)))
        assertEquals(listOf("29+", "56+", "103+"), calls)
    }

    @Test
    fun releaseSendsKeyThenModifiersReversedOnce() {
        tracker.press("up", 103, listOf(29, 56))
        calls.clear()

        assertTrue(tracker.release("up"))
        assertEquals(listOf("103-", "56-", "29-"), calls)
        assertFalse(tracker.isHeld("up"))

        assertFalse(tracker.release("up"))
        assertEquals(listOf("103-", "56-", "29-"), calls)
    }

    @Test
    fun releaseAllReleasesEverythingOnce() {
        tracker.press("up", 103, emptyList())
        tracker.press("left", 105, listOf(29))
        calls.clear()

        assertEquals(listOf("up", "left"), tracker.releaseAll())
        assertEquals(listOf("103-", "105-", "29-"), calls)
        assertTrue(tracker.releaseAll().isEmpty())
        assertEquals(listOf("103-", "105-", "29-"), calls)
    }

    @Test
    fun keysAreIndependent() {
        tracker.press("up", 103, emptyList())
        tracker.press("left", 105, emptyList())
        calls.clear()

        assertTrue(tracker.release("up"))
        assertEquals(listOf("103-"), calls)
        assertTrue(tracker.isHeld("left"))
    }
}