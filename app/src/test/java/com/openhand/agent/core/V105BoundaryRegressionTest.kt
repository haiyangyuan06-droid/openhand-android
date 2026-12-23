package com.openhand.agent.core

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceUntilIdle
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class V105BoundaryRegressionTest {
    @Test fun redirectsCannotSendSyntheticContentToSecondOrigin() = runTest {
        MockWebServer().use { first -> MockWebServer().use { second ->
            first.start(); second.start()
            first.enqueue(MockResponse().setResponseCode(307).setHeader("Location", second.url("/destination")))
            second.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"done"}}]}"""))
            val url = first.url("/v1").toString()
            val client = OpenAiCompatibleClient(url, "dummy-key-not-real", "mock", boundKeyOrigin = EndpointPolicy.originKeyOf(url))
            val result = runCatching { client.decideNextAction("synthetic", "synthetic task", "simulated image") }
            assertEquals("No second-origin request", 0, second.requestCount)
            assertTrue(result.isFailure)
        } }
    }

    @Test fun unboundNonemptyKeyFailsBeforeNetwork() = runTest {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"done"}}]}"""))
            val client = OpenAiCompatibleClient(server.url("/v1").toString(), "placeholder-key", "mock")
            assertTrue(runCatching { client.decideNextAction("sys", "synthetic", null) }.isFailure)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun failedOnlineExecutionCannotProceedToModelDone() = runTest {
        val screen = ScreenSnapshot("org.example.notes", "", 800, 1200,
            listOf(UiElement(1, text="Notes", bounds=Bounds(0,0,500,100), clickable=true)))
        var modelCalls = 0
        val ctrl = AgentController(
            capturer = object: ScreenCapturer { override suspend fun capture(includeScreenshot: Boolean) = screen },
            executor = object: ActionExecutor { override suspend fun execute(action: AgentAction, snapshot: ScreenSnapshot) = ExecutionResult(false, "Target refused action") },
            llmFactory = { object: VisionLlmClient {
                override suspend fun decideNextAction(systemPrompt:String,userPrompt:String,screenshotBase64:String?):String {
                    modelCalls++
                    return if (modelCalls == 1) """{"action":"click","id":1}""" else """{"action":"done","summary":"incorrect"}"""
                }
            } },
            scope=this, delayFn={}
        )
        val url = "https://mock.invalid/v1"
        ctrl.startTask("test", AgentConfig(baseUrl=url,apiKey="dummy",boundKeyOrigin=EndpointPolicy.originKeyOf(url),visionMode=VisionMode.TEXT_ONLY, strictSafetyMode=false))
        advanceUntilIdle()
        assertEquals(1, modelCalls)
        assertEquals(AgentRunStatus.PAUSED_FOR_USER,ctrl.state.value.status)
        ctrl.emergencyStop()
    }
}
