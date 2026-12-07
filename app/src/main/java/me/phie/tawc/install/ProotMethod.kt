package me.phie.tawc.install

import android.content.Context
import android.system.Os
import me.phie.tawc.AppPaths
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.Settings
import java.io.File

/**
 * Rootless implementation of [InstallationMethod] using the vendored
 * `proot` binary (built by `scripts/build-proot.sh`, shipped in the APK
 * via `jniLibs/<abi>/libproot.so`).
 *
 * Unlike [ChrootMethod], proot is a userspace ptrace-based fake chroot
 * — it intercepts each tracee's syscalls and rewrites paths/uids in
 * user space rather than asking the kernel to do it. That removes the
 * `CAP_SYS_CHROOT` and `CAP_SYS_ADMIN` requirements at the cost of
 * per-syscall ptrace overhead. The on-disk rootfs layout is identical
 * to chroot's, just owned by the app uid instead of root — proot lies
 * about ownership when in-rootfs processes call `stat(2)`.
 *
 * Constructed per-context so we can resolve the binary path through
 * `applicationInfo.nativeLibraryDir`. We don't cache as a singleton
 * because contexts (configuration changes, alternate users) can shift
 * the path.
 */
class ProotMethod(context: Context) : InstallationMethod, PtyCapableMethod {
    private val appContext = context.applicationContext
    private val appPaths = AppPaths.from(appContext)
    private val tawcShare: String = appPaths.shareDir.absolutePath
    private val store = InstallationStore(appContext)

    /** Absolute path to the vendored proot binary on disk. */
    val prootBin: String =
        File(context.applicationInfo.nativeLibraryDir, "libproot.so").absolutePath

    /**
     * Pre-extracted loader stub. proot would otherwise write its
     * loader to `$PROOT_TMP_DIR/prooted-XXXXXX` and `execve` it from
     * there — which Android 10+ blocks for apps targeting API 29+
     * (apps cannot execve files in their own home directory; the
     * kernel raises SIGSYS via seccomp). Pointing `PROOT_LOADER` at
     * the loader we shipped in `nativeLibraryDir` (which has
     * `apk_data_file` SELinux context, where exec is allowed) skips
     * that extract-and-exec step entirely.
     */
    val prootLoader: String =
        File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so").absolutePath

    /**
     * Scratch dir proot uses for any other small temp files. Default
     * is `/tmp`, which on Android isn't writable for the app uid; we
     * point at the app's own cacheDir so it follows the app lifecycle
     * and gets cleared by Android's "clear cache" mechanism alongside
     * everything else.
     */
    private val prootTmpDir: String = File(context.cacheDir, "proot-tmp").absolutePath

    /**
     * Host-side directory bound at `/dev/shm` inside the rootfs. proot
     * passes `/dev` through unchanged from the host, where Android has
     * no `/dev/shm` and no policy that would let app uid create one;
     * Firefox's parent process uses POSIX `shm_open(3)` for its main
     * IPC shared-memory segment and `MOZ_RELEASE_ASSERT`s on success,
     * so an unbacked `/dev/shm` is a hard crash. Pointing this at
     * `filesDir` (rather than `cacheDir`) keeps Android from purging
     * the backing file under storage pressure mid-session, which would
     * SIGBUS any process holding the segment open.
     */
    private val devShmDir: String = File(context.filesDir, "proot-dev-shm").absolutePath

    override val key: String = KEY
    override val displayName: String = "proot (rootless)"
    override val requiresRoot: Boolean = false

    /**
     * proot is shipped in the APK; the only failure mode is the build
     * script not having been run before the APK was assembled. Treat a
     * missing-or-non-executable binary as `unavailable`.
     */
    override fun isAvailable(context: Context): Boolean {
        val f = File(prootBin)
        return f.exists() && f.canExecute()
    }

