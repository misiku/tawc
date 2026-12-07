package me.phie.tawc.install

import android.system.ErrnoException
import android.system.Os
import me.phie.tawc.GraphicsBackend

/**
 * An [InstallationMethod] that can host the in-app interactive
 * terminal: its spawn is handed a pty pair by the Termux JNI, so the
 * shell gets a real controlling tty (readline, job control, curses).
 *
 * tawcroot and proot spawn their own binary inside the pty child.
 * chroot cannot hand a pty fd to a method-native child, but it can run
 * `su` as the pty child and let su/unshare/chroot exec the shell, so
 * it implements this interface too. Remote access still needs the
 * separate [PtyCapableMethod] envelope and remains unavailable on
 * chroot.
 */
interface TerminalCapableMethod {

    /** A caller-owned pty child: argv, host env, and host cwd. */
    data class PtyExec(
        val argv: List<String>,
        val hostEnv: List<String>,
        val cwd: String,
    )

    fun ptyShellExec(
        rootfs: String,
        graphics: GraphicsBackend? = null,
        command: String? = null,
    ): PtyExec

    /**
     * Signal the pty child (and its process group where the method
     * needs it). The default assumes the child runs as the app uid;
     * chroot's `su` child runs as root and overrides this.
     */
    fun signalPty(pid: Int, signal: Int) {
        if (pid <= 0) return
        try {
            Os.kill(pid, signal)
        } catch (_: ErrnoException) {
        }
    }
}