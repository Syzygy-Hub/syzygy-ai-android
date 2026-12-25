package com.syzygy.ai.transport

import kotlinx.coroutines.flow.Flow

class HttpRequest(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val timeoutMs: Long,
) {
    /** Leaves out headers and body, which hold secrets and user data. */
    override fun toString(): String = "HttpRequest($method)"
}

sealed class HttpResponsePart {
    /** Status line and headers. Always the first part. */
    class Head(
        val status: Int,
        val headers: Map<String, String> = emptyMap(),
    ) : HttpResponsePart()

    /** A piece of the body, as received from the network. */
    class Body(val bytes: ByteArray) : HttpResponsePart()
}

/**
 * Sends one HTTP request.
 *
 * The flow is cold, emits [HttpResponsePart.Head] and then the body, and completes when the body
 * ends. Cancelling the collector must abort the request. Implementations must not follow redirects
 * (the API key would go to the new address), retry, or log headers or bodies.
 */
fun interface HttpTransport {
    fun execute(request: HttpRequest): Flow<HttpResponsePart>
}
