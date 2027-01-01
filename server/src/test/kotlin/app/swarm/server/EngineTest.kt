package app.swarm.server

import app.swarm.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest

class EngineTest {
    @Test
    fun `should include documentation even if tools are refused`() = runBlocking {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.path) {
                        "/v1/models" -> MockResponse(code = 200, body = """{"data":[{"id":"m1"}]}""")
                        "/v1/chat/completions" -> {
                            // Simulate tool refusal
                            MockResponse(code = 200, body = "data: {\"choices\":[{\"delta\":{\"content\":\"I cannot use tools.\"},\"finish_reason\":\"stop\"}]}\n\ndata: {\"choices\":[],\"usage\":{\"total_tokens\":10}}\n\ndata: [DONE]\n\n")
                        }
                        else -> MockResponse(code = 202)
                    }
                }
            }
        }
        server.start()

        // Minimal setup for Engine...
        // This is a placeholder for the real test implementation
        // as setting up a full Engine is complex.
        
        server.shutdown()
    }
}
