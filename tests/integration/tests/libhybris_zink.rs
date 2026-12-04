//! Tests for the LibhybrisZink path: distro Mesa + Zink (Gallium driver
//! translating GL/GLES to Vulkan), routed through libhybris's libvulkan
//! as the only Vulkan ICD. Every spawn pins
//! [`GraphicsBackend::LibhybrisZink`] so the user's persisted Settings
//! pick can't leak in.
//!
//! Representative subset — not a full mirror of `libhybris::`. The TLS /
//! dlopen regression coverage lives there; here we just confirm the
//! stack is plumbed correctly: Vulkan still hits libhybris, and GL
//! hits Zink (not the silent llvmpipe fallback).
//!
//! The GL/Zink path needs the vendor Vulkan to expose
//! `VK_KHR_dynamic_rendering` and friends (Vulkan 1.3). The Adreno 830
//! / vendor Vulkan 1.3.284 passes and the backend is supported there.
//! Older test devices — OnePlus 9 / Adreno 660v2 and Pixel 4a /
//! Adreno 618 (both Vulkan 1.1.128) — still fail Zink's feature gate,
//! so the GL tests stay `#[ignore]`d and are run explicitly with
//! `cargo test -- --ignored` on Vulkan-1.3 hardware. The Mesa patches
//! (`deps/mesa-patches/mesa/06-*` / `07-*`) are the plumbing.
//!
//! libhybris is aarch64-only in tawc. `scripts/run-integration-tests.sh`
//! marks the active tests in this module ignored on x86 devices.

use std::time::{Duration, Instant};

use tawc_integration::helpers::{
    assert_client_animating, assert_compositor_clean, launch_and_wait_for_ahb,
    TIMEOUT,
};
use tawc_integration::rootfs_process::RootfsProcess;
use tawc_integration::{adb, compositor, rootfs, GraphicsBackend};

const BACKEND: GraphicsBackend = GraphicsBackend::LibhybrisZink;

const WESTON_LAUNCH_TIMEOUT: Duration = Duration::from_secs(15);

/// `vulkaninfo --summary` must still report libhybris's Android Vulkan
/// driver — LibhybrisZink keeps libhybris as the only ICD via
/// `VK_ICD_FILENAMES`, exactly so Zink can dispatch into it. Same
/// physical device the `Libhybris` backend sees.
#[test]
#[cfg_attr(
    tawc_skip_libhybris_on_target,
    ignore = "libhybris-zink skipped on x86 device"
)]
fn test_vulkaninfo_loads_android_driver() {
    tawc_integration::helpers::test_init();

    let out = adb::rootfs_run_with(BACKEND, "vulkaninfo --summary")
        .expect("failed to run vulkaninfo in chroot");
    assert!(
        out.status.success(),
        "vulkaninfo exited non-zero: status={:?}\nstdout:\n{}\nstderr:\n{}",
        out.status,
        String::from_utf8_lossy(&out.stdout),
        String::from_utf8_lossy(&out.stderr)
    );

    let stdout = String::from_utf8_lossy(&out.stdout);
    assert!(
        stdout.contains("VK_KHR_wayland_surface"),
        "VK_KHR_wayland_surface not advertised — VK_ICD_FILENAMES didn't \
         point at libhybris's libvulkan, or vulkanplatform_wayland.so \
         didn't load?\nstdout:\n{stdout}"
    );
    assert!(
        stdout.contains("driverID") && stdout.contains("DRIVER_ID_"),
        "no Vulkan physical device reported\nstdout:\n{stdout}"
    );
}

