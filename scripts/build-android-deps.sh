#!/usr/bin/env bash
set -euo pipefail

export NDK="/opt/android-sdk/ndk/28.2.13676358"
export TOOLCHAIN="${NDK}/build/cmake/android.toolchain.cmake"
export API=26
export ABI="arm64-v8a"
export ROOT="/home/antigravity/unvanquished-android"
export SRC_DIR="${ROOT}/android-deps-src"
export BUILD_DIR="${ROOT}/android-deps-build"
export PREFIX="${ROOT}/android-deps-arm64"
export JOBS=$(nproc)

mkdir -p "${SRC_DIR}" "${BUILD_DIR}" "${PREFIX}/lib" "${PREFIX}/include/opus"

COMMON_CMAKE=(
  -G Ninja
  -DCMAKE_TOOLCHAIN_FILE="${TOOLCHAIN}"
  -DANDROID_ABI="${ABI}"
  -DANDROID_PLATFORM="android-${API}"
  -DANDROID_STL=c++_shared
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_INSTALL_PREFIX="${PREFIX}"
  -DCMAKE_PREFIX_PATH="${PREFIX}"
  -DCMAKE_FIND_ROOT_PATH="${PREFIX}"
  -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=BOTH
  -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH
  -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
  -DCMAKE_POLICY_VERSION_MINIMUM=3.5
)

clone_repo() {
  local name="$1" url="$2" tag="$3"
  if [ ! -d "${SRC_DIR}/${name}" ]; then
    echo ">>> Cloning ${name} (${tag:-default})..."
    if [ -n "${tag}" ]; then
      git clone --depth=1 --branch "${tag}" "${url}" "${SRC_DIR}/${name}"
    else
      git clone --depth=1 "${url}" "${SRC_DIR}/${name}"
    fi
  fi
}

# 1. Clone all repos
clone_repo "SDL"           "https://github.com/libsdl-org/SDL.git"             "release-3.4.22"
clone_repo "openal-soft"   "https://github.com/kcat/openal-soft.git"           "1.23.1"
clone_repo "ogg"           "https://github.com/xiph/ogg.git"                   "v1.3.6"
clone_repo "vorbis"        "https://github.com/xiph/vorbis.git"                "v1.3.7"
clone_repo "opus"          "https://github.com/xiph/opus.git"                  "v1.6.1"
clone_repo "opusfile"      "https://github.com/xiph/opusfile.git"              ""
clone_repo "libwebp"       "https://github.com/webmproject/libwebp.git"        "v1.6.0"
clone_repo "libjpeg-turbo" "https://github.com/libjpeg-turbo/libjpeg-turbo.git" "3.2.2"
clone_repo "libpng"        "https://github.com/pnggroup/libpng.git"            "v1.6.59"
clone_repo "bcdec"         "https://github.com/iOrange/bcdec.git"              ""

cp -f "${SRC_DIR}/bcdec/bcdec.h" "${ROOT}/daemon/src/engine/renderer/bcdec.h"

build_cmake() {
  local name="$1"; shift
  echo ">>> Building ${name}..."
  cmake -S "${SRC_DIR}/${name}" -B "${BUILD_DIR}/${name}" "${COMMON_CMAKE[@]}" "$@"
  cmake --build "${BUILD_DIR}/${name}" -j "${JOBS}"
  cmake --install "${BUILD_DIR}/${name}"
}

# 2. SDL3 (shared libSDL3.so required by Android SDLActivity)
if [ ! -f "${PREFIX}/lib/libSDL3.so" ]; then
build_cmake SDL \
  -DBUILD_SHARED_LIBS=ON \
  -DSDL_SHARED=ON \
  -DSDL_STATIC=OFF \
  -DSDL_TEST_LIBRARY=OFF \
  -DSDL_TESTS=OFF \
  -DSDL_EXAMPLES=OFF
fi

