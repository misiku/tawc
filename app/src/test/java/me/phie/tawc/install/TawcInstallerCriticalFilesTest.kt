package me.phie.tawc.install

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The spawn-time gate must not treat a partially copied libhybris tree
 * as usable: a missing linker plugin makes every guest GL/Vulkan
 * program abort with "library … not found" while the shell looks fine.
 */
class TawcInstallerCriticalFilesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun rootfs(): File = tmp.newFolder("rootfs")

    private fun touch(root: File, rel: String) {
        File(root, rel).apply {
            parentFile.mkdirs()
            writeText("x")
        }
    }

    @Test
    fun emptyTreeIsNotCurrent() {
        assertFalse(TawcInstaller.criticalFilesPresent(rootfs()))
    }

    @Test
    fun allThreeFilesPresentIsCurrent() {
        val root = rootfs()
        touch(root, "usr/lib/hybris/libhybris/linker/q.so")
        touch(root, "usr/lib/hybris/libEGL.so.1.0.0")
        touch(root, "usr/share/glvnd/egl_vendor.d/00_libhybris.json")
        assertTrue(TawcInstaller.criticalFilesPresent(root))
    }

    @Test
    fun missingLinkerPluginIsNotCurrent() {
        val root = rootfs()
        touch(root, "usr/lib/hybris/libEGL.so.1.0.0")
        touch(root, "usr/share/glvnd/egl_vendor.d/00_libhybris.json")
        assertFalse(TawcInstaller.criticalFilesPresent(root))
    }
}