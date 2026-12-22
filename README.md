# OpenHand — 安卓免 Root 视觉大模型手机操控助手

> 在安卓手机上本地接入多模态视觉大模型，看懂屏幕、自己动手跨 App 执行任务；采用**多层风险降低与默认失败暂停（Fail-Closed）本地安全机制**，遇到验证码、密码、支付、支付宝/微信支付/银行/密码管理器、截屏失败、布局偏移或无文字不透明 WebView 画布时自动暂停交还人工接管。

### 核心设计（v1.0.3 已综合三轮安全权限审校与 DeepSeek Harness 反馈加固）
- **免 Root、脱离电脑、最小权限**：基于 Android 11+ 原生无障碍服务（`AccessibilityService`）+ 原生无弹窗截屏 + 全局可拖动急停悬浮条；**已移除高敏权限 `QUERY_ALL_PACKAGES`**（改用最小 `<queries>` 启动器声明），并新增 Android 12+ `data_extraction_rules.xml` 显式禁止云备份与换机数据导出。
- **双层本地安全机制 + Stage-2 全动作覆盖 + 执行前目标身份重绑定（降低误点与隐私泄露风险，而非“绝对零漏洞”承诺）**：
  - **第一层（发往大模型之前）**：
    - `takeScreenshot()` 失败或超时 → **默认失败暂停**（防止 OEM 机型在 `FLAG_SECURE` 页面报错绕过黑屏检测）。
    - 全屏 & 半屏局部 `FLAG_SECURE` 均一黑块检测（整屏暗像素 ≥95%、底部 42% / 中部 50% 分区 ≥97% 且亮度方差 < 12）。
    - **全树 400 节点深层安全扫描**（同步收集敏感控件坐标、敏感 PII 区域、0–9 自定义安全键盘与可编辑密码框裸词 cues，严格模式下或**附带截图时**超出 400 节点 / 35 层截断一律按 `TREE_TRUNCATED` Fail-Closed 暂停）。
    - 受保护应用覆盖支付宝、微信（支付/钱包/转账/红包始终强制拦截；普通聊天默认放行，亦可在界面单独勾选「整包保护微信」）、PayPal、**15 家主流银行**（工建招交中农邮储浦发兴业光大民生广发中信华夏平安；民生含新旧两个包名，共 16 个银行包名）、云闪付、京东金融、Bitwarden / 1Password / KeePassDX。
    - **精准防误拦与防漏拦**：英文关键词使用词边界正则（不再把 `Hotpot` 误判成 `otp`）；排除淘宝「待付款」角标、「淘口令」及精确包名段的系统计算器/拨号盘/时钟数字键盘（防止 `com.evil.calculatorpay` 绕过），同时拦截 `Buy Now` / `一键购买` / `微信转账` / `微信红包` 及无 `isPassword` 标记的自绘可编辑「密码/PIN/pwd」输入框。
    - **文字 + 图片双通道脱敏（含诚实边界）**：向模型发送前自动对目标、历史记录、控件标签中的手机号（含 `+86` 与空格分组）、固话、身份证、16–19 位连续/分组银行卡号打码；上传截图时顶部绘制 **15% 通知栏隐私遮罩** 并对命中敏感文本正则的控件区域像素打码。*诚实提醒：截图内非文本图像（如相册里的身份证照片、人脸自拍、二维码）目前无法在本地识别打码，开启视觉传图时截图会直接发送至你所配置的模型服务商（若不想上传云端，请用 `adb reverse` 连接本机 Ollama）。*
  - **第二层（执行动作之前 — 全动作覆盖 + 防 TOCTOU + 布局偏移 + 防 `OpenApp` 绕过）**：
    - `Click` / `LongPress` / `InputText` / `Scroll` / `Back` / `Home` 均在真正执行前**重新抓取实时窗口与截屏状态**，核对前台 App 是否突变、是否新弹出支付/防截屏弹窗；`OpenApp` 同步在 Stage-2 与执行层校验受保护应用黑名单（受微信整包开关控制）。
    - **目标控件身份重绑定（`rebindAction`）**：按 `resourceId` / 文本 / 控件类型在最新快照中重新定位目标并更新坐标；若原目标消失或无法唯一确认，直接按 `LAYOUT_SHIFTED` 暂停。
    - Stage-2 同步校验 `elementId`（拒绝不存在的编号）、`PASSWORD_KEYWORDS` 与可编辑密码提示、全树 400 节点敏感坐标区域（+24px 边距）；严格模式下拦截空白/自绘区裸坐标点击与无目标 `InputText`，并对 `InputText` 文本限制最大 2000 字符。
