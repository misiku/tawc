package me.phie.tawc.install

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Distros that must not start guest processes right now — today only
 * while [DistroExporter] snapshots one. Process-wide and in-memory: if
 * the app dies mid-export the mark goes with it, which is correct
 * because export never changes the distro.
 *
 * Enforced in one spot, [TawcrootMethod]'s per-spawn prepare step,
 * which every tawcroot spawn surface (broker RUNINSIDE, terminal tabs,
 * launcher, remote access, Run command, install steps) goes through.
 * Export is tawcroot-only, so no other method needs the check.
 */
object DistroBusy {
    private val busy = ConcurrentHashMap<String, String>()
    private val bypass = ThreadLocal<Boolean>()

    /** Mark [id] busy with a human-readable [reason]. False if it already was. */
    fun mark(id: String, reason: String = "busy"): Boolean = busy.putIfAbsent(id, reason) == null

    fun clear(id: String) {
        busy.remove(id)
    }

    fun isBusy(id: String): Boolean = busy.containsKey(id)

    /** Throw if [id] is busy, unless this thread is inside [bypassing]. */
    fun check(id: String) {
        if (bypass.get() == true) return
        val reason = busy[id] ?: return
        throw IOException("distro '$id' is $reason; try again when it finishes")
    }

    /** Run [block] with the busy check disabled on this thread — the
     *  exporter's own link-store recovery spawn. */
    fun <T> bypassing(block: () -> T): T {
        bypass.set(true)
        try {
            return block()
        } finally {
            bypass.remove()
        }
    }
}
