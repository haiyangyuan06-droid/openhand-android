package com.openhand.agent.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Abstraction for multimodal LLM decision calls. */
interface VisionLlmClient {
    suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?
    ): String
}

/**
 * OpenAI-compatible Chat Completions client supporting:
 * - Alibaba DashScope (Qwen-VL-Plus / Qwen2.5-VL)
 * - Google Gemini OpenAI-compatible endpoint (gemini-2.5-flash)
 * - OpenAI (gpt-4o-mini / gpt-4o)
 * - Zhipu GLM-4V / DeepSeek / local Ollama & vLLM
 */
class OpenAiCompatibleClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    httpClient: OkHttpClient = defaultHttpClient(),
    private val boundKeyOrigin: String = ""
) : VisionLlmClient {
    private val httpClient = httpClient.newBuilder().followRedirects(false).followSslRedirects(false).build()

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?
    ): String = withContext(Dispatchers.IO) {
        val ep = EndpointPolicy.parseEndpoint(baseUrl).getOrElse { err ->
            throw NonRetryableHttpException("接口地址安全校验未通过（仅支持合法 HTTPS 或本机回环地址）：${SecretRedactor.scrub(err.message.orEmpty(), apiKey)}")
        }
        if (!ep.isTransportAllowed) {
            throw NonRetryableHttpException("安全限制：仅本机回环（localhost / 127.0.0.1）允许明文 HTTP，公网及局域网地址必须使用 HTTPS（${ep.originKey}）")
        }
        if (apiKey.isNotBlank() && ep.originKey != boundKeyOrigin) {
            throw NonRetryableHttpException("安全拦截：当前密钥绑定的服务商源为 $boundKeyOrigin，拒绝跨源发送至 ${ep.originKey}")
        }
        val endpoint = "${ep.cleanBaseUrl}/chat/completions"
        val bodyJson = buildRequestPayload(systemPrompt, userPrompt, screenshotBase64)

        val requestBuilder = Request.Builder()
            .url(endpoint)
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA))
            .header("Content-Type", "application/json")

        if (apiKey.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${apiKey.trim()}")
        }

        var lastError: Exception? = null
        // Up to 2 attempts for transient 5xx / network glitches; never retry 4xx client/auth errors
        for (attempt in 1..2) {
            try {
                var shouldRetry = false
                httpClient.newCall(requestBuilder.build()).execute().use { resp ->
                    val respBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val msg = SecretRedactor.scrub(extractErrorMessage(respBody, resp.code), apiKey)
                        if (resp.code in 500..599 && attempt == 1) {
                            lastError = IOException(msg)
                            shouldRetry = true
                        } else {
                            throw NonRetryableHttpException(msg)
                        }
                    } else {
                        val assistant = extractAssistantText(respBody)
                        if (SecretRedactor.scrub(assistant, apiKey) != assistant) {
                            throw NonRetryableHttpException("模型响应包含疑似密钥，已停止，未执行")
                        }
                        return@withContext assistant
                    }
                }
                if (shouldRetry) continue
            } catch (e: NonRetryableHttpException) {
                throw e
            } catch (e: IOException) {
                val safeMsg = SecretRedactor.scrub(e.message ?: e::class.simpleName.orEmpty(), apiKey)
                lastError = IOException(safeMsg)
                if (attempt == 2) throw lastError!!
            }
        }
        throw lastError ?: IOException("大模型请求失败")
    }

    internal class NonRetryableHttpException(message: String) : IOException(message)

    internal fun buildRequestPayload(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?
    ): JSONObject {
        val messages = JSONArray()
        messages.put(
            JSONObject()
                .put("role", "system")
                .put("content", systemPrompt)
        )

        val userMsg = JSONObject().put("role", "user")
        if (screenshotBase64.isNullOrBlank()) {
            userMsg.put("content", userPrompt)
        } else {
            val parts = JSONArray()
            parts.put(JSONObject().put("type", "text").put("text", userPrompt))
            parts.put(
                JSONObject()
                    .put("type", "image_url")
                    .put(
                        "image_url",
                        JSONObject()
                            .put("url", "data:image/jpeg;base64,$screenshotBase64")
                            .put("detail", "low")
                    )
            )
            userMsg.put("content", parts)
        }
        messages.put(userMsg)

        return JSONObject()
            .put("model", model)
            .put("temperature", 0.1)
            .put("max_tokens", 300)
            .put("messages", messages)
    }

    private fun extractAssistantText(respBody: String): String {
        val root = JSONObject(respBody)
        val choices = root.optJSONArray("choices")
            ?: throw IOException("响应缺少 choices 字段")
        if (choices.length() == 0) {
            throw IOException("模型返回空 choices")
        }
        val msg = choices.getJSONObject(0).getJSONObject("message")
        val content = msg.opt("content")
        return when (content) {
            is String -> content.trim()
            is JSONArray -> {
                buildString {
                    for (i in 0 until content.length()) {
                        val item = content.optJSONObject(i)
                        if (item != null && item.optString("type") == "text") {
                            append(item.optString("text"))
                        }
                    }
                }.trim()
            }
            else -> throw IOException("无法解析模型返回内容")
        }
    }

    private fun extractErrorMessage(respBody: String, code: Int): String {
        return try {
            val err = JSONObject(respBody).optJSONObject("error")
            val detail = err?.optString("message").orEmpty()
            "大模型接口报错 HTTP $code${if (detail.isNotBlank()) ": $detail" else ""}"
        } catch (_: Exception) {
            "大模型接口报错 HTTP $code（非 JSON 错误响应）"
        }
    }
}

/**
 * Built-in deterministic offline demo model so users can test permissions,
 * floating HUD, and safety pauses without entering a paid API key first.
 */
class OfflineDemoLlmClient : VisionLlmClient {
    private var stepCounter = 0

    override suspend fun decideNextAction(
        systemPrompt: String,
        userPrompt: String,
        screenshotBase64: String?
    ): String {
        stepCounter++
        return when (stepCounter) {
            1 -> """{"action":"scroll","direction":"down","reason":"离线演练第1步：向下轻滑测试无障碍手势是否畅通"}"""
            2 -> """{"action":"wait","duration_ms":800,"reason":"离线演练第2步：确认页面稳定且未触发异常"}"""
            else -> """{"action":"done","summary":"离线演示完成！无障碍读取与手势通道正常，填入真实视觉模型 API Key 即可开始执行任意任务。"}"""
        }
    }
}
