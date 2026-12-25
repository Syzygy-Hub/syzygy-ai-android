package com.syzygy.ai.contracts

import kotlin.coroutines.cancellation.CancellationException

/**
 * The single error type of the AI layer.
 *
 * @property code Stable identifier; see [AIErrorCode].
 * @property status HTTP status, when the error came from a response.
 * @property retryAfterMs How long the server asked the caller to wait, in milliseconds.
 */
class AIError(
    val code: String,
    message: String,
    val status: Int? = null,
    val retryAfterMs: Long? = null,
    cause: Throwable? = null,
) : Exception(message, cause) {
    override fun toString(): String = "AIError(code=$code, status=$status, message=$message)"
}

/**
 * Thrown by an agent run whose coroutine was cancelled. It is a [CancellationException], so
 * structured concurrency works as usual, and it carries an [AIError] with code `cancelled`.
 */
class AICancellationException(val error: AIError) : CancellationException(error.message) {
    val code: String get() = error.code

    init {
        initCause(error)
    }
}

object AIErrorCode {
    const val AUTHENTICATION = "authentication"
    const val PERMISSION_DENIED = "permission_denied"
    const val RATE_LIMITED = "rate_limited"
    const val NETWORK = "network"
    const val TIMEOUT = "timeout"
    const val INVALID_REQUEST = "invalid_request"
    const val NOT_FOUND = "not_found"
    const val CONTEXT_LENGTH_EXCEEDED = "context_length_exceeded"
    const val PROVIDER = "provider"
    const val INVALID_RESPONSE = "invalid_response"
    const val STREAM_INTERRUPTED = "stream_interrupted"
    const val CANCELLED = "cancelled"
}
