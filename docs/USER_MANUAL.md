# OpenHand v1.0.4 详细使用说明书（首次配置约 10～15 分钟）

> 若仅先体验「离线演示模式」，安装 + 开权限通常约 **3 分钟** 即可跑通；若连带注册领取云端视觉大模型 API Key 并跑真实跨 App 任务，首次配置通常需要 **10～15 分钟**。

---

## 0. 安装前先看清这 4 件事（诚实说明风险与边界）

1. **适用机型与隔离建议**：Android 11 及以上（API 30+）。免 Root，日常运行不需连电脑。**请优先在隔离的备用机/测试机使用**，切勿在承载主要银行账户、密码管理器与重要隐私资料的主力机上无人值守运行。
2. **数据去向与模式差异（以日志 4 项标记为准）**：
   - 执行日志每一步都会标注：`[本地截屏:是/否 | 上传图:是/否 | 上传文本:是/否 | 安全暂停:是/否]`。
   - **纯控件文本模式（`TEXT_ONLY`）**：不会调用 `takeScreenshot()`，因此系统 `FLAG_SECURE` 防截屏拒绝信号不会生效；但任务目标与屏幕控件文字仍会发送至你配置的模型服务商。
   - **智能省流（`SMART`）与始终传图（`ALWAYS`）**：`SMART` 先读无障碍树，仅在带标签可交互节点少于 4 个、存在 WebView/Surface 或卡死时才补截一次图。上传截图会遮罩顶部 15% 通知栏并对命中文本正则的控件打码，**但画面里的证件照、人脸、二维码等非文本图像无法在本地打码，会随截图发给你配置的模型服务商**（不想图片离机请用本机 Ollama）。
3. **密钥按服务商源严格隔离**：
   - API Key 由原生 `AndroidKeyStore` `AES/GCM/NoPadding`（[`KeystoreAesGcmVault`](../app/src/main/java/com/openhand/agent/android/KeystoreAesGcmVault.kt)）按 `scheme://host:port` 独立加密保存，并将 origin 作为 GCM AAD 绑定；**切换预设按钮或修改 Base URL 时，输入框会立即切换或清空为目标源对应的密钥，不会跨域名复用**。
   - 从 `v1.0.3` 覆盖升级后，旧版密钥会在首次读取时自动迁移并绑定到当时保存的 `base_url` 源。
   - 非本机地址强制 HTTPS；仅 `localhost` / `127.0.0.1` 放行明文 HTTP（拒绝 `10.evil.com`、userinfo `@`、`\` 等绕过写法）。
4. **如何完整撤销权限**：
   - 到「设置 → 无障碍 → OpenHand」关闭开关（立刻收回读屏、截屏与手势权限）；
   - 到「设置 → 应用管理 → OpenHand」关闭悬浮窗与通知权限；或直接卸载应用清空全部本地配置与密钥。

---

## 1. 下载正式签名 Release APK 并核验完整性

1. 打开 **[Releases](https://github.com/haiyangyuan06-droid/openhand-android/releases)** 下载 **`openhand-v1.0.4-release.apk`**（`versionCode = 5`，非 debuggable，R8 混淆压缩，无 `QUERY_ALL_PACKAGES`）。
   - **签名说明**：因 `minSdk = 30`，默认运行 `apksigner verify` 会校验 **APK Signature Scheme v3**（`v3=true`）；如加上 `--min-sdk-version 24` 参数，可确认包内同时包含 **v2** 签名块（`v2=true, v3=true`）。
   - **覆盖升级**：与 `v1.0.2` / `v1.0.3` 使用同一 `owner-keystore` 证书（SHA-256 `aa44eef724bb886631bfcb1cc7032e1f3441d7e9b1c2f0b9c25dc00622e8da42`），可直接覆盖升级。
2. **核验 SHA-256（推荐）**：
   - Windows PowerShell：`Get-FileHash openhand-v1.0.4-release.apk -Algorithm SHA256`
   - macOS / Linux：`sha256sum openhand-v1.0.4-release.apk`
   - 确认输出与 Release 页面公布的 `SHA-256` 完全一致后再安装。

---

## 2. 开启系统权限

1. **无障碍服务（必选）**：Android 13–15 若遇到「受限设置」灰色开关，先点一次灰色开关触发系统提示 → 去「设置 → 应用管理 → OpenHand」右上角 `⋮` → 点「允许受限设置」并验证锁屏 → 返回打开无障碍开关。
2. **悬浮窗权限（强烈推荐）**：允许「显示在其他应用上层」，开启悬浮控制条以便随时点击红色 **「急停」**。
3. **通知权限（推荐，Android 13+）**：允许通知以便常驻展示前台运行提醒。

---

## 3. 离线演示模式验通通道（0 费用）

勾选「离线演示模式」→ 点「保存配置」→ 输入 `测试通道` → 点「开始执行」。若无障碍手势失败会明确报错「离线演示失败」，不会虚假报成功。

---

## 4. 接入视觉大模型（按源独立保存 Key）

| 平台 | Base URL（强制 HTTPS / 本机回环） | 推荐模型 | 备注 |
| :--- | :--- | :--- | :--- |
| **阿里云百炼** | `https://dashscope.aliyuncs.com/compatible-mode/v1` | `qwen-vl-plus` | `bailian.console.aliyun.com` 申请 Key |
| **Google AI Studio** | `https://generativelanguage.googleapis.com/v1beta/openai` | `gemini-2.5-flash` | 需可访问 Google 网络 |
| **OpenAI** | `https://api.openai.com/v1` | `gpt-4o-mini` | 按量计费 |
| **电脑本地 Ollama** | `http://127.0.0.1:11434/v1` | `qwen2.5vl:7b` | 推荐 `adb reverse tcp:11434 tcp:11434` 后免 Key 直连；纯 Wi-Fi 局域网需自配 HTTPS（如 Caddy/Nginx） |

