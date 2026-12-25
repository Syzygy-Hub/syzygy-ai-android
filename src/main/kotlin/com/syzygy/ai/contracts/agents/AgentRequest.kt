package com.syzygy.ai.contracts.agents

import com.syzygy.ai.contracts.llm.LLMMessage

/**
 * Input to an agent run.
 *
 * @property input The user input the agent should act on.
 * @property tools Tools available to the agent.
 * @property history Earlier messages of the conversation.
 * @property maxSteps Maximum number of model calls. Defaults to 10. Values below 1 are clamped to 1.
 * @property maxTotalTokens Stops running tools once this many tokens have been used.
 * @property timeoutMs Time limit for the whole run.
 * @property metadata Arbitrary string metadata.
 */
class AgentRequest(
    val input: String,
    val tools: List<AgentTool> = emptyList(),
    val history: List<LLMMessage> = emptyList(),
    maxSteps: Int = DEFAULT_MAX_STEPS,
    val maxTotalTokens: Int? = null,
    val timeoutMs: Long? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    val maxSteps: Int = maxSteps.coerceAtLeast(1)

    fun copy(
        input: String = this.input,
        tools: List<AgentTool> = this.tools,
        history: List<LLMMessage> = this.history,
        maxSteps: Int = this.maxSteps,
        maxTotalTokens: Int? = this.maxTotalTokens,
        timeoutMs: Long? = this.timeoutMs,
        metadata: Map<String, String> = this.metadata,
    ): AgentRequest = AgentRequest(input, tools, history, maxSteps, maxTotalTokens, timeoutMs, metadata)

    private fun fields(): List<Any?> = listOf(input, tools, history, maxSteps, maxTotalTokens, timeoutMs, metadata)

    override fun equals(other: Any?): Boolean = this === other || (other is AgentRequest && fields() == other.fields())

    override fun hashCode(): Int = fields().hashCode()

    override fun toString(): String =
        "AgentRequest(input=$input, tools=$tools, history=$history, maxSteps=$maxSteps, " +
            "maxTotalTokens=$maxTotalTokens, timeoutMs=$timeoutMs, metadata=$metadata)"

    private companion object {
        const val DEFAULT_MAX_STEPS = 10
    }
}
