# chroot: mount setup runs on every entry (no fast path)

Each chroot entry is a fresh `su` shell with a private mount
namespace, so `ChrootMounter.mountScript` runs every time and pays a
~400 ms cost. Earlier iterations had a fast path (`if /sys is
mounted`) that skipped setup on repeated invocations because mounts
persisted in the global namespace; the current design is deliberate
to avoid the zygote-fork crash from live binds under
`/data/data/<pkg>` during package fork (notes/chroot.md "Mount
lifecycle").

Not a correctness regression, but a real perf hit for
many-short-commands workflows like integration tests doing one chroot
entry per assertion. Mitigations: batch commands into one `RUN`
(already supported), or a long-lived helper shell inside the chroot
fed commands over a pipe so mount setup happens once per session.
Defer until benchmarks show it matters.