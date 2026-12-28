package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.LLMProvider
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.transport.HttpRequest
import com.syzygy.ai.transport.HttpTransport
import com.syzygy.ai.transport.HttpUrlConnectionTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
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
 * @property readResponse Reads the body of a successful `complete` reply.
 * @property newStreamReader Called once for each stream.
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

    override suspend fun complete(request: LLMRequest): LLMResponse {
        val prepared = prepare(request, stream = false)
        val (_, body) = ProviderHttp.complete(transport, prepared.request, prepared.redact)
        return guarded(AIErrorCode.INVALID_RESPONSE, "The response could not be read") { spec.readResponse(body) }
    }

    override fun stream(request: LLMRequest): Flow<LLMStreamEvent> =
        flow {
            val prepared = prepare(request, stream = true)
            val reader = guarded(AIErrorCode.INVALID_RESPONSE, UNREADABLE) { spec.newStreamReader() }
            val lines =
                LineReader { line, complete ->
                    try {
                        guarded(AIErrorCode.INVALID_RESPONSE, UNREADABLE) { reader.read(line) }
                    } catch (e: AIError) {
                        // A cut-off last line is not the app's fault; the stream ended early.
                        if (complete) throw e
                        emptyList()
                    }
                }
            ProviderHttp.stream(this, transport, prepared.request, prepared.redact, lines)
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
        // Every header value is treated as a secret, also without the "Bearer " in front.
        val secrets =
            built.headers
                .filterKeys { !it.equals("Content-Type", ignoreCase = true) && !it.equals("Accept", ignoreCase = true) }
                .values
                .flatMap { listOf(it, it.substringAfter(' ')) }
        val timeout = request.timeoutMs ?: spec.timeoutMs
        val body = built.body.toByteArray(Charsets.UTF_8)
        return Prepared(HttpRequest("POST", built.url, built.headers, body, timeout), Redactor(secrets))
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
