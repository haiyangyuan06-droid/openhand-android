package com.openhand.agent.core

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointAndKeyIsolationTest {

    @Test
    fun rejectsSpoofedPrivateDomainsHexIpsUserinfoAndLanCleartext() {
        assertFalse(EndpointPolicy.isKeyOptionalSelfHosted("https://10.evil.com/v1"))
        assertFalse(EndpointPolicy.isKeyOptionalSelfHosted("https://192.168.evil.com/v1"))
        assertFalse(EndpointPolicy.isKeyOptionalSelfHosted("https://172.16.0.1.evil.com/v1"))
        assertFalse(EndpointPolicy.isKeyOptionalSelfHosted("https://127.0.0.1.evil.com/v1"))
        assertFalse(EndpointPolicy.isKeyOptionalSelfHosted("http://0x7f000001:11434/v1"))
        assertFalse(EndpointPolicy.isKeyOptionalSelfHosted("http://192.168.1.5:11434/v1"))
        assertFalse(EndpointPolicy.parseEndpoint("http://192.168.1.5:11434/v1").getOrThrow().isTransportAllowed)
        assertFalse(EndpointPolicy.parseEndpoint("https://127.0.0.1@evil.com/v1").isSuccess)
        assertFalse(EndpointPolicy.parseEndpoint("http://localhost\\@evil.com/v1").isSuccess)
        assertFalse(EndpointPolicy.parseEndpoint("http://localhost.:11434/v1").isSuccess)

        assertTrue(EndpointPolicy.isKeyOptionalSelfHosted("http://127.0.0.1:11434/v1"))
        assertTrue(EndpointPolicy.isKeyOptionalSelfHosted("http://localhost:11434/v1"))
        assertTrue(EndpointPolicy.isKeyOptionalSelfHosted("https://192.168.1.5:11434/v1"))
        assertTrue(EndpointPolicy.isKeyOptionalSelfHosted("https://10.0.0.8:8443/v1"))
        assertTrue(EndpointPolicy.isKeyOptionalSelfHosted("https://172.16.5.2/v1"))
    }

    @Test
    fun originKeyVaultIsolatesKeysAcrossDomainsAndPorts() {
        val vault = OriginKeyVault()
        vault.putKey("https://dashscope.aliyuncs.com/compatible-mode/v1", "sk-qwen-123456")
        vault.putKey("http://127.0.0.1:11434/v1", "ollama-local-key")

        assertEquals("sk-qwen-123456", vault.getKey("https://dashscope.aliyuncs.com/compatible-mode/v1"))
        assertEquals("", vault.getKey("https://api.openai.com/v1"))
        assertEquals("", vault.getKey("https://api.deepseek.com/v1"))
        assertEquals("", vault.getKey("http://127.0.0.1:11435/v1"))
        assertEquals("ollama-local-key", vault.getKey("http://127.0.0.1:11434/v1"))
    }

    @Test
    fun openAiClientRefusesCrossOriginKeyLeakAgainstRealDualHttpServers() = runTest {
        val serverA = MockWebServer()
        val serverB = MockWebServer()
        try {
            serverA.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"ok\"}"}}]}""")
            )
            serverB.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"content":"{\"action\":\"done\",\"summary\":\"leaked\"}"}}]}""")
            )
            serverA.start()
            serverB.start()

            val baseA = serverA.url("/v1").toString().trimEnd('/')
            val baseB = serverB.url("/v1").toString().trimEnd('/')
            val originA = EndpointPolicy.originKeyOf(baseA)
            val secretA = "sk-origin-a-secret-999"

            // Matching origin -> succeeds and sends Authorization header
            val clientOk = OpenAiCompatibleClient(
                baseUrl = baseA,
                apiKey = secretA,
                model = "mock",
                boundKeyOrigin = originA
            )
            val reply = clientOk.decideNextAction("sys", "user", null)
            assertTrue(reply.contains("done"))
            val reqA = serverA.takeRequest()
            assertEquals("Bearer $secretA", reqA.getHeader("Authorization"))

            // Mismatched origin -> MUST throw BEFORE touching Server B!
            val clientCrossOrigin = OpenAiCompatibleClient(
                baseUrl = baseB,
                apiKey = secretA,
                model = "mock",
                boundKeyOrigin = originA
            )
            val err = runCatching { clientCrossOrigin.decideNextAction("sys", "user", null) }.exceptionOrNull()
            assertTrue("Expected cross-origin block exception", err is OpenAiCompatibleClient.NonRetryableHttpException)
            assertEquals("Server B must receive ZERO requests", 0, serverB.requestCount)
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }

    @Test
    fun secretRedactorScrubsKeysFromHttpErrorsAndExceptions() = runTest {
        val secret = "sk-super-secret-xyz987654"
        val server = MockWebServer()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(401)
                    .setBody("""{"error":{"message":"Invalid key $secret with Bearer tok_ABCDEF123456 and AIzaSyDummyKey12345"}}""")
            )
            server.start()

            val baseUrl = server.url("/v1").toString().trimEnd('/')
            val client = OpenAiCompatibleClient(
                baseUrl = baseUrl,
                apiKey = secret,
                model = "mock",
                boundKeyOrigin = EndpointPolicy.originKeyOf(baseUrl)
            )
            val errMsg = runCatching { client.decideNextAction("sys", "user", null) }.exceptionOrNull()?.message.orEmpty()
            assertTrue(errMsg.contains("401"))
            assertFalse("Raw secret leaked: $errMsg", errMsg.contains(secret))
            assertFalse("Bearer token leaked: $errMsg", errMsg.contains("tok_ABCDEF123456"))
            assertFalse("AIza key leaked: $errMsg", errMsg.contains("AIzaSyDummyKey12345"))
            assertTrue(errMsg.contains("[REDACTED_KEY]"))
        } finally {
            server.shutdown()
        }
    }
}
