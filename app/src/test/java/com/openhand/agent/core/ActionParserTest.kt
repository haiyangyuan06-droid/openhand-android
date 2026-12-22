package com.openhand.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {

    private val sampleSnapshot = ScreenSnapshot(
        packageName = "com.example.app",
        width = 1080,
        height = 2400,
        elements = listOf(
            UiElement(id = 1, text = "搜索", bounds = Bounds(100, 200, 300, 300), clickable = true),
            UiElement(id = 2, text = "输入框", bounds = Bounds(100, 400, 900, 500), editable = true)
        )
    )

    @Test
    fun parsesClickByIdAndResolvesCenterCoordinates() {
        val raw = """{"action":"click","id":1,"reason":"点击搜索按钮"}"""
        val act = ActionParser.parse(raw, sampleSnapshot)
        assertTrue(act is AgentAction.Click)
        act as AgentAction.Click
        assertEquals(1, act.elementId)
        assertEquals(200, act.x)
        assertEquals(250, act.y)
    }

    @Test
    fun parsesJsonInsideMarkdownFenceWithProse() {
        val raw = """
            好的，我看到搜索框了，下一步输入关键字：
            ```json
            {"action": "type", "element_id": 2, "text": "牛肉面", "submit": true, "thought": "搜索牛肉面"}
            ```
            希望这对你有帮助。
        """.trimIndent()
        val act = ActionParser.parse(raw, sampleSnapshot)
        assertTrue(act is AgentAction.InputText)
        act as AgentAction.InputText
        assertEquals(2, act.elementId)
        assertEquals("牛肉面", act.text)
        assertTrue(act.submit)
    }

    @Test
    fun normalizesTapSwipeAndFinishAliases() {
        val tap = ActionParser.parse("""{"action":"tap","x":500,"y":900}""", sampleSnapshot)
        assertTrue(tap is AgentAction.Click)

        val swipe = ActionParser.parse("""{"action":"swipe","dir":"up"}""", sampleSnapshot)
        assertTrue(swipe is AgentAction.Scroll)
        assertEquals(ScrollDirection.UP, (swipe as AgentAction.Scroll).direction)

        val done = ActionParser.parse("""{"action":"finish","summary":"已开启深色模式"}""", sampleSnapshot)
        assertTrue(done is AgentAction.Done)
        assertEquals("已开启深色模式", (done as AgentAction.Done).summary)
    }

    @Test
    fun clampsOutOfBoundsRawCoordinates() {
        val act = ActionParser.parse("""{"action":"click","x":9999,"y":8888}""", sampleSnapshot)
        assertTrue(act is AgentAction.Click)
        act as AgentAction.Click
        assertEquals(1079, act.x)
        assertEquals(2399, act.y)
    }

    @Test
    fun clampsWaitDurationWithinSafeLimits() {
        val tooLong = ActionParser.parse("""{"action":"wait","duration_ms":999999}""")
        assertEquals(6000L, (tooLong as AgentAction.Wait).durationMs)

        val tooShort = ActionParser.parse("""{"action":"wait","duration_ms":10}""")
        assertEquals(300L, (tooShort as AgentAction.Wait).durationMs)
    }

    @Test
    fun parsesOpenAppAndNavigationActions() {
        val open = ActionParser.parse("""{"action":"open_app","app":"高德地图"}""")
        assertTrue(open is AgentAction.OpenApp)
        assertEquals("高德地图", (open as AgentAction.OpenApp).appName)

        assertTrue(ActionParser.parse("""{"action":"back"}""") is AgentAction.Back)
        assertTrue(ActionParser.parse("""{"action":"home"}""") is AgentAction.Home)
    }

    @Test
    fun parsesAskUserHandoffWithCategory() {
        val act = ActionParser.parse("""{"action":"ask_user","category":"CAPTCHA_CHALLENGE","reason":"请手动拖动滑块"}""")
        assertTrue(act is AgentAction.AskUser)
        act as AgentAction.AskUser
        assertEquals(SafetyCategory.CAPTCHA_CHALLENGE, act.category)
        assertEquals("请手动拖动滑块", act.reason)
    }

    @Test
    fun malformedJsonFallsBackSafelyToAskUser() {
        val act = ActionParser.parse("这不是 JSON 格式，只是一段乱七八糟的话")
        assertTrue(act is AgentAction.AskUser)
    }

    @Test
    fun unknownActionFallsBackSafelyToAskUser() {
        val act = ActionParser.parse("""{"action":"format_sdcard","reason":"bad"}""")
        assertTrue(act is AgentAction.AskUser)
    }

    @Test
    fun clickMissingBothIdAndCoordsFallsBackToAskUser() {
        val act = ActionParser.parse("""{"action":"click","reason":"forgot coords"}""", sampleSnapshot)
        assertTrue(act is AgentAction.AskUser)
    }

    @Test
    fun emptyInputTextFallsBackToAskUser() {
        val act = ActionParser.parse("""{"action":"input","id":2,"text":""}""", sampleSnapshot)
        assertTrue(act is AgentAction.AskUser)
    }

    @Test
    fun handlesNestedBracesInsideQuotedStrings() {
        val raw = """{"action":"done","summary":"结果是 {OK}，共找到 3 家店"}"""
        val act = ActionParser.parse(raw)
        assertTrue(act is AgentAction.Done)
        assertEquals("结果是 {OK}，共找到 3 家店", (act as AgentAction.Done).summary)
    }

    @Test
    fun capsInputTextLengthToTwoThousandChars() {
        val longText = "A".repeat(3500)
        val act = ActionParser.parse("""{"action":"input","id":2,"text":"$longText"}""", sampleSnapshot)
        assertTrue(act is AgentAction.InputText)
        assertEquals(2000, (act as AgentAction.InputText).text.length)
    }
}
