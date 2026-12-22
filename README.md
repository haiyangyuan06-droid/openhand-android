# OpenHand — 安卓免 Root 视觉大模型手机操控助手

> 在安卓手机上本地接入多模态视觉大模型，看懂屏幕、自己动手跨 App 执行任务；采用**多层风险降低与默认失败暂停（Fail-Closed）本地安全机制**，遇到验证码、密码、支付、支付宝/微信支付/银行/密码管理器、截屏失败、布局偏移或无文字不透明 WebView 画布时自动暂停交还人工接管。

### 核心设计（v1.0.2 已根据五方二轮独立审计全面加固）
- **免 Root、脱离电脑**：基于 Android 11+ 原生无障碍服务（`AccessibilityService`）+ 原生无弹窗截屏 + 全局可拖动急停悬浮条。
- **双层本地安全机制 + 执行前目标身份重绑定（降低误点与隐私泄露风险，而非“绝对零漏洞”承诺）**：
  - **第一层（发往大模型之前）**：
    - `takeScreenshot()` 失败或超时 → **默认失败暂停**（防止 OEM 机型在 `FLAG_SECURE` 页面报错绕过黑屏检测）。
    - 全屏 & 半屏局部 `FLAG_SECURE` 均一黑块检测（覆盖底部安全密码键盘与半屏收银台）。
    - **全树 400 节点深层安全扫描**（同步收集敏感控件坐标、敏感 PII 区域、0–9 自定义安全键盘，严格模式下若控件树超出 400 节点或 35 层截断则按 `TREE_TRUNCATED` 默认暂停）。
    - 受保护应用覆盖支付宝、微信（支付/钱包/转账/红包始终强制拦截；普通聊天默认放行，亦可在界面单独勾选「整包保护微信」）、PayPal、13 家主流银行（含工建招交中农邮储浦发兴业光大民生广发中信华夏平安）、云闪付、京东金融、Bitwarden / 1Password / KeePassDX。
    - **精准防误拦**：英文关键词使用词边界正则（不再把 `Hotpot` 误判成 `otp`）；排除淘宝「待付款」角标、「淘口令」及系统计算器/拨号盘数字键盘，同时拦截 `Buy Now` / `一键购买` / `微信转账` / `微信红包`。
    - **文字 + 图片双通道脱敏**：向模型发送前自动对目标、历史记录、控件标签中的手机号（含 `+86` 与空格分组）、固话、身份证、16–19 位连续/分组银行卡号打码；上传截图时顶部绘制 **15% 通知栏隐私遮罩**（覆盖 Android 12–15 悬浮短信验证码横幅）并对命中敏感信息的控件区域做像素打码。
  - **第二层（执行手势之前 — 防 TOCTOU、布局偏移与裸坐标绕过）**：
    - 等待大模型返回后、真正点屏幕前，**重新抓取实时窗口与截屏状态**核对前台 App 是否突变、是否新弹出支付/防截屏弹窗。
    - **目标控件身份重绑定（`rebindAction`）**：按 `resourceId` / 文本 / 控件类型在最新快照中重新定位目标并更新坐标（例如按钮从 `y=210` 下移到 `y=710` 时点击新坐标 `710`，绝不点击已被新按钮占用的旧坐标 `210`）；若原目标消失或无法唯一确认，直接按 `LAYOUT_SHIFTED` 暂停。
    - Stage-2 同步校验 `elementId`（拒绝不存在的编号）、全树 400 节点敏感坐标区域（+24px 边距），严格模式下拦截落在空白/自绘区域的裸坐标点击。
- **加密存储与一致传输策略**：API Key 通过 Android Keystore `EncryptedSharedPreferences` 存储（在支持硬件安全模块/TEE/StrongBox 的设备上受硬件 Keystore 保护；若 Keystore 写入异常会明确向用户提示，不再静默丢 Key）；`network_security_config.xml` 与网络客户端完全统一——全局强制 HTTPS，仅允许本机回环（`127.0.0.1` / `localhost`）明文 HTTP。
- **正式混淆签名 Release APK**：启用 R8 代码裁剪与核心包混淆、非 `debuggable`、APK Signature Scheme **v3** 签名（`minSdk = 30` 原生支持，使用仓库固定发布密钥签名，支持后续版本直接覆盖升级）。

---

## 文档与下载

- 📖 **[详细使用说明书（安装、SHA-256 核验、受限设置、模型配置、国产机保活与权限撤销）](./docs/USER_MANUAL.md)**
- 🏗️ **[技术架构与安全方案](./docs/ARCHITECTURE.md)**
- 📦 **[Releases 下载正式签名 Release APK](https://github.com/haiyangyuan06-droid/openhand-android/releases)**

---

## 测试范围说明（如实告知）

仓库内置 **6 套共 63 个核心层 JUnit 自动化测试**：
- `ActionParserTest`（12）
- `AgentControllerSimulationTest`（13，含布局偏移目标重绑定、目标消失暂停、离线演示手势失败如实报错、TOCTOU 弹窗/前台切换拦截）
- `OpenAiClientHttpTest`（7，含 MockWebServer 多模态上传、401 不重试、502 重试、公网与局域网明文 HTTP 统一拦截）
- `SafetyGuardTest`（21，含 `Hotpot`/待付款/淘口令/计算器防误拦、信号顺序无关性、400 节点深层坐标拦截、空白区裸坐标拦截、微信分级开关、全格式 PII 脱敏）
- `StuckDetectorAndPromptTest`（7，含目标/历史/控件全链路脱敏验证）
- `StressAndFuzzTest`（3，含 200 次畸形输入模糊测试 + 50 轮随机安全陷阱 + 30 轮急停恢复压测）

> **诚实边界**：上述 63 项测试覆盖纯 Kotlin 核心引擎与模拟闭环，不能替代真实不同品牌手机 ROM 上的无障碍、WebView 与厂商保活实测。**建议在隔离的安卓备用机/测试机上使用**，不建议直接在承载主要银行账户与重要密码的主力机上无人值守运行。

---

## 本地编译与测试

```bash
git clone https://github.com/haiyangyuan06-droid/openhand-android.git
cd openhand-android

# 跑全部 63 项核心单元测试与模拟压测
./gradlew testDebugUnitTest

# 编译 R8 压缩混淆后的 Release APK（设置 OPENHAND_KEYSTORE_* 环境变量可自动 v3 签名）
./gradlew assembleRelease
```

---

## 开源协议与合规边界

MIT License。仅限用于个人设备辅助操作、无障碍交互与 AI Agent 安全研究，严禁用于破解验证码、绕过风控、批量养号、虚假刷量或未经授权的自动化行为。
