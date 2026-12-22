# OpenHand 技术架构与安全方案详解

本文档面向开发者与安全审查人员，完整说明 OpenHand 如何在**免 Root、脱离电脑**的前提下，让安卓手机本地直接接入视觉大模型执行跨 App 操作，并把敏感操作锁死在安全边界之外。

---

## 1. 整体分层架构

```text
┌───────────────────────────────────────────────────────────────────┐
│                      UI 与控制层 (Android)                         │
│  MainActivity (3步权限引导 + 模型配置 + 日志)                       │
│  FloatingHudService (全局可拖动悬浮条：实时进度 / 人工接管 / 一键急停)│
└───────────────────────────────┬───────────────────────────────────┘
                                │ StateFlow<AgentUiState>
┌───────────────────────────────▼───────────────────────────────────┐
│                   核心编排层 (Pure Kotlin Core)                    │
│  AgentController (5 步闭环状态机：运行 / 暂停接管 / 急停 / 防死循环) │
│  ├── SafetyGuard      双层本地硬拦截（发图前拦截 + 执行前二次拦截）  │
│  ├── StuckDetector    屏幕指纹哈希（连续无变化检测 + A-B 震荡检测）  │
│  ├── PromptBuilder    智能省流策略（SMART / ALWAYS / TEXT_ONLY）    │
│  ├── ActionParser     容错 JSON 解析器（Markdown 提取 + 坐标纠偏）  │
│  └── VisionLlmClient  OpenAI 兼容多模态客户端 + 离线演练客户端       │
└───────────────────────────────┬───────────────────────────────────┘
                                │ ScreenCapturer / ActionExecutor
┌───────────────────────────────▼───────────────────────────────────┐
│                     系统执行层 (Android API 30+)                   │
│  OpenHandAccessibilityService                                     │
│  ├── 眼睛：rootInActiveWindow 控件树 + takeScreenshot() 无弹窗截屏   │
│  ├── 标注：SomAnnotator（720p 压缩 + 红色编号框 + 黑屏亮度检测）     │
│  └── 手脚：dispatchGesture 拟人化点/滑 + ACTION_SET_TEXT + 启动应用  │
└───────────────────────────────────────────────────────────────────┘
```

---

## 2. 5 步执行闭环详解

每一次任务（例如「打开设置，开启深色模式」），[`AgentController`](../app/src/main/java/com/openhand/agent/core/AgentController.kt) 按固定顺序循环执行：

1. **抓屏与编号（Capture）**
   - 调用 `rootInActiveWindow` 遍历可见节点，安全扫描最多 **400 节点 / 深度 35**（超限截断在严格模式或附带截图时默认暂停），过滤掉宽/高小于 `10px` 的无效节点并去重，最多向提示词提供 60 个核心可交互节点并分配 SoM 编号 `1..N`。
   - 截屏前自动通过 `FloatingHudService.setOverlayVisible(false)` 短暂隐藏悬浮条 `80ms`，避免自家悬浮条挡住画面；随后调用 Android 11+ 原生 `AccessibilityService.takeScreenshot()`（无需弹出录屏授权框），截完立即恢复悬浮条。
   - [`SomAnnotator`](../app/src/main/java/com/openhand/agent/android/SomAnnotator.kt) 抽样检测画面亮度与方差：**整屏**暗像素占比 `>= 95%` 或 **底部 42% / 中部 50% 关键分区**暗像素占比 `>= 97%` 且亮度方差 `< 12.0` 时，判定为 `FLAG_SECURE` 系统防截屏页面（银行/支付/密码页）。否则将画面等比压到宽 `720px`、顶部绘制 **15% 隐私遮罩条**、对命中敏感正则的控件区域像素打码、绘制数字角标，按 JPEG 65 质量编码为 Base64。

