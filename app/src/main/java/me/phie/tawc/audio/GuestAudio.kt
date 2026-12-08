package me.phie.tawc.audio

import android.content.Context
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.AppPaths
import me.phie.tawc.Settings
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.install.ChrootMethod
import me.phie.tawc.install.DistroBusy
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.install.Sh
import me.phie.tawc.install.Su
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
        /** The daemon runs in the su domain (chroot): signal it via su. */
        val chroot: Boolean,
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
                // chroot's su wrapper detaches and exits immediately,
                // so there is nothing to wait for.
                sessions[id]?.takeIf { !it.chroot }?.process?.waitFor()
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
                sessions[id]?.takeIf { !it.chroot }?.process?.waitFor()
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                Log.w(TAG, "audio start failed: ${t.message}")
            }
        }
        val deadline = SystemClock.elapsedRealtime() + 8_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val s = sessions[id]
            if (s != null && alive(s)) return status(id)
            Thread.sleep(50)
        }
        return status(id)
    }

    fun stop(id: String) {
        val session = synchronized(lock) { sessions[id] } ?: return
        // The supervisor writes "$$ pgid" (field 5 of /proc/$$/stat) to
        // the endpoint's .pid file before exec, so `$$` is the
        // PulseAudio pid. The Process object itself doesn't expose a pid
        // on Android.
        val daemon = readPid(session.pidFile)
        if (daemon != null) {
            // Only a guest that created its own session (tawcroot/proot
            // setsid) may be signalled as a group. chroot deliberately
            // has no setsid, so its shell inherits the app's process
            // group — on Android that is zygote's group, shared with
            // system_server, systemui and every app; `kill -- -pgid`
            // there would SIGTERM the whole system. Signal that daemon's
            // own pid instead.
            val group = daemon.pgid == daemon.pid
            // chroot's daemon runs in the su domain; untrusted_app
            // cannot signal it (avc: denied { signal }), so go through
            // su like TerminalCapableMethod.signalPty does.
            val sent = if (session.chroot) {
                signalDaemon(daemon.pid, "TERM", group)
            } else {
                try {
                    Os.kill(if (group) -daemon.pid else daemon.pid, OsConstants.SIGTERM)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            if (!sent) session.process.destroy()
            if (!session.process.waitFor(2, TimeUnit.SECONDS)) {
                if (session.chroot) {
                    signalDaemon(daemon.pid, "KILL", group)
                } else {
                    try {
                        Os.kill(if (group) -daemon.pid else daemon.pid, OsConstants.SIGKILL)
                    } catch (_: Exception) {
                    }
                }
                session.process.destroy()
            }
        } else {
            session.process.destroy()
        }
        cleanup(id, session.process)
    }

    /**
     * Kill the guest daemon (or its own process group when [group]) via
     * su, because it lives in the su domain. [group] must only be true
     * for a pgid the daemon created itself: Android app processes all
     * share zygote's process group, so a group kill of an inherited
     * pgid takes down system_server and the rest of the system.
     */
    private fun signalDaemon(pid: Int, signal: String, group: Boolean): Boolean {
        if (pid <= 1) return false
        val target = if (group) "-$pid" else "$pid"
        val fallback = if (group) " || /system/bin/kill -$signal $pid 2>/dev/null" else ""
        return try {
            Su.run("/system/bin/kill -$signal -- $target 2>/dev/null$fallback").ok
        } catch (_: Throwable) {
            false
        }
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
                "guest=$key alive=${alive(s)} " +
                    "pid=${readPid(s.pidFile)?.pid ?: -1} " +
                    "endpoint=${s.endpoint.absolutePath} $bridge"
            }
        }
    }

    fun installed(rootfs: File): Boolean = File(rootfs, "usr/bin/pulseaudio").exists()

    /** Live FIFO for [id] (chroot uses a per-start name), if any. */
    fun endpoint(id: String): File? = synchronized(lock) { sessions[id]?.endpoint }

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
            val fixedEndpoint = AppPaths.from(app).audioOut(id)
            val chroot = method.key == ChrootMethod.KEY
            // chroot's daemon runs in the su domain, so a FIFO it
            // creates lacks the app's MCS categories and the app process
            // cannot open it. Use a per-start endpoint that the app
            // creates first; the daemon (which can open app-labelled
            // files) reuses that inode.
            val endpoint = if (chroot) {
                File(
                    fixedEndpoint.parentFile,
                    "audio-out-$id-${java.lang.Long.toHexString(System.nanoTime())}",
                )
            } else {
                fixedEndpoint
            }
            val pidFile = File(fixedEndpoint.absolutePath + ".pid")
            if (!FifoEndpoint.isFifo(endpoint)) FifoEndpoint.delete(endpoint)
            if (chroot) FifoEndpoint.ensure(endpoint)
            FifoEndpoint.delete(pidFile)
            val guestFifo = "/usr/share/tawc/${endpoint.name}"
            val process = try {
                val script = scriptOverride ?: supervisorScript(id, guestFifo)
                val command = if (chroot) {
                    chrootSupervisorCommand(rootfs, id, script, guestFifo)
                } else {
                    script
                }
                Log.i(TAG, "[$id] starting PulseAudio")
                me.phie.tawc.install.UserRootfsSession.startInside(
                    app,
                    method,
                    rootfs,
                    command,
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
            val session = Session(process, endpoint, pidFile, chroot)
            sessions[id] = session
            // chroot's su wrapper exits as soon as the command is
            // detached; that is not the daemon exiting. The session
            // stays until stop() (or the next start's orphan sweep).
            if (!chroot) {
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

    /** chroot's su wrapper exits by design; use the daemon's files. */
    private fun alive(session: Session): Boolean =
        if (session.chroot) session.pidFile.exists() || session.endpoint.exists()
        else alive(session.process)

    private data class DaemonPid(val pid: Int, val pgid: Int)

    /**
     * Parse the supervisor's "<pid> <pgid>". A legacy single-number file
     * named only the process group; without the pid there is no way to
     * tell a private guest session from the shared Android app group, so
     * it is treated as unreadable (callers fall back to killing the
     * spawned process only).
     */
    private fun readPid(file: File): DaemonPid? = try {
        val parts = file.readText().trim().split(Regex("\\s+"))
        val pid = if (parts.size == 2) parts[0].toIntOrNull() else null
        val pgid = if (parts.size == 2) parts[1].toIntOrNull() else null
        if (pid != null && pgid != null && pid > 1 && pgid > 1) DaemonPid(pid, pgid) else null
    } catch (_: Exception) {
        null
    }

    /**
     * chroot guests run as uid 0. PulseAudio as root cannot access the
     * app-owned HOME (it exits with "Home directory not accessible"),
     * and its 0700 runtime dir would be unreachable for the app-uid
     * Chromium the launcher now drops to. Materialise the script and
     * run it as the app uid, mirroring tawcroot/proot. The root-side
     * prelude hands the runtime dir back and clears a stale root-owned
     * pulse dir; the DBus `bus`/`dbus-1` entries are left alone.
     */
    private fun chrootSupervisorCommand(
        rootfs: String,
        id: String,
        script: String,
        guestFifo: String,
    ): String {
        val uid = android.os.Process.myUid()
        val name = "tawc-audio-supervisor-$id.sh"
        File(rootfs, "tmp/$name").writeText(script)
        val fifoQ = Sh.quote(guestFifo)
        // The app pre-created guestFifo (app MCS categories); drop only
        // stale FIFOs from earlier starts. chown/rm run as root because
        // old daemons' files are in the su domain and the app cannot
        // unlink them.
        return "chown $uid:$uid /tmp/tawc-runtime 2>/dev/null || true; " +
            "rm -rf /tmp/tawc-runtime/pulse; " +
            "rm -f /usr/share/tawc/audio-out-$id /usr/share/tawc/audio-out-$id.pid; " +
            "for f in /usr/share/tawc/audio-out-$id-*; do " +
            "[ \"\$f\" = $fifoQ ] || rm -f \"\$f\"; done; " +
            "exec setpriv --reuid=$uid --regid=$uid --clear-groups -- " +
            "/bin/sh /tmp/$name"
    }

    private fun supervisorScript(id: String, fifo: String): String = """
        export XDG_RUNTIME_DIR=/tmp
        export PULSE_SERVER=unix:$PULSE_SOCKET
        # su detaches the daemon, so an app restart or a previous start
        # can leave an orphaned pulseaudio. Stop this distro's previous
        # daemons before binding the socket. Runs as the app uid (the
        # same uid as the daemons), which can signal them.
        for p in /proc/[0-9]*; do
          [ "${'$'}(cat "${'$'}p/comm" 2>/dev/null)" = pulseaudio ] || continue
          grep -q -- "audio-out-$id" "${'$'}p/cmdline" 2>/dev/null && \
            kill "${'$'}{p##*/}" 2>/dev/null
        done
        mkdir -p $SOCKET_DIR/pulse
        chmod 700 $SOCKET_DIR
        rm -f $PULSE_SOCKET
        : >/tmp/tawc-audio.log
        read _ _ _ _ pgid _ < /proc/${'$'}${'$'}/stat
        echo "${'$'}${'$'} ${'$'}pgid" > /usr/share/tawc/audio-out-$id.pid
        exec pulseaudio -n --daemonize=no --exit-idle-time=-1 --log-target=stderr \
          -L "module-native-protocol-unix socket=$PULSE_SOCKET auth-anonymous=1" \
          -L "module-pipe-sink file=$fifo format=s16le rate=48000 channels=2 use_system_clock_for_timing=yes" \
          >>/tmp/tawc-audio.log 2>&1
    """.trimIndent()
}