/// `eglinfo -B` under LibhybrisZink must report Zink as the GLES
/// renderer. The silent-failure mode this guards against is Mesa
/// falling back to `llvmpipe` when Zink can't init — usually because
/// libhybris's Vulkan is missing a required feature (descriptor
/// indexing, sync2, dynamic_rendering, …). Catching it here is the
/// whole point.
///
/// Expected to fail on devices whose vendor Adreno Vulkan is below
/// 1.3 — see module doc. Runs unconditionally so a future device with
/// a current Adreno driver lights up the path.
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_eglinfo_reports_zink_renderer() {
    tawc_integration::helpers::test_init();

    let out = adb::rootfs_run_with(BACKEND, "eglinfo -B")
        .expect("failed to run eglinfo in chroot");
    let stdout = String::from_utf8_lossy(&out.stdout);

    assert!(
        stdout.contains("OpenGL ES profile renderer:"),
        "no GLES renderer reported — driver init failed?\nstdout:\n{stdout}\nstderr:\n{}",
        String::from_utf8_lossy(&out.stderr)
    );
    assert!(
        !stdout.contains("llvmpipe"),
        "LibhybrisZink fell back to llvmpipe — Zink failed to init. \
         Likely a Vulkan feature gap on libhybris's side (descriptor \
         indexing, sync2, …). See notes/libhybris-zink.md \"Risks\".\n\
         stdout:\n{stdout}"
    );
    assert!(
        stdout.contains("Zink"),
        "GL_RENDERER does not mention Zink — MESA_LOADER_DRIVER_OVERRIDE \
         didn't reach the child, or libhybris's libEGL shadowed the \
         distro libglvnd via the 00_libhybris.json vendor entry \
         (__EGL_VENDOR_LIBRARY_FILENAMES should pin Mesa's 50_mesa.json).\n\
         stdout:\n{stdout}"
    );
    assert!(
        !stdout.contains("Android META-EGL"),
        "LibhybrisZink loaded libhybris's libEGL shim — \
         __EGL_VENDOR_LIBRARY_FILENAMES leak, or LD_LIBRARY_PATH put \
         libhybris ahead of distro Mesa.\nstdout:\n{stdout}"
    );
}

/// `weston-simple-egl` is the canonical "GL hits Zink" probe: a tiny
/// EGL+GLES client with no Vulkan path at all, so the renderer
/// selection is unambiguous. Under LibhybrisZink, `eglInitialize`
/// goes Mesa libEGL → Zink → libhybris Vulkan; a Zink init failure
/// (every Vulkan-1.1 device) makes `eglInitialize` fail and the
/// client asserts out before mapping a window, so the AHB assertion
/// catches it.
///
/// Note: `gtk4-widget-factory` does **not** work as a Zink probe.
/// Modern GTK4's default GSK renderer is Vulkan; even with
/// `GSK_RENDERER=ngl` set, GSK silently falls back to its Vulkan
/// renderer when GL init fails, and goes straight to libhybris's
/// libvulkan, bypassing Zink. The test passes (an AHB lands) but
/// proves nothing about Zink.
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_weston_simple_egl_renders_via_ahb() {
    tawc_integration::helpers::test_init();
    let mut app = launch_and_wait_for_ahb(
        BACKEND,
        "weston-simple-egl",
        "weston-simple-egl",
        WESTON_LAUNCH_TIMEOUT,
    );

    let state = compositor::query_state(TIMEOUT)
        .expect("Failed to query compositor state while weston-simple-egl running");
    assert!(
        state.toplevels >= 1,
        "Compositor should see at least 1 toplevel, got {:?}",
        state
    );

    assert_client_animating("weston-simple-egl", Duration::from_millis(1500), 10);

    app.stop().expect("weston-simple-egl failed to stop cleanly");
    assert_compositor_clean();
}

/// EGL-on-X11 through Zink: with `LIBGL_KOPPER_DRI2=1` Mesa's X11
/// platform takes the Kopper path (no DRI3/render node) and presents
/// through libhybris's `vkCreateXcbSurfaceKHR` -> X11NativeWindow ->
/// TAWC-DRI. `eglinfo -p x11` pins the X11 platform so the Wayland
/// section can't mask a broken X11 init.
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_eglinfo_x11_reports_zink_renderer() {
    tawc_integration::helpers::test_init();

    let out = adb::rootfs_run_with(BACKEND, "DISPLAY=:0 eglinfo -B -p x11 -a glcore")
        .expect("failed to run eglinfo -p x11 in chroot");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);

    assert!(
        out.status.success(),
        "eglinfo -p x11 exited non-zero: {:?}\nstdout:\n{stdout}\nstderr:\n{stderr}",
        out.status.code()
    );
    assert!(
        stdout.to_lowercase().contains("x11 platform"),
        "eglinfo didn't report the X11 platform — Mesa-Zink was built \
         without -Dplatforms=x11?\nstdout:\n{stdout}\nstderr:\n{stderr}"
    );
    assert!(
        stdout.to_lowercase().contains("zink"),
        "X11 EGL renderer is not Zink — LIBGL_KOPPER_DRI2 / \
         TAWC_ZINK_RGBA_WINDOW didn't reach the child, or Zink failed to \
         init.\nstdout:\n{stdout}\nstderr:\n{stderr}"
    );
    assert!(
        !stdout.contains("llvmpipe"),
        "X11 EGL fell back to llvmpipe.\nstdout:\n{stdout}"
    );
    assert!(
        !stdout.contains("Android META-EGL"),
        "X11 EGL loaded libhybris's libEGL instead of Mesa-Zink.\nstdout:\n{stdout}"
    );
}

