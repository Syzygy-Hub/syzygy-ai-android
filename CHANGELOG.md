# Changelog

All notable changes to this project will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased]

## [3.5.7] - 2026-12-31

### Added
- `ClaudeProvider` and `ClaudeConfig`, for the Claude Messages API; `temperature` and `top_p` are never sent
- `CustomLLMProvider`, `CustomProviderSpec`, `CustomRequest` and `CustomStreamReader`, for any other service
- `FakeLLMProvider`, with canned replies and no network
- `InMemoryMemoryManager` and `InMemoryRAGProvider`
- `AIError.toSyzygyError()`, the error as a Foundation `SyzygyError`

### Changed
- Requires Foundation 3.5.7.
- Built with Kotlin 2.4.21; apps on Kotlin 2.2 or later still compile
- `OpenAICompatibleProvider`: keys and header values in error messages are replaced by `[redacted]` (was `***`), also without their `Bearer` scheme
- `OpenAICompatibleProvider`: a base URL with `user@host` is refused, and the `complete` time limit also covers the key function and building the request

## [3.5.0] - 2026-12-26

### Breaking Changes
- **BREAKING:** `LLMMessage(role, content)` is now `LLMMessage(role, parts)`; `content` is gone and `toolCalls` is a non-null list. Migration: `LLMMessage(role, "text")` still works; read `message.text`.
- **BREAKING:** `LLMMessage.Role` is now the top-level `Role`. Migration: replace `LLMMessage.Role.USER` with `Role.USER`.
- **BREAKING:** `LLMRequest.tools` is `List<ToolDefinition>` (never null) and the constructor's parameter order changed. Migration: pass `agentTools.map { it.definition }` and use named arguments.
- **BREAKING:** `LLMResponse.content` is now computed from `parts`, `toolCalls` is never null, and `FinishReason` gains `UNKNOWN`. Migration: use `toolCalls.isEmpty()`, add the `UNKNOWN` branch, and use `copy(parts = ...)` instead of `copy(content = ...)`.
- **BREAKING:** `LLMProvider.stream` returns `Flow<LLMStreamEvent>`; `LLMChunk` and `StreamContract` are removed. Migration: collect `TextDelta` for text and `Done` for the final response.
- **BREAKING:** `AIError` is one class with a `code` instead of a sealed hierarchy. Migration: replace `is AIError.RateLimited` with `e.code == AIErrorCode.RATE_LIMITED` (and likewise for the others).
- **BREAKING:** `AgentTool` is `(definition, requiresApproval, timeoutMs, execute)`; `execute` takes a `JSONObject`, and `ToolSchema` and `ToolInput` are removed. Migration: give the schema as `JSONValue` and read arguments with `stringOrNull`, `intOrNull` and similar.
- **BREAKING:** `AgentStep` is `(toolCall, result, status)`; `action`, `input`, `output` and `metadata` are removed. Migration: use `toolCall.name`, `toolCall.arguments`, `result.output` and `result.metadata`.
- **BREAKING:** `AgentRequest` gains `history`, `maxTotalTokens` and `timeoutMs` before `metadata`, changing positional order. Migration: use named arguments. `maxSteps` now counts model calls.
- **BREAKING:** Minimum Foundation is 3.5.0 (and kotlinx-coroutines 1.9.0).

### Added
- `OpenAICompatibleProvider` and `OpenAICompatibleConfig`.
- `HttpTransport` with the default `HttpUrlConnectionTransport`.
- `Agent`, with approval, per-tool and run timeouts, and step and token limits; `AgentResult.stopReason` and `messages`.
- `ContentPart`, `ToolDefinition`, `ToolChoice`, `ResponseFormat`, `LLMStreamEvent`, `AIErrorCode`, `AICancellationException`.
- `ToolCall.invalidArguments`; cached and reasoning counts on `TokenUsage`; `LLMResponse.parts`, `rawFinishReason` and `id`.
- `JSONValue.parse`, `parseOrNull`, `stringify` and typed accessors.

## [3.0.0] - 2026-10-06

