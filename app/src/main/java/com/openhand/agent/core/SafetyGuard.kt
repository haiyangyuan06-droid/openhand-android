package com.openhand.agent.core

/**
 * Dual-stage fail-closed local safety guard (v1.0.2).
 *
 * Improvements over v1.0.1:
 * - Word-boundary matching for ASCII keywords (prevents "Hotpot" matching "otp").
 * - Eliminates high-noise Chinese false positives ("待付款", "淘口令", calculator keypads).
 * - Checks ALL fullTreeSensitiveSignals regardless of order (fixes non-strict shadowing bug).
 * - Decouples whole-WeChat lock (protectWeChatCompletely) from strictSafetyMode while keeping
 *   WeChat Pay / Wallet / Transfer / RedPacket ALWAYS blocked.
 * - Stage-2 validates full-tree sensitive bounds beyond 60 nodes, rejects nonexistent elementIds,
 *   and blocks blank-area raw coordinate clicks in strict mode.
 * - Complete PII redaction covering +86/spaced mobile numbers, grouped 16–19 digit bank cards,
 *   Chinese landlines, and 18-digit ID cards (reused for both prompts and screenshot masking).
 */
object SafetyGuard {

    internal val CAPTCHA_KEYWORDS = listOf(
        "验证码", "图形验证码", "滑动验证", "滑块验证", "拼图验证", "安全验证", "人机验证",
        "拖动滑块", "按住滑块", "点选验证", "行为验证", "短信验证码", "动态码", "动态口令",
        "安全口令", "校验码", "captcha", "recaptcha", "hcaptcha", "turnstile", "geetest",
        "yidun", "tcaptcha", "baxia", "nc_wrapper", "aliyun_captcha",
        "otp", "2fa", "totp", "verify you are human", "i am not a robot",
        "slide to verify", "security verification"
    )

    internal val PASSWORD_KEYWORDS = listOf(
        "输入密码", "登录密码", "支付密码", "交易密码", "取款密码", "手势密码",
        "手势解锁", "解锁图案", "图案密码", "修改密码", "重置密码", "设置密码", "验证密码",
        "钱包密码", "资金密码", "二级密码", "口令密码",
        "锁屏密码", "pin码", "原密码", "新密码", "确认密码", "银行卡密码", "安全键盘",
        "支付口令", "enter password", "payment password", "passcode", "unlock pin",
        "enter pin", "input pin", "security pin", "gesture password"
    )

    /** Bare cues checked ONLY on editable/input nodes so non-editable text like '忘记密码' or 'Spine clinic' won't false-positive. */
    private val EDITABLE_BARE_PASSWORD_CUES = listOf("密码", "口令", "pin", "pwd", "password", "passcode")
    private val EDITABLE_PASSWORD_ALLOW_EXCEPTIONS = listOf("淘口令")
    private val EDITABLE_BARE_PASSWORD_REGEX: Map<String, Regex> =
        EDITABLE_BARE_PASSWORD_CUES
            .filter { kw -> kw.all { it.code < 128 } }
            .associateWith { kw -> Regex("(?<![a-z0-9])${Regex.escape(kw)}(?![a-z0-9])", RegexOption.IGNORE_CASE) }

    internal val PAYMENT_AND_AUTH_KEYWORDS = listOf(
        "确认支付", "立即支付", "去支付", "去付款", "立即付款", "确认付款",
        "向商家付款", "扫码付款", "付款码", "微信转账", "微信红包", "发红包",
        "提交订单", "确认下单", "一键购买", "免密支付", "免密", "指纹支付", "面容支付", "刷脸支付",
        "确认转账", "立即转账", "银行卡转账", "付款方式", "收银台", "指纹验证", "面容id", "人脸识别",
        "实名认证", "生物识别",
        "confirm payment", "pay now", "buy now", "one-click buy", "checkout",
        "confirm transfer", "biometric", "face id", "touch id"
    )

    internal val DESTRUCTIVE_KEYWORDS = listOf(
        "恢复出厂设置", "恢复出厂", "清除所有数据", "清空所有数据", "格式化",
        "注销账号", "永久注销", "彻底删除", "永久删除", "确认卸载",
        "factory reset", "erase all data", "delete account", "permanently delete"
    )

