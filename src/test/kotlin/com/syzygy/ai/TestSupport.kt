package com.syzygy.ai

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMProvider
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.providers.OpenAICompatibleConfig
import com.syzygy.ai.providers.OpenAICompatibleProvider
import com.syzygy.ai.transport.HttpRequest
import com.syzygy.ai.transport.HttpResponsePart
import com.syzygy.ai.transport.HttpTransport
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.assertFailsWith

fun <T> blocking(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(20_000) { block() } }

fun failure(block: suspend () -> Any?): AIError = assertFailsWith<AIError> { blocking { block() } }

fun request(
    text: String = "hi",
    model: String = "m",
): LLMRequest = LLMRequest(listOf(LLMMessage(Role.USER, text)), model)

fun provider(
    baseUrl: String,
    key: String? = "sk-test-key",
    timeoutMs: Long = 10_000,
): OpenAICompatibleProvider =
    OpenAICompatibleProvider(
        OpenAICompatibleConfig(baseUrl, apiKey = {
            key
        }, timeoutMs = timeoutMs),
    )

/** Records requests and answers each with the same status and body pieces. */
class StubTransport(
    private val status: Int = 200,
    private val pieces: List<String> = listOf(completion()),
    private val headers: Map<String, String> = emptyMap(),
) : HttpTransport {
    val requests = mutableListOf<HttpRequest>()

    override fun execute(request: HttpRequest): Flow<HttpResponsePart> =
        flow {
            requests.add(request)
            emit(HttpResponsePart.Head(status, headers))
            pieces.forEach { emit(HttpResponsePart.Body(it.toByteArray())) }
        }

    fun body(): Map<String, JSONValue> = JSONValue.parse(requests.last().body.toString(Charsets.UTF_8)).objectOrNull!!
}

fun completion(
    content: String = "ok",
    finishReason: String = "stop",
    extra: String = "",
): String =
    """{"id":"r1","model":"m1","choices":[{"message":{"role":"assistant","content":"$content"$extra},""" +
        """"finish_reason":"$finishReason"}],""" +
        """"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""

fun toolCallCompletion(vararg calls: Pair<String, String>): String {
    val list =
        calls.withIndex().joinToString(",") { (index, call) ->
            val arguments = JSONValue.StringValue(call.second).stringify()
            """{"id":"c$index","type":"function","function":{"name":"${call.first}","arguments":$arguments}}"""
        }
    return completion("", "tool_calls", ""","tool_calls":[$list]""")
}

fun delta(
    json: String,
    finishReason: String? = null,
): String {
    val finish = finishReason?.let { "\"$it\"" } ?: "null"
    return """{"choices":[{"index":0,"delta":$json,"finish_reason":$finish}]}"""
}

/** An [LLMProvider] that answers from a function. */
class ScriptedProvider(private val answer: suspend (LLMRequest) -> LLMResponse) : LLMProvider {
    val requests = mutableListOf<LLMRequest>()

    override suspend fun complete(request: LLMRequest): LLMResponse {
        requests.add(request)
        return answer(request)
    }

    override fun stream(request: LLMRequest): Flow<LLMStreamEvent> = flow { error("not used") }
}
