# Tess's Android Wayland Compositor

TAWC runs CLI and graphical Linux programs on Android. A stock Linux
distro lives in an app-private rootfs; a Smithay-based Wayland
compositor, libhybris and an Android UI put its windows, terminal,
launcher, audio and X11 apps on the phone. Rootless installs use
[tawcroot](notes/tawcroot/README.md) (the default) or proot; rooted
devices can use a real `chroot(2)`.

Basic usability has been verified on **OnePlus Pad 2 Pro**, including
hardware-accelerated `vkcube`, `eglgears` and `es2gears`, hardware
acceleration in Chromium and VS Code, audio output, and the
SuperTuxKart game. Other devices vary with their GPU driver and ROM.

**The project still has plenty of bugs. If you find one and can fix
it, a PR is very welcome.**

## Features

- **Install methods** — tawcroot (default, rootless, single-process
  systrap-based alternative to PRoot), proot (rootless compatibility),
  and chroot (real `chroot(2)` via Magisk/SukiSU `su`). All three ship
  in every channel.
- **Distros** — Arch Linux ARM and Debian sid are supported; Manjaro ARM
  and Void ship for development. Multiple installs coexist, each can be
  exported/imported as an archive, and a READY install can be converted
  between methods.
- **Desktop** — multiple terminal tabs, a `.desktop` launcher,
  home-screen shortcuts, a task manager, and XWayland for X11 apps.
- **Android integration** — `ando <cmd>` runs Android commands from
  inside a distro, user binds map host directories into a rootfs, and
  guest PulseAudio output is bridged to Android audio.
- **Remote access** — ssh into a tawcroot/proot distro over the LAN or
  through the sshyeet relay.
- **Graphics** — the phone's vendor GPU drivers through libhybris
  (GLES/Vulkan), libhybris+Zink for desktop GL, and a llvmpipe CPU
  fallback.

## Graphics backends

- **libhybris (default)** — glibc programs load the phone's native
  GLES/Vulkan drivers. Best compatibility and performance; it does not
  provide desktop GL, so desktop-GL programs need the Zink backend.
- **libhybris + Zink** — Mesa's Zink translates GL/GLES to Vulkan and
  routes it through libhybris, enabling desktop GL on Wayland and X11
  (EGL; GLX is not supported). It needs a Vulkan 1.3 driver with the
  robustness features Zink requires (e.g. `VK_EXT_robustness2` /
  `robustBufferAccess2`). **On some MediaTek Dimensity devices Zink may
  fail to initialize** because the vendor Vulkan driver does not expose
  those robustness extensions; use the libhybris backend on those
  devices.
- **CPU (llvmpipe)** — software fallback when the GPU path is not
  usable.

## High-level design

- A stock Linux distro, such as Arch Linux ARM or Debian, is downloaded
  and extracted into an app-private rootfs.
- Linux programs, including the distro's package manager, run "inside"
  that rootfs through tawcroot, proot, or a real chroot.
- tawcroot emulates `chroot` and other syscalls to overcome the
  limitations of rootless Android. It is similar to PRoot but faster
  because it uses a single process.
- A Smithay-based Wayland compositor provides the Android integrations,
  including input from the phone's keyboard and touchscreen.
- libhybris lets glibc programs load the standard Android graphics
  drivers. Upstream libhybris does not work on stock Android; [our
  fork](https://github.com/misiku/libhybris) does.

## Limitations

- No real sandboxing of Linux apps beyond Android's own mechanisms.
  tawcroot can be escaped due to its single-process design, and chroot
  runs everything as uid 0.
- With the libhybris backend there is no desktop GL, only the graphics
  APIs the phone provides (generally GLES and Vulkan); use Zink for
  desktop GL where the vendor Vulkan driver supports it.
- Not yet tested or optimized for games.
- Performance is better than alternatives, but not native.
- Official builds are arm64-v8a only. x86_64 is buildable for the
  emulator, but there is no x86_64 release APK yet.
- Requires Android 10+. Android 12+ may kill rootfs processes past ~32
  (the phantom process killer), so heavy parallel jobs can fail. On
  Android 14+, enable Developer options → "Disable child process
  restrictions".
- chroot requires a rooted device, and converting a chroot install back
  to tawcroot/proot needs root to repair file ownership.

## Building

`scripts/build-app.sh` builds the debug APK;
`scripts/app-build-install.sh` builds, installs and launches it. Release
preparation and the F-Droid-style build live in
[notes/release.md](notes/release.md). Host prerequisites and component
builds are in [notes/building.md](notes/building.md).

## Contributing

PRs and issues are both welcome — bug reports, feature requests and
code changes included — but there is no guarantee they can be handled
on any particular timeline. If your issue or PR has LLM-written
content, clearly mark it (ideally with what the LLM wrote). Please
include your app version, phone, Android version and distro (if
relevant).

<details>
<summary>TL;DR, good:</summary>

> ## Issue title: program foo crashes
>
> I'm using Arch on TAWC v1 on my Pixel 10 running stock Android 17.
>
> I installed foo v1.2 with pacman but it crashes on launch. I asked fable about the problem, and it said:
>
> [CLAUDESLOP]

</details>

<details>
<summary>bad:</summary>

> ## PR title: [CLAUDESLOP]
>
> [CLAUDESLOP]

Code:
```
UNEXPLAINED CLAUDESLOP
```

</details>

## Licensing

All code outside of `deps/` is MIT ([LICENSE.MIT](LICENSE.MIT)). There's
some GPLv3 code in the vendored dependencies (termux-shared's
extra-keys widget), so the project as a whole is GPLv3
([LICENSE](LICENSE)).

Per-component attribution for everything bundled in the app is in-app
under Settings → About → Licenses.