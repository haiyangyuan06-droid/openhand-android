package com.openhand.agent.core

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class OpenAiClientHttpTest {

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseUrl = server.url("/v1").toString().trimEnd('/')
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun sendsMultimodalBase64PayloadAndParsesReply() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"{\"action\":\"click\",\"id\":3}"}}]}""")
        )

        val client = OpenAiCompatibleClient(baseUrl, "sk-demo-key", "qwen-vl-plus", boundKeyOrigin = EndpointPolicy.originKeyOf(baseUrl))
        val reply = client.decideNextAction("SYS", "USER_PROMPT", "AAAA_JPEG_B64")

        assertEquals("""{"action":"click","id":3}""", reply)
        val recorded = server.takeRequest()
        assertEquals("Bearer sk-demo-key", recorded.getHeader("Authorization"))

        val reqJson = JSONObject(recorded.body.readUtf8())
        assertEquals("qwen-vl-plus", reqJson.getString("model"))
        val userContent = reqJson.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        assertEquals("image_url", userContent.getJSONObject(1).getString("type"))
        assertTrue(
            userContent.getJSONObject(1)
                .getJSONObject("image_url")
                .getString("url")
                .startsWith("data:image/jpeg;base64,AAAA_JPEG_B64")
        )
    }

    @Test
    fun sendsPlainStringContentWhenNoScreenshotProvided() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"{\"action\":\"back\"}"}}]}""")
        )

        val client = OpenAiCompatibleClient(baseUrl, "", "qwen2.5vl:7b")
        val reply = client.decideNextAction("SYS", "ONLY_TEXT", null)
        assertEquals("""{"action":"back"}""", reply)

        val recorded = server.takeRequest()
        val userMsg = JSONObject(recorded.body.readUtf8()).getJSONArray("messages").getJSONObject(1)
        assertEquals("ONLY_TEXT", userMsg.getString("content"))
    }

    @Test
    fun retriesOnceOnTransientHttp502AndSucceeds() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(502)
                .setBody("""{"error":{"message":"upstream gateway timeout"}}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""")
        )

        val client = OpenAiCompatibleClient(baseUrl, "sk-retry", "gemini-2.5-flash", boundKeyOrigin = EndpointPolicy.originKeyOf(baseUrl))
        val reply = client.decideNextAction("SYS", "PROMPT", null)
        assertEquals(2, server.requestCount)
        assertTrue(reply.contains("done"))
    }

    @Test
    fun throwsClearErrorOnHttp401WithoutRetrying() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"Incorrect API key provided"}}""")
        )

        val client = OpenAiCompatibleClient(baseUrl, "sk-bad", "gpt-4o-mini", boundKeyOrigin = EndpointPolicy.originKeyOf(baseUrl))
        var caught: IOException? = null
        try {
            client.decideNextAction("SYS", "PROMPT", null)
        } catch (e: IOException) {
            caught = e
        }
        assertEquals(1, server.requestCount)
        assertTrue(caught != null && caught.message!!.contains("HTTP 401") && caught.message!!.contains("Incorrect API key"))
    }

    @Test
    fun parsesMultipartArrayResponseContent() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":[{"type":"text","text":"{\"action\":\"scroll\",\"direction\":\"down\"}"}]}}]}""")
        )

        val client = OpenAiCompatibleClient(baseUrl, "sk-arr", "gpt-4o-mini", boundKeyOrigin = EndpointPolicy.originKeyOf(baseUrl))
        val reply = client.decideNextAction("SYS", "PROMPT", null)
        val parsed = ActionParser.parse(reply)
        assertTrue(parsed is AgentAction.Scroll)
        assertEquals(ScrollDirection.DOWN, (parsed as AgentAction.Scroll).direction)
    }

    @Test
    fun refusesPublicPlaintextHttpEndpointToProtectApiKey() = runBlocking {
        val client = OpenAiCompatibleClient("http://api.example.com/v1", "sk-secret", "gpt-4o-mini")
        var caught: IOException? = null
        try {
            client.decideNextAction("SYS", "PROMPT", null)
        } catch (e: IOException) {
            caught = e
        }
        assertTrue(caught != null && caught.message!!.contains("HTTPS"))
    }

    @Test
    fun refusesPlaintextLanHttpToMatchNetworkSecurityConfig() = runBlocking {
        val client = OpenAiCompatibleClient("http://192.168.1.100:11434/v1", "", "qwen2.5vl:7b")
        var caught: IOException? = null
        try {
            client.decideNextAction("SYS", "PROMPT", null)
        } catch (e: IOException) {
            caught = e
        }
        assertTrue("LAN plaintext HTTP must match network_security_config.xml", caught != null && caught.message!!.contains("HTTPS"))
    }

    @Test
    fun refusesUserinfoLoopbackBypassUrl() = runBlocking {
        val client = OpenAiCompatibleClient("http://127.0.0.1:80@evil.example.com/v1", "sk-secret", "gpt-4o-mini")
        var caught: IOException? = null
        try {
            client.decideNextAction("SYS", "PROMPT", null)
        } catch (e: IOException) {
            caught = e
        }
        assertTrue("Userinfo @ bypass URL MUST be refused", caught != null && caught.message!!.contains("HTTPS"))
    }
}
