package com.syzygy.ai

import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.providers.CustomLLMProvider
import com.syzygy.ai.providers.CustomProviderSpec
import com.syzygy.ai.providers.CustomRequest
import com.syzygy.ai.providers.CustomStreamReader
import com.syzygy.ai.transport.HttpResponsePart
import com.syzygy.ai.transport.HttpTransport
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

private fun spec(
    url: String = "https://example.test/reply",
    timeoutMs: Long = 10_000,
) = CustomProviderSpec(
    buildRequest = { request, stream ->
        CustomRequest(url, "${request.model}:$stream", mapOf("Authorization" to "Bearer secret-token"))
    },
    readResponse = { body -> LLMResponse(body.removePrefix("reply=")) },
    newStreamReader = {
        val text = StringBuilder()
        CustomStreamReader { line ->
            when {
                line.isEmpty() -> emptyList()
                line == "END" -> listOf(LLMStreamEvent.Done(LLMResponse(text.toString())))
                line == "BOOM" -> error("cannot read")
                else -> {
                    text.append(line)
                    listOf(LLMStreamEvent.TextDelta(line))
                }
            }
        }
    },
    timeoutMs = timeoutMs,
)

class CustomProviderTest {
    @Test
    fun `builds the request and reads the reply`() {
        val transport = StubTransport(pieces = listOf("reply=hello"))

        val response = blocking { CustomLLMProvider(spec(), transport).complete(request()) }

        assertEquals("hello", response.content)
        val sent = transport.requests.single()
        assertEquals("https://example.test/reply", sent.url)
        assertEquals("m:false", sent.body.toString(Charsets.UTF_8))
        assertEquals("Bearer secret-token", sent.headers["Authorization"])
    }

    @Test
    fun `reads stream lines until Done`() {
        val transport = StubTransport(pieces = listOf("Hel", "\nlo\n\nEND\nignored\n"))

        val events = blocking { CustomLLMProvider(spec(), transport).stream(request()).toList() }

        assertEquals(
            listOf(
                LLMStreamEvent.TextDelta("Hel"),
                LLMStreamEvent.TextDelta("lo"),
                LLMStreamEvent.Done(LLMResponse("Hello")),
            ),
            events,
        )
    }

    @Test
    fun `a stream without Done is stream_interrupted`() {
        val provider = CustomLLMProvider(spec(), StubTransport(pieces = listOf("a\n")))

        assertEquals(AIErrorCode.STREAM_INTERRUPTED, failure { provider.stream(request()).toList() }.code)
    }

    @Test
    fun `HTTP errors are mapped and secrets removed`() {
        val transport = StubTransport(401, listOf("""{"error":{"message":"bad secret-token"}}"""))

        val error = failure { CustomLLMProvider(spec(), transport).complete(request()) }

        assertEquals(AIErrorCode.AUTHENTICATION, error.code)
        assertFalse("secret-token" in error.message.orEmpty())
    }

    @Test
    fun `an exception in the app's reader is invalid_response`() {
        val provider = CustomLLMProvider(spec(), StubTransport(pieces = listOf("BOOM\n")))

        assertEquals(AIErrorCode.INVALID_RESPONSE, failure { provider.stream(request()).toList() }.code)
    }

    @Test
    fun `https is required and timeouts apply`() {
        val insecure = CustomLLMProvider(spec("http://example.test"), StubTransport())
        val silent =
            HttpTransport {
                flow {
                    emit(HttpResponsePart.Head(200))
                    awaitCancellation()
                }
            }
        val slow = CustomLLMProvider(spec(timeoutMs = 50), silent)

        assertEquals(AIErrorCode.INVALID_REQUEST, failure { insecure.complete(request()) }.code)
        assertEquals(AIErrorCode.TIMEOUT, failure { slow.complete(request()) }.code)
        assertEquals(AIErrorCode.TIMEOUT, failure { slow.stream(request()).toList() }.code)
    }
}
