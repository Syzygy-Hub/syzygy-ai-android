package com.syzygy.ai

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.rag.RAGOptions
import com.syzygy.ai.memory.words
import com.syzygy.ai.providers.ClaudeConfig
import com.syzygy.ai.providers.ClaudeProvider
import com.syzygy.ai.providers.CustomLLMProvider
import com.syzygy.ai.providers.CustomProviderSpec
import com.syzygy.ai.providers.CustomRequest
import com.syzygy.ai.providers.CustomStreamReader
import com.syzygy.ai.providers.OpenAICompatibleConfig
import com.syzygy.ai.providers.OpenAICompatibleProvider
import com.syzygy.ai.rag.InMemoryRAGProvider
import com.syzygy.ai.transport.HttpTransport
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val URL = "https://example.test/v1"

private fun claude(
    transport: HttpTransport,
    config: ClaudeConfig = ClaudeConfig(apiKey = { "sk-test-key" }),
) = ClaudeProvider(config, transport)

private fun custom(
    transport: HttpTransport,
    url: String = URL,
    headers: Map<String, String> = emptyMap(),
    events: List<LLMStreamEvent> = emptyList(),
    timeoutMs: Long = 10_000,
    build: suspend () -> Unit = {},
) = CustomLLMProvider(
    CustomProviderSpec(
        buildRequest = { _, _ ->
            build()
            CustomRequest(url, "{}", headers)
        },
        readResponse = { LLMResponse(it) },
        newStreamReader = { CustomStreamReader { line -> if (line == "go") events else emptyList() } },
        timeoutMs = timeoutMs,
    ),
    transport,
)

private fun errorBody(message: String) = """{"error":{"type":"invalid_request_error","message":"$message"}}"""

class SharedRulesTest {
    @Test
    fun `the custom provider adds a JSON content type only when there is none`() {
        val added = StubTransport(pieces = listOf("ok"))
        val kept = StubTransport(pieces = listOf("ok"))

        blocking { custom(added).complete(request()) }
        blocking { custom(kept, headers = mapOf("content-type" to "text/plain")).complete(request()) }

        assertEquals("application/json", added.requests.single().headers["Content-Type"])
        assertEquals(mapOf("content-type" to "text/plain"), kept.requests.single().headers)
    }

    @Test
    fun `custom HTTP errors map as the OpenAI-style connector does`() {
        listOf(
            402 to AIErrorCode.INVALID_REQUEST,
            504 to AIErrorCode.PROVIDER,
            408 to AIErrorCode.TIMEOUT,
        ).forEach { (status, code) ->
            val error = failure { custom(StubTransport(status, listOf("{}"))).complete(request()) }
            assertEquals(code, error.code, "$status")
        }
        val tooLong = errorBody("prompt is too long")
        assertEquals(
            AIErrorCode.INVALID_REQUEST,
            failure { custom(StubTransport(400, listOf(tooLong))).complete(request()) }.code,
        )
    }

    @Test
    fun `error messages never hold the key or a header value, with or without its scheme`() {
        val body = errorBody("Bearer tok-12345 tok-12345 sk-test-key abc")
        val headers = mapOf("Authorization" to "Bearer tok-12345", "X-Short" to "abc")
        val expected = "HTTP 400: [redacted] [redacted] sk-test-key abc"
        val openAi = OpenAICompatibleConfig(URL, headers = headers)

        val errors =
            listOf(
                failure { OpenAICompatibleProvider(openAi, StubTransport(400, listOf(body))).complete(request()) },
                failure { custom(StubTransport(400, listOf(body)), headers = headers).complete(request()) },
                failure { custom(StubTransport(400, listOf(body)), headers = headers).stream(request()).toList() },
            )

        errors.forEach { assertEquals(expected, it.message) }
        val withKey = ClaudeConfig(apiKey = { "sk-test-key" }, headers = headers)
        assertEquals(
            "HTTP 400: [redacted] [redacted] [redacted] abc",
            failure { claude(StubTransport(400, listOf(body)), withKey).complete(request()) }.message,
        )
    }