/// Sustained GLES frames on X11 through Zink: the compositor must keep
/// importing AHBs at the host size (`last_wlegl_format == 1`). This is
/// the frame-pacing / buffer-release regression net for the Kopper X11
/// path, which uses async present (unlike Wayland).
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_es2gears_x11_renders_via_ahb_zink() {
    tawc_integration::helpers::test_init();

    let before = compositor::query_state(TIMEOUT)
        .expect("query compositor state before es2gears_x11 (zink)");
    let mut app = RootfsProcess::spawn_with(
        BACKEND,
        "DISPLAY=:0 es2gears_x11 > /dev/null 2>&1",
    )
    .expect("spawn es2gears_x11 (zink)");

    let deadline = Instant::now() + Duration::from_secs(25);
    loop {
        let state = compositor::query_state(TIMEOUT).expect("query compositor state");
        let create_count = state
            .wlegl_create_buffer_total
            .saturating_sub(before.wlegl_create_buffer_total);
        if create_count >= 100
            && state.last_wlegl_width == state.x11_client_size().0
            && state.last_wlegl_height == state.x11_client_size().1
        {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "es2gears_x11 (zink) pipe never got healthy: {create_count} \
             AHB imports, last AHB {}x{} vs X11 client {}x{}. A zero-ish \
             count means EGL init failed (Mesa X11 platform missing) or \
             the X11 surface never reached TAWC-DRI. before={before:?} \
             state={state:?}",
            state.last_wlegl_width,
            state.last_wlegl_height,
            state.x11_client_size().0,
            state.x11_client_size().1,
        );
        std::thread::sleep(Duration::from_millis(200));
    }

    app.stop()
        .expect("es2gears_x11 (zink) crashed or failed to stop cleanly");
    assert_compositor_clean();
}

/// The X11 swapchain must use R8G8B8A8 (VkFormat 37), not the BGRA
/// config the X visual masks would normally select. A BGRA VkImage over
/// the vendor WSI's RGBA_8888 AHB hangs the Adreno GPU; the trace also
/// proves sustained presents with no VK_ERROR_DEVICE_LOST.
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_es2gears_x11_zink_swapchain_format() {
    tawc_integration::helpers::test_init();

    let out = adb::rootfs_run_with(
        BACKEND,
        "DISPLAY=:0 TAWC_VK_TRACE=1 timeout -k 3 8 es2gears_x11",
    )
    .expect("failed to run es2gears_x11 with TAWC_VK_TRACE");
    let stderr = String::from_utf8_lossy(&out.stderr);
    let stdout = String::from_utf8_lossy(&out.stdout);

    assert!(
        stderr.contains("vkCreateSwapchainKHR"),
        "no swapchain trace — TAWC_VK_TRACE didn't reach libhybris's libvulkan?\n\
         stdout:\n{stdout}\nstderr:\n{stderr}"
    );
    assert!(
        stderr.contains("format=37"),
        "X11 swapchain is not R8G8B8A8 (37). Patch 07 should force \
         RGBA/RGBX window configs.\nstderr (first 4000 bytes):\n{}",
        &stderr[..stderr.len().min(4000)]
    );
    assert!(
        !stderr.contains("format=44"),
        "X11 swapchain used B8G8R8A8 (44) — the Adreno hang configuration.\n\
         stderr (first 4000 bytes):\n{}",
        &stderr[..stderr.len().min(4000)]
    );
    assert!(
        !stderr.contains("DEVICE_LOST"),
        "Zink hit VK_ERROR_DEVICE_LOST on the X11 path.\n\
         stderr (first 4000 bytes):\n{}",
        &stderr[..stderr.len().min(4000)]
    );
    let presents = stderr.matches("vkQueuePresentKHR -> 0").count();
    assert!(
        presents >= 50,
        "only {presents} successful presents in 8s — X11 Zink isn't \
         sustaining frames.\nstderr (first 4000 bytes):\n{}",
        &stderr[..stderr.len().min(4000)]
    );
}

