package me.phie.tawc.install

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProotArgvTest {

    private fun argv(binds: List<ExternalBind>) = ProotMethod.buildArgv(
        prootBin = "/bin/proot",
        rootfs = "/data/rootfs",
        andoHostDir = null,
        sysdata = emptyList(),
        devShmDir = "/data/shm",
        tawcShare = "/data/share",
        externalBinds = binds,
    )

    @Test
    fun externalBindsPrecedeEveryBuiltIn() {
        val a = argv(listOf(ExternalBind("/storage/emulated/0", "/home/android")))
        val user = a.indexOf("/storage/emulated/0:/home/android")
        val dev = a.indexOf("/dev")
        val x11 = a.indexOf("/data/share/xtmp/.X11-unix:/tmp/.X11-unix")
        assertTrue(user > 0)
        assertEquals(listOf("-b", "/storage/emulated/0:/home/android"), a.subList(user - 1, user + 1))
        // proot resolves an equal guest path by "last binding wins", so
        // user binds must be emitted before the built-ins.
        assertTrue(user < dev)
        assertTrue(user < x11)
    }

    @Test
    fun readOnlyBindCarriesTheRoSuffix() {
        val a = argv(listOf(ExternalBind("/", "/android", readOnly = true)))
        val user = a.indexOf("/:/android:ro")
        assertTrue(user > 0)
        assertEquals(listOf("-b", "/:/android:ro"), a.subList(user - 1, user + 1))
    }

    @Test
    fun writableBindKeepsTheTwoFieldForm() {
        val a = argv(listOf(ExternalBind("/host", "/guest")))
        val user = a.indexOf("/host:/guest")
        assertTrue(user > 0)
        assertEquals(listOf("-b", "/host:/guest"), a.subList(user - 1, user + 1))
    }
}