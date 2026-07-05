# XMobileAgent

Android 端侧 GUI 自动化 Agent — **无 Root、无无障碍、不上云** 的纯本地 Demo。

## 架构概览

```
用户指令 ──→ 本地 LLM 规划 ──→ 有序动作列表
                                    │
                                    ▼
                            ┌───────────────┐
                            │ Agent 编排器   │
                            └───────┬───────┘
                    ┌───────────────┼───────────────┐
                    ▼               ▼               ▼
            MediaProjection    PaddleOCR-Lite   ADB Socket
              截屏 Bitmap      文字+坐标识别     input tap/swipe
                    │               │               │
                    └───────────────┴───────────────┘
                                    │
                              截屏校验 → 反思重试
```

## 四步实现流程

### 一、屏幕截屏（MediaProjection）

- **权限**：`SYSTEM_ALERT_WINDOW`（悬浮窗）+ 用户手动授予录屏权限
- **实现**：`ScreenCaptureService` 前台 Service → MediaProjection + VirtualDisplay + ImageReader
- **限制**：无法静默后台截屏，必须用户授权

### 二、本地离线 OCR（PaddleOCR-Lite）

- **模型**：超轻量中文 OCR，总大小 ~15MB，NPU 加速
- **输出**：`{ text, left, top, right, bottom, confidence }` + 中心点坐标
- **JNI**：`paddle_ocr_jni.cpp` 桥接 PaddleLite 推理
- **匹配**：LLM 给出关键字 → 遍历 OCR 结果 → 计算矩形中心 → 点击目标

### 三、任务规划（本地小 LLM）

- **输入**：`打开微信，点击登录`
- **输出**：有序动作列表（启动 App → OCR 点击 → 弹窗兜底）
- **当前**：规则引擎 Demo，架构预留 `TaskPlanner` 接口接入 llama.cpp / MLC-LLM

### 四、执行动作（ADB Socket）

- **连接**：TCP Socket → `127.0.0.1:5555`（无线 ADB）
- **指令**：
  ```
  input tap x y
  input swipe x1 y1 x2 y2
  input text hello
  monkey -p com.tencent.mm -c android.intent.category.LAUNCHER 1
  input keyevent 4
  ```
- **协议**：ADB Wire Protocol（CNXN → OPEN → shell）
- **降级**：ProcessBuilder shell 备用（Emulator 调试）

## 完整闭环

```
截屏 → OCR 识别 → LLM 规划 → ADB 执行 → 休眠 → 再次截屏校验 → 失败则反思重试
```

## 快速开始

### 1. 环境准备

```bash
# 开启无线 ADB
adb tcpip 5555
adb connect <手机IP>:5555

# 或使用 Android 11+ 无线调试（设置 → 开发者选项 → 无线调试）
```

### 2. 编译运行

```bash
cd XMobileAgent
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

### 3. 使用流程

1. 打开 App → 点击「开始录屏截屏」→ 授权录屏
2. 输入任务指令，如 `打开微信，点击登录`
3. 确认 ADB 地址（默认 `127.0.0.1:5555`）
4. 点击「执行任务」

## 项目关键限制（面试要点）

| 限制 | 说明 |
|------|------|
| 录屏授权 | 必须用户手动授权 MediaProjection，无法静默截屏 |
| 无线 ADB | 必须开启无线 ADB，同一局域网（本机热点即可） |
| 纯本地 | OCR、LLM、图像处理均在手机本地，无公网请求 |
| 无 Root | 不依赖 Root 权限 |
| 无无障碍 | 不使用 AccessibilityService |
| Demo 性质 | 规则引擎 + 架构骨架，生产需集成真实 PaddleOCR + LLM |

## 备选优化

- **局部裁剪 OCR**：只识别屏幕下半部分按钮区域，提升速度（`OcrEngine.cropRegion`）
- **模板匹配**：识别关闭/广告图标（OpenCV matchTemplate）
- **异常兜底**：连续识别不到目标则终止并记录日志（`MAX_OCR_RETRY = 3`）
- **弹窗自动关闭**：规划器自动追加「同意/允许/确定」兜底步骤

## 目录结构

```
app/src/main/java/com/xmobile/agent/
├── MainActivity.kt              # 主界面
├── capture/
│   ├── ScreenCaptureManager.kt  # 截屏管理
│   └── ScreenCaptureService.kt  # MediaProjection 前台 Service
├── ocr/
│   ├── OcrEngine.kt             # OCR 引擎（预处理 + 匹配）
│   ├── OcrResult.kt             # 结果数据类
│   └── PaddleOcrNative.kt       # JNI 桥接
├── planner/
│   ├── TaskPlanner.kt           # 规划器接口
│   ├── LocalLlmPlanner.kt       # 本地 LLM / 规则引擎
│   └── ActionPlan.kt            # 动作定义
├── executor/
│   ├── AdbSocketClient.kt       # ADB Wire Protocol 客户端
│   └── ActionExecutor.kt        # 动作执行器
└── agent/
    └── AgentOrchestrator.kt     # 完整闭环编排
```

## PaddleOCR 集成

详见 [app/src/main/assets/models/README.md](app/src/main/assets/models/README.md)

## License

MIT — Demo Project