/// Desktop OpenGL (not GLES) on X11: a GLSL 330 core triangle through
/// EGL + Zink must report the Zink renderer and keep shipping AHBs.
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_desktop_gl33_x11_renders_via_zink() {
    tawc_integration::helpers::test_init();

    let bin = rootfs::ensure_eglgl33_x11_test().expect("build eglgl33-x11-test");
    let before = compositor::query_state(TIMEOUT)
        .expect("query compositor state before eglgl33-x11-test");
    let out = adb::rootfs_run_with(
        BACKEND,
        &format!("DISPLAY=:0 TAWC_GL33_FRAMES=120 {bin}"),
    )
    .expect("run eglgl33-x11-test");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);

    assert!(
        out.status.success(),
        "eglgl33-x11-test exited non-zero: {:?}\nstdout:\n{stdout}\nstderr:\n{stderr}",
        out.status.code()
    );
    assert!(
        stdout.contains("eglgl33-x11-test: OK"),
        "desktop GL 3.3 client didn't reach its OK line.\nstdout:\n{stdout}\nstderr:\n{stderr}"
    );
    assert!(
        stdout.contains("Core Profile"),
        "context isn't a desktop GL core profile.\nstdout:\n{stdout}"
    );
    assert!(
        stdout.to_lowercase().contains("zink"),
        "GL_RENDERER doesn't mention Zink.\nstdout:\n{stdout}"
    );

    let after = compositor::query_state(TIMEOUT)
        .expect("query compositor state after eglgl33-x11-test");
    assert!(
        after.wlegl_create_buffer_total > before.wlegl_create_buffer_total
            && after.last_wlegl_format == 1,
        "compositor never imported an AHB from the desktop GL X11 client. \
         before={before:?} after={after:?}"
    );
    assert_compositor_clean();
}

/// Surfaceless EGL must initialize with Zink when there is no `/dev/dri`
/// (patch 08). Chromium's Wayland-ozone GPU process depends on this: it
/// asks ANGLE for a GBM/surfaceless offscreen display. Before the patch
/// `eglinfo -p surfaceless` failed with EGL_NOT_INITIALIZED.
#[test]
#[ignore = "requires Vulkan 1.3; run with --ignored on Zink-capable hardware"]
fn test_eglinfo_surfaceless_reports_zink() {
    tawc_integration::helpers::test_init();

    let out = adb::rootfs_run_with(BACKEND, "eglinfo -B -p surfaceless -a glcore")
        .expect("failed to run eglinfo -p surfaceless in chroot");
    let stdout = String::from_utf8_lossy(&out.stdout);
    let stderr = String::from_utf8_lossy(&out.stderr);

    assert!(
        out.status.success(),
        "eglinfo -p surfaceless exited non-zero: {:?}\nstdout:\n{stdout}\nstderr:\n{stderr}",
        out.status.code()
    );
    assert!(
        stdout.to_lowercase().contains("surfaceless platform"),
        "eglinfo didn't report the surfaceless platform.\nstdout:\n{stdout}\nstderr:\n{stderr}"
    );
    assert!(
        stdout.to_lowercase().contains("zink"),
        "surfaceless EGL renderer is not Zink — patch 08's zink/kopper \
         no-DRM fallback didn't engage?\nstdout:\n{stdout}\nstderr:\n{stderr}"
    );
    assert!(
        !stdout.contains("llvmpipe"),
        "surfaceless EGL fell back to llvmpipe.\nstdout:\n{stdout}"
    );
    assert!(
        !stdout.contains("Android META-EGL"),
        "surfaceless EGL loaded libhybris's libEGL instead of Mesa-Zink.\nstdout:\n{stdout}"
    );
}
