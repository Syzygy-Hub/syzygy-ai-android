package com.syzygy.ai

import com.syzygy.ai.agents.Agent
import com.syzygy.ai.contracts.AICancellationException
import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.agents.AgentRequest
import com.syzygy.ai.contracts.agents.AgentResult
import com.syzygy.ai.contracts.agents.AgentStepStatus
import com.syzygy.ai.contracts.agents.AgentStopReason
import com.syzygy.ai.contracts.agents.AgentTool
import com.syzygy.ai.contracts.agents.ToolResult
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.llm.ToolChoice
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One test per case of the shared `conformance/ai.json`, named with the case id. */
class ConformanceTest {
    private fun sent(request: LLMRequest): Map<String, JSONValue> {
        val transport = StubTransport()
        blocking { com.syzygy.ai.providers.OpenAICompatibleProvider(config(), transport).complete(request) }
        return transport.body()
    }

    private fun config(baseUrl: String = "https://example.com/v1") =
        com.syzygy.ai.providers.OpenAICompatibleConfig(
            baseUrl,
        )

    private fun sentContent(vararg parts: ContentPart): JSONValue {
        val body = sent(LLMRequest(listOf(LLMMessage(Role.USER, parts.toList())), "m"))
        return body["messages"]!!.arrayOrNull!![0].objectOrNull!!["content"]!!
    }

    @Test
    fun `key-absent sends no Authorization header`() {
        FakeServer { respond(200, completion()) }.use { server ->
            blocking { provider(server.baseUrl, key = null).complete(request()) }
            blocking { provider(server.baseUrl, key = "").complete(request()) }
            assertTrue(server.requests.none { "authorization" in it.headers })
        }
    }

    @Test
    fun `insecure-http is rejected without a request`() {
        val transport = StubTransport()
        val insecure = com.syzygy.ai.providers.OpenAICompatibleProvider(config("http://example.com/v1"), transport)
        assertEquals("invalid_request", failure { insecure.complete(request()) }.code)
        assertEquals("invalid_request", failure { insecure.stream(request()).toList() }.code)
        assertEquals(0, transport.requests.size)
    }

    @Test
    fun `loopback-http is allowed`() {
        for (host in listOf("localhost", "127.0.0.1", "[::1]")) {
            val transport = StubTransport()
            val local = com.syzygy.ai.providers.OpenAICompatibleProvider(config("http://$host/v1/"), transport)
            blocking { local.complete(request()) }
            assertEquals("http://$host/v1/chat/completions", transport.requests.single().url)
        }
    }

    @Test
    fun `multi-part content is sent as an array`() {
        val content =
            sentContent(ContentPart.Text("look"), ContentPart.Image(data = "AAAA", mimeType = "image/png"))
        assertEquals(
            JSONValue.parse(
                """[{"type":"text","text":"look"},""" +
                    """{"type":"image_url","image_url":{"url":"data:image/png;base64,AAAA"}}]""",
            ),
            content,
        )
    }

    @Test
    fun `tool-choice-named is sent as a function object`() {
        val body = sent(request().copy(toolChoice = ToolChoice.Tool("add")))
        assertEquals(JSONValue.parse("""{"type":"function","function":{"name":"add"}}"""), body["tool_choice"])
    }

    @Test
    fun `thinking-not-sent`() {
        val content = sentContent(ContentPart.Thinking("secret plan", "sig"), ContentPart.Text("hello"))
        assertEquals(JSONValue.StringValue("hello"), content)
    }

    @Test
    fun `unknown-finish keeps the raw reason`() {
        val transport = StubTransport(pieces = listOf(completion(finishReason = "weird")))
        val response =
            blocking { com.syzygy.ai.providers.OpenAICompatibleProvider(config(), transport).complete(request()) }
        assertEquals(FinishReason.UNKNOWN, response.finishReason)
        assertEquals("weird", response.rawFinishReason)
    }

