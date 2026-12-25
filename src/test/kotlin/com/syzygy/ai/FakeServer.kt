package com.syzygy.ai

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A request as the fake server received it. Header names are lower case. */
class Received(val requestLine: String, val headers: Map<String, String>, val body: String)

/** A tiny HTTP/1.1 server on 127.0.0.1 that writes exactly the bytes a test asks for. */
class FakeServer(private val handler: Exchange.(Received) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val requests = CopyOnWriteArrayList<Received>()

    /** Counts down when a client closes a connection while the handler is waiting. */
    val disconnected = CountDownLatch(1)
    val baseUrl = "http://127.0.0.1:${server.localPort}/v1"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets.add(socket)
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.use {
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input)
            val headers =
                generateSequence { readLine(input).takeIf { it.isNotEmpty() } }
                    .associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
            val body = input.readNBytes(headers["content-length"]?.toInt() ?: 0)
            val received = Received(requestLine, headers, body.toString(Charsets.UTF_8))
            requests.add(received)
            Exchange(socket, input).handler(received)
        }
    }

    private fun readLine(input: InputStream): String {
        val bytes = generateSequence { input.read().takeIf { it >= 0 && it != '\n'.code } }
        return bytes.map { it.toByte() }.toList().toByteArray().toString(Charsets.UTF_8).removeSuffix("\r")
    }

    inner class Exchange(
        private val socket: Socket,
        private val input: InputStream,
    ) {
        private val output = socket.getOutputStream()

        fun write(bytes: ByteArray) {
            output.write(bytes)
            output.flush()
        }

        fun write(text: String) = write(text.toByteArray(Charsets.UTF_8))

        /** A complete response with a Content-Length. */
        fun respond(
            status: Int,
            body: String,
            headers: Map<String, String> = emptyMap(),
        ) {
            val extra = headers.entries.joinToString("") { "${it.key}: ${it.value}\r\n" }
            val length = body.toByteArray().size
            write("HTTP/1.1 $status X\r\n${extra}Content-Length: $length\r\nConnection: close\r\n\r\n$body")
        }

        fun startStream() {
            write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n")
        }

        fun chunk(bytes: ByteArray) {
            write("${bytes.size.toString(16)}\r\n".toByteArray() + bytes + "\r\n".toByteArray())
        }

        fun chunk(text: String) = chunk(text.toByteArray(Charsets.UTF_8))

        fun data(json: String) = chunk("data: $json\n\n")

        fun endStream() = write("0\r\n\r\n")

        /** Keeps sending a comment line, as a busy server would, until the client has gone. */
        fun pingUntilDisconnect() {
            repeat(100) {
                try {
                    chunk(": ping\n\n")
                } catch (_: java.io.IOException) {
                    disconnected.countDown()
                    return
                }
                Thread.sleep(50)
            }
        }

        /** Blocks until the client closes the connection (or ten seconds pass). */
        fun awaitDisconnect() {
            socket.soTimeout = 10_000
            val closed =
                try {
                    input.read() < 0
                } catch (_: java.net.SocketTimeoutException) {
                    false
                } catch (_: java.io.IOException) {
                    true
                }
            if (closed) disconnected.countDown()
        }
    }

    fun awaitDisconnected(): Boolean = disconnected.await(5, TimeUnit.SECONDS)

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
    }
}
