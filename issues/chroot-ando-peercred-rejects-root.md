# chroot: ando always fails after connect (peercred rejects uid 0)

Chroot guests run as real root (`su` → `unshare -m` → chroot), and the
ando broker's peercred gate rejects any uid != the app uid — including
0. The per-distro toggle and the bind plumbing work, but an enabled
chroot distro's `ando` fails after connect.

This predates the per-distro toggle (the old shared socket was equally
gated). The chroot bind plumbing is kept for shape-consistency with
the other methods; tawcroot and proot work because their guests run as
the app uid.

Do not "fix" this by admitting uid 0 at the gate without thought — root
can reach every method's listener, not just chroot's. A safe fix needs
a chroot-specific credential/token (e.g. a per-spawn secret or a
bind-mounted broker socket) rather than trusting uid 0. See
notes/ando.md "chroot" and its security model.