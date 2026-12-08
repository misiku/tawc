#!/bin/bash
# Assert a release APK contains every method this build ships and the
# matching license attributions. Usage:
#   scripts/check-release-apk-contents.sh <apk>
set -euo pipefail

APK="${1:-}"
[ -n "$APK" ] && [ -f "$APK" ] || {
    echo "usage: $(basename "$0") <release.apk>" >&2
    exit 2
}
command -v unzip >/dev/null || { echo "ERROR: unzip not found" >&2; exit 1; }

LIST="$(unzip -Z1 "$APK")"
has() { grep -qxF "$1" <<<"$LIST"; }

# Every ABI that ships tawcroot must also ship proot (release defaults
# are tawcroot,proot,chroot; chroot needs no bundled native lib, so it
# adds nothing to check here). --graphics may still vary.
abis="$(sed -n 's#^lib/\([^/]*\)/libtawcroot\.so$#\1#p' <<<"$LIST" | sort -u)"
[ -n "$abis" ] || { echo "ERROR: no libtawcroot.so in $APK" >&2; exit 1; }

fail=0
for abi in $abis; do
    for lib in libproot.so libproot-loader.so; do
        if ! has "lib/$abi/$lib"; then
            echo "ERROR: missing lib/$abi/$lib" >&2
            fail=1
        fi
    done
done

for marker in "proot (Termux fork)" "talloc (statically linked into proot)"; do
    if ! unzip -p "$APK" assets/licenses.json | grep -qF "$marker"; then
        echo "ERROR: assets/licenses.json lacks '$marker'" >&2
        fail=1
    fi
done

# The default release build ships the Mesa-Zink asset; whenever it is
# present, the license screen must attribute Mesa.
if grep -q '^assets/mesa-zink/.*/mesa-zink\.tar$' <<<"$LIST"; then
    if ! unzip -p "$APK" assets/licenses.json | grep -qF 'Mesa (gallium/Zink and gfxstream-vk assets)'; then
        echo "ERROR: Mesa-Zink asset shipped without its license entry" >&2
        fail=1
    fi
fi

[ "$fail" = 0 ] && echo "release APK contents OK: $(echo "$abis" | tr '\n' ' ')"
exit "$fail"