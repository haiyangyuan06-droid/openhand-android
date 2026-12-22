# OpenHand — 安卓免 Root 视觉大模型手机操控助手

> 在安卓手机上本地接入多模态视觉大模型，看懂屏幕、自己动手跨 App 执行任务；采用**默认失败暂停（Fail-Closed）双层本地安全拦截**，遇到验证码、密码、支付、支付宝/微信支付/银行/密码管理器、截屏失败或无文字不透明 WebView 画布时自动暂停交还人工接管。

### 核心设计（v1.0.1 已根据多方安全审计全面加固）
- **免 Root、脱离电脑**：基于 Android 11+ 原生无障碍服务（`AccessibilityService`）+ 原生无弹窗截屏 + 全局可拖动急停悬浮条。
- **双层本地安全拦截 + 执行前实时复检（非零漏洞承诺，但尽量做实防线）**：
  - **第一层（发往大模型之前）**：
    - `takeScreenshot()` 失败或超时 → **默认失败暂停**（防止 OEM 机型在 `FLAG_SECURE` 页面报错绕过黑屏检测）。
    - 全屏 & 半屏局部 `FLAG_SECURE` 均一黑块检测（覆盖底部弹出的安全密码键盘与半屏收银台）。
    - **全树 400 节点深层安全扫描**（与 60 节点提示词裁剪解耦，避免复杂 App 敏感控件藏在第 60 个节点之后被漏扫）。
    - 受保护应用覆盖支付宝、微信（支付/钱包/转账始终拦截，严格模式默认整包保护）、PayPal、6 家主流银行、云闪付、京东金融、Bitwarden / 1Password / KeePassDX。
    - 自定义 0–9 数字安全键盘启发式识别 + 无文字不透明 WebView/Canvas 风险暂停。
    - 发送前自动对手机号/身份证号/银行卡号脱敏，并在截图顶部绘制 **8.5% 通知栏隐私遮罩**，防止弹出的短信验证码横幅被截进图里。
  - **第二层（执行手势之前 — 防 TOCTOU 与纯坐标绕过）**：
    - 等待大模型返回后、真正点屏幕前，**重新抓取实时控件树**校验前台 App 是否突变、是否新弹出支付/验证弹窗。
    - 校验动作时同时检查 `elementId` 与 **几何坐标反查（`x, y` + `24px` 安全边距）**，堵死大模型只输出裸坐标绕过拦截的路径。
- **硬件加密与传输加固**：API Key 通过 Android Keystore `EncryptedSharedPreferences` 加密存储；通过 `network_security_config.xml` 全局强制 HTTPS（仅允许本机回环 `127.0.0.1` / `localhost` 调试），代码层拒绝向公网明文 HTTP 发送 API Key。
- **正式签名混淆 Release APK**：启用 R8 压缩混淆与 v2/v3 签名打包。

---

## 文档与下载

- 📖 **[详细使用说明书（安装、SHA-256 核验、受限设置顺序、模型配置、国产机保活与撤销权限）](./docs/USER_MANUAL.md)**
- 🏗️ **[技术架构与安全方案](./docs/ARCHITECTURE.md)**
- 📦 **[Releases 下载正式签名 Release APK](https://github.com/haiyangyuan06-droid/openhand-android/releases)**

---

## 测试范围说明（如实告知）

仓库内置 **6 套共 53 个核心层 JUnit 自动化测试**（涵盖安全拦截、纯坐标点击反查、TOCTOU 前台突变与弹窗复检、容错 JSON 解析、卡死检测、MockWebServer HTTP 与公网明文拒发测试，以及 200 次畸形输入模糊测试 + 50 轮随机安全陷阱 + 30 轮急停恢复压测）。

> **诚实边界**：上述 53 项测试覆盖纯 Kotlin 核心引擎与模拟闭环，不能替代真实不同品牌手机 ROM 上的无障碍与 WebView 兼容性实测。**建议先在备用安卓测试机上使用**，熟悉安全边界后再决定日常使用场景。

---

## 本地编译与测试

```bash
git clone https://github.com/haiyangyuan06-droid/openhand-android.git
cd openhand-android

# 跑全部 53 项核心单元测试与模拟压测
./gradlew testDebugUnitTest

# 编译 R8 压缩混淆后的 Release APK（设置 OPENHAND_KEYSTORE_* 环境变量可自动签名）
./gradlew assembleRelease
```

---

## 开源协议与合规边界

MIT License。仅限用于个人设备辅助操作、无障碍交互与 AI Agent 安全研究，严禁用于破解验证码、绕过风控、批量养号、虚假刷量或未经授权的自动化行为。
