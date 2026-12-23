# OpenHand — 安卓免 Root 视觉大模型手机操控助手

> 在安卓手机上本地接入多模态视觉大模型，看懂屏幕、自己动手跨 App 执行任务；采用**多层风险降低与默认失败暂停（Fail-Closed）本地安全机制**，遇到验证码、密码、支付、支付宝/微信支付/银行/数字钱包/密码管理器、截屏失败、布局偏移、超长输入或无文字不透明 WebView 画布时自动暂停交还人工接管。

### v1.0.5 安全核验候选版

- 输入要求明确目标、同一真实窗口和实际输入焦点；目标身份/内容不确定立即暂停，可能增加部分页面的人工接管。
- 写入后单独核验，再核验提交前状态。系统接受提交动作不意味着业务最终成功。
- 网络拒绝重定向、拒绝非空密钥但无来源绑定；旧版无来源的全局密钥不自动迁移，请自行重新输入。
- 仍需隔离真机验证；测试通过不意味着可安全用于支付、密保或存有重要信息的主力手机。

### 核心设计（v1.0.4 深度安全加固基础）
- **免 Root、脱离电脑、最小权限**：基于 Android 11+（API 30+）原生无障碍服务（`AccessibilityService`）+ 原生无弹窗截屏 + 全局可拖动急停悬浮条；无 `QUERY_ALL_PACKAGES`（仅保留最小 `<queries>` 启动器声明），并同时配置 Android 12+ `data_extraction_rules.xml` 与 API 30–31 `backup_rules.xml` 显式排除 `sharedpref` / `file` / `database` / `external` 四个存储域。
- **按服务商源（`scheme://host:port`）严格隔离 API Key**：
  - 新增 [`EndpointPolicy`](./app/src/main/java/com/openhand/agent/core/EndpointPolicy.kt) 严格 4 段十进制 IPv4 解析与 origin 规范化，拒绝 `10.evil.com`、`192.168.evil.com`、`0x7f000001`、含 `@` / `\` 的 userinfo 绕过地址及非回环明文 HTTP。
  - 新增 [`KeystoreAesGcmVault`](./app/src/main/java/com/openhand/agent/android/KeystoreAesGcmVault.kt)（原生 `AndroidKeyStore` `AES/GCM/NoPadding`），以 `originKey` 作为 GCM AAD 绑定每家服务商的独立密文；在主界面点击切换预设或手动改写 `Base URL` 到不同域名/端口时，立即切换或清空输入框中的 API Key，**绝不跨域名复用密钥**（并内置 `v1.0.3` 一次性安全迁移）。
  - 所有 HTTP 报错与异常均经过 `SecretRedactor` 脱敏，防止 401/500 响应体或堆栈泄露 `apiKey`、`Bearer`、`sk-...`、`AIza...`。
- **双层本地安全机制 + 反绕过归一化 + 误拦修正**：
  - **第一层（发往大模型之前）**：
    - **两阶段 `SMART` 抓屏**：先读取无障碍树并执行 Stage-1 树校验，仅在可交互带标签节点不足 4 个、存在不透明 WebView/Surface 或卡死时才补截一次图，避免在 6 节点等富文本页面不必要截屏。
    - `takeScreenshot()` 失败或超时 → 默认失败暂停；全屏/半屏局部 `FLAG_SECURE` 均一黑块检测。
    - 覆盖真实银行与数字钱包包名：新增招商银行（`cmb.pb`）、农业银行（`com.android.bankabc`）、中国银行（`com.chinamworld.bocmbci`）、数字人民币（`cn.gov.pbc.dcep`）、微众银行（`com.webank.wemoney`）、网商银行（`com.mybank.android.phone`）及多家城商行，另保留原有工建交邮储浦发兴业光大民生广发中信华夏平安、支付宝、PayPal、云闪付、京东金融与 Bitwarden / 1Password / KeePassDX。
    - 文本反绕过归一化：NFKC 折算全角字符（`ＣＨＥＣＫＯＵＴ`）、剥离零宽/BiDi 字符、折叠汉字间空格（`确 认 支 付`）、拆分 camelCase 与下划线（`etPassword` / `txtPwd` / `edt_passwd`），并读取 `node.hintText`。补充拦截 `立即购买` / `充值抖币` / `送礼物` / `打赏` / `Place your order` / `buy with 1-click` 与 `清空聊天记录` / `删除好友` / `退出群聊`。
    - 语境化密码平衡：普通搜索（`密码学导论`、`搜索：如何管理密码`、`淘口令`）与非编辑静态导航项（`修改密码`、`忘记密码`）不再冻结 Stage-1 整页，但**点击 `修改密码`/`重置密码` 仍在 Stage-2 强制拦截**，且真实密码框、`etPassword`、`hintText="请输入密码"`/`"Pincode"` 始终拦截。
    - 数字键盘豁免仅限受信任系统/OEM 前缀（如 `com.android.` / `com.miui.`），阻止 `com.loan.calculator.evil` 冒充。
    - 银行卡脱敏覆盖 16–19 位连续及空格/短横线/点号分组（含 `6-4-4-5`、`4-4-4-4-3`），且 **`PromptBuilder` 严格先脱敏再按码点截断**，避免卡号被截半漏码。
  - **第二层（执行动作之前 — 全动作覆盖 + 严格 `InputText` 目标核验）**：
    - `Click` / `LongPress` / `InputText` / `Scroll` / `Back` / `Home` / `OpenApp` 均执行前置 TOCTOU 复检与 `SafetyGuard.inspectAction` 核验。
    - `>2000` Unicode 码点超长输入直接 Fail-Closed 转为 `AskUser`（不再静默截断并保留 `submit=true`）；切片全链路按码点对齐，不产生半个 Emoji UTF-16 代理对。
    - `performInputText` 强制要求明确 `elementId` 并核验实时目标节点存在、聚焦/点击成功、包名未突变、非密码框后才执行 `ACTION_SET_TEXT`；提交前再次核验安全状态。
    - `StepRecord` 新增 4 个诚实数据边界标记并在日志界面逐行展示：`本地截屏`、`上传图`、`上传文本`、`安全暂停`。
- **正式混淆签名 Release APK**：启用 R8 压缩与核心包混淆、非 `debuggable`、固定仓库发布密钥（`owner-keystore`）。因 `minSdk = 30`，默认 `apksigner verify` 验证 **APK Signature Scheme v3**（`v3=true`），附加 `--min-sdk-version 24` 可验证包内同时包含的 **v2** 签名块（`v2=true, v3=true`）。CI `release` 作业仅在 `refs/tags/v*` 标签推送时读取签名密钥，且禁止删除或覆盖已有 Release。

---

## 文档与下载

- 📖 **[详细使用说明书（安装、SHA-256 核验、按源密钥、隐私边界与 10 项真机待测清单）](./docs/USER_MANUAL.md)**
- 🏗️ **[技术架构与安全方案](./docs/ARCHITECTURE.md)**
- 📦 **[Releases 下载正式签名 Release APK](https://github.com/haiyangyuan06-droid/openhand-android/releases)**

---

## 测试范围说明（如实告知）

仓库内置 **7 套共 85 项核心层 JUnit 自动化测试**（`ActionParserTest` 14 + `AgentControllerSimulationTest` 19 + `EndpointAndKeyIsolationTest` 4 + `OpenAiClientHttpTest` 8 + `SafetyGuardTest` 29 + `StressAndFuzzTest` 3 + `StuckDetectorAndPromptTest` 8）。

> **诚实边界**：当前开发/CI 容器无 `/dev/kvm` 与实体手机，因此 **模拟器测试 = 0，真机测试 = 0**。纯 Kotlin 单测 + 双源本地 `HttpServer` 测试 + Android Lint + R8 构建校验，**不能替代**不同品牌安卓真机上的无障碍、悬浮窗、自定义输入法、厂商保活与真实云端视觉模型实测。**请仅在隔离的安卓备用机/测试机上体验**，待测清单见 `docs/USER_MANUAL.md`。

---

## 本地编译与测试

```bash
git clone https://github.com/haiyangyuan06-droid/openhand-android.git
cd openhand-android

# 跑全部 85 项单元测试与 Android Lint 静态检查
./gradlew testDebugUnitTest lintDebug

# 编译 R8 压缩混淆后的 Release APK（设置 OPENHAND_KEYSTORE_* 环境变量可自动签名）
./gradlew assembleRelease
```

## 开源协议与合规边界

MIT License。仅限用于个人设备辅助操作、无障碍交互与 AI Agent 安全研究，严禁用于破解验证码、绕过风控、批量养号、虚假刷量或未经授权的自动化行为。
