#!/usr/bin/env bash
set -euo pipefail

SDK="/opt/android-sdk"
NDK="${SDK}/ndk/28.2.13676358"
BT="${SDK}/build-tools/35.0.0"
STRIP="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

ROOT="/home/antigravity/unvanquished-android"
GRADLE_DIR="${ROOT}/android-gradle"
JNI_DIR="${GRADLE_DIR}/app/src/main/jniLibs/arm64-v8a"
DEPS_LIB="${ROOT}/android-deps-arm64/lib"
CLIENT_BUILD="${ROOT}/build-android-client-arm64"
GAME_ARTIFACTS="${ROOT}/android-artifacts/lib/arm64-v8a"
LIBCPP="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so"

echo ">>> 1. Staging stripped ARM64 native libraries..."
mkdir -p "${JNI_DIR}"
cp -f "${LIBCPP}" "${JNI_DIR}/libc++_shared.so"
cp -f "${DEPS_LIB}/libSDL3.so" "${JNI_DIR}/libSDL3.so"
cp -f "${DEPS_LIB}/libopenal.so" "${JNI_DIR}/libopenal.so"
cp -f "${CLIENT_BUILD}/libmain.so" "${JNI_DIR}/libmain.so"
cp -f "${GAME_ARTIFACTS}/libcgame-native-dll.so" "${JNI_DIR}/libcgame-native-dll.so"
cp -f "${GAME_ARTIFACTS}/libsgame-native-dll.so" "${JNI_DIR}/libsgame-native-dll.so"

"${STRIP}" --strip-unneeded \
  "${JNI_DIR}/libSDL3.so" \
  "${JNI_DIR}/libopenal.so" \
  "${JNI_DIR}/libmain.so"

echo ">>> 2. Building Release APK with Gradle + Google Mobile Ads SDK (AdMob)..."
gradle -p "${GRADLE_DIR}" assembleRelease --no-daemon

APK_OUT="${GRADLE_DIR}/app/build/outputs/apk/release/app-release.apk"
FINAL_APK="${ROOT}/android-artifacts/Unvanquished-Android-ARM64-beta2.apk"
cp -f "${APK_OUT}" "${FINAL_APK}"

echo ">>> 3. Verifying signed APK..."
"${BT}/apksigner" verify --verbose "${FINAL_APK}"
ls -lh "${FINAL_APK}"

echo ">>> 4. Exporting updated Daemon patch..."
git -C "${ROOT}/daemon" diff > "${ROOT}/android-artifacts/patches/daemon-android-full-gles3-port.patch"
