package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.types.JSONObject
import com.syzygy.ai.types.JSONValue
import java.io.ByteArrayOutputStream
import java.util.TreeMap

/**
 * Splits bytes into lines. Splitting on the newline byte before decoding keeps multi-byte
 * characters whole, however the network chunks them.
 */
internal class LineBuffer {
    private val pending = ByteArrayOutputStream()

    fun add(bytes: ByteArray): List<String> {
        val lines = mutableListOf<String>()
        var start = 0
        for (index in bytes.indices) {
            if (bytes[index] != NEWLINE) continue
            pending.write(bytes, start, index - start)
            lines.add(take())
            start = index + 1
        }
        pending.write(bytes, start, bytes.size - start)
        return lines
    }

    /** The last line, when the body did not end with a newline. */
    fun rest(): String = take()

    private fun take(): String {
        val line = pending.toByteArray().toString(Charsets.UTF_8).removeSuffix("\r")
        pending.reset()
        return line
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}

/** Turns SSE lines into stream events and collects the final response. */
internal class StreamAssembler(
    private val providerName: String,
    private val requestedModel: String,
    private val redact: (String) -> String,
) {
    private class Call(val index: Int) {
        var id = ""
        var name = ""
        var started = false
        val arguments = StringBuilder()

        fun resolvedId(): String = id.ifEmpty { "call_$index" }
    }

    private val text = StringBuilder()
    private val thinking = StringBuilder()
    private val calls = TreeMap<Int, Call>()
    private val finished = mutableListOf<ToolCall>()
    private var usage: TokenUsage? = null
    private var rawFinishReason: String? = null
    private var model: String? = null
    private var id: String? = null

    /** True once `[DONE]` has arrived. */
    var sawDone = false
        private set

    /** True once any `data:` line has arrived. */
    var sawData = false
        private set

    val hasFinishReason: Boolean get() = rawFinishReason != null

    /** [complete] is false for an unterminated last line, which may be cut off. */
    fun accept(
        line: String,
        complete: Boolean = true,
    ): List<LLMStreamEvent> {
        if (sawDone || !line.startsWith("data:")) return emptyList()
        sawData = true
        val data = line.removePrefix("data:").trim()
        if (data.isEmpty()) return emptyList()
        if (data == "[DONE]") {
            sawDone = true
            return emptyList()
        }
        val chunk = JSONValue.parseOrNull(data)?.objectOrNull
        if (chunk == null) {
            if (!complete) return emptyList()
            throw AIError(AIErrorCode.INVALID_RESPONSE, "Stream data is not a JSON object")
        }
        return accept(chunk)
    }

    private fun accept(chunk: JSONObject): List<LLMStreamEvent> {
        chunk["error"]?.objectOrNull?.let { error ->
            val detail = error["message"]?.stringOrNull?.let(redact)
            throw AIError(AIErrorCode.PROVIDER, detail ?: "The provider reported an error in the stream")
        }
        chunk["id"]?.stringOrNull?.let { id = it }
        chunk["model"]?.stringOrNull?.let { model = it }
        OpenAIWire.usage(chunk["usage"])?.let { usage = it }

        val choice =
            chunk["choices"]?.arrayOrNull.orEmpty()
                .mapNotNull { it.objectOrNull }
                .firstOrNull { (it["index"]?.intOrNull ?: 0) == 0 }
        if (choice == null || hasFinishReason) return emptyList()

        val events = mutableListOf<LLMStreamEvent>()
        choice["delta"]?.objectOrNull?.let { delta ->
            OpenAIWire.reasoning(delta)?.let {
                thinking.append(it)
                events.add(LLMStreamEvent.ThinkingDelta(it))
            }
            OpenAIWire.text(delta["content"])?.let {
                text.append(it)
                events.add(LLMStreamEvent.TextDelta(it))
            }
            delta["tool_calls"]?.arrayOrNull.orEmpty()
                .mapNotNull { it.objectOrNull }
                .forEach { toolCall(it, events) }
        }
        choice["finish_reason"]?.stringOrNull?.let {
            rawFinishReason = it
            endToolCalls(events)
        }
        return events
    }

    private fun toolCall(
        delta: JSONObject,
        events: MutableList<LLMStreamEvent>,
    ) {
        val newId = delta["id"]?.stringOrNull.orEmpty()
        // Servers that omit the index send a new id for each new call.
        val index =
            delta["index"]?.intOrNull
                ?: calls.values.firstOrNull { it.id == newId }?.index
                ?: if (calls.isEmpty()) 0 else calls.lastKey() + (if (newId.isEmpty()) 0 else 1)
        val call = calls.getOrPut(index) { Call(index) }
        if (call.id.isEmpty()) call.id = newId
        val function = delta["function"]?.objectOrNull
        if (call.name.isEmpty()) call.name = function?.get("name")?.stringOrNull.orEmpty()
        val arguments = function?.get("arguments")?.stringOrNull.orEmpty()
        call.arguments.append(arguments)

        if (!call.started) {
            // Fragments that arrive before the name are held back and sent after the start.
            if (call.name.isNotEmpty()) start(call, events)
        } else if (arguments.isNotEmpty()) {
            events.add(LLMStreamEvent.ToolCallDelta(index, arguments))
        }
    }

    private fun start(
        call: Call,
        events: MutableList<LLMStreamEvent>,
    ) {
        call.started = true
        events.add(LLMStreamEvent.ToolCallStart(call.index, call.resolvedId(), call.name))
        if (call.arguments.isNotEmpty()) {
            events.add(LLMStreamEvent.ToolCallDelta(call.index, call.arguments.toString()))
        }
    }

    private fun endToolCalls(events: MutableList<LLMStreamEvent>) {
        for (call in calls.values) {
            if (!call.started) start(call, events)
            val toolCall = ToolCall.parse(call.resolvedId(), call.name, call.arguments.toString())
            finished.add(toolCall)
            events.add(LLMStreamEvent.ToolCallEnd(call.index, toolCall))
        }
    }

    /** The closing events, once the body has ended. */
    fun finish(): List<LLMStreamEvent> {
        val raw =
            rawFinishReason
                ?: throw AIError(AIErrorCode.STREAM_INTERRUPTED, "The stream ended before the response was finished")
        val parts = mutableListOf<ContentPart>()
        if (thinking.isNotEmpty()) parts.add(ContentPart.Thinking(thinking.toString()))
        if (text.isNotEmpty()) parts.add(ContentPart.Text(text.toString()))
        val response =
            LLMResponse(
                parts = parts,
                toolCalls = finished.toList(),
                finishReason = OpenAIWire.finishReason(raw),
                rawFinishReason = raw,
                tokenUsage = usage,
                providerName = providerName,
                modelName = model ?: requestedModel,
                id = id,
            )
        return listOfNotNull(usage?.let { LLMStreamEvent.Usage(it) }, LLMStreamEvent.Done(response))
    }
}
