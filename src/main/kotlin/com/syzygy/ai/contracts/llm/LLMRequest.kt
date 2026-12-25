package com.syzygy.ai.contracts.llm

import com.syzygy.ai.types.JSONObject

sealed class ToolChoice {
    object Auto : ToolChoice()

    object None : ToolChoice()

    object Required : ToolChoice()

    data class Tool(val name: String) : ToolChoice()
}

sealed class ResponseFormat {
    object Text : ResponseFormat()

    object JsonObject : ResponseFormat()

    data class JsonSchema(
        val name: String,
        val schema: JSONObject,
        val strict: Boolean = false,
    ) : ResponseFormat()
}

/**
 * Input to an LLM call.
 *
 * @property tools Tools the model may call.
 * @property timeoutMs Overrides the provider's timeout for this request.
 */
data class LLMRequest(
    val messages: List<LLMMessage>,
    val model: String,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    val topP: Double? = null,
    val stopSequences: List<String> = emptyList(),
    val tools: List<ToolDefinition> = emptyList(),
    val toolChoice: ToolChoice? = null,
    val responseFormat: ResponseFormat? = null,
    val timeoutMs: Long? = null,
    val requestId: String? = null,
    val correlationId: String? = null,
)
