package me.phie.tawc.install

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import android.widget.Toast
import me.phie.tawc.R
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.install.distro.DistroRegistry
import me.phie.tawc.install.util.AppOwnership
import java.io.File
import java.io.IOException

/**
 * Generic "copy app-shipped files into a rootfs" engine.
 *
 * Replaces the per-feature one-offs (the old [LibhybrisLinker]'s
 * symlink dance, etc.) with a single uniform mechanism that:
 *
 *  - Asks every registered [TawcInstallProvider] for a manifest of
 *    files it wants in the rootfs, given the install's method key.
 *  - Copies / symlinks each entry into the rootfs's actual on-disk
 *    tree (NOT a bind mount — entries become per-rootfs-owned files,
 *    so a misbehaving rootfs can't corrupt the source).
 *
 *  - Records the manifest in [Installation.tawcInstalls] alongside
 *    a [Installation.tawcStamp] tag.
 *
 * Whole app-owned dirs (`/usr/lib/{hybris,mesa-zink,gfxstream}`) are
 * NOT copied under [TawcrootMethod] — [TawcrootMethod.assetBinds]
 * binds them in read-only instead, so a tawcroot manifest holds only
 * the files that must coexist with distro-managed siblings (plus
 * ando / bashrc). proot and chroot still get full copies. See
 * notes/installation.md "Copy vs bind".
 *
 * The stamp is whatever [CompositorService.currentExtractStamp]
 * returns — a `versionCode + lastUpdateTime` pair that bumps on every
 * `adb install -r` (so dev iteration triggers re-installs cleanly,
 * not just version-code bumps).
 *
 * Trigger sites — see [installInto] kdoc:
 *   1. [Installer.install] at the end of CONFIGURING (fresh install).
 *   2. [me.phie.tawc.TawcApplication.onCreate] (APK upgrade detection
 *      via per-rootfs stamp comparison; idempotent no-op when the
 *      rootfs is already up to date).
 *   3. [ensureCurrent] from a chroot spawn's prep: the same stamp check
 *      plus a cheap "critical files present" probe. A missing file
 *      means an earlier refresh was interrupted or a concurrent
 *      install wiped the set, so the spawn repairs it before mounting
 *      instead of launching a guest that cannot resolve its GPU libs.
 *      On a healthy slot this is three stats, not a tree walk.
 *      ([TawcrootMethod.assetBinds] has the equivalent per-spawn
 *      `ensure*Extracted` gate for its RO binds.)
 */
internal object TawcInstaller {
    private const val TAG = "tawc-installer"

    /** All providers consulted by [installInto]. Order doesn't matter
     *  for correctness — but keep it stable so logs read consistently. */
    private val providers: List<TawcInstallProvider> = listOf(
        LibhybrisInstallProvider,
        BridgeInstallProvider,
        MesaZinkInstallProvider,
        AndoInstallProvider,
        SftpServerInstallProvider,
        ShellDefaultsInstallProvider,
    )

    /**
     * Make the rootfs at [Installation.id] match the current app
     * version's TAWC-installed file set. No-op when
     * `installation.tawcStamp == CompositorService.currentExtractStamp`.
     * Otherwise:
     *
     *   1. Walk the recorded [Installation.tawcInstalls] manifest and
     *      delete each `dest` from the rootfs (symlinks are unlinked,
     *      regular files are unlinked, dirs are recursively deleted).
     *      Skips entries whose dest is missing — a manual `rm` inside
     *      the rootfs is fine.
     *   2. Ask every [TawcInstallProvider] for its current set of
     *      [TawcInstall] entries.
     *   3. For each entry: ensure the parent dir exists, then copy
     *      (`COPY`) or symlink (`LINK`) `src` to `dest` inside the
     *      rootfs. Existing files at `dest` are unlinked first so we
     *      don't follow a leftover symlink and write through it.
     *   4. Persist the new manifest + stamp via [InstallationStore.save].
     *
     * Throws [IOException] on filesystem errors (caller wraps as a
     * stage failure during install; logs and skips the rootfs during
     * the [TawcApplication]-driven walk so one corrupted slot can't
     * keep the app from launching).
     */
    fun installInto(
        context: Context,
        store: InstallationStore,
        id: String,
        log: (String) -> Unit,
    ) = store.withIdLock(id) { installIntoLocked(context, store, id, log) }

