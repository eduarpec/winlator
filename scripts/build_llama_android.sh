#!/usr/bin/env bash
# SaggaOS — Reproducible Android NDK r27c + Vulkan build script for llama-server (arm64-v8a)
# Target hardware: Snapdragon 8 Elite (ARMv8.2-A + dotprod + i8mm + fp16 + Adreno Vulkan)
# Output: app/src/main/jniLibs/arm64-v8a/libllama_server.so

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${ROOT_DIR}/.native-build"
LLAMA_DIR="${WORK_DIR}/llama.cpp"
BUILD_DIR="${WORK_DIR}/build-llama-arm64-vulkan"
HOST_SHADERS_DIR="${WORK_DIR}/build-vulkan-shaders-gen"
OUT_LIB="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a/libllama_server.so"

LLAMA_CPP_REPO="${LLAMA_CPP_REPO:-https://github.com/ggml-org/llama.cpp.git}"
LLAMA_CPP_REF="${LLAMA_CPP_REF:-master}"
ANDROID_API="${ANDROID_API:-31}"
CPU_FLAGS="-march=armv8.2-a+dotprod+i8mm+fp16"

# Resolve Android NDK r27c
NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${NDK_DIR}" ]]; then
    echo "ERROR: ANDROID_NDK_HOME (Android NDK r27c) is not set." >&2
    exit 1
fi
TOOLCHAIN_FILE="${NDK_DIR}/build/cmake/android.toolchain.cmake"
if [[ ! -f "${TOOLCHAIN_FILE}" ]]; then
    echo "ERROR: CMake toolchain not found at ${TOOLCHAIN_FILE}" >&2
    exit 1
fi

for cmd in cmake ninja glslc git; do
    if ! command -v "${cmd}" >/dev/null 2>&1; then
        echo "ERROR: Required tool '${cmd}' not found in PATH." >&2
        exit 1
    fi
done

GLSLC_BIN="$(command -v glslc)"
NPROC="$(nproc 2>/dev/null || echo 4)"

mkdir -p "${WORK_DIR}" "$(dirname "${OUT_LIB}")"

if [[ ! -d "${LLAMA_DIR}/.git" ]]; then
    echo "[SaggaOS] Cloning llama.cpp (${LLAMA_CPP_REF})..."
    git clone --depth 1 --branch "${LLAMA_CPP_REF}" "${LLAMA_CPP_REPO}" "${LLAMA_DIR}"
else
    echo "[SaggaOS] Reusing existing llama.cpp checkout at ${LLAMA_DIR}"
fi

# Step 1: Build host vulkan-shaders-gen tool required for cross-compiling GGML Vulkan shaders
echo "[SaggaOS] Building host vulkan-shaders-gen..."
cmake -S "${LLAMA_DIR}/ggml/src/ggml-vulkan/vulkan-shaders" -B "${HOST_SHADERS_DIR}" \
    -G Ninja \
    -DCMAKE_BUILD_TYPE=Release
cmake --build "${HOST_SHADERS_DIR}" --parallel "${NPROC}"

VULKAN_SHADERS_GEN="$(find "${HOST_SHADERS_DIR}" -maxdepth 2 -type f -name 'vulkan-shaders-gen' -executable | head -n 1)"
if [[ -z "${VULKAN_SHADERS_GEN}" ]]; then
    echo "ERROR: Failed to locate built vulkan-shaders-gen binary." >&2
    exit 1
fi

# Step 2: Cross-compile static llama-server for Android arm64-v8a + Vulkan
echo "[SaggaOS] Configuring llama-server (arm64-v8a, android-${ANDROID_API}, Vulkan ON)..."
cmake -S "${LLAMA_DIR}" -B "${BUILD_DIR}" \
    -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="${TOOLCHAIN_FILE}" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM="android-${ANDROID_API}" \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_C_FLAGS="${CPU_FLAGS} -O3" \
    -DCMAKE_CXX_FLAGS="${CPU_FLAGS} -O3" \
    -DBUILD_SHARED_LIBS=OFF \
    -DGGML_VULKAN=ON \
    -DGGML_OPENMP=OFF \
    -DGGML_LLAMAFILE=OFF \
    -DVulkan_GLSLC_EXECUTABLE="${GLSLC_BIN}" \
    -DGGML_VULKAN_SHADERS_GEN_TOOLCHAIN="" \
    -DVULKAN_SHADERS_GEN="${VULKAN_SHADERS_GEN}" \
    -DLLAMA_BUILD_SERVER=ON \
    -DLLAMA_BUILD_TESTS=OFF \
    -DLLAMA_BUILD_EXAMPLES=OFF \
    -DLLAMA_BUILD_TOOLS=ON \
    -DLLAMA_CURL=OFF

echo "[SaggaOS] Building llama-server..."
cmake --build "${BUILD_DIR}" --target llama-server --parallel "${NPROC}"

LLAMA_SERVER_BIN="$(find "${BUILD_DIR}/bin" -maxdepth 2 -type f -name 'llama-server' | head -n 1)"
if [[ -z "${LLAMA_SERVER_BIN}" ]]; then
    echo "ERROR: llama-server binary not found in ${BUILD_DIR}/bin" >&2
    exit 1
fi

# Strip debug symbols with NDK llvm-strip and install as SELinux-W^X-safe .so
STRIP_BIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
cp "${LLAMA_SERVER_BIN}" "${OUT_LIB}"
if [[ -x "${STRIP_BIN}" ]]; then
    "${STRIP_BIN}" --strip-unneeded "${OUT_LIB}" || true
fi
chmod 755 "${OUT_LIB}"

echo "[SaggaOS] Built successfully: ${OUT_LIB} ($(du -h "${OUT_LIB}" | cut -f1))"
