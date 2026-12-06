package me.phie.tawc.compositor

import android.view.KeyEvent

/**
 * One-shot modifier state shared by the input toolbar and the Android IME.
 *
 * The toolbar's CTRL/ALT/SHIFT buttons toggle entries here. The next input —
 * a toolbar key, a key event the system IME sends through
 * [TawcInputConnection] (Backspace, Enter, arrows, Tab), or the first
 * character the IME commits/composes — takes the active modifiers, clears
 * them, and delivers them around the key. A committed character is converted
 * into a real key event by [TawcInputConnection] (Ctrl+C reaches the app as
 * a shortcut, not as the text `c`); any remaining characters of the same
 * commit are committed as text. That mirrors the terminal extra-keys
 * behavior, where a modifier is consumed by the next character.
 */
internal object InputModifiers {
    enum class Mod(val keycode: Int) {
        CTRL(KeyEvent.KEYCODE_CTRL_LEFT),
        ALT(KeyEvent.KEYCODE_ALT_LEFT),
        SHIFT(KeyEvent.KEYCODE_SHIFT_LEFT),
    }

    private val active = LinkedHashSet<Mod>()
    private val listeners = mutableListOf<() -> Unit>()

    @Synchronized
    fun isActive(mod: Mod): Boolean = mod in active

    /** Read-only snapshot of the active modifiers, without consuming them. */
    @Synchronized
    fun snapshot(): List<Mod> = active.toList()

    fun toggle(mod: Mod) {
        synchronized(this) { if (!active.add(mod)) active.remove(mod) }
        notifyChanged()
    }

    /** Take the active modifiers and clear them (one-shot, terminal-style). */
    fun consume(): List<Mod> {
        val taken = synchronized(this) {
            if (active.isEmpty()) return emptyList()
            val copy = active.toList()
            active.clear()
            copy
        }
        notifyChanged()
        return taken
    }

    fun clear() {
        val hadAny = synchronized(this) {
            val any = active.isNotEmpty()
            active.clear()
            any
        }
        if (hadAny) notifyChanged()
    }

    fun addListener(listener: () -> Unit) {
        synchronized(this) { listeners += listener }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(this) { listeners -= listener }
    }

    /** Notify listeners after a state change (safe to call from any thread). */
    fun notifyChanged() {
        val snapshot = synchronized(this) { listeners.toList() }
        snapshot.forEach { it() }
    }
}

/**
 * Send one key with [mods] held around it. Uses the same native key-state
 * path as [TawcInputConnection]'s modified shortcuts so the compositor's
 * XKB state (and therefore the client's modifiers event) reflects them.
 */
internal fun sendKeyWithModifiers(keycode: Int, mods: List<InputModifiers.Mod>) {
    mods.forEach { NativeBridge.nativeSendKeyState(it.keycode, true) }
    NativeBridge.nativeSendKeyEvent(keycode)
    mods.asReversed().forEach { NativeBridge.nativeSendKeyState(it.keycode, false) }
}