    private fun installIntoLocked(
        context: Context,
        store: InstallationStore,
        id: String,
        log: (String) -> Unit,
    ) {
        if (DistroBusy.isBusy(id)) {
            // A conversion/export owns the slot; leave its stamp alone so
            // the next start (after the operation) refreshes normally.
            log("tawc-installer: $id is busy — skipping refresh")
            return
        }
        val installation = store.load(id) ?: run {
            log("tawc-installer: $id has no metadata.json — skipping")
            return
        }
        if (installation.state == Installation.State.CORRUPT) {
            // Unparseable metadata: the manifest of previously-installed
            // entries is unknown, so a refresh could neither wipe the old
            // set nor record the new one (the store refuses writes).
            log("tawc-installer: $id metadata is corrupt — skipping")
            return
        }
        val rootfs = store.rootfsDir(id)
        if (!rootfs.isDirectory) {
            log("tawc-installer: $id rootfs missing at $rootfs — skipping")
            return
        }
        // chroot's extractor runs as root, so the tree can arrive (or be
        // left by the package-manager stages) root-owned. Hand it to the
        // app uid before any app-uid write; a no-op once migrated.
        handoffOwnershipLocked(store, id, installation, log)
        val currentStamp = CompositorService.currentExtractStamp(context)
        if (installation.tawcStamp == currentStamp) {
            // Up to date — no work, no log spam (this fires on every
            // app start in the steady state).
            return
        }
        log(
            "tawc-installer: $id stamp=${installation.tawcStamp ?: "(none)"} → " +
                "$currentStamp; refreshing"
        )

        // 1. Wipe old. We do this before gathering the new manifest so
        //    a provider that's been removed between app versions still
        //    has its entries cleaned up — the manifest in metadata is
        //    the source of truth for what to delete, not the live
        //    provider list.
        for (entry in installation.tawcInstalls) {
            removeFromRootfs(rootfs, entry, log)
        }

        // 2. Gather new manifest. Provider order is preserved in the
        //    output so logs are deterministic. Empty result is valid:
        //    e.g. x86_64 emulator with no libhybris asset has nothing
        //    to install — we still record the (empty) manifest + stamp
        //    so the next app start hits the no-op fast path.
        val newManifest = entriesFor(context, installation.method, log)

        // 3. Apply. The order matches the manifest order; the same
        //    order will be used at wipe time on the next refresh.
        for (entry in newManifest) {
            applyToRootfs(rootfs, entry)
        }

        // 4. Persist. We re-load inside [InstallationStore.update]'s
        //    per-id lock and write only the two fields we own onto the
        //    *current* record — not the `installation` snapshot loaded at
        //    the top, which is minutes stale after the file copies above.
        //    A user toggling ando / editing binds in that window would
        //    otherwise see their change reverted by a whole-record save.
        //    Stamp is updated in the same write as the manifest, so a
        //    crash between wipe and save leaves a stale stamp + missing
        //    files — which the next run treats as "needs refresh" (the
        //    old dests are already removed; the new ones simply get
        //    re-laid). Idempotent by construction. A null return means
        //    the slot was uninstalled under us — the wipe already took
        //    the rootfs, so there's nothing to record.
        val saved = store.update(id) { current ->
            current.copy(tawcStamp = currentStamp, tawcInstalls = newManifest)
        }
        if (saved == null) {
            log("tawc-installer: $id metadata gone mid-refresh — skipping save")
            return
        }
        log("tawc-installer: $id refreshed (${newManifest.size} entries)")
    }

    /**
     * Spawn-time gate for chroot (mirrors [me.phie.tawc.install.TawcrootMethod.assetBinds]):
     * the guest is about to use `/usr/lib/hybris` and friends, so make
     * sure they are actually there and current. Three stats on a
     * healthy slot; otherwise the same refresh [installInto] does.
     * Serialised with the app-start refresh via the slot's id lock.
     */
    fun ensureCurrent(
        context: Context,
        store: InstallationStore,
        id: String,
        log: (String) -> Unit,
    ) {
        store.withIdLock(id) {
            val installation = store.load(id) ?: return@withIdLock
            if (installation.state != Installation.State.READY) return@withIdLock
            handoffOwnershipLocked(store, id, installation, log)
            val current = CompositorService.currentExtractStamp(context)
            // No libhybris asset for this ABI: nothing to probe, and
            // requiring the files would log a refresh attempt per spawn.
            val filesOk = !File(context.filesDir, "libhybris").isDirectory ||
                criticalFilesPresent(store.rootfsDir(id))
            if (installation.tawcStamp == current && filesOk) return@withIdLock
            log("tawc-installer: $id needs a spawn-time refresh")
            installIntoLocked(context, store, id, log)
        }
    }

    /**
     * Hand a chroot slot's tree to the app uid if it is still
     * root-owned. Called by the install pipeline (before provider
     * writes, and again right before READY) and by [ensureCurrent], so
     * a spawn never races the one-time recursive chown.
     */
    fun handoffOwnershipIfNeeded(
        store: InstallationStore,
        id: String,
        log: (String) -> Unit,
    ) {
        store.withIdLock(id) {
            val installation = store.load(id) ?: return@withIdLock
            handoffOwnershipLocked(store, id, installation, log)
        }
    }