    /**
     * Run a host-side shell script as the app uid. No privilege
     * escalation — under proot the rootfs is app-uid-owned, so plain
     * file writes and recursive deletes against `<rootfs>/...` work
     * without any `su`. The shell is the system one (`/system/bin/sh`,
     * mksh) for parity with what `Su.run` ends up invoking; nothing
     * here needs bash.
     */
    override fun runOutside(
        script: String,
        onLine: ((String) -> Unit)?,
    ): MethodResult =
        // `set -eu` to match Su.run's contract — the chroot path
        // implicitly aborts on first failure, so callers writing
        // multi-step scripts (e.g. ArchPacmanCommon.configure) can
        // expect the same here. Don't add this to the runInside
        // path; it has its own structured exit handling that fights
        // with -e. The proot env vars are harmless when the script
        // doesn't happen to wrap proot.
        Sh.run(
            "set -eu\n$script",
            onLine,
            env = mapOf("PROOT_TMP_DIR" to prootTmpDir, "PROOT_LOADER" to prootLoader),
        )

    /**
     * Run [command] inside a proot-fake-chroot at [rootfs]. The proot
     * args mirror the canonical "Termux proot-distro" shape:
     *
     *   - `-r <rootfs>`         — chroot here (path-rewrite root).
     *   - `-0`                  — emulate uid 0 for the tracee tree.
     *   - `-b /dev`, `-b /proc`, `-b /sys` — pass kernel-managed
     *     filesystems through; proot doesn't fake these.
     *   - `-b <appData>/share:/usr/share/tawc` — exposes JUST the
     *     compositor's `share/` subdir (wayland socket, Xwayland
     *     xtmp) at /usr/share/tawc inside the rootfs. Deliberately
     *     not the whole <appData> tree.
     *   - `-b <appData>/share/xtmp/.X11-unix:/tmp/.X11-unix` —
     *     surfaces Xwayland's listening socket at the canonical X11
     *     path. Asymmetric bind (libxcb hardcodes /tmp/.X11-unix for
     *     `:N` $DISPLAY).
     *   - `--link2symlink`      — turn hardlink calls into symlink
     *     calls. Pacman occasionally hardlinks across mounts; proot
     *     can't always satisfy that on Android.
     *   - `--kill-on-exit`      — SIGKILL the descendant tree if the
     *     proot leader dies. Without this, a crashed `pacman` can
     *     leave `gpg-agent` running (same problem chroot had — see
     *     RootfsCleaner).
     *
     * The in-rootfs bash starts under `/usr/bin/env -i KEY=VAL …` so
     * nothing the host JVM, Android, or proot itself
     * (`PROOT_LOADER`/`PROOT_TMP_DIR`) leaks through — the bash sees
     * exactly [RootfsEnv]'s map. `bash -lc` still runs the distro's
     * /etc/profile + profile.d so locale and package PATH additions
     * still apply.
     */
    override fun startInside(rootfs: String, command: String?, graphics: GraphicsBackend?): Process {
        val externalBinds = ExternalBind.forSpawn(store, rootfs)
        val sysdata = prepareSpawn(rootfs, externalBinds)
        val andoHostDir = store.andoHostDir(rootfs)
        val invokeArgv = prootArgv(rootfs, andoHostDir, sysdata, externalBinds) +
            RootfsEnv.envArgv(
                RootfsEnv.Method.PROOT,
                graphics ?: Settings.graphicsBackend,
                chdir = false,
            ) +
            listOf("/bin/bash") +
            if (command != null) listOf("-lc", command) else listOf("-l")
        // We invoke proot through `/system/bin/sh -c 'exec "$0" "$@"'`
        // rather than as direct ProcessBuilder argv. Direct exec of the
        // proot binary from app context produces a silent exit-255
        // (process forks, the loader stub fails to execve_no_trans
        // through the SELinux+seccomp gauntlet); the shell-mediated path
        // works.  Passing the real argv through `"$@"` keeps every
        // argument exact without shell quoting.
        //
        // `exec` preserves the pid, and proot's own setsid(2) (vendored
        // patch) makes that pid the session id.  We deliberately do not
        // use toybox's setsid: 0.8.3-0.8.5 setpgid(0,0) first, so
        // setsid() fails and the tool forks, returning a short-lived
        // parent and breaking launch tracking (notes/rootfs-sessions.md).
        val argv = shellWrapped(invokeArgv)
        // PROOT_TMP_DIR & PROOT_LOADER via env on the host-side proot
        // process — cleared at the env -i barrier so they don't leak
        // into the in-rootfs bash. PROOT_TMP_DIR avoids /tmp (not app-
        // writable on Android); PROOT_LOADER points at our vendored
        // loader stub so proot skips the extract-to-tmp+execve dance
        // that API 29+ blocks for app data dirs.
        return ProcessBuilder(argv)
            .also {
                it.environment().clear()
                it.environment()["PROOT_TMP_DIR"] = prootTmpDir
                it.environment()["PROOT_LOADER"] = prootLoader
            }
            .start()
    }

