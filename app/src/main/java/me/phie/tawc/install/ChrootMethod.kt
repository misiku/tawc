package me.phie.tawc.install

import android.content.Context
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.AppPaths
import me.phie.tawc.Settings
import java.io.File
import java.io.IOException

/**
 * Real-chroot implementation of [InstallationMethod]: bind mounts plus
 * `chroot(2)`, all under Magisk's `su`. The bind-mount script generator
 * lives in [ChrootMounter]; this object just routes interface calls
 * there.
 *
 * Sole consumer of [Su.run] in the install package — keeping the
 * `requiresRoot=true` quarantine here makes the rest of the install
 * pipeline method-agnostic (and in particular keeps [ProotMethod] from
 * accidentally inheriting root assumptions).
 */
class ChrootMethod(context: Context) : InstallationMethod, TerminalCapableMethod {
    private val appContext = context.applicationContext
    private val appPaths = AppPaths.from(context)
    private val store = InstallationStore(context)

    override val key: String = KEY
    override val displayName: String = "chroot (root)"
    override val requiresRoot: Boolean = true

    override fun isAvailable(context: Context): Boolean = Su.rootAvailable()

    override fun runOutside(
        script: String,
        onLine: ((String) -> Unit)?,
    ): MethodResult {
        val r = Su.run(script, onLine = onLine)
        return MethodResult(r.exitCode, r.output)
    }

    /**
     * Start a chroot subprocess running [command] inside [rootfs] under
     * `su`. The bind-mount + chroot setup script is piped to su via
     * stdin; the subsequent in-rootfs bash inherits that stdin pipe,
     * but by the time bash takes over we've already written everything
     * we want and the shell has consumed it (the `exec chroot` line
     * replaces the shell, leaving any further stdin bytes for bash).
     *
     * `su` already runs the command in its own session (it calls
     * `setsid()` before exec'ing it), which upholds the rootfs-session
     * invariant (notes/rootfs-sessions.md). We deliberately do not add
     * another `setsid`: that forks and detaches the guest from the
     * spawned `su` process, which breaks the launcher's pid/session
     * matching (notes/launcher.md "Session id").
     */
    override fun startInside(rootfs: String, command: String?, graphics: GraphicsBackend?): Process {
        // Same gate as tawcroot/proot: a conversion (which chowns and
        // rewrites the tree) must not race a new guest. chroot guests are
        // root-owned, so DistroBusy is the only in-process check that
        // works here.
        val libhybrisDir = prepareSpawn(rootfs)
        LinkerConfig.install(rootfs)
        // Magisk's su inherits the calling process's mount namespace,
        // so we wrap with `unshare -m` so any leaked binds go away when
        // the script exits. (See [Su.run]'s docstring for context.)
        val proc = ProcessBuilder(listOf("su", "-c", "exec unshare -m -- /system/bin/sh"))
            .start()
        // Per-distro ando socket dir (notes/ando.md), bind-mounted only
        // when ando is enabled; test-mode override honored.
        val andoHostDir = store.andoHostDir(rootfs)
        val externalBinds = spawnBinds(rootfs)
        val script = buildString {
            appendLine("set -eu")
            appendLine(
                ChrootMounter.mountScript(
                    rootfs, appPaths.shareDir.absolutePath, andoHostDir, externalBinds,
                    libhybrisDir = libhybrisDir,
                )
            )
            // Quote rootfs and (if present) the user command into the
            // script. Both go through Sh.quote so paths with quotes
            // can't break out. The in-rootfs bash starts under
            // `/usr/bin/env -i KEY=VAL …` so nothing the host (or
            // Magisk's su) leaks through — the bash sees exactly
            // [RootfsEnv]'s map, with PATH/locale further refined by
            // the distro's /etc/profile.
            val rootfsQ = Sh.quote(rootfs)
            val envArgvQ = RootfsEnv.envArgv(RootfsEnv.Method.CHROOT, graphics ?: Settings.graphicsBackend)
                .joinToString(" ") { Sh.quote(it) }
            if (command != null) {
                val cmdQ = Sh.quote(command)
                appendLine("exec chroot $rootfsQ $envArgvQ /bin/bash -lc $cmdQ")
            } else {
                appendLine("exec chroot $rootfsQ $envArgvQ /bin/bash -l")
            }
        }
        // Write+flush; intentionally don't close (exec replaces the
        // shell so further stdin bytes flow into the in-rootfs bash).
        val w = proc.outputStream.bufferedWriter()
        w.write(script); w.write("\n"); w.flush()
        return proc
    }

