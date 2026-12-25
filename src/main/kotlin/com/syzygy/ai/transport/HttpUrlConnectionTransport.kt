package com.syzygy.ai.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The default [HttpTransport]. Uses [HttpURLConnection], so it runs on Android and on the JVM.
 *
 * Cancelling returns at once. On Android, and on the JVM while the response headers are still
 * awaited, the connection is closed at once too. On a plain JVM, a connection cancelled while the
 * body is being read is closed when the next piece of the body arrives, or at the read timeout,
 * because `disconnect` cannot interrupt a blocked read there. On the JVM the body of a 401
 * response is also unavailable, so the error carries only the status.
 */
class HttpUrlConnectionTransport : HttpTransport {
    override fun execute(request: HttpRequest): Flow<HttpResponsePart> =
        channelFlow {
            val connection = URL(request.url).openConnection() as HttpURLConnection
            val finished = AtomicBoolean(false)
            // Blocking I/O runs outside the flow's job, so cancellation does not wait for it.
            val reader =
                io.launch {
                    try {
                        transfer(connection, request)
                        finished.set(true)
                        channel.close()
                    } catch (e: Exception) {
                        channel.close(e)
                    }
                }
            awaitClose {
                if (!finished.get()) {
                    reader.cancel()
                    io.launch { connection.disconnect() }
                }
            }
        }

    private suspend fun ProducerScope<HttpResponsePart>.transfer(
        connection: HttpURLConnection,
        request: HttpRequest,
    ) {
        val timeout = request.timeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
        connection.requestMethod = request.method
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = timeout
        connection.readTimeout = timeout
        // Compressed responses are buffered, which would stall streaming.
        connection.setRequestProperty("Accept-Encoding", "identity")
        // Without connection reuse, closing an unfinished response really closes the socket.
        connection.setRequestProperty("Connection", "close")
        request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        connection.doOutput = true
        // A fixed length also stops HttpURLConnection from silently sending the request twice.
        connection.setFixedLengthStreamingMode(request.body.size)
        connection.outputStream.use { it.write(request.body) }

        val status = connection.responseCode
        check(status > 0) { "No HTTP response" }
        val headers =
            connection.headerFields.entries
                .mapNotNull { (name, values) -> name?.let { it to values.joinToString(", ") } }
                .toMap()
        send(HttpResponsePart.Head(status, headers))
        val stream: InputStream? = if (status < 400) connection.inputStream else connection.errorStream
        stream?.use {
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val count = it.read(buffer)
                if (count < 0) break
                if (count > 0) send(HttpResponsePart.Body(buffer.copyOf(count)))
            }
        }
    }

    private companion object {
        const val BUFFER_SIZE = 8 * 1024
        val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
