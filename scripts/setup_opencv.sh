#!/usr/bin/env bash
# 下载 OpenCV Android SDK（CMake 编译 OCR Native 需要）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/OpenCV"
VERSION="4.8.0"
ZIP="opencv-${VERSION}-android-sdk.zip"
URL="https://github.com/opencv/opencv/releases/download/${VERSION}/${ZIP}"

if [[ -f "$DEST/sdk/native/jni/OpenCVConfig.cmake" ]]; then
  echo "OpenCV 已存在: $DEST"
  exit 0
fi

echo "正在下载 OpenCV ${VERSION} Android SDK …"
TMP="$(mktemp -d)"
curl -L --retry 3 --connect-timeout 60 -o "$TMP/$ZIP" "$URL"
unzip -q "$TMP/$ZIP" -d "$TMP"
mv "$TMP/OpenCV-android-sdk" "$DEST"
rm -rf "$TMP"
echo "完成: $DEST"
