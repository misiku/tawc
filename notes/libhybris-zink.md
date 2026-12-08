# libhybris + Zink backend

**Status: supported on Vulkan 1.3 hardware.** Windowed GL works on
**Wayland and X11 (EGL)**. On OnePlus Pad 2 (Adreno 830, vendor Vulkan
1.3.284) Zink initializes and presents through the Android-WSI AHB
swapchain; `es2gears_wayland`, `glmark2-es2-wayland`, `es2gears_x11`
and desktop GL 3.3 clients run without faults now that the window EGL
config is RGBA-ordered (see "Device findings (2026-12-04)" and "EGL on
X11" below). GLX is not supported. The suite's Zink tests stay
`#[ignore]`d so the shared device matrix (which still includes Vulkan
1.1 phones) doesn't fail; run them with `cargo test -- --ignored` (or
`scripts/run-integration-tests.sh … -- --ignored`) on a Vulkan-1.3
device. Older Vulkan 1.1 Adreno devices still fail Zink's feature gate
before rendering (see "Device findings" below).

Four fixes were needed to get this far: the Mesa patch selects the
software EGLDevice on the no-DRM Kopper path, libhybris's Vulkan
Wayland surface creation waits for the complete `android_wlegl` registry
roundtrip instead of stopping at the first dispatched event, the Mesa
Wayland platform exposes only RGBA-ordered window EGL configs, and the
Mesa X11 platform does the same for Kopper (the vendor WSI allocates
every AHB as `RGBA_8888`; a BGRA VkImage over that buffer hangs the
Adreno GPU). All are documented under "Device findings (2026-12-04)"
and "EGL on X11 (Kopper)". A fifth fix (patch 10, below) makes SDL2
Wayland clients work: Mesa rejected their `EGL_PRESENT_OPAQUE_EXT`
window surface because tawc's `wl_shm` does not advertise the opaque
variant of the RGBA config.

Hands the chroot the distro's own libglvnd-fronted libGL/libGLES, with
**our patched Mesa** (`deps/mesa-patches/mesa/06-tawc-zink-nokms.patch`)
shadowed in front via `LD_LIBRARY_PATH=/usr/lib/mesa-zink/`. Mesa picks
**Zink** as the only Gallium driver, and Zink dlopens libhybris's
`libvulkan.so.1` (via a sibling shim at `/usr/lib/hybris-vulkan-only/`)
to drive GL → SPIR-V → Vulkan → libhybris-Vulkan-WSI → AHB present.
The existing `Hybris` backend stays untouched as the GLES fast path.

## Why

`Hybris` is GLES-only; desktop-GL apps (kitty, alacritty, supertuxkart,
anything with `#version 140` shaders) fail to render. The `gl-shims/`
trick papers over linkage but can't make a GLES driver run desktop-GL
shaders. A retired plan (`desktop-gl-dispatch.md`, deleted 2026-07-06;
see "Relationship to the retired dispatcher plan" below) proposed a
per-context dispatcher in libhybris's libEGL — ~1k LOC of new C with a
long bug tail.

Zink translates desktop GL *and* GLES to Vulkan inside Mesa. If we
route that Vulkan back through libhybris-vulkan (which already works
end-to-end for native Vulkan apps), we get desktop GL with no new C
code — only a tiny Mesa patch + config. The cost is GLES regression:
GLES apps go through Zink instead of straight libhybris GLES, which is
single-digit % overhead on most workloads. That's the whole tradeoff.

## Stack

```
GL/GLES app
  └─ libGL.so.1 / libEGL.so.1 / libGLESv2.so.2  →  distro libglvnd-fronted
       └─ libEGL_mesa.so.0                       →  /usr/lib/mesa-zink/  (our patched Mesa)
            └─ Gallium → Zink → SPIR-V
                 └─ libvulkan.so.1               →  /usr/lib/hybris-vulkan-only/  (symlink → libhybris)
                      └─ libhybris's libvulkan
                           └─ android_dlopen → Adreno Vulkan
                                └─ vkQueuePresentKHR → libhybris WSI
                                     → android_wlegl AHB → wl_surface.attach
```

