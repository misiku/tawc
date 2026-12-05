#!/bin/bash
# Cross-compile the X11 physical-keyboard IME bridge (fcitx5 DBus input
# context) into an APK asset. Kotlin copies it into each rootfs at
# /usr/local/bin/tawc-ime-bridge on demand (see session/X11Ime.kt).
#
# The helper links libdbus-1, so the host sysroot must contain its headers
# and pc file: `scripts/build-host-sysroot.sh --abi=aarch64` installs the
# `dbus` package (listed in its arch package profile).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ABI="${TAWC_IME_ABI:-aarch64}"
SYSROOT="${TAWC_IME_SYSROOT:-$REPO_DIR/build/sysroots/arch-$ABI}"
OUT_DIR="$REPO_DIR/app/src/main/assets/ime/$ABI"
OUT="$OUT_DIR/tawc-ime-bridge"

case "$ABI" in
    aarch64) TRIPLE=aarch64-linux-gnu ;;
    x86_64)  TRIPLE=x86_64-linux-gnu ;;
    *) echo "ERROR: unsupported ABI '$ABI'" >&2; exit 1 ;;
esac

if [ ! -d "$SYSROOT" ]; then
    echo "ERROR: sysroot $SYSROOT missing; run scripts/build-host-sysroot.sh --abi=$ABI" >&2
    exit 1
fi
if ! pkg-config --exists dbus-1 --define-variable= 2>/dev/null; then
    # Query the sysroot directly below; this only avoids a confusing error.
    :
fi
export PKG_CONFIG_SYSROOT_DIR="$SYSROOT"
export PKG_CONFIG_LIBDIR="$SYSROOT/usr/lib/pkgconfig:$SYSROOT/usr/share/pkgconfig"
export PKG_CONFIG_PATH=
if ! pkg-config --exists dbus-1; then
    echo "ERROR: dbus-1.pc not in $SYSROOT; run scripts/build-host-sysroot.sh --abi=$ABI" >&2
    exit 1
fi

mkdir -p "$OUT_DIR"
"${TRIPLE}-gcc" --sysroot="$SYSROOT" -B"$SYSROOT/usr/lib" -L"$SYSROOT/usr/lib" \
    $(pkg-config --cflags dbus-1) -O2 -Wall -Wextra \
    -o "$OUT" "$REPO_DIR/ime-bridge/tawc-ime-bridge.c" \
    $(pkg-config --libs dbus-1) -Wl,-rpath-link,"$SYSROOT/usr/lib"
chmod 755 "$OUT"
echo "==> $OUT"