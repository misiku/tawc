package me.phie.tawc.install

import android.os.Build
import java.io.File
import java.io.IOException

/**
 * Bind-mount setup / teardown for a chroot installation.
 *
 * Magisk's `su` runs each invocation in a private mount namespace, so
 * any bind mounts done in one `su` call are torn down when that call
 * exits — mount + chroot must therefore live in the same `su -c "..."`
 * shell. [mountScript] returns the snippet that performs all bind
 * mounts; [ChrootMethod.startInside] embeds it ahead of the
 * `exec setsid chroot …` line.
 *
 * [unmount] still exists for the case where a previous run somehow
 * leaked mounts into the global namespace (e.g. via `su --mount-master`)
 * before we delete the rootfs.
 *
 * This is the only piece that knows about the difference between an
 * emulator and a real device — emulators skip the libhybris-only mounts
 * (`vendor`, `system`, `system_ext`, `apex`, `binderfs`)
 * because libhybris doesn't run on the gfxstream GPU stack.
 */
object ChrootMounter {

    /** True if we look like we're running inside an Android emulator. */
    private val isEmulator: Boolean by lazy {
        Build.HARDWARE.contains("ranchu") ||
            Build.FINGERPRINT.startsWith("generic") ||
            Build.PRODUCT.startsWith("sdk_") ||
            Build.MODEL.contains("Emulator") ||
            Build.MODEL.contains("Android SDK")
    }

