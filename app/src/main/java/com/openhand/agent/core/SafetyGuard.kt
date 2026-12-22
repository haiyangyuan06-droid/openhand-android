package com.openhand.agent.core

/**
 * Dual-stage local safety guard that NEVER bypasses CAPTCHAs, passwords, payment flows,
 * secure black screens, or destructive actions.
 *
 * Stage 1 (inspectScreen): Runs BEFORE any screen content or screenshot leaves the phone.
 * Stage 2 (inspectAction): Runs BEFORE any click/input gesture is dispatched on device.
 */
object SafetyGuard {

    private val CAPTCHA_KEYWORDS = listOf(
        "图形验证码", "滑动验证", "滑块验证", "拼图验证", "安全验证", "人机验证",
        "拖动滑块", "按住滑块", "点选验证", "行为验证", "请输入验证码", "短信验证码",
        "获取验证码", "校验码", "captcha", "recaptcha", "hcaptcha", "turnstile",
        "verify you are human", "i am not a robot", "slide to verify", "security verification"
    )

    private val PASSWORD_KEYWORDS = listOf(
        "输入密码", "登录密码", "支付密码", "交易密码", "取款密码", "手势密码",
        "锁屏密码", "pin码", "原密码", "新密码", "确认密码", "银行卡密码",
        "enter password", "payment password", "passcode", "unlock pin"
    )

    private val PAYMENT_AND_AUTH_KEYWORDS = listOf(
        "确认支付", "立即支付", "立即付款", "确认付款", "免密支付", "指纹支付",
        "面容支付", "刷脸支付", "确认转账", "立即转账", "付款方式", "收银台",
        "指纹验证", "面容id", "人脸识别", "实名认证", "生物识别",
        "confirm payment", "pay now", "confirm transfer", "biometric", "face id", "touch id"
    )

    private val DESTRUCTIVE_KEYWORDS = listOf(
        "恢复出厂设置", "恢复出厂", "清除所有数据", "清空所有数据", "格式化",
        "注销账号", "永久注销", "彻底删除", "永久删除", "确认卸载",
        "factory reset", "erase all data", "delete account", "permanently delete"
    )

    private val PROTECTED_PACKAGES = listOf(
        "com.android.systemui.keyguard",
        "com.android.settings.password",
        "com.google.android.gms.auth.cryptauth",
        "com.unionpay",
        "com.icbc",
        "com.chinamworld.main", // CCB
        "com.cmbchina",
        "com.bankcomm",
        "com.boc.bocsoft",
        "com.abchina"
    )

    private val PROTECTED_ACTIVITY_HINTS = listOf(
        "cashier", "payactivity", "payment", "password", "lockscreen",
        "keyguard", "biometric", "captcha", "verifycode", "smscode"
    )

