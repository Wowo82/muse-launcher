#!/usr/bin/env bash
# 下载并校验 mihomo 内核（Android arm64），放到 jniLibs 作为 libmihomo.so。
# 升级内核：改 VERSION 和 SHA256（对 .gz 文件取值），再运行本脚本。
set -euo pipefail

VERSION="v1.19.35"
SHA256="e4392f29e9f9858772570c5bac5e5e21d64e8cd7794759c2fdffad17a3201824"
ASSET="mihomo-android-arm64-v8-${VERSION}.gz"
URL="https://github.com/MetaCubeX/mihomo/releases/download/${VERSION}/${ASSET}"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST_DIR="${ROOT}/app/src/main/jniLibs/arm64-v8a"
DEST="${DEST_DIR}/libmihomo.so"
TMP="$(mktemp)"
trap 'rm -f "$TMP"' EXIT

if [ -f "$DEST" ] && [ -f "${DEST}.version" ] && [ "$(cat "${DEST}.version")" = "${VERSION}" ]; then
  echo "mihomo ${VERSION} already present: ${DEST}"
  exit 0
fi

mkdir -p "$DEST_DIR"
echo "Downloading ${URL}"
curl -fL --retry 3 -o "$TMP" "$URL"
echo "${SHA256}  ${TMP}" | sha256sum -c -
gunzip -c "$TMP" > "$DEST"
chmod 755 "$DEST"
echo "${VERSION}" > "${DEST}.version"
echo "OK: ${DEST} ($(du -h "$DEST" | cut -f1))"
