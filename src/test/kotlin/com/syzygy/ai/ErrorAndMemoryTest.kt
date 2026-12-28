package com.syzygy.ai

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.memory.MemoryEntry
import com.syzygy.ai.contracts.rag.RAGOptions
import com.syzygy.ai.contracts.toSyzygyError
import com.syzygy.ai.memory.InMemoryMemoryManager
import com.syzygy.ai.rag.InMemoryRAGProvider
import com.syzygyhub.foundation.errors.SyzygyError
import com.syzygyhub.foundation.errors.SyzygyErrorSeverity
import com.syzygyhub.foundation.primitives.time.SyzygyTimestamp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

private fun entry(
    id: String,
    content: String,
    time: Long = 1,
) = MemoryEntry(id, content, timestamp = SyzygyTimestamp(time), type = "fact")

class ErrorAndMemoryTest {
    @Test
    fun `every AI code has its Foundation code and severity`() {
        val expected =
            mapOf(
                AIErrorCode.AUTHENTICATION to "unauthenticated",
                AIErrorCode.PERMISSION_DENIED to "forbidden",
                AIErrorCode.RATE_LIMITED to "server_error",
                AIErrorCode.PROVIDER to "server_error",
                AIErrorCode.NETWORK to "network_unavailable",
                AIErrorCode.STREAM_INTERRUPTED to "network_unavailable",
                AIErrorCode.TIMEOUT to "timeout",
                AIErrorCode.NOT_FOUND to "not_found",
                AIErrorCode.INVALID_RESPONSE to "decoding_failed",
                AIErrorCode.CANCELLED to "cancelled",
                AIErrorCode.INVALID_REQUEST to "invalid_request",
                AIErrorCode.CONTEXT_LENGTH_EXCEEDED to "context_length_exceeded",
            )
        expected.forEach { (code, foundation) ->
            val cause = IllegalStateException()
            val original = AIError(code, "message", cause = cause)
            val error: SyzygyError = original.toSyzygyError()

            assertEquals(foundation, error.code.rawValue, code)
            assertEquals("message", error.message)
            assertSame(original, error.underlyingError)
            assertSame(original, (error as Throwable).cause)
            assertSame(cause, original.cause)
            assertSame(original, original.toSyzygyError().error)
            val severity = if (code == AIErrorCode.CANCELLED) SyzygyErrorSeverity.INFO else SyzygyErrorSeverity.ERROR
            assertEquals(severity, error.severity)
        }
    }

    @Test
    fun `memory ranks by matched words, then time, then latest added`() {
        val memory = InMemoryMemoryManager()
        val found =
            blocking {
                memory.add(entry("both-old", "Red, FOX!", time = 1))
                memory.add(entry("one-new", "red red red", time = 9))
                memory.add(entry("one-tie-first", "fox", time = 5))
                memory.add(entry("one-tie-second", "fox2 fox", time = 5))
                memory.add(entry("none", "blue", time = 10))
                memory.retrieve("red fox fox", 10).map { it.id }
            }

        assertEquals(listOf("both-old", "one-new", "one-tie-second", "one-tie-first"), found)
    }

    @Test
    fun `memory empty query, limit, replace, namespaces, delete and clear`() {
        val memory = InMemoryMemoryManager()
        blocking {
            memory.add(entry("a", "old", time = 1))
            memory.add(entry("b", "two", time = 2))
            memory.add(entry("a", "new", time = 2))
            memory.addToNamespace(entry("c", "other"), "work")

            assertEquals(listOf("a", "b"), memory.retrieve("", 10).map { it.id })
            assertEquals("new", memory.retrieve("", 1).single().content)
            assertEquals(emptyList(), memory.retrieve("old", 10))
            assertEquals(emptyList(), memory.retrieve("new", 0))
            assertEquals(emptyList(), memory.retrieve("new", -1))
            assertEquals(listOf("c"), memory.retrieveFromNamespace("", "work").map { it.id })

            memory.deleteEntry("a", "default")
            assertEquals(listOf("b"), memory.retrieveFromNamespace("", "default").map { it.id })
            memory.clear()
            assertEquals(emptyList(), memory.retrieve("", 10))
            assertEquals(1, memory.retrieveFromNamespace("", "work").size)
            memory.clearNamespace("work")
            assertEquals(emptyList(), memory.retrieveFromNamespace("", "work"))
        }
    }

    @Test
    fun `memory is safe across threads`() {
        val memory = InMemoryMemoryManager()
        blocking {
            (1..500).map { launch(Dispatchers.Default) { memory.add(entry("$it", "word")) } }.joinAll()

            assertEquals(500, memory.retrieve("word", 1000).size)
        }
    }

    @Test
    fun `search scores, filters and orders documents`() {
        val rag = InMemoryRAGProvider()
        rag.add("half", "red things", mapOf("lang" to "en"))
        rag.add("full", "Red fox", mapOf("lang" to "en", "kind" to "animal"))
        rag.add("half-2", "a fox")
        rag.add("none", "blue")

        blocking {
            val all = rag.retrieve("red FOX red")
            assertEquals(listOf("full", "half", "half-2"), all.map { it.id })
            assertEquals(listOf(1.0, 0.5, 0.5), all.map { it.score })
            assertEquals("full", all.first().documentId)
            assertEquals(listOf("full"), rag.retrieve("red fox", RAGOptions(scoreThreshold = 0.6)).map { it.id })
            assertEquals(
                listOf("full", "half"),
                rag.retrieve("red fox", RAGOptions(metadata = mapOf("lang" to "en"))).map { it.id },
            )
            assertEquals(listOf("full"), rag.retrieve("red fox", RAGOptions(maxResults = 1)).map { it.id })
            assertEquals(emptyList(), rag.retrieve(" "))
        }
    }
}
