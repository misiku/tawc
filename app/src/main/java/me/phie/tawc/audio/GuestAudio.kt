package me.phie.tawc.audio

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.Settings
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.install.DistroBusy
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.session.Reason
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Owns the per-distro guest audio server: one PulseAudio process per
 * READY install, exposing a `module-pipe-sink` at
 * `/usr/share/tawc/audio-out-<id>` and a private Pulse socket under
 * `/tmp/tawc-runtime`.
 *
 * A pulseaudio process is its own rootfs session (proot's
 * `--kill-on-exit` and tawcroot's `-s` make backgrounding it from a
 * terminal shell unsafe), and its lifetime is pinned by
 * [Reason.Audio]. Starting is idempotent and asynchronous; callers are
 * on the terminal/launcher hot path.
 */
internal object GuestAudio {
    private const val TAG = "tawc-audio"
    private const val SOCKET_DIR = "/tmp/tawc-runtime"
    private const val PULSE_SOCKET = "$SOCKET_DIR/pulse/native"

    private data class Session(
        val process: Process,
        val endpoint: File,
        val pidFile: File,
    )

    private val lock = Any()
    private val sessions = ConcurrentHashMap<String, Session>()
    private val starting = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Fire-and-forget start from a guest spawn / terminal open. */
    fun ensureStartedAsync(context: Context, method: InstallationMethod, rootfs: String) {
        if (!Settings.audioOutput) return
        val id = try {
            InstallationStore(context).idForRootfs(rootfs)
        } catch (_: Exception) {
            null
        } ?: return
        if (starting.contains(id) || sessions.containsKey(id)) return
        thread(name = "tawc-audio-start", isDaemon = true) {
            try {
                start(context, method, rootfs, withBridge = true)
                // Keep the spawning thread alive for the daemon's
                // lifetime. Android's process reaper/cleanup ties the
                // child to the spawning thread; returning here gets the
                // guest SIGKILLed a few milliseconds after exec.
                sessions[id]?.process?.waitFor()
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Log.w(TAG, "audio start failed: ${t.message}")
            }
        }
    }