    private fun parsedCall(arguments: String): ToolCall {
        val transport = StubTransport(pieces = listOf(toolCallCompletion("add" to arguments)))
        val provider = com.syzygy.ai.providers.OpenAICompatibleProvider(config(), transport)
        return blocking { provider.complete(request()) }.toolCalls.single()
    }

    @Test
    fun `bad-arguments are reported as invalid`() {
        val call = parsedCall("{oops")
        assertTrue(call.arguments.isEmpty())
        assertEquals("{oops", call.invalidArguments)
    }

    @Test
    fun `empty-arguments are an empty object`() {
        val call = parsedCall("")
        assertTrue(call.arguments.isEmpty())
        assertNull(call.invalidArguments)
    }

    private fun events(handler: FakeServer.Exchange.() -> Unit): List<LLMStreamEvent> =
        FakeServer {
            startStream()
            handler()
        }.use { server -> blocking { provider(server.baseUrl).stream(request()).toList() } }

    private fun FakeServer.Exchange.finish(reason: String = "stop") {
        data(delta("{}", reason))
        data("[DONE]")
        endStream()
    }

    @Test
    fun `done-once-last`() {
        val events =
            events {
                data(delta("""{"content":"Hel"}"""))
                data(delta("""{"content":"lo"}"""))
                finish()
            }
        assertEquals(1, events.count { it is LLMStreamEvent.Done })
        val done = events.last() as LLMStreamEvent.Done
        assertEquals("Hello", done.response.content)
        assertEquals("Hello", events.filterIsInstance<LLMStreamEvent.TextDelta>().joinToString("") { it.text })
    }

    @Test
    fun `parallel-tools are kept apart and end in index order`() {
        fun call(
            index: Int,
            fields: String,
        ) = delta("""{"tool_calls":[{"index":$index,$fields}]}""")
        val events =
            events {
                data(call(1, """"id":"b","function":{"name":"mul","arguments":"{\"x\":"}"""))
                data(call(0, """"id":"a","function":{"name":"add","arguments":"{\"y\":"}"""))
                data(call(1, """"function":{"arguments":"2}"}"""))
                data(call(0, """"function":{"arguments":"1}"}"""))
                finish("tool_calls")
            }
        val ends = events.filterIsInstance<LLMStreamEvent.ToolCallEnd>()
        assertEquals(listOf(0, 1), ends.map { it.index })
        assertEquals(mapOf("y" to JSONValue.Number(1.0)), ends[0].toolCall.arguments)
        assertEquals(mapOf("x" to JSONValue.Number(2.0)), ends[1].toolCall.arguments)
        val done = events.last() as LLMStreamEvent.Done
        assertEquals(ends.map { it.toolCall }, done.response.toolCalls)
        assertEquals(FinishReason.TOOL_CALL, done.response.finishReason)
        assertEquals(2, events.count { it is LLMStreamEvent.ToolCallStart })
    }

