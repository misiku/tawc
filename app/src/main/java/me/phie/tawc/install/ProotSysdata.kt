package me.phie.tawc.install

import android.content.Context
import me.phie.tawc.AppPaths
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Locale

/**
 * Fake `/proc` and `/sys` data for the proot method.
 *
 * Android restricts or blocks several `/proc` entries that desktop tools
 * (`top`, `uptime`, configure scripts) read.  proot-distro solves this by
 * binding small stand-in files over the unreadable entries; we generate
 * our own under `<filesDir>/proot-sysdata/` and bind only the entries
 * whose host counterpart cannot be read.
 *
 * The directory lives outside every rootfs: uninstall/reinstall cannot
 * leave guest-visible leftovers, and a rootfs cannot make the host path
 * point somewhere else.  The guest can still write through the binds, so
 * [ensureAt] repairs content on every spawn rather than trusting a
 * one-time creation.
 */
internal object ProotSysdata {

    /** Fake kernel release; also used by `ProotMethod` for `-k`. */
    const val KERNEL_RELEASE = "6.8.0-tawc"

    private const val MAX_USER_WATCHES = "1048576"

    /** One fake file or directory and the guest path it replaces. */
    data class Entry(val host: String, val guest: String)

    fun ensure(context: Context): List<Entry> =
        ensureAt(File(AppPaths.from(context).filesDir, "proot-sysdata"))

    /** Testable core of [ensure]. */
    internal fun ensureAt(root: File): List<Entry> {
        root.mkdirs()
        val entries = mutableListOf<Entry>()

        fun file(rel: String, content: String): Entry {
            val target = File(root, rel)
            writeFile(target, content)
            return Entry(target.absolutePath, "/$rel")
        }

        entries += file("proc/stat", statContent())
        entries += file("proc/uptime", uptimeContent())
        entries += file("proc/loadavg", "0.00 0.00 0.00 1/1 1\n")
        entries += file("proc/vmstat", "nr_free_pages 0\npgfault 0\npgmajfault 0\n")
        entries += file(
            "proc/version",
            "Linux version $KERNEL_RELEASE (tawc@android) #1 SMP PREEMPT\n",
        )
        entries += file("proc/sys/kernel/cap_last_cap", "40\n")
        entries += file("proc/sys/fs/inotify/max_user_watches", "$MAX_USER_WATCHES\n")
        entries += file("proc/sys/kernel/overflowuid", "65534\n")
        entries += file("proc/sys/kernel/overflowgid", "65534\n")
        // libgcrypt (gpg/pacman-key) aborts when this Android-absent
        // entry reads as ENOSYS.
        entries += file("proc/sys/crypto/fips_enabled", "0\n")

        val selinux = File(root, "sys/fs/selinux")
        ensureDir(selinux)
        entries += Entry(selinux.absolutePath, "/sys/fs/selinux")

        return entries
    }

    /**
     * `-b host:guest` arguments for entries whose host counterpart is not
     * readable.  A readable host entry is left alone (same policy as
     * proot-distro); only blocked/missing ones get the stand-in.
     */
    fun bindArgs(entries: List<Entry>): List<String> = buildList {
        for (entry in entries) {
            val guest = File(entry.guest)
            val readable = if (guest.isDirectory) readableDir(guest) else readableFile(guest)
            if (!readable) addAll(listOf("-b", "${entry.host}:${entry.guest}"))
        }
    }

    private fun statContent(): String {
        val cpus = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val sb = StringBuilder()
        sb.append("cpu  0 0 0 0 0 0 0 0 0 0\n")
        for (i in 0 until cpus) {
            sb.append("cpu$i 0 0 0 0 0 0 0 0 0 0\n")
        }
        sb.append("intr 0\n")
        sb.append("ctxt 0\n")
        sb.append("btime ").append(System.currentTimeMillis() / 1000).append('\n')
        sb.append("processes 1\n")
        sb.append("procs_running 1\n")
        sb.append("procs_blocked 0\n")
        return sb.toString()
    }

    private fun uptimeContent(): String {
        val seconds = System.nanoTime() / 1_000_000_000.0
        return String.format(Locale.US, "%.2f %.2f\n", seconds, seconds)
    }

    /**
     * Write [content] to [target] without following symlinks.  The write
     * goes through a sibling temp file and an atomic rename, so a crash
     * cannot leave a half-written `/proc/stat` for the next spawn.
     */
    private fun writeFile(target: File, content: String) {
        val parent = target.parentFile ?: return
        parent.mkdirs()

        // A symlink or a directory here is not ours to follow; replace it.
        val path = target.toPath()
        if (Files.isSymbolicLink(path)) {
            Files.deleteIfExists(path)
        } else if (target.exists() && !target.isFile) {
            target.deleteRecursively()
        }

        val tmp = File(parent, ".${target.name}.tmp")
        tmp.delete()
        Files.write(
            tmp.toPath(),
            content.toByteArray(),
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE,
        )
        setMode(tmp, "rw-r--r--")
        try {
            Files.move(
                tmp.toPath(),
                path,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(tmp.toPath(), path, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun ensureDir(dir: File) {
        if (Files.isSymbolicLink(dir.toPath())) {
            Files.deleteIfExists(dir.toPath())
        } else if (dir.exists() && !dir.isDirectory) {
            dir.deleteRecursively()
        }
        dir.mkdirs()
        setMode(dir, "rwxr-xr-x")
    }

    private fun setMode(file: File, mode: String) {
        try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
        } catch (_: Exception) {
            // Android's app-data filesystems may not expose POSIX modes
            // through NIO; the owning app can still read/write them.
        }
    }

    private fun readableFile(file: File): Boolean {
        if (!file.isFile) return false
        return try {
            FileInputStream(file).use { it.read() }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun readableDir(dir: File): Boolean =
        dir.isDirectory && try {
            dir.listFiles() != null
        } catch (_: Exception) {
            false
        }
}