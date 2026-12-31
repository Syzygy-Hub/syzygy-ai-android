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

/**
 * Removes keys and header values from text that came from the server. A value of four characters or
 * more is replaced by `[redacted]`, also without the scheme (such as `Bearer`) in front of it.
 */
internal class Redactor(values: List<String>) {
    private val secrets =
        values
            .flatMap { listOf(it, it.substringAfter(' ').trim()) }
            .filter { it.length >= MIN_SECRET }
            // Longest first, so that a whole value goes before the part of it after the scheme.
            .sortedByDescending { it.length }

    operator fun invoke(text: String): String {
        val cleaned = secrets.fold(text) { result, secret -> result.replace(secret, "[redacted]") }
        return cleaned.take(MAX_MESSAGE)
    }

    companion object {
        private const val MIN_SECRET = 4
        private const val MAX_MESSAGE = 500

        /** For [key] and the [headers] an app sends; the content types are not secrets. */
        fun of(
            key: String?,
            headers: Map<String, String>,
        ): Redactor {
            val plain = listOf("Content-Type", "Accept")
            val secret = headers.filterKeys { name -> plain.none { it.equals(name, ignoreCase = true) } }
            return Redactor(listOfNotNull(key) + secret.values)
        }
    }
}

/** Which table turns an error status into an [AIError] code. */
internal enum class ErrorStyle { CLAUDE, OPENAI }

/**
 * Transport, URL rule, timeouts, cancellation and HTTP errors for [ClaudeProvider] and
 * [CustomLLMProvider]. Nothing is retried or logged, and the transport follows no redirects.
 */
internal object ProviderHttp {
    private val SUCCESS = 200..299
    private val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
    private val OWN_CODE_STATUSES = setOf(401, 403, 404, 408, 429)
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
        if (url.userInfo != null) {
            throw AIError(AIErrorCode.INVALID_REQUEST, "The URL must not contain a user name or password")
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

    /** Runs [block], which builds the request and reads the reply, within [limit] ms. */
    suspend fun <T : Any> timed(
        limit: Long,
        block: suspend () -> T,
    ): T =
        withTimeoutOrNull(limit) { block() }
            ?: throw AIError(AIErrorCode.TIMEOUT, "Request timed out after $limit ms")

    /** Returns the status and body of a successful response. */
    suspend fun exchange(
        transport: HttpTransport,
        request: HttpRequest,
        redact: Redactor,
        style: ErrorStyle,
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
        if (received.status !in SUCCESS) throw httpError(received, text, redact, style)
        return received.status to text
    }

    suspend fun stream(
        collector: FlowCollector<LLMStreamEvent>,
        transport: HttpTransport,
        request: HttpRequest,
        redact: Redactor,
        reader: LineReader,
        style: ErrorStyle,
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
                collector.relay(parts, request.timeoutMs, redact, reader, style)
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
        style: ErrorStyle,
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
            throw httpError(received, errorBody.toByteArray().toString(Charsets.UTF_8), redact, style)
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
    suspend fun transportError(cause: Throwable): AIError =
        when (cause) {
            is AIError -> cause
            is CancellationException -> {
                currentCoroutineContext().ensureActive()
                AIError(AIErrorCode.CANCELLED, "Request was cancelled", cause = cause)
            }
            is SocketTimeoutException -> AIError(AIErrorCode.TIMEOUT, "Request timed out", cause = cause)
            else -> AIError(AIErrorCode.NETWORK, "Network request failed", cause = cause)
        }

    suspend fun streamError(
        cause: Throwable,
        started: Boolean,
    ): AIError {
        val error = transportError(cause)
        if (!started || error.code != AIErrorCode.NETWORK) return error
        return AIError(AIErrorCode.STREAM_INTERRUPTED, "The connection was lost during the stream", cause = cause)
    }

    fun httpError(
        head: HttpResponsePart.Head,
        body: String,
        redact: Redactor,
        style: ErrorStyle,
    ): AIError {
        val status = head.status
        val error = JSONValue.parseOrNull(body)?.objectOrNull?.get("error")?.objectOrNull
        val message = error?.get("message")?.stringOrNull
        val code =
            when (style) {
                ErrorStyle.CLAUDE -> claudeCode(status, message)
                ErrorStyle.OPENAI -> openAiCode(status, error?.get("code")?.stringOrNull)
            }
        val text = "HTTP $status" + (message?.let { ": ${redact(it)}" } ?: "")
        // The Claude connector reports the wait on any error status, the others on 429.
        val wait = if (status == 429 || style == ErrorStyle.CLAUDE) retryAfterMs(head.headers) else null
        return AIError(code, text, status, wait)
    }

    private fun claudeCode(
        status: Int,
        message: String?,
    ): String =
        when {
            status == 400 && promptTooLong(message) -> AIErrorCode.CONTEXT_LENGTH_EXCEEDED
            status == 401 -> AIErrorCode.AUTHENTICATION
            status == 402 || status == 403 -> AIErrorCode.PERMISSION_DENIED
            status == 404 -> AIErrorCode.NOT_FOUND
            status == 408 || status == 504 -> AIErrorCode.TIMEOUT
            status == 429 -> AIErrorCode.RATE_LIMITED
            status in 400..499 -> AIErrorCode.INVALID_REQUEST
            else -> AIErrorCode.PROVIDER
        }

    fun promptTooLong(message: String?): Boolean = message?.contains("prompt is too long", ignoreCase = true) == true

    private fun openAiCode(
        status: Int,
        reported: String?,
    ): String =
        when {
            status in 400..499 && status !in OWN_CODE_STATUSES &&
                reported == AIErrorCode.CONTEXT_LENGTH_EXCEEDED -> AIErrorCode.CONTEXT_LENGTH_EXCEEDED
            status == 401 -> AIErrorCode.AUTHENTICATION
            status == 403 -> AIErrorCode.PERMISSION_DENIED
            status == 404 -> AIErrorCode.NOT_FOUND
            status == 408 -> AIErrorCode.TIMEOUT
            status == 429 -> AIErrorCode.RATE_LIMITED
            status in 400..499 -> AIErrorCode.INVALID_REQUEST
            else -> AIErrorCode.PROVIDER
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
