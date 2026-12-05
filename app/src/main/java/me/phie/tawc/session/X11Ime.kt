package me.phie.tawc.session

import android.content.Context
import android.os.Build
import android.util.Log
import me.phie.tawc.Settings
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationMethod
import me.phie.tawc.install.InstallationStore
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Runs fcitx5 plus `tawc-ime-bridge` in the rootfs, on demand.
 *
 * The compositor asks for this the first time a hardware key arrives while
 * an X11 window has focus. The bridge owns an fcitx5 D-Bus input context
 * (see `ime-bridge/tawc-ime-bridge.c`); hardware keys flow TAWC -> bridge
 * -> fcitx and committed text comes back for XTEST injection. Starting
 * lazily keeps fcitx (and its X11 candidate window) out of Wayland-only
 * sessions and avoids starting it before Xwayland exists.
 */
internal object X11Ime {
    private const val TAG = "tawc-ime"
    private const val HELPER = "/usr/local/bin/tawc-ime-bridge"

    private val current = AtomicReference<Process?>(null)
    private var starting = false

    /**
     * tawcroot sets PR_SET_PDEATHSIG=SIGKILL for its parent *thread*; a
     * process spawned from a short-lived worker dies the instant that
     * thread returns. Spawn from this long-lived thread instead.
     */
    private val spawner = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "tawc-x11-ime-spawner").apply { isDaemon = true }
    }
    private var appContext: Context? = null

    private val CONFIG = """
        [Behavior]
        ActiveByDefault=True
        ShareInputState=All
    """.trimIndent() + "\n"

    /** Start fcitx5 + the bridge if they are not already running. */
    @Synchronized
    fun ensureRunning(context: Context) {
        appContext = context.applicationContext
        val running = current.get()
        if (starting || (running != null && running.isAlive)) return

        val store = InstallationStore(context.applicationContext)
        val (id, rootfs) = pickRootfs(store) ?: run {
            Log.i(TAG, "no READY install; X11 physical-keyboard IME off")
            return
        }
        val inst = store.load(id) ?: return
        val method = InstallationMethod.forKey(context.applicationContext, inst.method) ?: return
        deployHelper(context.applicationContext, rootfs)
        if (!File(rootfs, HELPER.trimStart('/')).canExecute()) {
            Log.w(TAG, "$HELPER missing in '$id'; X11 physical-keyboard IME off")
            return
        }
        seedUserConfig(rootfs)

        val command =
            "exec dbus-run-session -- sh -c " +
                "'fcitx5 >/tmp/fcitx-bridge.log 2>&1 & " +
                "exec $HELPER --socket tawc-ime --display x11::0' " +
                ">>/tmp/ime-start.log 2>&1"
        starting = true
        spawner.execute {
            starting = false
            val process = try {
                method.startInside(rootfs.absolutePath, command, null)
            } catch (t: Throwable) {
                Log.w(TAG, "starting fcitx5 + bridge in '$id' failed", t)
                return@execute
            }
            thread(name = "tawc-x11-ime-out", isDaemon = true) {
                runCatching {
                    process.inputStream.bufferedReader().forEachLine { Log.i(TAG, "out: $it") }
                }
            }
            thread(name = "tawc-x11-ime-err", isDaemon = true) {
                runCatching {
                    process.errorStream.bufferedReader().forEachLine { Log.i(TAG, "err: $it") }
                }
            }
            val entry = process
            current.set(entry)
            Log.i(TAG, "started X11 IME bridge in '$id'")
            thread(name = "tawc-x11-ime-wait", isDaemon = true) {
                val code = runCatching { process.waitFor() }.getOrDefault(-1)
                if (current.compareAndSet(entry, null)) {
                    Log.i(TAG, "X11 IME bridge exited ($code)")
                }
            }
        }
    }

    /** Stop the bridge (compositor gone, Xwayland disabled, ...). */
    @Synchronized
    fun stop() {
        val process = current.getAndSet(null) ?: return
        runCatching { process.destroy() }
        Log.i(TAG, "stopped X11 IME bridge")
    }

    /**
     * Copy the per-ABI helper asset into the rootfs (the APK asset is the
     * build output of scripts/build-ime-bridge.sh). Re-deployed when its
     * size differs, which covers helper updates across app upgrades.
     */
    private fun deployHelper(context: Context, rootfs: File) {
        val abi = when (Build.SUPPORTED_ABIS.firstOrNull()) {
            "arm64-v8a" -> "aarch64"
            "x86_64" -> "x86_64"
            else -> return
        }
        val bytes = runCatching {
            context.assets.open("ime/$abi/tawc-ime-bridge").use { it.readBytes() }
        }.getOrNull() ?: run {
            Log.w(TAG, "IME helper asset ime/$abi/tawc-ime-bridge missing")
            return
        }
        val target = File(rootfs, HELPER.trimStart('/'))
        if (target.exists() && target.length() == bytes.size.toLong()) {
            target.setExecutable(true)
            return
        }
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeBytes(bytes)
            tmp.setExecutable(true)
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
            target.setExecutable(true)
        }.onFailure { Log.w(TAG, "deploying $HELPER failed: $it") }
    }

    private fun pickRootfs(store: InstallationStore): Pair<String, File>? {
        val ready = store.list().filter { it.state == Installation.State.READY }
        val open = Settings.openDistroId
        val id = ready.firstOrNull { it.id == open }?.id ?: ready.firstOrNull()?.id ?: return null
        return id to store.rootfsDir(id)
    }

    /**
     * Let fcitx create its own profile: which engine (if any) the user
     * wants is their choice, and keyboard-us is a fine default. Only the
     * activation behavior is seeded, so an engine the user adds is active
     * without a Ctrl+Space chord (Android owns that chord on hardware
     * keyboards). Only first-run files are written; a user's own fcitx
     * config is never overwritten.
     */
    private fun seedUserConfig(rootfs: File) {
        val dir = File(rootfs, "root/.config/fcitx5")
        val config = File(dir, "config")
        if (!config.exists()) {
            runCatching {
                dir.mkdirs()
                config.writeText(CONFIG)
            }.onFailure { Log.w(TAG, "seeding fcitx config failed: $it") }
        }
    }
}
