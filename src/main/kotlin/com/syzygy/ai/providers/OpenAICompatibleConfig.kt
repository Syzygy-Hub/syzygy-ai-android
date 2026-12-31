package com.syzygy.ai.providers

/**
 * Settings for [OpenAICompatibleProvider].
 *
 * @property baseUrl Server address including `/v1`.
 * @property apiKey Asked before every request; no `Authorization` header is sent when it returns
 *   `null` or an empty string.
 * @property headers Extra headers added to every request.
 * @property timeoutMs For `complete`, the limit for the whole request. For `stream`, the longest
 *   wait for the next piece of the response. 0 or less times out at once.
 * @property maxTokensField JSON field that carries `maxTokens`.
 * @property allowInsecureHttp Permits plain http to hosts other than this machine.
 */
class OpenAICompatibleConfig(
    val baseUrl: String,
    val apiKey: suspend () -> String? = { null },
    val headers: Map<String, String> = emptyMap(),
    val providerName: String = "openai-compatible",
    val timeoutMs: Long = 60_000,
    val maxTokensField: String = "max_tokens",
    val includeUsageInStream: Boolean = true,
    val allowInsecureHttp: Boolean = false,
)
