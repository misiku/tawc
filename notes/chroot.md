# chroot — Magisk-`su` install method

Real `chroot(2)` into the rootfs via Magisk's `su`. Fastest path
(no syscall translation, no ptrace tracer), but needs root and
runs everything inside the chroot as uid 0.

**Status: dev-only (debug builds).** [tawcroot](tawcroot/README.md) is
the default and proot is the equal compatibility option; both ship in
release builds. chroot stays in debug builds because it needs root —
it's the syscall-translation-free baseline for perf comparison and the
fastest way to repro rootfs-side bugs against a stock Arch userland.
`app/build.gradle.kts` flips `BuildConfig.METHOD_CHROOT_ENABLED` off
for release.

## What it ships

| file                         | role |
| ---------------------------- | ---- |
| `ChrootMethod.kt`            | `startInside` — pipes [ChrootMounter.mountScript] + the in-rootfs `exec chroot $rootfs … /bin/bash …` to a single `su -c 'exec unshare -m -- /system/bin/sh'` over stdin. `su` already puts the command in its own session (no extra `setsid`, which would detach and break launch matching). One shell per entry; mounts torn down when it exits. |
| `ChrootMounter.kt`           | Builds the bind-mount shell snippet (`mountScript`) — `/apex /vendor /system /system_ext /dev /sys /proc /dev/pts /usr/share/tawc`, plus a private tmpfs at `/dev/shm` (Android's `/dev` bind has no shm dir). Also provides defensive-cleanup `unmount` for [RootfsCleaner] to call from uninstall. |
| `Su.kt`                      | Wrapper around Magisk `su`. Pipes the script via stdin (no shell-quoting headaches), streams combined stdout/stderr line-by-line via a callback. The non-mount-master path wraps in `unshare -m`. |
| `RootfsCleaner.kt`           | The one and only delete path (all methods, see [notes/installation.md](installation.md)): kill guest processes → unmount strictly → mount gate → `find -xdev -depth -delete` via `su`. Used by uninstall; never by install. |

The shared install pipeline (download / verify / extract /
configure / pacman bootstrap) is method-agnostic and lives in
[notes/installation.md](installation.md). chroot only contributes
its `startInside` override; [RootfsCleaner] derives the chroot-only
wipe facts (kernel mounts, root-owned guests) from the method key
recorded in metadata.

## Mount lifecycle

Magisk's `su` inherits the **calling** process's mount namespace by
default — bind mounts done inside one `Su.run` would persist into the
app's namespace and pile up across calls. The recursive
`/data/data/<pkg> → <rootfs>/data/data/<pkg>` bind in particular is
the smoking gun: it makes `find -xdev` walk back into itself ("loop
detected") and the uninstall delete fails on a tree it created
moments earlier. To keep each invocation isolated, [Su.run] wraps the
non-mount-master path in `unshare -m` so every script gets its own
private mount namespace that's torn down when the script exits.

The canonical chroot entry point is [ChrootMethod.startInside], which
pipes [ChrootMounter.mountScript] + the chroot exec to `su` over stdin
as one shell — the mounts exist for the lifetime of that shell and
never leak. The mount logic is rebuilt fresh in Kotlin on every entry,
so changes pick up without reinstalling. There is no separate `MOUNT`
operation because there can't be — the mounts only exist for the
lifetime of that one shell. This avoids polluting the global mount
table with stale entries (and avoids the zygote-fork crash that
follows when `/data/data/<pkg>/...` has live bind mounts during
package fork).

The install path **never** touches mounts. It can't possibly delete
through one because it doesn't delete at all (the gate guarantees an
empty slot). Mount cleanup belongs to the uninstall path
([RootfsCleaner]); see *Uninstall pipeline* in
[notes/installation.md](installation.md).

External binds join the same script after the built-in mounts:
`mount -o rbind <host> $ROOTFS<guest>`. Android's toybox mount cannot
set a per-mount read-only flag (`remount,bind,ro` is ignored/errors and
`bind,ro` degrades to rw), so read-only binds get a second step: a
small `chroot $ROOTFS /bin/sh` prelude runs the distro's own mount and
remounts every mount in the rbind tree `remount,bind,ro`. That requires
the guest to have `mount` and `awk` (all supported distros do); failure
aborts the spawn rather than silently leaving the bind writable.
Because these are real mounts, a bind target may not overlap a
built-in mount or another bind, and may not resolve through a symlink;
the checks live in [ChrootMounter] and run at spawn, install,
conversion and bind-edit time. A target must also not sit inside the
host source: `rbind`ing `/` (or `/data`) into the rootfs would include
the rootfs itself and recurse — this bricked USB/system_server on the
test device. `/` is mounted non-recursively instead; other ancestors
are rejected. The private `unshare -m` means they
exist only for that shell, so a guest crash cannot leak them past the
entry. `RootfsCleaner` still unmounts defensively and re-checks the
mount gate before deleting.

`ChrootMounter.unmount` `realpath`s the rootfs before scanning
`/proc/mounts`, because Kotlin's `File.absolutePath` returns the
`/data/user/0/...` symlink form while `/proc/mounts` reports the
canonical `/data/data/...` form — naive substring matching misses
every entry. The match is also a strict prefix check (`==` or starts
with `r"/"`) so paths containing `.` don't over-match other mounts.

## Method conversion

A READY chroot slot can switch to tawcroot/proot, and a READY
tawcroot/proot slot can switch to chroot, in debug builds (release
builds don't ship chroot). `MethodConverter`:

- **Enters** chroot without chowning: a real chroot runs uid 0 and can
  use the existing app-owned tree, which keeps `TawcInstaller`'s
  upgrade refresh and `LinkerConfig.install` (both app-uid writes)
  working. A converted slot's files the app placed stay app-owned;
  root processes inside the chroot create root-owned files. (Fresh
  installs are normalized at install time, not here — see below.)
- **Leaves** chroot by unmounting leaked binds (`ChrootMounter.unmount`),
  recursively `chown -R -h`-ing the install tree back to the app uid
  via `su`, and relabeling it with the app data SELinux context. The
  relabel is required: files created inside the chroot by root (su
  domain) carry `app_data_file` without the app's MCS categories, and
  the app-domain guest is denied access after the flip (Chromium's
  `SingletonLock` readlink returned EACCES). This needs root; without
  `su` the conversion is rejected.
- Conversion to chroot carries external binds; it is rejected only
  when the binds overlap a built-in mount or each other (real mounts
  can't create nested mountpoints without writing into a host source;
  see notes/external-binds.md) or the slot uses the debug `packages`
  bootstrap flavor (tawcroot-only).
- `ChrootMethod.startInside` now calls `DistroBusy.check`, so a
  conversion can't race a newly spawned chroot guest.

Fresh chroot installs start from a root-extracted tarball, so
`TawcInstaller.installInto` hands the tree to the app uid once (`chown
-R -h` + SELinux relabel) before its app-uid provider writes. That
makes fresh and converted slots identical in ownership: `/root` is
writable for the dropped-uid GUI, provider refresh keeps working, and
the later chroot→tawcroot chown is a no-op. The trigger is a cheap
stat of the rootfs top dir and `/root` (either being root-owned means
the tree hasn't been handed over yet); after migration it is one stat
on later app starts.

Exporting a chroot slot needs the same normalization: after quiescing,
`DistroExporter` unmounts leaked binds and calls the same
`AppOwnership.chownTreeToApp`, because guest root processes can leave
root-owned files or su-domain labels the app-uid archive walk cannot
read. chroot itself keeps working after the chown (it runs as uid 0),
and the archive format is method-agnostic.

## GUI clients

Wayland GUI clients work in practice on a real device (GTK4 demo, Node
Editor, SuperTuxKart) even though chroot guests run as `u:r:su:s0` while
the compositor runs as `untrusted_app`. The compositor's buffer import
has no uid/domain checks and its sockets are 0777; the earlier claim
that cross-domain AHB fds are dropped was wrong.

Chromium/Electron additionally need POSIX shared memory. Android's
`/dev` has no `shm` dir, and binding the whole `/dev` over the rootfs
hides the rootfs's own `/dev/shm`; `mountScript` therefore mounts a
private 4G tmpfs there. Without it Debian Chromium's
`/etc/chromium.d/dev-shm` probe sees an empty `findmnt` result, fails to
add `--disable-dev-shm-usage`, and Chromium exits before creating a
window. VS Code (Electron) fails the same way. Fixing `/dev/shm` is
preferable to adding the flag because other shm users get it too.

Chromium/Electron also cannot run as the chroot's uid 0 on this kernel:
their zygote drops all capabilities before forking children, and once
uid 0 has neither `CAP_SYS_RESOURCE` nor `CAP_SYS_ADMIN` the kernel's
RLIMIT_NPROC/ucount accounting refuses fork and `clone3` with `EAGAIN`
(`pthread_create: Resource temporarily unavailable`), killing every
GPU/renderer process. `EntryLauncher.guiCommand` therefore wraps
Chromium-family entries in `setpriv --reuid=<app uid> --regid=<app uid>
--groups=<video gid> --` on chroot installs; the app uid owns the
rootfs (both fresh and converted slots — see the install-time handoff
above) and the Wayland/X11 sockets, so this is the same identity
tawcroot/proot use. Other GUI clients keep the chroot's uid 0.

The drop keeps `/dev/video32`'s group (`stat -c %g`, dynamic) in the
`setpriv --groups` list, so the app-uid process can still open the
`msm_vidc` decoder (`root:<video group>` 0660) for hardware decode;
`/dev/dri/renderD128` is 0666. SELinux does not change on setuid, so
the process stays in the `su` domain and keeps that domain's device
access. This keeps the future VA-API path open without requiring uid 0.

The per-distro PulseAudio supervisor follows the same identity rule:
under chroot `GuestAudio` runs its script via `setpriv` as the app uid
(notes/audio.md), because real-root PulseAudio cannot read the
app-owned HOME and its runtime dir must be reachable by the dropped-uid
GUI clients. The pipe-sink FIFO is pre-created by the app process under
a per-start name so it carries the app's MCS categories; the su-domain
daemon reuses that inode (a daemon-created FIFO would be unreadable by
the app).

The in-app terminal *does* work: `ChrootMethod.ptyShellExec` writes the
bind/chroot entry script to the app cache and hands the pty to a
`su` child (`su -c 'unshare -m -- sh script'`), so the shell gets a
real controlling tty without any cross-domain fd passing. SukiSU's su
prints a harmless `tty: ttyname error: Inappropriate ioctl for device`
once at startup; input, readline and job control work. The pty child
and shell run as root, so the app cannot `kill(2)` them: closing a tab
(or hangup at Exit/task removal) goes through
`TerminalCapableMethod.signalPty`, whose chroot override kills the pty
process group via `su` (`kill -SIG -- -<pid>`); tawcroot/proot use the
default direct signal.

## Parked dev-only issues

chroot is debug-build-only and not on the path to a fix. The
following issues are documented here so they don't sit in `issues/`
clogging the real backlog. Re-promote to `issues/` only if chroot
stops being dev-only. proot's known limitations are at the bottom of
[notes/proot.md](proot.md).

### Every process inside the chroot runs as uid 0

`ChrootMethod.startInside` does `chroot $rootfs … /bin/bash -l`
(ChrootMethod.kt:67,69) without dropping privileges, so bash, weston,
Firefox, GTK demos, anything launched via `rootfs-run` or any future
in-app Wayland client launcher runs as root. Inertia, not a kernel
requirement — sshd / systemd-nspawn / podman all do "privileged
setup, then `setuid()` to a regular user before exec'ing the
workload."

What's wrong with everything-as-root: lots of desktop software
dislikes it (GNOME warnings, Firefox refuses to start as root,
browser sandboxing reacts oddly, Electron flakiness); `/home/...`
files end up root-owned (Firefox profile, dotfiles) and the ownership
is wrong when inspected via host `rootfs-run` or any future file
sharing; less robust against buggy Wayland clients trashing
`/etc`/`/usr`; mismatches the proot shape (proot lies via `-0` so
processes "appear to be" uid 0 but on-disk owner is the app uid).

The right model is two execution modes picked by the caller:
**as-root** for one-time setup and `pacman` (which refuses non-root
anyway), **as-user** for user-launched apps. A single regular user
inside the rootfs (`useradd -m user`, uid 1000) suffices — the
wayland socket is mode 0777, no remapping needed. Concrete changes:
a new `Distro.createUser` step (`useradd -m -s /bin/bash user`,
optional `/etc/sudoers.d/wheel`); `InstallationMethod.runInside`
grows an `asUser: Boolean` (chroot side appends
`setpriv --reuid=1000 --regid=1000 --clear-groups --` to the chroot
exec); proot mirrors with `setpriv` (or accepts that proot already
lies enough that uid doesn't matter — TBD); Wayland client launches
pass `asUser=true`; `ArchPacmanCommon.installBasePackages` keeps
`asUser=false`; `scripts/rootfs-run.sh` defaults to as-user with a
`--root` opt-in. Existing installs keep working if `asUser` defaults
to false on legacy installs without a `user` account; new installs
get the user at install time. Optional one-shot upgrade at launcher
startup (`useradd` if `/home/user` is missing). Out of scope:
multi-user chroots, UID mapping, in-chroot sudo.

### Mount setup runs on every chroot entry — no fast path

(The referenced `ChrootRunner.run` is now `ChrootMethod.startInside`,
but the behaviour is unchanged.) Each entry is a fresh `su` shell
with a private mount namespace, so `ChrootMounter.mountScript` runs
every time and pays a ~400ms cost. Earlier iterations had a fast
path (`if /sys is mounted`) that skipped setup on repeated
invocations because mounts persisted in the global namespace; the
new design is deliberate to avoid the zygote-fork crash from live
binds under `/data/data/<pkg>` during package fork (see *Mount
lifecycle* above). Not a correctness regression but a real perf hit
for many-short-commands workflows like integration tests doing one
chroot entry per assertion. Mitigations: batch commands into one
`RUN` (already supported), or a long-lived helper shell inside the
chroot fed commands over a pipe so mount setup happens once per
session. Defer until benchmarks show it matters.
