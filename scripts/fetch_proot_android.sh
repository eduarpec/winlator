#!/usr/bin/env bash
# SaggaOS — Reproducible Android ARM64 proot fetcher (SELinux W^X compliant)
# Fetches Termux aarch64 proot + libtalloc + libandroid-shmem into
# app/src/main/jniLibs/arm64-v8a/ so Android extracts them into nativeLibraryDir.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_DIR="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

TERMUX_REPO="https://packages.termux.dev/apt/termux-main"
PACKAGES_URL="${TERMUX_REPO}/dists/stable/main/binary-aarch64/Packages"

mkdir -p "${JNI_DIR}"

echo "[SaggaOS] Fetching Termux aarch64 package index..."
curl -fsSL "${PACKAGES_URL}" -o "${TMP_DIR}/Packages"

extract_deb_files() {
    local pkg="$1"
    local filename
    filename="$(awk -v p="${pkg}" '
        $0 == "Package: " p { found=1; next }
        /^Package: / { found=0 }
        found && /^Filename: / { print $2; exit }
    ' "${TMP_DIR}/Packages")"

    if [[ -z "${filename}" ]]; then
        echo "ERROR: Package '${pkg}' not found in Termux aarch64 index." >&2
        exit 1
    fi

    echo "[SaggaOS] Downloading ${pkg} (${filename})..."
    local deb_path="${TMP_DIR}/${pkg}.deb"
    local unpack_dir="${TMP_DIR}/unpack-${pkg}"
    mkdir -p "${unpack_dir}"
    curl -fsSL "${TERMUX_REPO}/${filename}" -o "${deb_path}"
    dpkg-deb -x "${deb_path}" "${unpack_dir}"
}

extract_deb_files "proot"
extract_deb_files "libtalloc"
extract_deb_files "libandroid-shmem"

PROOT_BIN="$(find "${TMP_DIR}/unpack-proot" -type f -name 'proot' | head -n 1)"
if [[ -z "${PROOT_BIN}" ]]; then
    echo "ERROR: proot binary not found inside extracted package." >&2
    exit 1
fi
cp "${PROOT_BIN}" "${JNI_DIR}/libproot.so"
chmod 755 "${JNI_DIR}/libproot.so"

LOADER_BIN="$(find "${TMP_DIR}/unpack-proot" -type f -name 'loader' | head -n 1 || true)"
if [[ -n "${LOADER_BIN}" ]]; then
    cp "${LOADER_BIN}" "${JNI_DIR}/libproot-loader.so"
    chmod 755 "${JNI_DIR}/libproot-loader.so"
fi

TALLOC_SO="$(find "${TMP_DIR}/unpack-libtalloc" -type f -name 'libtalloc.so*' | head -n 1 || true)"
if [[ -n "${TALLOC_SO}" ]]; then
    cp "${TALLOC_SO}" "${JNI_DIR}/libtalloc.so"
    chmod 755 "${JNI_DIR}/libtalloc.so"
fi

SHMEM_SO="$(find "${TMP_DIR}/unpack-libandroid-shmem" -type f -name 'libandroid-shmem.so' | head -n 1 || true)"
if [[ -n "${SHMEM_SO}" ]]; then
    cp "${SHMEM_SO}" "${JNI_DIR}/libandroid-shmem.so"
    chmod 755 "${JNI_DIR}/libandroid-shmem.so"
fi

echo "[SaggaOS] proot runtime installed in ${JNI_DIR}:"
ls -lh "${JNI_DIR}"/libproot*.so "${JNI_DIR}"/libtalloc*.so "${JNI_DIR}"/libandroid-shmem.so 2>/dev/null || true
