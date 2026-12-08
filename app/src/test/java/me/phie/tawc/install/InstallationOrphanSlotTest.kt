package me.phie.tawc.install

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * An install that failed before its first metadata write could leave an
 * empty `<distros>/<id>/` that is invisible in the UI yet still reserves
 * the label (notes/installation.md). These helpers are what the install
 * form and the service use to recognise and clear it.
 */
class InstallationOrphanSlotTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun emptyDirIsOrphan() {
        val dir = tmp.newFolder("sid")
        assertTrue(isEmptyOrphanSlot(dir))
    }

    @Test
    fun metadataMakesItAnInstallation() {
        val dir = tmp.newFolder("sid")
        File(dir, "metadata.json").writeText("{}")
        assertFalse(isEmptyOrphanSlot(dir))
    }

    @Test
    fun anyOtherContentIsNotAnOrphan() {
        val dir = tmp.newFolder("sid")
        File(dir, "rootfs").mkdirs()
        assertFalse(isEmptyOrphanSlot(dir))
    }

    @Test
    fun missingDirIsNotAnOrphan() {
        assertFalse(isEmptyOrphanSlot(File(tmp.root, "sid")))
    }

    @Test
    fun removeClearsOnlyOrphans() {
        val orphan = tmp.newFolder("sid")
        assertTrue(removeEmptyOrphanSlot(orphan))
        assertFalse(orphan.exists())

        val installed = tmp.newFolder("arch")
        File(installed, "metadata.json").writeText("{}")
        assertFalse(removeEmptyOrphanSlot(installed))
        assertTrue(installed.exists())
    }
}