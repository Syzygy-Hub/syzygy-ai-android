package com.syzygy.ai.providers

import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode
import com.syzygy.ai.contracts.llm.ContentPart
import com.syzygy.ai.contracts.llm.FinishReason
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.ResponseFormat
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.contracts.llm.TokenUsage
import com.syzygy.ai.contracts.llm.ToolCall
import com.syzygy.ai.contracts.llm.ToolChoice
import com.syzygy.ai.types.JSONObject
import com.syzygy.ai.types.JSONValue

/** Mapping between the Syzygy types and the Messages API JSON. */
internal object ClaudeWire {
    private const val DEFAULT_MAX_TOKENS = 16_000

    fun requestBody(
        request: LLMRequest,
        stream: Boolean,
    ): String {
        val body = linkedMapOf<String, JSONValue>()
        body["model"] = json(request.model)
        body["max_tokens"] = JSONValue.Number((request.maxTokens ?: DEFAULT_MAX_TOKENS).toDouble())
        val (system, others) = request.messages.partition { it.role == Role.SYSTEM }
        val prompt = system.map { it.text }.filter { it.isNotEmpty() }
        if (prompt.isNotEmpty()) body["system"] = json(prompt.joinToString("\n\n"))
        body["messages"] = JSONValue.Array(messages(others))
        if (request.stopSequences.isNotEmpty()) {
            body["stop_sequences"] = JSONValue.Array(request.stopSequences.map(::json))
        }
        if (request.tools.isNotEmpty()) {
            body["tools"] =
                JSONValue.Array(
                    request.tools.map {
                        obj(
                            "name" to json(it.name),
                            "description" to json(it.description),
                            "input_schema" to JSONValue.Object(it.inputSchema),
                        )
                    },
                )
        }
        request.toolChoice?.let { body["tool_choice"] = toolChoice(it) }
        when (val format = request.responseFormat) {
            null, ResponseFormat.Text -> Unit
            ResponseFormat.JsonObject ->
                throw AIError(
                    AIErrorCode.INVALID_REQUEST,
                    "The JSON object response format is not supported; give a JSON schema",
                )
            is ResponseFormat.JsonSchema ->
                body["output_config"] =
                    obj("format" to obj("type" to json("json_schema"), "schema" to JSONValue.Object(format.schema)))
        }
        if (stream) body["stream"] = JSONValue.Bool(true)
        return JSONValue.Object(body).stringify()
    }

    private fun json(text: String): JSONValue = JSONValue.StringValue(text)

    private fun obj(vararg entries: Pair<String, JSONValue>): JSONValue = JSONValue.Object(linkedMapOf(*entries))

    private fun toolChoice(choice: ToolChoice): JSONValue =
        when (choice) {
            ToolChoice.Auto -> obj("type" to json("auto"))
            ToolChoice.None -> obj("type" to json("none"))
            ToolChoice.Required -> obj("type" to json("any"))
            is ToolChoice.Tool -> obj("type" to json("tool"), "name" to json(choice.name))
        }

    /** Tool results in a row share one `user` message. Messages with nothing to send are left out. */
    private fun messages(messages: List<LLMMessage>): List<JSONValue> {
        val out = mutableListOf<JSONValue>()
        val results = mutableListOf<JSONValue>()

        fun add(
            role: String,
            blocks: List<JSONValue>,
        ) {
            if (blocks.isNotEmpty()) out.add(obj("role" to json(role), "content" to JSONValue.Array(blocks)))
        }

        fun flush() {
            add("user", results.toList())
            results.clear()
        }

        for (message in messages) {
            if (message.role == Role.TOOL) {
                results.add(toolResult(message))
                continue
            }
            flush()
            val blocks = message.parts.mapNotNull(::block).toMutableList()
            if (message.role == Role.ASSISTANT) {
                message.toolCalls.forEach {
                    blocks.add(
                        obj(
                            "type" to json("tool_use"),
                            "id" to json(it.id),
                            "name" to json(it.name),
                            "input" to JSONValue.Object(it.arguments),
                        ),
                    )
                }
            }
            add(if (message.role == Role.ASSISTANT) "assistant" else "user", blocks)
        }
        flush()
        return out
    }

    private fun toolResult(message: LLMMessage): JSONValue {
        val result =
            message.toolCallResult
                ?: throw AIError(AIErrorCode.INVALID_REQUEST, "A tool message needs a toolCallResult")
        val block =
            linkedMapOf(
                "type" to json("tool_result"),
                "tool_use_id" to json(result.toolCallId),
                "content" to json(result.content),
            )
        if (result.isError) block["is_error"] = JSONValue.Bool(true)
        return JSONValue.Object(block)
    }