2. **第一层本地安全拦截（Stage-1 SafetyGuard — 发给大模型之前）**
   - **所有敏感内容必须在离开手机前被拦住**。[`SafetyGuard.inspectScreen()`](../app/src/main/java/com/openhand/agent/core/SafetyGuard.kt) 在调用大模型 API **之前**运行：
     - `screenshotCaptureFailed == true` → 拦截（`SECURE_SCREEN_UNKNOWN`）
     - `isBlackScreen == true || isPartialBlackScreen == true` → 拦截（`SECURE_BLACK_SCREEN`）
     - 全树 400 节点深层敏感信号（`password` / `captcha` / `payment` / `destructive`，无视顺序）
     - 任意控件 `isPassword == true` 或可编辑输入框含「密码/口令/PIN/pwd」裸词 → 拦截（`PASSWORD_FIELD`），**绝不上传截图也不自动输入**
     - 前台为支付宝/PayPal/15 家主流银行（16 个银行包名）/密码管理器/锁屏等受保护包名，或微信支付/收银台/验证 Activity → 拦截（`PROTECTED_PACKAGE` / `PAYMENT_OR_AUTH`）
     - 页面文字命中验证码/滑块/拼图/人机校验词库（英文词边界正则）→ 拦截（`CAPTCHA_CHALLENGE`）
     - 页面文字命中支付/转账/指纹/人脸认证词库 → 拦截（`PAYMENT_OR_AUTH`）
     - 树截断（严格模式或附带截图）或严格模式下命中恢复出厂/格式化/注销账号/卸载、无文字 WebView → 拦截暂停
   - 拦截触发后，状态机立刻挂起为 `PAUSED_FOR_USER`，悬浮条弹出「继续」按钮，等用户亲手处理完后再继续。

3. **卡死检测与省流决策（StuckDetector + SMART Vision）**
   - [`StuckDetector`](../app/src/main/java/com/openhand/agent/core/StuckDetector.kt) 对包名、页面名和前 40 个控件的文字/粗粒度坐标做 SHA-256 指纹：
     - 连续 2 步画面无变化 → 触发软卡死，向提示词注入纠偏警告，并在 `SMART` 模式下**强制升级为附带 SoM 截图**，帮助模型看清盲区。
     - 连续 4 步无变化 → 硬中止任务，防无限死循环烧 Token。
     - 出现 `A -> B -> A -> B` 来回跳转 → 触发震荡告警。
   - **智能省流模式（`VisionMode.SMART`，默认开启）**：
     - 当页面有 `>= 4` 个带文字标签的可点/可输入控件且未卡死时，**只发紧凑控件树文本，不发图片**，单步延迟更低、Token 省 60%~80%。
     - 遇到纯图标页、图片流、游戏/自定义 Canvas 界面或卡死时，自动补发 720p SoM 标注截图。

4. **动作解析与第二层本地安全拦截（ActionParser + Stage-2 SafetyGuard）**
   - [`ActionParser`](../app/src/main/java/com/openhand/agent/core/ActionParser.kt) 从模型返回文本中提取首个平衡 JSON 对象，兼容 Markdown 代码块、字段别名（`tap`/`type`/`swipe`/`finish`）、`InputText` 2000 字符上限和越界坐标裁剪；若输出非法 JSON 则安全降级为 `AskUser`，不会崩溃乱点。
   - **第二层全动作覆盖 + TOCTOU 重绑定**：`Click`/`LongPress`/`InputText`/`Scroll`/`Back`/`Home` 均在执行前重新抓屏核对前台与安全状态，并对目标控件做身份重绑定（`rebindAction`）；`OpenApp` 在 Stage-2 与执行层双重校验受保护应用黑名单；[`SafetyGuard.inspectAction()`](../app/src/main/java/com/openhand/agent/core/SafetyGuard.kt) 校验目标密码框/裸词提示、全树 400 节点敏感坐标区域与空白裸坐标点击，防止提示词注入或模型幻觉。

5. **拟人化执行与步间等待（Execute & Settle）**
   - 点击/长按通过 `dispatchGesture` 下发，开启拟人化时加入 `±4px` 随机偏移与 `75~130ms` 按压时长；滑动加入轻微随机轨迹偏移与 `320~460ms` 滑动时长。
   - 文本输入先点击聚焦，再确认目标节点 `!isPassword` 且不含可编辑密码提示后执行 `ACTION_SET_TEXT`，支持可选回车提交。
   - 每步完成后等待 `stepDelayMs`（默认 `1100ms`）让动画与网络加载稳定，进入下一轮，最多不超过 `maxSteps`（默认 15 步）。

---

## 3. 为什么这套架构适合开源

- **核心层零 Android 耦合**：`com.openhand.agent.core` 全部是纯 Kotlin，不依赖 Android Framework，在普通电脑/CI 上几秒就能跑完全部核心单测与模拟压测。
- **完全自托管、零后端中转**：API Key 只存在你手机本地 Android Keystore `EncryptedSharedPreferences`（`security-crypto:1.1.0`），请求经严格 `java.net.URI` 与系统 `network_security_config.xml` 双重强制 HTTPS（仅允许本机回环明文调试），直接发往你填的模型服务商（或通过 `adb reverse` 发往本机 Ollama）。
- **明确的安全与合规边界**：代码层 + 提示词层双重禁止破解验证码、绕过风控、自动支付与填写密码；已移除 `QUERY_ALL_PACKAGES` 并添加 Android 12+ `data_extraction_rules.xml`。
