# External storage binds

Per-install binds of host directories into the rootfs, so users can
keep selected rootfs data outside app-private storage — surviving
uninstall and visible to other Android apps. Example: shared storage
(`/storage/emulated/0`) bound at `/home/android`.

All three install methods consume the same list, with different
mechanisms:

- **tawcroot** — `-b src:dst[:ro]` entries in its path-rewrite table
  (not kernel mounts). Uninstall's recursive delete never traverses a
  bind source; the table is rebuilt per spawn.
- **proot** — `-b src:dst[:ro]` path rewrites. `:ro` comes from the
  TAWC proot patch (`deps/proot-patches/08-bind-ro.patch`), which
  returns `EROFS` for write-intent syscalls whose canonical guest path
  lands in a read-only binding.
- **chroot** — real `rbind` mounts in the private `unshare -m`
  namespace created per entry, so they vanish when the shell exits.
  Read-only binds remount the whole rbind tree `ro`. Real mounts need
  stricter validation (below), and [RootfsCleaner]'s mount gate plus
  [ChrootMounter.unmount] remain the uninstall backstop.

At OS-level uninstall no app code runs, so the mount lifetime is what
protects Android-side data: chroot mounts only exist inside the guest
shell's namespace; tawcroot/proot never mount anything.

Method conversion between any pair keeps the bind list; only chroot's
real-mount overlap rules can reject a target (fix the binds first, or
use tawcroot/proot).

## Permission model

Direct path access to shared storage needs `MANAGE_EXTERNAL_STORAGE`
("all files access", Android 11+), granted by the user via a system
settings toggle. Two independent runtime gates in
`install/AllFilesAccess.kt`:

- `declared(context)` — the permission is in the APK manifest at all.
  `-PtawcAllFilesAccess=false` strips it at build time via the
  build-type manifest overlay `app/src/overlays/no-all-files-access/`
  (Google Play treats the permission as sensitive and only allows
  qualifying core use cases; sideload/F-Droid builds keep it). All
  binds UI hides itself when false; nothing else changes, so the same
  code ships both ways.
- `granted()` — `Environment.isExternalStorageManager()`. The
  manage-binds screen deep-links to the settings toggle
  (`openSettings`).

SAF was rejected as an alternative: a `content://` tree URI has no
filesystem path tawcroot could bind; faking one would mean a multi-week
broker-backed VFS with poor POSIX fidelity.

## Data model

`Installation.externalBinds` — a list of `ExternalBind(hostPath,
guestPath, readOnly)` persisted in `metadata.json` (absent on legacy
records = empty). Entries carry `"kind": "path"`; unknown kinds are
skipped on parse so future bind sources stay forward-compatible (ditto
unknown keys, e.g. the retired `label`).

`readOnly` (JSON `"readOnly"`, absent = false so legacy records stay
writable) makes guest writes/deletes into the bind fail with `EROFS`:

- tawcroot emits `-b src:dst:ro` and enforces it centrally at path
  translation (notes/tawcroot/path-translation.md §"Read-only binds").
- proot emits the same `:ro` suffix; patch 08 enforces it in
  `translate_path_ex()` for path-writing syscalls (open with write
  flags, create/mkdir/unlink/rename/link/symlink/chmod/chown/truncate/
  utimes/xattr) plus fd metadata writes (`fchmod`/`fchown`/fsetxattr).
  This is path-level best effort, not a security boundary: a file
  opened writable before entering a bind, or exotic fd-based writes,
  are outside its reach.
- chroot mounts the subtree with toybox `rbind`, then runs a small
  pre-exec guest shell (util-linux/busybox `mount`) that remounts
  every mount in that tree `remount,bind,ro` — Android's toybox mount
  cannot set a per-mount read-only flag. Kernel VFS enforcement then
  covers the whole tree.

The `:ro` suffix is appended only at argv-emit time, never stored in
the paths — the validator's `:` rejection stays load-bearing. There is
no global default: RO-ness is per-bind (the `/ → /android` suggestion
defaults RO, the save-into-storage binds RW) and user-toggleable. It
is the first per-bind permission; if Landlock-style flags grow
(plans/tawcroot-landlock.md), widen to a flags field — parse already
tolerates new keys.

`ExternalBind.validationError()` is the shared structural validator
(absolute paths, no `..`, no `:` — a colon would split the `-b src:dst`
argv pair — and guest ≠ `/`). Every accepting surface runs it: the
manage-binds dialog, `InstallationService.startInstall`, and the spawn
path.

## Spawn path

`ExternalBind.forSpawn(store, rootfs)` resolves the install id from
the rootfs path (`<distros>/<id>/rootfs`) and loads/validates the bind
list from metadata on every spawn — so the broker's RUNINSIDE,
RunCommandOp, the in-app terminal, GUI launches, and the install
pipeline's own in-rootfs steps all pick up binds without threading
`Installation` through their call chains. Tawcroot and proot
pre-create every guest mountpoint before the spawn (proot rejects a
missing bind target). Ordering differs because tie-breaking differs:
tawcroot's table keeps the first-added bind on an equal guest path,
while proot's is last-wins, so proot emits user binds *before* the
built-in set. Either way a more specific user bind wins on longest
guest path, and a user bind cannot shadow a built-in on an equal path.

chroot's real mounts additionally require:

- no guest path equal to, under, or above a built-in mount target
  (`/dev`, `/proc`, `/sys`, `/usr/share/tawc`, `/tmp/.X11-unix`,
  `/run/tawc-ando`, `/apex`, `/vendor`, `/system`, `/system_ext`) —
  `mkdir -p` would write into the mounted source;
