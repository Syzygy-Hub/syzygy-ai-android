package com.syzygy.ai.contracts.llm

/**
 * One event of [LLMProvider.stream].
 *
 * A successful stream ends with exactly one [Done]; every [ToolCallEnd] comes before it, in index
 * order. A failed stream throws `AIError` and has no [Done].
 */
sealed class LLMStreamEvent {
    data class TextDelta(val text: String) : LLMStreamEvent()

    data class ThinkingDelta(val text: String) : LLMStreamEvent()

    data class ToolCallStart(
        val index: Int,
        val id: String,
        val name: String,
    ) : LLMStreamEvent()

    data class ToolCallDelta(
        val index: Int,
        val argumentsDelta: String,
    ) : LLMStreamEvent()

    data class ToolCallEnd(
        val index: Int,
        val toolCall: ToolCall,
    ) : LLMStreamEvent()

    data class Usage(val tokenUsage: TokenUsage) : LLMStreamEvent()

    data class Done(val response: LLMResponse) : LLMStreamEvent()
}
