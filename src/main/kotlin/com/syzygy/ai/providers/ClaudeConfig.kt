package com.syzygy.ai.providers

/**
 * Settings for [ClaudeProvider].
 *
 * @property apiKey Asked before every request; no `x-api-key` header is sent when it returns `null`
 *   or an empty string. The key is never logged or put in an error.
 * @property baseUrl Server address without `/v1`.
 * @property headers Extra headers added to every request.
 * @property timeoutMs For `complete`, the limit for the whole request. For `stream`, the longest
 *   wait for the next piece of the response.
 * @property allowInsecureHttp Permits plain http to hosts other than this machine.
 */
class ClaudeConfig(
    val apiKey: suspend () -> String? = { null },
    val baseUrl: String = "https://api.anthropic.com",
    val headers: Map<String, String> = emptyMap(),
    val providerName: String = "claude",
    val timeoutMs: Long = 60_000,
    val allowInsecureHttp: Boolean = false,
)
