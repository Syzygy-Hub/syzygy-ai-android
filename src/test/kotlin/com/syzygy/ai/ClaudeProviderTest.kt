package com.syzygy.ai

import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.ResponseFormat
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.llm.ToolCallResult
import com.syzygy.ai.contracts.llm.ToolChoice
import com.syzygy.ai.contracts.llm.ToolDefinition
import com.syzygy.ai.providers.ClaudeConfig
import com.syzygy.ai.providers.ClaudeProvider
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.flow.toList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val KEY = "test-claude-key"

private fun reply(
    stopReason: String = "end_turn",
    content: String = """[{"type":"text","text":"ok"}]""",
): String =
    """{"type":"message","id":"msg_1","model":"m1","content":$content,"stop_reason":"$stopReason",""" +
        """"usage":{"input_tokens":3,"cache_read_input_tokens":4,"cache_creation_input_tokens":5,"output_tokens":2}}"""

private fun claude(
    transport: StubTransport,
    headers: Map<String, String> = emptyMap(),
) = ClaudeProvider(ClaudeConfig(apiKey = { KEY }, headers = headers), transport)

private fun sse(vararg data: String): List<String> = data.map { "event: x\ndata: $it\n\n" }

private fun json(text: String): JSONValue = JSONValue.parse(text)

class ClaudeProviderTest {
    @Test
    fun `sends the URL, headers and default max_tokens`() {
        val transport = StubTransport(pieces = listOf(reply()))

        blocking { claude(transport, mapOf("X-App" to "demo", "X-API-KEY" to "other")).complete(request()) }

        val sent = transport.requests.single()
        assertEquals("POST", sent.method)
        assertEquals("https://api.anthropic.com/v1/messages", sent.url)
        assertEquals(
            mapOf(
                "X-App" to "demo",
                "content-type" to "application/json",
                "anthropic-version" to "2026-10-21",
                "x-api-key" to KEY,
            ),
            sent.headers,
        )
        assertEquals(16000, transport.body().getValue("max_tokens").intOrNull)
        assertEquals("m", transport.body().getValue("model").stringOrNull)
    }

    @Test
    fun `without a key no x-api-key header is sent`() {
        val transport = StubTransport(pieces = listOf(reply()))
        val provider = ClaudeProvider(ClaudeConfig(headers = mapOf("X-Api-Key" to "other")), transport)

        blocking { provider.complete(request()) }

        assertTrue(transport.requests.single().headers.keys.none { it.equals("x-api-key", ignoreCase = true) })
    }

    @Test
    fun `maps the whole request`() {
        val transport = StubTransport(pieces = listOf(reply()))
        val call = ToolCall("t1", "look", mapOf("q" to JSONValue.StringValue("x")))
        val request =
            LLMRequest(
                messages =
                    listOf(
                        LLMMessage(Role.SYSTEM, "one"),
                        LLMMessage(Role.SYSTEM, "two"),
                        LLMMessage(
                            Role.USER,
                            listOf(
                                ContentPart.Text("see"),
                                ContentPart.Image(url = "https://example.test/a.png"),
                                ContentPart.Image(data = "QUJD", mimeType = "image/png"),
                            ),
                        ),
                        LLMMessage(Role.ASSISTANT, listOf(ContentPart.Thinking("secret thought")), listOf(call)),
                        LLMMessage(Role.TOOL, "a", toolCallResult = ToolCallResult("t1", "a")),
                        LLMMessage(Role.TOOL, "b", toolCallResult = ToolCallResult("t2", "b", isError = true)),
                    ),
                model = "claude-model",
                temperature = 0.5,
                topP = 0.9,
                maxTokens = 7,
                stopSequences = listOf("END"),
                tools = listOf(ToolDefinition("look", "Looks", mapOf("type" to JSONValue.StringValue("object")))),
                toolChoice = ToolChoice.Required,
                responseFormat =
                    ResponseFormat.JsonSchema("s", mapOf("type" to JSONValue.StringValue("object"))),
            )

        blocking { claude(transport).complete(request) }

        val expected =
            """{"model":"claude-model","max_tokens":7,"system":"one\n\ntwo","messages":[""" +
                """{"role":"user","content":[{"type":"text","text":"see"},""" +
                """{"type":"image","source":{"type":"url","url":"https://example.test/a.png"}},""" +
                """{"type":"image","source":{"type":"base64","media_type":"image/png","data":"QUJD"}}]},""" +
                """{"role":"assistant","content":[{"type":"tool_use","id":"t1","name":"look","input":{"q":"x"}}]},""" +
                """{"role":"user","content":[{"type":"tool_result","tool_use_id":"t1","content":"a"},""" +
                """{"type":"tool_result","tool_use_id":"t2","content":"b","is_error":true}]}],""" +
                """"stop_sequences":["END"],""" +
                """"tools":[{"name":"look","description":"Looks","input_schema":{"type":"object"}}],""" +
                """"tool_choice":{"type":"any"},""" +
                """"output_config":{"format":{"type":"json_schema","schema":{"type":"object"}}}}"""
        assertEquals(json(expected), JSONValue.Object(transport.body()))
    }

