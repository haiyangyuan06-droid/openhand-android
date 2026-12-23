package com.openhand.agent.core

import org.json.JSONObject

/**
 * Tolerant JSON parser for multimodal LLM outputs.
 * Extracts the first valid JSON object even when wrapped in Markdown fences or extra explanation,
 * normalizes common action aliases, and resolves element IDs against the current ScreenSnapshot.
 */
object ActionParser {

    const val MAX_INPUT_CODE_POINTS = 2000

    /** Surrogate-safe prefix helper (never splits an Emoji UTF-16 surrogate pair). */
    internal fun takeCodePoints(input: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0 || input.isEmpty()) return ""
        val cpCount = input.codePointCount(0, input.length)
        if (cpCount <= maxCodePoints) return input
        val endIdx = input.offsetByCodePoints(0, maxCodePoints)
        return input.substring(0, endIdx)
    }

    private fun isWellFormedUtf16(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val c = value[i++]
            if (c.isHighSurrogate()) {
                if (i >= value.length || !value[i++].isLowSurrogate()) return false
            } else if (c.isLowSurrogate()) return false
        }
        return true
    }

    fun parse(rawOutput: String, snapshot: ScreenSnapshot? = null): AgentAction {
        val jsonStr = extractJsonObject(rawOutput)
            ?: return AgentAction.AskUser(
                reason = "模型返回内容不是合法 JSON，无法安全执行"
            )

        val obj = try {
            JSONObject(jsonStr)
        } catch (e: Exception) {
            return AgentAction.AskUser(
                reason = "JSON 解析失败"
            )
        }

        val actionType = obj.optString("action", obj.optString("type", "")).trim().lowercase()
        val reason = takeCodePoints(obj.optString("reason", obj.optString("thought", "")).trim(), 160)

        return when (actionType) {
            "click", "tap", "press" -> {
                val id = optNullableInt(obj, "id") ?: optNullableInt(obj, "element_id")
                val x = optNullableInt(obj, "x")
                val y = optNullableInt(obj, "y")
                val resolved = resolveCoordinates(id, x, y, snapshot)
                if (resolved == null) {
                    AgentAction.AskUser(reason = "模型输出的 click 缺少有效编号或坐标")
                } else {
                    AgentAction.Click(
                        elementId = id,
                        x = resolved.first,
                        y = resolved.second,
                        reason = reason.ifBlank { "点击元素 ${id?.let { "[$it]" } ?: "(${resolved.first},${resolved.second})"}" }
                    )
                }
            }

            "long_press", "longpress", "long_click" -> {
                val id = optNullableInt(obj, "id") ?: optNullableInt(obj, "element_id")
                val x = optNullableInt(obj, "x")
                val y = optNullableInt(obj, "y")
                val resolved = resolveCoordinates(id, x, y, snapshot)
                if (resolved == null) {
                    AgentAction.AskUser(reason = "模型输出的 long_press 缺少有效编号或坐标")
                } else {
                    AgentAction.LongPress(
                        elementId = id,
                        x = resolved.first,
                        y = resolved.second,
                        reason = reason.ifBlank { "长按元素 ${id?.let { "[$it]" } ?: ""}" }
                    )
                }
            }

            "input", "type", "input_text", "set_text" -> {
                val id = optNullableInt(obj, "id") ?: optNullableInt(obj, "element_id")
                val rawText = obj.optString("text", obj.optString("value", ""))
                val submit = obj.optBoolean("submit", false)
                if (rawText.isEmpty() || !isWellFormedUtf16(rawText)) {
                    AgentAction.AskUser(reason = "模型请求输入文本为空或包含不完整 Unicode 字符")
                } else {
                    val cpCount = rawText.codePointCount(0, rawText.length)
                    if (cpCount > MAX_INPUT_CODE_POINTS) {
                        AgentAction.AskUser(
                            reason = "模型尝试输入超长文本（$cpCount 字，超过安全上限 $MAX_INPUT_CODE_POINTS 字），为防止静默截断并在 submit=true 时自动发送残缺内容，已暂停请人工处理。",
                            category = SafetyCategory.UNKNOWN_TARGET
                        )
                    } else {
                        AgentAction.InputText(
                            elementId = id,
                            text = rawText,
                            submit = submit,
                            reason = reason.ifBlank { "在输入框输入「${takeCodePoints(rawText, 32)}」" }
                        )
                    }
                }
            }

            "scroll", "swipe" -> {
                val dirRaw = obj.optString("direction", obj.optString("dir", "down")).trim().lowercase()
                val dir = when (dirRaw) {
                    "up" -> ScrollDirection.UP
                    "left" -> ScrollDirection.LEFT
                    "right" -> ScrollDirection.RIGHT
                    else -> ScrollDirection.DOWN
                }
                AgentAction.Scroll(
                    direction = dir,
                    reason = reason.ifBlank { "向 ${dir.name} 滑动屏幕" }
                )
            }

            "back", "navigate_back" -> AgentAction.Back(reason = reason.ifBlank { "返回上一页" })

            "home", "go_home" -> AgentAction.Home(reason = reason.ifBlank { "回到手机桌面" })

            "open_app", "launch", "launch_app" -> {
                val pkg = obj.optString("package", obj.optString("package_name", "")).trim()
                val appName = obj.optString("app", obj.optString("app_name", "")).trim()
                if (pkg.isBlank() && appName.isBlank()) {
                    AgentAction.AskUser(reason = "open_app 缺少应用名称或包名")
                } else {
                    AgentAction.OpenApp(
                        appName = appName,
                        packageName = pkg,
                        reason = reason.ifBlank { "打开应用 ${appName.ifBlank { pkg }}" }
                    )
                }
            }

            "wait", "sleep" -> {
                val ms = obj.optLong("duration_ms", obj.optLong("ms", 1500L)).coerceIn(300L, 6000L)
                AgentAction.Wait(durationMs = ms, reason = reason.ifBlank { "等待页面加载 ${ms}ms" })
            }

            "ask_user", "pause", "handoff", "human" -> {
                val catStr = obj.optString("category", "").trim().uppercase()
                val category = runCatching { SafetyCategory.valueOf(catStr) }.getOrDefault(SafetyCategory.NONE)
                AgentAction.AskUser(
                    reason = reason.ifBlank { obj.optString("message", "需要你手动接管当前步骤") },
                    category = category
                )
            }

            "done", "finish", "complete", "completed" -> {
                val summary = obj.optString("summary", reason).ifBlank { "任务已完成" }
                AgentAction.Done(summary = summary)
            }

            else -> AgentAction.AskUser(reason = "收到未支持的动作类型「$actionType」，已暂停以防误操作")
        }
    }

    private fun resolveCoordinates(
        id: Int?,
        x: Int?,
        y: Int?,
        snapshot: ScreenSnapshot?
    ): Pair<Int, Int>? {
        if (id != null && snapshot != null) {
            val el = snapshot.findElement(id)
            if (el != null && el.bounds.isValid) {
                return el.bounds.centerX to el.bounds.centerY
            }
        }
        if (x != null && y != null && x >= 0 && y >= 0) {
            val maxW = snapshot?.width?.takeIf { it > 0 } ?: 10000
            val maxH = snapshot?.height?.takeIf { it > 0 } ?: 10000
            return x.coerceIn(0, maxW - 1) to y.coerceIn(0, maxH - 1)
        }
        return null
    }

    private fun optNullableInt(obj: JSONObject, key: String): Int? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val raw = obj.opt(key)
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
    }

    /** Extract the first balanced JSON object `{ ... }` from raw LLM output. */
    internal fun extractJsonObject(raw: String): String? {
        val text = raw.trim()
        val start = text.indexOf('{')
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escaped = false

        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }
}
