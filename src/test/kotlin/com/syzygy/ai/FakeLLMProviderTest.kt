package com.syzygy.ai

import com.syzygy.ai.agents.Agent
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.agents.AgentRequest
import com.syzygy.ai.contracts.agents.AgentTool
import com.syzygy.ai.contracts.agents.ToolResult
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.llm.ToolCallResult
import com.syzygy.ai.providers.FakeLLMProvider
import com.syzygy.ai.types.JSONValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals

class FakeLLMProviderTest {
    private val fake = FakeLLMProvider(delayMs = 0)

    private fun ask(message: LLMMessage) = blocking { fake.complete(LLMRequest(listOf(message), "any")) }

    private fun themeCall(theme: String) = call("set_theme", "theme" to JSONValue.StringValue(theme))

    private fun call(
        name: String,
        argument: Pair<String, JSONValue>,
    ) = ToolCall("fake-call-1", name, mapOf(argument))

    @Test
    fun `plain message gets the demo reply`() {
        val response = blocking { fake.complete(request("hello there")) }

        assertEquals("This is a demo reply. No AI service is connected.", response.content)
        assertEquals(FinishReason.STOP, response.finishReason)
        assertEquals("fake-1", response.id)
        assertEquals("fake", response.modelName)
        assertEquals("fake", response.providerName)
        assertEquals(TokenUsage(2, 10, 12), response.tokenUsage)
    }

    @Test
    fun `dark and light mode call set_theme in any case`() {
        val dark = ask(LLMMessage(Role.USER, "Use DARK Mode please"))
        assertEquals("Switching to dark mode.", dark.content)
        assertEquals(listOf(themeCall("dark")), dark.toolCalls)
        assertEquals(FinishReason.TOOL_CALL, dark.finishReason)

        val light = ask(LLMMessage(Role.USER, "light mode"))
        assertEquals("Switching to light mode.", light.content)
        assertEquals(listOf(themeCall("light")), light.toolCalls)
    }

    @Test
    fun `a tool result gets Done`() {
        val message = LLMMessage(Role.TOOL, "dark mode", toolCallResult = ToolCallResult("fake-call-1", "dark mode"))

        val response = ask(message)

        assertEquals("Done.", response.content)
        assertEquals(emptyList(), response.toolCalls)
    }

    @Test
    fun `stream sends words, then tool events, usage and done`() {
        val events = blocking { fake.stream(request("dark mode")).toList() }

        assertEquals(
            listOf("Switching ", "to ", "dark ", "mode."),
            events.filterIsInstance<LLMStreamEvent.TextDelta>().map { it.text },
        )
        assertEquals(
            listOf("ToolCallStart", "ToolCallDelta", "ToolCallEnd", "Usage", "Done"),
            events.drop(4).map { it.javaClass.simpleName },
        )
        assertEquals(blocking { fake.complete(request("dark mode")) }, (events.last() as LLMStreamEvent.Done).response)
    }

    @Test
    fun `failWith fails both calls`() {
        val failing = FakeLLMProvider(delayMs = 0, failWith = AIErrorCode.RATE_LIMITED)

        assertEquals(AIErrorCode.RATE_LIMITED, failure { failing.complete(request()) }.code)
        assertEquals(AIErrorCode.RATE_LIMITED, failure { failing.stream(request()).toList() }.code)
    }

    @Test
    fun `cancelling stops the stream`() {
        val received = mutableListOf<LLMStreamEvent>()
        blocking {
            val job = launch { FakeLLMProvider(delayMs = 40).stream(request()).collect { received.add(it) } }
            while (received.isEmpty()) delay(5)
            job.cancel()
            job.join()
        }
        val count = received.size

        Thread.sleep(150)

        assertEquals(count, received.size)
        assertEquals(0, received.filterIsInstance<LLMStreamEvent.Done>().size)
    }

    @Test
    fun `works with the agent`() {
        val themes = mutableListOf<String>()
        val tool =
            AgentTool("set_theme", "Sets the theme", emptyMap()) { arguments ->
                themes.add(arguments["theme"]?.stringOrNull.orEmpty())
                ToolResult("ok")
            }

        val result = blocking { Agent(fake, model = "fake").run(AgentRequest("dark mode", tools = listOf(tool))) }

        assertEquals("Done.", result.finalAnswer)
        assertEquals(listOf("dark"), themes)
    }
}
