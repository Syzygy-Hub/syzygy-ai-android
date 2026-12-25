package com.syzygy.ai.agents

import com.syzygy.ai.contracts.AICancellationException
import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.agents.AgentProtocol
import com.syzygy.ai.contracts.agents.AgentRequest
import com.syzygy.ai.contracts.agents.AgentResult
import com.syzygy.ai.contracts.agents.AgentStep
import com.syzygy.ai.contracts.agents.AgentStepStatus
import com.syzygy.ai.contracts.agents.AgentStopReason
import com.syzygy.ai.contracts.agents.AgentTool
import com.syzygy.ai.contracts.agents.ToolResult
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMProvider
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.llm.ToolCallResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * A tool-calling loop over an [LLMProvider]. Tools run one at a time, in the order requested.
 *
 * Provider failures are thrown as [AIError]. Cancelling the calling coroutine throws
 * [AICancellationException]; a cancellation raised by the provider itself is thrown as [AIError].
 * Both carry the code `cancelled`.
 *
 * @param approve Asked before running a tool that requires approval. Without it such calls are denied.
 */
class Agent(
    private val provider: LLMProvider,
    private val model: String,
    private val systemPrompt: String? = null,
    private val approve: (suspend (ToolCall) -> Boolean)? = null,
) : AgentProtocol {
    override suspend fun run(request: AgentRequest): AgentResult =
        try {
            runWithLimit(request)
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive) throw e
            throw AICancellationException(AIError(AIErrorCode.CANCELLED, "Agent run was cancelled", cause = e))
        }

    private suspend fun runWithLimit(request: AgentRequest): AgentResult {
        val limit = request.timeoutMs ?: return loop(request)
        return withTimeoutOrNull(limit) { loop(request) }
            ?: throw AIError(AIErrorCode.TIMEOUT, "Agent run timed out after $limit ms")
    }

    private suspend fun loop(request: AgentRequest): AgentResult {
        val transcript = request.history.toMutableList()
        transcript.add(LLMMessage(Role.USER, request.input))
        val system = listOfNotNull(systemPrompt?.let { LLMMessage(Role.SYSTEM, it) })
        val tools = request.tools.associateBy { it.name }
        val definitions = request.tools.map { it.definition }
        val steps = mutableListOf<AgentStep>()
        var usage: TokenUsage? = null
        var modelCalls = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val response = complete(LLMRequest(system + transcript, model, tools = definitions))
            modelCalls++
            response.tokenUsage?.let { usage = usage?.plus(it) ?: it }
            transcript.add(LLMMessage(Role.ASSISTANT, response.parts, response.toolCalls))

            val cutOff = cutOffReason(response.finishReason)
            val stop =
                when {
                    response.toolCalls.isEmpty() -> cutOff ?: AgentStopReason.COMPLETED
                    cutOff != null -> cutOff
                    modelCalls >= request.maxSteps -> AgentStopReason.MAX_STEPS
                    reached(usage, request.maxTotalTokens) -> AgentStopReason.TOKEN_LIMIT
                    else -> null
                }

            for (call in response.toolCalls) {
                val step =
                    if (stop == null) {
                        runTool(call, tools[call.name])
                    } else {
                        failed(call, AgentStepStatus.SKIPPED, "Tool was not run")
                    }
                steps.add(step)
                val result = ToolCallResult(call.id, step.result.output, step.result.isError)
                transcript.add(LLMMessage(Role.TOOL, step.result.output, toolCallResult = result))
            }

            if (stop != null) return AgentResult(response.content, steps, usage, stop, transcript)
        }
    }

    private fun cutOffReason(reason: FinishReason?): AgentStopReason? =
        when (reason) {
            FinishReason.LENGTH -> AgentStopReason.LENGTH
            FinishReason.CONTENT_FILTER -> AgentStopReason.CONTENT_FILTER
            else -> null
        }

    private fun reached(
        usage: TokenUsage?,
        limit: Int?,
    ): Boolean = limit != null && (usage?.totalTokens ?: 0) >= limit

    private suspend fun complete(request: LLMRequest): LLMResponse =
        try {
            provider.complete(request)
        } catch (e: AIError) {
            throw e
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw AIError(AIErrorCode.CANCELLED, "Request was cancelled", cause = e)
        } catch (e: Exception) {
            throw AIError(AIErrorCode.PROVIDER, "Provider failed", cause = e)
        }

    private suspend fun runTool(
        call: ToolCall,
        tool: AgentTool?,
    ): AgentStep {
        if (tool == null) return failed(call, AgentStepStatus.NOT_FOUND, "Unknown tool: ${call.name}")
        if (call.invalidArguments != null) {
            return failed(call, AgentStepStatus.INVALID_ARGUMENTS, "Invalid tool arguments")
        }
        return try {
            if (tool.requiresApproval && approve?.invoke(call) != true) {
                return failed(call, AgentStepStatus.DENIED, "Tool call was denied")
            }
            val result =
                withTimeoutOrNull(tool.timeoutMs) { tool.execute(call.arguments) }
                    ?: return failed(call, AgentStepStatus.TIMEOUT, "Tool execution timed out")
            AgentStep(call, result, if (result.isError) AgentStepStatus.ERROR else AgentStepStatus.OK)
        } catch (e: CancellationException) {
            // Rethrows when the run itself is cancelled; otherwise the tool cancelled its own work.
            currentCoroutineContext().ensureActive()
            failed(call, AgentStepStatus.ERROR, TOOL_FAILED)
        } catch (_: Exception) {
            // The exception text is not sent to the model: it may hold private data.
            failed(call, AgentStepStatus.ERROR, TOOL_FAILED)
        }
    }

    private fun failed(
        call: ToolCall,
        status: AgentStepStatus,
        message: String,
    ): AgentStep = AgentStep(call, ToolResult(message, isError = true), status)

    private companion object {
        const val TOOL_FAILED = "Tool execution failed"
    }
}
