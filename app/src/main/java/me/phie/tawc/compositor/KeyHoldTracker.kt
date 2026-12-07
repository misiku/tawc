package me.phie.tawc.compositor

/**
 * Owns the press/release bookkeeping for the on-screen keys that can be
 * held (the Combo pad). Each token (its button) may be pressed once and
 * released once: modifiers go down before the key, and up after it in
 * reverse order, so the guest sees a real physical-keyboard chord for the
 * whole hold.
 *
 * The [send] callback receives raw `nativeSendKeyState` calls; the
 * tracker is Android-free so the ordering and duplicate guards are
 * unit-testable.
 */
internal class KeyHoldTracker<T>(private val send: (keycode: Int, pressed: Boolean) -> Unit) {
    private class Held(val keycode: Int, val modifiers: List<Int>)

    private val held = LinkedHashMap<T, Held>()

    fun isHeld(token: T): Boolean = held.containsKey(token)

    /** Returns false when the token was already held (duplicate down). */
    fun press(token: T, keycode: Int, modifierKeycodes: List<Int>): Boolean {
        if (held.containsKey(token)) return false
        held[token] = Held(keycode, modifierKeycodes)
        modifierKeycodes.forEach { send(it, true) }
        send(keycode, true)
        return true
    }

    /** Returns false when the token was not held (duplicate up/cancel). */
    fun release(token: T): Boolean {
        val entry = held.remove(token) ?: return false
        send(entry.keycode, false)
        entry.modifiers.asReversed().forEach { send(it, false) }
        return true
    }

    /** Release every held token; returns them so the caller can reset
     *  its pressed visuals. */
    fun releaseAll(): List<T> {
        val tokens = held.keys.toList()
        tokens.forEach { release(it) }
        return tokens
    }
}