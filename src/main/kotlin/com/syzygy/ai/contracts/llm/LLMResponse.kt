package com.syzygy.ai.contracts.llm

data class TokenUsage(
    val promptTokens: Int,
    val completionTokens: Int,
    val totalTokens: Int,
    val cachedPromptTokens: Int? = null,
    val reasoningTokens: Int? = null,
) {
    operator fun plus(other: TokenUsage): TokenUsage =
        TokenUsage(
            promptTokens + other.promptTokens,
            completionTokens + other.completionTokens,
            totalTokens + other.totalTokens,
            sum(cachedPromptTokens, other.cachedPromptTokens),
            sum(reasoningTokens, other.reasoningTokens),
        )

    private fun sum(
        first: Int?,
        second: Int?,
    ): Int? = if (first == null && second == null) null else (first ?: 0) + (second ?: 0)
}

enum class FinishReason { STOP, LENGTH, TOOL_CALL, CONTENT_FILTER, ERROR, UNKNOWN }

/** Result of an LLM call. */
data class LLMResponse(
    val parts: List<ContentPart> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val finishReason: FinishReason? = null,
    val rawFinishReason: String? = null,
    val tokenUsage: TokenUsage? = null,
    val providerName: String? = null,
    val modelName: String? = null,
    val id: String? = null,
) {
    constructor(
        content: String,
        toolCalls: List<ToolCall> = emptyList(),
        finishReason: FinishReason? = null,
        rawFinishReason: String? = null,
        tokenUsage: TokenUsage? = null,
        providerName: String? = null,
        modelName: String? = null,
        id: String? = null,
    ) : this(
        if (content.isEmpty()) emptyList() else listOf(ContentPart.Text(content)),
        toolCalls,
        finishReason,
        rawFinishReason,
        tokenUsage,
        providerName,
        modelName,
        id,
    )

    /** The [ContentPart.Text] parts joined together. */
    val content: String get() = parts.joinedText()
}
