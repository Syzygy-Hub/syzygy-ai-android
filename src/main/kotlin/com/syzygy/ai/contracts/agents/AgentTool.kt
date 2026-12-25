package com.syzygy.ai.contracts.agents

import com.syzygy.ai.contracts.llm.ToolDefinition
import com.syzygy.ai.types.JSONObject

/**
 * A tool an agent can run.
 *
 * @property requiresApproval The agent runs the tool only if its approver allows the call.
 * @property timeoutMs Time limit for one call. It is enforced by coroutine cancellation, so wrap
 *   blocking work in `runInterruptible`.
 */
data class AgentTool(
    val definition: ToolDefinition,
    val requiresApproval: Boolean = false,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    val execute: suspend (JSONObject) -> ToolResult,
) {
    constructor(
        name: String,
        description: String,
        inputSchema: JSONObject,
        requiresApproval: Boolean = false,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        execute: suspend (JSONObject) -> ToolResult,
    ) : this(ToolDefinition(name, description, inputSchema), requiresApproval, timeoutMs, execute)

    val name: String get() = definition.name

    companion object {
        const val DEFAULT_TIMEOUT_MS = 30_000L
    }
}
