package me.phie.tawc

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class AppPathsTest {
    private lateinit var root: File
    private lateinit var paths: AppPaths

    @Before
    fun setUp() {
        root = File.createTempFile("tawc-paths", "").apply {
            delete()
            mkdirs()
        }
        paths = AppPaths(
            dataDir = File(root, "data"),
            filesDir = File(root, "files"),
            cacheDir = File(root, "cache"),
            shareDir = File(root, "share"),
            distrosDir = File(root, "distros"),
            xwaylandDir = File(root, "xwayland"),
            xkbDir = File(root, "xkb"),
        )
        paths.shareDir.mkdirs()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun audioEndpointUsesInstallId() {
        assertEquals("audio-out-sid", paths.audioOut("sid").name)
        assertEquals("audio-out-proot-arch", paths.audioOut("proot-arch").name)
    }

    @Test
    fun staleEndpointSweepOnlyMatchesAudioFiles() {
        File(paths.shareDir, "audio-out-sid").createNewFile()
        File(paths.shareDir, "audio-out-sid.pid").createNewFile()
        File(paths.shareDir, "wayland-0").createNewFile()
        val names = paths.audioOutEndpoints().map { it.name }.sorted()
        assertEquals(listOf("audio-out-sid", "audio-out-sid.pid"), names)
        assertTrue(paths.audioOutEndpoints().all { it.name.startsWith("audio-out-") })
    }
}