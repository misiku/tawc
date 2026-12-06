package me.phie.tawc.install

import me.phie.tawc.install.distro.DistroRegistry
import java.io.File

/** Guest-audio capability checks shared by the distro info pane and
 *  [GuestAudio]/tests. notes/audio.md. */
internal object AudioSupport {
    fun supported(installation: Installation): Boolean =
        DistroRegistry.forInstallation(installation)?.audioPackages?.isNotEmpty() == true

    fun installed(rootfs: File): Boolean = File(rootfs, "usr/bin/pulseaudio").exists()

    fun needed(installation: Installation, rootfs: File): Boolean =
        installation.state == Installation.State.READY &&
            supported(installation) &&
            !installed(rootfs)
}