    /**
     * Materialise proot's scratch/bind targets and fake sysdata before
     * any spawn surface.  Also refuses to run while the slot is busy
     * (conversion/export).
     *
     * proot rejects a bind whose target is missing, so every guest path
     * we bind must exist under the rootfs first.  The fake sysdata lives
     * outside the rootfs and is repaired on each spawn.
     */
    private fun prepareSpawn(
        rootfs: String,
        externalBinds: List<ExternalBind>,
    ): List<ProotSysdata.Entry> {
        store.idForRootfs(rootfs)?.let { DistroBusy.check(it) }
        LinkerConfig.install(rootfs)
        val sysdata = ProotSysdata.ensure(appContext)

        // proot rejects a bind whose target is missing, so every
        // user-configured guest mountpoint must exist on disk first.
        for (bind in externalBinds) {
            File(rootfs, bind.guestPath.removePrefix("/")).mkdirs()
        }

        File(prootTmpDir).mkdirs()
        File(devShmDir).mkdirs()
        runCatching { Os.chmod(devShmDir, 0x3FF) } // 01777, like /dev/shm
        File(rootfs, TawcrootMethod.GUEST_TAWC_SHARE_DIR.removePrefix("/")).mkdirs()
        File(rootfs, "dev/shm").mkdirs()
        for (dir in LIBHYBRIS_BIND_DIRS) {
            File(rootfs, dir.removePrefix("/")).mkdirs()
        }
        File(tawcShare).mkdirs()
        File("$tawcShare/xtmp/.X11-unix").mkdirs()

        val andoHostDir = store.andoHostDir(rootfs)
        if (andoHostDir != null) {
            File(rootfs, TawcrootMethod.GUEST_ANDO_DIR.removePrefix("/")).mkdirs()
        }
        return sysdata
    }

    /** `/system/bin/sh -c 'exec "$0" "$@"' <argv…>`; see [startInside]. */
    private fun shellWrapped(argv: List<String>): List<String> =
        listOf("/system/bin/sh", "-c", "exec \"\$0\" \"\$@\"") + argv

    private fun hostEnv(): List<String> = listOf(
        "PROOT_TMP_DIR=$prootTmpDir",
        "PROOT_LOADER=$prootLoader",
        "TMPDIR=$prootTmpDir",
    )

    /**
     * The proot spawn envelope used by the in-app terminal and remote
     * access: proot argv plus the guest env, with the caller appending
     * `TERM`/requested vars and the shell.  The outer `/system/bin/sh`
     * keeps the final proot exec on the allowed shell-mediated path.
     */
    override fun spawnEnvelope(rootfs: String, graphics: GraphicsBackend?): PtyCapableMethod.SpawnEnvelope {
        val externalBinds = ExternalBind.forSpawn(store, rootfs)
        val sysdata = prepareSpawn(rootfs, externalBinds)
        val andoHostDir = store.andoHostDir(rootfs)
        val argv = prootArgv(rootfs, andoHostDir, sysdata, externalBinds) +
            RootfsEnv.envArgv(
                RootfsEnv.Method.PROOT,
                graphics ?: Settings.graphicsBackend,
                chdir = false,
            )
        return PtyCapableMethod.SpawnEnvelope(
            argv = shellWrapped(argv),
            shell = RootShell.resolve(File(rootfs)),
            hostEnv = hostEnv(),
            cwd = rootfs,
            commandShell = RootShell.command(File(rootfs)),
        )
    }

