package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class ChrootMounterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun bind(host: String, guest: String, ro: Boolean = false) =
        ExternalBind(hostPath = host, guestPath = guest, readOnly = ro)

    @Test
    fun rejectsOverlapWithBuiltInMounts() {
        assertNotNull(ChrootMounter.externalBindConflict(listOf(bind("/host", "/dev"))))
        assertNotNull(ChrootMounter.externalBindConflict(listOf(bind("/host", "/dev/foo"))))
        assertNotNull(ChrootMounter.externalBindConflict(listOf(bind("/host", "/usr/share"))))
        assertNotNull(ChrootMounter.externalBindConflict(listOf(bind("/host", "/tmp"))))
        assertNotNull(ChrootMounter.externalBindConflict(listOf(bind("/host", "/run"))))
    }

    @Test
    fun rejectsNestedUserBinds() {
        assertNotNull(
            ChrootMounter.externalBindConflict(
                listOf(bind("/a", "/home/a"), bind("/b", "/home/a/b")),
            ),
        )
        assertNotNull(
            ChrootMounter.externalBindConflict(
                listOf(bind("/a", "/home/a/b"), bind("/b", "/home/a")),
            ),
        )
    }

    @Test
    fun acceptsIndependentUserBinds() {
        assertNull(
            ChrootMounter.externalBindConflict(
                listOf(
                    bind("/storage/emulated/0", "/home/android"),
                    bind("/", "/android", ro = true),
                ),
            ),
        )
    }

    @Test
    fun rejectsBindWhoseTargetIsInsideTheHostSource() {
        val outer = tmp.newFolder("outer")
        val rootfs = File(outer, "rootfs").apply { mkdirs() }

        // Any ancestor of the rootfs would recursively include it.
        assertNotNull(ChrootMounter.hostBindProblem(rootfs, listOf(bind(outer.path, "/mnt"))))
        assertNotNull(ChrootMounter.hostBindProblem(rootfs, listOf(bind(outer.path, "/mnt/sub"))))
        // / is allowed but mounted non-recursively.
        assertNull(ChrootMounter.hostBindProblem(rootfs, listOf(bind("/", "/android"))))
        // Unrelated sources are fine.
        assertNull(ChrootMounter.hostBindProblem(rootfs, listOf(bind("/sdcard", "/home/android"))))
    }

    @Test
    fun rootHostBindIsNotRecursive() {
        val script = ChrootMounter.mountScript(
            rootfs = "/data/rootfs",
            tawcShare = "/data/share",
            externalBinds = listOf(bind("/", "/android", ro = true)),
            emulator = true,
        )
        assertTrue(script.contains("mount -o bind '/' \"\$BIND_DST\""))
        assertTrue(!script.contains("mount -o rbind '/' \"\$BIND_DST\""))
    }

    @Test
    fun rejectsGuestPathThroughSymlink() {
        val root = tmp.newFolder("rootfs")
        val outside = tmp.newFolder("outside")
        Files.createSymbolicLink(File(root, "home").toPath(), outside.toPath())

        assertNotNull(
            ChrootMounter.guestPathProblem(root, listOf(bind("/host", "/home/android"))),
        )
        assertNull(
            ChrootMounter.guestPathProblem(root, listOf(bind("/host", "/opt/data"))),
        )
    }

    @Test
    fun mountScriptEmitsRbindAndReadOnlyRemount() {
        val script = ChrootMounter.mountScript(
            rootfs = "/data/rootfs",
            tawcShare = "/data/share",
            andoHostDir = null,
            externalBinds = listOf(
                bind("/storage/emulated/0", "/home/android"),
                bind("/", "/android", ro = true),
                bind("/host with 'quote'", "/root/host dir"),
            ),
            emulator = true,
        )

        // Writable bind: plain toybox rbind at the final guest path.
        assertTrue(script.contains("mount -o rbind '/storage/emulated/0' \"\$BIND_DST\""))
        assertTrue(script.contains("BIND_DST=\"\$ROOTFS\"'/home/android'"))
        assertTrue(script.contains("mkdir -p \"\$BIND_DST\""))
        // Read-only bind: also an rw toybox rbind at the final path,
        // then the guest remounts the whole tree ro (toybox can't).
        assertTrue(script.contains("BIND_DST=\"\$ROOTFS\"'/android'"))
        assertTrue(script.contains("mount -o bind '/' \"\$BIND_DST\""))
        assertTrue(script.contains("chroot \"\$ROOTFS\" /bin/sh -s <<'TAWC_RO_BINDS'"))
        // The remount loop covers the bind root and every rbind child.
        assertTrue(script.contains("awk -v d='/android'"))
        assertTrue(script.contains("index(\$5, d \"/\") == 1"))
        assertTrue(script.contains("mount -o remount,bind,ro \"\$m\""))
        // Shell-quoted host path with a space and a single quote.
        assertTrue(script.contains("'/host with '\\''quote'\\'''"))
    }

    @Test
    fun mountScriptHasNoUserBindsByDefault() {
        val script = ChrootMounter.mountScript("/data/rootfs", "/data/share", emulator = true)
        assertTrue(!script.contains("TAWC_RO_BINDS"))
        assertTrue(!script.contains("mount -o rbind"))
        assertTrue(!script.contains("mount --rbind"))
    }

    @Test
    fun mountScriptParsesAsSh() {
        val script = ChrootMounter.mountScript(
            rootfs = "/data/rootfs",
            tawcShare = "/data/share",
            andoHostDir = "/data/ando",
            externalBinds = listOf(
                bind("/storage/emulated/0", "/home/android"),
                bind("/", "/android", ro = true),
            ),
            emulator = false,
            libhybrisDir = "/data/files/libhybris",
        )
        val file = tmp.newFile("mounts.sh")
        file.writeText(script)
        val proc = ProcessBuilder("sh", "-n", file.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, proc.waitFor())
    }

    @Test
    fun nonEmulatorScriptBindsConfigAndChecksApexContents() {
        val script = ChrootMounter.mountScript(
            rootfs = "/data/rootfs",
            tawcShare = "/data/share",
            emulator = false,
            libhybrisDir = "/data/files/libhybris",
        )
        // Single-file bind of the boot-generated config, not the
        // /linkerconfig directory.
        assertTrue(script.contains("mount --bind /linkerconfig/ld.config.txt"))
        // The old directory bind is not reintroduced.
        assertTrue(!script.contains("\$ROOTFS/linkerconfig"))
        // Apex submounts are judged by content, not directory existence.
        assertTrue(script.contains("/apex/com.android.vndk.v*"))
        assertTrue(script.contains("ls -A \"\$ROOTFS/apex/\$apex/lib64\""))
        // Preflight exists and is host-gated.
        assertTrue(script.contains("tawc-preflight: MISSING"))
        assertTrue(script.contains("tawc-preflight: mounts under"))
        assertTrue(script.contains("TAWC_SPAWN_DIAG"))
        assertTrue(script.contains("/data/files/libhybris/libhybris/linker/q.so"))
    }

    @Test
    fun emulatorScriptSkipsLibhybrisPreflightButStillBindsConfig() {
        val script = ChrootMounter.mountScript(
            rootfs = "/data/rootfs",
            tawcShare = "/data/share",
            emulator = true,
            libhybrisDir = "/data/files/libhybris",
        )
        assertTrue(script.contains("mount --bind /linkerconfig/ld.config.txt"))
        assertTrue(!script.contains("tawc-preflight"))
    }

    @Test
    fun noLibhybrisAssetMeansNoPreflight() {
        val script = ChrootMounter.mountScript(
            rootfs = "/data/rootfs",
            tawcShare = "/data/share",
            emulator = false,
            libhybrisDir = null,
        )
        assertTrue(!script.contains("tawc-preflight"))
    }
}