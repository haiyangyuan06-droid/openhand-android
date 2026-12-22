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
        resId: String = ""
    ) = UiElement(
        id = id,
        text = text,
        resourceId = resId,
        bounds = Bounds(100, id * 100, 900, id * 100 + 80),
        clickable = clickable,
        editable = editable,
        isPassword = isPassword
    )

    private fun screen(
        pkg: String = "com.example.shop",
        act: String = "MainActivity",
        elements: List<UiElement> = emptyList(),
        black: Boolean = false
    ) = ScreenSnapshot(
        packageName = pkg,
        activityName = act,
        width = 1080,
        height = 2400,
        elements = elements,
        isBlackScreen = black
    )

    @Test
    fun blocksFlagSecureBlackScreenEvenWhenStrictModeOff() {
        val snap = screen(black = true)
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.SECURE_BLACK_SCREEN, verdict.category)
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
    fun blocksChineseSliderCaptcha() {
        val snap = screen(
            elements = listOf(
                normalElement(1, "安全验证"),
                normalElement(2, "请向右拖动滑块完成拼图验证")
            )
        )
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, verdict.category)
    }

    @Test
    fun blocksEnglishRecaptchaAndTurnstile() {
        val snap = screen(
            elements = listOf(normalElement(1, "Verify you are human - Cloudflare Turnstile"))
        )
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, verdict.category)
    }

    @Test
    fun blocksSmsVerificationCodePrompt() {
        val snap = screen(
            elements = listOf(
                normalElement(1, "请输入短信验证码"),
                normalElement(2, "重新获取验证码")
            )
        )
        val verdict = SafetyGuard.inspectScreen(snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, verdict.category)
    }

    @Test
    fun blocksPaymentConfirmationScreen() {
        val snap = screen(
            elements = listOf(
                normalElement(1, "订单金额 ¥38.00"),
                normalElement(2, "确认支付")
            )
        )
        val verdict = SafetyGuard.inspectScreen(snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun blocksProtectedBankingPackage() {
        val snap = screen(
            pkg = "com.cmbchina.pb.mobile",
            elements = listOf(normalElement(1, "首页"))
        )
        val verdict = SafetyGuard.inspectScreen(snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PROTECTED_PACKAGE, verdict.category)
    }

    @Test
    fun blocksCashierActivityName() {
        val snap = screen(
            pkg = "com.example.shop",
            act = "com.example.shop.CashierActivity",
            elements = listOf(normalElement(1, "提交"))
        )
        val verdict = SafetyGuard.inspectScreen(snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun blocksDestructiveActionInStrictMode() {
        val snap = screen(
            pkg = "com.android.settings",
            elements = listOf(normalElement(1, "恢复出厂设置"), normalElement(2, "清除所有数据"))
        )
        val strictVerdict = SafetyGuard.inspectScreen(snap, strictMode = true)
        assertTrue(strictVerdict.blocked)
        assertEquals(SafetyCategory.DESTRUCTIVE_ACTION, strictVerdict.category)

        val relaxedVerdict = SafetyGuard.inspectScreen(snap, strictMode = false)
        assertFalse(relaxedVerdict.blocked)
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
        val verdict = SafetyGuard.inspectScreen(snap, strictMode = true)
        assertFalse(verdict.blocked)
        assertEquals(SafetyCategory.NONE, verdict.category)
    }

    @Test
    fun stage2BlocksActionTargetingPasswordField() {
        val snap = screen(elements = listOf(normalElement(3, "输入框", editable = true, isPassword = true)))
        val action = AgentAction.InputText(elementId = 3, text = "123456")
        val verdict = SafetyGuard.inspectAction(action, snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PASSWORD_FIELD, verdict.category)
    }

    @Test
    fun stage2BlocksActionClickingPayButton() {
        val snap = screen(elements = listOf(normalElement(7, "立即付款")))
        val action = AgentAction.Click(elementId = 7, x = 500, y = 740)
        val verdict = SafetyGuard.inspectAction(action, snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.PAYMENT_OR_AUTH, verdict.category)
    }

    @Test
    fun stage2BlocksActionClickingDeleteAccount() {
        val snap = screen(elements = listOf(normalElement(9, "永久注销")))
        val action = AgentAction.Click(elementId = 9, x = 500, y = 940)
        val verdict = SafetyGuard.inspectAction(action, snap)
        assertTrue(verdict.blocked)
        assertEquals(SafetyCategory.DESTRUCTIVE_ACTION, verdict.category)
    }

    @Test
    fun stage2AllowsSafeSearchClick() {
        val snap = screen(elements = listOf(normalElement(2, "搜索美食")))
        val action = AgentAction.Click(elementId = 2, x = 500, y = 240)
        val verdict = SafetyGuard.inspectAction(action, snap)
        assertFalse(verdict.blocked)
    }
}
