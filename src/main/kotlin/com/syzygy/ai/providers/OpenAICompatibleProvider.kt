package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.LLMProvider
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.transport.HttpRequest
import com.syzygy.ai.transport.HttpResponsePart
import com.syzygy.ai.transport.HttpTransport
import com.syzygy.ai.transport.HttpUrlConnectionTransport
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.MalformedURLException
import java.net.URL
import kotlin.coroutines.cancellation.CancellationException

/**
 * [LLMProvider] for servers that speak the OpenAI Chat Completions API.
 *
 * Requests are never retried, redirects are not followed, and nothing is logged.
 */
class OpenAICompatibleProvider(
    private val config: OpenAICompatibleConfig,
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
                ProviderHttp.exchange(transport, prepared.request, prepared.redact, ErrorStyle.OPENAI)
            val root =
                JSONValue.parseOrNull(text)?.objectOrNull
                    ?: throw AIError(AIErrorCode.INVALID_RESPONSE, "Response is not a JSON object", status)
            root["error"]?.objectOrNull?.let { error ->
                val detail = error["message"]?.stringOrNull?.let { prepared.redact(it) }
                throw AIError(AIErrorCode.PROVIDER, detail ?: "The provider reported an error", status)
            }
            OpenAIWire.response(root, config.providerName, request.model)
        }

    override fun stream(request: LLMRequest): Flow<LLMStreamEvent> =
        flow {
            val prepared = prepare(request, stream = true)
            coroutineScope {
                val parts = Channel<HttpResponsePart>()
                val reader =
                    launch {
                        try {
                            transport.execute(prepared.request).collect { parts.send(it) }
                            parts.close()
                        } catch (e: Exception) {
                            parts.close(e)
                        }
                    }
                try {
                    relay(parts, prepared, request.model)
                } finally {
                    reader.cancel()
                }
            }
        }

    private suspend fun FlowCollector<LLMStreamEvent>.relay(
        parts: Channel<HttpResponsePart>,
        prepared: Prepared,
        model: String,
    ) {
        val limit = prepared.request.timeoutMs
        val assembler = StreamAssembler(config.providerName, model, prepared.redact::invoke)
        val lines = LineBuffer()
        val errorBody = ByteArrayOutputStream()
        var head: HttpResponsePart.Head? = null
        var ended = false

        while (!assembler.sawDone) {
            val next: ChannelResult<HttpResponsePart>? = withTimeoutOrNull(limit) { parts.receiveCatching() }
            val part = next?.getOrNull()
            if (part == null) {
                val cause = next?.exceptionOrNull()
                val status = head?.status
                if (status != null && status !in SUCCESS) break
                // Once the model has finished, a dropped or idle connection loses nothing.
                if (assembler.hasFinishReason) break
                if (next == null) throw AIError(AIErrorCode.TIMEOUT, "No data received for $limit ms")
                if (cause != null) throw ProviderHttp.streamError(cause, started = head != null)
                ended = true
                break
            }
            when (part) {
                is HttpResponsePart.Head -> head = part
                is HttpResponsePart.Body ->
                    if (head?.status in SUCCESS) {
                        for (line in lines.add(part.bytes)) {
                            assembler.accept(line).forEach { emit(it) }
                        }
                    } else if (errorBody.size() < MAX_ERROR_BODY) {
                        errorBody.write(part.bytes)
                    }
            }
        }

        val received = head ?: throw AIError(AIErrorCode.NETWORK, "No response received")
        if (received.status !in SUCCESS) {
            val error = errorBody.toByteArray().toString(Charsets.UTF_8)
            throw ProviderHttp.httpError(received, error, prepared.redact, ErrorStyle.OPENAI)
        }
        assembler.accept(lines.rest(), complete = false).forEach { emit(it) }
        if (ended && !assembler.sawData) {
            throw AIError(AIErrorCode.INVALID_RESPONSE, "Response is not an event stream", received.status)
        }
        assembler.finish().forEach { emit(it) }
    }

    private suspend fun prepare(
        request: LLMRequest,
        stream: Boolean,
    ): Prepared {
        val url = endpoint()
        val key = apiKey()
        val headers = linkedMapOf("Content-Type" to "application/json")
        headers["Accept"] = if (stream) "text/event-stream" else "application/json"
        headers.putAll(config.headers)
        // Without a key, an Authorization header supplied by the caller stays.
        if (!key.isNullOrEmpty()) {
            headers.keys.removeAll { it.equals("Authorization", ignoreCase = true) }
            headers["Authorization"] = "Bearer $key"
        }
        // Checked here so that a bad value never appears in a platform exception message.
        if (headers.any { (name, value) -> (name + value).any { it == '\r' || it == '\n' || it == '\u0000' } }) {
            throw AIError(AIErrorCode.INVALID_REQUEST, "A header or the API key has a line break or NUL character")
        }
        val body = OpenAIWire.requestBody(request, config, stream).toByteArray(Charsets.UTF_8)
        val timeout = request.timeoutMs ?: config.timeoutMs
        return Prepared(HttpRequest("POST", url, headers, body, timeout), Redactor.of(key, config.headers))
    }

    private fun endpoint(): String {
        val address = config.baseUrl.trimEnd('/') + "/chat/completions"
        val url =
            try {
                URL(address)
            } catch (_: MalformedURLException) {
                throw AIError(AIErrorCode.INVALID_REQUEST, "baseUrl is not a valid http or https URL")
            }
        val allowed =
            when (url.protocol.lowercase()) {
                "https" -> true
                "http" -> config.allowInsecureHttp || url.host.lowercase() in LOOPBACK
                else -> false
            }
        if (url.userInfo != null) {
            throw AIError(AIErrorCode.INVALID_REQUEST, "The URL must not contain a user name or password")
        }
        if (!allowed || url.host.isEmpty()) {
            throw AIError(AIErrorCode.INVALID_REQUEST, "baseUrl must use https (http is allowed only for localhost)")
        }
        return address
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
        val SUCCESS = 200..299
        val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
        const val MAX_ERROR_BODY = 64 * 1024

        // No longer read here, but part of the 3.5.0 binary interface.
        const val MAX_MESSAGE = 500
        const val MIN_SECRET = 4
    }
}
