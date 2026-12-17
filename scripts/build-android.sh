#!/usr/bin/env bash
set -euo pipefail

# Diretório do próprio script (absoluto), capturado ANTES de qualquer cd
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

ANDROID_API=21
ARCH=arm64
TARGET=aarch64-linux-android
ANDROID_HOME="${ANDROID_HOME:-$HOME/android-sdk}"
NDK="${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/26.1.10909125}"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
CC="$TOOLCHAIN/bin/${TARGET}${ANDROID_API}-clang"
PREFIX="$REPO_ROOT/.android-deps/$ARCH"

if [ ! -x "$CC" ]; then
    echo "ERRO: Compilador não encontrado em: $CC" >&2
    exit 1
fi

export CC CGO_ENABLED=1 GOOS=android GOARCH=$ARCH
export PKG_CONFIG_PATH="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
export CGO_CFLAGS="-I$PREFIX/include"
export CGO_LDFLAGS="-L$PREFIX/lib -static-libgcc"

mkdir -p "$PREFIX"

build_libpcap() {
  local ver=1.10.4
  cd /tmp
  if [ ! -f libpcap-$ver.tar.gz ]; then
    curl -sLO https://www.tcpdump.org/release/libpcap-$ver.tar.gz
  fi
  tar xf libpcap-$ver.tar.gz
  cd libpcap-$ver
  ./configure --host=$TARGET --prefix="$PREFIX" \
    --disable-shared --disable-dbus --without-libnl
  make -j2 && make install
}

build_libusb() {
  local ver=1.0.27
  cd /tmp
  if [ ! -f libusb-$ver.tar.bz2 ]; then
    curl -sLO https://github.com/libusb/libusb/releases/download/v$ver/libusb-$ver.tar.bz2
  fi
  tar xf libusb-$ver.tar.bz2
  cd libusb-$ver
  ./configure --host=$TARGET --prefix="$PREFIX" \
    --disable-shared --disable-udev
  make -j2 && make install
}

if [[ "${1:-}" != "--skip-deps" ]]; then
  if [ ! -f "$PREFIX/lib/libpcap.a" ]; then
    echo "🔧 Construindo libpcap..."
    build_libpcap
  fi
  if [ ! -f "$PREFIX/lib/libusb-1.0.a" ]; then
    echo "🔧 Construindo libusb..."
    build_libusb
  fi
fi

echo "🏗️  Compilando o bettercap..."
cd "$REPO_ROOT"   # caminho ABSOLUTO — imune a qualquer cd anterior
go build -trimpath -ldflags "-s -w" -o bettercap_android_arm64 .
echo "✅ Binário gerado: $REPO_ROOT/bettercap_android_arm64"