**No DRM, no dmabuf anywhere.** Mesa's normal GL Wayland WSI (which
wants dmabuf) is sidestepped via Mesa's **Kopper** path: `eglSwapBuffers`
becomes `vkQueuePresentKHR` on a libhybris-vulkan swapchain, so
libhybris's existing AHB-based WSI does presentation. Same WSI native
Vulkan apps use today.

## The Mesa patch

`deps/mesa-patches/mesa/06-tawc-zink-nokms.patch` (~20 lines in
`src/egl/drivers/dri2/platform_wayland.c`). What it does:

1. After `dri2_initialize_wayland_drm()` fails (which it always does on
   us — no `/dev/dri/`), if `Options.Zink` is set (which
   `MESA_LOADER_DRIVER_OVERRIDE=zink` makes happen), call
   `dri2_initialize_wayland_swrast()` instead of returning false. The
   swrast init already supports `driver_name = "zink"` and Kopper at
   line ~3210 — it's just unreachable through stock Mesa's dispatcher
   because `eglapi.c`'s retry logic resets `Options.Zink = false`
   before the last-resort swrast call.
2. Force `fd_render_gpu = -1` before the swrast call so Kopper takes
   the no-DRM path. Stock surfaceless's `surfaceless_probe_device_sw`
   does the same thing — without it, `dri2_create_screen` passes the
   calloc default of 0 to `driCreateNewScreen3` and Kopper does DRM
   ioctls on stdin.

That's the whole patch. Everything else Mesa needs to make Zink work
without `/dev/dri/` already exists in upstream — the `kopper_init_screen`
→ `pipe_loader_vk_probe_dri` → `zink_create_screen` chain handles
`screen->fd == -1` cleanly.

The patch has a second hunk (2026-12-04): `dri2_initialize_wayland_swrast`
calls `dri2_setup_device(disp, ForceSoftware || fd_render_gpu < 0)`.
With `fd_render_gpu = -1` and `ForceSoftware = false`, the hardware
branch of `dri2_setup_device` cannot find a render fd and fails with
`DRI2: failed to setup EGLDevice`; release builds compile out the assert
that would otherwise point at it. Passing `software = true` selects the
same `_eglFindDevice(-1, true)` software EGLDevice that
`surfaceless_probe_device_sw` uses. Zink's own feature-gate messages are
also `debug_printf`, compiled out with `-DMESA_DEBUG=0`, which is why the
failure was silent.

### SDL2 windows and `EGL_PRESENT_OPAQUE_EXT`

