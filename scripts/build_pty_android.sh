#!/usr/bin/env bash
# SaggaOS — Compiles the lightweight ARM64 PTY JNI bridge (libsagga_pty.so) with Android NDK r27c
# Output: app/src/main/jniLibs/arm64-v8a/libsagga_pty.so

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC_FILE="${ROOT_DIR}/native/sagga_pty/sagga_pty.c"
OUT_LIB="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a/libsagga_pty.so"
ANDROID_API="${ANDROID_API:-31}"

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${NDK_DIR}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME (Android NDK r27c) is not set." >&2
    exit 1
fi

CC="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android${ANDROID_API}-clang"
if [[ ! -x "${CC}" ]]; then
    echo "ERROR: NDK clang not found at ${CC}" >&2
    exit 1
fi

mkdir -p "$(dirname "${OUT_LIB}")"

echo "[SaggaOS] Compiling libsagga_pty.so (arm64-v8a, android-${ANDROID_API})..."
"${CC}" -shared -fPIC -O2 -Wall -Wextra "${SRC_FILE}" -o "${OUT_LIB}"
chmod 755 "${OUT_LIB}"

echo "[SaggaOS] Built successfully: ${OUT_LIB} ($(du -h "${OUT_LIB}" | cut -f1))"
