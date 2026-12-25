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

/** Mapping between the Syzygy types and the Chat Completions JSON. */
internal object OpenAIWire {
    fun requestBody(
        request: LLMRequest,
        config: OpenAICompatibleConfig,
        stream: Boolean,
    ): String {
        val body = linkedMapOf<String, JSONValue>()
        body["model"] = json(request.model)
        body["messages"] = JSONValue.Array(request.messages.map(::message))
        request.temperature?.let { body["temperature"] = JSONValue.Number(it) }
        request.topP?.let { body["top_p"] = JSONValue.Number(it) }
        if (request.stopSequences.isNotEmpty()) {
            body["stop"] = JSONValue.Array(request.stopSequences.map(::json))
        }
        request.maxTokens?.let { body[config.maxTokensField] = JSONValue.Number(it.toDouble()) }
        if (request.tools.isNotEmpty()) {
            body["tools"] =
                JSONValue.Array(
                    request.tools.map {
                        function(
                            "name" to json(it.name),
                            "description" to json(it.description),
                            "parameters" to JSONValue.Object(it.inputSchema),
                        )
                    },
                )
        }
        request.toolChoice?.let { body["tool_choice"] = toolChoice(it) }
        request.responseFormat?.let { format -> responseFormat(format)?.let { body["response_format"] = it } }
        if (stream) {
            body["stream"] = JSONValue.Bool(true)
            if (config.includeUsageInStream) body["stream_options"] = obj("include_usage" to JSONValue.Bool(true))
        }
        return JSONValue.Object(body).stringify()
    }

    private fun json(text: String): JSONValue = JSONValue.StringValue(text)

    private fun obj(vararg entries: Pair<String, JSONValue>): JSONValue = JSONValue.Object(linkedMapOf(*entries))

    private fun function(vararg entries: Pair<String, JSONValue>): JSONValue =
        obj(
            "type" to json("function"),
            "function" to obj(*entries),
        )

    private fun toolChoice(choice: ToolChoice): JSONValue =
        when (choice) {
            ToolChoice.Auto -> json("auto")
            ToolChoice.None -> json("none")
            ToolChoice.Required -> json("required")
            is ToolChoice.Tool -> function("name" to json(choice.name))
        }

    private fun responseFormat(format: ResponseFormat): JSONValue? =
        when (format) {
            ResponseFormat.Text -> null
            ResponseFormat.JsonObject -> obj("type" to json("json_object"))
            is ResponseFormat.JsonSchema ->
                obj(
                    "type" to json("json_schema"),
                    "json_schema" to
                        obj(
                            "name" to json(format.name),
                            "schema" to JSONValue.Object(format.schema),
                            "strict" to JSONValue.Bool(format.strict),
                        ),
                )
        }

    private fun message(message: LLMMessage): JSONValue {
        val role = json(message.role.name.lowercase())
        if (message.role == Role.TOOL) {
            val result =
                message.toolCallResult
                    ?: throw AIError(AIErrorCode.INVALID_REQUEST, "A tool message needs a toolCallResult")
            return obj("role" to role, "tool_call_id" to json(result.toolCallId), "content" to json(result.content))
        }
        val parts = message.parts.filterNot { it is ContentPart.Thinking }
        val single = parts.singleOrNull()
        val content =
            when {
                single is ContentPart.Text -> json(single.text)
                parts.isNotEmpty() -> JSONValue.Array(parts.mapNotNull(::part))
                message.toolCalls.isNotEmpty() -> JSONValue.Null
                else -> json("")
            }
        val out = linkedMapOf("role" to role, "content" to content)
        if (message.role == Role.ASSISTANT && message.toolCalls.isNotEmpty()) {
            if (message.text.isEmpty() && parts.all { it is ContentPart.Text }) out["content"] = JSONValue.Null
            out["tool_calls"] =
                JSONValue.Array(
                    message.toolCalls.map {
                        obj(
                            "id" to json(it.id),
                            "type" to json("function"),
                            "function" to
                                obj(
                                    "name" to json(it.name),
                                    "arguments" to json(JSONValue.Object(it.arguments).stringify()),
                                ),
                        )
                    },
                )
        }
        return JSONValue.Object(out)
    }