- **加密存储、防点击劫持与一致传输策略**：API Key 通过 Android Keystore `EncryptedSharedPreferences`（升级至正式版 `security-crypto:1.1.0`）存储，写入异常明确告警不静默丢 Key；配置页启用 `filterTouchesWhenObscured`（防恶意悬浮窗点击劫持）、敏感输入框禁用 Autofill、聚焦 API Key 时动态开启 `FLAG_SECURE`；`network_security_config.xml` 与客户端严格 `java.net.URI` 校验完全一致（拒绝含 `@` 的 userinfo 绕过 URL），仅允许本机回环（`127.0.0.1` / `localhost`）明文 HTTP。
- **正式混淆签名 Release APK**：启用 R8 代码裁剪与核心包混淆、非 `debuggable`、APK Signature Scheme **v2/v3** 签名（固定仓库发布密钥签名，支持直接从 `v1.0.2` 覆盖升级）；CI 已拆分为只读 `verify`（单测 + Lint + Debug 构建）与仅 push 触发的 `release`（tag 缺密钥即失败、无硬编码口令回退、全部 Action 锁定 40 位 SHA、`always()` 清理临时密钥）。

---

## 文档与下载

- 📖 **[详细使用说明书（安装、SHA-256 核验、受限设置、模型配置、国产机保活与权限撤销）](./docs/USER_MANUAL.md)**
- 🏗️ **[技术架构与安全方案](./docs/ARCHITECTURE.md)**
- 📦 **[Releases 下载正式签名 Release APK](https://github.com/haiyangyuan06-droid/openhand-android/releases)**

---

## 测试范围说明（如实告知）

仓库内置 **6 套共 72 项核心层 JUnit 自动化测试**（13 + 16 + 8 + 25 + 3 + 7，覆盖解析上限、Stage-2 全动作、密码裸词平衡、精确工具包段校验、URI userinfo 拦截、截断截图 Fail-Closed、TOCTOU、布局偏移重绑定与模糊压测）。

> **诚实边界**：纯 Kotlin 核心层单测 + Android Lint + R8 构建校验，不能替代真实不同品牌手机 ROM 上的无障碍、WebView 与厂商保活实测；纯文本模式（`TEXT_ONLY`）因不截图，系统 `FLAG_SECURE` 防截屏拒绝信号不会生效。**建议在隔离的安卓备用机/测试机上使用**，不建议直接在承载主要银行账户与重要密码的主力机上无人值守运行。

---

## 本地编译与测试

```bash
git clone https://github.com/haiyangyuan06-droid/openhand-android.git
cd openhand-android

# 跑全部核心单元测试与模拟压测 + Android Lint 静态安全检查
./gradlew testDebugUnitTest lintDebug

# 编译 R8 压缩混淆后的 Release APK（设置 OPENHAND_KEYSTORE_* 环境变量可自动 v2/v3 签名）
./gradlew assembleRelease
```

---

## 开源协议与合规边界

MIT License。仅限用于个人设备辅助操作、无障碍交互与 AI Agent 安全研究，严禁用于破解验证码、绕过风控、批量养号、虚假刷量或未经授权的自动化行为。
