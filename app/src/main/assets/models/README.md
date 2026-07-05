# PaddleOCR 模型文件

将以下文件放入此目录（assets/models/）：

| 文件 | 说明 | 大小（约） |
|------|------|-----------|
| det_db.nb | DB 文字检测模型 | ~3 MB |
| rec_crnn.nb | CRNN 文字识别模型 | ~8 MB |
| ppocr_keys.txt | 中文字典 | ~30 KB |

## 获取模型

1. 从 PaddleOCR 官方下载 Android 超轻量模型：
   https://github.com/PaddlePaddle/PaddleOCR/blob/main/deploy/lite/readme.md

2. 或使用 PaddleLite opt 工具转换：
   ```bash
   ./opt --model_file=det_mv3_db/inference.pdmodel \
         --param_file=det_mv3_db/inference.pdparams \
         --optimize_out=det_db \
         --valid_targets=arm
   ```

## PaddleLite 推理库

将以下 so 库放入 `app/src/main/jniLibs/`：

```
jniLibs/
├── arm64-v8a/
│   └── libpaddle_light_api_shared.so
└── armeabi-v7a/
    └── libpaddle_light_api_shared.so
```

然后在 `app/src/main/cpp/CMakeLists.txt` 中取消 `PADDLE_LITE_ENABLED` 注释。
