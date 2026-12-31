package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.LLMProvider
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.transport.HttpRequest
import com.syzygy.ai.transport.HttpTransport
import com.syzygy.ai.transport.HttpUrlConnectionTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.TreeMap
import kotlin.coroutines.cancellation.CancellationException

/** The `POST` request for one call, as the app's service wants it. */
class CustomRequest(
    val url: String,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
)

/** Reads the lines of one stream; it may keep what it has seen so far. */
fun interface CustomStreamReader {
    /**
     * Returns the events in [line] (without its line break; blank lines are given too). A successful
     * stream must end with one [LLMStreamEvent.Done].
     */
    fun read(line: String): List<LLMStreamEvent>
}

/**
 * How to talk to a service that [CustomLLMProvider] has no connector for.
 *
 * @property buildRequest Builds the request; `stream` is true for [LLMProvider.stream].
 *   `Content-Type: application/json` is added when it has no content type.
 * @property readResponse Reads the body of a successful `complete` reply.
 * @property newStreamReader Called once for each stream. A [LLMStreamEvent.Done] with no parts and no
 *   tool calls is filled from the earlier events: thinking, text, tool calls, and usage if it has none.
 * @property timeoutMs For `complete`, the limit for the whole request. For `stream`, the longest
 *   wait for the next piece of the response.
 * @property allowInsecureHttp Permits plain http to hosts other than this machine.
 */
class CustomProviderSpec(
    val buildRequest: suspend (request: LLMRequest, stream: Boolean) -> CustomRequest,
    val readResponse: (body: String) -> LLMResponse,
    val newStreamReader: () -> CustomStreamReader,
    val timeoutMs: Long = 60_000,
    val allowInsecureHttp: Boolean = false,
)

/**
 * [LLMProvider] for any HTTP service, described by a [CustomProviderSpec]. The library does the
 * transport, https rule, timeouts, cancellation, HTTP errors and the "stream ended early" error.
 * Requests are never retried, redirects are not followed, and nothing is logged.
 */
class CustomLLMProvider(
    private val spec: CustomProviderSpec,
    private val transport: HttpTransport = HttpUrlConnectionTransport(),
) : LLMProvider {
    private class Prepared(
        val request: HttpRequest,
        val redact: Redactor,
    )

    override suspend fun complete(request: LLMRequest): LLMResponse =
        ProviderHttp.timed(request.timeoutMs ?: spec.timeoutMs) {
            val prepared = prepare(request, stream = false)
            val (_, body) =
                ProviderHttp.exchange(transport, prepared.request, prepared.redact, ErrorStyle.OPENAI)
            guarded(AIErrorCode.INVALID_RESPONSE, "The response could not be read") { spec.readResponse(body) }
        }

    override fun stream(request: LLMRequest): Flow<LLMStreamEvent> =
        flow {
            val prepared = prepare(request, stream = true)
            val reader = guarded(AIErrorCode.INVALID_RESPONSE, UNREADABLE) { spec.newStreamReader() }
            val earlier = EarlierEvents()
            val lines =
                LineReader { line, complete ->
                    try {
                        guarded(AIErrorCode.INVALID_RESPONSE, UNREADABLE) { reader.read(line) }.map(earlier::apply)
                    } catch (e: AIError) {
                        // A cut-off last line is not the app's fault; the stream ended early.
                        if (complete) throw e
                        emptyList()
                    }
                }
            ProviderHttp.stream(this, transport, prepared.request, prepared.redact, lines, ErrorStyle.OPENAI)
        }

    private suspend fun prepare(
        request: LLMRequest,
        stream: Boolean,
    ): Prepared {
        val built =
            guarded(AIErrorCode.INVALID_REQUEST, "The request could not be built") {
                spec.buildRequest(request, stream)
            }
        ProviderHttp.checkUrl(built.url, spec.allowInsecureHttp)
        ProviderHttp.checkHeaders(built.headers)
        val headers = LinkedHashMap(built.headers)
        if (headers.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
            headers["Content-Type"] = "application/json"
        }
        val timeout = request.timeoutMs ?: spec.timeoutMs
        val body = built.body.toByteArray(Charsets.UTF_8)
        // Every header value is treated as a secret.
        return Prepared(HttpRequest("POST", built.url, headers, body, timeout), Redactor.of(null, headers))
    }

    /** What a stream has sent, to complete a [LLMStreamEvent.Done] that does not repeat it. */
    private class EarlierEvents {
        private val text = StringBuilder()
        private val thinking = StringBuilder()
        private val calls = TreeMap<Int, ToolCall>()
        private var usage: TokenUsage? = null

        fun apply(event: LLMStreamEvent): LLMStreamEvent {
            when (event) {
                is LLMStreamEvent.TextDelta -> text.append(event.text)
                is LLMStreamEvent.ThinkingDelta -> thinking.append(event.text)
                is LLMStreamEvent.ToolCallEnd -> calls[event.index] = event.toolCall
                is LLMStreamEvent.Usage -> usage = event.tokenUsage
                is LLMStreamEvent.Done -> return LLMStreamEvent.Done(complete(event.response))
                else -> Unit
            }
            return event
        }

        /** A [response] with parts or tool calls of its own is kept as it is. */
        private fun complete(response: LLMResponse): LLMResponse {
            if (response.parts.isNotEmpty() || response.toolCalls.isNotEmpty()) return response
            val parts =
                listOfNotNull(
                    thinking.takeIf { it.isNotEmpty() }?.let { ContentPart.Thinking(it.toString()) },
                    text.takeIf { it.isNotEmpty() }?.let { ContentPart.Text(it.toString()) },
                )
            return response.copy(
                parts = parts,
                toolCalls = calls.values.toList(),
                tokenUsage = response.tokenUsage ?: usage,
            )
        }
    }

    /** Runs the app's own code, turning its exceptions into an [AIError]. */
    private inline fun <T> guarded(
        code: String,
        message: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: AIError) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AIError(code, message, cause = e)
        }

    private companion object {
        const val UNREADABLE = "The stream could not be read"
    }
}
