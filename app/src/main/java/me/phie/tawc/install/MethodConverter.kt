package me.phie.tawc.install

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import me.phie.tawc.R
import me.phie.tawc.install.util.AppOwnership
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * One-time conversion of a READY installation between tawcroot, proot
 * and chroot (chroot needs root and is gated on `su`). The same rootfs is kept;
 * only the method recorded in `metadata.json` (and the app-owned files
 * each method needs) changes.
 *
 * Ordering is deliberate and crash-safe:
 *
 *  1. quiesce (kill guests, settle the link store) — nothing may be
 *     running across the flip;
 *  2. leaving chroot: unmount any leaked binds, then recursively chown
 *     the rootfs back to the app uid (the target guests run as the app
 *     uid and must be able to write it). Entering chroot deliberately
 *     does NOT chown: a real chroot runs uid 0 and can use an
 *     app-owned tree, which keeps provider refresh / linker-config
 *     writes working;
 *  3. tawcroot→proot/chroot: materialise every
 *     `tawcroot:link:<token>` name as a real file/symlink, because
 *     neither target can resolve the token;
 *  4. apply the target method's app-owned file manifest additively;
 *  5. atomically flip method + stamp + manifest in one metadata write;
 *  6. best-effort delete files only the source manifest had, and the
 *     tawcroot link store when the target is not tawcroot.
 *
 * Before step 5 the source method is still fully usable. A crash
 * before it leaves the slot READY on the source method (retry is
 * idempotent); after it the target method is complete and step 6 is
 * only cleanup.
 */
internal object MethodConverter {

    private const val TAWCROOT_LINK_TOKEN_PREFIX = "tawcroot:link:"
    private val TOKEN_RE = Regex("[0-9]+(-[0-9]+)?")

    /** Runtime/pseudo trees excluded from link-store materialisation. */
    private val RUNTIME_DIRS = setOf("run", "tmp", "var/tmp", "proc", "sys", "dev")

    /** Methods conversion understands. chroot is gated on `su` at plan
     *  time and on `<method>Enabled` at build time. */
    val METHODS = setOf(TawcrootMethod.KEY, ProotMethod.KEY, ChrootMethod.KEY)

    data class Plan(val id: String, val source: String, val target: String)

    sealed interface Verdict {
        data class Allowed(val plan: Plan) : Verdict
        data class Rejected(val reason: String) : Verdict
    }

    /** Pure validation; also used by the UI to decide whether to offer
     *  the action and by the service gate before starting a job. */
    fun plan(context: Context, installation: Installation, targetKey: String): Verdict {
        val source = installation.method
        val reject: (Int, String) -> Verdict.Rejected = { id, arg ->
            Verdict.Rejected(context.getString(id, arg))
        }
        val chrootBindConflict = if (targetKey == ChrootMethod.KEY) {
            ChrootMounter.externalBindConflict(installation.externalBinds)
        } else {
            null
        }
        return when {
            !Installation.isValidId(installation.id) ->
                Verdict.Rejected(context.getString(R.string.install_reject_invalid_id))
            installation.state != Installation.State.READY ->
                reject(R.string.convert_reject_state, installation.state.name.lowercase())
            source !in METHODS || targetKey !in METHODS ->
                Verdict.Rejected(context.getString(R.string.convert_reject_method, source, targetKey))
            source == targetKey ->
                Verdict.Rejected(context.getString(R.string.convert_reject_same, source))
            !EnabledMethods.isEnabled(targetKey) ->
                reject(R.string.convert_reject_disabled, targetKey)
            InstallationMethod.forKey(context, targetKey)?.isAvailable(context) != true ->
                reject(R.string.convert_reject_unavailable, targetKey)
            // Leaving chroot needs su to chown the rootfs back to the app
            // uid; without it the slot cannot be salvaged.
            source == ChrootMethod.KEY && !Su.rootAvailable() ->
                Verdict.Rejected(context.getString(R.string.convert_reject_root_unavailable))
            targetKey == ProotMethod.KEY &&
                installation.bootstrapFlavor == Installation.FLAVOR_PACKAGES ->
                Verdict.Rejected(context.getString(R.string.convert_reject_packages))
            chrootBindConflict != null ->
                Verdict.Rejected(chrootBindConflict)
            targetKey == ChrootMethod.KEY &&
                installation.bootstrapFlavor == Installation.FLAVOR_PACKAGES ->
                Verdict.Rejected(context.getString(R.string.convert_reject_packages_chroot))
            else -> Verdict.Allowed(Plan(installation.id, source, targetKey))
        }
    }

