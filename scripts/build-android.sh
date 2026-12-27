#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

ANDROID_API=21
ARCHES=("arm64" "x86_64")
ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
NDK="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/26.1.10909125}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"

export CGO_ENABLED=1 GOOS=android

build_libpcap() {
  local target=$1 prefix=$2 ver=1.10.4
  cd /tmp
  [ -f libpcap-$ver.tar.gz ] || curl -sLO https://www.tcpdump.org/release/libpcap-$ver.tar.gz
  rm -rf libpcap-$ver && tar xf libpcap-$ver.tar.gz && cd libpcap-$ver
  ./configure --host=$target --prefix="$prefix" --disable-shared --disable-dbus --without-libnl
  make -j2 && make install
}

build_libusb() {
  local target=$1 prefix=$2 ver=1.0.27
  cd /tmp
  [ -f libusb-$ver.tar.bz2 ] || curl -sLO https://github.com/libusb/libusb/releases/download/v$ver/libusb-$ver.tar.bz2
  rm -rf libusb-$ver && tar xf libusb-$ver.tar.bz2 && cd libusb-$ver
  ./configure --host=$target --prefix="$prefix" --disable-shared --disable-udev
  make -j2 && make install
}

for ARCH in "${ARCHES[@]}"; do
  if [ "$ARCH" = "arm64" ]; then
    GOARCH=arm64; TARGET=aarch64-linux-android
  else
    GOARCH=amd64; TARGET=x86_64-linux-android
    # Otimizacao x86_64: AVX2 (v3). Use v2 se precisar de CPUs mais antigas.
    export GOAMD64=v3
  fi

  CC="$TOOLCHAIN/bin/${TARGET}${ANDROID_API}-clang"
  PREFIX="$REPO_ROOT/.android-deps/$ARCH"

  if [ ! -x "$CC" ]; then
    echo "ERRO: Compilador nao encontrado: $CC" >&2; exit 1
  fi

  export GOARCH CC
  export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
  export CGO_CFLAGS="-I$PREFIX/include -O3 -fno-plt"
  export CGO_LDFLAGS="-L$PREFIX/lib -static-libgcc -Wl,--gc-sections"
  mkdir -p "$PREFIX"

  [ -f "$PREFIX/lib/libpcap.a" ]    || { echo "libpcap $ARCH...";    build_libpcap "$TARGET" "$PREFIX"; }
  [ -f "$PREFIX/lib/libusb-1.0.a" ] || { echo "libusb  $ARCH...";    build_libusb "$TARGET" "$PREFIX"; }

  cd "$REPO_ROOT"
  echo "bettercap $ARCH..."
  go build -buildvcs=false -trimpath \
    -gcflags="all=-trimpath=$REPO_ROOT" \
    -ldflags="-s -w" \
    -o "bettercap_android_${ARCH}" .
  echo "OK: $REPO_ROOT/bettercap_android_${ARCH}"
done