    /** Interactive pty shell / `-lc` command, same shape as tawcroot's. */
    override fun ptyShellExec(
        rootfs: String,
        graphics: GraphicsBackend?,
        command: String?,
    ): TerminalCapableMethod.PtyExec {
        val env = spawnEnvelope(rootfs, graphics)
        val argv = buildList {
            addAll(env.argv)
            add("TERM=xterm-256color")
            add("COLORTERM=truecolor")
            if (command != null) {
                add(env.commandShell)
                add("-lc"); add(command)
            } else {
                add(env.shell)
                add("-l")
            }
        }
        return TerminalCapableMethod.PtyExec(argv, env.hostEnv, env.cwd)
    }

    /**
     * Extract the bootstrap in pure Kotlin via [ProotArchiveExtractor].
     * Toybox `tar` (the only tar we have for the chroot path) honours
     * recorded directory modes immediately — and the Arch bootstrap
     * ships `/etc/ca-certificates/extracted/cadir/` with mode 0500. As
     * uid 0 (chroot path) we ignore DAC and write inside anyway; as
     * the app uid (proot path) the next file inside that dir EPERMs.
     * Toybox has no `--no-same-permissions`, so the cleanest fix is
     * doing the extract ourselves — defer dir-mode application to
     * after the children are written. Bonus: no FIFO, no shell.
     *
     * `tempFifo` is unused on this path. `format` is implicit in the
     * file extension that [ProotArchiveExtractor.openTarStream]
     * dispatches on.
     */
    override fun extractBootstrap(
        tarball: File,
        rootfs: String,
        format: BootstrapFormat,
        stripPrefix: String?,
        tempFifo: File,
        onLine: (String) -> Unit,
    ) {
        File(rootfs).mkdirs()
        ProotArchiveExtractor.extract(tarball, rootfs, stripPrefix, onLine)
    }

    // ---- internals ---------------------------------------------------

    /**
     * The standard proot argv that every in-rootfs invocation prefixes.
     * Doesn't include the user command — that's appended by
     * [startInside] separately. [andoHostDir] is
     * [InstallationStore.andoHostDir]: non-null only when ando is
     * enabled for the install owning [rootfs], read per-spawn.
     */
    private fun prootArgv(
        rootfs: String,
        andoHostDir: String?,
        sysdata: List<ProotSysdata.Entry>,
        externalBinds: List<ExternalBind>,
    ): List<String> =
        buildArgv(prootBin, rootfs, andoHostDir, sysdata, devShmDir, tawcShare, externalBinds)