    @Test
    fun `an empty final done is filled from the earlier events`() {
        val call = ToolCall("c1", "look", emptyMap())
        val usage = TokenUsage(1, 2, 3)
        val events =
            listOf(
                LLMStreamEvent.ThinkingDelta("hm"),
                LLMStreamEvent.TextDelta("Hel"),
                LLMStreamEvent.TextDelta("lo"),
                LLMStreamEvent.ToolCallEnd(0, call),
                LLMStreamEvent.Usage(usage),
                LLMStreamEvent.Done(LLMResponse()),
            )

        val done =
            blocking { custom(StubTransport(pieces = listOf("go\n")), events = events).stream(request()).toList() }
                .last() as LLMStreamEvent.Done

        assertEquals(listOf(ContentPart.Thinking("hm"), ContentPart.Text("Hello")), done.response.parts)
        assertEquals(listOf(call), done.response.toolCalls)
        assertEquals(usage, done.response.tokenUsage)
    }

    @Test
    fun `a done with parts or tool calls of its own is not filled`() {
        val call = ToolCall("c1", "look", emptyMap())

        listOf(LLMResponse("own"), LLMResponse(toolCalls = listOf(call))).forEach { own ->
            val events =
                listOf(
                    LLMStreamEvent.TextDelta("earlier"),
                    LLMStreamEvent.ToolCallEnd(0, call),
                    LLMStreamEvent.Usage(TokenUsage(1, 2, 3)),
                    LLMStreamEvent.Done(own),
                )
            val provider = custom(StubTransport(pieces = listOf("go\n")), events = events)

            val done = blocking { provider.stream(request()).toList() }.last()

            assertEquals(LLMStreamEvent.Done(own), done)
        }
    }