    /**
     * Run the conversion. Takes the [DistroBusy] mark itself; throws
     * [IOException] on any failure. Returns the number of target
     * manifest entries applied.
     */
    fun convert(
        context: Context,
        store: InstallationStore,
        id: String,
        targetKey: String,
        log: (String) -> Unit,
    ): Int {
        val installation = store.load(id)
            ?: throw IOException("distro '$id' has no metadata.json")
        when (val verdict = plan(context, installation, targetKey)) {
            is Verdict.Rejected -> throw IOException(verdict.reason)
            is Verdict.Allowed -> Unit
        }
        if (targetKey == ChrootMethod.KEY) {
            ChrootMounter.hostBindProblem(store.rootfsDir(id), installation.externalBinds)?.let {
                throw IOException(it)
            }
        }
        if (!DistroBusy.mark(id, "being converted")) {
            throw IOException("distro '$id' is already busy")
        }
        try {
            DistroQuiesce.quiesce(context, store, id, log, "convert")
            val rootfs = store.rootfsDir(id)
            if (installation.method == ChrootMethod.KEY) {
                // The rootfs may be root-owned (fresh chroot install) or
                // mixed (converted slot that ran root guests). The target
                // guests run as the app uid and must be able to write it.
                log("[convert] unmounting chroot binds under '$id'")
                val unmount = ChrootMounter.unmount(rootfs.absolutePath)
                if (!unmount.ok) {
                    throw IOException("chroot unmount failed: ${unmount.output}")
                }
                log("[convert] chowning the install tree to the app uid")
                AppOwnership.chownTreeToApp(store.installationDir(id))
            }
            if (installation.method == TawcrootMethod.KEY) {
                materializeLinkStore(store, id, rootfs, log)
            }
            val count = TawcInstaller.convertInto(context, store, id, targetKey, log)
            if (targetKey != TawcrootMethod.KEY) {
                // Post-flip cleanup only; the target already works. chroot
                // cannot resolve tawcroot link tokens either.
                try {
                    RootfsCleaner.removeLinkStore(store, id, log)
                } catch (t: Throwable) {
                    log("[convert] link store cleanup failed: ${t.message}")
                }
            }
            return count
        } finally {
            DistroBusy.clear(id)
        }
    }

    /**
     * Replace every `tawcroot:link:<token>` symlink in [rootfs] with
     * the real object it names. Token syntax is validated before it is
     * used as a path component, so a forged link can't escape the
     * store. A failure aborts before the metadata flip; names already
     * materialised stay valid, so a retry is safe.
     */
    private fun materializeLinkStore(
        store: InstallationStore,
        id: String,
        rootfs: File,
        log: (String) -> Unit,
    ) {
        val linkDir = File(store.installationDir(id), "${DistroArchive.STORE}/link")
        if (!linkDir.isDirectory) return

        log("[convert] materialising tawcroot link store for '$id'")
        var converted = 0
        var seen = 0
        val rootPath = rootfs.toPath()
        Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val rel = if (dir == rootPath) "" else rootPath.relativize(dir).toString()
                // Runtime/pseudo filesystems are recreated on every boot
                // and can contain mode-000 directories (systemd's
                // dissect-root) or sockets that make a naive walk abort.
                // They cannot hold a persistent tawcroot link object.
                if (rel in RUNTIME_DIRS) return FileVisitResult.SKIP_SUBTREE
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("conversion cancelled")
                }
                seen++
                if (Files.isSymbolicLink(file)) {
                    val target = Files.readSymbolicLink(file).toString()
                    if (target.startsWith(TAWCROOT_LINK_TOKEN_PREFIX)) {
                        materializeOne(file.toFile(), target, linkDir)
                        converted++
                        if (converted % 1000 == 0) {
                            log("[convert] materialised $converted links ($seen entries)")
                        }
                    }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                // A transient/unreadable runtime entry must not abort a
                // conversion; anything carrying a token is still caught
                // by visitFile when it is readable.
                log("[convert] skipping unreadable entry: $file (${exc.message})")
                return FileVisitResult.CONTINUE
            }
        })
        log("[convert] materialised $converted link names ($seen entries)")
    }

    private fun materializeOne(guest: File, target: String, linkDir: File) {
        val token = target.removePrefix(TAWCROOT_LINK_TOKEN_PREFIX)
        if (!TOKEN_RE.matches(token)) {
            throw IOException("invalid tawcroot link token at $guest: '$target'")
        }
        val obj = File(linkDir, token)
        val st = try {
            Os.lstat(obj.absolutePath)
        } catch (e: ErrnoException) {
            throw IOException("tawcroot link object for $guest is missing ($obj): ${e.message}", e)
        }
        when {
            OsConstants.S_ISLNK(st.st_mode) -> {
                val realTarget = Os.readlink(obj.absolutePath)
                runCatching { Os.remove(guest.absolutePath) }
                Os.symlink(realTarget, guest.absolutePath)
            }
            OsConstants.S_ISREG(st.st_mode) -> copyAtomically(obj, guest)
            else -> throw IOException("tawcroot link object for $guest is not a file or symlink: $obj")
        }
    }

    /** Copy [src] over [target] through a sibling temp + rename, so the
     *  guest path never points at a partial file. */
    private fun copyAtomically(src: File, target: File) {
        val tmp = File.createTempFile(".${target.name}.tawc-", ".tmp", target.parentFile)
        try {
            src.inputStream().use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            runCatching {
                Files.setPosixFilePermissions(tmp.toPath(), Files.getPosixFilePermissions(src.toPath()))
            }
            if (src.canExecute()) tmp.setExecutable(true, false)
            Os.rename(tmp.absolutePath, target.absolutePath)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }
}