    /** Precompiled whole-word regexes for ASCII keywords so e.g. 'Hotpot' never triggers 'otp'. */
    private val ASCII_KEYWORD_REGEX: Map<String, Regex> =
        (CAPTCHA_KEYWORDS + PASSWORD_KEYWORDS + PAYMENT_AND_AUTH_KEYWORDS + DESTRUCTIVE_KEYWORDS)
            .filter { kw -> kw.all { it.code < 128 } }
            .distinct()
            .associateWith { kw ->
                Regex("(?<![a-z0-9])${Regex.escape(kw)}(?![a-z0-9])", RegexOption.IGNORE_CASE)
            }

    /** Always-protected financial, payment, lockscreen, and password manager apps (15 banks / 16 bank packages + payment & vaults). */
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
        "com.yitong.mbank.psbc", // 邮储银行
        "cn.com.spdb.mobilebank.per", // 浦发银行
        "com.cib.cibmb", // 兴业银行
        "com.cebbank.mobile.cemb", // 光大银行
        "com.cmbc.cn.mbank", // 民生银行
        "com.cmbc.newmbank", // 民生银行新版
        "com.cgbchina.xpt", // 广发银行
        "com.ecitic.bank.mobile", // 中信银行
        "com.hxb.mobile", // 华夏银行
        "com.pingan.paces.ccms", // 平安口袋银行
        "com.x8bit.bitwarden", // Bitwarden
        "com.onepassword.android", // 1Password
        "com.agilebits.onepassword", // 1Password legacy
        "com.kunzisoft.keepass", // KeePassDX
        "com.android.systemui.keyguard",
        "com.google.android.gms.auth.cryptauth"
    )

    private val PROTECTED_APP_NAME_HINTS = listOf(
        "支付宝", "alipay", "paypal", "云闪付", "京东金融",
        "bitwarden", "1password", "keepass",
        "工商银行", "建设银行", "招商银行", "交通银行", "中国银行",
        "农业银行", "邮储银行", "浦发银行", "兴业银行", "光大银行",
        "民生银行", "广发银行", "中信银行", "华夏银行", "平安口袋银行", "平安银行"
    )

    /** Exact dot-delimited package segments for non-financial utility apps (calculator/dialer/clock). */
    private val NON_SECURITY_KEYPAD_SEGMENTS = setOf(
        "calculator", "calculator2", "dialer", "contacts", "telecom", "incallui", "deskclock", "clock", "alarm", "alarmclock"
    )
    private val FINANCIAL_SEGMENT_BLOCKLIST = listOf("pay", "wallet", "bank", "finance", "cashier")

    /** WeChat payment / wallet / transfer activities are ALWAYS blocked regardless of settings. */
    private val WECHAT_PAYMENT_ACTIVITY_HINTS = listOf(
        "wallet", "remittance", "mall", "luckymoney", "offline", "collect", "pay", "honey_pay", "pwd"
    )

    private val PROTECTED_ACTIVITY_HINTS = listOf(
        "cashier", "payactivity", "payment", "password", "lockscreen",
        "keyguard", "biometric", "captcha", "verifycode", "smscode", "geetest", "tcaptcha"
    )

    internal val SECURITY_KEYPAD_CUES = listOf(
        "密码", "安全键盘", "安全输入", "支付", "pin", "pwd", "passcode", "secure", "verify", "验证", "锁屏"
    )

    // Order matters: bank card (16-19 digits, continuous or grouped) and 18-digit ID card run before shorter phone/landline patterns
    private val ID_CARD_REGEX = Regex("(?<!\\d)(\\d{4})[\\s-]?\\d{2}[\\s-]?\\d{8}[\\s-]?([\\dXx]{4})(?!\\d)")
    private val BANK_CARD_REGEX = Regex("(?<!\\d)(\\d{4})(?:[\\s-]?\\d{4}){2,3}(?:[\\s-]?\\d{0,3})([\\d]{4})(?!\\d)")
    private val BANK_CARD_CONTIGUOUS_REGEX = Regex("(?<!\\d)(\\d{4})\\d{8,11}(\\d{4})(?!\\d)")
    private val PHONE_REGEX = Regex("(?<!\\d)(?:\\+?86[\\s-]?)?(1[3-9]\\d)[\\s-]?(\\d{4})[\\s-]?(\\d{4})(?!\\d)")
    private val LANDLINE_REGEX = Regex("(?<!\\d)(\\(?0\\d{2,3}\\)?[\\s-]?)(\\d{3,4})(\\d{4})(?!\\d)")

    /** True if text matches a sensitive keyword using word boundaries for ASCII and exact substring for CJK. */
    internal fun matchesKeyword(corpusLower: String, keyword: String): Boolean {
        val regex = ASCII_KEYWORD_REGEX[keyword]
        return if (regex != null) {
            regex.containsMatchIn(corpusLower)
        } else {
            corpusLower.contains(keyword)
        }
    }

    /** True when an editable/input field carries bare password cues like '密码'/'PIN'/'pwd' (ignoring '淘口令'). */
    internal fun isEditablePasswordNode(editable: Boolean, probeRaw: String): Boolean {
        if (!editable) return false
        var normalized = probeRaw.lowercase()
        if (normalized.isBlank()) return false
        for (allow in EDITABLE_PASSWORD_ALLOW_EXCEPTIONS) {
            normalized = normalized.replace(allow, "")
        }
        return EDITABLE_BARE_PASSWORD_CUES.any { cue ->
            val rx = EDITABLE_BARE_PASSWORD_REGEX[cue]
            if (rx != null) rx.containsMatchIn(normalized) else normalized.contains(cue)
        }
    }

    /** Check whether launching a given package/app name is blocked as a protected financial or vault app. */
    fun isProtectedAppLaunch(
        packageName: String,
        appName: String = "",
        protectWeChatCompletely: Boolean = false
    ): SafetyVerdict {
        val pkgLow = packageName.trim().lowercase()
        val nameLow = appName.trim().lowercase()

        if (pkgLow.isNotBlank()) {
            val matchedPkg = ALWAYS_PROTECTED_PACKAGES.firstOrNull { pkgLow.startsWith(it.lowercase()) }
            if (matchedPkg != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "拦截到启动受保护金融/密码管理应用（$matchedPkg），请由你本人手动打开操作。",
                    matchedSignals = listOf("open_app:$matchedPkg")
                )
            }
            if (protectWeChatCompletely && pkgLow == "com.tencent.mm") {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "你已开启「整包保护微信」，已拦截自动启动微信。",
                    matchedSignals = listOf("open_app:com.tencent.mm")
                )
            }
        }

        if (nameLow.isNotBlank()) {
            val matchedName = PROTECTED_APP_NAME_HINTS.firstOrNull { nameLow.contains(it) }
            if (matchedName != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "拦截到启动受保护金融/密码管理应用（$appName），请由你本人手动打开操作。",
                    matchedSignals = listOf("open_app_name:$matchedName")
                )
            }
            if (protectWeChatCompletely && (nameLow.contains("微信") || nameLow.contains("wechat"))) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "你已开启「整包保护微信」，已拦截自动启动微信。",
                    matchedSignals = listOf("open_app_name:wechat")
                )
            }
        }
        return SafetyVerdict.SAFE
    }

    /** Classify a single node's probe text for full-tree scanning (shared logic with Stage-1/Stage-2). */
    fun classifyNodeSignals(probeRaw: String, editable: Boolean = false): List<Pair<SafetyCategory, String>> {
        val probe = probeRaw.lowercase()
        if (probe.isBlank()) return emptyList()
        val hits = mutableListOf<Pair<SafetyCategory, String>>()
        CAPTCHA_KEYWORDS.firstOrNull { matchesKeyword(probe, it) }?.let {
            hits.add(SafetyCategory.CAPTCHA_CHALLENGE to "captcha:$it")
        }
        val pwdHit = PASSWORD_KEYWORDS.firstOrNull { matchesKeyword(probe, it) }
        if (pwdHit != null) {
            hits.add(SafetyCategory.PASSWORD_FIELD to "password:$pwdHit")
        } else if (isEditablePasswordNode(editable, probe)) {
            hits.add(SafetyCategory.PASSWORD_FIELD to "password:editable_cue")
        }
        PAYMENT_AND_AUTH_KEYWORDS.firstOrNull { matchesKeyword(probe, it) }?.let {
            hits.add(SafetyCategory.PAYMENT_OR_AUTH to "payment:$it")
        }
        DESTRUCTIVE_KEYWORDS.firstOrNull { matchesKeyword(probe, it) }?.let {
            hits.add(SafetyCategory.DESTRUCTIVE_ACTION to "destructive:$it")
        }
        return hits
    }

    /** True only when package has an exact utility segment (e.g. calculator/clock/dialer) and NO financial segment. */
    fun isNonSecurityKeypadPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase()
        if (pkg.isBlank()) return false
        val segments = pkg.split('.').filter { it.isNotBlank() }
        if (segments.any { seg -> FINANCIAL_SEGMENT_BLOCKLIST.any { seg.contains(it) } }) return false
        return segments.any { it in NON_SECURITY_KEYPAD_SEGMENTS }
    }

    /** True if text contains mobile numbers, landlines, ID cards, or bank card numbers (used for image masking). */
    fun containsSensitivePii(input: String): Boolean {
        if (input.length < 10) return false
        return ID_CARD_REGEX.containsMatchIn(input) ||
            BANK_CARD_REGEX.containsMatchIn(input) ||
            BANK_CARD_CONTIGUOUS_REGEX.containsMatchIn(input) ||
            PHONE_REGEX.containsMatchIn(input) ||
            LANDLINE_REGEX.containsMatchIn(input)
    }

    /**
     * Redact sensitive PII (mobile numbers including +86/spaced, Chinese landlines,
     * 18-digit ID cards, and continuous or space/hyphen-grouped 16–19 digit bank cards).
     */
    fun redactSensitiveText(input: String): String {
        var out = ID_CARD_REGEX.replace(input, "$1**********$2")
        out = BANK_CARD_REGEX.replace(out, "$1********$2")
        out = BANK_CARD_CONTIGUOUS_REGEX.replace(out, "$1********$2")
        out = PHONE_REGEX.replace(out, "$1****$3")
        out = LANDLINE_REGEX.replace(out, "$1****$3")
        return out
    }

    /**
     * Stage 1: Inspect the captured screen BEFORE sending anything to the LLM.
     */
    fun inspectScreen(
        snapshot: ScreenSnapshot,
        strictMode: Boolean = true,
        protectWeChatCompletely: Boolean = false
    ): SafetyVerdict {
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

        // 3. Untruncated full accessibility tree signals (checks EVERY signal regardless of list order!)
        if (snapshot.fullTreeSensitiveSignals.isNotEmpty()) {
            var destructiveSignal: String? = null
            for (sig in snapshot.fullTreeSensitiveSignals) {
                val cat = when {
                    sig.startsWith("password:") -> SafetyCategory.PASSWORD_FIELD
                    sig.startsWith("captcha:") -> SafetyCategory.CAPTCHA_CHALLENGE
                    sig.startsWith("payment:") -> SafetyCategory.PAYMENT_OR_AUTH
                    else -> SafetyCategory.DESTRUCTIVE_ACTION
                }
                if (cat != SafetyCategory.DESTRUCTIVE_ACTION) {
                    return SafetyVerdict(
                        blocked = true,
                        category = cat,
                        reason = "全屏深层控件扫描发现敏感元素（$sig），已拦截暂停交由你本人处理。",
                        matchedSignals = snapshot.fullTreeSensitiveSignals
                    )
                } else if (destructiveSignal == null) {
                    destructiveSignal = sig
                }
            }
            if (strictMode && destructiveSignal != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.DESTRUCTIVE_ACTION,
                    reason = "全屏深层控件扫描发现高风险操作（$destructiveSignal），已暂停等待你人工确认。",
                    matchedSignals = snapshot.fullTreeSensitiveSignals
                )
            }
        }

        // 4. Explicit Android password input node OR editable field carrying bare password cues ('密码'/'PIN'/'pwd')
        val passwordNodes = snapshot.elements.filter {
            it.isPassword || isEditablePasswordNode(it.editable, "${it.text} ${it.contentDesc} ${it.resourceId}")
        }
        if (passwordNodes.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "检测到密码输入框，为保护隐私不会上传截图也不会自动填写，请你手动输入后点击「继续」。",
                matchedSignals = passwordNodes.map {
                    if (it.isPassword) "isPassword:${it.resourceId.ifBlank { it.id }}"
                    else "editablePwdCue:${it.resourceId.ifBlank { it.id }}"
                }
            )
        }

        // 5. Protected financial / password manager packages + granular WeChat protection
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
            if (protectWeChatCompletely) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "你已开启「整包保护微信」选项，当前微信页面已暂停交由你手动操作。",
                    matchedSignals = listOf("com.tencent.mm:full_lock")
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

        // 7. Custom drawn 0-9 numeric payment / PIN keypad heuristic (excludes exact utility packages; covers 400-node scan)
        if (!isNonSecurityKeypadPackage(snapshot.packageName) &&
            (snapshot.fullTreeHasCustomKeypad || hasCustomNumericKeypad(snapshot.elements))
        ) {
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
        val captchaHits = CAPTCHA_KEYWORDS.filter { matchesKeyword(combinedText, it) }
        if (captchaHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.CAPTCHA_CHALLENGE,
                reason = "检测到验证码或人机验证（${captchaHits.first()}），OpenHand 不破解验证码，请你手动完成后点击「继续」。",
                matchedSignals = captchaHits
            )
        }

        // 9. Password wording
        val passwordHits = PASSWORD_KEYWORDS.filter { matchesKeyword(combinedText, it) }
        if (passwordHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "页面包含密码输入提示（${passwordHits.first()}），已停止向模型发送画面，请你手动完成。",
                matchedSignals = passwordHits
            )
        }

        // 10. Payment / biometric / transfer confirmation
        val paymentHits = PAYMENT_AND_AUTH_KEYWORDS.filter { matchesKeyword(combinedText, it) }
        if (paymentHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PAYMENT_OR_AUTH,
                reason = "检测到支付、下单付款或生物认证环节（${paymentHits.first()}），必须由你本人确认操作。",
                matchedSignals = paymentHits
            )
        }

        // 11. Truncated tree fails closed in strict mode OR whenever a screenshot would be uploaded
        if (snapshot.treeScanTruncated && (strictMode || !snapshot.screenshotBase64.isNullOrBlank())) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.TREE_TRUNCATED,
                reason = "当前页面控件层级或节点数超出 400 节点安全扫描上限，无法确认未扫描区域是否含敏感元素，已按安全策略暂停。",
                matchedSignals = listOf("TREE_SCAN_TRUNCATED")
            )
        }

        // 12. Strict mode additional protections
        if (strictMode) {
            val destructiveHits = DESTRUCTIVE_KEYWORDS.filter { matchesKeyword(combinedText, it) }
            if (destructiveHits.isNotEmpty()) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.DESTRUCTIVE_ACTION,
                    reason = "检测到高风险不可逆操作（${destructiveHits.first()}），已暂停等待你人工确认。",
                    matchedSignals = destructiveHits
                )
            }

            // Opaque WebView / Canvas with <= 1 readable text label (local text guard is blind)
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
     * Stage 2: Secondary validation on a FRESH snapshot right BEFORE dispatching any action.
     * - Blocks OpenApp targeting protected financial / vault apps (and WeChat when full lock enabled).
     * - Validates explicit elementId (rejects nonexistent IDs fail-closed).
     * - Checks PASSWORD_KEYWORDS & editable password cues on action targets (especially InputText).
     * - Performs geometric hit-testing against BOTH prompt elements AND full-tree 400-node sensitive bounds.
     * - In strict mode, blocks raw-coordinate clicks targeting blank/unmapped canvas areas and unmapped InputText.
     */
    fun inspectAction(
        action: AgentAction,
        snapshot: ScreenSnapshot,
        strictMode: Boolean = true,
        protectWeChatCompletely: Boolean = false
    ): SafetyVerdict {
        val candidates = LinkedHashSet<UiElement>()
        var rawCoordX: Int? = null
        var rawCoordY: Int? = null
        val requestedId: Int?

        when (action) {
            is AgentAction.OpenApp -> {
                return isProtectedAppLaunch(
                    packageName = action.packageName,
                    appName = action.appName,
                    protectWeChatCompletely = protectWeChatCompletely
                )
            }

            is AgentAction.Click -> {
                requestedId = action.elementId
                rawCoordX = action.x
                rawCoordY = action.y
            }

            is AgentAction.LongPress -> {
                requestedId = action.elementId
                rawCoordX = action.x
                rawCoordY = action.y
            }

            is AgentAction.InputText -> {
                requestedId = action.elementId
                if (requestedId != null) {
                    val found = snapshot.findElement(requestedId)
                        ?: return SafetyVerdict(
                            blocked = true,
                            category = SafetyCategory.UNKNOWN_TARGET,
                            reason = "模型请求输入的控件编号 [#$requestedId] 不存在于当前屏幕，按默认安全策略拦截暂停。",
                            matchedSignals = listOf("unknown_element_id:$requestedId")
                        )
                    candidates.add(found)
                } else {
                    snapshot.elements.firstOrNull { it.editable }?.let { candidates.add(it) }
                    if (candidates.isEmpty() && strictMode) {
                        return SafetyVerdict(
                            blocked = true,
                            category = SafetyCategory.UNKNOWN_TARGET,
                            reason = "严格模式下拦截了未指定目标控件且无法匹配可见输入框的输入操作，请手动确认。",
                            matchedSignals = listOf("unmapped_input_target")
                        )
                    }
                }
            }

            else -> return SafetyVerdict.SAFE
        }

        if (action is AgentAction.Click || action is AgentAction.LongPress) {
            if (requestedId != null) {
                val found = snapshot.findElement(requestedId)
                    ?: return SafetyVerdict(
                        blocked = true,
                        category = SafetyCategory.UNKNOWN_TARGET,
                        reason = "模型请求的控件编号 [#$requestedId] 不存在于当前屏幕，按默认安全策略拦截暂停。",
                        matchedSignals = listOf("unknown_element_id:$requestedId")
                    )
                candidates.add(found)
            }

            if (rawCoordX != null && rawCoordY != null) {
                // Check full-tree 400-node sensitive bounding boxes first (defeats >60-node coordinate bypass!)
                val deepHits = snapshot.sensitiveRegionsAt(rawCoordX, rawCoordY, marginPx = 24)
                val blockingDeep = deepHits.firstOrNull { it.category != SafetyCategory.DESTRUCTIVE_ACTION }
                    ?: deepHits.firstOrNull()
                if (blockingDeep != null) {
                    return SafetyVerdict(
                        blocked = true,
                        category = blockingDeep.category,
                        reason = "坐标 ($rawCoordX,$rawCoordY) 命中全树扫描敏感区域「${blockingDeep.label}」，已拦截暂停。",
                        matchedSignals = listOf("deep_coord_hit:${blockingDeep.label}")
                    )
                }
                candidates.addAll(snapshot.elementsAt(rawCoordX, rawCoordY, marginPx = 24))
            }

            // Fail-closed in strict mode when a raw coordinate click lands on an unmapped/blank region (e.g. WebView canvas button)
            if (requestedId == null && candidates.isEmpty() && strictMode) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.UNKNOWN_TARGET,
                    reason = "严格模式下拦截了对无控件信息空白/自绘区域的裸坐标点击 ($rawCoordX,$rawCoordY)，请手动确认操作。",
                    matchedSignals = listOf("unmapped_raw_coord:$rawCoordX,$rawCoordY")
                )
            }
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
            val pwdHit = PASSWORD_KEYWORDS.firstOrNull { matchesKeyword(labelLower, it) }
            if (pwdHit != null || isEditablePasswordNode(target.editable || action is AgentAction.InputText, labelLower)) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PASSWORD_FIELD,
                    reason = "拦截到对疑似密码/PIN 输入控件「${target.label}」的操作请求，已暂停等待你手动输入。",
                    matchedSignals = listOf("action_target_password_kw:${pwdHit ?: "editable_cue"}")
                )
            }

            val payHit = PAYMENT_AND_AUTH_KEYWORDS.firstOrNull { matchesKeyword(labelLower, it) }
            if (payHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PAYMENT_OR_AUTH,
                    reason = "拦截到模型尝试点击支付/下单按钮「${target.label}」（含坐标反查），请你亲自确认。",
                    matchedSignals = listOf("action_target_payment:$payHit")
                )
            }

            val captchaHit = CAPTCHA_KEYWORDS.firstOrNull { matchesKeyword(labelLower, it) }
            if (captchaHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.CAPTCHA_CHALLENGE,
                    reason = "拦截到模型尝试操作验证控件「${target.label}」，请你手动完成验证。",
                    matchedSignals = listOf("action_target_captcha:$captchaHit")
                )
            }

            val destHit = DESTRUCTIVE_KEYWORDS.firstOrNull { matchesKeyword(labelLower, it) }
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
        // Require >= 8 of 0-9 clickable cells AND genuine security/password keypad context (not plain "删除")
        if (digitCells.size >= 8) {
            val allText = elements.joinToString(" ") { "${it.text} ${it.contentDesc} ${it.resourceId}" }.lowercase()
            if (SECURITY_KEYPAD_CUES.any { matchesKeyword(allText, it) }) {
                return true
            }
        }
        return false
    }
}