### Breaking Changes
- **BREAKING:** `RAGProvider.retrieve(query, topK, options)` is now `retrieve(query, options = RAGOptions())`; the `topK` parameter is removed in favor of `RAGOptions.maxResults`. `options` is no longer nullable. `RAGOptions` is now a regular class (not a `data class`) with explicit `copy`/`equals`/`hashCode`/`toString`; `componentN` destructuring is no longer available.
- **BREAKING:** `NamespacedMemoryManager` methods renamed to align with Flutter/React Native: `add` -> `addToNamespace`, `retrieve` -> `retrieveFromNamespace`, `delete` -> `deleteEntry`, `clear` -> `clearNamespace`. Parameters are unchanged.
- **BREAKING:** `ToolCallRequest` is removed and consolidated into `ToolCall` (identical fields: `id`, `name`, `arguments: JSONObject`). `LLMMessage.toolCalls` is now `List<ToolCall>?`. Replace `ToolCallRequest` with `ToolCall`; no deprecated alias is provided.
- **BREAKING:** `AgentRequest` is now a regular class (not a `data class`) with explicit `copy`, `equals`, `hashCode`, and `toString`; `componentN` destructuring is no longer available. `maxSteps` values below 1 are clamped to 1.
- **BREAKING:** Minimum Foundation dependency raised to `syzygy-foundation-android` 3.0.0 (`foundation: ">=3.0.0"`).

### Added
- `ToolCall` (`id`, `name`, `arguments: JSONObject`) — tool invocation requested by the model; now the single tool-call request type (also used by `LLMMessage.toolCalls`).
- `LLMRequest.tools: List<AgentTool>?` (default `null`) — tools the model may call.
- `LLMResponse.toolCalls: List<ToolCall>?` (default `null`) — tool calls requested by the model.
- `RAGOptions.maxResults` (default 10, values below 1 clamped to 1).

### Changed
- `AgentRequest.maxSteps` is now documented (default 10; exceeding it yields a truncated response).
- `StreamContract` KDoc retry example corrected to use the `Flow` `catch` / `retryWhen` operators (the stream is cold; errors surface during collection).
- Gradle build script modernised: the `val x by tasks.registering(T::class) { }` and `val x by configurations.creating` property delegates replaced with explicit `tasks.register<T>("x") { }` and `configurations.create("ktlintCli")` calls, with the assigned value on its own line after `=` (no deprecated delegate usage).
- Kotlin Gradle plugin and `kotlin-test-junit5` upgraded from 2.0.21 to 2.2.21, which removes the Gradle 9 deprecation warnings about legacy Usage attribute values (`java-api-jars`, `java-runtime-jars`; would fail in Gradle 10).

### Removed
- Redundant `releaseWithSources` Maven publication (`syzygy-ai-android-sources`); the sources jar remains attached to the main `syzygy-ai-android` publication.

## [1.1.0] - 2026-09-24

### Added
- `RAGChunk.id: String?` — optional chunk identifier (default `null`)
- `JSONValue` — shared typed JSON value model, used by `ToolCallRequest.arguments` (`AgentTool` and `AgentStep` still use `Map<String, Any>`)
- `ToolCallRequest` / `ToolCallResult` — structured tool calling contracts
- `AIError` — typed sealed error hierarchy (AuthenticationFailure, RateLimited, NetworkError, InvalidRequest, ProviderFailure, Cancelled)
- `StreamContract` — KDoc object documenting stream semantics (completion, cancellation, partial results, retry)
- `RAGOptions` — retrieval options with `scoreThreshold` and `metadata`
- `ContractParityTest` — compile-check tests for all v1.1.0 contracts

### Changed
- `LLMMessage` — added `toolCalls` and `toolCallResult` fields; `TOOL_CALL` role removed (use `TOOL` role with `toolCalls` field)
- `LLMRequest` — added `requestId` and `correlationId` fields
- `LLMResponse` — added `providerName` and `modelName` fields
- `LLMChunk` — added `providerName` and `modelName` fields
- `RAGChunk` — added optional `id`, `source`, and `documentId` fields
- `NamespacedMemoryManager` — separate interface extending `MemoryManager` with namespaced `add`, `retrieve`, `delete`, and `clear` overloads

## [1.0.0] - 2026-09-22

### Added
- `LLMProvider` — abstract interface for LLM backend integration
- `AgentProtocol` — ReAct loop contract (Reason → Act → Observe)
- `RAGProvider` — retrieval-augmented generation interface
- `MemoryManager` — conversation context management contract

[Unreleased]: https://github.com/Syzygy-Hub/syzygy-ai-android/compare/3.5.7...HEAD
[3.5.7]: https://github.com/Syzygy-Hub/syzygy-ai-android/compare/3.5.0...3.5.7
[3.5.0]: https://github.com/Syzygy-Hub/syzygy-ai-android/compare/3.0.0...3.5.0
[3.0.0]: https://github.com/Syzygy-Hub/syzygy-ai-android/compare/1.1.0...3.0.0
[1.1.0]: https://github.com/Syzygy-Hub/syzygy-ai-android/compare/1.0.0...1.1.0
[1.0.0]: https://github.com/Syzygy-Hub/syzygy-ai-android/releases/tag/1.0.0
