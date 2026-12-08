# Audio output

**Status: playback shipped (2026-12-06).** No capture yet. Works on
tawcroot, proot and chroot; chroot uses the same bridge.

## Path

```
guest app (Firefox, mpv, SDL, paplay, …)
  → PulseAudio (native or pulse protocol; ALSA via pulseaudio-alsa/libasound2-plugins)
  → module-pipe-sink
  → /usr/share/tawc/audio-out-<installId>   (host: <dataDir>/share/audio-out-<id>)
  → PcmPlayer (Kotlin, one thread per distro)
  → AudioTrack (48 kHz, s16le, stereo)
  → Android speaker / headset / Bluetooth
```

Each READY install gets its own endpoint and its own PulseAudio
process; AudioFlinger mixes the resulting tracks. The FIFO name uses
the install id (`Installation.ID_PATTERN` makes it a safe filename), so
two distros never interleave PCM. The wire format is fixed:
48000 Hz, s16le, 2 channels, 4 bytes per frame (`AudioFormat`).

## Why PulseAudio rather than PipeWire

`plans/audio.md` preferred PipeWire. On device (OnePlus/ColorOS,
Android 16, targetSdk 36) PipeWire 1.6.12 failed in two ways under both
proot and tawcroot:

- `libpipewire-module-access` reads `/proc/<pid>/root`; SELinux denies
  it to the app uid, so every client is classified as a flatpak and
  waits for portal permissions. With
  `access.socket = { pipewire-0 = "unrestricted", … }` and a
  `client.access=unrestricted` property for WirePlumber the registry
  works, but **no node ever exposes ports** — the pipe-tunnel sink and
  `module-null-sink` both stay at `n-input-ports: 0` and never play.
- That looked like a PipeWire adapter/port creation problem in this
  seccomp/ptrace environment, not a config issue.

PulseAudio 17 + `module-pipe-sink` is one process, has no
WirePlumber/D-Bus dependency for this path, and was verified end to
end on both methods (`paplay`, 115 456 frames, 0 underruns). Revisit
PipeWire only if its port/registry problem is fixed; the Android
bridge does not care which server feeds the FIFO.

## Guest side

`GuestAudio` starts one daemon per distro:

```sh
export XDG_RUNTIME_DIR=/tmp
export PULSE_SERVER=unix:/tmp/tawc-runtime/pulse/native
mkdir -p /tmp/tawc-runtime/pulse && chmod 700 /tmp/tawc-runtime
rm -f /tmp/tawc-runtime/pulse/native
read _ _ _ _ pgid _ < /proc/$$/stat
echo "$$ $pgid" > /usr/share/tawc/audio-out-<id>.pid
exec pulseaudio -n --daemonize=no --exit-idle-time=-1 \
  -L "module-native-protocol-unix socket=/tmp/tawc-runtime/pulse/native auth-anonymous=1" \
  -L "module-pipe-sink file=/usr/share/tawc/audio-out-<id> format=s16le rate=48000 channels=2"
```

`auth-anonymous=1` is safe: the socket lives in an app-private 0700
directory inside the rootfs. `PULSE_SERVER` and `PULSE_RUNTIME_PATH` are
set for every guest spawn in `RootfsEnv`, so no per-app configuration
is needed. The server keeps logs in `/tmp/tawc-audio.log` (guest). Each start's
supervisor script first stops any previous `pulseaudio` for the distro:
chroot's `su` detaches the daemon, so an app restart can orphan one.