    /** [handoffOwnershipIfNeeded] for callers already holding the id lock. */
    private fun handoffOwnershipLocked(
        store: InstallationStore,
        id: String,
        installation: Installation,
        log: (String) -> Unit,
    ) {
        if (installation.method != ChrootMethod.KEY) return
        val rootfs = store.rootfsDir(id)
        if (!rootfs.isDirectory) return
        val guestHome = File(rootfs, "root")
        if (AppOwnership.isOwnedByApp(rootfs) &&
            (!guestHome.exists() || AppOwnership.isOwnedByApp(guestHome))
        ) {
            return
        }
        log("tawc-installer: $id rootfs is root-owned — handing it to the app uid")
        // Never chown through a leaked bind mount (it would walk into
        // /dev or /system). Fresh installs have none; this guards the
        // one-time migration of old slots.
        val unmount = ChrootMounter.unmount(rootfs.absolutePath)
        if (!unmount.ok) {
            throw IOException(
                "chroot unmount before ownership handoff failed: ${unmount.output}"
            )
        }
        AppOwnership.chownTreeToApp(store.installationDir(id))
    }

    /**
     * The app-shipped files a spawn must not start without. Only
     * meaningful where a libhybris asset ships for the host ABI;
     * [ensureCurrent] skips the probe when the host extract is absent
     * (x86_64), where the recorded manifest is legitimately empty.
     */
    internal fun criticalFilesPresent(rootfs: File): Boolean =
        File(rootfs, "usr/lib/hybris/libhybris/linker/q.so").isFile &&
            File(rootfs, "usr/lib/hybris/libEGL.so.1.0.0").isFile &&
            File(rootfs, "usr/share/glvnd/egl_vendor.d/00_libhybris.json").isFile

    /** Current provider manifest for [methodKey]. Shared by install,
     *  app-upgrade refresh and [MethodConverter]. */
    internal fun entriesFor(
        context: Context,
        methodKey: String,
        log: (String) -> Unit,
    ): List<TawcInstall> {
        val out = mutableListOf<TawcInstall>()
        for (provider in providers) {
            val entries = try {
                provider.entries(context, methodKey)
            } catch (e: Exception) {
                throw IOException(
                    "tawc-installer: provider ${provider.name} failed to enumerate: $e",
                    e,
                )
            }
            log("tawc-installer: ${provider.name}: ${entries.size} entries")
            out += entries
        }
        return out
    }

    /**
     * Additive refresh for a method conversion. Unlike [installInto]
     * this must not wipe first: the source method stays usable until
     * the caller flips `metadata.json`. Applies the target manifest,
     * atomically flips method + stamp + manifest in one write, then
     * best-effort removes files only the old manifest had.
     */
    internal fun convertInto(
        context: Context,
        store: InstallationStore,
        id: String,
        targetKey: String,
        log: (String) -> Unit,
    ): Int {
        val installation = store.load(id)
            ?: throw IOException("tawc-installer: '$id' has no metadata.json")
        if (installation.state != Installation.State.READY) {
            throw IOException("tawc-installer: '$id' is ${installation.state}, not READY")
        }
        val rootfs = store.rootfsDir(id)
        if (!rootfs.isDirectory) {
            throw IOException("tawc-installer: '$id' rootfs missing at $rootfs")
        }

        val newManifest = entriesFor(context, targetKey, log)
        for (entry in newManifest) {
            if (Thread.currentThread().isInterrupted) {
                throw java.io.InterruptedIOException("conversion cancelled")
            }
            applyToRootfs(rootfs, entry)
        }

        val stamp = CompositorService.currentExtractStamp(context)
        val saved = store.update(id) { current ->
            if (current.state != Installation.State.READY) {
                null
            } else {
                current.copy(
                    method = targetKey,
                    tawcStamp = stamp,
                    tawcInstalls = newManifest,
                )
            }
        } ?: throw IOException("tawc-installer: '$id' metadata changed during conversion")

        for (old in manifestOnlyIn(installation.tawcInstalls, newManifest)) {
            removeFromRootfs(rootfs, old, log)
        }
        log("tawc-installer: '$id' converted to $targetKey (${saved.tawcInstalls.size} entries)")
        return saved.tawcInstalls.size
    }

    /** Entries present in [old] with a dest absent from [new]. */
    internal fun manifestOnlyIn(old: List<TawcInstall>, new: List<TawcInstall>): List<TawcInstall> {
        val newDests = new.mapTo(HashSet()) { it.dest }
        return old.filter { it.dest !in newDests }
    }

