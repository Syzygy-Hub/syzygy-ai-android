package com.syzygy.ai

import com.syzygy.ai.agents.Agent
import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.agents.AgentRequest
import com.syzygy.ai.contracts.agents.AgentStepStatus
import com.syzygy.ai.contracts.agents.AgentStopReason
import com.syzygy.ai.contracts.agents.AgentTool
import com.syzygy.ai.contracts.agents.ToolResult
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.ToolCall
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentTest {
    private val call = ToolCall("c1", "add", emptyMap())
    private val add = AgentTool("add", "Adds", emptyMap()) { ToolResult("3") }

    private fun answering(vararg responses: LLMResponse): ScriptedProvider {
        val queue = ArrayDeque(responses.toList())
        return ScriptedProvider { queue.removeFirst() }
    }

    @Test
    fun `calls of a cut-off response are not run`() {
        val expected =
            mapOf(
                FinishReason.LENGTH to AgentStopReason.LENGTH,
                FinishReason.CONTENT_FILTER to AgentStopReason.CONTENT_FILTER,
            )
        for ((finish, stop) in expected) {
            val provider = answering(LLMResponse("partial", listOf(call), finish))
            val result = blocking { Agent(provider, "m").run(AgentRequest("hi", listOf(add))) }
            assertEquals(stop, result.stopReason)
            assertEquals(AgentStepStatus.SKIPPED, result.steps.single().status)
            assertEquals("partial", result.finalAnswer)
        }
    }

    @Test
    fun `invalid arguments, error results and a tool's own timeout go back to the model`() {
        val calls =
            listOf(
                ToolCall.parse("1", "add", "{oops"),
                ToolCall("2", "fail", emptyMap()),
                ToolCall("3", "inner", emptyMap()),
            )
        val fail = AgentTool("fail", "", emptyMap()) { ToolResult("bad input", isError = true) }
        val inner = AgentTool("inner", "", emptyMap()) { withTimeout(1) { awaitCancellation() } }
        val provider = answering(LLMResponse("", calls), LLMResponse("done"))
        val result = blocking { Agent(provider, "m").run(AgentRequest("hi", listOf(add, fail, inner))) }
        assertEquals(
            listOf(AgentStepStatus.INVALID_ARGUMENTS, AgentStepStatus.ERROR, AgentStepStatus.ERROR),
            result.steps.map { it.status },
        )
        assertEquals("done", result.finalAnswer)
    }

    @Test
    fun `an approved tool runs and history comes first`() {
        val guarded = AgentTool("add", "", emptyMap(), requiresApproval = true) { ToolResult("3") }
        val provider = answering(LLMResponse("", listOf(call)), LLMResponse("done"))
        val history = listOf(LLMMessage(Role.USER, "earlier"))
        val result =
            blocking {
                Agent(provider, "m", approve = { true }).run(AgentRequest("hi", listOf(guarded), history))
            }
        assertEquals(AgentStepStatus.OK, result.steps.single().status)
        assertEquals("earlier", result.messages.first().text)
        assertEquals(null, result.tokenUsage)
    }

    @Test
    fun `the run timeout throws timeout`() {
        val slow = ScriptedProvider { awaitCancellation() }
        assertEquals("timeout", failure { Agent(slow, "m").run(AgentRequest("hi", timeoutMs = 50)) }.code)
        val hang = AgentTool("add", "", emptyMap()) { awaitCancellation() }
        val provider = answering(LLMResponse("", listOf(call)))
        val request = AgentRequest("hi", listOf(hang), timeoutMs = 50)
        assertEquals("timeout", failure { Agent(provider, "m").run(request) }.code)
    }

    @Test
    fun `a caller's timeout or parent still sees normal Kotlin cancellation`() {
        val slow = ScriptedProvider { awaitCancellation() }
        blocking {
            assertNull(withTimeoutOrNull(50) { Agent(slow, "m").run(AgentRequest("hi")) })
            assertFailsWith<TimeoutCancellationException> {
                withTimeout(50) { Agent(slow, "m").run(AgentRequest("hi")) }
            }
            // A cancelled child must not fail its parent.
            val job = launch { Agent(slow, "m").run(AgentRequest("hi")) }
            delay(50)
            job.cancelAndJoin()
            assertTrue(isActive)
        }
    }

    @Test
    fun `tool result texts are fixed`() {
        val calls =
            listOf(
                ToolCall("1", "missing", emptyMap()),
                ToolCall.parse("2", "add", "[1]"),
                ToolCall("3", "guarded", emptyMap()),
                ToolCall("4", "slow", emptyMap()),
                ToolCall("5", "broken", emptyMap()),
            )
        val tools =
            listOf(
                add,
                AgentTool("guarded", "", emptyMap(), requiresApproval = true) { ToolResult("x") },
                AgentTool("slow", "", emptyMap(), timeoutMs = 1) { awaitCancellation() },
                AgentTool("broken", "", emptyMap()) { error("private") },
            )
        val provider = answering(LLMResponse("", calls), LLMResponse("", listOf(call)))
        val result = blocking { Agent(provider, "m").run(AgentRequest("hi", tools, maxSteps = 2)) }
        assertEquals(
            listOf(
                "Unknown tool: missing",
                "Invalid tool arguments",
                "Tool call was denied",
                "Tool execution timed out",
                "Tool execution failed",
                "Tool was not run",
            ),
            result.steps.map { it.result.output },
        )
    }

    @Test
    fun `provider errors keep their code`() {
        val failing = ScriptedProvider { throw AIError("rate_limited", "slow down") }
        assertEquals("rate_limited", failure { Agent(failing, "m").run(AgentRequest("hi")) }.code)
        val broken = ScriptedProvider { error("oops") }
        assertEquals("provider", failure { Agent(broken, "m").run(AgentRequest("hi")) }.code)
    }
}