    /**
     * Interactive terminal. The pty pair is owned by the app (termux
     * JNI); its child is `su`, which enters a private mount namespace,
     * runs the chroot bind-mount script, and execs the distro shell.
     *
     * No `setsid` here: forkpty already made the child a session leader
     * with the pty as its controlling terminal, and the in-rootfs shell
     * needs that for job control. The mount script goes through a file,
     * not stdin — stdin is the pty, so pre-feeding the script there
     * would echo it and the shell would consume it as user input.
     */
    override fun ptyShellExec(
        rootfs: String,
        graphics: GraphicsBackend?,
        command: String?,
    ): TerminalCapableMethod.PtyExec {
        val libhybrisDir = prepareSpawn(rootfs)
        LinkerConfig.install(rootfs)
        val andoHostDir = store.andoHostDir(rootfs)
        val externalBinds = spawnBinds(rootfs)
        val rootfsQ = Sh.quote(rootfs)
        val envArgvQ = RootfsEnv.envArgv(
            RootfsEnv.Method.CHROOT,
            graphics ?: Settings.graphicsBackend,
        ).joinToString(" ") { Sh.quote(it) }
        val execLine = if (command != null) {
            "exec chroot $rootfsQ $envArgvQ /bin/bash -lc ${Sh.quote(command)}"
        } else {
            "exec chroot $rootfsQ $envArgvQ /bin/bash -l"
        }
        val script = buildString {
            appendLine("set -eu")
            appendLine(
                ChrootMounter.mountScript(
                    rootfs, appPaths.shareDir.absolutePath, andoHostDir, externalBinds,
                    libhybrisDir = libhybrisDir,
                ),
            )
            appendLine(execLine)
        }
        val scriptFile = File.createTempFile("chroot-pty-", ".sh", appPaths.cacheDir)
        scriptFile.writeText(script)
        return TerminalCapableMethod.PtyExec(
            argv = listOf(
                "/system/bin/su",
                "-c",
                "exec /system/bin/unshare -m -- /system/bin/sh " +
                    Sh.quote(scriptFile.absolutePath),
            ),
            hostEnv = listOf("PATH=/system/bin:/system/xbin:/product/bin"),
            cwd = rootfs,
        )
    }

    /**
     * Shared spawn prep: reject a conversion race, then repair/verify
     * the TAWC files under the slot's id lock. A first spawn after an
     * install (or a refresh interrupted by a force-stop) must not
     * launch a guest whose `/usr/lib/hybris` is partial — libhybris
     * would abort with "library … not found" and the shell would look
     * healthy. Returns the host libhybris dir for the mount-script
     * preflight (null when this ABI ships no asset).
     */
    private fun prepareSpawn(rootfs: String): String? {
        val id = store.idForRootfs(rootfs) ?: return libhybrisHostDir()
        DistroBusy.check(id)
        TawcInstaller.ensureCurrent(appContext, store, id) { Log.i(TAG, it) }
        return libhybrisHostDir()
    }

    private fun libhybrisHostDir(): String? =
        File(appPaths.filesDir, "libhybris").takeIf { it.isDirectory }?.absolutePath

    /**
     * Load, fail-closed-validate, and chroot-compatibility-check the
     * install's external binds. Shared by [startInside] and
     * [ptyShellExec]; the terminal's pty script calls the same
     * [ChrootMounter.mountScript], so every chroot entry sees the same
     * mount set.
     */
    private fun spawnBinds(rootfs: String): List<ExternalBind> {
        val binds = ExternalBind.forSpawn(store, rootfs)
        ChrootMounter.externalBindConflict(binds)?.let { throw IOException(it) }
        ChrootMounter.guestPathProblem(File(rootfs), binds)?.let { throw IOException(it) }
        ChrootMounter.hostBindProblem(File(rootfs), binds)?.let { throw IOException(it) }
        return binds
    }

    override fun signalPty(pid: Int, signal: Int) {
        if (pid <= 0) return
        val name = when (signal) {
            OsConstants.SIGHUP -> "HUP"
            OsConstants.SIGTERM -> "TERM"
            OsConstants.SIGKILL -> "KILL"
            else -> signal.toString()
        }
        // The pty child is `su` (root) and the chroot shell under it is
        // root too; the app cannot signal either. forkpty made the child
        // a session leader and the entry script does not setsid, so
        // -pid addresses the whole pty process group. Fall back to the
        // bare pid if the group kill is refused.
        Thread {
            Su.run(
                "/system/bin/kill -$name -- -$pid 2>/dev/null || " +
                    "/system/bin/kill -$name $pid 2>/dev/null",
            )
        }.start()
    }

    /** Delegates to [Archive.extractAsRoot] (the historical path). */
    override fun extractBootstrap(
        tarball: File,
        rootfs: String,
        format: BootstrapFormat,
        stripPrefix: String?,
        tempFifo: File,
        onLine: (String) -> Unit,
    ) {
        Archive.extractAsRoot(
            tarball = tarball,
            destDir = rootfs,
            tempFifo = tempFifo,
            stripPrefix = stripPrefix,
            onLine = onLine,
        )
    }

    companion object {
        const val KEY = "chroot"
        private const val TAG = "tawc-install"
    }
}
