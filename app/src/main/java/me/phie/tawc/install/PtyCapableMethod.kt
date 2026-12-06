package me.phie.tawc.install

import me.phie.tawc.GraphicsBackend

/**
 * An [InstallationMethod] that can host an interactive pty (the in-app
 * terminal) and the remote-access envelope.
 *
 * tawcroot and proot both can; chroot cannot hand a pty fd to its
 * `su`-spawned shell.  The terminal and remote UI gate on this
 * interface rather than on concrete method classes, so adding a method
 * does not mean touching every spawn surface.
 */
interface PtyCapableMethod {

    /** A caller-owned pty child: argv, host env, and host cwd. */
    data class PtyExec(
        val argv: List<String>,
        val hostEnv: List<String>,
        val cwd: String,
    )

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

    fun ptyShellExec(
        rootfs: String,
        graphics: GraphicsBackend? = null,
        command: String? = null,
    ): PtyExec

    fun spawnEnvelope(
        rootfs: String,
        graphics: GraphicsBackend? = null,
    ): SpawnEnvelope
}