    /**
     * Shell snippet that performs all bind mounts for the chroot rooted
     * at [rootfs]. Aborts (with `exit 1`) if `$rootfs/usr` is missing.
     * The snippet assumes `set -eu` has been prepended (Su.run does that)
     * and is safe to source from a longer wrapper script — it leaves
     * `ROOTFS`, `MOUNTS`, `is_mounted`, and `mount_if_needed` defined for
     * the rest of the script to use.
     */
    fun mountScript(
        rootfs: String,
        tawcShare: String,
        andoHostDir: String? = null,
        externalBinds: List<ExternalBind> = emptyList(),
        emulator: Boolean = isEmulator,
        libhybrisDir: String? = null,
    ): String {
        val guestShare = TawcrootMethod.GUEST_TAWC_SHARE_DIR

        val sb = StringBuilder()
        sb.appendLine("ROOTFS='$rootfs'")
        sb.appendLine(
            """
            if [ ! -d "${'$'}ROOTFS/usr" ]; then
                echo "ERROR: rootfs not found: ${'$'}ROOTFS" >&2
                exit 1
            fi

            # /data/user/0 is a symlink to /data/data; mountinfo and
            # /proc/mounts report the canonical form. Resolve once so
            # mount_if_needed and the external-bind remount matcher see
            # the same paths the kernel does.
            ROOTFS=${'$'}(realpath "${'$'}ROOTFS" 2>/dev/null || echo "${'$'}ROOTFS")
            export ROOTFS

            mkdir -p "${'$'}ROOTFS/dev" "${'$'}ROOTFS/dev/pts" "${'$'}ROOTFS/proc" "${'$'}ROOTFS/sys"

            MOUNTS=${'$'}(cat /proc/mounts)
            is_mounted() { echo "${'$'}MOUNTS" | grep -q " ${'$'}1 "; }
            mount_if_needed() {
                src="${'$'}1"; dst="${'$'}2"
                is_mounted "${'$'}dst" || mount -o bind,rslave "${'$'}src" "${'$'}dst"
            }

            mount_if_needed /dev      "${'$'}ROOTFS/dev"
            mount_if_needed /dev/pts  "${'$'}ROOTFS/dev/pts"
            mount_if_needed /proc     "${'$'}ROOTFS/proc"
            mount_if_needed /sys      "${'$'}ROOTFS/sys"

            # Android's /dev has no shm dir, and the wholesale /dev bind
            # hides the rootfs's own /dev/shm. Chromium/Electron need
            # POSIX shared memory (notes/chroot.md); mount a private
            # tmpfs. Only the mount is namespaced — the mount point dir
            # lives in Android's /dev tmpfs until reboot. 4G keeps
            # Debian's chromium.d/dev-shm check from disabling shm.
            mkdir -p "${'$'}ROOTFS/dev/shm" 2>/dev/null || true
            if [ -d "${'$'}ROOTFS/dev/shm" ] && \
               ! is_mounted "${'$'}ROOTFS/dev/shm"; then
                mount -t tmpfs -o mode=1777,nosuid,nodev,size=4G \
                    tmpfs "${'$'}ROOTFS/dev/shm" || true
            fi
            """.trimIndent()
        )

        if (!emulator) {
            sb.appendLine(
                """
                mkdir -p "${'$'}ROOTFS/dev/binderfs" "${'$'}ROOTFS/vendor" \
                         "${'$'}ROOTFS/system" "${'$'}ROOTFS/system_ext" \
                         "${'$'}ROOTFS/apex"

                mount_if_needed /dev/binderfs "${'$'}ROOTFS/dev/binderfs"
                mount_if_needed /vendor       "${'$'}ROOTFS/vendor"
                mount_if_needed /system       "${'$'}ROOTFS/system"
                mount_if_needed /system_ext   "${'$'}ROOTFS/system_ext"

                # /apex is recursive bind: each APEX is its own loop mount.
                is_mounted "${'$'}ROOTFS/apex" || mount -o rbind,rslave /apex "${'$'}ROOTFS/apex"

                # The recursive bind is a snapshot, and nested APEX
                # submounts can come through as empty directories (seen
                # on MT6989: com.android.vndk.v34 existed with an empty
                # lib64/, so the graphics NDK lib the Vulkan WSI needs
                # was missing). Judge by content and re-bind the apexes
                # the linker config/namespaces need.
                for a in /apex/com.android.runtime /apex/com.android.i18n /apex/com.android.vndk.v*; do
                    [ -d "${'$'}a" ] || continue
                    apex=${'$'}{a##*/}
                    if [ ! -d "${'$'}ROOTFS/apex/${'$'}apex/lib64" ] || \
                       [ -z "${'$'}(ls -A "${'$'}ROOTFS/apex/${'$'}apex/lib64" 2>/dev/null)" ]; then
                        mkdir -p "${'$'}ROOTFS/apex/${'$'}apex"
                        mount --rbind "${'$'}a" "${'$'}ROOTFS/apex/${'$'}apex"
                    fi
                done

                # Some vendor libbinder.so is older than system's; overlay system's.
                if [ -f /system/lib64/libbinder.so ] && \
                   [ -f "${'$'}ROOTFS/vendor/lib64/libbinder.so" ]; then
                    is_mounted "${'$'}ROOTFS/vendor/lib64/libbinder.so" || \
                        mount --bind /system/lib64/libbinder.so "${'$'}ROOTFS/vendor/lib64/libbinder.so" 2>/dev/null || true
                fi

                # SELinux transition for chroot-client memfds (no-op on
                # emulators where magiskpolicy isn't installed; setenforce 0
                # is used there instead, see notes/emulator.md).
                magiskpolicy --live "type_transition magisk tmpfs file appdomain_tmpfs" 2>/dev/null || true
                """.trimIndent()
            )
        }

        sb.appendLine(
            """
            # Expose JUST the compositor's `share/` subdir at
            # /usr/share/tawc inside the chroot — the wayland socket
            # and Xwayland's xtmp dir live there. Deliberately not the
            # whole <appData> tree (which would expose libhybris's
            # asset extract, the proot scratch dir, and everything
            # else under <filesDir> to in-rootfs writes — see
            # notes/installation.md "/usr/share/tawc"). RootfsEnv
            # points WAYLAND_DISPLAY at the in-rootfs path; no
            # /tmp/wayland-0 symlink needed. mkdir the source first
            # so the bind succeeds even on a fresh device before the
            # compositor has run.
            mkdir -p "$tawcShare"
            mkdir -p "${'$'}ROOTFS$guestShare"
            mount_if_needed "$tawcShare" "${'$'}ROOTFS$guestShare"
            """.trimIndent()
        )
        sb.appendLine(
            """
            # XWayland: the bionic-built Xwayland binary on the Android
            # side opens its X11 listening socket at
            # <appData>/share/xtmp/.X11-unix/X<n> (because Android has
            # no /tmp). Bind that into the chroot so X clients see it
            # at the standard /tmp/.X11-unix path. libxcb hardcodes
            # /tmp/.X11-unix/X<N> for the `:N` form of DISPLAY, so
            # we can't just expose it via /usr/share/tawc. mkdir the
            # source before binding so the mount succeeds even before
            # the compositor has launched Xwayland (install steps,
            # tests).
            mkdir -p "$tawcShare/xtmp/.X11-unix"
            mkdir -p "${'$'}ROOTFS/tmp/.X11-unix"
            mount_if_needed "$tawcShare/xtmp/.X11-unix" "${'$'}ROOTFS/tmp/.X11-unix"
            """.trimIndent()
        )
        if (andoHostDir != null) {
            val guestAndo = TawcrootMethod.GUEST_ANDO_DIR
            sb.appendLine(
                """
                # Per-distro ando socket dir (notes/ando.md), only when
                # ando is enabled for this install. A dedicated mount
                # point OUTSIDE the shared /usr/share/tawc bind (so a
                # disabled distro has no fall-through into the shared
                # dir, and this mkdir doesn't pollute it). The host end
                # already exists, app-owned (andoHostDir mkdirs it —
                # root creating it here would leave a root-owned dir in
                # app data); only the guest mount point needs making.
                mkdir -p "${'$'}ROOTFS$guestAndo"
                mount_if_needed "$andoHostDir" "${'$'}ROOTFS$guestAndo"
                """.trimIndent()
            )
        }
        if (externalBinds.isNotEmpty()) {
            sb.appendLine(
                """
                # User-configured external binds (notes/external-binds.md).
                # Real mounts in this private namespace, so they vanish with
                # the shell. rbind includes host submounts (Android/data,
                # obb, …), matching what proot/tawcroot expose.
                """.trimIndent()
            )
            // Android's toybox mount cannot set a per-mount read-only flag:
            // remount,bind,ro is ignored/errors and bind,ro degrades to
            // rw. Mount every bind rw with toybox, then use the distro's
            // own mount (util-linux/busybox) inside the chroot to remount
            // each read-only bind's whole rbind tree ro. This also avoids
            // a second recursive bind, which trips over Android's
            // symlinked mountpoints (e.g. /data/user).
            val roBinds = externalBinds.filter { it.readOnly }

            for (bind in externalBinds) {
                val guest = bind.guestPath.trimEnd('/')
                // A recursive bind of / (or any ancestor of the
                // rootfs) would include the rootfs itself and recurse
                // into the mount we are creating. For / use a plain
                // (non-recursive) bind: the target then shows the root
                // mount's directories without host submounts.
                val recursive = !isRootHost(bind.hostPath)
                sb.appendLine("BIND_DST=\"\$ROOTFS\"${Sh.quote(guest)}")
                sb.appendLine("mkdir -p \"\$BIND_DST\"")
                sb.appendLine("BIND_DST=${'$'}(realpath \"\$BIND_DST\" 2>/dev/null || echo \"\$BIND_DST\")")
                sb.appendLine(
                    "mount -o ${if (recursive) "rbind" else "bind"} " +
                        "${Sh.quote(bind.hostPath)} \"\$BIND_DST\""
                )
            }

            if (roBinds.isNotEmpty()) {
                sb.appendLine("chroot \"\$ROOTFS\" /bin/sh -s <<'TAWC_RO_BINDS'")
                sb.appendLine("set -eu")
                sb.appendLine("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
                for (bind in roBinds) {
                    val guest = bind.guestPath.trimEnd('/')
                    sb.appendLine(
                        "for m in ${'$'}(awk -v d=${Sh.quote(guest)} " +
                            "'\$5 == d || index(\$5, d \"/\") == 1 {print \$5}' " +
                            "/proc/self/mountinfo); do"
                    )
                    sb.appendLine("  mount -o remount,bind,ro \"\$m\"")
                    sb.appendLine("done")
                }
                sb.appendLine("TAWC_RO_BINDS")
            }
        }
        // libhybris reads the host's boot-generated linker config
        // through its vendored linker. Bind the file itself (not the
        // /linkerconfig directory: its SELinux label denies dir
        // getattr, which broke `ls -l /` in the guest) so it is visible
        // even when the app-uid per-spawn copy lost a race with an
        // ownership handoff.
        sb.appendLine(
            """
            if [ -f /linkerconfig/ld.config.txt ]; then
                mkdir -p "${'$'}ROOTFS/usr/lib/hybris-config"
                TAWC_LD="${'$'}ROOTFS/usr/lib/hybris-config/ld.config.txt"
                tawc_ld_created=0
                if [ ! -f "${'$'}TAWC_LD" ]; then : > "${'$'}TAWC_LD"; tawc_ld_created=1; fi
                if ! mount --bind /linkerconfig/ld.config.txt "${'$'}TAWC_LD" 2>/dev/null; then
                    if [ "${'$'}tawc_ld_created" = 1 ]; then rm -f "${'$'}TAWC_LD"; fi
                fi
            fi
            """.trimIndent()
        )
        if (!emulator && libhybrisDir != null) appendPreflight(sb, libhybrisDir)
        return sb.toString()
    }

    /**
     * Last-chance assertion that the guest can resolve the Android libs
     * libhybris needs. Every probe is gated in-shell on the host path
     * existing, so an emulator/older host without them cannot
     * false-positive. A failure names the exact guest path (and dumps
     * the namespace's mounts) instead of letting the guest abort later
     * with "library libcutils.so not found".
     */
    private fun appendPreflight(sb: StringBuilder, libhybrisDir: String) {
        val checks = mutableListOf(
            LinkerConfig.GUEST_PATH to LinkerConfig.HOST_PATH,
            "/usr/lib/hybris/libhybris/linker/q.so" to
                "${libhybrisDir.trimEnd('/')}/libhybris/linker/q.so",
            "/usr/lib/hybris/libEGL.so.1.0.0" to
                "${libhybrisDir.trimEnd('/')}/libEGL.so.1.0.0",
            "/system/lib64/libcutils.so" to "/system/lib64/libcutils.so",
            "/system_ext/lib64/libgralloc_extra_sys.so" to
                "/system_ext/lib64/libgralloc_extra_sys.so",
            "/apex/com.android.runtime/lib64/libc++.so" to
                "/apex/com.android.runtime/lib64/libc++.so",
        )
        sb.appendLine("tawc_preflight_fail=0")
        for ((guest, host) in checks) {
            sb.appendLine(
                "if [ -e ${Sh.quote(host)} ]; then " +
                    "if [ ! -e \"${'$'}ROOTFS\"${Sh.quote(guest)} ]; then " +
                    "echo \"tawc-preflight: MISSING $guest (host $host present)\" >&2; " +
                    "tawc_preflight_fail=1; " +
                    "elif [ \"${'$'}{TAWC_SPAWN_DIAG:-0}\" = 1 ]; then " +
                    "echo \"tawc-preflight: OK $guest\" >&2; fi; fi"
            )
        }
        sb.appendLine(
            """
            for a in /apex/com.android.vndk.v*; do
                [ -d "${'$'}a/lib64" ] || continue
                if ! ls "${'$'}ROOTFS/apex/${'$'}{a##*/}/lib64/"android.hardware.graphics.*-ndk.so >/dev/null 2>&1; then
                    echo "tawc-preflight: MISSING /apex/${'$'}{a##*/}/lib64/android.hardware.graphics.*-ndk.so (host ${'$'}a present)" >&2
                    tawc_preflight_fail=1
                fi
            done
            if [ "${'$'}tawc_preflight_fail" = 1 ]; then
                echo "tawc-preflight: mounts under ${'$'}ROOTFS:" >&2
                awk -v r="${'$'}ROOTFS" '${'$'}2 == r || index(${'$'}2, r"/") == 1 {print ${'$'}2}' /proc/mounts >&2
                exit 1
            fi
            """.trimIndent()
        )
    }

    /**
     * chroot-only guest paths that real mounts must not overlap. A
     * user bind over (or under, or around) one of these would either
     * shadow a built-in mount or make `mkdir -p` write into a mounted
     * source (the app share dir, /dev, the host system partitions).
     */
    private val RESERVED_GUEST_MOUNTS = listOf(
        "/dev",
        "/proc",
        "/sys",
        TawcrootMethod.GUEST_TAWC_SHARE_DIR,
        "/tmp/.X11-unix",
        TawcrootMethod.GUEST_ANDO_DIR,
        "/apex",
        "/vendor",
        "/system",
        "/system_ext",
    )

    /**
     * Why [binds] can't be represented with chroot's real mounts, or
     * null. Unlike tawcroot/proot (pure path rewrites), chroot creates
     * the guest mountpoint with `mkdir -p` and hands it to `mount(2)`:
     * a target under another mount would create directories in that
     * mount's source, and two nested binds can't both be mounted
     * without writing into the outer bind's host dir.
     */
    fun externalBindConflict(binds: List<ExternalBind>): String? {
        fun overlaps(a: String, b: String) =
            a == b || a.startsWith("$b/") || b.startsWith("$a/")

        for (bind in binds) {
            val guest = bind.guestPath.trimEnd('/')
            for (reserved in RESERVED_GUEST_MOUNTS) {
                if (overlaps(guest, reserved)) {
                    return "chroot cannot bind $guest: it overlaps the built-in mount " +
                        "$reserved. chroot uses real kernel mounts; choose a path outside " +
                        "the built-in mount points, or use tawcroot/proot"
                }
            }
        }
        for (i in binds.indices) {
            for (j in i + 1 until binds.size) {
                val a = binds[i].guestPath.trimEnd('/')
                val b = binds[j].guestPath.trimEnd('/')
                if (overlaps(a, b)) {
                    return "chroot cannot bind both $a and $b: nested external binds would " +
                        "require writing mountpoints into the outer bind's host directory. " +
                        "Choose non-overlapping guest paths, or use tawcroot/proot"
                }
            }
        }
        return null
    }

    /** Canonical host path, or the trimmed input when it can't be resolved. */
    private fun canonicalHost(hostPath: String): String {
        val p = try {
            File(hostPath).canonicalPath
        } catch (_: IOException) {
            hostPath
        }
        return p.trimEnd('/').ifEmpty { "/" }
    }

    /** True for a bind whose source is the host root (`/`). */
    fun isRootHost(hostPath: String): Boolean = canonicalHost(hostPath) == "/"

    /**
     * Reject a bind whose guest target lies inside its host source.
     * The rootfs itself lives under `/` (and usually `/data`), so an
     * `rbind` of `/` or `/data` to a guest path would include the
     * rootfs and recurse into the very mount being created. The
     * directory tree can hang the device on later traversal. `/` is
     * allowed but mounted non-recursively ([isRootHost]); any other
     * ancestor of the target is refused.
     */
    fun hostBindProblem(rootfs: File, binds: List<ExternalBind>): String? {
        for (bind in binds) {
            val host = canonicalHost(bind.hostPath)
            if (host == "/") continue // mounted non-recursively
            val target = try {
                File(rootfs, bind.guestPath.trimEnd('/').removePrefix("/")).canonicalPath
            } catch (e: IOException) {
                return "chroot cannot bind ${bind.guestPath}: ${e.message}"
            }
            if (target == host || target.startsWith("$host/")) {
                return "chroot cannot bind ${bind.hostPath} at ${bind.guestPath}: the guest target " +
                    "is inside the host source, so a recursive bind would include the rootfs and loop. " +
                    "Bind a subdirectory, or use tawcroot/proot"
            }
        }
        return null
    }

    /**
     * Reject a guest path that resolves through a symlink to somewhere
     * other than `<rootfs>/<guest>`. The mount script runs as root and
     * `mkdir -p`/`mount` follow symlinks, so a rootfs-controlled link
     * could otherwise create or mount over a path outside the rootfs.
     */
    fun guestPathProblem(rootfs: File, binds: List<ExternalBind>): String? {
        val root = try {
            rootfs.canonicalPath.trimEnd('/')
        } catch (e: IOException) {
            return "chroot cannot bind: rootfs path ${rootfs.absolutePath} is not resolvable: ${e.message}"
        }
        for (bind in binds) {
            val guest = bind.guestPath.trimEnd('/')
            val lexical = "$root$guest"
            val resolved = try {
                File(rootfs, guest.removePrefix("/")).canonicalPath
            } catch (e: IOException) {
                return "chroot cannot bind $guest: ${e.message}"
            }
            if (resolved != lexical) {
                return "chroot cannot bind $guest: the guest path resolves to $resolved " +
                    "(through a symlink); chroot requires a plain directory inside the rootfs"
            }
        }
        return null
    }

    /**
     * Defensive cleanup: unmount anything that's currently bind-mounted
     * under [rootfs] in the global namespace and verify the dir is mount-
     * free. Called before deleting the rootfs so an `rm -rf` can never
     * traverse a live bind mount into real system files (deleting the
     * host's /dev/socket etc.).
     *
     * Runs via `su -mm` (Magisk's mount-master mode) so `umount` actually
     * affects the global mount table. The default `su` we get when
     * `ProcessBuilder("su")` is invoked from an Android app sits in a
     * per-app mount namespace — `umount` there silently succeeds without
     * touching PID 1's view, which leaves the leaked bind mounts in
     * place and the uninstall step then refuses to delete the rootfs.
     *
     * The path Kotlin gives us (`/data/user/0/<pkg>/...`) is a symlink
     * target; /proc/mounts reports the canonical `/data/data/<pkg>/...`
     * form. We `realpath` once before matching so both forms work, and
     * use a strict prefix check (not regex) so paths with dots don't
     * over-match. Each leaked mount is also exposed at the
     * `/data/user/0/...` and `/data_mirror/data_ce/null/0/...` paths
     * via Android's storage propagation; unmounting the canonical
     * `/data/data/...` form propagates the unmount through all three.
     */
    fun unmount(rootfs: String): Su.Result {
        val script = """
            CANON=${'$'}(realpath '$rootfs' 2>/dev/null || echo '$rootfs')
            list_mounts() {
                awk -v r="${'$'}CANON" '${'$'}2 == r || index(${'$'}2, r"/") == 1 {print ${'$'}2}' /proc/mounts
            }
            for m in ${'$'}(list_mounts | sort -r); do
                # Try a regular umount silently; on failure fall back to a
                # lazy umount and let its stderr through so the cause shows
                # up in the log if even lazy fails.
                umount "${'$'}m" 2>/dev/null && continue
                umount -l "${'$'}m" || true
            done
            remaining=${'$'}(list_mounts | wc -l)
            if [ "${'$'}remaining" -gt 0 ]; then
                echo "ERROR: ${'$'}remaining mount(s) still active under ${'$'}CANON:" >&2
                list_mounts >&2
                exit 1
            fi
            echo OK
        """.trimIndent()
        return Su.run(script, mountMaster = true)
    }
}
