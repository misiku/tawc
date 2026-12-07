package me.phie.tawc.install

import me.phie.tawc.GraphicsBackend

/**
 * An [InstallationMethod] that can host the remote-access envelope.
 *
 * tawcroot and proot can; chroot's `su`-spawned shell has no method
 * argv to hand to the remote native side. The in-app terminal only
 * needs [TerminalCapableMethod], which chroot also implements; remote
 * access gates on this interface.
 */
interface PtyCapableMethod : TerminalCapableMethod {

    /**
     * The method's spawn prefix up to and including the guest env
     * (`… /usr/bin/env -i K=V …`).  Callers append more `K=V` entries
     * and then the shell/command; [shell] is root's passwd shell,
     * [commandShell] what `-lc` commands run.
     */
    data class SpawnEnvelope(
        val argv: List<String>,
        val shell: String,
        val hostEnv: List<String>,
        val cwd: String,
        val commandShell: String,
    )

    fun spawnEnvelope(
        rootfs: String,
        graphics: GraphicsBackend? = null,
    ): SpawnEnvelope
}