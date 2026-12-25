package com.syzygy.ai.contracts.llm

enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

data class LLMMessage(
    val role: Role,
    val parts: List<ContentPart>,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallResult: ToolCallResult? = null,
) {
    constructor(
        role: Role,
        text: String,
        toolCalls: List<ToolCall> = emptyList(),
        toolCallResult: ToolCallResult? = null,
    ) : this(role, listOf(ContentPart.Text(text)), toolCalls, toolCallResult)

    /** The [ContentPart.Text] parts joined together. */
    val text: String get() = parts.joinedText()
}