    @Test
    fun `a user name in the URL is refused`() {
        val transport = StubTransport()
        val url = "https://me@example.test/v1"

        listOf(
            failure { OpenAICompatibleProvider(OpenAICompatibleConfig(url), transport).complete(request()) },
            failure { claude(transport, ClaudeConfig(baseUrl = url)).complete(request()) },
            failure { custom(transport, url = url).complete(request()) },
        ).forEach {
            assertEquals(AIErrorCode.INVALID_REQUEST, it.code)
            assertEquals("The URL must not contain a user name or password", it.message)
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `all trailing slashes are trimmed from the base URL`() {
        val transport = StubTransport(pieces = listOf("""{"content":[]}"""))

        blocking { claude(transport, ClaudeConfig(baseUrl = "https://example.test///")).complete(request()) }

        assertEquals("https://example.test/v1/messages", transport.requests.single().url)
    }

    @Test
    fun `the complete time limit covers the key function and building the request`() {
        val transport = StubTransport()
        val slowKey: suspend () -> String? = { awaitCancellation() }

        listOf(
            failure {
                val config = OpenAICompatibleConfig(URL, apiKey = slowKey, timeoutMs = 50)
                OpenAICompatibleProvider(config, transport).complete(request())
            },
            failure { claude(transport, ClaudeConfig(apiKey = slowKey, timeoutMs = 50)).complete(request()) },
            failure { custom(transport, timeoutMs = 50, build = { awaitCancellation() }).complete(request()) },
        ).forEach { assertEquals(AIErrorCode.TIMEOUT, it.code) }
    }

    @Test
    fun `an AIError from the key function passes through`() {
        val own = AIError(AIErrorCode.PERMISSION_DENIED, "no key for you")

        assertSame(own, failure { claude(StubTransport(), ClaudeConfig(apiKey = { throw own })).complete(request()) })
    }

    @Test
    fun `Claude sends no system for an empty system message and takes the requested model`() {
        val transport = StubTransport(pieces = listOf("""{"content":[]}"""))
        val request = LLMRequest(listOf(LLMMessage(Role.SYSTEM, ""), LLMMessage(Role.USER, "hi")), "asked")

        val response = blocking { claude(transport).complete(request) }

        assertFalse("system" in transport.body())
        assertEquals("asked", response.modelName)
    }

    @Test
    fun `Claude counts the text a block starts with`() {
        val stream =
            listOf(
                """data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"Hel"}}""",
                """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"lo"}}""",
                """data: {"type":"message_stop"}""",
            ).joinToString("") { "$it\n" }

        val events = blocking { claude(StubTransport(pieces = listOf(stream))).stream(request()).toList() }

        assertEquals(listOf("Hel", "lo"), events.filterIsInstance<LLMStreamEvent.TextDelta>().map { it.text })
        assertEquals("Hello", (events.last() as LLMStreamEvent.Done).response.content)
    }

    @Test
    fun `a Claude tool call without a name is invalid_response`() {
        val reply = """{"content":[{"type":"tool_use","id":"t"}]}"""
        val start = """data: {"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"t"}}"""

        listOf(
            failure { claude(StubTransport(pieces = listOf(reply))).complete(request()) },
            failure { claude(StubTransport(pieces = listOf("$start\n"))).stream(request()).toList() },
        ).forEach { assertEquals(AIErrorCode.INVALID_RESPONSE, it.code) }
    }

    @Test
    fun `Claude errors inside a reply or stream map by type`() {
        listOf(
            "authentication_error" to AIErrorCode.AUTHENTICATION,
            "billing_error" to AIErrorCode.PERMISSION_DENIED,
            "permission_error" to AIErrorCode.PERMISSION_DENIED,
            "not_found_error" to AIErrorCode.NOT_FOUND,
            "request_too_large" to AIErrorCode.INVALID_REQUEST,
            "invalid_request_error" to AIErrorCode.INVALID_REQUEST,
            "rate_limit_error" to AIErrorCode.RATE_LIMITED,
            "timeout_error" to AIErrorCode.TIMEOUT,
            "api_error" to AIErrorCode.PROVIDER,
            "overloaded_error" to AIErrorCode.PROVIDER,
        ).forEach { (type, code) ->
            val body = """{"type":"error","error":{"type":"$type","message":"no"}}"""
            assertEquals(code, failure { claude(StubTransport(pieces = listOf(body))).complete(request()) }.code, type)
            val line = StubTransport(pieces = listOf("data: $body\n"))
            assertEquals(code, failure { claude(line).stream(request()).toList() }.code, type)
        }
        val tooLong = """{"type":"error","error":{"type":"invalid_request_error","message":"Prompt is too long"}}"""
        assertEquals(
            AIErrorCode.CONTEXT_LENGTH_EXCEEDED,
            failure { claude(StubTransport(pieces = listOf(tooLong))).complete(request()) }.code,
        )
    }

    @Test
    fun `a stream reply that is not an event stream is stream_interrupted`() {
        val transport = StubTransport(pieces = listOf("""{"content":[]}"""))

        assertEquals(AIErrorCode.STREAM_INTERRUPTED, failure { claude(transport).stream(request()).toList() }.code)
    }

    @Test
    fun `Claude reads retry-after on any error status`() {
        val transport = StubTransport(529, listOf("{}"), mapOf("Retry-After" to "3"))

        assertEquals(3000, failure { claude(transport).complete(request()) }.retryAfterMs)
    }

    @Test
    fun `combining marks stay inside a word and a document added again moves to the end`() {
        assertEquals(setOf("cafe\u0301", "2"), words("Cafe\u0301 2!"))

        val rag = InMemoryRAGProvider()
        rag.add("a", "tea")
        rag.add("b", "tea")
        rag.add("a", "tea")

        assertEquals(listOf("b", "a"), blocking { rag.retrieve("tea", RAGOptions()) }.map { it.id })
    }
}
