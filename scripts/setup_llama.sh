#!/usr/bin/env bash
# 下载 llama.cpp 源码（编译 LlmNative 需要）
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/app/src/main/cpp/llama.cpp"

if [[ -f "$DEST/CMakeLists.txt" ]]; then
  echo "llama.cpp 已存在: $DEST"
  exit 0
fi

echo "正在下载 llama.cpp …"
TMP="$ROOT/app/src/main/cpp/llama.zip"
curl -L --retry 3 --connect-timeout 60 -o "$TMP" \
  "https://github.com/ggml-org/llama.cpp/archive/refs/heads/master.zip"
unzip -q "$TMP" -d "$ROOT/app/src/main/cpp"
mv "$ROOT/app/src/main/cpp/llama.cpp-master" "$DEST"
rm -f "$TMP"
echo "完成: $DEST"
