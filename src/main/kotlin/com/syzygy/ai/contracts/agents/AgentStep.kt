package com.syzygy.ai.contracts.agents

import com.syzygy.ai.contracts.llm.ToolCall

enum class AgentStepStatus { OK, ERROR, DENIED, TIMEOUT, NOT_FOUND, INVALID_ARGUMENTS, SKIPPED }

/** One tool call of an agent run and what was sent back to the model for it. */
data class AgentStep(
    val toolCall: ToolCall,
    val result: ToolResult,
    val status: AgentStepStatus,
)