    @Test
    fun `maps every tool choice`() {
        val choices =
            mapOf(
                ToolChoice.Auto to """{"type":"auto"}""",
                ToolChoice.None to """{"type":"none"}""",
                ToolChoice.Tool("t") to """{"type":"tool","name":"t"}""",
            )
        choices.forEach { (choice, expected) ->
            val transport = StubTransport(pieces = listOf(reply()))
            blocking { claude(transport).complete(request().copy(toolChoice = choice)) }
            assertEquals(json(expected), transport.body()["tool_choice"])
        }
    }

    @Test
    fun `refuses the JSON object format and a plain http host`() {
        val transport = StubTransport()
        val format =
            failure { claude(transport).complete(request().copy(responseFormat = ResponseFormat.JsonObject)) }
        val insecure = ClaudeProvider(ClaudeConfig(baseUrl = "http://example.test"), transport)

        assertEquals(AIErrorCode.INVALID_REQUEST, format.code)
        assertEquals(AIErrorCode.INVALID_REQUEST, failure { insecure.complete(request()) }.code)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `reads text, thinking, tool use and usage and skips unknown blocks`() {
        val content =
            """[{"type":"thinking","thinking":"hm","signature":"sig"},{"type":"mystery"},""" +
                """{"type":"text","text":"hi"},{"type":"tool_use","id":"t1","name":"look","input":{"q":"x"}}]"""
        val transport = StubTransport(pieces = listOf(reply("tool_use", content)))

        val response = blocking { claude(transport).complete(request()) }

        assertEquals(listOf(ContentPart.Thinking("hm", "sig"), ContentPart.Text("hi")), response.parts)
        assertEquals(listOf(ToolCall("t1", "look", mapOf("q" to JSONValue.StringValue("x")))), response.toolCalls)
        assertEquals(TokenUsage(12, 2, 14, cachedPromptTokens = 4), response.tokenUsage)
        assertEquals("msg_1", response.id)
        assertEquals("m1", response.modelName)
        assertEquals("claude", response.providerName)
    }

    @Test
    fun `maps finish reasons and keeps the raw value`() {
        val reasons =
            mapOf(
                "end_turn" to FinishReason.STOP,
                "stop_sequence" to FinishReason.STOP,
                "max_tokens" to FinishReason.LENGTH,
                "model_context_window_exceeded" to FinishReason.LENGTH,
                "tool_use" to FinishReason.TOOL_CALL,
                "refusal" to FinishReason.CONTENT_FILTER,
                "pause_turn" to FinishReason.UNKNOWN,
            )
        reasons.forEach { (raw, expected) ->
            val response = blocking { claude(StubTransport(pieces = listOf(reply(raw)))).complete(request()) }
            assertEquals(expected, response.finishReason, raw)
            assertEquals(raw, response.rawFinishReason)
        }
    }

    @Test
    fun `maps HTTP errors`() {
        val codes =
            mapOf(
                400 to AIErrorCode.INVALID_REQUEST,
                401 to AIErrorCode.AUTHENTICATION,
                402 to AIErrorCode.PERMISSION_DENIED,
                403 to AIErrorCode.PERMISSION_DENIED,
                404 to AIErrorCode.NOT_FOUND,
                409 to AIErrorCode.INVALID_REQUEST,
                413 to AIErrorCode.INVALID_REQUEST,
                429 to AIErrorCode.RATE_LIMITED,
                500 to AIErrorCode.PROVIDER,
                503 to AIErrorCode.PROVIDER,
                504 to AIErrorCode.TIMEOUT,
                529 to AIErrorCode.PROVIDER,
                302 to AIErrorCode.PROVIDER,
            )
        codes.forEach { (status, code) ->
            val transport = StubTransport(status, listOf("""{"error":{"message":"bad $KEY"}}"""))
            val error = failure { claude(transport).complete(request()) }
            assertEquals(code, error.code, "$status")
            assertEquals(status, error.status)
            assertFalse(KEY in error.message.orEmpty())
        }
    }

    @Test
    fun `a too long prompt and retry-after are reported`() {
        val long = StubTransport(400, listOf("""{"error":{"message":"prompt is too long: 9 tokens"}}"""))
        val limited = StubTransport(429, listOf("{}"), mapOf("retry-after" to "3"))

        assertEquals(AIErrorCode.CONTEXT_LENGTH_EXCEEDED, failure { claude(long).complete(request()) }.code)
        assertEquals(3000, failure { claude(limited).stream(request()).toList() }.retryAfterMs)
    }

    @Test
    fun `streams text, thinking and a tool call`() {
        val pieces =
            sse(
                """{"type":"message_start","message":{"id":"msg_2","model":"m2","usage":{"input_tokens":3}}}""",
                """{"type":"ping"}""",
                """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hm"}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"s"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Hello"}}""",
                """{"type":"content_block_stop","index":1}""",
                """{"type":"new_kind_of_event"}""",
                """{"type":"content_block_start","index":2,""" +
                    """"content_block":{"type":"tool_use","id":"t1","name":"look","input":{}}}""",
                """{"type":"content_block_delta","index":2,""" +
                    """"delta":{"type":"input_json_delta","partial_json":"{\"q\":"}}""",
                """{"type":"content_block_delta","index":2,""" +
                    """"delta":{"type":"input_json_delta","partial_json":"\"x\"}"}}""",
                """{"type":"content_block_stop","index":2}""",
                """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":6}}""",
                """{"type":"message_stop"}""",
            )
        val transport = StubTransport(pieces = pieces)

        val events = blocking { claude(transport).stream(request()).toList() }

        val call = ToolCall("t1", "look", mapOf("q" to JSONValue.StringValue("x")))
        assertEquals(
            listOf(
                LLMStreamEvent.ThinkingDelta("hm"),
                LLMStreamEvent.TextDelta("Hello"),
                LLMStreamEvent.ToolCallStart(0, "t1", "look"),
                LLMStreamEvent.ToolCallDelta(0, """{"q":"""),
                LLMStreamEvent.ToolCallDelta(0, """"x"}"""),
                LLMStreamEvent.ToolCallEnd(0, call),
                LLMStreamEvent.Usage(TokenUsage(3, 6, 9)),
            ),
            events.dropLast(1),
        )
        val response = (events.last() as LLMStreamEvent.Done).response
        assertEquals(listOf(ContentPart.Thinking("hm", "s"), ContentPart.Text("Hello")), response.parts)
        assertEquals(FinishReason.TOOL_CALL, response.finishReason)
        assertEquals("msg_2", response.id)
        assertEquals(true, transport.body().getValue("stream").boolOrNull)
    }

    @Test
    fun `stream errors are reported`() {
        val types =
            mapOf(
                "overloaded_error" to AIErrorCode.PROVIDER,
                "api_error" to AIErrorCode.PROVIDER,
                "rate_limit_error" to AIErrorCode.RATE_LIMITED,
            )
        types.forEach { (type, code) ->
            val transport = StubTransport(pieces = sse("""{"type":"error","error":{"type":"$type","message":"no"}}"""))
            assertEquals(code, failure { claude(transport).stream(request()).toList() }.code, type)
        }
    }

    @Test
    fun `ending before message_stop is stream_interrupted`() {
        val transport =
            StubTransport(
                pieces = sse("""{"type":"message_delta","delta":{"stop_reason":"end_turn"}}"""),
            )

        val error = failure { claude(transport).stream(request()).toList() }

        assertEquals(AIErrorCode.STREAM_INTERRUPTED, error.code)
        assertNull(error.status)
    }

    @Test
    fun `a redirect is not followed by the default transport`() {
        FakeServer { respond(307, "", mapOf("Location" to "http://127.0.0.1:1/elsewhere")) }.use { server ->
            val provider =
                ClaudeProvider(ClaudeConfig(apiKey = { KEY }, baseUrl = server.baseUrl.removeSuffix("/v1")))

            assertEquals(307, failure { provider.complete(request()) }.status)
            assertEquals(1, server.requests.size)
            assertEquals("POST /v1/messages HTTP/1.1", server.requests.single().requestLine)
        }
    }
}
