package me.phie.tawc.install.util

import android.os.Process
import android.system.ErrnoException
import android.system.Os
import me.phie.tawc.install.Sh
import me.phie.tawc.install.Su
import java.io.File
import java.io.IOException

/**
 * Reset ownership of [dir] (only the dir node itself, not its contents)
 * to the app's current uid:gid so the app process can `open(O_WRONLY)`
 * files inside it. We `stat` `/data/data/<pkg>` to learn our uid since
 * `Process.myUid()` would require importing `android.os.Process` here
 * just for one place.
 *
 * Used by the installer right after `mkdirs()` of `<distros>/<id>/`,
 * before the in-app code writes `metadata.json` into the dir. Without
 * this the dir can end up root-owned (e.g. when an earlier `su`
 * process briefly created it) and subsequent app-uid writes fail.
 */
object AppOwnership {
    /**
     * True when [file]'s uid is this app's. Used as the cheap marker for
     * "the rootfs has already been handed to the app uid": chroot's
     * extractor runs as root, so a fresh tree's top directory is
     * root-owned until [chownTreeToApp] has run once.
     */
    fun isOwnedByApp(file: File): Boolean = try {
        Os.stat(file.absolutePath).st_uid == Process.myUid()
    } catch (_: ErrnoException) {
        false
    }

    fun chownAppDirNonRecursive(dir: File) {
        val anchor = dir.parentFile?.parentFile ?: return // /data/data/<pkg>
        Su.run(
            """
            ANCHOR='${anchor.absolutePath}'
            UIDGID=${'$'}(stat -c '%u:%g' "${'$'}ANCHOR")
            chown "${'$'}UIDGID" '${dir.absolutePath}'
            """.trimIndent()
        )
    }

    /**
     * Recursively chown [dir] (the whole install tree, rootfs included)
     * to the app uid:gid and relabel it with the app data SELinux
     * context. Used when converting a root-owned chroot slot back to
     * tawcroot/proot: those guests run as the app uid and must be able
     * to write the rootfs.
     *
     * The relabel is essential, not cosmetic: files created inside the
     * chroot by root (su domain, no MCS categories) otherwise carry
     * `app_data_file` *without* the app's categories, and the
     * app-domain guest is then denied access (e.g. Chromium's
     * SingletonLock readlink returned EACCES after a round trip).
     * `-h` keeps symlinks as symlinks; the caller must unmount any
     * binds under [dir] first.
     */
    fun chownTreeToApp(dir: File) {
        val anchor = dir.parentFile?.parentFile ?: return // /data/data/<pkg>
        val result = Su.run(
            """
            ANCHOR=${Sh.quote(anchor.absolutePath)}
            UIDGID=${'$'}(stat -c '%u:%g' "${'$'}ANCHOR")
            CTX=${'$'}(ls -Zd "${'$'}ANCHOR" | awk '{print ${'$'}1}')
            chown -R -h "${'$'}UIDGID" ${Sh.quote(dir.absolutePath)}
            chcon -R -h "${'$'}CTX" ${Sh.quote(dir.absolutePath)}
            """.trimIndent()
        )
        if (!result.ok) {
            throw IOException(
                "chown/relabel ${dir.absolutePath} failed " +
                    "(exit=${result.exitCode}): ${result.output}"
            )
        }
    }
}
