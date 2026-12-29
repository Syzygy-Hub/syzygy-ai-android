package com.syzygy.ai

import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.ResponseFormat
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.llm.ToolCallResult
import com.syzygy.ai.contracts.llm.ToolDefinition
import com.syzygy.ai.providers.OpenAICompatibleConfig
import com.syzygy.ai.providers.OpenAICompatibleProvider
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

class ProviderTest {
    @Test
    fun `complete sends the request and reads the response`() {
        FakeServer {
            respond(200, completion("hello", extra = ""","reasoning_content":"hmm""""))
        }.use { server ->
            val response = blocking { provider(server.baseUrl + "/").complete(request()) }
            assertEquals("hello", response.content)
            assertEquals(ContentPart.Thinking("hmm"), response.parts.first())
            assertEquals(5, response.tokenUsage?.totalTokens)
            assertEquals("m1", response.modelName)
            assertEquals("r1", response.id)
            assertEquals("openai-compatible", response.providerName)
            val received = server.requests.single()
            assertEquals("POST /v1/chat/completions HTTP/1.1", received.requestLine)
            assertEquals("Bearer sk-test-key", received.headers["authorization"])
            assertEquals("""{"model":"m","messages":[{"role":"user","content":"hi"}]}""", received.body)
        }
    }

    @Test
    fun `every request field is mapped`() {
        val transport = StubTransport()
        val config =
            OpenAICompatibleConfig(
                "https://example.com/v1",
                headers = mapOf("X-App" to "demo"),
                maxTokensField = "max_completion_tokens",
            )
        val request =
            LLMRequest(
                messages =
                    listOf(
                        LLMMessage(Role.SYSTEM, "be brief"),
                        LLMMessage(Role.USER, listOf(ContentPart.File("AA", "application/pdf", "a.pdf"))),
                        LLMMessage(Role.ASSISTANT, emptyList(), listOf(ToolCall.parse("c1", "add", """{"a":1}"""))),
                        LLMMessage(Role.TOOL, "3", toolCallResult = ToolCallResult("c1", "3")),
                    ),
                model = "m",
                temperature = 0.5,
                maxTokens = 7,
                topP = 0.9,
                stopSequences = listOf("END"),
                tools = listOf(ToolDefinition("add", "Adds", mapOf("type" to JSONValue.StringValue("object")))),
                responseFormat = ResponseFormat.JsonSchema("answer", emptyMap(), strict = true),
            )
        blocking { OpenAICompatibleProvider(config, transport).complete(request) }
        val expected =
            """{"model":"m","messages":[{"role":"system","content":"be brief"},""" +
                """{"role":"user","content":[{"type":"file","file":{"filename":"a.pdf",""" +
                """"file_data":"data:application/pdf;base64,AA"}}]},""" +
                """{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function",""" +
                """"function":{"name":"add","arguments":"{\"a\":1}"}}]},""" +
                """{"role":"tool","tool_call_id":"c1","content":"3"}],""" +
                """"temperature":0.5,"top_p":0.9,"stop":["END"],"max_completion_tokens":7,""" +
                """"tools":[{"type":"function","function":{"name":"add","description":"Adds",""" +
                """"parameters":{"type":"object"}}}],""" +
                """"response_format":{"type":"json_schema","json_schema":{"name":"answer","schema":{},""" +
                """"strict":true}}}"""
        assertEquals(expected, transport.requests.single().body.toString(Charsets.UTF_8))
        assertEquals("demo", transport.requests.single().headers["X-App"])
    }

    @Test
    fun `the key supplier is read on every request`() {
        var count = 0
        val transport = StubTransport()
        val config = OpenAICompatibleConfig("https://example.com/v1", apiKey = { "key-${++count}" })
        val provider = OpenAICompatibleProvider(config, transport)
        repeat(2) { blocking { provider.complete(request()) } }
        assertEquals(listOf("Bearer key-1", "Bearer key-2"), transport.requests.map { it.headers["Authorization"] })
    }

    @Test
    fun `insecure http can be allowed explicitly`() {
        val transport = StubTransport()
        val config = OpenAICompatibleConfig("http://example.com/v1", allowInsecureHttp = true)
        blocking { OpenAICompatibleProvider(config, transport).complete(request()) }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `errors never contain the key`() {
        FakeServer { respond(400, """{"error":{"message":"bad key sk-test-key"}}""") }.use { server ->
            val error = failure { provider(server.baseUrl).complete(request()) }
            assertEquals("HTTP 400: bad key [redacted]", error.message)
        }
        val error = failure { provider("https://example.com/v1", key = "sk-secret\nx").complete(request()) }
        assertEquals("invalid_request", error.code)
        assertFalse("sk-secret" in error.toString())
        assertNull(error.cause)
    }

    @Test
    fun `status codes map to error codes`() {
        val expected =
            mapOf(
                403 to "permission_denied",
                404 to "not_found",
                408 to "timeout",
                422 to "invalid_request",
                500 to "provider",
                307 to "provider",
            )
        for ((status, code) in expected) {
            val provider =
                OpenAICompatibleProvider(OpenAICompatibleConfig("https://x.test/v1"), StubTransport(status, listOf("")))
            assertEquals(code, failure { provider.complete(request()) }.code, "HTTP $status")
        }
    }

    @Test
    fun `an HTTP date in Retry-After becomes a delay`() {
        val date = "Wed, 21 Oct 2037 07:28:00 GMT"
        val transport = StubTransport(429, listOf(""), mapOf("retry-after" to date))
        val provider = OpenAICompatibleProvider(OpenAICompatibleConfig("https://x.test/v1"), transport)
        assertTrue(failure { provider.complete(request()) }.retryAfterMs!! > 0)
    }

    @Test
    fun `an unreachable server is a network error`() {
        val port = ServerSocket(0).use { it.localPort }
        val error = failure { provider("http://127.0.0.1:$port/v1").complete(request()) }
        assertEquals("network", error.code)
        assertTrue(error.cause != null)
    }

    @Test
    fun `a slow server times out and is disconnected`() {
        for (streaming in listOf(false, true)) {
            FakeServer { awaitDisconnect() }.use { server ->
                val provider = provider(server.baseUrl, timeoutMs = 300)
                val error =
                    failure {
                        if (streaming) provider.stream(request()).toList() else provider.complete(request())
                    }
                assertEquals("timeout", error.code)
                assertTrue(server.awaitDisconnected())
            }
        }
    }

    @Test
    fun `a stream that goes quiet times out`() {
        FakeServer {
            startStream()
            data(delta("""{"content":"a"}"""))
            awaitDisconnect()
        }.use { server ->
            val error = failure { provider(server.baseUrl, timeoutMs = 300).stream(request()).toList() }
            assertEquals("timeout", error.code)
            assertTrue(server.awaitDisconnected())
        }
    }

    @Test
    fun `request timeoutMs overrides the provider timeout`() {
        FakeServer { awaitDisconnect() }.use { server ->
            val error = failure { provider(server.baseUrl).complete(request().copy(timeoutMs = 200)) }
            assertEquals("timeout", error.code)
        }
    }

    @Test
    fun `cancelling complete disconnects`() = cancels(headersFirst = false, streaming = false)

    @Test
    fun `cancelling complete while reading the body disconnects`() = cancels(headersFirst = true, streaming = false)

    @Test
    fun `cancelling a stream before headers disconnects`() = cancels(headersFirst = false, streaming = true)

    @Test
    fun `cancelling a stream mid body disconnects`() = cancels(headersFirst = true, streaming = true)

    private fun cancels(
        headersFirst: Boolean,
        streaming: Boolean,
    ) {
        FakeServer {
            if (headersFirst) {
                startStream()
                data(delta("""{"content":"a"}"""))
                pingUntilDisconnect()
            } else {
                awaitDisconnect()
            }
        }.use { server ->
            blocking {
                val provider = provider(server.baseUrl)
                val job =
                    launch {
                        if (streaming) provider.stream(request()).collect() else provider.complete(request())
                    }
                while (server.requests.isEmpty()) delay(10)
                delay(200)
                val elapsed = measureTime { job.cancel().also { job.join() } }
                assertTrue(elapsed.inWholeMilliseconds < 2000, "cancel took $elapsed")
            }
            assertTrue(server.awaitDisconnected(), "server did not see the connection close")
        }
    }

    @Test
    fun `taking only the first event disconnects`() {
        FakeServer {
            startStream()
            data(delta("""{"content":"a"}"""))
            pingUntilDisconnect()
        }.use { server ->
            val first = blocking { provider(server.baseUrl).stream(request()).first() }
            assertEquals(LLMStreamEvent.TextDelta("a"), first)
            assertTrue(server.awaitDisconnected())
        }
    }

    @Test
    fun `a caller's own timeout is not turned into an AIError`() {
        FakeServer { awaitDisconnect() }.use { server ->
            val result = blocking { withTimeoutOrNull(200) { provider(server.baseUrl).complete(request()) } }
            assertNull(result)
        }
    }

    @Test
    fun `an exception thrown by the collector is passed through`() {
        val transport = StubTransport(pieces = listOf("data: ${delta("""{"content":"a"}""", "stop")}\n\n"))
        val provider = OpenAICompatibleProvider(OpenAICompatibleConfig("https://x.test/v1"), transport)
        assertFailsWith<IllegalStateException> { blocking { provider.stream(request()).collect { error("boom") } } }
    }

    @Test
    fun `a stream may close after the finish reason without DONE`() {
        for (terminated in listOf(true, false)) {
            FakeServer {
                startStream()
                chunk(": keep-alive\n\nevent: x\n")
                data(delta("""{"reasoning":"why"}"""))
                data(delta("""{"content":"a"}""", "length"))
                if (terminated) endStream()
            }.use { server ->
                val events = blocking { provider(server.baseUrl).stream(request()).toList() }
                assertEquals(LLMStreamEvent.ThinkingDelta("why"), events.first())
                assertEquals("a", (events.last() as LLMStreamEvent.Done).response.content)
            }
        }
    }

    @Test
    fun `tool name arriving late and a missing id are handled`() {
        val pieces =
            listOf(
                "data: ${delta("""{"tool_calls":[{"index":0,"function":{"arguments":"{}"}}]}""")}\n",
                "data: ${delta("""{"tool_calls":[{"index":0,"function":{"name":"add"}}]}""", "tool_calls")}\n",
            )
        val config = OpenAICompatibleConfig("https://x.test/v1")
        val events =
            blocking { OpenAICompatibleProvider(config, StubTransport(pieces = pieces)).stream(request()).toList() }
        assertEquals(
            listOf(
                LLMStreamEvent.ToolCallStart(0, "call_0", "add"),
                LLMStreamEvent.ToolCallDelta(0, "{}"),
                LLMStreamEvent.ToolCallEnd(0, ToolCall("call_0", "add", emptyMap())),
            ),
            events.dropLast(1),
        )
    }

    @Test
    fun `an error object in a stream throws provider`() {
        FakeServer {
            startStream()
            data("""{"error":{"message":"overloaded"}}""")
            endStream()
        }.use { server ->
            val error = failure { provider(server.baseUrl).stream(request()).toList() }
            assertEquals("provider", error.code)
            assertEquals("overloaded", error.message)
        }
    }

    @Test
    fun `a caller's Authorization header stays unless there is a key`() {
        for ((key, expected) in listOf(null to "Basic abc", "" to "Basic abc", "k1234" to "Bearer k1234")) {
            val transport = StubTransport()
            val config =
                OpenAICompatibleConfig(
                    "https://x.test/v1",
                    apiKey = { key },
                    headers = mapOf("authorization" to "Basic abc"),
                )
            blocking { OpenAICompatibleProvider(config, transport).complete(request()) }
            val sent = transport.requests.single().headers.filterKeys { it.equals("authorization", ignoreCase = true) }
            assertEquals(listOf(expected), sent.values.toList())
        }
    }

    @Test
    fun `events received before an error are delivered`() {
        for (tail in listOf("data: {\"error\":{\"message\":\"x\"}}\n\n", "data: nope\n\n", "")) {
            val seen = mutableListOf<LLMStreamEvent>()
            FakeServer {
                startStream()
                chunk("data: ${delta("""{"content":"a"}""")}\n\n$tail")
            }.use { server ->
                failure { provider(server.baseUrl).stream(request()).collect { seen.add(it) } }
            }
            assertEquals(listOf<LLMStreamEvent>(LLMStreamEvent.TextDelta("a")), seen)
        }
    }

    @Test
    fun `an idle connection after the finish reason still ends with Done`() {
        FakeServer {
            startStream()
            data(delta("""{"content":"a"}""", "stop"))
            awaitDisconnect()
        }.use { server ->
            val events = blocking { provider(server.baseUrl, timeoutMs = 300).stream(request()).toList() }
            assertTrue(events.last() is LLMStreamEvent.Done)
        }
    }

    @Test
    fun `a 2xx stream response that is not SSE is invalid`() {
        for (body in listOf(completion(), "<html></html>", "")) {
            FakeServer { respond(200, body) }.use { server ->
                val error = failure { provider(server.baseUrl).stream(request()).toList() }
                assertEquals("invalid_response", error.code, body)
            }
        }
    }

    @Test
    fun `context length code is ignored on statuses with their own meaning`() {
        val body = """{"error":{"code":"context_length_exceeded"}}"""
        val expected =
            mapOf(
                401 to "authentication",
                403 to "permission_denied",
                404 to "not_found",
                408 to "timeout",
                429 to "rate_limited",
                413 to "context_length_exceeded",
                500 to "provider",
            )
        for ((status, code) in expected) {
            val config = OpenAICompatibleConfig("https://x.test/v1")
            val provider = OpenAICompatibleProvider(config, StubTransport(status, listOf(body)))
            assertEquals(code, failure { provider.complete(request()) }.code, "HTTP $status")
        }
    }

    @Test
    fun `a file without a filename is sent without one`() {
        val transport = StubTransport()
        val message = LLMMessage(Role.USER, listOf(ContentPart.File("AA", "text/plain")))
        val config = OpenAICompatibleConfig("https://x.test/v1")
        blocking { OpenAICompatibleProvider(config, transport).complete(LLMRequest(listOf(message), "m")) }
        assertFalse("filename" in transport.requests.single().body.toString(Charsets.UTF_8))
    }

    @Test
    fun `a tool round trip through the default transport`() {
        FakeServer { received ->
            val answered = "\"role\":\"tool\"" in received.body
            respond(200, if (answered) completion("3 it is") else toolCallCompletion("add" to """{"a":1,"b":2}"""))
        }.use { server ->
            val add =
                com.syzygy.ai.contracts.agents.AgentTool("add", "Adds", emptyMap()) { arguments ->
                    val sum = arguments.getValue("a").intOrNull!! + arguments.getValue("b").intOrNull!!
                    com.syzygy.ai.contracts.agents.ToolResult(sum.toString())
                }
            val result =
                blocking {
                    async {
                        com.syzygy.ai.agents.Agent(provider(server.baseUrl), "m", systemPrompt = "sys")
                            .run(com.syzygy.ai.contracts.agents.AgentRequest("add 1 and 2", listOf(add)))
                    }.await()
                }
            assertEquals("3 it is", result.finalAnswer)
            assertTrue("""{"role":"tool","tool_call_id":"c0","content":"3"}""" in server.requests[1].body)
            assertTrue("""{"role":"system","content":"sys"}""" in server.requests[1].body)
            assertFalse(result.messages.any { it.role == Role.SYSTEM })
        }
    }
}
