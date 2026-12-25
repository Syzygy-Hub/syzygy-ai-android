package com.syzygy.ai.contracts.llm

import com.syzygy.ai.types.JSONObject
import com.syzygy.ai.types.JSONValue

/**
 * A tool invocation requested by the model.
 *
 * @property id Provider-assigned identifier used to correlate the result.
 * @property name Name of the tool to invoke.
 * @property arguments Arguments for the tool as a JSON object.
 * @property invalidArguments The raw argument text when it could not be parsed into an object;
 *   [arguments] is then empty.
 */
data class ToolCall(
    val id: String,
    val name: String,
    val arguments: JSONObject,
    val invalidArguments: String? = null,
) {
    companion object {
        /** Builds a call from argument text. An empty string means no arguments. */
        fun parse(
            id: String,
            name: String,
            rawArguments: String,
        ): ToolCall {
            if (rawArguments.isEmpty()) return ToolCall(id, name, emptyMap())
            val arguments = JSONValue.parseOrNull(rawArguments)?.objectOrNull
            return ToolCall(id, name, arguments ?: emptyMap(), if (arguments == null) rawArguments else null)
        }
    }
}
