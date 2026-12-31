package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMProvider
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * An [LLMProvider] with canned replies, for demos and tests. It needs no key and no network.
 *
 * It looks at the last message only:
 * - a tool result: "Done."
 * - a user message containing "dark mode" or "light mode" (any case): a `set_theme` tool call
 * - anything else: "This is a demo reply. No AI service is connected."
 *
 * @property delayMs Waited before the reply, or before each piece of a stream.
 * @property failWith When set, an [com.syzygy.ai.contracts.AIErrorCode] that both calls fail with.
 */
class FakeLLMProvider(
    private val delayMs: Long = 30,
    private val failWith: String? = null,
) : LLMProvider {
    override suspend fun complete(request: LLMRequest): LLMResponse {
        pause()
        fail()
        return reply(request)
    }

    override fun stream(request: LLMRequest): Flow<LLMStreamEvent> =
        flow {
            if (failWith != null) {
                pause()
                fail()
            }
            val response = reply(request)
            WORD.findAll(response.content).forEach {
                pause()
                emit(LLMStreamEvent.TextDelta(it.value))
            }
            response.toolCalls.forEachIndexed { index, call ->
                pause()
                emit(LLMStreamEvent.ToolCallStart(index, call.id, call.name))
                pause()
                emit(LLMStreamEvent.ToolCallDelta(index, JSONValue.Object(call.arguments).stringify()))
                pause()
                emit(LLMStreamEvent.ToolCallEnd(index, call))
            }
            response.tokenUsage?.let {
                pause()
                emit(LLMStreamEvent.Usage(it))
            }
            pause()
            emit(LLMStreamEvent.Done(response))
        }

    private suspend fun pause() {
        currentCoroutineContext().ensureActive()
        if (delayMs > 0) delay(delayMs)
    }

    private fun fail() {
        failWith?.let { throw AIError(it, "The fake provider was told to fail") }
    }

    private fun reply(request: LLMRequest): LLMResponse {
        val (text, theme) = answer(request.messages.lastOrNull())
        val calls =
            theme?.let { listOf(ToolCall("fake-call-1", "set_theme", mapOf("theme" to JSONValue.StringValue(it)))) }
                .orEmpty()
        val prompt = request.messages.sumOf { words(it.toolCallResult?.content ?: it.text) }
        val completion = words(text)
        return LLMResponse(
            content = text,
            toolCalls = calls,
            finishReason = if (calls.isEmpty()) FinishReason.STOP else FinishReason.TOOL_CALL,
            tokenUsage = TokenUsage(prompt, completion, prompt + completion),
            providerName = NAME,
            modelName = NAME,
            id = "fake-1",
        )
    }

    /** The reply text, and the theme to switch to, if any. */
    private fun answer(last: LLMMessage?): Pair<String, String?> {
        if (last != null && (last.role == Role.TOOL || last.toolCallResult != null)) return "Done." to null
        val asked = last?.takeIf { it.role == Role.USER }?.text.orEmpty()
        return when {
            asked.contains("dark mode", ignoreCase = true) -> "Switching to dark mode." to "dark"
            asked.contains("light mode", ignoreCase = true) -> "Switching to light mode." to "light"
            else -> "This is a demo reply. No AI service is connected." to null
        }
    }

    private fun words(text: String): Int = WORD.findAll(text).count()

    private companion object {
        const val NAME = "fake"

        /** One word with the space around it, so the pieces join back into the text. */
        val WORD = Regex("""\s*\S+\s*""")
    }
}
