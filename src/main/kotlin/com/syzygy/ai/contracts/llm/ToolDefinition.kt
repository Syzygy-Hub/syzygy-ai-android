package com.syzygy.ai.contracts.llm

import com.syzygy.ai.types.JSONObject

/** What the model is told about a tool. [inputSchema] is a JSON Schema object. */
data class ToolDefinition(
    val name: String,
    val description: String,
    val inputSchema: JSONObject,
)
