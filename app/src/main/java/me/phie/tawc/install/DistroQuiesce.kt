package me.phie.tawc.install

import android.content.Context
import android.os.Handler
import android.os.Looper
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.kill
import me.phie.tawc.tasks.ProcessScanner
import java.io.File
import java.io.IOException

/**
 * Stop everything running inside an installation and settle its
 * tawcroot link store. Shared by export (a snapshot must not see
 * writes) and method conversion (both methods must not have live
 * processes across the flip).
 *
 * The caller must hold the [DistroBusy] mark so nothing new can start.
 */
internal object DistroQuiesce {

    fun quiesce(
        context: Context,
        store: InstallationStore,
        id: String,
        log: (String) -> Unit,
        /** Log prefix, e.g. `export` or `convert`. */
        tag: String,
    ) {
        log("[$tag] stopping programs in '$id'")
        RemoteSession.stopFor(id)
        // Tabs close through their normal exit path once the shells die.
        Handler(Looper.getMainLooper()).post {
            for (s in TerminalSessions.list(id)) s.kill()
        }
        val installDir = store.installationDir(id)
        val rootfs = store.rootfsDir(id).absolutePath
        // chroot guests run as root and are invisible to the app-uid
        // scanner; derive the behaviour from the recorded method.
        val chroot = store.load(id)?.method == ChrootMethod.KEY
        ProcessScanner.killAllInRootfs(
            rootfsPath = rootfs,
            installId = id,
            includeChroot = chroot,
            extraCmdlinePath = installDir.absolutePath,
            log = { log("[$tag] kill: $it") },
        )
        val storeDir = File(installDir, DistroArchive.STORE)
        if (storeDir.isDirectory) {
            // Any tawcroot session start replays a pending link-store
            // journal (tawcroot_linkstore_recover_now).
            val r = TawcrootMethod(context).runNoop(rootfs)
            if (!r.ok) {
                throw IOException("link store recovery spawn failed (exit ${r.exitCode}): ${r.output}")
            }
            if (File(storeDir, "intent").exists()) {
                throw IOException(
                    "link store has pending recovery; open a terminal in '$id' once and retry"
                )
            }
        }
    }
}