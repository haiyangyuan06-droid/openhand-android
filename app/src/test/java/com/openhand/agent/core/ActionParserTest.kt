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
        val act = ActionParser.parse("""{"action":"input","id":2,"text":"$longText","submit":true}""", sampleSnapshot)
        assertTrue("Oversized input MUST fail closed to AskUser instead of silent truncation", act is AgentAction.AskUser)
        assertEquals(SafetyCategory.UNKNOWN_TARGET, (act as AgentAction.AskUser).category)
    }

    @Test
    fun enforcesExactCodePointBoundariesWithEmojiAndSubmitFlag() {
        val len1999 = "文".repeat(1999)
        val a1999 = ActionParser.parse("""{"action":"input","id":2,"text":"$len1999","submit":true}""", sampleSnapshot)
        assertTrue(a1999 is AgentAction.InputText)
        assertEquals(len1999, (a1999 as AgentAction.InputText).text)
        assertTrue(a1999.submit)

        val len2000 = "文".repeat(2000)
        val a2000 = ActionParser.parse("""{"action":"input","id":2,"text":"$len2000","submit":true}""", sampleSnapshot)
        assertTrue(a2000 is AgentAction.InputText)
        assertEquals(2000, (a2000 as AgentAction.InputText).text.length)

        // 1999 CJK + 1 supplementary Emoji = 2000 code points, 2001 UTF-16 Chars -> MUST NOT slice surrogate!
        val emoji2000Cp = "文".repeat(1999) + "🌱"
        val aEmoji = ActionParser.parse("""{"action":"input","id":2,"text":"$emoji2000Cp","submit":true}""", sampleSnapshot)
        assertTrue(aEmoji is AgentAction.InputText)
        val emojiText = (aEmoji as AgentAction.InputText).text
        assertEquals(emoji2000Cp, emojiText)
        org.junit.Assert.assertFalse(emojiText.last().isHighSurrogate())

        // 2001 code points with submit=true MUST fail closed to AskUser
        val len2001 = "文".repeat(2001)
        val a2001 = ActionParser.parse("""{"action":"input","id":2,"text":"$len2001","submit":true}""", sampleSnapshot)
        assertTrue("2001 code points with submit=true must fail closed", a2001 is AgentAction.AskUser)
    }
}