Under chroot the supervisor is materialised as
`/tmp/tawc-audio-supervisor-<id>.sh` and run via
`setpriv --reuid=<app uid> --regid=<app uid> --clear-groups --`.
chroot guests are real uid 0; PulseAudio as root cannot read the
app-owned HOME (`Home directory not accessible`) and would create a
root-only `/tmp/tawc-runtime`, which the dropped-uid Chromium cannot
traverse. The daemon also runs in the `su` SELinux domain, so files it
creates lack the app's MCS categories. The FIFO is therefore
**pre-created by the app process** under a per-start name
(`audio-out-<id>-<nonce>`) and the daemon reuses that inode; a
daemon-created FIFO is unreadable by the app (`avc: denied { write }
... tclass=fifo_file`). A root-side prelude removes old FIFOs (except
the current name) and the legacy fixed name, chowns
`/tmp/tawc-runtime` to the app uid, and clears a stale `pulse/` dir (the
DBus `bus`/`dbus-1` entries are left alone). `GuestAudio.stop` signals
the su-domain daemon through `Su.run`, because untrusted_app cannot
signal it. The `.pid` file carries both `$$` (the pid PulseAudio keeps
through `exec`) and the shell's pgrp: only a pgrp the daemon created
itself (`pgid == pid`, the tawcroot/proot setsid case) is killed as a
group; otherwise only that pid is signalled. tawcroot/proot already run
the daemon as the app uid.

The daemon is started on demand by `UserRootfsSession.startInside`
(GUI launches, broker commands) and `TerminalPane.spawn` (interactive
terminal). The `tawc-audio-start` thread **stays alive in
`process.waitFor()`** for the daemon's lifetime; returning immediately
gets the child SIGKILLed by Android's process cleanup a few ms after
exec. The `audio-start` debug action uses the same persistent thread.

`module-pipe-sink` creates the FIFO. The Android reader is attached
**after** the daemon reports it, never before: PulseAudio may
unlink/recreate the endpoint, and an early reader would poll an
orphaned inode.

### Latency control

The pipe sink renders from the wall clock (`use_system_clock_for_timing`)
and writes only about one render chunk ahead, so in normal operation the
queue stays in the tens of milliseconds. A scheduler stall is different:
the producer keeps rendering at wall-clock speed while the consumer is
blocked in `AudioTrack.write`, and the backlog that builds up during the
stall never drains on its own (producer and consumer both run at
real-time afterwards). With a bare 64 KiB pipe that meant dropped audio;
with a 1 MiB pipe it meant seconds of permanent A/V desync.

