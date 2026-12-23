# OpenHand 技术架构与安全方案详解（v1.0.4）

本文档说明 OpenHand 如何在**免 Root、脱离电脑**的前提下，在安卓端本地安全编排视觉大模型跨 App 操作。

---

## 1. 整体分层架构

```text
┌───────────────────────────────────────────────────────────────────┐
│                      UI 与控制层 (Android)                         │
│  MainActivity (按源隔离密钥 + 4 项边界日志 + FLAG_SECURE / 防劫持)  │
│  FloatingHudService (无静态引用 StateFlow 通信 / 可拖动急停悬浮条)   │
│  KeystoreAesGcmVault (原生 AndroidKeyStore AES-256-GCM + AAD 绑源) │
└───────────────────────────────┬───────────────────────────────────┘
                                │ StateFlow<AgentUiState> / hudVisible
┌───────────────────────────────▼───────────────────────────────────┐
│                   核心编排层 (Pure Kotlin Core)                    │
│  EndpointPolicy    严格 IPv4 / URI 校验、origin 规范化与密钥脱敏    │
│  AgentController   两阶段 SMART 抓屏 + 5 步闭环 + 全动作 TOCTOU     │
│  ├── SafetyGuard      NFKC/零宽/camelCase 归一化 + 双层拦截 + PII  │
│  ├── StuckDetector    只读 wouldBeStuck + 连续卡死/震荡检测         │
│  ├── PromptBuilder    needsVisionForTree + 先脱敏再码点截断         │
│  ├── ActionParser     >2000 码点 Fail-Closed + Emoji 安全切片      │
│  └── VisionLlmClient  boundKeyOrigin 校验 + SecretRedactor 错误脱敏 │
└───────────────────────────────┬───────────────────────────────────┘
                                │ ScreenCapturer / ActionExecutor
┌───────────────────────────────▼───────────────────────────────────┐
│                     系统执行层 (Android API 30+)                   │
│  OpenHandAccessibilityService                                     │
│  ├── 眼睛：rootInActiveWindow (含 hintText) + takeScreenshot()      │
│  ├── 标注：SomAnnotator (720p 压缩 + 15% 顶栏遮罩 + 局部黑块检测)    │
│  └── 手脚：dispatchGesture + 实时目标核验 performInputText + 启动   │
└───────────────────────────────────────────────────────────────────┘
```

---

## 2. 关键安全加固机制（v1.0.4）

1. **按源密钥隔离与防泄露**：
   - `EndpointPolicy.parseEndpoint` 严格解析协议、主机（4 段 0–255 十进制 IPv4，拒绝 `10.evil.com`、`0x7f000001`、前导零八进制）、端口、禁 userinfo `@` 与反斜杠，生成规范 `originKey = "$scheme://$host:$port"`。
   - `KeystoreAesGcmVault` 使用 `AndroidKeyStore` 256 位 AES-GCM 加密，并将 `originKey` 写入 GCM AAD，从密码学层杜绝密文跨源解包；JVM/无 Keystore 环境下仅保留进程内存，绝不落盘明文。
   - `OpenAiCompatibleClient` 在发起网络请求前校验 `boundKeyOrigin == ep.originKey`，且对全部 HTTP/IO 错误文本执行 `SecretRedactor.scrub(...)`。
2. **两阶段 `SMART` 抓屏与 4 字段数据边界**：
   - `SMART` 模式先调用 `capture(includeScreenshot = false)` 并执行 Stage-1 树校验，仅在 `needsVisionForTree`（带标签可交互节点 < 4、含 WebView/Surface 或 `stuckDetector.wouldBeStuck`）为真时才补截一次图。
   - 每步 `StepRecord` 如实记录 `capturedScreenshotLocally`、`sentScreenshotToModel`、`sentUiTextToModel`、`pausedForSafety`。
3. **输入安全与实时目标核验**：
   - `ActionParser` 按 Unicode 码点计数：超过 `2000` 码点时直接返回 `AgentAction.AskUser`（拒绝静默截断并携带 `submit=true`）；`1999 汉字 + Emoji` 等合法 `2000` 码点输入完整保留不劈裂代理对。
   - `AgentController.rebindAction` 强制 `InputText` 指定非空 `elementId` 并确认目标可编辑且非密码框；`OpenHandAccessibilityService.performInputText` 在聚焦前、聚焦后 `ACTION_SET_TEXT` 前与 `ACTION_IME_ENTER` 前三次核验前台包名、实时节点位置/非密码状态与页面安全。
4. **反绕过与误拦平衡**：
   - `SafetyGuard` 统一执行 NFKC、零宽/BiDi 剥离、汉字间空格折叠与 camelCase/下划线分词；补充招商/农业/中国银行等真实包名与数字钱包。
   - 将 `修改密码`/`重置密码`/`忘记密码` 拆为 Stage-2 点击拦截短语，同时放行 `密码学导论`/`如何管理密码`/`淘口令` 等普通查询；而 `isPassword`、`etPassword`、`txtPwd`、`hintText="请输入密码"`/`"Pincode"` 始终在双层拦截。
   - 数字键盘白名单要求受信任系统/OEM 前缀且不含金融/可疑词段，封死 `com.loan.calculator.evil`。
5. **最小权限与发布链路**：
   - 仅保留最小 `<queries>` 启动器声明；`data_extraction_rules.xml` 与 `backup_rules.xml` 排除 `sharedpref`/`file`/`database`/`external`；移除 `FloatingHudService` 静态引用。
   - CI `verify` 作业（只读令牌）同步运行单测、Lint、Debug 构建与无签名 Release 构建校验；`release` 作业仅在 `refs/tags/v*` 标签推送时解包签名密钥，且禁止删除/覆盖已有 Release。
