package me.phie.tawc.install

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards the two properties of the libhybris build the chroot GPU fix
 * relies on: the no-config fallback includes /system_ext (after
 * /system), and the deliberate empty default LD_LIBRARY_PATH
 * (f67c6de4) has not crept back.
 */
class LibhybrisFallbackSpecTest {

    private fun repoFile(path: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, path)
            if (f.exists()) return f
            dir = dir.parentFile
        }
        error("cannot locate $path from ${File("").absolutePath}")
    }

    @Test
    fun systemExtJoinsNoConfigFallbackAfterSystem() {
        val src = repoFile("deps/libhybris/hybris/common/q/linker.cpp").readText()
        val block = src
            .substringAfter("static const char* const kDefaultLdPaths[] = {")
            .substringBefore("};")
        val system = block.indexOf("kSystemLibDir")
        val systemExt = block.indexOf("kSystemExtLibDir")
        val vendor = block.indexOf("kVendorLibDir")
        assertTrue("missing kSystemLibDir", system >= 0)
        assertTrue("kSystemExtLibDir must follow kSystemLibDir", systemExt > system)
        assertTrue("vendor must stay after the system paths", vendor > systemExt)
    }

    @Test
    fun defaultHybrisLibraryPathStaysEmpty() {
        val script = repoFile("scripts/build-libhybris.sh").readText()
        assertTrue(
            "the system-first default must stay empty",
            script.contains("--with-default-hybris-ld-library-path=\n"),
        )
    }
}