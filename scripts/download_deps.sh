#!/bin/bash
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LITE_DIR="inference_lite_lib.android.armv8.gcc.c++_shared.with_extra.with_cv"

cd "$ROOT"
mkdir -p app/src/main/assets/models
mkdir -p app/src/main/jniLibs/arm64-v8a
mkdir -p app/src/main/cpp/paddle/lib
mkdir -p app/src/main/cpp/paddle/include

echo ">>> [1/3] OCR 模型（百度 CDN）..."
curl -fsSL -o app/src/main/assets/models/det_db.nb \
  "https://paddleocr.bj.bcebos.com/PP-OCRv3/chinese/ch_PP-OCRv3_det_slim_infer.nb"
curl -fsSL -o app/src/main/assets/models/rec_crnn.nb \
  "https://paddleocr.bj.bcebos.com/PP-OCRv3/chinese/ch_PP-OCRv3_rec_slim_infer.nb"
curl -fsSL -o app/src/main/assets/models/ppocr_keys.txt \
  "https://gitee.com/paddlepaddle/PaddleOCR/raw/develop/ppocr/utils/ppocr_keys_v1.txt"

echo ">>> [2/3] PaddleLite（需手动下载 tar.gz 到 ~/Downloads 后重新运行本脚本）"
TAR="$HOME/Downloads/${LITE_DIR}.tar.gz"
if [ ! -f "$TAR" ]; then
  echo "    未找到: $TAR"
  echo "    请浏览器下载: https://github.com/PaddlePaddle/Paddle-Lite/releases/download/v2.10/${LITE_DIR}.tar.gz"
  exit 1
fi

echo ">>> [3/3] 解压并复制..."
tar -xzf "$TAR" -C /tmp
cp "/tmp/${LITE_DIR}/cxx/lib/libpaddle_light_api_shared.so" app/src/main/jniLibs/arm64-v8a/
cp "/tmp/${LITE_DIR}/cxx/lib/libpaddle_api_light_bundled.a" app/src/main/cpp/paddle/lib/
cp "/tmp/${LITE_DIR}/cxx/include/"*.h app/src/main/cpp/paddle/include/

echo ">>> 完成"
ls -lh app/src/main/assets/models/*.nb app/src/main/assets/models/*.txt
ls -lh app/src/main/jniLibs/arm64-v8a/
ls -lh app/src/main/cpp/paddle/lib/
