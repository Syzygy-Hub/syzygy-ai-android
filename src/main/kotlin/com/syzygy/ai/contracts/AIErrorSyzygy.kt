package com.syzygy.ai.contracts

import com.syzygyhub.foundation.errors.SyzygyError
import com.syzygyhub.foundation.errors.SyzygyErrorCode
import com.syzygyhub.foundation.errors.SyzygyErrorSeverity

/**
 * An [AIError] as a Foundation [SyzygyError], for code that works with any layer's errors.
 *
 * [AIError] cannot implement the interface itself: its own `code` is a `String`, and Kotlin does not
 * allow a second `code` of another type.
 *
 * @property error The original error, with its own code, status and retry time.
 */
class AIFoundationError(val error: AIError) : Exception(error.message, error), SyzygyError {
    override val code: SyzygyErrorCode get() = foundationCode(error.code)

    override val message: String get() = error.message.orEmpty()

    override val severity: SyzygyErrorSeverity
        get() = if (error.code == AIErrorCode.CANCELLED) SyzygyErrorSeverity.INFO else SyzygyErrorSeverity.ERROR

    override val underlyingError: Throwable get() = error

    private fun foundationCode(code: String): SyzygyErrorCode =
        when (code) {
            AIErrorCode.AUTHENTICATION -> SyzygyErrorCode.unauthenticated
            AIErrorCode.PERMISSION_DENIED -> SyzygyErrorCode.forbidden
            AIErrorCode.RATE_LIMITED, AIErrorCode.PROVIDER -> SyzygyErrorCode.serverError
            AIErrorCode.NETWORK, AIErrorCode.STREAM_INTERRUPTED -> SyzygyErrorCode.networkUnavailable
            AIErrorCode.TIMEOUT -> SyzygyErrorCode.timeout
            AIErrorCode.NOT_FOUND -> SyzygyErrorCode.notFound
            AIErrorCode.INVALID_RESPONSE -> SyzygyErrorCode.decodingFailed
            AIErrorCode.CANCELLED -> SyzygyErrorCode.cancelled
            // invalid_request, context_length_exceeded and any other code keep their name.
            else -> SyzygyErrorCode(code)
        }
}

/** This error as a Foundation [SyzygyError]. */
fun AIError.toSyzygyError(): AIFoundationError = AIFoundationError(this)