`deps/mesa-patches/mesa/10-tawc-zink-present-opaque.patch`. SDL2
(>= 2.0.18) sets `EGL_PRESENT_OPAQUE_EXT` on ordinary Wayland windows
when the EGL implementation advertises `EGL_EXT_present_opaque`. Mesa's
Wayland platform then requires the compositor to advertise the opaque
pair of the chosen visual (`XBGR8888` for the `ABGR8888` RGBA configs
patch 06 exposes) and a common modifier before creating the window
surface (`dri2_wl_create_window_surface`). tawc's `wl_shm` advertises
only `ARGB8888`/`XRGB8888` (Smithay's mandatory formats), so
`eglCreateWindowSurface` failed with `EGL_BAD_MATCH: Unsupported opaque
format` and `SDL_CreateWindow` returned NULL. SuperTuxKart died in
Irrlicht device init:

```
[fatal] irr_driver: Couldn't initialise irrlicht device. Quitting.
```

The check only guards wl_shm/dmabuf presentation; the Kopper-Zink window
is presented through libhybris's Vulkan WSI as an RGBA_8888 AHB, which
is always opaque. Patch 10 skips the check when `dri2_dpy->kopper` and
`TAWC_ZINK_RGBA_WINDOW` are set. Verified with a minimal SDL2 probe
(desktop GL 4.6 core and GLES 3.2 contexts both create on the zink
backend) and STK (menu renders, `surfaces_wlegl=1`,
`last_wlegl_format=1`, frames advance).

## What ships

- Our patched Mesa stack, cross-built by `scripts/build-mesa-gfxstream.sh`:
  - `libEGL_mesa.so.0` (the patched EGL vendor lib)
  - `libgallium-<ver>.so` (with Zink baked in)
  - `libgbm.so.1` (libEGL_mesa NEEDs it; never actually exercised on
    the Kopper path)
  - soname symlinks for all three
- Tarred into `assets/mesa-zink/<abi>/mesa-zink.tar` by Gradle's
  `packMesaZink<Abi>`, extracted to `<filesDir>/mesa-zink/` by
  `CompositorService.ensureMesaZinkExtracted`, exposed in each rootfs at
  `/usr/lib/mesa-zink/` — RO bind under tawcroot, `MesaZinkInstallProvider`
  copy under proot/chroot (notes/installation.md "Copy vs bind").
- Mesa-with-Zink at runtime: distro Mesa is what's already in `/usr/lib/`,
  ours layers on top via `LD_LIBRARY_PATH`.

Always shipped alongside libhybris and gfxstream-vk: same logic as the
gfxstream provider — toggling `GraphicsBackend` is an env change, not a
manifest change. Free under tawcroot (one bind of the shared extract);
~20 MB per rootfs under proot/chroot, which copy.

## Build-time flag

`-PtawcGraphics=libhybris,gfxstream,cpu` (i.e. omit `libhybris-zink`)
disables this backend at build time. Effect:

- `scripts/build-mesa-gfxstream.sh` skips the Mesa-Zink configure +
  ninja step (still builds the gfxstream-vk Vulkan ICD). Saves the
  bulk of the Mesa cross-build (~3-5 min on a cold `scripts/build-app.sh`).
- Gradle's `packMesaZink<Abi>` becomes a `Delete` task that wipes the
  `app/src/main/assets/mesa-zink/<abi>/` dir — so flipping the flag
  back and forth doesn't leave a stale tarball in the source tree.
- `BuildConfig.GRAPHICS_LIBHYBRIS_ZINK_ENABLED = false`. Read at
  runtime by `me.phie.tawc.install.EnabledGraphicsBackends`. The
  Settings UI iterates `EnabledGraphicsBackends.enabled` (filtered
  view of `GraphicsBackend.entries`), so `LIBHYBRIS_ZINK` simply
  doesn't appear. `MesaZinkInstallProvider.entries()` short-circuits
  to an empty list (no install attempt, no misleading "asset missing"
  log line on every startup). `Settings.fromKeyOrDefault` falls back
  to `GraphicsBackend.DEFAULT` for any persisted pref that resolves
  to a disabled backend, so an APK downgrade from
  zink-enabled → zink-disabled doesn't strand the user on a backend
  that no longer exists.

Default (`-PtawcGraphics` unset) ships all four backends.
`scripts/build-release-apk.sh` ships `libhybris,libhybris-zink,cpu`
(gfxstream stays dev-only). The other three (`libhybris`, `gfxstream`,
`cpu`) always compile in regardless of the flag — their footprint is
negligible and the gate just hides them from the Settings picker when
they're omitted from the list.

## Env (`RootfsEnv.LIBHYBRIS_ZINK`)

- `LD_LIBRARY_PATH=/usr/lib/mesa-zink:/usr/lib/hybris-vulkan-only` —
  ours wins over distro Mesa AND libhybris's libEGL/libGLES.
- `MESA_LOADER_DRIVER_OVERRIDE=zink` — flips `Options.Zink=true` in
  Mesa's EGL init.
- `__EGL_VENDOR_LIBRARY_FILENAMES=/usr/share/glvnd/egl_vendor.d/50_mesa.json`
  — libhybris's `00_libhybris.json` vendor JSON would otherwise win
  libglvnd's lex-order scan and route libEGL to libhybris's GLES-only
  libEGL, bypassing Zink. Pin Mesa as the only vendor.
- `TAWC_ZINK_RGBA_WINDOW=1` — makes our Mesa patch expose RGBA-ordered
  EGL configs and give only those `EGL_WINDOW_BIT`. The vendor Android
  WSI behind libhybris always allocates the AHB swapchain buffer as
  `HAL_PIXEL_FORMAT_RGBA_8888` (its `vkGetPhysicalDeviceSurfaceFormatsKHR`
  list has no BGRA), while Wayland EGL's default 32-bit window config is
  BGRA. Zink rendering a `B8G8R8A8` VkImage over an RGBA_8888 buffer
  hangs the Adreno blob after a few frames (`VK_ERROR_DEVICE_LOST`,
  KGSL "GPU hang detected", no page faults); `R8G8B8A8` presents
  indefinitely.
- `LIBGL_KOPPER_DRI2=1` — X11 EGL only: forces Mesa's X11 platform onto
  Kopper-Zink and skips the DRI3/render-device probes, so no `/dev/dri`
  is needed. Harmless on Wayland.
- No `HYBRIS_EGLPLATFORM` / `GDK_GL` — libhybris's libEGL never gets
  loaded on this path, and Zink supports desktop GL so GDK doesn't
  need pinning to GLES.

## EGL on X11 (Kopper)

X11 EGL goes through the same Zink + libhybris stack as Wayland, but
with a different WSI: Mesa X11 EGL -> Kopper -> libhybris
`vkCreateXcbSurfaceKHR`/`vkCreateXlibSurfaceKHR` -> `X11NativeWindow` ->
TAWC-DRI -> compositor. No GLAMOR, no DRI3, no `/dev/dri`.

Build requirements (`scripts/build-mesa-gfxstream.sh`):

- `-Dplatforms=x11,wayland -Degl-native-platform=x11`. The platform
  order matters: `_EGL_NATIVE_PLATFORM` defaults to `platforms[0]`, and
  `eglGetDisplay(Display*)` only auto-detects Wayland/GBM. With
  wayland first, stock X11 EGL clients (EGLUT/`es2gears_x11`) are
  misrouted to the Wayland platform. Wayland clients still pass a
  `wl_display` and are detected by pointer, so they keep working;
  `EGL_DEFAULT_DISPLAY` now resolves to X11.
- `-Dxlib-lease=disabled` (otherwise Mesa auto-enables it with X11+KMS
  and requires libXrandr, which we don't ship).
- Synthetic pkg-config + SONAME stubs for x11/xcb: `x11`, `x11-xcb`,
  `xcb`, `xcb-randr`, `xcb-xfixes`, `xcb-shm`, `xcb-dri3`,
  `xcb-present`, `xcb-sync` (SONAME `.so.1`), `xshmfence`.

Patch `07-tawc-zink-x11-rgba.patch` is the X11 analogue of the Wayland
RGBA window fix: under `TAWC_ZINK_RGBA_WINDOW` +
`dri2_dpy->kopper` it exposes only RGBA/RGBX-ordered 8888 configs as
window configs, skips BGRA/BGRX entirely (config merging ignores
channel order, so they would displace RGBA), drops `EGL_PIXMAP_BIT`
(Kopper pixmaps need DRI3), and initializes the loader screen
resources. Result: the X11 swapchain is `VK_FORMAT_R8G8B8A8_UNORM`
(37), matching the RGBA_8888 AHB.

Patch `09-tawc-zink-x11-no-partial.patch` turns off the damage/age
extensions on the X11 Kopper path:
`EGL_EXT_buffer_age`, `EGL_EXT_swap_buffers_with_damage` and
`EGL_KHR_partial_update` are not advertised (swrast keeps them). The
Android ANativeWindow swapchain behind TAWC-DRI does not preserve
contents across presents and the transport has no damage support
(`X11NativeWindow::prepareSwap` ignores the rects; Xwayland attaches
full buffers), so a client that trusts buffer age would redraw only
part of a buffer and leave stale/undefined pixels elsewhere —
Chromium's compositor did exactly that during scroll damage, producing
white/garbage streaks. This is the Kopper analogue of libhybris's
`NATIVE_WINDOW_BUFFER_AGE=0`; it forces full redraws. Verified with
`eglinfo -p x11 -s`: the three extensions disappear from the X11
client extension list.

Verified on Adreno 830: `eglinfo -B -p x11 -a glcore` reports Zink 4.6
core; `es2gears_x11` swaps ~400 frames in 8 s with `format=37` and no
`DEVICE_LOST`; a GLSL 330 desktop-GL X11 client renders 120 frames and
exits cleanly.

Chromium takes this path successfully with **X11 ozone + ANGLE on
EGL**:

```
DISPLAY=:0 chromium --no-sandbox --ozone-platform=x11 \
    --use-gl=angle --use-angle=gl-egl
```

CDP reports `gl=egl-angle, angle=opengl`, renderer
`ANGLE (Mesa, zink Vulkan 1.3(Adreno 830), OpenGL ES 3.2 Mesa 25.3.6)`,
`skiaBackendType=GaneshGL`, and `gpu_compositing`/`webgl` enabled;
WebGL2 gets the same unmasked renderer. With Xwayland's client scale set
from the Settings GUI scale and `Xft.dpi` advertised (see
notes/xwayland.md "X11 client scale / HiDPI"), X11 Chromium also reports
`devicePixelRatio == GUI scale` and renders at native pixels; launcher
entries that explicitly select `--ozone-platform=x11` additionally get
`--force-device-scale-factor=<GUI scale>` appended.

Chromium-family apps also need `--disable-gpu-rasterization` on zink.
GPU-rasterized tiles corrupt on periodic repaints: on Chromium's Bing
homepage (search box focused, so the caret repaints it every ~0.5 s)
the screen alternates between a normal frame and one with
vertically-stretched browser-UI glyphs and a missing hero image.
CPU raster (`--disable-gpu-rasterization`, GPU compositing stays on)
is clean; `--disable-partial-raster`, `--num-raster-threads=1`,
`--in-process-gpu`, `--disable-oop-rasterization`,
`mesa_glthread=false`, `ZINK_DEBUG=sync|flushsync|norp` and
`--ui-disable-partial-swap` all still corrupt. The launcher adds the
flag automatically for Chromium-family entries on this backend.

**Wayland ozone** now also gets a GPU process (patch 08 +
`TAWC_ZINK_SURFACELESS_GBM=1`): ANGLE asks the system EGL for
`EGL_PLATFORM_GBM_MESA` with a NULL display (the GPU process has no
`wl_display`/GBM device); Mesa's GBM init fails without `/dev/dri`, so
the patch maps exactly that request to the surfaceless platform, whose
zink/kopper no-DRM fallback then initializes. With
`--ozone-platform=wayland --use-gl=angle --use-angle=gl-egl`, CDP
reports the same Zink/ANGLE renderer, `skiaBackendType=GaneshGL`,
`rasterization=enabled_force`, `opengl=enabled_on`, `webgl=enabled_readback`,
and `devicePixelRatio=3` (native-resolution rendering). Limits:

- `gpu_compositing` stays `disabled_software`: Wayland window buffers
  would need GBM/dmabuf, so Chromium composites through `wl_shm`
  (software, magenta-tinted). X11 ozone remains the only path with
  `gpu_compositing=enabled`.
- Surfaceless EGL only exposes pbuffer configs, so this is an
  offscreen-GL/raster/WebGL path, not a window-surface path.

Electron apps need two more pieces. Their `code` binary carries an RPATH
of its own directory, so zink's `dlopen("libvulkan.so.1")` picks the
bundled Khronos loader (no ICDs) instead of libhybris; export
`LD_PRELOAD=/usr/lib/hybris/libvulkan.so.1`. And unlike a browser page,
VS Code's Monaco editor only enables touch scrolling when Blink's touch
event API is on (`'ontouchstart' in window`), so pass
`--touch-events=enabled`; `navigator.maxTouchPoints` stays 0 under X11
and is not the right signal. The launcher now adds the preload, the
ANGLE/EGL and touch flags, and (unless the entry chose an ozone
platform) `--ozone-platform=x11 --disable-high-precision-scrolling`
automatically for Chromium-family entries on this backend; see
notes/launcher.md.

Not supported: **GLX**. tawc's Xwayland is GLAMOR/DRI3-free and
advertises no GLX extension (`glxinfo`: "couldn't find RGB GLX
visual"), so `glxgears`/GLX-only apps cannot work even with Mesa's
`libGLX_mesa`. X11 apps must use EGL. The guest rootfs now needs
`libxshmfence` (plus the xcb extension libs on Debian) because
`libEGL_mesa` DT_NEEDs them on every platform.

## Device findings (2026-12-04): Adreno 830, Vulkan 1.3

OnePlus Pad 2 (OPD2413, Android 16, Adreno 830) reports vendor Vulkan
**1.3.284**, so Zink's required-extension gate passes. Two libhybris /
Mesa bugs then blocked it; both are now fixed in-tree:

1. `DRI2: failed to setup EGLDevice` — the no-DRM Kopper path needs the
   software EGLDevice; see "The Mesa patch" above.
2. `android_wlegl` was not bound when Zink created its first surface.
   `waylandws_vkCreateWaylandSurfaceKHR` waited with
   `while (ret == 0 && !wlegl) ret = wl_display_dispatch_queue(...)`.
   `wl_display_dispatch_queue` returns the **number of events dispatched**,
   so a positive return is normal progress. If the registry globals
   arrived in more than one batch, the loop exited after the first batch
   with `wlegl == NULL`; the window was then constructed with a NULL
   `android_wlegl` and crashed in `wlbuffer_from_native_handle` on the
   first present. `wait_for_wlegl()` now loops while `ret >= 0` and fails
   the surface creation cleanly if the global never appears.

With both fixes, `eglinfo -B` reports
`zink Vulkan 1.3(Adreno (TM) 830 (QUALCOMM_PROPRIETARY))` and
`glmark2-es2-wayland --off-screen` renders (GL 4.6 / GLES 3.2).

Windowed clients then hung the GPU after ~4 presents (`vkQueueSubmit`
→ `VK_ERROR_DEVICE_LOST`, KGSL "GPU hang detected", **zero page-fault
counters**) while native `vkcube` on the same WSI was fine. An env-gated
`TAWC_VK_TRACE` in libhybris compared the two and showed the only
API-level difference that matters: vkcube created the swapchain with
`format=37` (`R8G8B8A8_UNORM`), Zink with `format=44`
(`B8G8R8A8_UNORM`, a format absent from the vendor's
`vkGetPhysicalDeviceSurfaceFormatsKHR` list). The vendor WSI accepted
BGRA anyway and asked gralloc for `HAL_PIXEL_FORMAT_RGBA_8888`
(`SET_BUFFERS_FORMAT 1`), so the blob rendered a BGRA-format VkImage
over an RGBA_8888 AHB. Changing only the swapchain `imageFormat` is not
enough (the image views follow the EGL config's pipe format); the fix
is to make the EGL window config itself RGBA-ordered. With
`TAWC_ZINK_RGBA_WINDOW=1` (Mesa exposes RGBA ordering, and only
`PIPE_FORMAT_RGBA8888_*` configs keep `EGL_WINDOW_BIT`), Zink creates
`format=37` swapchains and windowed `es2gears_wayland` /
`glmark2-es2-wayland` present indefinitely (thousands of frames,
`DEVICE_LOST` count 0) at 1131x772 and 3393x2316. A minimal desktop
OpenGL 3.3-core EGL/xdg-shell app (GLSL 330 shader triangle) reports
`4.6 (Core Profile)` / GLSL `4.60` via Zink and renders 402 frames at
1131x772 before exiting cleanly, so the desktop-GL path — not just
GLES2 — is exercised.

Workarounds tried before the format fix, none of which helped (kept so
they aren't repeated): swapchain `imageUsage` = COLOR_ATTACHMENT only;
force the swapchain `imageFormat` to `VK_FORMAT_R8G8B8A8_UNORM` without
touching the EGL config (leaves Zink's views/shader channel order on
BGRA); no `VkPresentRegionsKHR`; `implicit_sync` off for
`VK_DRIVER_ID_QUALCOMM_PROPRIETARY`; `VK_KHR_unified_image_layouts`
disabled; `ZINK_DEBUG=nogeneral|sync|noreorder|rp|norp|flushsync`;
`GALLIUM_THREAD=0`; `vblank_mode=0`; upstream swapchain present-fence
wait on recreation (aaabb5b0); libhybris buffer retirement instead of
freeing resize-replaced AHBs; a `zink_kopper_acquire_submit` guard for
`dt_idx == UINT32_MAX`; never recycling semaphores. Desktop GL/Zink is
usable on this blob now; enabling the backend by default (Settings
string, tests) is a separate switch.

## Device findings (12 May 2026)

Tested on the two physical Adreno devices we have access to. Both fail
at the same gate.

| Device | OS | GPU | Vulkan apiVersion | driverVersion |
|---|---|---|---|---|
| OnePlus 9 | Android 14 | Adreno 660v2 | **1.1.128** | 0.530.0 |
| Pixel 4a | Android 16 | Adreno 618 | **1.1.128** | 0.490.0 |

Trace from the OnePlus (via temporary `fprintf(stderr, …)` prints):

```
init_wayland: try DRM (Zink=1)
dri2_create_screen: type=KOPPER fd=-1 driver=zink kopper=1 ...
zink: dlopen libvulkan.so.1 OK
zink: vk_GetInstanceProcAddr=0x… (libhybris)
zink: zink_create_instance returned 0x…              ← instance OK
zink: pdev=0x… type=1 (IntegratedGpu = Adreno 660)   ← physical device OK
zink: getting physical device info
ZINK: VK_KHR_dynamic_rendering required!             ← BLOCKED
zink: failed to detect features
dri2_create_screen: driCreateNewScreen3 returned NULL
init_wayland: swrast returned 0
```

Vulkan instance creates fine, Adreno is picked as the physical device,
and Zink rejects it for missing `VK_KHR_dynamic_rendering` — a
Vulkan 1.3 promotion. Android updates don't refresh GPU userspace
drivers (those are baked into the vendor partition at launch); Adreno
Vulkan 1.3 didn't really land until Pixel 8 / Snapdragon 8 Gen 2 era.

So:

- On Vulkan ≥ 1.3 Adreno (newer Pixel 8+, recent Snapdragon flagships,
  presumably newer Tensor Pixels): **this path should work as designed.**
  Untested for lack of hardware.
- On Vulkan 1.1/1.2 Adreno (every device we have): Zink declines to
  init. Mesa's silent llvmpipe fallback is gated by our env (we don't
  build llvmpipe into the staged Mesa-Zink tree, so the swrast
  fallback also fails). `eglInitialize` returns FALSE — GL apps fail
  to init at all, which is louder than llvmpipe but still a fail.

## Verification (when it works)

1. `vulkaninfo --summary` from a `LibhybrisZink` spawn — reports Adreno,
   apiVersion ≥ 1.3.
2. `eglinfo -B` — `OpenGL ES profile renderer:` mentions "Zink" and
   "Adreno". **If it says "llvmpipe", Zink failed to init.** Caught by
   `test_eglinfo_reports_zink_renderer`.
3. GTK4 demo renders correctly — GL via Zink, AHB on present.
4. Firefox launches with WebGL — realistic browser path.
5. kitty / alacritty / glxgears — desktop-GL apps the dispatcher plan
   was trying to enable.

## Selection in tests

Per-spawn via the broker `GRAPHICS` header:
`tawc-exec --in-rootfs <id> --graphics libhybris-zink …` or
`RootfsProcess::spawn_with(..., GraphicsBackend::LibhybrisZink)`.
`tests/integration/tests/libhybris_zink.rs` is a representative subset
of `libhybris::` rather than a full mirror — vulkaninfo (libhybris still
the Vulkan path), eglinfo (Zink and **not** llvmpipe), GTK4 (real GL
app landing as AHB via libhybris's Vulkan WSI).

## Risks

- **Zink Vulkan feature gap.** Already realised on every device we
  have. Mitigated only by hardware progress. Zink also wants sync2,
  descriptor indexing, etc. — on a 1.3-capable Adreno those likely all
  come along.
- **Mesa Kopper presence.** Kopper is upstream Mesa ≥23 with Zink.
  Our patch lives in 25.3.6 (pinned via `deps/deps.list`); bumping
  Mesa requires rebasing the patch against the new
  `platform_wayland.c` (which has been refactored every few releases).
- **GLES regression on a working device.** When Zink does come up,
  every GLES call goes through Zink → SPIR-V → Vulkan instead of
  direct libhybris GLES. Single-digit % typical, more on draw-call-
  bound workloads. The `LIBHYBRIS` backend stays available for
  fast-path GLES.
- **`gl-shims/` still ships** as part of the `LIBHYBRIS` backend's
  runtime. Only the `LIBHYBRIS_ZINK` branch in `RootfsEnv` excludes
  it from `LD_LIBRARY_PATH`. We delete `gl-shims/` outright only if
  `LIBHYBRIS_ZINK` replaces `LIBHYBRIS` as the default.
- **Possible tawcroot interaction with mesa init.** An observation
  from ~May 2026 (retired dispatcher plan): mesa-rendered kitty
  crashed inside `libtawcroot.so+0x3988` regardless of Zink/llvmpipe,
  suspected tawcroot syscall-handler issue in the mesa init path.
  Unverified since and tawcroot has changed a lot; re-check if kitty
  misbehaves on the Vulkan-1.3 hardware now that Zink works there.

## Relationship to the retired dispatcher plan

`plans/desktop-gl-dispatch.md` (deleted 2026-07-06) proposed adding
desktop-GL **without** regressing GLES: a per-context dispatcher inside
libhybris's libEGL routing GLES contexts to today's libhybris code and
desktop-GL contexts to mesa+Zink-on-libhybris-vulkan. Retired because:

- This backend delivers the same capability via config alone, and the
  dispatcher's mesa backend is the same Zink path — it fails the same
  Vulkan 1.3 feature gate on every device we have.
- The desktop-GL gap on Vulkan 1.1 devices is now
  [plans/gl-on-gles-translator.md](../plans/gl-on-gles-translator.md).
- If Zink's GLES overhead ever proves unacceptable on 1.3+ hardware
  (still unmeasured — no capable device), the cheap mitigation is
  per-spawn backend selection (`LIBHYBRIS` for GLES apps, this backend
  for desktop-GL apps), not ~1k LOC of handle-wrapping C.

Durable design facts from the plan, should per-context routing ever
come back:

- EGL's API choice lives on the **context**, not the display — one
  `EGLDisplay` can host GLES and desktop-GL contexts simultaneously.
  Any GLES/GL split must therefore dispatch inside whatever library
  answers `libEGL.so.1`, tagging configs at `eglChooseConfig` and
  propagating the tag to contexts/surfaces. Wrapped handles for
  config/context/surface/image/sync; display shared unwrapped.
- libhybris has an unused glvnd vendor dir (`hybris/egl/glvnd/`).
  Activating it would register libhybris as a proper glvnd vendor and
  replace the `gl-shims/libGL.so.1 → libGLESv2.so.2` symlink and the
  `libgl-shim.c` GLX-NULL stubs.
- When a config request matches both backends, tie-break toward hybris
  — apps often blindly take `configs[0]`.
