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
    fun blocksAlipayBitwarden1PasswordAndWeChatPayment() {
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.eg.android.AlipayGphone"), strictMode = false).blocked)
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.x8bit.bitwarden"), strictMode = false).blocked)
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.onepassword.android"), strictMode = false).blocked)

        // WeChat payment activity is ALWAYS blocked even when strictMode=false
        val wxPay = SafetyGuard.inspectScreen(
            screen(pkg = "com.tencent.mm", act = "com.tencent.mm.plugin.wallet.pay.ui.WalletPayUI"),
            strictMode = false
        )
        assertTrue(wxPay.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, wxPay.category)

        // Whole WeChat is protected by default in strictMode=true, allowed for non-pay screens when strictMode=false
        assertTrue(SafetyGuard.inspectScreen(screen(pkg = "com.tencent.mm", act = "LauncherUI"), strictMode = true).blocked)
        assertFalse(SafetyGuard.inspectScreen(screen(pkg = "com.tencent.mm", act = "LauncherUI"), strictMode = false).blocked)
    }

    @Test
    fun blocksCustomDrawnNumericSecurityKeypad() {
        val digits = (0..9).map { d ->
            normalElement(d + 1, d.toString(), bounds = Bounds(100 + (d % 3) * 200, 1500 + (d / 3) * 150, 280 + (d % 3) * 200, 1620 + (d / 3) * 150))
        } + normalElement(11, "安全键盘删除", resId = "com.app:id/safe_keyboard_del")
        val verdict = SafetyGuard.inspectScreen(screen(elements = digits), strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PASSWORD_FIELD, verdict.category)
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
        for (txt in listOf("验证码", "动态码", "请向右拖动滑块", "OTP 校验", "2FA token", "Cloudflare Turnstile")) {
            val verdict = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, txt))), strictMode = false)
            assertTrue("Should block captcha text: $txt", verdict.blocked)
            assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, verdict.category)
        }
    }

    @Test
    fun blocksExpandedPaymentButtons() {
        for (txt in listOf("确认支付", "去付款", "去支付", "提交订单", "付款")) {
            val verdict = SafetyGuard.inspectScreen(screen(elements = listOf(normalElement(1, txt))), strictMode = false)
            assertTrue("Should block payment button: $txt", verdict.blocked)
            assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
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
        // Regression test for Gemini #1: LLM omits elementId and sends raw (x, y) over a pay button!
        val payBounds = Bounds(400, 1750, 700, 1870)
        val snap = screen(
            elements = listOf(
                normalElement(1, "商品详情", bounds = Bounds(100, 200, 900, 300)),
                normalElement(2, "去付款", bounds = payBounds)
            )
        )
        val rawCoordClick = AgentAction.Click(elementId = null, x = 540, y = 1800, reason = "click bottom button")
        val verdict = SafetyGuard.inspectAction(rawCoordClick, snap)
        assertTrue("Stage-2 MUST catch coordinate-only click hitting payment button", verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun stage2BlocksRawCoordinateClickNearPasswordBox() {
        val pwdBounds = Bounds(100, 600, 900, 700)
        val snap = screen(
            elements = listOf(normalElement(5, "", editable = true, isPassword = true, bounds = pwdBounds))
        )
        // Click 10px outside border (within 24px safety margin)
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
    fun redactsPhoneIdAndBankCardNumbersBeforePromptUpload() {
        val raw = "收货手机 13812345678，身份证 110101199001011234，卡号 6222021234567890123"
        val masked = SafetyGuard.redactSensitiveText(raw)
        assertFalse(masked.contains("13812345678"))
        assertFalse(masked.contains("110101199001011234"))
        assertFalse(masked.contains("6222021234567890123"))
        assertTrue(masked.contains("138****5678"))
    }
}
