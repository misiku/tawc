package me.phie.tawc.audio

import android.content.Context
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * The Android-side endpoints. One player per distro, because every
 * distro has its own PulseAudio server and FIFO; AudioFlinger mixes the
 * resulting tracks. Calls are safe from any thread.
 */
internal object AudioBridge {
    private const val TAG = "tawc-audio"
    private val players = ConcurrentHashMap<String, PcmPlayer>()

    fun add(context: Context, distroId: String, fifo: File) {
        if (players.containsKey(distroId)) return
        val player = PcmPlayer(
            context = context.applicationContext,
            distroId = distroId,
            sourceFactory = { FifoPcmSource(fifo, { line -> Log.i(TAG, "[$distroId] $line") }) },
            sinkFactory = { AudioTrackSink() },
            log = { line -> Log.i(TAG, "[$distroId] $line") },
        )
        val prior = players.putIfAbsent(distroId, player)
        if (prior == null) {
            Log.i(TAG, "[$distroId] bridge started (${fifo.absolutePath})")
            player.start()
        }
    }

    fun remove(distroId: String) {
        val player = players.remove(distroId) ?: return
        Log.i(TAG, "[$distroId] bridge stopping")
        player.stop()
    }

    fun stopAll() {
        for (id in players.keys.toList()) remove(id)
    }

    fun ids(): Set<String> = players.keys.toSet()

    fun snapshot(id: String? = null): List<String> {
        val chosen = if (id == null) players.values.toList() else listOfNotNull(players[id])
        return chosen.map { it.snapshot() }
    }
}