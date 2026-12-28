#!/usr/bin/env bash
set -euo pipefail

export NDK="/opt/android-sdk/ndk/28.2.13676358"
export LLVM="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin"
export API=26
export PREFIX="/home/antigravity/unvanquished-android/android-deps-arm64"
export SRC_DIR="/home/antigravity/unvanquished-android/android-deps-src"
export BUILD_DIR="/home/antigravity/unvanquished-android/android-deps-build"
export JOBS=$(nproc)

export CC="${LLVM}/aarch64-linux-android${API}-clang"
export CXX="${LLVM}/aarch64-linux-android${API}-clang++"
export AR="${LLVM}/llvm-ar"
export RANLIB="${LLVM}/llvm-ranlib"
export STRIP="${LLVM}/llvm-strip"
export NM="${LLVM}/llvm-nm"
export CFLAGS="-O2 -fPIC -I${PREFIX}/include"
export LDFLAGS="-L${PREFIX}/lib"
export CC_FOR_BUILD="gcc"
export PATH="${LLVM}:${PATH}"

mkdir -p "${SRC_DIR}" "${BUILD_DIR}"

# 1. GMP 6.3.0
if [ ! -f "${PREFIX}/lib/libgmp.a" ]; then
  echo ">>> Downloading GMP 6.3.0..."
  if [ ! -d "${SRC_DIR}/gmp-6.3.0" ]; then
    curl -fL "https://ftp.gnu.org/gnu/gmp/gmp-6.3.0.tar.xz" -o "${SRC_DIR}/gmp-6.3.0.tar.xz" \
      || curl -fL "https://gmplib.org/download/gmp/gmp-6.3.0.tar.xz" -o "${SRC_DIR}/gmp-6.3.0.tar.xz"
    tar -xf "${SRC_DIR}/gmp-6.3.0.tar.xz" -C "${SRC_DIR}"
  fi
  echo ">>> Configuring & building GMP 6.3.0 for Android ARM64..."
  rm -rf "${BUILD_DIR}/gmp" && mkdir -p "${BUILD_DIR}/gmp"
  env -C "${BUILD_DIR}/gmp" "${SRC_DIR}/gmp-6.3.0/configure" \
    --host=aarch64-linux-android \
    --prefix="${PREFIX}" \
    --enable-static --disable-shared \
    --disable-assembly
  make -C "${BUILD_DIR}/gmp" -j "${JOBS}"
  make -C "${BUILD_DIR}/gmp" install
fi

# 2. Nettle 3.10.1
if [ ! -f "${PREFIX}/lib/libhogweed.a" ]; then
  echo ">>> Downloading Nettle 3.10.1..."
  if [ ! -d "${SRC_DIR}/nettle-3.10.1" ]; then
    curl -fL "https://ftp.gnu.org/gnu/nettle/nettle-3.10.1.tar.gz" -o "${SRC_DIR}/nettle-3.10.1.tar.gz" \
      || curl -fL "https://mirror.cyberbits.eu/gnu/nettle/nettle-3.10.1.tar.gz" -o "${SRC_DIR}/nettle-3.10.1.tar.gz"
    tar -xf "${SRC_DIR}/nettle-3.10.1.tar.gz" -C "${SRC_DIR}"
  fi
  echo ">>> Configuring & building Nettle 3.10.1 for Android ARM64..."
  rm -rf "${BUILD_DIR}/nettle" && mkdir -p "${BUILD_DIR}/nettle"
  env -C "${BUILD_DIR}/nettle" "${SRC_DIR}/nettle-3.10.1/configure" \
    --host=aarch64-linux-android \
    --prefix="${PREFIX}" \
    --libdir="${PREFIX}/lib" \
    --enable-static --disable-shared \
    --enable-public-key \
    --disable-assembler \
    --disable-documentation \
    --with-include-path="${PREFIX}/include" \
    --with-lib-path="${PREFIX}/lib"
  make -C "${BUILD_DIR}/nettle" -j "${JOBS}" libnettle.a libhogweed.a
  make -C "${BUILD_DIR}/nettle" install-headers install-static
fi

echo "=== GMP + NETTLE ANDROID ARM64 BUILT SUCCESSFULLY ==="
ls -lh "${PREFIX}/lib/libgmp.a" "${PREFIX}/lib/libnettle.a" "${PREFIX}/lib/libhogweed.a"
