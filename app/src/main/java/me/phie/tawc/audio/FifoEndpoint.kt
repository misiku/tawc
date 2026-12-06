package me.phie.tawc.audio

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * Host-side FIFO management. The file lives in the app's `share/` dir,
 * which every install method binds at `/usr/share/tawc`; the guest's
 * PulseAudio `module-pipe-sink` writes into it.
 */
internal object FifoEndpoint {
    private const val MODE = 0x1B0 // 0660

    fun ensure(path: File) {
        if (path.exists()) {
            if (isFifo(path)) return
            path.delete()
        }
        try {
            Os.mkfifo(path.absolutePath, MODE)
        } catch (e: ErrnoException) {
            if (e.errno != OsConstants.EEXIST) throw e
        }
    }

    fun isFifo(path: File): Boolean = try {
        OsConstants.S_ISFIFO(Os.lstat(path.absolutePath).st_mode)
    } catch (_: Exception) {
        false
    }

    fun delete(path: File) {
        try {
            path.delete()
        } catch (_: Exception) {
        }
    }
}