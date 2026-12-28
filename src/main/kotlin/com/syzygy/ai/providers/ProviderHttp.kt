package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.transport.HttpRequest
import com.syzygy.ai.transport.HttpResponsePart
import com.syzygy.ai.transport.HttpTransport
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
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

/** Turns one line of a streamed body into events. A [LLMStreamEvent.Done] ends the stream. */
internal fun interface LineReader {
    /** [complete] is false for an unterminated last line, which may be cut off. */
    fun read(
        line: String,
        complete: Boolean,
    ): List<LLMStreamEvent>
}

/** Removes keys and header values from text that came from the server. */
internal class Redactor(secrets: List<String>) {
    private val secrets = secrets.filter { it.length >= MIN_SECRET }

    operator fun invoke(text: String): String {
        val cleaned = secrets.fold(text) { result, secret -> result.replace(secret, "***") }
        return cleaned.take(MAX_MESSAGE)
    }

    private companion object {
        const val MIN_SECRET = 4
        const val MAX_MESSAGE = 500
    }
}

/**
 * Transport, URL rule, timeouts, cancellation and HTTP errors for [ClaudeProvider] and
 * [CustomLLMProvider]. Nothing is retried or logged, and the transport follows no redirects.
 */
internal object ProviderHttp {
    private val SUCCESS = 200..299
    private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
    private const val MAX_ERROR_BODY = 64 * 1024

    fun checkUrl(
        address: String,
        allowInsecureHttp: Boolean,
    ) {
        val url =
            try {
                URL(address)
            } catch (_: MalformedURLException) {
                throw AIError(AIErrorCode.INVALID_REQUEST, "The URL is not a valid http or https URL")
            }
        val allowed =
            when (url.protocol.lowercase()) {
                "https" -> true
                "http" -> allowInsecureHttp || url.host.lowercase() in LOOPBACK
                else -> false
            }
        if (!allowed || url.host.isEmpty()) {
            throw AIError(AIErrorCode.INVALID_REQUEST, "The URL must use https (http is allowed only for localhost)")
        }
    }

    fun checkHeaders(headers: Map<String, String>) {
        // Checked here so that a bad value never appears in a platform exception message.
        if (headers.any { (name, value) -> (name + value).any { it == '\r' || it == '\n' || it == '\u0000' } }) {
            throw AIError(AIErrorCode.INVALID_REQUEST, "A header or the API key has a line break or NUL character")
        }
    }

    /** Returns the status and body of a successful response. */
    suspend fun complete(
        transport: HttpTransport,
        request: HttpRequest,
        redact: Redactor,
    ): Pair<Int, String> {
        val reply = withTimeoutOrNull(request.timeoutMs) { exchange(transport, request, redact) }
        return reply ?: throw AIError(AIErrorCode.TIMEOUT, "Request timed out after ${request.timeoutMs} ms")
    }

    private suspend fun exchange(
        transport: HttpTransport,
        request: HttpRequest,
        redact: Redactor,
    ): Pair<Int, String> {
        var head: HttpResponsePart.Head? = null
        val body = ByteArrayOutputStream()
        try {
            transport.execute(request).collect {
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
        if (received.status !in SUCCESS) throw httpError(received, text, redact)
        return received.status to text
    }

    suspend fun stream(
        collector: FlowCollector<LLMStreamEvent>,
        transport: HttpTransport,
        request: HttpRequest,
        redact: Redactor,
        reader: LineReader,
    ) {
        coroutineScope {
            val parts = Channel<HttpResponsePart>()
            val job =
                launch {
                    try {
                        transport.execute(request).collect { parts.send(it) }
                        parts.close()
                    } catch (e: Exception) {
                        parts.close(e)
                    }
                }
            try {
                collector.relay(parts, request.timeoutMs, redact, reader)
            } finally {
                job.cancel()
            }
        }
    }

    private suspend fun FlowCollector<LLMStreamEvent>.relay(
        parts: Channel<HttpResponsePart>,
        limit: Long,
        redact: Redactor,
        reader: LineReader,
    ) {
        val lines = LineBuffer()
        val errorBody = ByteArrayOutputStream()
        var head: HttpResponsePart.Head? = null

        while (true) {
            val next: ChannelResult<HttpResponsePart>? = withTimeoutOrNull(limit) { parts.receiveCatching() }
            val part = next?.getOrNull()
            if (part == null) {
                val status = head?.status
                if (status != null && status !in SUCCESS) break
                if (next == null) throw AIError(AIErrorCode.TIMEOUT, "No data received for $limit ms")
                next.exceptionOrNull()?.let { throw streamError(it, started = head != null) }
                break
            }
            when (part) {
                is HttpResponsePart.Head -> head = part
                is HttpResponsePart.Body ->
                    if (head?.status in SUCCESS) {
                        for (line in lines.add(part.bytes)) {
                            if (deliver(reader.read(line, true))) return
                        }
                    } else if (errorBody.size() < MAX_ERROR_BODY) {
                        errorBody.write(part.bytes)
                    }
            }
        }

        val received = head ?: throw AIError(AIErrorCode.NETWORK, "No response received")
        if (received.status !in SUCCESS) {
            throw httpError(received, errorBody.toByteArray().toString(Charsets.UTF_8), redact)
        }
        val rest = lines.rest()
        if (rest.isNotEmpty() && deliver(reader.read(rest, false))) return
        throw AIError(AIErrorCode.STREAM_INTERRUPTED, "The stream ended before the response was finished")
    }

    /** Emits [events] up to the first [LLMStreamEvent.Done]; true if there was one. */
    private suspend fun FlowCollector<LLMStreamEvent>.deliver(events: List<LLMStreamEvent>): Boolean {
        for (event in events) {
            emit(event)
            if (event is LLMStreamEvent.Done) return true
        }
        return false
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
        redact: Redactor,
    ): AIError {
        val status = head.status
        val message =
            JSONValue.parseOrNull(body)?.objectOrNull?.get("error")?.objectOrNull?.get("message")?.stringOrNull
        val code =
            when {
                status == 400 && message?.contains("prompt is too long", ignoreCase = true) == true ->
                    AIErrorCode.CONTEXT_LENGTH_EXCEEDED
                status == 401 -> AIErrorCode.AUTHENTICATION
                status == 402 || status == 403 -> AIErrorCode.PERMISSION_DENIED
                status == 404 -> AIErrorCode.NOT_FOUND
                status == 408 || status == 504 -> AIErrorCode.TIMEOUT
                status == 429 -> AIErrorCode.RATE_LIMITED
                status in 400..499 -> AIErrorCode.INVALID_REQUEST
                else -> AIErrorCode.PROVIDER
            }
        val text = "HTTP $status" + (message?.let { ": ${redact(it)}" } ?: "")
        return AIError(code, text, status, if (status == 429) retryAfterMs(head.headers) else null)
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
}