    private fun block(part: ContentPart): JSONValue? =
        when (part) {
            is ContentPart.Text ->
                part.text.takeIf { it.isNotEmpty() }?.let { obj("type" to json("text"), "text" to json(it)) }
            is ContentPart.Image -> obj("type" to json("image"), "source" to imageSource(part))
            is ContentPart.File -> throw AIError(AIErrorCode.INVALID_REQUEST, "File parts are not supported")
            is ContentPart.Thinking -> null
        }

    private fun imageSource(image: ContentPart.Image): JSONValue {
        val url = image.url
        return if (url != null) {
            obj("type" to json("url"), "url" to json(url))
        } else {
            obj(
                "type" to json("base64"),
                "media_type" to json(image.mimeType.orEmpty()),
                "data" to json(image.data.orEmpty()),
            )
        }
    }

    fun response(
        root: JSONObject,
        providerName: String,
        requestedModel: String,
        status: Int,
        redact: Redactor,
    ): LLMResponse {
        if (root["type"]?.stringOrNull == "error") throw reportedError(root, redact, status)
        val content =
            root["content"]?.arrayOrNull
                ?: throw AIError(AIErrorCode.INVALID_RESPONSE, "Response has no content", status)
        val parts = mutableListOf<ContentPart>()
        val calls = mutableListOf<ToolCall>()
        for (block in content.mapNotNull { it.objectOrNull }) {
            when (block["type"]?.stringOrNull) {
                "text" -> block["text"]?.stringOrNull?.let { parts.add(ContentPart.Text(it)) }
                "thinking" ->
                    block["thinking"]?.stringOrNull?.let {
                        parts.add(ContentPart.Thinking(it, block["signature"]?.stringOrNull))
                    }
                "tool_use" -> {
                    val name =
                        block["name"]?.stringOrNull?.takeIf { it.isNotEmpty() }
                            ?: throw AIError(AIErrorCode.INVALID_RESPONSE, "Tool call has no name", status)
                    val id = block["id"]?.stringOrNull ?: "call_${calls.size}"
                    calls.add(ToolCall(id, name, block["input"]?.objectOrNull.orEmpty()))
                }
            }
        }
        val raw = root["stop_reason"]?.stringOrNull
        return LLMResponse(
            parts = parts,
            toolCalls = calls,
            finishReason = raw?.let(::finishReason),
            rawFinishReason = raw,
            tokenUsage = root["usage"]?.objectOrNull?.let(::usage),
            providerName = providerName,
            modelName = root["model"]?.stringOrNull ?: requestedModel,
            id = root["id"]?.stringOrNull,
        )
    }

    /** An `error` object sent in place of a reply or inside a stream. */
    fun reportedError(
        root: JSONObject,
        redact: Redactor,
        status: Int? = null,
    ): AIError {
        val error = root["error"]?.objectOrNull
        val reported = error?.get("message")?.stringOrNull
        // The same codes as the HTTP statuses that carry these types.
        val code =
            when (error?.get("type")?.stringOrNull) {
                "authentication_error" -> AIErrorCode.AUTHENTICATION
                "billing_error", "permission_error" -> AIErrorCode.PERMISSION_DENIED
                "not_found_error" -> AIErrorCode.NOT_FOUND
                "rate_limit_error" -> AIErrorCode.RATE_LIMITED
                "timeout_error" -> AIErrorCode.TIMEOUT
                "request_too_large" -> AIErrorCode.INVALID_REQUEST
                "invalid_request_error" ->
                    if (ProviderHttp.promptTooLong(reported)) {
                        AIErrorCode.CONTEXT_LENGTH_EXCEEDED
                    } else {
                        AIErrorCode.INVALID_REQUEST
                    }
                else -> AIErrorCode.PROVIDER
            }
        val message = error?.get("message")?.stringOrNull?.let { redact(it) }
        return AIError(code, message ?: "The provider reported an error", status)
    }

    fun finishReason(raw: String): FinishReason =
        when (raw) {
            "end_turn", "stop_sequence" -> FinishReason.STOP
            "max_tokens", "model_context_window_exceeded" -> FinishReason.LENGTH
            "tool_use" -> FinishReason.TOOL_CALL
            "refusal" -> FinishReason.CONTENT_FILTER
            else -> FinishReason.UNKNOWN
        }

    fun usage(value: JSONObject): TokenUsage {
        val cacheRead = value["cache_read_input_tokens"]?.intOrNull
        val prompt =
            (value["input_tokens"]?.intOrNull ?: 0) + (cacheRead ?: 0) +
                (value["cache_creation_input_tokens"]?.intOrNull ?: 0)
        val completion = value["output_tokens"]?.intOrNull ?: 0
        return TokenUsage(prompt, completion, prompt + completion, cachedPromptTokens = cacheRead)
    }
}
