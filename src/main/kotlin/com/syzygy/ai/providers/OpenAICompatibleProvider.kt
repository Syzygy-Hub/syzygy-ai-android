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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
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
        val secrets: List<String>,
    ) {
        /** Removes the key and header values from text that came from the server. */
        fun redact(text: String): String {
            val cleaned = secrets.fold(text) { result, secret -> result.replace(secret, "***") }
            return cleaned.take(MAX_MESSAGE)
        }
    }

    override suspend fun complete(request: LLMRequest): LLMResponse {
        val prepared = prepare(request, stream = false)
        val limit = prepared.request.timeoutMs
        return withTimeoutOrNull(limit) { exchange(prepared, request.model) }
            ?: throw AIError(AIErrorCode.TIMEOUT, "Request timed out after $limit ms")
    }

    private suspend fun exchange(
        prepared: Prepared,
        model: String,
    ): LLMResponse {
        var head: HttpResponsePart.Head? = null
        val body = ByteArrayOutputStream()
        try {
            transport.execute(prepared.request).collect {
                when (it) {
                    is HttpResponsePart.Head -> head = it
                    is HttpResponsePart.Body -> body.write(it.bytes)
                }
            }
        } catch (e: Exception) {
            // An error status is more useful than a failure while reading its body.
            val status = head?.status
            if (e is CancellationException || status == null || status in SUCCESS) throw transportError(e)
        }
        val received = head ?: throw AIError(AIErrorCode.NETWORK, "No response received")
        val text = body.toByteArray().toString(Charsets.UTF_8)
        if (received.status !in SUCCESS) throw httpError(received, text, prepared)

        val root =
            JSONValue.parseOrNull(text)?.objectOrNull
                ?: throw AIError(AIErrorCode.INVALID_RESPONSE, "Response is not a JSON object", received.status)
        root["error"]?.objectOrNull?.let { error ->
            val detail = error["message"]?.stringOrNull?.let(prepared::redact)
            throw AIError(AIErrorCode.PROVIDER, detail ?: "The provider reported an error", received.status)
        }
        return OpenAIWire.response(root, config.providerName, model)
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
        val assembler = StreamAssembler(config.providerName, model, prepared::redact)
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
                if (cause != null) throw streamError(cause, started = head != null)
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
            throw httpError(received, errorBody.toByteArray().toString(Charsets.UTF_8), prepared)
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
        val secrets = (listOfNotNull(key) + config.headers.values).filter { it.length >= MIN_SECRET }
        val timeout = request.timeoutMs ?: config.timeoutMs
        return Prepared(HttpRequest("POST", url, headers, body, timeout), secrets)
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

    /** Maps a transport failure. Rethrows cancellation of the caller's own coroutine. */
    private suspend fun transportError(cause: Throwable): AIError =
        when (cause) {
            is AIError -> cause
            is CancellationException -> {
                currentCoroutineContext().ensureActive()
                AIError(AIErrorCode.CANCELLED, "Request was cancelled", cause = cause)
            }
            is SocketTimeoutException -> AIError(AIErrorCode.TIMEOUT, "Request timed out", cause = cause)
            else -> AIError(AIErrorCode.NETWORK, "Network request failed", cause = cause)
        }

    private suspend fun streamError(
        cause: Throwable,
        started: Boolean,
    ): AIError {
        val error = transportError(cause)
        if (!started || error.code != AIErrorCode.NETWORK) return error
        return AIError(AIErrorCode.STREAM_INTERRUPTED, "The connection was lost during the stream", cause = cause)
    }

    private fun httpError(
        head: HttpResponsePart.Head,
        body: String,
        prepared: Prepared,
    ): AIError {
        val status = head.status
        val error = JSONValue.parseOrNull(body)?.objectOrNull?.get("error")?.objectOrNull
        val code =
            when {
                status in 400..499 && status !in OWN_CODE_STATUSES &&
                    error?.get("code")?.stringOrNull == AIErrorCode.CONTEXT_LENGTH_EXCEEDED ->
                    AIErrorCode.CONTEXT_LENGTH_EXCEEDED
                status == 401 -> AIErrorCode.AUTHENTICATION
                status == 403 -> AIErrorCode.PERMISSION_DENIED
                status == 404 -> AIErrorCode.NOT_FOUND
                status == 408 -> AIErrorCode.TIMEOUT
                status == 429 -> AIErrorCode.RATE_LIMITED
                status in 400..499 -> AIErrorCode.INVALID_REQUEST
                else -> AIErrorCode.PROVIDER
            }
        val detail = error?.get("message")?.stringOrNull?.let(prepared::redact)
        val message = "HTTP $status" + (detail?.let { ": $it" } ?: "")
        return AIError(code, message, status, if (status == 429) retryAfterMs(head.headers) else null)
    }

    private fun retryAfterMs(headers: Map<String, String>): Long? {
        val value =
            headers.entries.firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }?.value?.trim()
                ?: return null
        value.toDoubleOrNull()?.let { return if (it >= 0) (it * 1000).toLong() else null }
        return try {
            val date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
            (date.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private companion object {
        val SUCCESS = 200..299
        val OWN_CODE_STATUSES = setOf(401, 403, 404, 408, 429)
        val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
        const val MAX_ERROR_BODY = 64 * 1024
        const val MAX_MESSAGE = 500
        const val MIN_SECRET = 4
    }
}