    companion object {
        const val KEY = "proot"
        /**
         * Android paths bound into the proot view so libhybris can
         * dlopen bionic-side GPU libraries. Mirrors the bind set in
         * [me.phie.tawc.install.ChrootMounter.mountScript] minus the
         * ones already covered by `-b /dev` (binderfs) and the chroot-
         * only `mount --rbind` recursion of /apex sub-mounts (proot
         * passes through sub-mounts naturally because bind is path
         * rewriting, not a real mount).
         *
         * Filtered at class load to only paths that currently exist
         * on the host — proot rejects the whole argv if any bind
         * source is missing, and `/system_ext` wasn't introduced until
         * Android 11. The emulator has all of these too, so the
         * filter just guards against very old device images, not
         * against running on the emulator (where
         * libhybris itself is ABI-gated out — the libhybris asset
         * isn't shipped for x86_64).
         */
        /**
         * The proot argv every spawn prefixes.  Pure (no Android APIs)
         * so the exact flag/bind ordering is unit-testable; the caller
         * appends `RootfsEnv.envArgv` and the shell.
         *
         * Ordering matters: proot resolves overlapping guest paths by
         * the more specific (longer) bind, and a later bind overrides an
         * earlier one.  `/dev/shm`, `/dev/urandom`, fake `/proc` entries
         * and `/sys/fs/selinux` therefore follow their parent binds.
         */
        internal fun buildArgv(
            prootBin: String,
            rootfs: String,
            andoHostDir: String?,
            sysdata: List<ProotSysdata.Entry>,
            devShmDir: String,
            tawcShare: String,
            externalBinds: List<ExternalBind> = emptyList(),
        ): List<String> = buildList {
            add(prootBin)
            addAll(listOf("-r", rootfs))
            addAll(listOf("-0", "-w", if (File(rootfs, "root").isDirectory) "/root" else "/"))
            add("--kill-on-exit")
            add("--link2symlink")
            add("-L") // correct lstat sizes for symlinks
            add("--sysvipc")
            add("--kernel-release=${ProotSysdata.KERNEL_RELEASE}")

            // User-configured external binds come BEFORE the built-in
            // set: proot resolves equal guest paths by "last binding
            // wins", so emitting them first makes a built-in win a tie,
            // matching tawcroot's first-added-wins table. A more
            // specific user bind still wins by longest-prefix. `:ro`
            // is understood by the TAWC proot patch
            // (deps/proot-patches/08).
            for (bind in externalBinds) {
                val spec = if (bind.readOnly) {
                    "${bind.hostPath}:${bind.guestPath}:ro"
                } else {
                    "${bind.hostPath}:${bind.guestPath}"
                }
                addAll(listOf("-b", spec))
            }

            addAll(listOf("-b", "/dev"))
            addAll(listOf("-b", "/dev/urandom:/dev/random"))
            // Private /dev/shm; must follow `-b /dev`.
            addAll(listOf("-b", "$devShmDir:/dev/shm"))

            addAll(listOf("-b", "/proc"))
            addAll(ProotSysdata.bindArgs(sysdata.filter { it.guest.startsWith("/proc/") }))
            if (!File("/dev/fd").exists()) {
                addAll(listOf("-b", "/proc/self/fd:/dev/fd"))
            }
            for ((host, guest) in listOf(
                "/proc/self/fd/0" to "/dev/stdin",
                "/proc/self/fd/1" to "/dev/stdout",
                "/proc/self/fd/2" to "/dev/stderr",
            )) {
                if (!File(guest).exists()) addAll(listOf("-b", "$host:$guest"))
            }

            addAll(listOf("-b", "/sys"))
            addAll(ProotSysdata.bindArgs(sysdata.filter { it.guest.startsWith("/sys/") }))

            // libhybris bridges glibc-side mesa/Vulkan to the bionic GPU
            // drivers under /apex + /vendor + /system.  The bionic linker
            // config is copied by [LinkerConfig], not bound.
            for (dir in LIBHYBRIS_BIND_DIRS) addAll(listOf("-b", dir))

            // Expose only the compositor's share/ subdir, not all of
            // <appData>.  RootfsEnv points WAYLAND_DISPLAY here.
            addAll(listOf("-b", "$tawcShare:${TawcrootMethod.GUEST_TAWC_SHARE_DIR}"))
            andoHostDir?.let { addAll(listOf("-b", "$it:${TawcrootMethod.GUEST_ANDO_DIR}")) }
            addAll(listOf("-b", "$tawcShare/xtmp/.X11-unix:/tmp/.X11-unix"))
        }

        val LIBHYBRIS_BIND_DIRS: List<String> = listOf(
            "/apex",
            "/vendor",
            "/system",
            "/system_ext",
        ).filter { File(it).exists() }
    }
}