- no two user binds that overlap each other (nested mounts would need
  a mountpoint inside the outer bind's host directory);
- the guest target must not lie inside the host source: an `rbind` of
  `/` (or `/data`) into the rootfs, which lives under `/`, includes
  the rootfs in the bind and recurses into itself. On the b6b8358c
  OPPO this hung system_server/USB. `/` itself is allowed but mounted
  **non-recursively** (browse-only; host submounts are not included);
  other ancestors of the target are refused. `ChrootMounter.
  hostBindProblem` implements this at every accepting surface;
- the guest path must resolve inside the rootfs without following a
  symlink (the mount script runs as root).

These are checked at spawn, at install time for a chroot target, in
`MethodConverter.plan`, and in `ManageBindsActivity` when the method is
known. The conflict is a hard error; nothing is silently skipped.

Fail closed everywhere: a structurally invalid bind, a missing host
dir, or a shared-storage bind (`/storage/...`, `/sdcard/...`) without
the all-files grant throws `IOException` with an actionable message
instead of spawning. Never substitute an empty app-private dir — a
session "writing to shared storage" that actually lands app-private
would be data loss at uninstall.

## Install-time binds

No binds exist by default. Binds configured on the install form are
persisted in the initial metadata write, so they're live during the
installation process and first boot. `InstallationService.startInstall`
takes an optional JSON list (`externalBinds` intent extra / broker
`--arg`): an explicit list is honoured as-is; absent means none. The
install form warns (grant / install anyway) when the pending binds need
a grant that's missing, since the fail-closed error would otherwise hit
mid-install.

## Export / import

Binds travel with an exported distro (in its `metadata.json`), but
their **contents never do**: the exporter walks the host install dir
without following anything, and a bind is a per-spawn rewrite (or a
namespace-local mount), so only the empty guest mountpoint dir is
archived. Export/import works for every method. A chroot export first
unmounts leaked binds and chowns+relabels the tree to the app uid
(notes/installation.md "Export / import") so root-run files are
readable. On import into a build without all-files access declared,
shared-storage binds are dropped (that build could never launch them
and has no binds UI); otherwise they're kept even when they would
currently fail closed, and the import form warns.

## UI

- `ManageBindsActivity` — add/edit/remove. Read-only binds show a
  "Read-only" badge on their card; the flag is edited only via the
  add/edit dialog's checkbox. `AllFilesAccess.
  commonDirBinds()` is the suggested set: `/android` ⇐ `/` (the Android
  root; much of it unreadable to the app uid — expected; read-only by
  default, it's browse-only), `/home/android` ⇐ shared storage, and the
  shared-storage folders with
  a standard name on both sides (Download→`/root/Downloads`, Documents,
  Pictures, Music, Movies→`/root/Videos`, plus non-XDG DCIM; all
  writable by default — they exist to be saved into). Unbound
  common dirs (matched by guest path, skipping host dirs that
  verifiably don't exist) render below the active binds as suggestion
  cards with a one-tap accent Add that carries the suggestion's
  default RO-ness (flagged on the card). A typed guest path may start
  with `~`/`~/`; the save handler expands it to `RootfsEnv.GUEST_HOME`
  (`/root`) so persisted binds stay absolute. Two modes: editing an
  existing install's metadata (from the open-distro card in `SettingsActivity`, gated to
  READY/FAILED so edits don't race the service's metadata writes;
  FAILED included because editing binds is how a user recovers a
  fail-closed slot), or round-tripping a JSON list via activity result
  (from `InstallActivity`, pre-install). Shows a grant notice with a
  settings deep link whenever the all-files grant is missing.
  The list scrolls between the intro text and a bottom-anchored "Add
  bind" button (weighted `ScrollView`, so they never overlap — every
  card can be scrolled fully clear of the button). The scroll view has
  a vertical fading edge: without it a card clipped at the viewport's
  bottom edge sits flush against the solid button and reads as hidden
  *behind* it — twice misfiled as a layout bug.
- `DirectoryPickerActivity` — minimal in-app browser over real paths
  for picking host dirs (deliberately not SAF; see above). Host paths
  can also be typed, which matters when the grant isn't given yet and
  the picker can't list shared storage.

## Testing

- Unit: `app/src/test/.../InstallationExternalBindsTest.kt` (metadata
  parse/round-trip/validator, `readOnly` defaults, spawn fail-closed),
  `TawcrootBindSpecsTest.kt` (RO external binds emit `:ro`, writable
  stay 2-field), `ProotArgvTest.kt` (user binds precede built-ins,
  `:ro` suffix), `ChrootMounterTest.kt` (overlap rules, symlink
  containment, generated mount script, `sh -n` parse), `./gradlew
  :app:testDebugUnitTest`.
- Integration: **deliberate coverage gap.** There used to be a full
  lifecycle test (`tests/integration/tests/external_binds.rs`, deleted
  2026-07) covering invalid-binds reject, metadata edits taking effect
  on the next spawn, both-direction shared-storage round-trip,
  revoked-grant fail-closed, and contents surviving uninstall. It was
  removed on purpose: it performed a real multi-GB distro install
  through the dev cache proxy and flipped the persistent
  MANAGE_EXTERNAL_STORAGE appop (`appops set --uid me.phie.tawc ...`),
  which broke the app for later tests/sessions whenever it died
  mid-run. Policy now: integration tests must not install distros, hit
  the cache proxy, or mutate persistent app/device state. If bind
  coverage is wanted again, it needs a design that spawns into a
  fabricated (KB-scale) slot and injects the grant state without
  appops. To exercise this manually: install a disposable slot with
  binds, run the shared-storage round-trip from the old test by hand,
  and flip the grant in Android settings.
