# GPU Driver Strategy and Buffer Sharing

## Prior Art

### wlroots-android-bridge
[Xtr126/wlroots-android-bridge](https://github.com/Xtr126/wlroots-android-bridge) --
wlroots/labwc compositor on Android. Key design decisions we borrow:
- **One Android Activity per Wayland toplevel** -- Android's window manager handles
  task switching, recents, window positioning
- **ASurfaceTransaction for presentation** -- submit rendered buffers to SurfaceFlinger

Why it doesn't work for us: depends on Mesa + minigbm, only works on Intel/x86.

### Termux:X11
Current state of the art for graphical Linux apps on Android. Works but **all paths
involve CPU readback** -- no zero-copy GPU buffer sharing. See "Termux:X11 Comparison"
section below.

### libhybris
[libhybris/libhybris](https://github.com/libhybris/libhybris) -- compatibility layer
allowing glibc programs to load bionic-linked Android shared libraries. Used by Sailfish
OS and Ubuntu Touch. **Actively maintained** -- Android 16 support merged March 2026.
This is what enables our architecture.

### ARM vulkan-wsi-layer
[ArmSoM/vulkan-wsi-layer](https://github.com/ArmSoM/vulkan-wsi-layer) -- open-source
Vulkan layer implementing Wayland/X11 WSI independently of the GPU driver. **Not usable
for our architecture** -- requires `VK_EXT_external_memory_dma_buf` which stock Android
drivers don't support. Useful as structural reference for writing a Vulkan implicit layer.

### libhybris Vulkan WSI
libhybris has a built-in Vulkan WSI that swaps `VK_KHR_android_surface` for
`VK_KHR_wayland_surface` and presents via the `android_wlegl` protocol (Sailfish OS
ecosystem). Uses `WaylandNativeWindow` (inherits `ANativeWindow`) + gralloc for buffer
allocation. See "libhybris Vulkan" section below.

## The Problem

A Wayland compositor on Android needs GPU buffer sharing between clients (Linux programs
in a chroot) and the compositor (Android app). On desktop Linux both sides use Mesa and
dmabufs just work. On Android, the client traditionally uses Mesa Turnip while the
compositor uses the stock proprietary driver -- two completely different driver stacks
that can't share buffers.

The Termux ecosystem has **never achieved zero-copy GPU buffer sharing** between Mesa
Turnip and the stock Android driver.

## Production path: same driver on both sides via libhybris

This is the default and release-supported GPU path on physical devices.
It works on all tested devices.

Instead of fighting cross-driver buffer sharing, we eliminate it. Both client and
compositor use the **stock Android GPU driver**:

- **Compositor**: Normal Android app. Stock driver natively.
- **Client**: glibc program in chroot. Uses **libhybris** to load the stock Android GPU
  driver's bionic `.so` files. Our custom **WSI layer** implements Wayland surface/swapchain
  support.

Same driver = buffer fds are natively compatible. No cross-driver import needed.

### Experimental backend: gfxstream bridge

Forward GL/Vulkan command streams *out* of the chroot to an Android-side service that
holds the GPU context, instead of loading vendor blobs *into* the chroot. Same logical
"one driver, two sides" guarantee, achieved by IPC instead of by shared address space.
Avoids libhybris entirely — works identically on x86 and ARM, AVD and physical, with no
TLS / linker / CFI patching. Cost is per-call IPC overhead (Vulkan amortizes it; GL is
more painful). This is implemented as the `gfxstream` backend, but it is not
production-ready: Vulkan-native WSI renders through AHB on physical hardware today;
GL/GLES via Zink and real-world AVD validation remain open. See
[gfxstream-bridge.md](gfxstream-bridge.md).

The backend is a global setting, but a launcher entry can override it
for launches from TAWC (notes/launcher.md "Graphics override"). Every
enabled backend's files are in every rootfs, so the override is just
the per-spawn env.

## libhybris

[libhybris/libhybris](https://github.com/libhybris/libhybris) -- compatibility layer
allowing glibc programs to load bionic-linked Android shared libraries. Used by Sailfish
OS and Ubuntu Touch. **Actively maintained** -- Android 16 support merged March 2026.

We use [our fork](https://github.com/misiku/libhybris) with stock Android TLS fixes.
Local checkout: `./deps/libhybris`. Host-side cross-build (output ships
in the APK as an asset; each rootfs sees it at `/usr/lib/hybris/` —
an RO bind under tawcroot, a real-file copy from
`TawcInstaller`/`LibhybrisInstallProvider` under proot/chroot):
`scripts/build-libhybris.sh`. Its bionic linker also needs Android's
generated linker config, copied per spawn to
`/usr/lib/hybris-config/ld.config.txt` — notes/installation.md "The
bionic linker config".

Loading chain in a client:
```
App (glibc-linked)
  -> dlopen("libEGL.so")  -- finds OUR wrapper (glibc-linked, in LD_LIBRARY_PATH)
    -> our wrapper calls libhybris
      -> libhybris loads /system/lib64/libEGL.so (Android's loader, bionic-linked)
        -> which loads /vendor/lib64/egl/lib{EGL,GLESv2}_<vendor>.so in the sphal namespace
```

**Library search order.** The hybris linker takes the `system` section
of the linker config (it poses as `/system/bin/app_process64`), and
`--with-default-hybris-ld-library-path` in `scripts/build-libhybris.sh`
is empty, so every lookup goes through the device's own linker config,
as in a real app process. If that config is unavailable, the fork's
no-config fallback (`kDefaultLdPaths`) searches `/system/lib64`,
`/system_ext/lib64`, `/odm/lib64`, `/vendor/lib64` and the runtime/i18n
APEXes — `/system_ext` was added for MT6989, whose
`libEGL`/`libvulkan` depend on `libgralloc_extra_sys.so`/`libgpud_sys.so`
there. System paths stay ahead of vendor; do not put vendor first. libhybris only names system libs (`libEGL`,
`libGLESv2`, `libvulkan`, `libnativewindow`, `libcutils`); the vendor
driver is loaded by Android's `libEGL`/`libvulkan` into sphal. Any path
there becomes the default namespace's `LD_LIBRARY_PATH`, searched
*before* the config, and overrides the device's layout. A vendor-first
list made system libs bind vendor `libbase`/`libc++`/`libutils`, which
lack newer symbols when vendor is older than system: on a OnePlus 13
(CPH2653, Android 16) `libgraphicsenv` failed on
`android::base::Join<std::vector<std::string>&, char>` and every GL
client segfaulted. Set `HYBRIS_LD_LIBRARY_PATH` at runtime to experiment.
Vendor libs a real app reaches through `public.libraries.txt` (e.g.
`libOpenCL.so`) aren't visible this way; tawc doesn't use them.

### libhybris on Stock (Unpatched) Android (SOLVED 2026-03-31)

All prior libhybris deployments required patched Android firmware. We solved this:

**Problem:** Bionic's `TLS_SLOT_BIONIC_TLS` (slot -1, at `TPIDR_EL0 - 8`) points to a
~12KB `bionic_tls` struct. The lindroid TLS thunk patcher redirects `TPIDR_EL0` reads
to `tls_hooks[]`, but slot -1 maps to `tls_hooks[-1]` which is NULL -> SIGSEGV.

**Fix (in our libhybris fork's `hooks.c`):**
1. Changed `tls_hooks[16]` to `struct { void *bionic_tls_ptr; void *slots[16]; } tls_area`
   so that `slots[-1]` reads `bionic_tls_ptr` (contiguous in memory).
2. Lazy allocation: `calloc(1, 16384)` on first call per thread, stored in `bionic_tls_ptr`.
3. Thread wrapping: `_hybris_hook_pthread_create()` wraps `start_routine` to ensure allocation.

**Result:** EGL 1.5 initializes on Pixel 4a (Adreno 618), Android 16, stock LineageOS.
TLS patching is always active (no env var needed).

### libhybris on Pixel 10 Pro Fold (Tensor G5 + PowerVR) — slot 1 fix (SOLVED 2026-05-11)

Same shape as the slot -1 problem above, on a different slot.

**Problem:** Bionic libc reads `TLS_SLOT_THREAD_ID` (slot 1, at `TPIDR_EL0 + 8`)
as a `pthread_internal_t*` in every syscall wrapper's errno-set path
(`__set_errno_internal` does `str w9, [x8, #776]` where 776 is the
`errno_value` field). Even with the TLS thunk patcher correctly redirecting
`tpidr_el0` reads to `tls_static_tls`, slot 1 sat zero-initialised, so any
libc-mediated syscall failure wrote through NULL + 0x308 and SIGSEGV'd.

Hit by Pixel 10 Pro Fold (Tensor G5 + Imagination PowerVR DXT) because
`mapper.pixel.so` (Pixel's gralloc HAL) goes through bionic libc syscall
wrappers on every `wl_egl_window`-backed surface creation. Adreno and Mali
gralloc HALs don't take that path, so this bug went unnoticed on every
previously-tested device. `weston-simple-egl` was the minimal reproducer;
lxterminal hit it via GTK's GL renderer too.

**Fix (in our libhybris fork's `hooks.c`):** alongside the existing
bionic_tls allocation in `_hybris_hook___get_tls_hooks`, calloc an 8 KiB
zero-filled `pthread_internal_t` shadow and write its pointer to
`tls_static_tls + BIONIC_THREAD_ID_PTR_OFFSET`. Reaped by a second
`pthread_key_t` destructor on thread exit.

**Audit of every `mrs tpidr_el0; ldr [..., #N]` pattern in stock apex
libc.so** found three other in-use slots:
- `#40` (slot 5, stack canary) — read-as-value, benign at zero.
- `#0` (slot 0, `__tls_get_addr` DTV + gwp_asan PRNG) — not reached today.
- `#48` (slot 6, scudo thread-local cache) — not reached because libhybris
  funnels every visible malloc symbol through glibc, bypassing scudo.

If any of those start crashing on a future device, the same fix shape
(populate the slot in `_hybris_hook___get_tls_hooks`) applies.

**Result:** `weston-simple-egl` and `lxterminal` render correctly on Pixel
10 Pro Fold, and the existing Pixel 4a / Adreno 618 hybris integration
tests stay green.

### libhybris + libwayland-client Compatibility

TLS patching is always active. When linking libhybris-common.so at compile time
alongside libwayland-client, the TLS patcher's constructor must run before any bionic
library is loaded.

**dlopen approach:** Loading libhybris-common.so via `dlopen()` requires executable stack
handling. Fixed by `patchelf --clear-execstack` on libhybris-common.so, dlopen instead of
link-time dependency, and `personality(READ_IMPLIES_EXEC)` before loading.

## Buffer Sharing via AHardwareBuffer

Android's native cross-process GPU buffer primitive. Stock drivers don't support dmabuf
extensions (`VK_EXT_external_memory_dma_buf`, `EGL_EXT_image_dma_buf_import`).

Buffer sharing path (post-libhybris-migration):
1. Client's libhybris allocates a gralloc buffer via the AHB backend
   (`AHardwareBuffer_allocate` from libnativewindow.so).
2. Vendor EGL driver renders into the buffer through libhybris's
   `wl_egl_window` integration.
3. Client posts the buffer to the compositor via the standard
   `android_wlegl` Wayland protocol (`create_handle` + N × `add_fd` +
   `create_buffer`). Native handle fds + ints travel inside the
   Wayland connection — no side-channel socket.
4. Compositor reconstructs the handle and calls
   `AHardwareBuffer_createFromHandle(REGISTER)` (via the C helper in
   `compositor/native/wlegl_import.c`) to get an AHB pointer.
5. Lazy texture import: `eglGetNativeClientBufferANDROID(ahb)` →
   `eglCreateImageKHR(EGL_NATIVE_BUFFER_ANDROID)` →
   `glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES)`. Cached on
   the wl_buffer's user-data so re-attaches reuse the texture.
6. Compositor composites and presents.

For this to work on stock Android ≥ 12, our libhybris fork's gralloc
backend must allocate via `AHardwareBuffer_*` so the handle layout
matches what `AHardwareBuffer_createFromHandle` expects on the
compositor side. See `notes/wsi-layer.md` and `libhybris/TAWC_FORK.md`.

### Gralloc Mapper HAL (SOLVED 2026-03-31)

`AHardwareBuffer_allocate` requires HIDL service management, which checks for
`hwservicemanager` at `/system_ext/bin/hwservicemanager`. Without `/system_ext`
bind-mounted in chroot, all passthrough HAL lookups are skipped.

**Fix:** Add `/system_ext` to chroot bind mounts.

**Chroot bind mounts:** `/dev/binderfs` must be bind-mounted separately from `/dev`
(binderfs is a separate filesystem). Without this, EGL init may work but AHB operations
fail (need `/dev/binderfs/hwbinder` for HAL access).

## Vulkan External Memory on Android

Stock drivers support `VK_KHR_external_memory_fd` (AVP 2025, ~80% devices) but these
are **opaque fds**, not dmabufs. `VK_EXT_external_memory_dma_buf` is NOT available.

`VK_ANDROID_external_memory_android_hardware_buffer` (AVP 2022, ~86.5% devices) is
the most robust path for buffer sharing. Both sides are under our control, so custom
Wayland protocol (not `zwp_linux_dmabuf_v1`) is fine.

## libhybris Vulkan

libhybris has built-in Vulkan support: loads stock `libvulkan.so` via `android_dlopen()`,
performs surface extension swap (`VK_KHR_android_surface` <-> `VK_KHR_wayland_surface`)
in `vulkanplatform_wayland.so`, presents via `android_wlegl`. Used in Sailfish OS.

**Status on TAWC (OnePlus 9 / Adreno 660 / Android 16 LineageOS):** ✅ working.
- `scripts/build-libhybris.sh` builds the `vulkan` subdir and stages
  `libvulkan.so.1` and `libhybris/vulkanplatform_wayland.so` in the APK asset
  tree; each rootfs sees them at `/usr/lib/hybris/` (a TAWC-owned
  namespace) via the tawcroot RO bind, or a copy under proot/chroot.
- `vulkaninfo --summary` works end-to-end: `android_dlopen("libvulkan.so")` succeeds,
  the Adreno Vulkan driver enumerates as GPU0, `VK_KHR_wayland_surface` is advertised.
  Covered by `test_vulkaninfo_loads_android_driver`.
- `vkcube` renders correctly as of 2026-04-20 through the standard direct-render path,
  no FBO workaround needed.

### What `vkcube` actually needs (2026-04-20)

Two fixes were needed:

1. **`NATIVE_WINDOW_BUFFER_AGE=0`** — landed as a Firefox flicker fix
   (libhybris commit `59b9a58`, TAWC companion commit `12bca6b`).
   Upstream hardcoded age=2; Adreno's Vulkan WSI used that as a hint to
   preserve 2-frame-old content and did `LOAD_OP_LOAD` on images still
   in `VK_IMAGE_LAYOUT_UNDEFINED`, so the frame was effectively
   discarded.
2. **Spec-correct undefined `currentExtent` + swapchain resize** —
   per the Vulkan spec for Wayland, `vkGetPhysicalDeviceSurfaceCapabilitiesKHR`
   reports `currentExtent = {0xFFFFFFFF, 0xFFFFFFFF}` (undefined), letting the
   app choose its own size. `maxImageExtent` is raised to 16384x16384.
   The `wl_egl_window` is created at 1x1; `vkCreateSwapchainKHR` is
   intercepted (via `vkGetDeviceProcAddr` and `vkGetInstanceProcAddr`)
   to resize the `WaylandNativeWindow` to match the app's `imageExtent`.

The compositor advertises the logical output size through the normal
Wayland scale/output protocols and renders logical-sized wlegl/Vulkan
buffers through `output_scale` to cover the physical display.

### Vulkan dispatch interception (2026-04-20)

The Vulkan dispatch in `vulkan.c` intercepts several calls for the
Wayland platform (when `WANT_WAYLAND` is defined):

- **`vkGetInstanceProcAddr`** — returns our wrappers for surface
  creation/destruction, capabilities, swapchain, and device proc addr
- **`vkGetDeviceProcAddr`** — returns our `vkCreateSwapchainKHR`
  wrapper. Critical because apps (including vkcube) `dlopen` libvulkan
  and resolve device-level functions via `vkGetDeviceProcAddr`, not PLT
- **`vkGetPhysicalDeviceSurfaceCapabilitiesKHR`** — calls through to
  the Android driver, then patches `currentExtent` to undefined
  (0xFFFFFFFF) and raises `maxImageExtent` to 16384
- **`vkCreateSwapchainKHR`** — resizes the `WaylandNativeWindow` to
  match `imageExtent` before calling the real driver

Also pending in the libhybris working tree: a fence-order fix in the
Vulkan platform's `queueBuffer` (move `presentBuffer` from before to
after `sync_wait(fenceFd)`) and a header-skew fix for the Cuda NV
extension guard. Both are ready to commit; see `libhybris/TAWC_FORK.md`.

**Known libhybris-side header-skew fix we carry:** `vulkan.c`'s Cuda NV extension
block was guarded on `VK_HEADER_VERSION >= 269`, but in vulkan-headers 1.4.341 the
NV Cuda symbols are no longer in `vulkan_core.h` (moved behind a beta/compile-time
flag). We switched the guard to `#ifdef VK_NV_cuda_kernel_launch`, which
correctly follows the extension's feature-test macro.

### Vulkan IFUNC crash (SOLVED)

Upstream libhybris's `vulkan.c` uses `VULKAN_IDLOAD()` which creates GNU IFUNC
symbols for every Vulkan entry point. IFUNC resolvers run during the dynamic
linker's early relocation phase. Each resolver calls `_init_androidvulkan()` →
`android_dlopen("libvulkan.so")`, which loads the entire Android runtime (bionic
linker, vendor Vulkan driver) while the process is still in the ELF startup phase.
This crashes when loaded alongside complex library trees like GTK4 (which links
`libvulkan.so.1` at build time via its `vulkan-icd-loader` dependency).

**Fix (in our fork):** Replaced `VULKAN_IDLOAD` with arm64 assembly trampolines.
Each symbol gets a 3-instruction stub (`adrp`+`ldr`+`br x16`) that tail-calls
through a function pointer. A `__attribute__((constructor))` resolves all pointers
via a linker-set after relocation completes. No IFUNC resolvers, no android_dlopen
during relocation. See `vulkan.c` and `libhybris/TAWC_FORK.md`.

Upstream PR #607 takes a different approach (hand-written C wrappers for every
function); ours is smaller because the macro generates the assembly.

**Upstream PRs worth re-evaluating if we push further on vkcube:**
- PR #604: Mali `currentExtent` fix, `maxImageExtent` raise, opaque alpha support

### Vulkan XCB/Xlib WSI (2026-12-04)

`vkcube --wsi xcb` / `--wsi xlib` used to exit at instance-extension
enumeration ("failed to find the VK_KHR_xcb_surface …"). vkcube
dlopens libxcb/libX11 only **after** enumerating and enabling the WSI
extension, so a per-process auto-selected plugin cannot advertise it
in time; the default `vulkanplatform_wayland.so` is therefore tawc's
**unified** Vulkan platform:

- It advertises wayland + xcb + xlib, and at `vkCreateInstance` remaps
  all three to the vendor's `VK_KHR_android_surface` (deduped — the
  vendor rejects duplicate names).
- Wayland surfaces still use `WaylandNativeWindow` → `android_wlegl`.
- XCB/Xlib surfaces use the shared `X11NativeWindow` (moved out of the
  EGL plugin to `hybris/platforms/x11/`) → TAWC-DRI → `xwl_tawc` →
  compositor, exactly the EGL-X11 transport. The vendor driver only
  ever sees an `ANativeWindow`.
- The X11 window runs in a Vulkan mode: `currentExtent` reports the
  real X-window geometry (`queryWindowSize()` drains TAWC-DRI
  ConfigureNotify, then asks the server), and buffer-pool dimensions
  follow the driver's `perform(SET_BUFFERS_DIMENSIONS)` instead of
  ConfigureNotify, so a live swapchain is never reallocated underneath
  the driver.
- **First surface is host-sized (2026-12-04).** Clients create and map
  a 500x500 X window and immediately create their swapchain, before the
  compositor's map-time configure lands. `configure_x11_toplevel_for_host`
  therefore falls back to `TawcState::output_logical_size` when the
  assigned host has no logical size yet (a freshly mapped X11 window can
  precede its Activity's SurfaceView). The plugin then calls
  `X11NativeWindow::waitForConfiguredSize()` before handing the window
  to the vendor driver: it waits (default 750 ms, `TAWC_X11_CONFIG_TIMEOUT_MS`)
  for a TAWC-DRI ConfigureNotify that changes the pre-construction
  geometry, then holds until the size is quiet for 120 ms — the
  Activity's first SurfaceView size can include the system bars, with
  the final size following ~50 ms later. Consequently the first
  swapchain is already X11 client-sized (host logical × GUI scale):
  no 500x500 flash on xcb, and xlib
  (whose later `XSelectInput` clears `StructureNotify`, so it would
  never follow a post-creation ConfigureNotify) is correct too. Windows
  the WM never resizes pay the timeout once.
- `vkx11-test` asserts both surfaces are created at the X11 client size
  (host logical × GUI scale); `test_vkcube_xcb_renders_via_ahb` /
  `...xlib...` cover the present path at that size, and
  `test_es2gears_x11_*` covers the EGL path.

The plugin links `libxcb`/`libX11`/`libX11-xcb` unconditionally (a
deliberate choice: simpler than a lazily loaded helper). The distro
base package sets install them, plus `libwayland-egl`; an existing
rootfs upgraded across this change needs those packages before the new
libvulkan plugin can load.

The compositor's X11 association helper (`associate_x11_surface`) also
configures the window to its host's logical size (XWM multiplies by the
X11 client scale before sending) when the wl_surface is bound after the
map request, and `map_window_request` configures it
immediately (via the output-size fallback), closing the
map-vs-host-registration race that could leave a just-mapped X11 window
at its creation size.

### ColorOS/OxygenOS vendor ANativeWindow extension (2026-12-04)

OnePlus' Android 16 system `/system/lib64/libvulkan.so` (OPD2413,
Adreno 830) appends five function pointers to its `ANativeWindow`
after `cancelBuffer` — offsets 192..224, `sizeof` 232 vs AOSP's 192.
Its swapchain setup calls them on whatever window it is handed.
libhybris's `BaseNativeWindow` inherits the AOSP layout, so those
offsets were its subclass data; `vkcube` SIGSEGV'd by executing a heap
pointer right after acking the first `xdg_toplevel.configure` (the
window stayed on its last frame, which reads as "drew once then
froze").

Fix: `deps/android-headers-patches/01-tawc-vendor-anw-ext.patch`
appends five slots; `scripts/build-libhybris.sh` applies it
idempotently (the android-headers pin is unchanged). `BaseNativeWindow`
installs safe stubs in `hybris/platforms/common/nativewindowbase.cpp`;
the first slot (+200) gates the vendor's undocumented frame-rate/game
tuning, and returning non-zero skips it. The AOSP prefix stays
ABI-identical and `common.version` becomes 232 (AOSP consumers ignore
the trailing slots). Verified on the OnePlus Pad 2: vkcube presents at
display cadence; the same patch is harmless on devices whose libvulkan
only knows the AOSP layout.

## Desktop GL: gl4es evaluated and rejected (2026-07-06)

[ptitSeb/gl4es](https://github.com/ptitSeb/gl4es) (desktop GL → GLES2
translator) was spike-tested on the OnePlus 9 and **works** over
libhybris — `glxinfo` under XWayland reports
`OpenGL 2.1 gl4es wrapper 1.1.7 / GL4ES using Adreno (TM) 660`,
glxgears runs the full GPU path. Rejected anyway: hard GL 2.1 compat /
GLSL 1.20 ceiling (no 3.x contexts, textual shader translator), so it
misses every app we care about (kitty and friends need GL 3.3 core);
X11/GLX only; single-global-context (not thread-safe). Old-GL-on-X11
apps alone aren't worth shipping a layer for. The modern-GL gap on
Vulkan 1.1 devices is instead
[plans/gl-on-gles-translator.md](../plans/gl-on-gles-translator.md);
zink remains the endgame on Vulkan 1.3+ hardware. On the current Adreno
830 device Zink initializes and presents windowed GL on Wayland and on
X11 EGL once the window config is RGBA-ordered to match the vendor
WSI's RGBA_8888 AHBs — see [libhybris-zink.md](libhybris-zink.md).

Durable facts from the spike, useful to any GL-on-GLES front-end:

- libhybris's `x11` EGL ws + TAWC-DRI present works for a GLX-on-EGL
  translator: plain `eglGetDisplay(x11_display)` with
  `HYBRIS_EGLPLATFORM=x11`. Do **not** use
  `eglGetPlatformDisplay(EGL_PLATFORM_ANDROID_KHR, …)` (gl4es's
  `-DHYBRIS` flag, made for Ubuntu Touch) — it selects the passthrough
  "null" ws and segfaults in `eglCreateWindowSurface`.
- Capability probing must use the app's own X display: gl4es probing
  via `eglGetDisplay(EGL_DEFAULT_DISPLAY)` first made the later real
  `eglCreateWindowSurface` die (worked around with `LIBGL_NOTEST=1`).
- Cross-build recipe: `aarch64-linux-gnu-gcc` + host sysroot headers
  via `-idirafter`, X11 linked from a stub libdir (the sysroot's
  `libc.so` linker script has absolute host paths).
- Debugging hazards hit during the spike:
  [issues/rootfs-crash-exit-code-masked.md](../issues/rootfs-crash-exit-code-masked.md),
  [issues/broker-stdin-file-redirect-empty.md](../issues/broker-stdin-file-redirect-empty.md),
  and the since-fixed X11 black-window regression (TAWC-DRI v0.3
  ConfigureNotify, see [notes/xwayland.md](xwayland.md)).

## Termux:X11 Comparison

Both Termux:X11 paths involve CPU readback:

**Path 1 (`MESA_VK_WSI_DEBUG=sw`):** Client renders with Turnip on GPU -> Mesa WSI reads
back to CPU -> sent to X server -> uploaded as GL texture. **GPU -> CPU -> GPU.**

**Path 2 (DRI3):** Turnip exports dmabuf -> server does `mmap(fd, PROT_READ)` -> uploaded
as GL texture. **GPU -> CPU mmap -> GPU.**

Nobody in Termux has achieved true zero-copy GPU buffer sharing.
