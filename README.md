# OpenHand — 安卓免 Root 视觉大模型手机操控助手

> 在手机上直接接入多模态视觉大模型，看懂屏幕、自己动手跨 App 干活；**遇到验证码、密码、支付、银行/防截屏页自动刹车，交给真人接管**。

- **无需 Root / 无需连接电脑**：基于 Android 11+ 原生无障碍服务（`AccessibilityService`）+ 原生无弹窗截屏 + 全局悬浮急停控制条。
- **双层硬安全围栏（不可绕过）**：
  - **第一层（发给模型前拦截）**：密码框（`isPassword`）、系统防截屏黑屏（`FLAG_SECURE`）、滑块/图形/短信验证码、收银台/转账/人脸指纹支付、受保护银行 App、恢复出厂/删号等高危页面，**本地直接拦截暂停，不上传画面、不自动点击**。
  - **第二层（执行手势前二次拦截）**：防止模型幻觉或提示词注入去点击付款/注销按钮或向密码框填字。
- **Set-of-Mark (SoM) 编号标注 + 智能省流**：自动给屏幕上可点元素标号压缩发给视觉模型，点得更准；普通文字页默认走纯控件树省流模式，卡死或纯图页自动升级视觉模式，省 60%+ Token。
- **任意 OpenAI 兼容视觉模型即插即用**：内置 **通义千问 Qwen-VL**、**Google Gemini Flash**、**OpenAI GPT-4o-mini**、**局域网免费 Ollama** 一键预设，还带 **离线演示模式**（没 Key 也能先测通手机权限）。

---

## 说明书与文档导航

- 📖 **[小白详细使用说明书（安装、开权限、填 Key、国产机保活、排错）](./docs/USER_MANUAL.md)**
- 🏗️ **[完整技术方案与双层安全架构详解](./docs/ARCHITECTURE.md)**
- 📦 **[Releases 直接下载已编译 APK](https://github.com/haiyangyuan06-droid/openhand-android/releases)**

---

## 核心工作流程（5 步闭环）

1. **抓屏幕**：读取当前 App 控件树并按 `1..N` 编号；需要看图时隐藏自家悬浮条、调用原生 `takeScreenshot()`、压缩至 720p 并画上红色数字角标（SoM）。
2. **第一层安全检查**：本地先扫黑屏、密码框、验证码、支付和受保护应用——命中立刻暂停，悬浮条弹出「继续」按钮等人工处理。
3. **问大模型**：把任务目标 + 历史步骤 + 编号控件（+ 必要时的 SoM 截图）发给视觉大模型，要求只返回单条标准 JSON 动作。
4. **第二层动作校验 + 拟人化执行**：二次核验目标元素安全后，用 `dispatchGesture()` 模拟带轻微随机偏移的点击/滑动，或用 `ACTION_SET_TEXT` 输入文字。
5. **防卡死与步数上限**：连续 2 步画面不变自动升级视觉并纠偏，连续 4 步不变或达到步数上限自动停手，随时可点悬浮条红色「急停」。

---

## 目录结构

```text
openhand-android/
├── app/src/main/java/com/openhand/agent/
│   ├── core/                              # 纯 Kotlin 核心引擎（零 Android 耦合，可独立单测）
│   │   ├── Models.kt                      # 屏幕快照、控件、10 种标准动作、运行状态模型
│   │   ├── SafetyGuard.kt                 # 双层硬安全拦截（发图前 + 执行前）
│   │   ├── ActionParser.kt                # 容错 JSON 解析器（兼容 Markdown/别名/越界裁剪）
│   │   ├── StuckDetector.kt               # 屏幕指纹哈希（软卡死/硬中止/A-B 震荡检测）
│   │   ├── PromptBuilder.kt               # 安全提示词 + SMART 智能省流视觉策略
│   │   ├── VisionLlmClient.kt             # OpenAI 兼容多模态客户端 + 离线演示客户端
│   │   └── AgentController.kt             # 5 步异步闭环状态机（运行/暂停/接管/急停）
│   └── android/                           # 安卓系统绑定层
│       ├── OpenHandAccessibilityService.kt # 无障碍读屏、原生截屏、拟人化手势、启动应用
│       ├── SomAnnotator.kt                # 黑屏检测 + 720p JPEG SoM 编号画框
│       ├── FloatingHudService.kt          # 可拖动全局悬浮控制条（状态/继续/急停）
│       ├── AgentRuntime.kt                # 运行时桥接与本机配置存储
│       └── MainActivity.kt                # 3 步权限引导 + 模型预设 + 实时步骤日志
├── app/src/test/java/com/openhand/agent/core/
│   ├── SafetyGuardTest.kt                 # 14 项安全红线拦截测试
│   ├── ActionParserTest.kt                # 12 项容错解析测试
│   ├── StuckDetectorAndPromptTest.kt      # 6 项防卡死与省流策略测试
│   ├── AgentControllerSimulationTest.kt   # 8 项多步全链路模拟手机测试
│   └── OpenAiClientHttpTest.kt            # 4 项真实本地 HTTP 多模态联调测试
├── docs/
│   ├── USER_MANUAL.md                     # 详细小白使用说明书
│   └── ARCHITECTURE.md                    # 完整技术架构与安全方案
└── .github/workflows/android-ci.yml       # 自动跑测试 + 编译 APK 的 GitHub Actions
```

---

## 开发者本地编译与测试

环境要求：JDK 17+、Android SDK（API 35）。

```bash
# 1. 克隆代码
git clone https://github.com/haiyangyuan06-droid/openhand-android.git
cd openhand-android

# 2. 运行全部单元测试、模拟闭环与 HTTP 联调测试
./gradlew testDebugUnitTest

# 3. 编译可安装的 Debug APK
./gradlew assembleDebug
# 输出位置：app/build/outputs/apk/debug/app-debug.apk

# 4. 如果电脑连了安卓手机，直接安装
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

---

## 免责与合规声明

本项目采用 **MIT License** 开源，仅限用于**个人设备辅助操作、无障碍体验与 AI Agent 技术研究**。严禁将本项目用于破解验证码、绕过安全风控、批量养号、虚假刷量、抢购外挂或任何未经授权的自动化访问。使用者需自行承担合规责任。