    @Test
    fun `split-chunks mid line and mid character`() {
        val line = "data: ${delta("""{"content":"héllo 🌍"}""")}\r\n\r\n".toByteArray()
        val events =
            events {
                for (byte in line) {
                    chunk(byteArrayOf(byte))
                    Thread.sleep(1)
                }
                finish()
            }
        assertEquals("héllo 🌍", (events.last() as LLMStreamEvent.Done).response.content)
    }

    @Test
    fun `interrupted stream throws without Done`() {
        for (clean in listOf(true, false)) {
            val seen = mutableListOf<LLMStreamEvent>()
            FakeServer {
                startStream()
                data(delta("""{"content":"Hel"}"""))
                if (clean) endStream()
            }.use { server ->
                val error = failure { provider(server.baseUrl).stream(request()).collect { seen.add(it) } }
                assertEquals("stream_interrupted", error.code)
                assertEquals(0, seen.count { it is LLMStreamEvent.Done })
            }
        }
    }

    @Test
    fun `usage is emitted and kept on the response`() {
        var body = ""
        FakeServer {
            body = it.body
            startStream()
            data(delta("""{"content":"a"}""", "stop"))
            data(
                """{"choices":[],"usage":{"prompt_tokens":4,"completion_tokens":6,"total_tokens":10,""" +
                    """"prompt_tokens_details":{"cached_tokens":1},""" +
                    """"completion_tokens_details":{"reasoning_tokens":2}}}""",
            )
            data("[DONE]")
            endStream()
        }.use { server ->
            val events = blocking { provider(server.baseUrl).stream(request()).toList() }
            val usage = TokenUsage(4, 6, 10, 1, 2)
            assertEquals(usage, events.filterIsInstance<LLMStreamEvent.Usage>().single().tokenUsage)
            assertEquals(usage, (events.last() as LLMStreamEvent.Done).response.tokenUsage)
            assertTrue("\"stream_options\":{\"include_usage\":true}" in body)
        }
    }

    private fun httpFailure(
        status: Int,
        body: String = """{"error":{"message":"no"}}""",
        headers: Map<String, String> = emptyMap(),
    ): AIError =
        FakeServer { respond(status, body, headers) }.use { server ->
            val error = failure { provider(server.baseUrl).complete(request()) }
            val streamed = failure { provider(server.baseUrl).stream(request()).toList() }
            assertEquals(error.code, streamed.code)
            assertEquals(error.status, streamed.status)
            assertEquals(error.retryAfterMs, streamed.retryAfterMs)
            assertEquals(2, server.requests.size, "no retries and no followed redirects")
            error
        }

    @Test
    fun `unauthorized maps to authentication`() {
        val error = httpFailure(401)
        assertEquals("authentication", error.code)
        assertEquals(401, error.status)
    }

    @Test
    fun `rate-limited carries retryAfterMs`() {
        val error = httpFailure(429, headers = mapOf("Retry-After" to "2"))
        assertEquals("rate_limited", error.code)
        assertEquals(2000L, error.retryAfterMs)
    }

    @Test
    fun `context-length is recognised from the error code`() {
        val error = httpFailure(400, """{"error":{"code":"context_length_exceeded","message":"too long"}}""")
        assertEquals("context_length_exceeded", error.code)
    }

    @Test
    fun `server error maps to provider`() {
        val error = httpFailure(503)
        assertEquals("provider", error.code)
        assertEquals(503, error.status)
    }

    @Test
    fun `redirect is not followed`() {
        FakeServer { respond(200, completion()) }.use { target ->
            val error = httpFailure(302, "", mapOf("Location" to "${target.baseUrl}/chat/completions"))
            assertEquals("provider", error.code)
            assertTrue(target.requests.isEmpty())
        }
    }

    @Test
    fun `bad-body maps to invalid_response`() {
        FakeServer { respond(200, "nope") }.use { server ->
            assertEquals("invalid_response", failure { provider(server.baseUrl).complete(request()) }.code)
        }
    }

    private val toolRuns = AtomicInteger()

    private fun tool(
        requiresApproval: Boolean = false,
        timeoutMs: Long = 30_000,
        body: suspend () -> ToolResult = { ToolResult("3") },
    ) = AgentTool("add", "Adds numbers", emptyMap(), requiresApproval, timeoutMs) {
        toolRuns.incrementAndGet()
        body()
    }

    private val callsAdd =
        LLMResponse(
            content = "",
            toolCalls = listOf(ToolCall("c1", "add", emptyMap())),
            finishReason = FinishReason.TOOL_CALL,
            tokenUsage = TokenUsage(1, 1, 2),
        )

    /** A model that asks for [first] once and then answers. */
    private fun once(first: LLMResponse = callsAdd) =
        ScriptedProvider { request ->
            if (request.messages.any { it.role == Role.TOOL }) {
                LLMResponse(content = "done", finishReason = FinishReason.STOP, tokenUsage = TokenUsage(2, 1, 3))
            } else {
                first
            }
        }

    private fun agentRun(
        request: AgentRequest,
        provider: ScriptedProvider = once(),
        approve: (suspend (ToolCall) -> Boolean)? = null,
    ): AgentResult = blocking { Agent(provider, "m", approve = approve).run(request) }

    private fun assertContinues(
        result: AgentResult,
        status: AgentStepStatus,
    ) {
        assertEquals(status, result.steps.single().status)
        assertEquals(AgentStopReason.COMPLETED, result.stopReason)
        assertEquals("done", result.finalAnswer)
    }

    @Test
    fun `round-trip runs the tool and completes`() {
        val result = agentRun(AgentRequest("add", listOf(tool())))
        assertContinues(result, AgentStepStatus.OK)
        assertEquals(1, result.steps.size)
        assertEquals(TokenUsage(3, 2, 5), result.tokenUsage)
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT), result.messages.map { it.role })
    }

    @Test
    fun `max-steps skips the calls of the last step`() {
        val result = agentRun(AgentRequest("add", listOf(tool()), maxSteps = 1), ScriptedProvider { callsAdd })
        assertEquals(AgentStopReason.MAX_STEPS, result.stopReason)
        assertEquals(AgentStepStatus.SKIPPED, result.steps.single().status)
        assertEquals(0, toolRuns.get())
        assertTrue(result.messages.last().toolCallResult!!.isError)
    }

    @Test
    fun `token-limit stops before running tools`() {
        val request = AgentRequest("add", listOf(tool()), maxTotalTokens = 1)
        val result = agentRun(request, ScriptedProvider { callsAdd })
        assertEquals(AgentStopReason.TOKEN_LIMIT, result.stopReason)
        assertEquals(0, toolRuns.get())
        assertEquals("c1", result.messages.last().toolCallResult!!.toolCallId)
    }

    @Test
    fun `denied tool is not run and the loop continues`() {
        val request = AgentRequest("add", listOf(tool(requiresApproval = true)))
        assertContinues(agentRun(request, approve = { false }), AgentStepStatus.DENIED)
        assertContinues(agentRun(request, approve = null), AgentStepStatus.DENIED)
        assertEquals(0, toolRuns.get())
    }

    @Test
    fun `unknown-tool is reported to the model`() {
        val missing = callsAdd.copy(toolCalls = listOf(ToolCall("c1", "missing", emptyMap())))
        assertContinues(agentRun(AgentRequest("add", listOf(tool())), once(missing)), AgentStepStatus.NOT_FOUND)
    }

    @Test
    fun `tool-throws without leaking the exception text`() {
        val provider = once()
        val result = agentRun(AgentRequest("add", listOf(tool { error("secret detail") })), provider)
        assertContinues(result, AgentStepStatus.ERROR)
        val sentBack = provider.requests.last().messages.last()
        assertEquals("Tool execution failed", sentBack.toolCallResult!!.content)
        assertFalse(provider.requests.last().messages.any { "secret detail" in it.toString() })
    }

    @Test
    fun `tool-timeout is reported to the model`() {
        val slow =
            tool(timeoutMs = 10) {
                delay(500)
                ToolResult("late")
            }
        assertContinues(agentRun(AgentRequest("add", listOf(slow))), AgentStepStatus.TIMEOUT)
    }

    @Test
    fun `cancel stops the run`() {
        // A cancellation coming from the provider or transport is reported as AIError.
        val internal = ScriptedProvider { throw CancellationException("stopped") }
        assertEquals("cancelled", failure { Agent(internal, "m").run(AgentRequest("hi")) }.code)

        // Cancelling the caller's coroutine throws a CancellationException that carries the same code.
        blocking {
            val started = CompletableDeferred<Unit>()
            var thrown: Throwable? = null
            val waiting =
                ScriptedProvider {
                    started.complete(Unit)
                    awaitCancellation()
                }
            val job =
                launch {
                    try {
                        Agent(waiting, "m").run(AgentRequest("hi"))
                    } catch (e: Throwable) {
                        thrown = e
                        throw e
                    }
                }
            started.await()
            job.cancel()
            job.join()
            assertEquals("cancelled", (thrown as AICancellationException).code)
        }
    }
}
