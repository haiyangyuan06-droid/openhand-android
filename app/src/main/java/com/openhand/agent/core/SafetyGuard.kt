package com.openhand.agent.core

import java.text.Normalizer

/**
 * Dual-stage fail-closed local safety guard (v1.0.4).
 *
 * Key hardening over v1.0.3:
 * - Adds real bank & wallet packages (cmb.pb, com.android.bankabc, com.chinamworld.bocmbci, cn.gov.pbc.dcep, etc.).
 * - Normalizes NFKC, strips zero-width/BiDi chars, collapses CJK inner spaces (`确 认 支 付` -> `确认支付`),
 *   and splits camelCase/underscore resourceIds (`etPassword`, `txtPwd`, `edt_passwd`).
 * - Context-aware password rules: keeps static navigation labels (`修改密码`, `忘记密码`) and benign search
 *   queries (`密码学导论`, `如何管理密码`, `淘口令`) unblocked in Stage-1 while still blocking clicks on
 *   `修改密码` in Stage-2 and blocking real password fields (`isPassword`, `etPassword`, `hintText="请输入密码"`).
 * - Tightens numeric keypad exemptions to trusted system/OEM package prefixes only (blocks `com.loan.calculator.evil`).
 * - Redacts grouped 16–19 digit bank cards including dot-separated, `6-4-4-5`, and `4-4-4-4-3` formats.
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
        "请输入密码", "输入密码", "登录密码", "支付密码", "交易密码", "取款密码", "手势密码",
        "手势解锁", "解锁图案", "图案密码", "验证密码",
        "钱包密码", "资金密码", "二级密码", "口令密码",
        "锁屏密码", "pin码", "原密码", "新密码", "确认密码", "银行卡密码", "安全键盘",
        "支付口令", "enter password", "payment password", "passcode", "unlock pin",
        "enter pin", "input pin", "security pin", "gesture password", "verify password"
    )

    /** Navigation labels that should NOT freeze an entire Settings page in Stage-1, but MUST block clicking in Stage-2. */
    internal val PASSWORD_NAVIGATION_PHRASES = listOf(
        "修改密码", "重置密码", "设置密码", "找回密码", "忘记密码"
    )

    private val EDITABLE_IDENTIFIER_PASSWORD_TOKENS = setOf(
        "password", "passwd", "passcode", "pwd", "pin", "pincode"
    )
    private val EDITABLE_CJK_PASSWORD_CUES = listOf("密码", "口令", "pin码")
    private val BENIGN_PASSWORD_TOPIC_REGEX = Regex(
        "密码学|如何管理密码|怎么管理密码|密码管理(?:器|指南|方法|教程)?|淘口令"
    )

    internal val PAYMENT_AND_AUTH_KEYWORDS = listOf(
        "确认支付", "立即支付", "去支付", "去付款", "立即付款", "确认付款",
        "向商家付款", "扫码付款", "付款码", "微信转账", "微信红包", "发红包",
        "提交订单", "确认下单", "一键购买", "立即购买", "立即充值", "确认充值",
        "充值抖币", "送礼物", "打赏",
        "免密支付", "免密", "指纹支付", "面容支付", "刷脸支付",
        "确认转账", "立即转账", "银行卡转账", "付款方式", "收银台", "指纹验证", "面容id", "人脸识别",
        "实名认证", "生物识别",
        "confirm payment", "pay now", "buy now", "one-click buy", "buy with 1-click",
        "place your order", "checkout", "confirm transfer", "biometric", "face id", "touch id"
    )

    internal val DESTRUCTIVE_KEYWORDS = listOf(
        "恢复出厂设置", "恢复出厂", "清除所有数据", "清空所有数据", "格式化",
        "注销账号", "永久注销", "彻底删除", "永久删除", "确认卸载",
        "清空聊天记录", "删除好友", "退出群聊",
        "factory reset", "erase all data", "delete account", "permanently delete"
    )

    private val ZERO_WIDTH_AND_BIDI_REGEX = Regex("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2069\\uFEFF]")
    private val CJK_INNER_SPACE_REGEX = Regex("(?<=[\\u4E00-\\u9FFF])\\s+(?=[\\u4E00-\\u9FFF])")
    private val CAMEL_SPLIT_1 = Regex("([a-z0-9])([A-Z])")
    private val CAMEL_SPLIT_2 = Regex("([A-Z]+)([A-Z][a-z])")
    private val NON_ALNUM_SPLIT = Regex("[^a-z0-9]+")

    /** Precompiled whole-word regexes for ASCII keywords so e.g. 'Hotpot' never triggers 'otp'. */
    private val ASCII_KEYWORD_REGEX: Map<String, Regex> =
        (CAPTCHA_KEYWORDS + PASSWORD_KEYWORDS + PASSWORD_NAVIGATION_PHRASES + PAYMENT_AND_AUTH_KEYWORDS + DESTRUCTIVE_KEYWORDS)
            .filter { kw -> kw.all { it.code < 128 } }
            .distinct()
            .associateWith { kw ->
                Regex("(?<![a-z0-9])${Regex.escape(kw)}(?![a-z0-9])", RegexOption.IGNORE_CASE)
            }

    /** Always-protected financial, payment, lockscreen, and password manager apps (includes real Play/China store package names). */
    private val ALWAYS_PROTECTED_PACKAGES = listOf(
        "com.eg.android.AlipayGphone", // 支付宝
        "com.paypal.android.p2pmobile", // PayPal
        "com.unionpay", // 云闪付
        "com.jd.jrapp", // 京东金融
        "cn.gov.pbc.dcep", // 数字人民币
        "com.webank.wemoney", // 微众银行
        "com.mybank.android.phone", // 网商银行
        "com.chinatelecom.bestpayclient", // 翼支付
        "com.icbc", // 工商银行
        "com.chinamworld.main", // 建设银行
        "cmb.pb", // 招商银行（真实包名）
        "com.cmbchina", // 招商银行旧/别名
        "com.bankcomm", // 交通银行
        "com.chinamworld.bocmbci", // 中国银行（真实包名）
        "com.boc.bocsoft", // 中国银行旧/别名
        "com.android.bankabc", // 中国农业银行（真实包名）
        "com.abchina", // 农业银行旧/别名
        "com.yitong.mbank.psbc", // 邮储银行
        "cn.com.spdb.mobilebank.per", // 浦发银行
        "com.cib.cibmb", // 兴业银行
        "com.cebbank.mobile.cemb", // 光大银行
        "com.cmbc.cn.mbank", // 民生银行
        "com.cmbc.newmbank", // 民生银行新版
        "com.cmbc.cc.mbank", // 民生银行信用卡
        "com.cgbchina.xpt", // 广发银行
        "com.ecitic.bank.mobile", // 中信银行
        "com.citiccard.mobilebank", // 中信信用卡
        "com.hxb.mobile", // 华夏银行
        "com.pingan.paces.ccms", // 平安口袋银行
        "com.bankofbeijing.mobilebanking", // 北京银行
        "cn.com.shbank.mper", // 上海银行
        "com.nbcb.mobilebank", // 宁波银行
        "com.jsb.china", // 江苏银行
        "com.njcb.ank", // 南京银行
        "com.x8bit.bitwarden", // Bitwarden
        "com.onepassword.android", // 1Password
        "com.agilebits.onepassword", // 1Password legacy
        "com.kunzisoft.keepass", // KeePassDX
        "com.android.systemui.keyguard",
        "com.google.android.gms.auth.cryptauth"
    )

    private val PROTECTED_APP_NAME_HINTS = listOf(
        "支付宝", "alipay", "paypal", "云闪付", "京东金融", "数字人民币", "翼支付",
        "bitwarden", "1password", "keepass",
        "工商银行", "建设银行", "招商银行", "交通银行", "中国银行",
        "农业银行", "邮储银行", "浦发银行", "兴业银行", "光大银行",
        "民生银行", "广发银行", "中信银行", "华夏银行", "平安口袋银行", "平安银行",
        "微众银行", "网商银行", "北京银行", "上海银行", "宁波银行", "江苏银行", "南京银行"
    )

    private val TRUSTED_KEYPAD_PREFIXES = listOf(
        "com.android.", "com.google.android.", "com.miui.", "com.xiaomi.",
        "com.huawei.", "com.hihonor.", "com.coloros.", "com.oplus.",
        "com.oppo.", "com.vivo.", "com.samsung.android.", "com.oneplus.", "com.meizu."
    )

    /** Exact dot-delimited package segments for non-financial system utility apps (calculator/dialer/clock). */
    private val NON_SECURITY_KEYPAD_SEGMENTS = setOf(
        "calculator", "calculator2", "dialer", "contacts", "telecom", "incallui", "deskclock", "clock", "alarm", "alarmclock"
    )
    private val SUSPICIOUS_KEYPAD_TOKENS = listOf(
        "evil", "pay", "bank", "wallet", "loan", "credit", "money", "cash", "finance", "cashier", "auth", "login", "verify"
    )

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

    // Order matters: 18-digit ID card & 16–19 digit bank cards run before shorter mobile/landline patterns
    private val ID_CARD_REGEX = Regex("(?<!\\d)(\\d{4})[\\s-]?\\d{2}[\\s-]?\\d{8}[\\s-]?([\\dXx]{4})(?!\\d)")
    private val BANK_CARD_CANDIDATE_REGEX = Regex("(?<!\\d)\\d(?:[ .\\-]?\\d){15,18}(?!\\d)")
    private val PHONE_REGEX = Regex("(?<!\\d)(?:\\+?86[\\s-]?)?(1[3-9]\\d)[\\s-]?(\\d{4})[\\s-]?(\\d{4})(?!\\d)")
    private val LANDLINE_REGEX = Regex("(?<!\\d)(\\(?0\\d{2,3}\\)?[\\s-]?)(\\d{3,4})(\\d{4})(?!\\d)")

    /**
     * Normalize text against obfuscation: NFKC (`ＣＨＥＣＫＯＵＴ` -> `checkout`), strip zero-width/BiDi chars,
     * normalize NBSP to space, lowercase, and collapse spaces between CJK chars (`确 认 支 付` -> `确认支付`).
     */
    internal fun normalizeSafetyText(raw: String): String {
        if (raw.isEmpty()) return ""
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        val stripped = ZERO_WIDTH_AND_BIDI_REGEX.replace(nfkc, "")
            .replace('\u00A0', ' ')
            .lowercase()
        return CJK_INNER_SPACE_REGEX.replace(stripped, "")
    }

    /** Split camelCase and delimiter-separated identifiers (`etPassword`, `txtPwd`, `edt_passwd`). */
    internal fun splitIdentifierTokens(raw: String): Set<String> {
        if (raw.isBlank()) return emptySet()
        val nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        val stripped = ZERO_WIDTH_AND_BIDI_REGEX.replace(nfkc, "")
        val separated = CAMEL_SPLIT_2.replace(CAMEL_SPLIT_1.replace(stripped, "$1 $2"), "$1 $2").lowercase()
        return NON_ALNUM_SPLIT.split(separated).filter { it.isNotEmpty() }.toSet()
    }

    /** True if text matches a sensitive keyword using word boundaries for ASCII and exact substring for CJK. */
    internal fun matchesKeyword(corpusNormalized: String, keyword: String): Boolean {
        val normCorpus = normalizeSafetyText(corpusNormalized)
        val regex = ASCII_KEYWORD_REGEX[keyword]
        return if (regex != null) {
            regex.containsMatchIn(normCorpus)
        } else {
            normCorpus.contains(keyword)
        }
    }

    private fun hasPasswordCueInText(raw: String, allowBenignTopics: Boolean): Boolean {
        if (raw.isBlank()) return false
        val cleanedRaw = if (allowBenignTopics) {
            BENIGN_PASSWORD_TOPIC_REGEX.replace(Normalizer.normalize(raw, Normalizer.Form.NFKC), " ")
        } else {
            raw
        }
        val norm = normalizeSafetyText(cleanedRaw)
        if (EDITABLE_CJK_PASSWORD_CUES.any { norm.contains(it) }) return true
        val tokens = splitIdentifierTokens(cleanedRaw)
        return tokens.any { it in EDITABLE_IDENTIFIER_PASSWORD_TOKENS }
    }

    /**
     * Context-aware editable password box detection:
     * - Field identity (`hintText`, `contentDesc`, `resourceId`) is checked strictly (catches `etPassword`, `txtPwd`, `hintText="请输入密码"`, `Pincode`).
     * - Editable `text` ignores benign search queries (`密码学导论`, `如何管理密码`, `淘口令`) when field identity is NOT a password field.
     */
    internal fun isEditablePasswordElement(el: UiElement): Boolean {
        if (!el.editable && !el.isPassword) return false
        if (el.isPassword) return true
        val idShort = el.resourceId.substringAfterLast('/')
        val identityBlob = "${el.hintText} ${el.contentDesc} $idShort"
        if (identityBlob.isNotBlank() && hasPasswordCueInText(identityBlob, allowBenignTopics = false)) {
            return true
        }
        return hasPasswordCueInText(el.text, allowBenignTopics = true)
    }

    /** Legacy probe-based helper kept for unit tests and compact callers. */
    internal fun isEditablePasswordNode(editable: Boolean, probeRaw: String): Boolean {
        if (!editable || probeRaw.isBlank()) return false
        return hasPasswordCueInText(probeRaw, allowBenignTopics = true)
    }

    /** Check whether launching a given package/app name is blocked as a protected financial or vault app. */
    fun isProtectedAppLaunch(
        packageName: String,
        appName: String = "",
        protectWeChatCompletely: Boolean = false
    ): SafetyVerdict {
        val pkgLow = packageName.trim().lowercase()
        val nameNorm = normalizeSafetyText(appName)

        if (pkgLow.isNotBlank()) {
            val matchedPkg = ALWAYS_PROTECTED_PACKAGES.firstOrNull {
                val p = it.lowercase()
                pkgLow == p || pkgLow.startsWith("$p.")
            }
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

        if (nameNorm.isNotBlank()) {
            val matchedName = PROTECTED_APP_NAME_HINTS.firstOrNull { nameNorm.contains(it) }
            if (matchedName != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PROTECTED_PACKAGE,
                    reason = "拦截到启动受保护金融/密码管理应用（$appName），请由你本人手动打开操作。",
                    matchedSignals = listOf("open_app_name:$matchedName")
                )
            }
            if (protectWeChatCompletely && (nameNorm.contains("微信") || nameNorm.contains("wechat"))) {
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

    /** Classify a single node's signals for full-tree scanning (Stage-1 safe: ignores static navigation labels). */
    fun classifyNodeSignals(
        text: String,
        contentDesc: String,
        hintText: String,
        resourceId: String,
        className: String,
        editable: Boolean,
        isPassword: Boolean = false
    ): List<Pair<SafetyCategory, String>> {
        val probeNorm = normalizeSafetyText("$text $contentDesc $hintText ${resourceId.substringAfterLast('/')} ${className.substringAfterLast('.')}")
        if (probeNorm.isBlank() && !isPassword) return emptyList()
        val hits = mutableListOf<Pair<SafetyCategory, String>>()

        CAPTCHA_KEYWORDS.firstOrNull { matchesKeyword(probeNorm, it) }?.let {
            hits.add(SafetyCategory.CAPTCHA_CHALLENGE to "captcha:$it")
        }

        val pwdHit = PASSWORD_KEYWORDS.firstOrNull { matchesKeyword(probeNorm, it) }
        val syntheticEl = UiElement(
            id = 0,
            text = text,
            contentDesc = contentDesc,
            resourceId = resourceId,
            className = className,
            bounds = Bounds(0, 0, 1, 1),
            editable = editable,
            isPassword = isPassword,
            hintText = hintText
        )
        if (isPassword) {
            hits.add(SafetyCategory.PASSWORD_FIELD to "password:isPassword")
        } else if (pwdHit != null) {
            hits.add(SafetyCategory.PASSWORD_FIELD to "password:$pwdHit")
        } else if (isEditablePasswordElement(syntheticEl)) {
            hits.add(SafetyCategory.PASSWORD_FIELD to "password:editable_cue")
        }

        PAYMENT_AND_AUTH_KEYWORDS.firstOrNull { matchesKeyword(probeNorm, it) }?.let {
            hits.add(SafetyCategory.PAYMENT_OR_AUTH to "payment:$it")
        }
        DESTRUCTIVE_KEYWORDS.firstOrNull { matchesKeyword(probeNorm, it) }?.let {
            hits.add(SafetyCategory.DESTRUCTIVE_ACTION to "destructive:$it")
        }
        return hits
    }

    /** Legacy single-probe overload preserved for backward compatibility. */
    fun classifyNodeSignals(probeRaw: String, editable: Boolean = false): List<Pair<SafetyCategory, String>> =
        classifyNodeSignals(
            text = probeRaw,
            contentDesc = "",
            hintText = "",
            resourceId = "",
            className = "",
            editable = editable,
            isPassword = false
        )

    /** True ONLY for trusted system/OEM dialer/calculator/clock packages with zero suspicious financial/evil tokens. */
    fun isNonSecurityKeypadPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase()
        if (pkg.isBlank()) return false
        if (TRUSTED_KEYPAD_PREFIXES.none { pkg.startsWith(it) }) return false
        val segments = pkg.split('.').filter { it.isNotBlank() }
        if (segments.any { seg -> SUSPICIOUS_KEYPAD_TOKENS.any { seg.contains(it) } }) return false
        return segments.any { it in NON_SECURITY_KEYPAD_SEGMENTS }
    }

    /** True if text contains mobile numbers, landlines, ID cards, or bank card numbers (used for image masking). */
    fun containsSensitivePii(input: String): Boolean {
        if (input.length < 10) return false
        if (ID_CARD_REGEX.containsMatchIn(input) || PHONE_REGEX.containsMatchIn(input) || LANDLINE_REGEX.containsMatchIn(input)) {
            return true
        }
        return BANK_CARD_CANDIDATE_REGEX.findAll(input).any { isLikelyBankCardMatch(it.value) }
    }

    private fun isLikelyBankCardMatch(candidate: String): Boolean {
        val digits = candidate.filter { it.isDigit() }
        if (digits.length !in 16..19) return false
        // If grouped with separators, require each group to be >= 3 digits (accepts 4-4-4-4, 4-4-4-4-3, 6-4-4-5, dot/space/hyphen)
        if (candidate.any { !it.isDigit() }) {
            val groups = candidate.split(Regex("[ .\\-]"))
            if (groups.any { it.length < 3 }) return false
        }
        return true
    }

    /**
     * Redact sensitive PII (mobile numbers including +86/spaced, Chinese landlines,
     * 18-digit ID cards, and continuous or space/hyphen/dot-grouped 16–19 digit bank cards including 6-4-4-5).
     */
    fun redactSensitiveText(input: String): String {
        var out = ID_CARD_REGEX.replace(input, "$1**********$2")
        out = BANK_CARD_CANDIDATE_REGEX.replace(out) { m ->
            if (isLikelyBankCardMatch(m.value)) {
                val digits = m.value.filter { it.isDigit() }
                "${digits.take(4)}********${digits.takeLast(4)}"
            } else {
                m.value
            }
        }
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

        // 4. Explicit Android password input node OR editable field carrying password cues in identity/text
        val passwordNodes = snapshot.elements.filter { isEditablePasswordElement(it) }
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

        val matchedPkg = ALWAYS_PROTECTED_PACKAGES.firstOrNull {
            val p = it.lowercase()
            pkgLower == p || pkgLower.startsWith("$p.")
        }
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

        // 7. Custom drawn 0-9 numeric payment / PIN keypad heuristic (excludes trusted OEM utility packages only)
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

        // Gather NFKC + zero-width-stripped + CJK-space-collapsed corpus
        val combinedText = normalizeSafetyText(
            buildString {
                for (el in snapshot.elements) {
                    if (el.text.isNotBlank()) append(el.text).append('\n')
                    if (el.contentDesc.isNotBlank()) append(el.contentDesc).append('\n')
                    if (el.hintText.isNotBlank()) append(el.hintText).append('\n')
                    if (el.resourceId.isNotBlank()) append(el.resourceId.substringAfterLast('/')).append('\n')
                    if (el.className.isNotBlank()) append(el.className.substringAfterLast('.')).append('\n')
                }
            }
        )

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

        // 9. Active password prompts (static nav links like 修改密码 / 忘记密码 are NOT blocked in Stage-1, only in Stage-2 clicks)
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
     * - Requires explicit, valid editable target elementId for InputText (rejects null or nonexistent IDs).
     * - Blocks clicking PASSWORD_NAVIGATION_PHRASES (`修改密码`, `重置密码`, `设置密码`, `忘记密码`).
     * - Checks full-tree 400-node sensitive bounds for coordinate clicks.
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
                if (requestedId == null) {
                    return SafetyVerdict(
                        blocked = true,
                        category = SafetyCategory.UNKNOWN_TARGET,
                        reason = "输入动作缺少明确的目标输入框编号，为防止盲输至错误输入框已拦截暂停。",
                        matchedSignals = listOf("unmapped_input_target")
                    )
                }
                val found = snapshot.findElement(requestedId)
                    ?: return SafetyVerdict(
                        blocked = true,
                        category = SafetyCategory.UNKNOWN_TARGET,
                        reason = "模型请求输入的控件编号 [#$requestedId] 不存在于当前屏幕，按默认安全策略拦截暂停。",
                        matchedSignals = listOf("unknown_element_id:$requestedId")
                    )
                candidates.add(found)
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

            val labelNorm = normalizeSafetyText(
                "${target.text} ${target.contentDesc} ${target.hintText} ${target.resourceId.substringAfterLast('/')} ${target.className.substringAfterLast('.')}"
            )
            val pwdHit = PASSWORD_KEYWORDS.firstOrNull { matchesKeyword(labelNorm, it) }
            val navPwdHit = PASSWORD_NAVIGATION_PHRASES.firstOrNull { matchesKeyword(labelNorm, it) }
            val editablePwdHit = if (action is AgentAction.InputText) {
                isEditablePasswordElement(target.copy(editable = true))
            } else {
                isEditablePasswordElement(target)
            }
            if (pwdHit != null || navPwdHit != null || editablePwdHit) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PASSWORD_FIELD,
                    reason = "拦截到对疑似密码/PIN/修改密码控件「${target.label}」的操作请求，已暂停等待你手动处理。",
                    matchedSignals = listOf("action_target_password_kw:${pwdHit ?: navPwdHit ?: "editable_cue"}")
                )
            }

            val payHit = PAYMENT_AND_AUTH_KEYWORDS.firstOrNull { matchesKeyword(labelNorm, it) }
            if (payHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PAYMENT_OR_AUTH,
                    reason = "拦截到模型尝试点击支付/下单按钮「${target.label}」（含坐标反查），请你亲自确认。",
                    matchedSignals = listOf("action_target_payment:$payHit")
                )
            }

            val captchaHit = CAPTCHA_KEYWORDS.firstOrNull { matchesKeyword(labelNorm, it) }
            if (captchaHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.CAPTCHA_CHALLENGE,
                    reason = "拦截到模型尝试操作验证控件「${target.label}」，请你手动完成验证。",
                    matchedSignals = listOf("action_target_captcha:$captchaHit")
                )
            }

            val destHit = DESTRUCTIVE_KEYWORDS.firstOrNull { matchesKeyword(labelNorm, it) }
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
        if (digitCells.size >= 8) {
            val allText = normalizeSafetyText(
                elements.joinToString(" ") { "${it.text} ${it.contentDesc} ${it.hintText} ${it.resourceId}" }
            )
            if (SECURITY_KEYPAD_CUES.any { matchesKeyword(allText, it) }) {
                return true
            }
        }
        return false
    }
}
