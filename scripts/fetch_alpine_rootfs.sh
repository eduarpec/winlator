#!/usr/bin/env bash
# SaggaOS — Reproducible Alpine Linux ARM64 minirootfs fetcher (~3.5 MB)
# Output: app/src/main/assets/alpine-minirootfs-aarch64.tar.gz

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_FILE="${ROOT_DIR}/app/src/main/assets/alpine-minirootfs-aarch64.tar.gz"

ALPINE_BRANCH="${ALPINE_BRANCH:-v3.21}"
ALPINE_VERSION="${ALPINE_VERSION:-3.21.3}"
TARBALL="alpine-minirootfs-${ALPINE_VERSION}-aarch64.tar.gz"
BASE_URL="https://dl-cdn.alpinelinux.org/alpine/${ALPINE_BRANCH}/releases/aarch64"

mkdir -p "$(dirname "${OUT_FILE}")"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "${TMP_DIR}"' EXIT

echo "[SaggaOS] Downloading ${TARBALL}..."
curl -fsSL "${BASE_URL}/${TARBALL}" -o "${TMP_DIR}/${TARBALL}"
curl -fsSL "${BASE_URL}/${TARBALL}.sha256" -o "${TMP_DIR}/${TARBALL}.sha256"

echo "[SaggaOS] Verifying SHA-256 checksum..."
(cd "${TMP_DIR}" && sha256sum -c "${TARBALL}.sha256")

mv "${TMP_DIR}/${TARBALL}" "${OUT_FILE}"
echo "[SaggaOS] Alpine rootfs ready: ${OUT_FILE} ($(du -h "${OUT_FILE}" | cut -f1))"
