package me.phie.tawc.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class EntryLauncherTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun execArgv0() {
        assertEquals("chatgpt", EntryLauncher.execArgv0("chatgpt --foo"))
        assertEquals("/usr/bin/x", EntryLauncher.execArgv0("  /usr/bin/x"))
        assertEquals("/opt/My App/run", EntryLauncher.execArgv0("\"/opt/My App/run\" --a"))
        assertEquals("a\"b", EntryLauncher.execArgv0("\"a\\\"b\""))
        assertNull(EntryLauncher.execArgv0("   "))
        assertNull(EntryLauncher.execArgv0("\"unterminated"))
    }

    /** Runs [guiCommand] for `app` through bash; returns the args `app` saw. */
    private fun argsSeen(
        chromium: Boolean,
        exec: String = "app --x",
        dsf: Float = 1f,
        zinkGpu: Boolean = false,
    ): String {
        val root = tmp.newFolder()
        val out = File(root, "args")
        val real = File(root, "opt/app/app").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\necho \"${'$'}{TAWC_T:+${'$'}TAWC_T }$*\" > '${out.path}'\n")
            setExecutable(true)
        }
        if (chromium) File(real.parentFile, "chrome_100_percent.pak").writeText("")
        val bin = File(root, "bin").apply { mkdirs() }
        Files.createSymbolicLink(File(bin, "app").toPath(), real.toPath())
        val script = "PATH=${bin.path}:/usr/bin:/bin; " +
            EntryLauncher.guiCommand(exec, deviceScaleFactor = dsf, zinkGpu = zinkGpu)
        val proc = ProcessBuilder("bash", "-c", script).start()
        assertEquals(0, proc.waitFor())
        return out.readText().trim()
    }

    @Test
    fun chromiumGetsNoSandbox() = assertEquals("--x --no-sandbox", argsSeen(chromium = true))

    @Test
    fun otherAppsUntouched() = assertEquals("--x", argsSeen(chromium = false))

    /** zink + Chromium with no explicit platform: X11 ozone, GPU EGL, touch. */
    @Test
    fun zinkChromiumGetsX11GpuFlags() = assertEquals(
        "--x --no-sandbox --use-gl=angle --use-angle=gl-egl --touch-events=enabled " +
            "--disable-gpu-rasterization --ozone-platform=x11 --disable-high-precision-scrolling",
        argsSeen(chromium = true, zinkGpu = true),
    )

    /** An explicit X11 entry keeps the existing DPR/scroll logic. */
    @Test
    fun zinkChromiumExplicitX11KeepsDprAndScroll() = assertEquals(
        "--x --ozone-platform=x11 --no-sandbox --force-device-scale-factor=3.0 " +
            "--disable-high-precision-scrolling --use-gl=angle --use-angle=gl-egl " +
            "--touch-events=enabled --disable-gpu-rasterization",
        argsSeen(
            chromium = true,
            exec = "app --x --ozone-platform=x11",
            dsf = 3f,
            zinkGpu = true,
        ),
    )

    /** An explicit Wayland entry is respected: GPU raster/touch, no X11. */
    @Test
    fun zinkChromiumExplicitWaylandKeepsWayland() = assertEquals(
        "--x --ozone-platform=wayland --no-sandbox --use-gl=angle --use-angle=gl-egl " +
            "--touch-events=enabled --disable-gpu-rasterization",
        argsSeen(
            chromium = true,
            exec = "app --x --ozone-platform=wayland",
            dsf = 3f,
            zinkGpu = true,
        ),
    )

    @Test
    fun zinkNonChromiumUntouched() =
        assertEquals("--x", argsSeen(chromium = false, zinkGpu = true))

    /** The preload only exists on the zink path. */
    @Test
    fun zinkGpuPreloadsLibhybrisVulkan() {
        val withGpu = EntryLauncher.guiCommand("app --x", zinkGpu = true)
        val withoutGpu = EntryLauncher.guiCommand("app --x")
        assertEquals(true, withGpu.contains("LD_PRELOAD=/usr/lib/hybris/libvulkan.so.1"))
        assertEquals(true, withGpu.contains("\${LD_PRELOAD:+:\$LD_PRELOAD}"))
        assertEquals(false, withoutGpu.contains("LD_PRELOAD="))
    }

    @Test
    fun chromiumX11GetsForcedDpr() = assertEquals(
        "--x --ozone-platform=x11 --no-sandbox --force-device-scale-factor=3.0 " +
            "--disable-high-precision-scrolling",
        argsSeen(chromium = true, exec = "app --x --ozone-platform=x11", dsf = 3f),
    )

    @Test
    fun chromiumWaylandKeepsServerScale() = assertEquals(
        "--x --ozone-platform=wayland --no-sandbox",
        argsSeen(chromium = true, exec = "app --x --ozone-platform=wayland", dsf = 3f),
    )

    @Test
    fun chromiumX11LegacyScrollNotDuplicated() = assertEquals(
        "--x --disable-high-precision-scrolling --ozone-platform=x11 --no-sandbox",
        argsSeen(
            chromium = true,
            exec = "app --x --disable-high-precision-scrolling --ozone-platform=x11",
        ),
    )

    @Test
    fun activationTokenExported() {
        val root = tmp.newFolder()
        val out = File(root, "env")
        val exec = "sh -c 'echo \"${'$'}XDG_ACTIVATION_TOKEN ${'$'}DESKTOP_STARTUP_ID\" > ${out.path}'"
        val proc = ProcessBuilder("bash", "-c", EntryLauncher.guiCommand(exec, "tok'1")).start()
        assertEquals(0, proc.waitFor())
        assertEquals("tok'1 tok'1", out.readText().trim())
    }

    /** The probe looks past an `env K=V` prefix in a packaged Exec. */
    @Test
    fun chromiumBehindEnvGetsNoSandbox() =
        assertEquals("v --x --no-sandbox", argsSeen(chromium = true, exec = "env TAWC_T=v app --x"))

    /** Store `env` is exported before Exec, quoted; bad names are skipped. */
    @Test
    fun entryEnvExported() {
        val root = tmp.newFolder()
        val out = File(root, "env")
        val exec = "sh -c 'echo \"${'$'}A|${'$'}B\" > ${out.path}'"
        val vars = mapOf("A" to "x y'z", "B" to "${'$'}HOME", "1BAD" to "q; touch ${root.path}/pwned")
        val proc = ProcessBuilder("bash", "-c", EntryLauncher.guiCommand(exec, null, vars)).start()
        assertEquals(0, proc.waitFor())
        assertEquals("x y'z|${'$'}HOME", out.readText().trim())
        assertEquals(false, File(root, "pwned").exists())
    }

    @Test
    fun graphicsAndPointerComeFromTheEntry() {
        val e = LauncherEntry("x", "x", "", "x", false, "", graphics = "cpu", pointer = "nonsense")
        assertEquals("cpu", EntryLauncher.graphicsFor(e)?.key)
        assertNull(EntryLauncher.pointerEmulationFor(e))
        assertNull(EntryLauncher.graphicsFor(e.copy(graphics = null)))
    }
}
