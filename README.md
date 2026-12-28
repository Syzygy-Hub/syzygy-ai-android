[![JVM](https://img.shields.io/badge/JVM-17-7F77DD?style=flat)](https://openjdk.org/) [![Kotlin](https://img.shields.io/badge/Kotlin-2.2+-1D9E75?logo=kotlin&logoColor=white&style=flat)](https://kotlinlang.org) [![CI](https://img.shields.io/github/actions/workflow/status/Syzygy-Hub/syzygy-ai-android/ci.yml?label=ci&style=flat)](https://github.com/Syzygy-Hub/syzygy-ai-android/actions/workflows/ci.yml) [![Version](https://img.shields.io/badge/version-3.5.7-D85A30?style=flat)](https://github.com/Syzygy-Hub/syzygy-ai-android/releases) [![License](https://img.shields.io/badge/License-MIT-green?style=flat)](LICENSE)

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="https://raw.githubusercontent.com/Syzygy-Hub/.github/main/brand/assets/banners/syzygy-banner-dark-1200.png">
  <img src="https://raw.githubusercontent.com/Syzygy-Hub/.github/main/brand/assets/banners/syzygy-banner-light-1200.png" alt="Syzygy" width="600">
</picture>

# syzygy-ai-android

The AI layer of the Syzygy ecosystem for Android (Kotlin, plain JVM library): LLM, agent, embedding, RAG and memory contracts, providers for OpenAI-compatible servers, Claude, any other service and a fake one, in-memory memory and search, and a tool-calling agent.

> **v3.5.0** adds `OpenAICompatibleProvider` (complete and streaming), `Agent`, content parts, one `AIError` with stable codes and JSON parsing. It has breaking changes; see [CHANGELOG.md](CHANGELOG.md).

## Quick start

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

`userEnteredKey()` stands for your own function. Read [API keys](#api-keys) before shipping.

`baseUrl` includes `/v1`. Plain http is accepted only for `localhost`, `127.0.0.1` and `[::1]` unless `allowInsecureHttp` is set. (On a device or emulator, Android's cleartext policy also applies.) Requests are never retried, redirects are never followed and nothing is logged. Set `maxTokensField = "max_completion_tokens"` for servers that need it.

## Streaming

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

Events: `TextDelta`, `ThinkingDelta`, `ToolCallStart`, `ToolCallDelta`, `ToolCallEnd`, `Usage`, `Done`. A successful stream ends with exactly one `Done`; a failed one throws and has none. Cancelling the collector aborts the request.

## Tools and agent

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

- `maxSteps` (default 10) is the maximum number of model calls. Tool calls from the last allowed response are not run and the result's `stopReason` is `MAX_STEPS`.
- `maxTotalTokens` and `timeoutMs` limit a whole run.
- A tool with `requiresApproval = true` runs only if the agent's `approve` callback returns `true`.
- Unknown tools, bad arguments, denials, timeouts (`timeoutMs`, default 30 000) and exceptions are sent back to the model as error results. Exception text is not sent.
- Tool time limits use coroutine cancellation: wrap blocking work in `runInterruptible`.

## Errors

Every failure is an `AIError` with a `code` (constants in `AIErrorCode`), and where known a `status`, `retryAfterMs` and `cause`.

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

Codes: `authentication`, `permission_denied`, `rate_limited`, `network`, `timeout`, `invalid_request`, `not_found`, `context_length_exceeded`, `provider`, `invalid_response`, `stream_interrupted`, `cancelled`.

`e.toSyzygyError()` gives the same error as a Foundation `SyzygyError`, for shared error screens. (`AIError` itself cannot implement it, as its `code` is a `String`.)

Cancelling your own coroutine works as usual in Kotlin. Inside it, `Agent.run` throws `AICancellationException` (a `CancellationException` with code `cancelled`); `complete` and `stream` throw the plain `CancellationException`.

`timeoutMs` (default 60 000, or `LLMRequest.timeoutMs`) limits a whole `complete` call; for `stream` it is the longest wait for the next piece.

## Claude

```kotlin
import com.syzygy.ai.providers.ClaudeConfig
import com.syzygy.ai.providers.ClaudeProvider

val claude = ClaudeProvider(ClaudeConfig(apiKey = { userEnteredKey() }))
```

It posts to `{baseUrl}/v1/messages` (default `https://api.anthropic.com`), with plain http only for this machine unless `allowInsecureHttp` is set. `LLMRequest.model` names the model and `maxTokens` defaults to 16000.

- `temperature` and `topP` are **never sent**: this API version rejects them.
- `ResponseFormat.JsonSchema` is supported; `ResponseFormat.JsonObject` fails with `invalid_request`.
- `File` parts fail with `invalid_request`, and `Thinking` parts are not sent back.

## Any other service

`CustomLLMProvider` takes a `CustomProviderSpec`: you build the request, read the full reply and read the stream lines. The library does the transport, https rule, timeouts, cancellation and errors.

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

## Without a service

`FakeLLMProvider(delayMs = 30, failWith = null)` needs no key or network. It answers a tool result with "Done.", a user message containing "dark mode" or "light mode" with a `set_theme` tool call, and anything else with "This is a demo reply. No AI service is connected." Set `failWith` to an `AIErrorCode` to show error states.

## Memory and search

`InMemoryMemoryManager` and `InMemoryRAGProvider` rank by shared words and keep everything in memory.

```kotlin
import com.syzygy.ai.rag.InMemoryRAGProvider

suspend fun search(): String? {
    val documents = InMemoryRAGProvider()
    documents.add("1", "Refunds take five days", mapOf("topic" to "billing"))
    return documents.retrieve("refunds").firstOrNull()?.content
}
```

## API keys

**Never put a provider key inside an app.** Anyone can extract it and spend your money. In production, point `baseUrl` at your own server, which holds the key and checks the app user's login:

```kotlin
fun appProvider(sessionToken: String) =
    OpenAICompatibleProvider(
        OpenAICompatibleConfig(
            baseUrl = "https://api.yourapp.example/v1",
            headers = mapOf("X-Session-Token" to sessionToken),
        ),
    )
```

A key in the app is acceptable only for local testing, or when each user enters their own.

## Transport

The default `HttpUrlConnectionTransport` uses `HttpURLConnection`. Pass your own `HttpTransport` to `OpenAICompatibleProvider` to use another client; it must not follow redirects, retry or log.

On a plain JVM (not Android), a request cancelled while its body is being read returns at once, but the socket closes only when the next piece of the body arrives or the read times out, and a 401 error carries no server message.

## Contracts

| Contract | Description |
|---|---|
| `LLMProvider` | `complete` and `stream` |
| `AgentProtocol` | Tool-calling agent loop, implemented by `Agent` |
| `EmbeddingProvider` | Text embeddings |
| `RAGProvider` | Retrieval, implemented by `InMemoryRAGProvider`; `RAGOptions.maxResults` defaults to 10 |
| `MemoryManager`, `NamespacedMemoryManager` | Conversation memory, implemented by `InMemoryMemoryManager` |

`Embedding` has no implementation here.

Full ecosystem architecture: [ecosystem-fragment.md](https://github.com/Syzygy-Hub/.github/blob/main/docs/ecosystem-fragment.md)

## Release Process

Releases follow the Syzygy tag-push release flow:

1. Create a `release/X.X.X` branch
2. Bump the version in `syzygy.yml`, `build.gradle.kts` (`syzygyVersion` variable), `SyzygyAI.VERSION` (`src/main/kotlin/com/syzygy/ai/SyzygyAI.kt`), the README badge and install snippet, and `CHANGELOG.md`
3. Open a PR to `main` and wait for CI to pass
4. Merge the PR
5. Push the tag: `git tag X.X.X` and `git push origin X.X.X`
6. The tag push triggers the org-level release workflow which validates `syzygy.yml` matches the tag, extracts the CHANGELOG entry, and creates the GitHub Release. JitPack auto-builds from the tag.

For the full release standard see the [Syzygy-Hub/.github release standard](https://github.com/Syzygy-Hub/.github/blob/main/engineering/standards/release-standard.md).

## Platforms

| Platform | Min Version | Package Manager | Status |
|---|---|---|---|
| Android / JVM | JVM 17 | JitPack | ✅ Supported |

## Requirements

- Kotlin 2.2+ (built with Kotlin 2.2.10)
- JVM 17 (published as a JVM 17 JAR)

> **Note:** This library uses the Kotlin JVM plugin and publishes as a JAR (not an Android AAR). This is intentional: it has no Android framework dependencies. Android apps need the `INTERNET` permission. Consumers on Android can add it as a JVM dependency directly.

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

## Foundation Dependency

`syzygy-ai-android` depends on `syzygy-foundation-android` via `api` (transitive), so you do not need to declare Foundation separately when you already depend on AI.

**Depends on:** `syzygy-foundation-android` >= 3.5.0

**Used by:** application modules and AI service implementations.

## Development Setup

> **JDK requirement:** CI targets JDK 17. Local builds should use JDK 17 to match CI.

After cloning, install the pre-push hook to run a Gradle build check before every push:

```bash
bash scripts/install-hooks.sh
```

The hook runs `./gradlew build` and blocks the push if the build fails. To bypass in an emergency: `git push --no-verify`.

## Contributing

Contributions are welcome. Please follow the [Syzygy engineering standards](https://github.com/Syzygy-Hub/.github/tree/main/engineering/standards) when submitting pull requests.

## License

MIT © [Ayush Kumar Sethi](https://github.com/aks5686). See [LICENSE](LICENSE).
