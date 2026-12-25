package com.syzygy.ai.contracts.agents

import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.TokenUsage

enum class AgentStopReason { COMPLETED, MAX_STEPS, TOKEN_LIMIT, LENGTH, CONTENT_FILTER }

/**
 * @property finalAnswer Text of the last model response.
 * @property tokenUsage Sum over all model calls, or `null` if none reported usage.
 * @property messages The full transcript, without the system prompt.
 */
data class AgentResult(
    val finalAnswer: String,
    val steps: List<AgentStep> = emptyList(),
    val tokenUsage: TokenUsage? = null,
    val stopReason: AgentStopReason = AgentStopReason.COMPLETED,
    val messages: List<LLMMessage> = emptyList(),
)
