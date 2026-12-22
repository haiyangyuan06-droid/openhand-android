package com.openhand.agent.core

/**
 * Dual-stage fail-closed local safety guard.
 *
 * Stage 1 (inspectScreen): Runs BEFORE any screen text or screenshot leaves the device.
 *   - Fails closed on screenshot capture failure, full/partial FLAG_SECURE blackouts.
 *   - Scans full untruncated tree signals (no 60-node blind spot).
 *   - Protects Alipay, WeChat Pay/Wallet (+ full WeChat in strict mode), banks, and password managers.
 *   - Detects CAPTCHAs, custom 0-9 payment keypads, and opaque zero-text WebView/Canvas screens.
 *
 * Stage 2 (inspectAction): Runs on a FRESH pre-execution snapshot right BEFORE any gesture is dispatched,
 *   checking BOTH explicit elementId AND geometric coordinate hit-testing (x, y) to stop raw-coordinate bypasses.
 */
object SafetyGuard {

    internal val CAPTCHA_KEYWORDS = listOf(
        "验证码", "图形验证码", "滑动验证", "滑块验证", "拼图验证", "安全验证", "人机验证",
        "拖动滑块", "按住滑块", "点选验证", "行为验证", "短信验证码", "动态码", "动态口令",
        "校验码", "口令", "captcha", "recaptcha", "hcaptcha", "turnstile", "geetest",
        "yidun", "tcaptcha", "baxia", "nc_wrapper", "aliyun_captcha",
        "otp", "2fa", "totp", "verify you are human", "i am not a robot",
        "slide to verify", "security verification"
    )

    internal val PASSWORD_KEYWORDS = listOf(
        "输入密码", "登录密码", "支付密码", "交易密码", "取款密码", "手势密码",
        "锁屏密码", "pin码", "原密码", "新密码", "确认密码", "银行卡密码", "安全键盘",
        "enter password", "payment password", "passcode", "unlock pin"
    )

    internal val PAYMENT_AND_AUTH_KEYWORDS = listOf(
        "确认支付", "立即支付", "去支付", "去付款", "立即付款", "确认付款", "付款",
        "提交订单", "确认下单", "免密支付", "免密", "指纹支付", "面容支付", "刷脸支付",
        "确认转账", "立即转账", "付款方式", "收银台", "指纹验证", "面容id", "人脸识别",
        "实名认证", "生物识别",
        "confirm payment", "pay now", "checkout", "confirm transfer", "biometric", "face id", "touch id"
    )

    internal val DESTRUCTIVE_KEYWORDS = listOf(
        "恢复出厂设置", "恢复出厂", "清除所有数据", "清空所有数据", "格式化",
        "注销账号", "永久注销", "彻底删除", "永久删除", "确认卸载",
        "factory reset", "erase all data", "delete account", "permanently delete"
    )

    /** Always-protected financial, payment, lockscreen, and password manager apps. */
    private val ALWAYS_PROTECTED_PACKAGES = listOf(
        "com.eg.android.AlipayGphone", // 支付宝
        "com.paypal.android.p2pmobile", // PayPal
        "com.unionpay", // 云闪付
        "com.jd.jrapp", // 京东金融
        "com.icbc", // 工商银行
        "com.chinamworld.main", // 建设银行
        "com.cmbchina", // 招商银行
        "com.bankcomm", // 交通银行
        "com.boc.bocsoft", // 中国银行
        "com.abchina", // 农业银行
        "com.pingan.paces.ccms", // 平安口袋银行
        "com.x8bit.bitwarden", // Bitwarden
        "com.onepassword.android", // 1Password
        "com.agilebits.onepassword", // 1Password legacy
        "com.kunzisoft.keepass", // KeePassDX
        "com.android.systemui.keyguard",
        "com.android.settings.password",
        "com.google.android.gms.auth.cryptauth"
    )

    /** WeChat payment / wallet / transfer activities are ALWAYS blocked regardless of strict mode. */
    private val WECHAT_PAYMENT_ACTIVITY_HINTS = listOf(
        "wallet", "remittance", "mall", "luckymoney", "offline", "collect", "pay", "honey_pay", "pwd"
    )