    /** Blocking start used by the debug broker and tests. */
    fun startNow(
        context: Context,
        id: String,
        withBridge: Boolean = true,
        scriptOverride: String? = null,
    ): String {
        val app = context.applicationContext
        val store = InstallationStore(app)
        val inst = store.load(id) ?: return "error=missing_install"
        val method = InstallationMethod.forKey(app, inst.method) ?: return "error=method_disabled"
        if (inst.state != Installation.State.READY) return "error=not_ready"
        // Keep the spawning thread alive for the daemon's lifetime; see
        // ensureStartedAsync. This action returns while it waits.
        thread(name = "tawc-audio-start-now", isDaemon = true) {
            try {
                start(app, method, store.rootfsDir(id).absolutePath, withBridge, scriptOverride)
                sessions[id]?.process?.waitFor()
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Log.w(TAG, "audio start failed: ${t.message}")
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val s = sessions[id]
            if (s != null && alive(s.process)) return status(id)
            Thread.sleep(50)
        }
        return status(id)
    }

    fun stop(id: String) {
        val session = synchronized(lock) { sessions[id] } ?: return
        // The supervisor writes its process-group id (field 5 of
        // /proc/$$/stat) to the endpoint's .pid file before exec; a
        // negative kill takes PulseAudio and the tawcroot/proot leader
        // down together. The Process object itself doesn't expose a pid
        // on Android.
        val pid = readPid(session.pidFile)
        if (pid > 0) {
            try {
                Os.kill(-pid, OsConstants.SIGTERM)
            } catch (_: Exception) {
                session.process.destroy()
            }
            if (!session.process.waitFor(2, TimeUnit.SECONDS)) {
                try {
                    Os.kill(-pid, OsConstants.SIGKILL)
                } catch (_: Exception) {
                }
                session.process.destroy()
            }
        } else {
            session.process.destroy()
        }
        cleanup(id, session.process)
    }

    fun stopAll() {
        for (id in sessions.keys.toList()) stop(id)
    }

    fun status(id: String? = null): String {
        val ids = if (id == null) {
            (sessions.keys + AudioBridge.ids()).toSortedSet().toList()
        } else {
            listOf(id)
        }
        if (ids.isEmpty()) return "audio=none"
        return ids.joinToString("\n") { key ->
            val s = sessions[key]
            val bridge = AudioBridge.snapshot(key).firstOrNull() ?: "id=$key state=no_bridge"
            if (s == null) {
                "guest=$key alive=false pid=-1 endpoint=- $bridge"
            } else {
                "guest=$key alive=${alive(s.process)} " +
                    "pid=${readPid(s.pidFile)} " +
                    "endpoint=${s.endpoint.absolutePath} $bridge"
            }
        }
    }

    fun installed(rootfs: File): Boolean = File(rootfs, "usr/bin/pulseaudio").exists()

    private fun start(
        context: Context,
        method: InstallationMethod,
        rootfs: String,
        withBridge: Boolean,
        scriptOverride: String? = null,
    ) {
        if (!Settings.audioOutput) return
        val app = context.applicationContext
        // Matching UserRootfsSession: the native activation holder must
        // exist before a rootfs child is spawned from this thread.
        CompositorService.ensureActivation(app)
        val store = InstallationStore(app)
        val id = store.idForRootfs(rootfs) ?: return
        val inst = store.load(id) ?: return
        if (inst.state != Installation.State.READY) return
        if (!method.isAvailable(app)) return
        try {
            DistroBusy.check(id)
        } catch (_: Exception) {
            return
        }
        if (!installed(File(rootfs))) {
            Log.i(TAG, "[$id] pulseaudio is not installed; run the audio setup action")
            return
        }
        synchronized(lock) {
            if (sessions.containsKey(id) || starting.contains(id)) return
            starting.add(id)
            try {
            val endpoint = AppPaths.from(app).audioOut(id)
            val pidFile = File(endpoint.absolutePath + ".pid")
            if (!FifoEndpoint.isFifo(endpoint)) FifoEndpoint.delete(endpoint)
            FifoEndpoint.delete(pidFile)
            val process = try {
                val script = scriptOverride ?: supervisorScript(id)
                Log.i(TAG, "[$id] starting PulseAudio")
                me.phie.tawc.install.UserRootfsSession.startInside(
                    app,
                    method,
                    rootfs,
                    script,
                    graphics = null,
                    label = "audio $id",
                    reason = Reason.Audio(id),
                )
            } catch (t: Throwable) {
                AudioBridge.remove(id)
                FifoEndpoint.delete(endpoint)
                FifoEndpoint.delete(pidFile)
                throw t
            }
            val session = Session(process, endpoint, pidFile)
            sessions[id] = session
            thread(name = "tawc-audio-wait-$id", isDaemon = true) {
                try {
                    process.waitFor()
                } catch (_: InterruptedException) {
                } finally {
                    val code = runCatching { process.exitValue() }.getOrNull()
                    val guestLog = runCatching {
                        File(rootfs, "tmp/tawc-audio.log").takeIf { it.exists() }
                            ?.readText()?.takeLast(800)
                    }.getOrNull()
                    Log.i(TAG, "[$id] pulseaudio exited code=$code log=$guestLog")
                    cleanup(id, process)
                }
            }
            Log.i(TAG, "[$id] pulseaudio started")
            if (withBridge) {
                // Let module-pipe-sink create the FIFO, then open that
                // inode. Opening before the daemon is a race: the module
                // may unlink/recreate the endpoint and leave the reader
                // polling an orphaned inode.
                val deadline = SystemClock.elapsedRealtime() + 2_000
                while (SystemClock.elapsedRealtime() < deadline && !endpoint.exists()) {
                    Thread.sleep(20)
                }
                if (endpoint.exists()) {
                    AudioBridge.add(app, id, endpoint)
                } else {
                    Log.w(TAG, "[$id] pulseaudio did not create ${endpoint.name}")
                }
            }
            } finally {
                starting.remove(id)
            }
        }
    }

    private fun cleanup(id: String, process: Process) {
        val session = synchronized(lock) {
            val current = sessions[id]
            if (current?.process === process) sessions.remove(id) else null
        } ?: return
        AudioBridge.remove(id)
        FifoEndpoint.delete(session.endpoint)
        FifoEndpoint.delete(session.pidFile)
        Log.i(TAG, "[$id] pulseaudio stopped")
    }

    private fun alive(process: Process): Boolean = try {
        process.isAlive
    } catch (_: Exception) {
        false
    }

    private fun readPid(file: File): Int {
        return try {
            file.readText().trim().toIntOrNull() ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun supervisorScript(id: String): String = """
        export XDG_RUNTIME_DIR=/tmp
        export PULSE_SERVER=unix:$PULSE_SOCKET
        mkdir -p $SOCKET_DIR/pulse
        chmod 700 $SOCKET_DIR
        rm -f $PULSE_SOCKET
        : >/tmp/tawc-audio.log
        read _ _ _ _ pgid _ < /proc/${'$'}${'$'}/stat
        echo ${'$'}pgid > /usr/share/tawc/audio-out-$id.pid
        exec pulseaudio -n --daemonize=no --exit-idle-time=-1 --log-target=stderr \
          -L "module-native-protocol-unix socket=$PULSE_SOCKET auth-anonymous=1" \
          -L "module-pipe-sink file=/usr/share/tawc/audio-out-$id format=s16le rate=48000 channels=2 use_system_clock_for_timing=yes" \
          >>/tmp/tawc-audio.log 2>&1
    """.trimIndent()
}