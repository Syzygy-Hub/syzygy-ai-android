package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.types.JSONObject
import com.syzygy.ai.types.JSONValue
import java.util.TreeMap

/** Turns the SSE lines of one Messages API stream into events. */
internal class ClaudeStream(
    private val providerName: String,
    private val requestedModel: String,
    private val redact: Redactor,
) : LineReader {
    private class Block(
        val type: String,
        val id: String,
        val name: String,
        val callIndex: Int,
        val initialInput: JSONObject,
    ) {
        val text = StringBuilder()
        var signature: String? = null
        var ended = false

        fun add(
            piece: String,
            events: MutableList<LLMStreamEvent>,
            event: (String) -> LLMStreamEvent,
        ) {
            if (piece.isEmpty()) return
            text.append(piece)
            events.add(event(piece))
        }
    }

    private val blocks = TreeMap<Int, Block>()
    private val calls = mutableListOf<ToolCall>()
    private var callCount = 0

    /** Counts from `message_start`, replaced by those of `message_delta`. */
    private val counts = linkedMapOf<String, JSONValue>()
    private var rawFinishReason: String? = null
    private var model: String? = null
    private var id: String? = null

    override fun read(
        line: String,
        complete: Boolean,
    ): List<LLMStreamEvent> {
        if (!line.startsWith("data:")) return emptyList()
        val data = line.removePrefix("data:").trim()
        if (data.isEmpty()) return emptyList()
        val event = JSONValue.parseOrNull(data)?.objectOrNull
        if (event == null) {
            if (!complete) return emptyList()
            throw AIError(AIErrorCode.INVALID_RESPONSE, "Stream data is not a JSON object")
        }
        val events = mutableListOf<LLMStreamEvent>()
        when (event["type"]?.stringOrNull) {
            "message_start" -> start(event["message"]?.objectOrNull.orEmpty())
            "content_block_start" -> blockStart(event, events)
            "content_block_delta" -> blockDelta(event, events)
            "content_block_stop" -> blocks[index(event)]?.let { end(it, events) }
            "message_delta" -> {
                event["delta"]?.objectOrNull?.get("stop_reason")?.stringOrNull?.let { rawFinishReason = it }
                event["usage"]?.objectOrNull?.let { counts.putAll(it) }
            }
            "message_stop" -> finish(events)
            "error" -> throw ClaudeWire.reportedError(event, redact)
        }
        return events
    }

    private fun index(event: JSONObject): Int = event["index"]?.intOrNull ?: 0

    private fun start(message: JSONObject) {
        id = message["id"]?.stringOrNull
        model = message["model"]?.stringOrNull
        message["usage"]?.objectOrNull?.let { counts.putAll(it) }
    }

    private fun blockStart(
        event: JSONObject,
        events: MutableList<LLMStreamEvent>,
    ) {
        val content = event["content_block"]?.objectOrNull ?: return
        val type = content["type"]?.stringOrNull ?: return
        val isCall = type == "tool_use"
        val block =
            Block(
                type = type,
                id = content["id"]?.stringOrNull ?: "call_$callCount",
                name = content["name"]?.stringOrNull.orEmpty(),
                callIndex = if (isCall) callCount++ else -1,
                initialInput = content["input"]?.objectOrNull.orEmpty(),
            )
        blocks[index(event)] = block
        if (isCall) {
            if (block.name.isEmpty()) throw AIError(AIErrorCode.INVALID_RESPONSE, "Tool call has no name")
            events.add(LLMStreamEvent.ToolCallStart(block.callIndex, block.id, block.name))
        }
        // Text already in the block counts, as its deltas do.
        when (type) {
            "text" -> content["text"]?.stringOrNull?.let { block.add(it, events, LLMStreamEvent::TextDelta) }
            "thinking" ->
                content["thinking"]?.stringOrNull?.let { block.add(it, events, LLMStreamEvent::ThinkingDelta) }
        }
    }

    private fun blockDelta(
        event: JSONObject,
        events: MutableList<LLMStreamEvent>,
    ) {
        val block = blocks[index(event)] ?: return
        val delta = event["delta"]?.objectOrNull ?: return
        when (delta["type"]?.stringOrNull) {
            "text_delta" ->
                delta["text"]?.stringOrNull?.let {
                    block.text.append(it)
                    events.add(LLMStreamEvent.TextDelta(it))
                }
            "thinking_delta" ->
                delta["thinking"]?.stringOrNull?.let {
                    block.text.append(it)
                    events.add(LLMStreamEvent.ThinkingDelta(it))
                }
            "signature_delta" -> block.signature = delta["signature"]?.stringOrNull
            "input_json_delta" ->
                delta["partial_json"]?.stringOrNull?.takeIf { it.isNotEmpty() && block.callIndex >= 0 }?.let {
                    block.text.append(it)
                    events.add(LLMStreamEvent.ToolCallDelta(block.callIndex, it))
                }
        }
    }

    private fun end(
        block: Block,
        events: MutableList<LLMStreamEvent>,
    ) {
        if (block.ended || block.callIndex < 0) return
        block.ended = true
        val call =
            if (block.text.isEmpty()) {
                ToolCall(block.id, block.name, block.initialInput)
            } else {
                ToolCall.parse(block.id, block.name, block.text.toString())
            }
        calls.add(call)
        events.add(LLMStreamEvent.ToolCallEnd(block.callIndex, call))
    }

    private fun finish(events: MutableList<LLMStreamEvent>) {
        blocks.values.forEach { end(it, events) }
        val parts =
            blocks.values.mapNotNull {
                when {
                    it.text.isEmpty() -> null
                    it.type == "text" -> ContentPart.Text(it.text.toString())
                    it.type == "thinking" -> ContentPart.Thinking(it.text.toString(), it.signature)
                    else -> null
                }
            }
        val usage = if (counts.isEmpty()) null else ClaudeWire.usage(counts)
        usage?.let { events.add(LLMStreamEvent.Usage(it)) }
        events.add(
            LLMStreamEvent.Done(
                LLMResponse(
                    parts = parts,
                    toolCalls = calls.toList(),
                    finishReason = rawFinishReason?.let(ClaudeWire::finishReason),
                    rawFinishReason = rawFinishReason,
                    tokenUsage = usage,
                    providerName = providerName,
                    modelName = model ?: requestedModel,
                    id = id,
                ),
            ),
        )
    }
}
