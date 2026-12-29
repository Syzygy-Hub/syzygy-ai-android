[![JVM](https://img.shields.io/badge/JVM-17-7F77DD?style=flat)](https://openjdk.org/) [![Kotlin](https://img.shields.io/badge/Kotlin-2.2+-1D9E75?logo=kotlin&logoColor=white&style=flat)](https://kotlinlang.org) [![CI](https://img.shields.io/github/actions/workflow/status/Syzygy-Hub/syzygy-ai-android/ci.yml?label=ci&style=flat)](https://github.com/Syzygy-Hub/syzygy-ai-android/actions/workflows/ci.yml) [![Version](https://img.shields.io/badge/version-3.5.7-D85A30?style=flat)](https://github.com/Syzygy-Hub/syzygy-ai-android/releases) [![License](https://img.shields.io/badge/License-MIT-green?style=flat)](LICENSE)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/Syzygy-Hub/.github/main/brand/assets/banners/syzygy-banner-dark-1200.png">
  <img src="https://raw.githubusercontent.com/Syzygy-Hub/.github/main/brand/assets/banners/syzygy-banner-light-1200.png" alt="Syzygy" width="600">
</picture>

# syzygy-ai-android

The AI layer of the Syzygy ecosystem for Android: LLM providers, a tool-calling agent, in-memory memory and search, and the AI contracts.

## About

syzygy-ai-android connects a Android app to a language model through one `LLMProvider` interface, with OpenAI-compatible, Claude, custom and fake providers, and builds tool calling, memory and search on top. It depends on Foundation only and has no third-party dependencies or provider SDKs.

### Ecosystem

Part of the Syzygy cross-platform mobile ecosystem. See the [ecosystem architecture](https://github.com/Syzygy-Hub/.github/blob/main/engineering/architecture/syzygy-ecosystem.md).

## Platforms

| Platform | Min Version | Package Manager | Status |
|---|---|---|---|
| Android | JVM 17 | JitPack | ✅ Supported |

## Requirements

- Kotlin 2.2+ (built with Kotlin 2.2.10)
- JVM 17 (published as a JVM 17 JAR)

### Dependencies

`syzygy-foundation-android` 3.5.0 or later. It is an `api` dependency, so you need not declare it separately.

## Installation

```kotlin
// In settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://jitpack.io") }
    }
}

// In build.gradle.kts
implementation("com.github.Syzygy-Hub:syzygy-ai-android:3.5.7")
```

## Architecture

**Module structure:**

- `syzygy-ai-android` — one plain Kotlin/JVM library (a JAR, not an AAR, as it has no Android framework dependencies); packages under `com.syzygy.ai`

**Depends on:** syzygy-foundation-android

**Used by:** apps, such as syzygy-base-android

## Modules

| Type | Description |
|---|---|
| `LLMProvider` | `complete` and `stream` over an LLM backend |
| `OpenAICompatibleProvider` | `LLMProvider` for any OpenAI chat completions server |
| `ClaudeProvider` | `LLMProvider` for the Claude Messages API |
| `CustomLLMProvider` | `LLMProvider` for any other server, from your own request and response mapping |
| `FakeLLMProvider` | Deterministic replies with no key or network, for demos and tests |
| `Agent` / `AgentProtocol` | Tool-calling loop |
| `InMemoryMemoryManager` | `NamespacedMemoryManager` kept in memory |
| `InMemoryRAGProvider` | `RAGProvider` that searches documents kept in memory |
| `MemoryManager` / `NamespacedMemoryManager` | Conversation memory (contract) |
| `RAGProvider` | Retrieval (contract); cap results with `RAGOptions.maxResults` (default 10) |
| `EmbeddingProvider` | Text embeddings (contract only; no implementation here) |

### Connection rules

- Plain `http` is accepted only for `localhost`, `127.0.0.1` and `[::1]` unless `allowInsecureHttp` (default off) is set on the OpenAI-style, Claude or custom connector.
- The OpenAI-style base URL includes `/v1`. A base URL with `user@host` is refused, and its trailing slashes are ignored.
- Requests are never retried and nothing is logged. Redirects are not followed, so the key cannot leak to another host (see Platform Notes where the platform differs).
- The timeout (default 60 s) limits a whole `complete` call, including the key function and building the request; for `stream` it limits each wait for data.

### Errors

Providers and agents throw `AIError`, with a `code`, and where known `status`, `retryAfterMs` (from `retry-after` on any error status) and `cause`. The codes are the same strings on every Syzygy platform: `authentication`, `permission_denied`, `rate_limited`, `network`, `timeout`, `invalid_request`, `not_found`, `context_length_exceeded`, `provider`, `invalid_response`, `stream_interrupted`, `cancelled`.

Error messages never contain the key, or a header value of yours of 4 characters or more, with or without its scheme (`Bearer`): it reads `[redacted]`. An `AIError` thrown by your key function passes through unchanged. `toSyzygyError()` gives the Foundation `SyzygyError` view, so error screens can take it and `isRetryable` works.

## Usage

### API keys

**Never put a provider key inside an app.** Anyone can extract it and spend your money. In production, point the base URL at your own server, which holds the key and checks the app user's login: send that login token in `headers` and give no `apiKey`. A key in the app is acceptable only for local testing, or when each user enters their own (keep it in secure storage).

```kotlin
fun appProvider(sessionToken: String) =
    OpenAICompatibleProvider(
        OpenAICompatibleConfig(
            baseUrl = "https://api.yourapp.example/v1",
            headers = mapOf("X-Session-Token" to sessionToken),
        ),
    )
```

### Quick start

```kotlin
import com.syzygy.ai.contracts.llm.LLMMessage
import com.syzygy.ai.contracts.llm.LLMRequest
import com.syzygy.ai.contracts.llm.Role
import com.syzygy.ai.providers.OpenAICompatibleConfig
import com.syzygy.ai.providers.OpenAICompatibleProvider

val provider =
    OpenAICompatibleProvider(
        OpenAICompatibleConfig(baseUrl = "https://api.example.com/v1", apiKey = { userEnteredKey() }),
    )

suspend fun ask(question: String): String {
    val request = LLMRequest(listOf(LLMMessage(Role.USER, question)), model = "your-model")
    return provider.complete(request).content
}
```

### Streaming

```kotlin
import com.syzygy.ai.contracts.llm.LLMStreamEvent

suspend fun print(request: LLMRequest) {
    provider.stream(request).collect { event ->
        when (event) {
            is LLMStreamEvent.TextDelta -> print(event.text)
            is LLMStreamEvent.ToolCallEnd -> println(event.toolCall)
            is LLMStreamEvent.Done -> println(event.response.finishReason)
            else -> Unit
        }
    }
}
```

A successful stream ends with exactly one done event carrying the full response. A failure throws, with no done event. Cancelling aborts the request.

### Tools and agent

```kotlin
import com.syzygy.ai.agents.Agent
import com.syzygy.ai.contracts.agents.AgentRequest
import com.syzygy.ai.contracts.agents.AgentTool
import com.syzygy.ai.contracts.agents.ToolResult
import com.syzygy.ai.types.JSONValue

val schema =
    JSONValue.parse(
        """{"type":"object","properties":{"a":{"type":"integer"},"b":{"type":"integer"}},"required":["a","b"]}""",
    ).objectOrNull.orEmpty()

val add =
    AgentTool("add", "Adds two whole numbers", schema) { arguments ->
        val a = arguments["a"]?.intOrNull
        val b = arguments["b"]?.intOrNull
        if (a == null || b == null) {
            ToolResult("a and b must be whole numbers", isError = true)
        } else {
            ToolResult((a + b).toString())
        }
    }

suspend fun solve(): String {
    val agent = Agent(provider, model = "your-model", systemPrompt = "Be brief.")
    val result = agent.run(AgentRequest("What is 2 + 3?", tools = listOf(add), maxSteps = 5))
    println(result.stopReason)
    return result.finalAnswer
}
```

- `maxSteps` (default 10) is the maximum number of model calls. Tools requested by the last allowed response are not run, and the stop reason is max steps. `maxTotalTokens` works the same way, and `timeoutMs` limits a whole run.
- A tool that requires approval runs only if the `approve` callback returns true; no callback means denied.
- An unknown tool, bad arguments, a denial, a tool timeout (`timeoutMs`, default 30 s) or a thrown error is reported to the model and the loop goes on. Exception text is never sent to the model.
- `result.messages` is the transcript without the system prompt; pass it as `history` to continue.

### Handling errors

```kotlin
import com.syzygy.ai.contracts.AIError
import com.syzygy.ai.contracts.AIErrorCode

suspend fun askOrExplain(question: String): String =
    try {
        ask(question)
    } catch (e: AIError) {
        when (e.code) {
            AIErrorCode.RATE_LIMITED -> "Try again in ${e.retryAfterMs ?: 1000} ms"
            AIErrorCode.AUTHENTICATION -> "Check the key"
            else -> "Failed: ${e.code}"
        }
    }
```

### Claude

```kotlin
import com.syzygy.ai.providers.ClaudeConfig
import com.syzygy.ai.providers.ClaudeProvider

val claude = ClaudeProvider(ClaudeConfig(apiKey = { userEnteredKey() }))
```

It posts to `{baseUrl}/v1/messages` (default `https://api.anthropic.com`) with `anthropic-version: 2026-10-21`. The model comes from the request; without a `maxTokens`, 16000 is sent.

- `temperature` and `topP` are never sent: this API version rejects them.
- The JSON schema response format works. The plain JSON-object format and file parts are `invalid_request` errors.
- Thinking parts are returned but never sent back.
- The library's `anthropic-version` and `content-type` win over your headers, an `x-api-key` among them is ignored, and an empty system message is not sent. A reply that names no model reports the requested one.
- Errors inside a 2xx reply or the stream map by type as the HTTP statuses do; "prompt is too long" is `context_length_exceeded`. A reply to `stream` that is not an event stream is `stream_interrupted`, and a tool call without a name is `invalid_response`.

### Any other server

You say how to build the request and read the reply; the library does transport, the HTTPS rule, timeouts, cancellation, HTTP errors (mapped as for the OpenAI-style connector) and the "stream ended early" error. `Content-Type: application/json` is added when your request has none. The stream reader gets blank lines too. Only a final `done` with no parts and no tool calls is filled from the earlier events (with thinking, text and tool calls, plus usage if it had none); otherwise it is kept as is.

```kotlin
import com.syzygy.ai.contracts.llm.LLMResponse
import com.syzygy.ai.contracts.llm.LLMStreamEvent
import com.syzygy.ai.providers.CustomLLMProvider
import com.syzygy.ai.providers.CustomProviderSpec
import com.syzygy.ai.providers.CustomRequest
import com.syzygy.ai.providers.CustomStreamReader

val custom =
    CustomLLMProvider(
        CustomProviderSpec(
            buildRequest = { request, _ ->
                CustomRequest("https://api.yourapp.example/reply", request.messages.last().text)
            },
            readResponse = { body -> LLMResponse(body) },
            newStreamReader = {
                val reply = StringBuilder()
                CustomStreamReader { line ->
                    if (line == "END") {
                        listOf(LLMStreamEvent.Done(LLMResponse(reply.toString())))
                    } else {
                        reply.append(line)
                        listOf(LLMStreamEvent.TextDelta(line))
                    }
                }
            },
        ),
    )
```

### Fake provider

`FakeLLMProvider` needs no key or network. It looks at the last message: "dark mode" or "light mode" from the user returns a `set_theme` tool call, a tool result returns "Done.", and anything else returns "This is a demo reply. No AI service is connected." `delayMs` (default 30) paces it (use 0 in tests), and `failWith` makes it fail with a chosen `AIError` code.

```kotlin
import com.syzygy.ai.providers.FakeLLMProvider

val demo = FakeLLMProvider()
```

### Memory and search

Both keep everything in memory only and are safe to call from several threads. Words are runs of letters, combining marks and digits. `InMemoryMemoryManager` ranks entries by how many different query words they have, then by newest; `retrieveFromNamespace` without a limit returns all. Adding a RAG document again moves it to the end. The namespaced operations are `addToNamespace`, `retrieveFromNamespace`, `deleteEntry` and `clearNamespace` on all four platforms.

```kotlin
import com.syzygy.ai.rag.InMemoryRAGProvider

suspend fun search(): String? {
    val documents = InMemoryRAGProvider()
    documents.add("1", "Refunds take five days", mapOf("topic" to "billing"))
    return documents.retrieve("refunds").firstOrNull()?.content
}
```

## Platform Notes

- `userEnteredKey()` in the samples stands for your own function
- Set `maxTokensField = "max_completion_tokens"` for servers that need it
- Android apps need the `INTERNET` permission, and Android's cleartext policy also applies to plain `http`
- `AIError` cannot implement `SyzygyError`, as its `code` is a `String`
- A `timeoutMs` of 0 or less times out at once
- Cancelling your own coroutine works as usual: `Agent.run` throws `AICancellationException` (a `CancellationException` with code `cancelled`); `complete` and `stream` throw the plain `CancellationException`
- Tool time limits use coroutine cancellation: wrap blocking work in `runInterruptible`

### Transport

The default `HttpUrlConnectionTransport` uses `HttpURLConnection`. Pass your own `HttpTransport` to `OpenAICompatibleProvider` to use another client; it must not follow redirects, retry or log.

On a plain JVM (not Android), a request cancelled while its body is being read returns at once, but the socket closes only when the next piece of the body arrives or the read times out, and a 401 error carries no server message.

## Contributing

Contributions are welcome. Please follow the [Syzygy engineering standards](https://github.com/Syzygy-Hub/.github/tree/main/engineering/standards) when submitting pull requests.

### Development Setup

CI targets JDK 17. Local builds should use JDK 17 to match CI.

After cloning, install the pre-push hook to run a Gradle build check before every push:

```bash
bash scripts/install-hooks.sh
```

The hook runs `./gradlew build` and blocks the push if the build fails. To bypass in an emergency: `git push --no-verify`.

## Releases

Releases follow a tag-based flow:

1. Create a `release/X.X.X` branch
2. Bump the version in `syzygy.yml`, `build.gradle.kts` (`syzygyVersion`), `SyzygyAI.VERSION` (`src/main/kotlin/com/syzygy/ai/SyzygyAI.kt`) and the README badge and install snippet, and update `CHANGELOG.md`
3. Open a PR to `main` and wait for CI to pass
4. Merge the PR
5. Push the tag: `git tag X.X.X` and `git push origin X.X.X`
6. CI validates the tag and creates the GitHub Release. JitPack builds from the tag.

See the [Syzygy Release Standard](https://github.com/Syzygy-Hub/.github/blob/main/engineering/standards/release-standard.md).

### Upgrading

3.5.0 adds `OpenAICompatibleProvider`, `Agent`, content parts and one `AIError` with stable codes, and has breaking changes; see the [CHANGELOG](CHANGELOG.md).

## License

MIT, [Ayush Kumar Sethi](https://github.com/aks5686). See [LICENSE](LICENSE).
