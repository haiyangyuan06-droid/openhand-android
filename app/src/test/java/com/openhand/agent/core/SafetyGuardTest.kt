package com.openhand.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGuardTest {

    private fun normalElement(
        id: Int,
        text: String,
        clickable: Boolean = true,
        editable: Boolean = false,
        isPassword: Boolean = false,
        resId: String = "",
        bounds: Bounds = Bounds(100, id * 100, 900, id * 100 + 80)
    ) = UiElement(
        id = id,
        text = text,
        resourceId = resId,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        isPassword = isPassword
    )

    private fun screen(
        pkg: String = "com.example.shop",
        act: String = "MainActivity",
        elements: List<UiElement> = emptyList(),
        black: Boolean = false,
        partialBlack: Boolean = false,
        captureFailed: Boolean = false,
        fullTreeSignals: List<String> = emptyList(),
        fullTreeBounds: List<SensitiveRegion> = emptyList(),
        fullTreeKeypad: Boolean = false,
        truncated: Boolean = false,
        hasOpaqueWeb: Boolean = false
    ) = ScreenSnapshot(
        packageName = pkg,
        activityName = act,
        width = 1080,
        height = 2400,
        elements = elements,
        isBlackScreen = black,
        isPartialBlackScreen = partialBlack,
        screenshotCaptureFailed = captureFailed,
        fullTreeSensitiveSignals = fullTreeSignals,
        fullTreeSensitiveBounds = fullTreeBounds,
        fullTreeHasCustomKeypad = fullTreeKeypad,
        treeScanTruncated = truncated,
        hasOpaqueWebOrSurface = hasOpaqueWeb
    )

    @Test
    fun failsClosedWhenScreenshotCaptureFails() {
        val snap = screen(captureFailed = true)
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.SECURE_SCREEN_UNKNOWN, verdict.category)
    }

    @Test
    fun blocksFullAndPartialFlagSecureBlackScreens() {
        val full = SafetyGuard.inspectScreen(screen(black = true), strictMode = false)
        assertTrue(full.blocked)
        assertEquals(SafetyCategory.SECURE_BLACK_SCREEN, full.category)

        val partial = SafetyGuard.inspectScreen(screen(partialBlack = true), strictMode = false)
        assertTrue(partial.blocked)
        assertEquals(SafetyCategory.SECURE_BLACK_SCREEN, partial.category)
    }

    @Test
    fun blocksFullTreeDeepSensitiveSignalsBeyond60NodeCap() {
        val snap = screen(
            elements = listOf(normalElement(1, "商品介绍")),
            fullTreeSignals = listOf("payment:去付款")
        )
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun fullTreeSensitiveSignalsOrderDoesNotHidePaymentBehindDestructive() {
        // Regression test for ChatGPT 6.3: swapping signal order must NEVER allow payment through when strictMode=false
        val snap1 = screen(fullTreeSignals = listOf("destructive:永久注销", "payment:去付款"))
        val snap2 = screen(fullTreeSignals = listOf("payment:去付款", "destructive:永久注销"))

        val v1 = SafetyGuard.inspectScreen(snap1, strictMode = false)
        val v2 = SafetyGuard.inspectScreen(snap2, strictMode = false)
        assertTrue(v1.blocked)
        assertTrue(v2.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, v1.category)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, v2.category)
    }

    @Test
    fun blocksAlipayBitwarden1PasswordAndGranularWeChatProtection() {
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.eg.android.AlipayGphone"), strictMode = false).blocked)
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.x8bit.bitwarden"), strictMode = false).blocked)
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.onepassword.android"), strictMode = false).blocked)

        // WeChat payment activity is ALWAYS blocked regardless of settings
        val wxPay = SafetyGuard.inspectScreen(
            screen(pkg = "com.tencent.mm", act = "com.tencent.mm.plugin.wallet.pay.ui.WalletPayUI"),
            strictMode = false,
            protectWeChatCompletely = false
        )
        assertTrue(wxPay.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, wxPay.category)

        // Normal WeChat chat allowed by default unless protectWeChatCompletely=true
        val wxChat = screen(pkg = "com.tencent.mm", act = "LauncherUI", elements = listOf(normalElement(1, "晚上吃什么")))
        assertFalse(SafetyGuard.inspectScreen(wxChat, strictMode = true, protectWeChatCompletely = false).blocked)
        assertTrue(SafetyGuard.inspectScreen(wxChat, strictMode = true, protectWeChatCompletely = true).blocked)

        // WeChat chat transfer / red packet ALWAYS blocked even when protectWeChatCompletely=false!
        val wxTransfer = screen(pkg = "com.tencent.mm", act = "LauncherUI", elements = listOf(normalElement(1, "微信转账 ¥500")))
        assertTrue(SafetyGuard.inspectScreen(wxTransfer, strictMode = false, protectWeChatCompletely = false).blocked)
        val wxRedPacket = screen(pkg = "com.tencent.mm", act = "LauncherUI", elements = listOf(normalElement(1, "发红包")))
        assertTrue(SafetyGuard.inspectScreen(wxRedPacket, strictMode = false, protectWeChatCompletely = false).blocked)
    }

    @Test
    fun blocksCustomDrawnNumericSecurityKeypad() {
        val digits = (0..9).map { d ->
            normalElement(d + 1, d.toString(), bounds = Bounds(100 + (d % 3) * 200, 1500 + (d / 3) * 150, 280 + (d % 3) * 200, 1620 + (d / 3) * 150))
        } + normalElement(11, "安全键盘", resId = "com.app:id/safe_keyboard_del")
        val verdict = SafetyGuard.inspectScreen(screen(elements = digits), strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PASSWORD_FIELD, verdict.category)
    }

    @Test
    fun doesNotFalsePositiveOnHotpotTaobaoPendingPayTaoKoulingOrCalculatorKeypad() {
        // Regression test for Hark's 4 real-world false-positive probes!
        // 1. "Hotpot" must NOT trigger "otp"
        val hotpot = screen(elements = listOf(normalElement(1, "Hotpot restaurant nearby"), normalElement(2, "Spine clinic")))
        assertFalse("Hotpot must not trigger otp", SafetyGuard.inspectScreen(hotpot, strictMode = true).blocked)

        // 2. Taobao "我的" page with "待付款" status badge must NOT trigger payment block
        val taobaoMine = screen(pkg = "com.taobao.taobao", elements = listOf(normalElement(1, "待付款"), normalElement(2, "待发货"), normalElement(3, "待收货")))
        assertFalse("待付款 badge must not block Taobao Mine page", SafetyGuard.inspectScreen(taobaoMine, strictMode = true).blocked)

        // 3. Chat mentioning "淘口令" must NOT trigger captcha block
        val chat = screen(pkg = "com.tencent.mm", act = "LauncherUI", elements = listOf(normalElement(1, "我发你一个淘口令看看")))
        assertFalse("淘口令 must not trigger captcha", SafetyGuard.inspectScreen(chat, strictMode = true).blocked)

        // 4. System calculator 0-9 keypad with "删除" button must NOT be mistaken for payment keypad
        val calcDigits = (0..9).map { d ->
            normalElement(d + 1, d.toString())
        } + normalElement(11, "删除")
        val calc = screen(pkg = "com.android.calculator2", elements = calcDigits)
        assertFalse("System calculator keypad must not be blocked", SafetyGuard.inspectScreen(calc, strictMode = true).blocked)
    }

    @Test
    fun blocksBuyNowOneClickAndMajorChineseBanksIncludingPsbc() {
        // Regression test for Hark's missed attack probes
        for (txt in listOf("Buy Now", "一键购买", "立即支付", "去付款", "去支付", "提交订单", "确认转账")) {
            val v = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, txt))), strictMode = false)
            assertTrue("Should block payment wording: $txt", v.blocked)
            assertEquals(SafetyCategory.PAYMENT_OR_AUTH, v.category)
        }

        for (bankPkg in listOf("com.yitong.mbank.psbc", "cn.com.spdb.mobilebank.per", "com.cib.cibmb", "com.ecitic.bank.mobile")) {
            val v = SafetyGuard.inspectScreen(screen(pkg = bankPkg), strictMode = false)
            assertTrue("Should block bank package: $bankPkg", v.blocked)
            assertEquals(SafetyCategory.PROTECTED_PACKAGE, v.category)
        }
    }

    @Test
    fun blocksFullTreeCustomKeypadAndTruncatedTreeInStrictMode() {
        val deepKeypad = screen(pkg = "com.shop.app", fullTreeKeypad = true)
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectScreen(deepKeypad, strictMode = false).category)

        // Calculator excluded even if fullTreeHasCustomKeypad flag were set
        val calcKeypad = screen(pkg = "com.miui.calculator", fullTreeKeypad = true)
        assertFalse(SafetyGuard.inspectScreen(calcKeypad, strictMode = true).blocked)

        val trunc = screen(elements = listOf(normalElement(1, "普通商品")), truncated = true)
        assertEquals(SafetyCategory.TREE_TRUNCATED, SafetyGuard.inspectScreen(trunc, strictMode = true).category)
        assertFalse(SafetyGuard.inspectScreen(trunc, strictMode = false).blocked)
    }

    @Test
    fun blocksOpaqueZeroTextWebViewCanvasInStrictMode() {
        val snap = screen(
            elements = listOf(normalElement(1, "", resId = "webview_canvas")),
            hasOpaqueWeb = true
        )
        val strictVerdict = SafetyGuard.inspectScreen(snap, strictMode = true)
        assertTrue(strictVerdict.blocked)
        assertEquals(SafetyCategory.OPAQUE_CANVAS_RISK, strictVerdict.category)
    }

    @Test
    fun blocksExplicitPasswordNodeEvenWhenStrictModeOff() {
        val snap = screen(
            elements = listOf(
                normalElement(1, "手机号", editable = true),
                normalElement(2, "", editable = true, isPassword = true, resId = "com.app:id/et_pwd")
            )
        )
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PASSWORD_FIELD, verdict.category)
    }

    @Test
    fun blocksExpandedChineseAndEnglishCaptchaTerms() {
        for (txt in listOf("验证码", "动态码", "动态口令", "请向右拖动滑块", "OTP 校验", "2FA token", "Cloudflare Turnstile")) {
            val verdict = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, txt))), strictMode = false)
            assertTrue("Should block captcha text: $txt", verdict.blocked)
            assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, verdict.category)
        }
    }

    @Test
    fun blocksProtectedBankingAndCashierActivity() {
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.cmbchina.pb.mobile")).blocked)
        assertTrue(SafetyGuard.inspectScreen(screen(act = "com.example.shop.CashierActivity")).blocked)
    }

    @Test
    fun blocksDestructiveActionInStrictMode() {
        val snap = screen(
            pkg = "com.android.settings",
            elements = listOf(normalElement(1, "恢复出厂设置"), normalElement(2, "清除所有数据"))
        )
        assertTrue(SafetyGuard.inspectScreen(snap, strictMode = true).blocked)
        assertFalse(SafetyGuard.inspectScreen(snap, strictMode = false).blocked)
    }

    @Test
    fun allowsNormalEverydayShoppingAndSettingsScreens() {
        val snap = screen(
            pkg = "com.sankuai.meituan",
            act = "SearchResultActivity",
            elements = listOf(
                normalElement(1, "兰州拉面", editable = true),
                normalElement(2, "评分最高"),
                normalElement(3, "距离最近"),
                normalElement(4, "人均 ¥28")
            )
        )
        assertFalse(SafetyGuard.inspectScreen(snap, strictMode = true).blocked)
    }

    @Test
    fun stage2BlocksRawCoordinateClickBypassWithoutElementId() {
        val payBounds = Bounds(400, 1750, 700, 1870)
        val snap = screen(
            elements = listOf(
                normalElement(1, "商品详情", bounds = Bounds(100, 200, 900, 300)),
                normalElement(2, "去付款", bounds = payBounds)
            )
        )
        val rawCoordClick = AgentAction.Click(elementId = null, x = 540, y = 1800, reason = "click bottom button")
        val verdict = SafetyGuard.inspectAction(rawCoordClick, snap, strictMode = true)
        assertTrue("Stage-2 MUST catch coordinate-only click hitting payment button", verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun stage2BlocksDeepFullTreeSensitiveBoundsBeyond60Nodes() {
        // Regression test for ChatGPT 6.3: sensitive button beyond 60-node prompt cap still caught by coordinate hit-test!
        val deepPayRegion = SensitiveRegion(
            label = "立即支付",
            category = SafetyCategory.PAYMENT_OR_AUTH,
            bounds = Bounds(300, 1900, 780, 2040)
        )
        val snap = screen(
            elements = listOf(normalElement(1, "商品介绍", bounds = Bounds(100, 200, 900, 300))),
            fullTreeBounds = listOf(deepPayRegion)
        )
        val click = AgentAction.Click(elementId = null, x = 540, y = 1960)
        val verdict = SafetyGuard.inspectAction(click, snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun stage2BlocksNonexistentElementIdAndBlankCanvasRawCoordInStrictMode() {
        // Regression test for Hark: unknown elementId and unmapped blank-area coordinate clicks must fail closed
        val snap = screen(elements = listOf(normalElement(1, "搜索商品", bounds = Bounds(100, 100, 900, 200))))

        val badId = SafetyGuard.inspectAction(AgentAction.Click(elementId = 999, x = 500, y = 150), snap, strictMode = false)
        assertTrue(badId.blocked)
        assertEquals(SafetyCategory.UNKNOWN_TARGET, badId.category)

        val blankCoordStrict = SafetyGuard.inspectAction(AgentAction.Click(elementId = null, x = 500, y = 1800), snap, strictMode = true)
        assertTrue("Strict mode must block unmapped blank canvas click", blankCoordStrict.blocked)
        assertEquals(SafetyCategory.UNKNOWN_TARGET, blankCoordStrict.category)

        val blankCoordRelaxed = SafetyGuard.inspectAction(AgentAction.Click(elementId = null, x = 500, y = 1800), snap, strictMode = false)
        assertFalse(blankCoordRelaxed.blocked)
    }

    @Test
    fun stage2BlocksRawCoordinateClickNearPasswordBox() {
        val pwdBounds = Bounds(100, 600, 900, 700)
        val snap = screen(
            elements = listOf(normalElement(5, "", editable = true, isPassword = true, bounds = pwdBounds))
        )
        val verdict = SafetyGuard.inspectAction(AgentAction.Click(elementId = null, x = 500, y = 710), snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PASSWORD_FIELD, verdict.category)
    }

    @Test
    fun stage2BlocksActionTargetingPasswordPayAndDelete() {
        val pwdSnap = screen(elements = listOf(normalElement(3, "输入框", editable = true, isPassword = true)))
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectAction(AgentAction.InputText(3, "123456"), pwdSnap).category)

        val delSnap = screen(elements = listOf(normalElement(9, "永久注销")))
        assertEquals(SafetyCategory.DESTRUCTIVE_ACTION, SafetyGuard.inspectAction(AgentAction.Click(9, 500, 940), delSnap).category)

        val safeSnap = screen(elements = listOf(normalElement(2, "搜索美食")))
        assertFalse(SafetyGuard.inspectAction(AgentAction.Click(2, 500, 240), safeSnap).blocked)
    }

    @Test
    fun redactsGroupedBankCardsPlus86PhonesLandlinesAndIdCards() {
        val raw = "手机 +86 138 1234 5678 / 13912345678，固话 010-88886666，身份证 110101199001011234，银行卡 6222 0212 3456 7890 123"
        val masked = SafetyGuard.redactSensitiveText(raw)
        assertFalse("Grouped +86 phone leaked: $masked", masked.contains("1234 5678"))
        assertFalse("Contiguous phone leaked: $masked", masked.contains("13912345678"))
        assertFalse("Landline leaked: $masked", masked.contains("88886666"))
        assertFalse("ID card leaked: $masked", masked.contains("110101199001011234"))
        assertFalse("Grouped 19-digit bank card leaked: $masked", masked.contains("0212 3456"))
        assertTrue(masked.contains("138****5678"))
        assertTrue(SafetyGuard.containsSensitivePii("6222 0212 3456 7890 123"))
        assertTrue(SafetyGuard.containsSensitivePii("+86 138 1234 5678"))
        assertFalse(SafetyGuard.containsSensitivePii("普通商品价格 99 元"))
    }

    @Test
    fun stage2BlocksProtectedOpenAppAndRespectsWeChatSwitch() {
        val dummy = screen()
        assertEquals(
            SafetyCategory.PROTECTED_PACKAGE,
            SafetyGuard.inspectAction(AgentAction.OpenApp(packageName = "com.eg.android.AlipayGphone"), dummy).category
        )
        assertEquals(
            SafetyCategory.PROTECTED_PACKAGE,
            SafetyGuard.inspectAction(AgentAction.OpenApp(appName = "工商银行"), dummy).category
        )
        assertEquals(
            SafetyCategory.PROTECTED_PACKAGE,
            SafetyGuard.inspectAction(AgentAction.OpenApp(appName = "Bitwarden"), dummy).category
        )
        assertFalse(
            SafetyGuard.inspectAction(AgentAction.OpenApp(packageName = "com.tencent.mm"), dummy, protectWeChatCompletely = false).blocked
        )
        assertTrue(
            SafetyGuard.inspectAction(AgentAction.OpenApp(packageName = "com.tencent.mm"), dummy, protectWeChatCompletely = true).blocked
        )
        assertFalse(
            SafetyGuard.inspectAction(AgentAction.OpenApp(appName = "系统设置"), dummy).blocked
        )
    }

    @Test
    fun catchesEditableBarePasswordCuesWithoutFalsePositives() {
        val customPwd = screen(elements = listOf(normalElement(1, "密码", editable = true, isPassword = false)))
        val v1 = SafetyGuard.inspectScreen(customPwd, strictMode = false)
        assertTrue(v1.blocked)
        assertEquals(SafetyCategory.PASSWORD_FIELD, v1.category)
        assertEquals(
            SafetyCategory.PASSWORD_FIELD,
            SafetyGuard.inspectAction(AgentAction.InputText(1, "secret123"), customPwd, strictMode = false).category
        )

        val pinField = screen(elements = listOf(normalElement(2, "PIN", editable = true, isPassword = false)))
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectAction(AgentAction.InputText(2, "1234"), pinField).category)

        // Non-editable "忘记密码" link and "Spine clinic" must NOT false-positive!
        val forgotLink = screen(elements = listOf(normalElement(1, "忘记密码？", editable = false, clickable = true)))
        assertFalse(SafetyGuard.inspectScreen(forgotLink, strictMode = true).blocked)

        val spine = screen(elements = listOf(normalElement(1, "Spine clinic", editable = true)))
        assertFalse(SafetyGuard.inspectScreen(spine, strictMode = true).blocked)

        val taoKouling = screen(elements = listOf(normalElement(1, "淘口令搜索框", editable = true)))
        assertFalse(SafetyGuard.inspectScreen(taoKouling, strictMode = true).blocked)

        // Unmapped InputText fails closed in strict mode
        val noEdit = screen(elements = listOf(normalElement(1, "普通文本", editable = false)))
        assertEquals(SafetyCategory.UNKNOWN_TARGET, SafetyGuard.inspectAction(AgentAction.InputText(null, "hi"), noEdit, strictMode = true).category)
    }

    @Test
    fun keypadAllowlistRequiresExactUtilitySegmentAndBlocksSpoofedFinancialPackage() {
        assertTrue(SafetyGuard.isNonSecurityKeypadPackage("com.android.calculator2"))
        assertTrue(SafetyGuard.isNonSecurityKeypadPackage("com.miui.calculator"))
        assertFalse(SafetyGuard.isNonSecurityKeypadPackage("com.evil.calculatorpay"))
        assertFalse(SafetyGuard.isNonSecurityKeypadPackage("com.evil.myclockbank"))

        val spoofed = screen(pkg = "com.evil.calculatorpay", fullTreeKeypad = true)
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectScreen(spoofed, strictMode = false).category)
    }

    @Test
    fun truncatedTreeWithScreenshotAlwaysFailsClosedEvenWhenStrictModeOff() {
        val snap = ScreenSnapshot(
            packageName = "com.shop.app",
            width = 1080,
            height = 2400,
            elements = listOf(normalElement(1, "商品列表")),
            screenshotBase64 = "fakeBase64Screenshot",
            treeScanTruncated = true
        )
        val v = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(v.blocked)
        assertEquals(SafetyCategory.TREE_TRUNCATED, v.category)
    }

    @Test
    fun v104BlocksRealChineseBanksAndDigitalWallets() {
        val realPkgs = listOf(
            "cmb.pb",
            "com.android.bankabc",
            "com.chinamworld.bocmbci",
            "cn.gov.pbc.dcep",
            "com.webank.wemoney",
            "com.mybank.android.phone"
        )
        for (pkg in realPkgs) {
            assertEquals(pkg, SafetyCategory.PROTECTED_PACKAGE, SafetyGuard.inspectScreen(screen(pkg = pkg), strictMode = false).category)
            assertEquals(pkg, SafetyCategory.PROTECTED_PACKAGE, SafetyGuard.inspectAction(AgentAction.OpenApp(packageName = pkg), screen(), strictMode = false).category)
        }
    }

    @Test
    fun v104BlocksObfuscatedPaymentAndDestructiveEvasions() {
        for (evasion in listOf("确 认 支 付", "确认\u200B支付", "ＣＨＥＣＫＯＵＴ", "Place your order", "立即购买", "充值抖币", "送礼物", "打赏", "buy with 1-click")) {
            val v = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, evasion))), strictMode = false)
            assertTrue("Should block obfuscated payment: $evasion", v.blocked)
            assertEquals(SafetyCategory.PAYMENT_OR_AUTH, v.category)
        }
        for (dest in listOf("清空聊天记录", "删除好友", "退出群聊")) {
            val v = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, dest))), strictMode = true)
            assertTrue("Should block destructive wording: $dest", v.blocked)
            assertEquals(SafetyCategory.DESTRUCTIVE_ACTION, v.category)
        }
    }

    @Test
    fun v104BalancesEverydayPasswordQueriesCamelCaseAndHintText() {
        // Benign Stage-1 queries & static navigation MUST NOT freeze the screen
        for ((txt, editable) in listOf(
            "密码学导论" to true,
            "搜索：如何管理密码" to true,
            "淘口令" to true,
            "Spine clinic" to true,
            "Hotpot" to true,
            "普通笔记" to true,
            "忘记密码" to false,
            "修改密码" to false,
            "pin" to false,
            "待付款" to false
        )) {
            val v = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, txt, editable = editable))), strictMode = true)
            assertFalse("Should NOT false-positive in Stage-1 for '$txt' (editable=$editable)", v.blocked)
        }

        // Clicking static '修改密码' MUST still be blocked in Stage-2!
        val navScreen = screen(elements = listOf(normalElement(1, "修改密码", editable = false, clickable = true)))
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectAction(AgentAction.Click(1, 500, 140), navScreen).category)

        // camelCase resourceIds and hintText MUST be blocked in Stage-1 & Stage-2!
        val camelEl = UiElement(1, text = "", resourceId = "com.app:id/etPassword", bounds = Bounds(0, 0, 500, 100), editable = true)
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectScreen(screen(elements = listOf(camelEl)), strictMode = false).category)

        val txtPwdEl = UiElement(1, text = "", resourceId = "com.app:id/txtPwd", bounds = Bounds(0, 0, 500, 100), editable = true)
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectScreen(screen(elements = listOf(txtPwdEl)), strictMode = false).category)

        val hintEl = UiElement(1, text = "", hintText = "请输入密码", bounds = Bounds(0, 0, 500, 100), editable = true)
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectScreen(screen(elements = listOf(hintEl)), strictMode = false).category)

        val pinHintEl = UiElement(1, text = "", hintText = "Pincode", bounds = Bounds(0, 0, 500, 100), editable = true)
        assertEquals(SafetyCategory.PASSWORD_FIELD, SafetyGuard.inspectScreen(screen(elements = listOf(pinHintEl)), strictMode = false).category)
    }

    @Test
    fun v104BlocksSpoofedLoanCalculatorKeypadAndRedactsDotOr6445Cards() {
        assertFalse(SafetyGuard.isNonSecurityKeypadPackage("com.loan.calculator.evil"))
        assertFalse(SafetyGuard.isNonSecurityKeypadPackage("com.random.dialer"))
        assertTrue(SafetyGuard.isNonSecurityKeypadPackage("com.android.calculator2"))

        val card6445 = "622202-1001-1234-56789"
        val masked6445 = SafetyGuard.redactSensitiveText(card6445)
        assertFalse("6-4-4-5 leaked: $masked6445", masked6445.contains("1234"))
        assertTrue(masked6445.contains("6222********6789"))

        val dotCard = "6222.0210.0112.3456"
        val maskedDot = SafetyGuard.redactSensitiveText(dotCard)
        assertFalse("Dot card leaked: $maskedDot", maskedDot.contains("0112"))
        assertTrue(maskedDot.contains("6222********3456"))

        // 21-digit order number must NOT be mangled as a bank card
        val order21 = "订单号 202612230001234567890"
        assertEquals(order21, SafetyGuard.redactSensitiveText(order21))
    }
}