# 3. OpenAL Soft (shared libopenal.so using NDK OpenSL ES)
build_cmake openal-soft \
  -DLIBTYPE=SHARED \
  -DALSOFT_UTILS=OFF \
  -DALSOFT_EXAMPLES=OFF \
  -DALSOFT_TESTS=OFF \
  -DALSOFT_INSTALL_CONFIG=OFF \
  -DALSOFT_INSTALL_HRTF_DATA=OFF \
  -DALSOFT_INSTALL_AMBDEC_PRESETS=OFF \
  -DALSOFT_BACKEND_OPENSL=ON \
  -DALSOFT_BACKEND_OBOE=OFF \
  -DALSOFT_BACKEND_PIPEWIRE=OFF \
  -DALSOFT_BACKEND_PULSEAUDIO=OFF \
  -DALSOFT_BACKEND_ALSA=OFF \
  -DALSOFT_BACKEND_OSS=OFF \
  -DALSOFT_BACKEND_JACK=OFF \
  -DALSOFT_BACKEND_SNDIO=OFF \
  -DALSOFT_BACKEND_SDL3=OFF \
  -DALSOFT_BACKEND_SDL2=OFF

# 4. libogg (static)
build_cmake ogg \
  -DBUILD_SHARED_LIBS=OFF \
  -DBUILD_TESTING=OFF \
  -DINSTALL_DOCS=OFF

# 5. libvorbis (static)
build_cmake vorbis \
  -DBUILD_SHARED_LIBS=OFF \
  -DOGG_INCLUDE_DIR="${PREFIX}/include" \
  -DOGG_LIBRARY="${PREFIX}/lib/libogg.a"

# 6. libopus (static)
build_cmake opus \
  -DBUILD_SHARED_LIBS=OFF \
  -DOPUS_BUILD_TESTING=OFF \
  -DOPUS_BUILD_PROGRAMS=OFF \
  -DOPUS_INSTALL_PKG_CONFIG_MODULE=OFF \
  -DOPUS_INSTALL_CMAKE_CONFIG_MODULE=OFF

# 7. opusfile (static, direct compile of non-HTTP sources)
echo ">>> Building opusfile..."
CC="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android${API}-clang"
AR="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-ar"
mkdir -p "${BUILD_DIR}/opusfile"
OPUSFILE_SRCS=(info.c internal.c opusfile.c stream.c)
OPUSFILE_OBJS=()
for src in "${OPUSFILE_SRCS[@]}"; do
  obj="${BUILD_DIR}/opusfile/${src%.c}.o"
  "${CC}" -O2 -fPIC -DHAVE_LRINTF -I"${SRC_DIR}/opusfile/include" -I"${SRC_DIR}/opusfile/src" \
    -I"${PREFIX}/include" -I"${PREFIX}/include/opus" \
    -c "${SRC_DIR}/opusfile/src/${src}" -o "${obj}"
  OPUSFILE_OBJS+=("${obj}")
done
"${AR}" rcs "${PREFIX}/lib/libopusfile.a" "${OPUSFILE_OBJS[@]}"
cp -f "${SRC_DIR}/opusfile/include/opusfile.h" "${PREFIX}/include/opus/opusfile.h"

# 8. libwebp (static)
build_cmake libwebp \
  -DBUILD_SHARED_LIBS=OFF \
  -DWEBP_BUILD_ANIM_UTILS=OFF \
  -DWEBP_BUILD_CWEBP=OFF \
  -DWEBP_BUILD_DWEBP=OFF \
  -DWEBP_BUILD_GIF2WEBP=OFF \
  -DWEBP_BUILD_IMG2WEBP=OFF \
  -DWEBP_BUILD_VWEBP=OFF \
  -DWEBP_BUILD_WEBPINFO=OFF \
  -DWEBP_BUILD_LIBWEBPMUX=OFF \
  -DWEBP_BUILD_WEBPMUX=OFF \
  -DWEBP_BUILD_EXTRAS=OFF

# 9. libjpeg-turbo (static)
build_cmake libjpeg-turbo \
  -DENABLE_SHARED=OFF \
  -DENABLE_STATIC=ON \
  -DWITH_TURBOJPEG=OFF \
  -DWITH_TOOLS=OFF

# 10. libpng (static, links NDK zlib)
build_cmake libpng \
  -DPNG_SHARED=OFF \
  -DPNG_STATIC=ON \
  -DPNG_TESTS=OFF \
  -DPNG_TOOLS=OFF

echo "=== ALL ANDROID ARM64 DEPS BUILT SUCCESSFULLY ==="
ls -lh "${PREFIX}/lib"
