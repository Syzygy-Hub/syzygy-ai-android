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
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.coroutines.cancellation.CancellationException

/**
 * [LLMProvider] for the Claude Messages API (`POST {baseUrl}/v1/messages`).
 *
 * `temperature` and `topP` of a request are never sent: this API version rejects them. The
 * JSON-object response format is not supported; use [com.syzygy.ai.contracts.llm.ResponseFormat.JsonSchema].
 * `File` parts are not supported. Requests are never retried, redirects are not followed, and
 * nothing is logged.
 */
class ClaudeProvider(
    private val config: ClaudeConfig,
    private val transport: HttpTransport = HttpUrlConnectionTransport(),
) : LLMProvider {
    private class Prepared(
        val request: HttpRequest,
        val redact: Redactor,
    )

    override suspend fun complete(request: LLMRequest): LLMResponse =
        ProviderHttp.timed(request.timeoutMs ?: config.timeoutMs) {
            val prepared = prepare(request, stream = false)
            val (status, text) =
                ProviderHttp.exchange(transport, prepared.request, prepared.redact, ErrorStyle.CLAUDE)
            val root =
                JSONValue.parseOrNull(text)?.objectOrNull
                    ?: throw AIError(AIErrorCode.INVALID_RESPONSE, "Response is not a JSON object", status)
            ClaudeWire.response(root, config.providerName, request.model, status, prepared.redact)
        }

    override fun stream(request: LLMRequest): Flow<LLMStreamEvent> =
        flow {
            val prepared = prepare(request, stream = true)
            val reader = ClaudeStream(config.providerName, request.model, prepared.redact)
            ProviderHttp.stream(this, transport, prepared.request, prepared.redact, reader, ErrorStyle.CLAUDE)
        }

    private suspend fun prepare(
        request: LLMRequest,
        stream: Boolean,
    ): Prepared {
        val url = config.baseUrl.trimEnd('/') + "/v1/messages"
        ProviderHttp.checkUrl(url, config.allowInsecureHttp)
        val key = apiKey()
        val own = linkedMapOf("content-type" to "application/json", "anthropic-version" to API_VERSION)
        if (!key.isNullOrEmpty()) own["x-api-key"] = key
        // The library's headers win over the caller's, whatever their case. The key header is only ever
        // the library's, so none is sent without a key.
        val reserved = own.keys + "x-api-key"
        val headers =
            LinkedHashMap(config.headers.filterKeys { name -> reserved.none { it.equals(name, ignoreCase = true) } })
        headers.putAll(own)
        ProviderHttp.checkHeaders(headers)
        val body = ClaudeWire.requestBody(request, stream).toByteArray(Charsets.UTF_8)
        val redact = Redactor.of(key, config.headers)
        return Prepared(HttpRequest("POST", url, headers, body, request.timeoutMs ?: config.timeoutMs), redact)
    }

    private suspend fun apiKey(): String? =
        try {
            config.apiKey()
        } catch (e: AIError) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AIError(AIErrorCode.AUTHENTICATION, "The API key supplier failed", cause = e)
        }

    private companion object {
        const val API_VERSION = "2026-10-21"
    }
}