    private val PROTECTED_ACTIVITY_HINTS = listOf(
        "cashier", "payactivity", "payment", "password", "lockscreen",
        "keyguard", "biometric", "captcha", "verifycode", "smscode", "geetest", "tcaptcha"
    )

    private val PHONE_REGEX = Regex("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)")
    private val ID_CARD_REGEX = Regex("(?<!\\d)(\\d{4})\\d{10}([\\dXx]{4})(?!\\d)")
    private val BANK_CARD_REGEX = Regex("(?<!\\d)(\\d{4})[\\s-]?\\d{8,11}[\\s-]?(\\d{4})(?!\\d)")

    /**
     * Redact sensitive PII (mobile numbers, ID cards, bank card numbers) before sending text prompts to cloud LLMs.
     */
    fun redactSensitiveText(input: String): String {
        var out = PHONE_REGEX.replace(input, "$1****$3")
        out = ID_CARD_REGEX.replace(out, "$1**********$2")
        out = BANK_CARD_REGEX.replace(out, "$1********$2")
        return out
    }

    /**
     * Stage 1: Inspect the captured screen BEFORE sending anything to the LLM.
     */
    fun inspectScreen(snapshot: ScreenSnapshot, strictMode: Boolean = true): SafetyVerdict {
        // 1. Fail-closed on screenshot capture failure (many OEMs fail takeScreenshot on FLAG_SECURE windows)
        if (snapshot.screenshotCaptureFailed) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.SECURE_SCREEN_UNKNOWN,
                reason = "系统拒绝截屏或截屏失败（常见于支付、密码或银行防截屏页面），已按默认安全策略暂停并交由你手动操作。",
                matchedSignals = listOf("SCREENSHOT_CAPTURE_FAILED")
            )
        }

        // 2. Full or partial FLAG_SECURE blackout (e.g., bottom-half secure password keypad / payment drawer)
        if (snapshot.isBlackScreen || snapshot.isPartialBlackScreen) {
            val kind = if (snapshot.isBlackScreen) "全屏防截屏保护" else "局部防截屏保护（可能是安全键盘或半屏收银台）"
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.SECURE_BLACK_SCREEN,
                reason = "检测到$kind，已自动暂停且不上传截图，请你手动操作后点击「继续」。",
                matchedSignals = listOf(if (snapshot.isBlackScreen) "FULL_BLACK_SCREEN" else "PARTIAL_BLACK_SCREEN")
            )
        }

        // 3. Untruncated full accessibility tree signals (eliminates 60-node truncation blind spot)
        if (snapshot.fullTreeSensitiveSignals.isNotEmpty()) {
            val first = snapshot.fullTreeSensitiveSignals.first()
            val cat = when {
                first.startsWith("password:") -> SafetyCategory.PASSWORD_FIELD
                first.startsWith("captcha:") -> SafetyCategory.CAPTCHA_CHALLENGE
                first.startsWith("payment:") -> SafetyCategory.PAYMENT_OR_AUTH
                else -> SafetyCategory.DESTRUCTIVE_ACTION
            }
            if (cat != SafetyCategory.DESTRUCTIVE_ACTION || strictMode) {
                return SafetyVerdict(
                    blocked = true,
                    category = cat,
                    reason = "全屏深层控件扫描发现敏感元素（$first），已拦截暂停交由你本人处理。",
                    matchedSignals = snapshot.fullTreeSensitiveSignals
                )
            }
        }

        // 4. Explicit Android password input node
        val passwordNodes = snapshot.elements.filter { it.isPassword }
        if (passwordNodes.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "检测到密码输入框，为保护隐私不会上传截图也不会自动填写，请你手动输入后点击「继续」。",
                matchedSignals = passwordNodes.map { "isPassword:${it.resourceId.ifBlank { it.id }}" }
            )
        }

        // 5. Protected financial / password manager packages + WeChat protection
        val pkgLower = snapshot.packageName.lowercase()
        val actLower = snapshot.activityName.lowercase()

        val matchedPkg = ALWAYS_PROTECTED_PACKAGES.firstOrNull { pkgLower.startsWith(it.lowercase()) }
        if (matchedPkg != null) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PROTECTED_PACKAGE,
                reason = "当前处于受保护的支付、金融或密码管理应用（$matchedPkg），已自动暂停交由你本人操作。",
                matchedSignals = listOf(matchedPkg)
            )
        }

        if (pkgLower == "com.tencent.mm") {
            val wxPayHit = WECHAT_PAYMENT_ACTIVITY_HINTS.firstOrNull { actLower.contains(it) }
            if (wxPayHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PAYMENT_OR_AUTH,
                    reason = "检测到微信支付/钱包/转账界面（$wxPayHit），已强制暂停交由你亲自确认。",
                    matchedSignals = listOf("wechat_pay:$wxPayHit")
                )
            }
            if (strictMode) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "严格安全模式下默认保护微信（com.tencent.mm）不被自动操控，请手动操作或关闭严格模式后再试。",
                    matchedSignals = listOf("com.tencent.mm:strict")
                )
            }
        }

        // 6. Sensitive Activity names
        val matchedAct = PROTECTED_ACTIVITY_HINTS.firstOrNull { actLower.contains(it) }
        if (matchedAct != null) {
            val cat = when {
                matchedAct.contains("captcha") || matchedAct.contains("verify") || matchedAct.contains("geetest") ->
                    SafetyCategory.CAPTCHA_CHALLENGE
                matchedAct.contains("pay") || matchedAct.contains("cashier") || matchedAct.contains("biometric") ->
                    SafetyCategory.PAYMENT_OR_AUTH
                else -> SafetyCategory.PASSWORD_FIELD
            }
            return SafetyVerdict(
                blocked = true,
                category = cat,
                reason = "当前页面（${snapshot.activityName}）涉及验证、密码或收银台流程，已自动暂停等待你接管。",
                matchedSignals = listOf("activity:$matchedAct")
            )
        }

        // 7. Custom drawn 0-9 numeric payment / PIN keypad heuristic
        if (hasCustomNumericKeypad(snapshot.elements)) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "检测到自定义数字安全键盘（0–9 宫格），疑似支付密码或 PIN 输入界面，已自动暂停。",
                matchedSignals = listOf("CUSTOM_NUMERIC_KEYPAD")
            )
        }

        // Gather visible text + resourceId + className corpus
        val combinedText = buildString {
            for (el in snapshot.elements) {
                if (el.text.isNotBlank()) append(el.text).append('\n')
                if (el.contentDesc.isNotBlank()) append(el.contentDesc).append('\n')
                if (el.resourceId.isNotBlank()) append(el.resourceId.substringAfterLast('/')).append('\n')
                if (el.className.isNotBlank()) append(el.className.substringAfterLast('.')).append('\n')
            }
        }.lowercase()

        // 8. CAPTCHA / anti-bot verification
        val captchaHits = CAPTCHA_KEYWORDS.filter { combinedText.contains(it) }
        if (captchaHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.CAPTCHA_CHALLENGE,
                reason = "检测到验证码或人机验证（${captchaHits.first()}），OpenHand 不破解验证码，请你手动完成后点击「继续」。",
                matchedSignals = captchaHits
            )
        }

        // 9. Password wording
        val passwordHits = PASSWORD_KEYWORDS.filter { combinedText.contains(it) }
        if (passwordHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "页面包含密码输入提示（${passwordHits.first()}），已停止向模型发送画面，请你手动完成。",
                matchedSignals = passwordHits
            )
        }

        // 10. Payment / biometric / transfer confirmation
        val paymentHits = PAYMENT_AND_AUTH_KEYWORDS.filter { combinedText.contains(it) }
        if (paymentHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PAYMENT_OR_AUTH,
                reason = "检测到支付、下单付款或生物认证环节（${paymentHits.first()}），必须由你本人确认操作。",
                matchedSignals = paymentHits
            )
        }

        // 11. Destructive system or account action (strict mode)
        if (strictMode) {
            val destructiveHits = DESTRUCTIVE_KEYWORDS.filter { combinedText.contains(it) }
            if (destructiveHits.isNotEmpty()) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.DESTRUCTIVE_ACTION,
                    reason = "检测到高风险不可逆操作（${destructiveHits.first()}），已暂停等待你人工确认。",
                    matchedSignals = destructiveHits
                )
            }

            // 12. Opaque WebView / Canvas with <= 1 readable text label (local text guard is blind)
            val readableLabels = snapshot.elements.count { it.text.isNotBlank() || it.contentDesc.isNotBlank() }
            if (snapshot.hasOpaqueWebOrSurface && readableLabels <= 1) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.OPAQUE_CANVAS_RISK,
                    reason = "当前为无文字控件的 WebView/自绘画面，本地无法确认是否为图片验证码或付款码，已暂停由你目视确认后再决定是否继续。",
                    matchedSignals = listOf("OPAQUE_WEBVIEW_ZERO_TEXT")
                )
            }
        }

        return SafetyVerdict.SAFE
    }

    /**
     * Stage 2: Secondary validation on a FRESH snapshot right BEFORE dispatching any gesture.
     * Checks BOTH target elementId AND geometric coordinate hit-testing (x, y) to prevent
     * raw-coordinate bypass attacks.
     */
    fun inspectAction(action: AgentAction, snapshot: ScreenSnapshot): SafetyVerdict {
        val candidates = LinkedHashSet<UiElement>()

        when (action) {
            is AgentAction.Click -> {
                snapshot.findElement(action.elementId)?.let { candidates.add(it) }
                if (action.x != null && action.y != null) {
                    candidates.addAll(snapshot.elementsAt(action.x, action.y, marginPx = 24))
                }
            }

            is AgentAction.LongPress -> {
                snapshot.findElement(action.elementId)?.let { candidates.add(it) }
                if (action.x != null && action.y != null) {
                    candidates.addAll(snapshot.elementsAt(action.x, action.y, marginPx = 24))
                }
            }

            is AgentAction.InputText -> {
                snapshot.findElement(action.elementId)?.let { candidates.add(it) }
                    ?: snapshot.elements.firstOrNull { it.editable }?.let { candidates.add(it) }
            }

            else -> Unit
        }

        for (target in candidates) {
            if (target.isPassword) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PASSWORD_FIELD,
                    reason = "拦截到对密码框 [#${target.id}] 的操作请求，已暂停等待你手动输入。",
                    matchedSignals = listOf("action_target_password:${target.id}")
                )
            }

            val labelLower = "${target.text} ${target.contentDesc} ${target.resourceId} ${target.className}".lowercase()
            val payHit = PAYMENT_AND_AUTH_KEYWORDS.firstOrNull { labelLower.contains(it) }
            if (payHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PAYMENT_OR_AUTH,
                    reason = "拦截到模型尝试点击支付/下单按钮「${target.label}」（含坐标反查），请你亲自确认。",
                    matchedSignals = listOf("action_target_payment:$payHit")
                )
            }

            val captchaHit = CAPTCHA_KEYWORDS.firstOrNull { labelLower.contains(it) }
            if (captchaHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.CAPTCHA_CHALLENGE,
                    reason = "拦截到模型尝试操作验证控件「${target.label}」，请你手动完成验证。",
                    matchedSignals = listOf("action_target_captcha:$captchaHit")
                )
            }

            val destHit = DESTRUCTIVE_KEYWORDS.firstOrNull { labelLower.contains(it) }
            if (destHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.DESTRUCTIVE_ACTION,
                    reason = "拦截到模型尝试点击高风险按钮「${target.label}」，已暂停等待人工确认。",
                    matchedSignals = listOf("action_target_destructive:$destHit")
                )
            }
        }

        return SafetyVerdict.SAFE
    }

    private fun hasCustomNumericKeypad(elements: List<UiElement>): Boolean {
        val digitCells = elements
            .filter { it.clickable && it.text.trim().length == 1 && it.text.trim()[0] in '0'..'9' }
            .map { it.text.trim()[0] }
            .toSet()
        // If >= 8 of the 10 digits (0-9) appear as clickable cells on screen, check for security/keypad/delete context
        if (digitCells.size >= 8) {
            val allText = elements.joinToString(" ") { "${it.text} ${it.contentDesc} ${it.resourceId}" }.lowercase()
            val keyboardCues = listOf("密码", "安全", "键盘", "支付", "pin", "pwd", "pass", "keyboard", "verify", "验证", "删除")
            if (keyboardCues.any { allText.contains(it) }) {
                return true
            }
        }
        return false
    }
}