    /**
     * Walk every installation in [store] and call [installInto] on
     * each. Used by [me.phie.tawc.TawcApplication.onCreate] so an APK
     * upgrade picks up immediately rather than waiting for the user
     * to run something inside each rootfs.
     *
     * Per-rootfs failures are logged and toasted, not thrown — one
     * corrupt slot shouldn't keep the app from launching the others.
     * The stale stamp means the refresh (and toast) retries next start.
     */
    fun installAll(context: Context, store: InstallationStore) {
        for (installation in store.list()) {
            try {
                installInto(context, store, installation.id) { line ->
                    Log.i(TAG, line)
                }
            } catch (e: Exception) {
                Log.e(TAG, "installAll: ${installation.id} failed: $e", e)
                val msg = context.getString(
                    R.string.tawc_refresh_failed,
                    DistroRegistry.displayLabel(installation),
                    e.message ?: e.toString(),
                )
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // --- internals ---------------------------------------------------

    /**
     * Delete one manifest entry's `dest` from the rootfs. Robust to:
     *   - missing dest (someone already removed it; fine)
     *   - dest being a symlink (unlink without following)
     *   - dest being a directory (recursive delete; rare — we
     *     currently don't ship dir-typed entries, but a future
     *     provider might, and uniform handling keeps the manifest
     *     contract simple).
     *
     * Failures are logged but don't throw — partial cleanup followed
     * by a fresh apply is preferable to refusing to upgrade because
     * one stale file couldn't be unlinked.
     */
    private fun removeFromRootfs(
        rootfs: File,
        entry: TawcInstall,
        log: (String) -> Unit,
    ) {
        val target = File(rootfs, entry.dest.removePrefix("/"))
        try {
            // Os.lstat to detect a symlink without following it.
            val stat = try {
                Os.lstat(target.absolutePath)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.ENOENT) return
                log("tawc-installer: lstat $target: ${e.message}")
                return
            }
            if (OsConstants.S_ISDIR(stat.st_mode)) {
                if (!target.deleteRecursively()) {
                    log("tawc-installer: deleteRecursively $target: failed")
                }
            } else {
                Os.remove(target.absolutePath)
            }
        } catch (e: ErrnoException) {
            log("tawc-installer: unlink $target: ${e.message}")
        }
    }

    /**
     * Materialise one manifest entry into the rootfs. Creates parent
     * dirs as needed; clears any pre-existing file/symlink at `dest`
     * so a stale entry doesn't get written-through-symlink to its old
     * source.
     */
    private fun applyToRootfs(rootfs: File, entry: TawcInstall) {
        val target = File(rootfs, entry.dest.removePrefix("/"))
        target.parentFile?.mkdirs()

        // A directory at dest can't be replaced by rename(2); clear it.
        // Files and symlinks are replaced atomically below.
        try {
            if (OsConstants.S_ISDIR(Os.lstat(target.absolutePath).st_mode)) {
                if (!target.deleteRecursively()) {
                    throw IOException("could not clear directory $target")
                }
            }
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) throw e
        }

        when (entry.type) {
            TawcInstall.Type.LINK -> {
                try {
                    Os.remove(target.absolutePath)
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.ENOENT) throw e
                }
                Os.symlink(entry.src, target.absolutePath)
            }
            TawcInstall.Type.COPY -> {
                // Stage then rename so a crash mid-copy never leaves a
                // truncated file where a working one used to be (the
                // conversion path runs this against a live READY slot).
                val tmp = File.createTempFile(".${target.name}.tawc-", ".tmp", target.parentFile)
                try {
                    File(entry.src).inputStream().use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    // Preserve executable bit from the source: libhybris
                    // .so files come out of the asset extract with mode
                    // 0711 and we want that to follow into the rootfs so
                    // dlopen works. Other modes don't matter for our
                    // current providers.
                    if (File(entry.src).canExecute()) {
                        tmp.setExecutable(true, false)
                    }
                    Os.rename(tmp.absolutePath, target.absolutePath)
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
            }
        }
    }
}

/**
 * Source of [TawcInstall] entries for [TawcInstaller]. Implementations
 * are stateless objects registered in [TawcInstaller.providers].
 */
internal interface TawcInstallProvider {
    /** Stable identifier used in log lines. */
    val name: String

    /**
     * Compute the entries this provider wants installed in the rootfs
     * for the current app version. Empty list = nothing to install
     * (e.g. an ABI-gated provider on a device whose ABI it doesn't
     * support). Called fresh each time [TawcInstaller.installInto]
     * runs; results aren't cached.
     *
     * [methodKey] is the install's [Installation.method]. Providers
     * that ship a whole app-owned dir return fewer (or no) entries
     * under [TawcrootMethod.KEY], because [TawcrootMethod] binds those
     * dirs in read-only instead — see notes/installation.md "Copy vs
     * bind". Every spawn surface resolves the method from install
     * metadata, so a per-method manifest can't go stale from a
     * cross-method entry. Providers with no whole-dir output ignore
     * the parameter.
     */
    fun entries(context: Context, methodKey: String): List<TawcInstall>
}