`FifoPcmSource` keeps the 1 MiB pipe for stall headroom, then measures
the queue with `FIONREAD` (`FileInputStream.available` on a dup'd fd)
before each read. Above 250 ms it discards the oldest whole frames down
to 80 ms and counts them in `dropped`; one discontinuity replaces the
permanent offset. `AudioTrack` uses a 150 ms buffer, so the steady path
is roughly 150 ms + one PulseAudio render chunk.

The pipe sink renders silence continuously even with no client.
`PcmPlayer` does not feed an `AudioTrack` for all-zero chunks (that would
hold audio focus forever and keep the track busy); it releases the track
and abandons focus after 2 s without non-silent audio.

### tawcroot specifics

- `/dev/shm` is an **app-owned directory bound over `/dev/shm`** for
  every tawcroot spawn (`TawcrootMethod` creates `<rootfs>/dev/shm`,
  mode 01777). tawcroot's SIGSYS `shm_open` emulation is not enough:
  libpulse opens and probes the directory itself, and the host
  `/dev/shm` is SELinux-denied to the app. proot already binds an
  app-private `proot-dev-shm`; pick it up from `ProotMethod`.
- tawcroot's fake root made libpulse send `SCM_CREDENTIALS` with
  uid/gid 0. The kernel rejects an explicit uid that does not match
  the sender (`EPERM`), killing the Pulse connection right after
  `client authenticated anonymously`. `tawcroot/src/syscalls_socket.c`
  (`strip_credentials`) removes only the `SCM_CREDENTIALS` cmsg from
  `sendmsg`; `SCM_RIGHTS` and every other cmsg are preserved. Pulse's
  `auth-anonymous` does not need it, and the kernel's `SO_PASSCRED`
  credentials on the socket are still the real app uid.

## Lifecycle and cleanup

- `Reason.Audio(distroId)` pins `SessionService` while the daemon runs;
  `SessionService.describe` shows "audio".
- `GuestAudio.stop(id)` reads the daemon pid and the shell's pgrp from
  the `.pid` file and sends `SIGTERM`/`SIGKILL` to `-pid` only when the
  daemon is its own group leader, else to the bare pid. This matters:
  chroot deliberately has no `setsid`, so its shell inherits the app's
  process group, and on Android every process forked from zygote —
  `system_server`, SystemUI, every app — shares that pgrp. A group kill
  of it took the whole system down when Exit/audio-off stopped a chroot
  daemon. It then stops the reader, deletes the FIFO and pid file, and
  releases the hold (the `UserRootfsSession` waiter also releases it).
- `SessionExit` calls `GuestAudio.stopAll()` and
  `AudioBridge.stopAll()` before its generic rootfs kill pass; the
  `audio:<id>` operation is treated as a live install op.
- `TawcApplication` unlinks stale `share/audio-out-*` files at startup;
  a killed app process leaves them behind.
- `test-init` stops both singletons so tests cannot leak a daemon.

## Packages and setup

`Distro.audioPackages` / `installAudioPackages`:

- Arch family (Arch ARM/x86, Manjaro): `pulseaudio pulseaudio-alsa`
  (removes `pipewire-pulse`, `pipewire-alsa`, `pipewire-audio` first).
- Debian sid: `pulseaudio pulseaudio-utils libasound2-plugins`.
- Void and other dev-only distros: unsupported (`audioPackages` empty;
  the UI hides the setup action).

New installs run the audio step after the base package set; a failure
is logged but does not fail the install. An existing READY slot gets a
one-click **Install audio support** action in the distro info pane
(`InstallationService` `AUDIO_SETUP` / `audio:<id>` operation). The
button is shown only when `usr/bin/pulseaudio` is missing and the
distro supports audio (`AudioSupport`).

## Limitations

- One PulseAudio process per distro; each is a guest process under the
  phantom-process cap. Several distros playing at once is allowed
  (separate FIFOs) but multiplies processes.
- `module-pipe-sink` keeps the daemon and the FIFO active; the Android
  reader drops the track and focus after 2 s without non-silent audio,
  but the guest daemon keeps running until Exit / audio disabled. The
  notification says "audio".
- No capture/microphone, no per-stream volume UI. Clock drift between
  the Pulse pipe sink and AudioTrack shows up as rare underruns on very
  long playback; 150 ms of AudioTrack buffering hides the normal case.
  A stall that outgrows the 250 ms backlog threshold is audible as a
  skip (`dropped` in `audio-status`).
- Running PulseAudio as "root" (the fake root) prints a warning; D-Bus
  and RTKit are absent, so it runs with normal scheduling. Both are
  harmless.
- chroot's `/dev/shm` is a private tmpfs mounted by `ChrootMounter`
  (Android's `/dev` has no shm dir); the debug method is not part of the
  release acceptance matrix.

## Debug surfaces

From `scripts/tawc-exec.sh`:

| Action | Purpose |
|--------|---------|
| `audio-start --arg id=<id>` | start the daemon, wait, print status |
| `audio-stop --arg id=<id>` | stop daemon/reader/endpoint |
| `audio-status [--arg id=<id>]` | one `key=value` line per distro |
| `audio-set-enabled --arg enabled=true\|false` | toggle `Settings.audioOutput` |
| `audio-bridge-start/stop --arg id=<id>` | reader + FIFO only (no daemon) |
| `guest-run --arg id=<id> --arg cmd=<shell>` | run a guest command with the production spawn/hold path |

`audio-status` keys: `guest`, `alive`, `pid` (pgid), `endpoint`,
`id`, `state`, `bytes`, `frames`, `underruns`, `paused`, `queued_ms`
(current FIFO backlog), `dropped` (bytes skipped by the backlog trim).

Manual check:

```sh
scripts/tawc-exec.sh --action audio-start --arg id=sid
TAWC_INSTALL_ID=sid scripts/rootfs-run.sh 'paplay /tmp/tone.wav'
scripts/tawc-exec.sh --action audio-status --arg id=sid   # frames grows, underruns 0
scripts/tawc-exec.sh --action audio-stop --arg id=sid
```

JVM tests: `AudioFormatTest`, `AppPathsTest`, `SessionHoldsTest`
(`summaryCountsAudio`), plus the existing suite.