---

## 5. 国产手机防杀后台设置

- **小米 / HyperOS / MIUI**：省电策略选「无限制」+ 开启「自启动」+ 多任务加锁。
- **华为 / 荣耀（HarmonyOS / MagicOS）**：应用启动管理 → 关闭「自动管理」→ 允许自启动与后台活动。
- **OPPO / 一加 / 真我（ColorOS）**：允许完全后台行为与自启动。
- **vivo / iQOO（OriginOS）**：电池后台耗电管理 → 允许后台高耗电。

---

## 6. 常见拦截提示说明

- **「模型尝试输入超长文本（>2000 字）已暂停」**：为避免静默截断后带 `submit=true` 自动发出残缺内容，系统默认暂停交由人工确认。
- **「当前 API Key 绑定源与当前地址不一致」**：切换 Base URL 后未重新确认或绑定新源密钥，系统已拒绝跨域名发送。
- **「检测到密码/PIN/修改密码控件」**：普通搜索 `密码学导论`、`如何管理密码` 与浏览设置页不会误停整页；但点击 `修改密码` 或聚焦 `etPassword`/`hintText="请输入密码"` 时会强制暂停。
- **「系统拒绝截屏或截屏失败」**：常见于银行/支付页 `FLAG_SECURE` 保护，默认暂停交由人工操作。

---

## 7. 待实体真机验证清单（10 项，当前容器/CI 未执行真机测试）

> 本版已完成 85 项核心层/双源 HTTP 自动化测试、Android Lint 与 R8 构建校验；**模拟器 = 0、真机 = 0**。首次在备用真机测试时建议逐项打勾确认：

- [ ] **1. Android 13–15「受限设置」解锁与无障碍开启流程**（核对不同厂商菜单位置）。
- [ ] **2. 全局悬浮 HUD 拖拽、跨 App 显示与红色「急停」响应延迟**。
- [ ] **3. 国产 ROM 后台保活 30 分钟稳定性**（MIUI/HyperOS、HarmonyOS、ColorOS、OriginOS）。
- [ ] **4. 真实银行/支付/密码页 `FLAG_SECURE` 行为**（黑屏、半屏安全键盘或 `takeScreenshot()` 报错时是否及时暂停）。
- [ ] **5. 真实云端视觉大模型延迟下的 TOCTOU 复检**（等待模型期间手动弹出支付弹窗或切走 App 是否立即拦住）。
- [ ] **6. `performInputText` 在多种第三方输入法下的聚焦、`ACTION_SET_TEXT` 与 `ACTION_IME_ENTER` 兼容性**。
- [ ] **7. 微信普通聊天 vs 微信支付/转账/红包 Activity 切换拦截**（含关闭与开启「整包保护微信」两种状态）。
- [ ] **8. `v1.0.3 -> v1.0.4` 真机覆盖升级后，硬件 Keystore 密钥一次性迁移是否正常**。
- [ ] **9. 主界面反复切换 Qwen / Gemini / OpenAI / Ollama 预设及手改 URL 时，输入框密钥隔离与 `FLAG_SECURE` 开关表现**。
- [ ] **10. 任务结束后关闭无障碍/悬浮窗或卸载应用，确认权限与本地密钥已彻底清除**。