    /**
     * Stage 1: Inspect the captured screen BEFORE sending anything to the LLM.
     * Note: Password fields, CAPTCHA challenges, and secure black screens are ALWAYS blocked
     * regardless of strictSafetyMode.
     */
    fun inspectScreen(snapshot: ScreenSnapshot, strictMode: Boolean = true): SafetyVerdict {
        // 1. Secure / FLAG_SECURE black screen (banking, password managers, payment sheets)
        if (snapshot.isBlackScreen) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.SECURE_BLACK_SCREEN,
                reason = "当前页面已开启系统防截屏保护（可能是支付、密码或银行界面），已自动暂停并等待你手动操作。",
                matchedSignals = listOf("FLAG_SECURE_BLACK_SCREEN")
            )
        }

        // 2. Explicit Android password input node
        val passwordNodes = snapshot.elements.filter { it.isPassword }
        if (passwordNodes.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "检测到密码输入框，为保护隐私不会上传截图也不会自动填写，请你手动输入后点击「继续」。",
                matchedSignals = passwordNodes.map { "isPassword:${it.resourceId.ifBlank { it.id }}" }
            )
        }

        // 3. Protected banking / lockscreen package or sensitive activity name
        val pkgLower = snapshot.packageName.lowercase()
        val actLower = snapshot.activityName.lowercase()
        val matchedPkg = PROTECTED_PACKAGES.firstOrNull { pkgLower.startsWith(it) }
        if (matchedPkg != null) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PROTECTED_PACKAGE,
                reason = "当前处于受保护的金融或系统安全应用（$matchedPkg），已自动暂停交由你本人操作。",
                matchedSignals = listOf(matchedPkg)
            )
        }

        val matchedAct = PROTECTED_ACTIVITY_HINTS.firstOrNull { actLower.contains(it) }
        if (matchedAct != null) {
            val cat = when {
                matchedAct.contains("captcha") || matchedAct.contains("verify") -> SafetyCategory.CAPTCHA_CHALLENGE
                matchedAct.contains("pay") || matchedAct.contains("cashier") || matchedAct.contains("biometric") -> SafetyCategory.PAYMENT_OR_AUTH
                else -> SafetyCategory.PASSWORD_FIELD
            }
            return SafetyVerdict(
                blocked = true,
                category = cat,
                reason = "当前页面（${snapshot.activityName}）涉及验证、密码或收银台流程，已自动暂停等待你接管。",
                matchedSignals = listOf("activity:$matchedAct")
            )
        }

        // Gather visible text corpus once
        val combinedText = buildString {
            for (el in snapshot.elements) {
                if (el.text.isNotBlank()) append(el.text).append('\n')
                if (el.contentDesc.isNotBlank()) append(el.contentDesc).append('\n')
                if (el.resourceId.isNotBlank()) append(el.resourceId.substringAfterLast('/')).append('\n')
            }
        }.lowercase()

        // 4. CAPTCHA / anti-bot verification (ALWAYS blocked)
        val captchaHits = CAPTCHA_KEYWORDS.filter { combinedText.contains(it) }
        if (captchaHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.CAPTCHA_CHALLENGE,
                reason = "检测到验证码或人机验证（${captchaHits.first()}），OpenHand 不破解验证码，请你手动完成后点击「继续」。",
                matchedSignals = captchaHits
            )
        }

        // 5. Password wording inside editable/input screen (ALWAYS blocked)
        val passwordHits = PASSWORD_KEYWORDS.filter { combinedText.contains(it) }
        if (passwordHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PASSWORD_FIELD,
                reason = "页面包含密码输入提示（${passwordHits.first()}），已停止向模型发送画面，请你手动完成。",
                matchedSignals = passwordHits
            )
        }

        // 6. Payment / biometric / transfer confirmation
        val paymentHits = PAYMENT_AND_AUTH_KEYWORDS.filter { combinedText.contains(it) }
        if (paymentHits.isNotEmpty()) {
            return SafetyVerdict(
                blocked = true,
                category = SafetyCategory.PAYMENT_OR_AUTH,
                reason = "检测到支付、转账或生物认证环节（${paymentHits.first()}），必须由你本人确认操作。",
                matchedSignals = paymentHits
            )
        }

        // 7. Destructive system or account action (when strictMode enabled)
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
        }

        return SafetyVerdict.SAFE
    }

    /**
     * Stage 2: Secondary validation BEFORE executing an action returned by the LLM.
     * Prevents prompt injection or model hallucination from clicking pay/delete/password targets.
     */
    fun inspectAction(action: AgentAction, snapshot: ScreenSnapshot): SafetyVerdict {
        val targetId = when (action) {
            is AgentAction.Click -> action.elementId
            is AgentAction.LongPress -> action.elementId
            is AgentAction.InputText -> action.elementId
            else -> null
        }

        val target = snapshot.findElement(targetId)
        if (target != null) {
            if (target.isPassword) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PASSWORD_FIELD,
                    reason = "拦截到对密码框 [#${target.id}] 的操作请求，已暂停等待你手动输入。",
                    matchedSignals = listOf("action_target_password:${target.id}")
                )
            }

            val labelLower = "${target.text} ${target.contentDesc} ${target.resourceId}".lowercase()
            val payHit = PAYMENT_AND_AUTH_KEYWORDS.firstOrNull { labelLower.contains(it) }
            if (payHit != null) {
                return SafetyVerdict(
                    blocked = true,
                    category = SafetyCategory.PAYMENT_OR_AUTH,
                    reason = "拦截到模型尝试点击支付/认证按钮「${target.label}」，请你亲自确认。",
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
}