    private fun part(part: ContentPart): JSONValue? =
        when (part) {
            is ContentPart.Text -> obj("type" to json("text"), "text" to json(part.text))
            is ContentPart.Image -> {
                val url = part.url ?: dataUrl(part.mimeType.orEmpty(), part.data.orEmpty())
                obj("type" to json("image_url"), "image_url" to obj("url" to json(url)))
            }
            is ContentPart.File ->
                obj(
                    "type" to json("file"),
                    "file" to
                        JSONValue.Object(
                            listOfNotNull(
                                part.filename?.let { "filename" to json(it) },
                                "file_data" to json(dataUrl(part.mimeType, part.data)),
                            ).toMap(),
                        ),
                )
            is ContentPart.Thinking -> null
        }

    private fun dataUrl(
        mimeType: String,
        data: String,
    ): String = "data:$mimeType;base64,$data"

    fun response(
        root: JSONObject,
        providerName: String,
        requestedModel: String,
    ): LLMResponse {
        val choice = root["choices"]?.arrayOrNull?.firstOrNull()?.objectOrNull
        val message = choice?.get("message")?.objectOrNull
        if (choice == null || message == null) {
            throw AIError(AIErrorCode.INVALID_RESPONSE, "Response has no message")
        }
        val parts = mutableListOf<ContentPart>()
        reasoning(message)?.let { parts.add(ContentPart.Thinking(it)) }
        text(message["content"])?.let { parts.add(ContentPart.Text(it)) }
        val calls =
            message["tool_calls"]?.arrayOrNull.orEmpty().mapIndexed { index, value ->
                val call = value.objectOrNull
                val function = call?.get("function")?.objectOrNull
                val name =
                    function?.get("name")?.stringOrNull
                        ?: throw AIError(AIErrorCode.INVALID_RESPONSE, "Tool call has no function name")
                val id = call["id"]?.stringOrNull?.takeIf { it.isNotEmpty() } ?: "call_$index"
                when (val arguments = function["arguments"]) {
                    is JSONValue.Object -> ToolCall(id, name, arguments.value)
                    else -> ToolCall.parse(id, name, arguments?.stringOrNull.orEmpty())
                }
            }
        val raw = choice["finish_reason"]?.stringOrNull
        return LLMResponse(
            parts = parts,
            toolCalls = calls,
            finishReason = raw?.let(::finishReason),
            rawFinishReason = raw,
            tokenUsage = usage(root["usage"]),
            providerName = providerName,
            modelName = root["model"]?.stringOrNull ?: requestedModel,
            id = root["id"]?.stringOrNull,
        )
    }

    /** Text content, given as a string or as an array of text parts. */
    fun text(content: JSONValue?): String? {
        val text =
            content?.stringOrNull
                ?: content?.arrayOrNull?.joinToString("") { it.objectOrNull?.get("text")?.stringOrNull.orEmpty() }
        return text?.takeIf { it.isNotEmpty() }
    }

    fun reasoning(message: JSONObject): String? =
        (message["reasoning_content"]?.stringOrNull?.takeIf { it.isNotEmpty() } ?: message["reasoning"]?.stringOrNull)
            ?.takeIf { it.isNotEmpty() }

    fun finishReason(raw: String): FinishReason =
        when (raw) {
            "stop" -> FinishReason.STOP
            "length" -> FinishReason.LENGTH
            "tool_calls", "function_call" -> FinishReason.TOOL_CALL
            "content_filter" -> FinishReason.CONTENT_FILTER
            else -> FinishReason.UNKNOWN
        }

    fun usage(value: JSONValue?): TokenUsage? {
        val usage = value?.objectOrNull ?: return null
        val prompt = usage["prompt_tokens"]?.intOrNull ?: 0
        val completion = usage["completion_tokens"]?.intOrNull ?: 0
        return TokenUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = usage["total_tokens"]?.intOrNull ?: (prompt + completion),
            cachedPromptTokens = usage["prompt_tokens_details"]?.objectOrNull?.get("cached_tokens")?.intOrNull,
            reasoningTokens = usage["completion_tokens_details"]?.objectOrNull?.get("reasoning_tokens")?.intOrNull,
        )
    }
}
