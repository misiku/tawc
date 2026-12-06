# Chromium's GPU process fails GL init; falls back to software

Chromium and Electron start under tawcroot with libhybris, but the GPU
process exits during init and they render and composite in software
(OnePlus 9 / Adreno 660, Pixel 9 Pro / Mali-G715; ALARM, Chromium 153;
last seen 2026-10-08). Upstream report: https://github.com/wmww/tawc/issues/1.

    ANGLE Display::initialize error 12289: Failed to get system egl display
    Initialization of all (2) EGL display types failed.
    Exiting GPU process due to errors during initialization

Electron apps survive it now: ChatGPT 26.1002.52244 (arm64 .deb in
ALARM, `--no-sandbox`) fails the GPU process 3x, then renders in
software. With the `cpu` backend (distro Mesa llvmpipe) GPU init is
clean, but that's software too.

## Cause (per upstream source; re-verify on device)

In multi-process mode the GPU process has no wl_display
(`connection_` is null). `GLOzoneEGLWayland::GetNativeDisplay`
(`ui/ozone/platform/wayland/gpu/wayland_surface_factory.cc`) then picks
GBM only if it opened a GBM device (it can't: no `/dev/dri`), else
`EGL_PLATFORM_SURFACELESS_MESA` if advertised, else
`EGL_DEFAULT_DISPLAY`. ANGLE's `FunctionsEGL::getPlatformDisplay`
requires the system EGL to advertise `EGL_EXT_platform_base` and the
matching platform extension; libhybris advertises only the Wayland
ones (`deps/libhybris/hybris/egl/egl.c`, `eglQueryString`), so ANGLE
gets no display. Which platform Chromium 153 actually requests hasn't
been confirmed by tracing.

An earlier LD_LIBRARY_PATH shim that advertised `EGL_KHR_platform_gbm`
and mapped GBM/NULL to `eglGetDisplay(EGL_DEFAULT_DISPLAY)` made GL
init succeed (ANGLE on Adreno 660; rasterization, canvas, WebGL on;
`gpu_compositing` still `disabled_software`). Faking GBM is not the
fix: we can't accept a real `gbm_device`, and notes/xwayland.md already
rejected GBM aliasing. Also note that with `HYBRIS_EGLPLATFORM=wayland`
(RootfsEnv.kt) the default display opens its own Wayland connection
(`waylandws_GetDisplay`), and aborts if it can't.

## Option 1: surfaceless in libhybris

Advertise `EGL_MESA_platform_surfaceless` and back it with the `null`
ws. Fixes GL (GPU rasterization/WebGL) for every Chromium-family app
however launched; compositing stays software (readback to SHM, magenta
tinted). Plan: [plans/libhybris-surfaceless.md](../plans/libhybris-surfaceless.md).

## Option 2: `--in-process-gpu`

GPU work then runs in the browser process, which has the real
wl_display, so `GetNativeDisplay` returns the Wayland platform, which
libhybris supports. If Chromium then renders through `wl_egl_window`,
frames go AHB → `android_wlegl` like Firefox: real GPU compositing with
no dmabuf. Untested; Chromium may still insist on its NativePixmap
(dmabuf) path. Costs: only launcher-started apps get the flag, a GPU
crash kills the app, and it's a less-tested upstream mode. Try after
option 1; ship in the launcher only if it really gets GPU compositing.

`zwp_linux_dmabuf_v1` is not an option: stock drivers can't import
dmabufs (notes/gpu-strategy.md).

## ANGLE Vulkan (`--use-angle=vulkan`)

Fails with `VK_ERROR_INCOMPATIBLE_DRIVER` (-9) even though `vulkaninfo`
works. Chromium/Electron dlopen their own bundled `libvulkan.so.1`
(e.g. `/usr/lib/chromium/libvulkan.so.1`), not hybris's loader
replacement in `/usr/lib/hybris`, and no ICD manifest exists, so the
bundled Khronos loader finds no drivers. A temp manifest pointing at
`/usr/lib/hybris/libvulkan.so.1` (`VK_DRIVER_FILES=...`, it only exports
`vkGetInstanceProcAddr`) gets past this, but the GPU process then
crashes silently (`exit_code=7`). Not investigated further.

## Other notes

Under X11 (Xwayland) it fails earlier with `Could not load GLX entry
point glXCreateContext` (`GLX is not present` with the cpu backend).
Electron defaults to X11 here; `--ozone-platform=wayland` picks Wayland.

Sandbox: Electron gets `--no-sandbox` from `ELECTRON_DISABLE_SANDBOX=1`
in the guest env; launcher entries for Chromium-family apps get it
appended (notes/launcher.md). Shell launches still need it by hand.

## Update 2026-12-04: works with libhybris-zink on X11

On the `libhybris-zink` backend (Mesa/Zink instead of libhybris GLES),
Chromium 156's GPU process initializes correctly with **X11 ozone +
ANGLE's OpenGL-over-EGL** backend:

```
DISPLAY=:0 chromium --no-sandbox --ozone-platform=x11 \
    --use-gl=angle --use-angle=gl-egl
```

CDP `SystemInfo.getInfo` reports `glImplementationParts=(gl=egl-angle,
angle=opengl)`, `glRenderer=ANGLE (Mesa, zink Vulkan 1.3(Adreno 830,
QUALCOMM_PROPRIETARY), OpenGL ES 3.2 Mesa 25.3.6)` and
`skiaBackendType=GaneshGL`; `gpu_compositing`, `webgl`, `rasterization`
and `opengl` feature statuses are all enabled. A WebGL2 context in the
page reports the same unmasked renderer. The compositor sees the X11
window presenting AHB (`surfaces_wlegl=1`, `surfaces_shm=0`,
`last_wlegl_format=1`), i.e. Mesa X11 EGL -> Kopper ->
`vkCreateXcbSurfaceKHR` -> TAWC-DRI, with no GLX/DRI3.

Wayland ozone still fails in the GPU process with the same
`ANGLE Display::initialize error 12289: Failed to get system egl
display` (Mesa's surfaceless EGL platform fails to initialize on this
no-DRM setup, so ANGLE gets no display). On this backend Chromium
should be launched with `--ozone-platform=x11`.

## Update 2026-12-04 (2): Wayland ozone gets GPU raster/WebGL

Mesa patch 08 + `TAWC_ZINK_SURFACELESS_GBM=1` (libhybris-zink backend)
fixes the Wayland-ozone GPU process:

- Mesa's surfaceless platform now falls back to the Zink/Kopper
  software-EGLDevice path when `MESA_LOADER_DRIVER_OVERRIDE=zink` and
  there is no DRM device (previously the fallback was gated on
  `ForceSoftware` only).
- Chromium's GPU process asks for `EGL_PLATFORM_GBM_MESA` with a NULL
  native display (it has no `wl_display`/GBM device). Mesa now maps
  exactly that request to the surfaceless platform under the backend
  env var; without it, Mesa tried to create a GBM device and failed
  with `DRI2: failed to create gbm device`.

With `--ozone-platform=wayland --use-gl=angle --use-angle=gl-egl`,
CDP `SystemInfo.getInfo` now reports
`glImplementationParts=(gl=egl-angle, angle=opengl)`, the same Zink
renderer, `skiaBackendType=GaneshGL`, `rasterization=enabled_force`,
`opengl=enabled_on`, `webgl=enabled_readback`, and
`devicePixelRatio=3`. A WebGL2 context reports the Zink unmasked
renderer.

`gpu_compositing` remains `disabled_software`: Wayland browser-window
buffers need GBM/dmabuf, so Chromium presents via `wl_shm` (software
compositing). X11 ozone remains the only GPU-compositing path.

## Update 2026-12-06: Electron and the launcher

Electron apps hit one extra snag: the `code` binary has an RPATH of its
own directory, so zink's `dlopen("libvulkan.so.1")` loads VS Code's
bundled Khronos loader (no ICDs) and fails with
`VK_ERROR_INCOMPATIBLE_DRIVER`. `LD_PRELOAD=/usr/lib/hybris/libvulkan.so.1`
loads libhybris's loader first, after which zink initializes.

VS Code's Monaco editor also needs `--touch-events=enabled` for touch
scrolling: X11 delivers touch events, but Blink only exposes the touch
API (`'ontouchstart'`) with that switch; `navigator.maxTouchPoints` stays
0 and is not a reliable signal.

`EntryLauncher.guiCommand` now adds both, plus
`--use-gl=angle --use-angle=gl-egl` and (unless the entry selects an
ozone platform) `--ozone-platform=x11 --disable-high-precision-scrolling`,
for Chromium-family entries when the backend is `libhybris-zink`.
Explicit `--ozone-platform=wayland` entries keep Wayland. The
first-run sign-in onboarding overlay can cover the editor and swallow
mouse/touch input; dismiss it before judging scrolling.
