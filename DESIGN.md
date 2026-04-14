# Design Document — LLM Adapter

## Table of Contents

1. [System Overview](#1-system-overview)
2. [Goals, Non-Goals, and Constraints](#2-goals-non-goals-and-constraints)
3. [Component Breakdown](#3-component-breakdown)
4. [End-to-End Request Flow](#4-end-to-end-request-flow)
5. [The Content Polymorphism Problem](#5-the-content-polymorphism-problem)
6. [Key Design Decisions](#6-key-design-decisions)
7. [Extensibility: Adding a New Backend](#7-extensibility-adding-a-new-backend)
8. [Performance Considerations](#8-performance-considerations)
9. [Known Limitations and Tradeoffs](#9-known-limitations-and-tradeoffs)

---

## 1. System Overview

LLM Adapter is a thin, stateless API gateway that presents a **single Claude-compatible `POST /v1/messages` endpoint** to callers and transparently proxies those requests to one of several LLM backends: Anthropic's cloud API or a locally-running Ollama server. The adapter is responsible for:

- **Protocol translation** — converting the Anthropic Messages wire format into whatever the downstream backend expects, and converting the response back.
- **Response format negotiation** — emitting either a spec-compliant Server-Sent Events stream (`text/event-stream`) or a JSON document (`application/json`) depending on what the client requests.
- **Content model normalization** — handling the fact that both message content and system prompts may arrive as plain strings or structured arrays of typed content blocks, and reducing both to a canonical form.

The adapter is **zero-state**: it holds no conversation history, maintains no session, and performs no authentication. Every request is fully self-contained.

---

## 2. Goals, Non-Goals, and Constraints

### Goals

| Goal | Rationale |
|---|---|
| Full `POST /v1/messages` compatibility | Tools like Claude Code call this endpoint directly; drop-in compatibility is the primary value proposition. |
| Transparent backend switching | Switch from cloud to local without touching client code — only a config change. |
| Tool call round-trip fidelity | Agentic frameworks rely on `tool_use` / `tool_result` content blocks; both backends must handle them correctly. |
| Non-blocking I/O throughout | Adapter is the hot path for every LLM call; it must not hold threads. |
| System prompt polymorphism | The Anthropic beta API allows `system` to be either a `String` or an array of blocks; both forms must work. |

### Non-Goals

| Non-Goal | Reason |
|---|---|
| Conversation persistence / session management | Clients are expected to replay conversation history on every request (as the Anthropic API requires). |
| Model-level feature parity | If a backend does not support a feature (e.g., vision, file uploads), the adapter does not polyfill it. |
| Authentication of inbound requests | This is an infrastructure concern deferred to a reverse proxy (nginx, Envoy, etc.). |
| Semantic equivalence between backends | Responses from Ollama and Anthropic will differ in content quality; the adapter normalizes format only. |

### Constraints

- **Java 25 / Spring Boot 4.0.5** — Latest JDK and Boot releases; takes advantage of modern language features (sealed interfaces, records, pattern matching in switch/instanceof).
- **No blocking I/O** — WebFlux enforces this at the framework level; blocking operators (`block()`, `.get()`) are prohibited.
- **No external JSON library for SSE construction** — The SSE envelope is built with a hand-rolled serializer to avoid Jackson's object-mapper overhead at the streaming boundary and to retain full control over output format.

---

## 3. Component Breakdown

### 3.1 `LLMEvent` — The Canonical Event Model

```
com.llm.adapter.LLMEvent  (sealed interface)
├── TextChunk(String text)
└── ToolCall(String id, String name, Map<String, Object> input)
```

`LLMEvent` is the **lingua franca** of the adapter. Every backend client translates its native response format into a `Flux<LLMEvent>`. The controller layer then translates that stream into either an SSE envelope or a JSON body. This decoupling means no backend implementation knows anything about the wire format delivered to the caller.

The use of a **sealed interface with records** (Java 17+ features, used here under Java 25) guarantees exhaustive pattern matching at compile time. Adding a new event type — say, `ImageBlock` — forces the compiler to flag every `switch` that must be updated.

### 3.2 `LLMClient` — The Backend Strategy Interface

```java
public interface LLMClient {
    Flux<LLMEvent> stream(List<Map<String, Object>> messages,
                          String system,
                          List<Map<String, Object>> tools,
                          int maxTokens);
}
```

This is a classic **Strategy pattern** with a reactive return type. The interface contract is:

- Takes the conversation history (`messages`), an optional system prompt (`system`), an optional tool schema list (`tools`), and a token budget.
- Returns a cold `Flux<LLMEvent>` that, when subscribed, performs the upstream HTTP call and emits events as the response is parsed.

The interface does not expose any HTTP concerns, model names, or backend-specific types. This is intentional: the controller can be tested against a mock `LLMClient` with no network involvement.

### 3.3 `LLMClientFactory` — Runtime Backend Selection

```java
@Component
public class LLMClientFactory {
    @Value("${llm.provider}")
    private String provider;

    public LLMClient getClient() {
        return switch (provider.toLowerCase()) {
            case "ollama"     -> ollama;
            case "anthropic"  -> anthropic;
            default           -> throw new RuntimeException("Unknown provider: " + provider);
        };
    }
}
```

The factory reads `llm.provider` from Spring's `Environment` (populated from `application.properties`, environment variables, or JVM flags) and returns the appropriate singleton bean. This is a **service locator over a strategy** — both implementations are always instantiated at startup (Spring wires all beans eagerly), but only one is active per request.

> **Why not `@ConditionalOnProperty`?** Hot-swapping backends at runtime (without restart) is a planned future feature. With `@ConditionalOnProperty`, the unused bean is never created, which would require a restart to switch. The current approach keeps both warm.

### 3.4 `AnthropicClient` — Cloud Backend

`AnthropicClient` constructs a `WebClient` at startup with the Anthropic base URL, API key (`x-api-key` header), and API version (`anthropic-version: 2023-06-01`) baked in as default headers. The 10 MB codec buffer limit (`maxInMemorySize`) prevents `DataBufferLimitException` on large responses.

On each call, it:
1. Builds the Anthropic request body (model, messages, system, tools, max_tokens).
2. POSTs to `/v1/messages` and deserializes the full JSON response body into a `Map`.
3. Iterates the `content` array, mapping each block type to an `LLMEvent`:
   - `type: "text"` → `TextChunk`
   - `type: "tool_use"` → `ToolCall`
4. Returns `Flux.fromIterable(events)`.

Note: the current implementation is **non-streaming against the Anthropic API** — it calls the non-streaming endpoint and awaits the full response. See [Known Limitations](#9-known-limitations-and-tradeoffs).

### 3.5 `OllamaClient` — Local Backend

`OllamaClient` is more complex because Ollama uses the OpenAI Chat Completions format (`/api/chat`) rather than the Anthropic format. Three format conversions are required:

**Message conversion (`convertMessages`):**

| Anthropic format | Ollama format |
|---|---|
| `{role, content: String}` | `{role, content: String}` (direct) |
| `{role, content: [{type:"text",...}]}` | `{role, content: "<concatenated text>"}` |
| `{role, content: [{type:"tool_use",...}]}` | `{role:"assistant", content:"", tool_calls:[{function:{name, arguments}}]}` |
| `{role, content: [{type:"tool_result",...}]}` | `[{role:"tool", content: "<text>"}]` (expanded to separate messages) |

**Tool schema conversion (`convertTools`):**

| Anthropic format | Ollama format |
|---|---|
| `{name, description, input_schema}` | `{type:"function", function:{name, description, parameters}}` |

The `input_schema` field maps directly to `parameters` — both use JSON Schema — but the key names differ.

**Tool call response parsing (`parseToolCalls`):**

Ollama returns tool calls under `message.tool_calls[].function.{name, arguments}`. The adapter generates a synthetic `toolu_` prefixed UUID as the tool call ID (Anthropic requires one; Ollama does not produce one) and emits a `ToolCall` event.

### 3.6 `ClaudeCompatibleController` — The API Surface

The controller is registered on `POST /v1/messages` and declares **two handler methods** with different `produces` media types:

```java
@PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)  // text/event-stream
public Flux<String> chatStream(...)

@PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)   // application/json
public Mono<Map<String, Object>> chatJson(...)
```

Spring WebFlux's content negotiation selects the correct handler based on the request's `Accept` header. This is idiomatic WebFlux — no `if/else` on content type in the handler body.

Both handlers follow the same pipeline:

```
parse body → extract fields → generate message ID → call factory.getClient().stream() → transform events
```

The SSE handler (`buildSseStream`) constructs the full Anthropic streaming protocol:

```
message_start → ping → [per block: content_block_start → content_block_delta(s) → content_block_stop] → message_delta → message_stop
```

Text blocks are split on whitespace boundaries before emission (using `split("(?<=\\s)|(?=\\s)")`) so that streaming clients receive incremental tokens rather than a single large delta. Tool call blocks emit their entire serialized `input` as a single `input_json_delta`, matching Anthropic's own behavior.

---

## 4. End-to-End Request Flow

### 4.1 Streaming Request (SSE)

```mermaid
sequenceDiagram
    participant C as Client
    participant Ctrl as ClaudeCompatibleController
    participant Fac as LLMClientFactory
    participant BE as LLMClient (Ollama or Anthropic)
    participant Up as Upstream LLM

    C->>Ctrl: POST /v1/messages<br/>Accept: text/event-stream
    Ctrl->>Ctrl: parse body, extract system/messages/tools/maxTokens
    Ctrl->>Ctrl: generate msgId (msg_<uuid>)
    Ctrl->>Fac: getClient()
    Fac-->>Ctrl: LLMClient impl
    Ctrl->>BE: stream(messages, system, tools, maxTokens)
    BE->>Up: HTTP POST (backend-native format)
    Up-->>BE: JSON response
    BE-->>BE: parse response → List<LLMEvent>
    BE-->>Ctrl: Flux<LLMEvent>
    Ctrl->>Ctrl: collectList() → buildSseStream()
    Ctrl-->>C: text/event-stream<br/>message_start, ping,<br/>content_block_start/delta/stop × N,<br/>message_delta, message_stop
```

### 4.2 JSON Request

```mermaid
sequenceDiagram
    participant C as Client
    participant Ctrl as ClaudeCompatibleController
    participant BE as LLMClient

    C->>Ctrl: POST /v1/messages<br/>Accept: application/json
    Ctrl->>BE: stream(...)
    BE-->>Ctrl: Flux<LLMEvent>
    Ctrl->>Ctrl: collectList() → buildJsonResponse()
    Ctrl-->>C: {"id","type","role","content":[...],"model","stop_reason","usage"}
```

### 4.3 Data transformation inside `OllamaClient`

```mermaid
flowchart LR
    A[Anthropic Request\nmessages, tools] --> B[convertMessages\nString | Block[] → Ollama msg]
    A --> C[convertTools\ninput_schema → parameters]
    B --> D[Ollama /api/chat]
    C --> D
    D --> E[Ollama Response\nmessage.content\nmessage.tool_calls]
    E --> F{has tool_calls?}
    F -- yes --> G[parseToolCalls\n→ ToolCall events]
    F -- no --> H[TextChunk event]
    G --> I[Flux<LLMEvent>]
    H --> I
```

---

## 5. The Content Polymorphism Problem

The Anthropic API has a deliberate polymorphism in two places:

### 5.1 System prompt (`system` field)

The `system` field in a Messages request may be:

- A plain `String`: `"You are a helpful assistant."`
- An array of typed content blocks: `[{"type": "text", "text": "..."}, ...]`

The array form is used by the Anthropic beta API (`anthropic-beta: prompt-caching-2024-07-31` etc.) to allow cache control annotations on system prompt segments.

**Solution in `extractSystem`:**

```java
private String extractSystem(Object raw) {
    if (raw == null) return null;
    if (raw instanceof String s) return s;            // fast path
    if (raw instanceof List<?> blocks) {              // beta format
        return ((List<Map<String, Object>>) blocks).stream()
                .filter(b -> "text".equals(b.get("type")))
                .map(b -> (String) b.get("text"))
                .collect(Collectors.joining("\n"));   // flatten to string
    }
    return String.valueOf(raw);                       // defensive fallback
}
```

The `instanceof` pattern matching (Java 16+) keeps this concise. Text blocks are joined with newlines, preserving semantic paragraph separation.

### 5.2 Message content (`messages[].content` field)

Individual message content may be:

- A plain `String`: `"What is 2+2?"`
- An array of typed blocks:
  - `{"type": "text", "text": "..."}` — user or assistant text
  - `{"type": "tool_use", "id": "...", "name": "...", "input": {...}}` — assistant invoking a tool
  - `{"type": "tool_result", "tool_use_id": "...", "content": String | Block[]}` — result returned to the model

The `OllamaClient.convertMessages` method handles all cases. The Ollama API does not understand typed content blocks at all — it expects a flat string for `content` and a separate `tool_calls` array on assistant messages. The conversion therefore:

1. Accumulates text blocks into a `StringBuilder`.
2. Collects `tool_use` blocks into a `tool_calls` list.
3. Expands `tool_result` blocks into standalone `{role: "tool", content: "..."}` messages.
4. Emits the correct Ollama message(s) based on what was found.

`tool_result.content` itself may be a `String` or a `List` of blocks — `extractToolResultText` handles both.

This layered polymorphism is the single most complex part of the codebase. Getting it wrong silently produces empty or malformed tool conversations.

---

## 6. Key Design Decisions

### 6.1 Why Spring WebFlux?

WebFlux provides non-blocking I/O end-to-end: inbound HTTP (Reactor Netty), the `WebClient` for outbound HTTP, and the `Flux`/`Mono` pipeline in between. For an adapter whose entire job is forwarding HTTP requests to another HTTP service, blocking the calling thread while waiting for the upstream response would waste a thread per in-flight request. With WebFlux, the number of threads is bounded by the CPU count regardless of how many requests are concurrently in flight.

Agentic workloads in particular are prone to high concurrency with long latency: an agent may fan out dozens of tool calls, each waiting on an LLM response. WebFlux handles this naturally; a thread-per-request model would require a very large thread pool.

### 6.2 Why a Claude-compatible API surface?

The Anthropic Messages API is effectively the industry standard for structured LLM interaction. By presenting this surface, the adapter becomes instantly compatible with:

- The official Anthropic SDKs (Python, TypeScript, Java).
- Claude Code (Anthropic's CLI agent).
- Any agent framework that targets the Anthropic API (LangChain, LlamaIndex, etc.).

The alternative — exposing a custom API — would require every client to be updated when adding new backends.

### 6.3 Why `Map<String, Object>` instead of typed DTOs?

The request body is deserialized into `Map<String, Object>` rather than a typed DTO hierarchy. This is a deliberate tradeoff:

**Pros:**
- Zero schema rigidity — the adapter forwards fields it does not understand without losing them (future-proofing against new Anthropic API fields).
- No Jackson annotation maintenance as the API evolves.
- Content block polymorphism falls out naturally: `content` can be a `String` or a `List` without needing a custom deserializer.

**Cons:**
- Type safety is lost; `@SuppressWarnings("unchecked")` is required at cast sites.
- Validation must be manual (it currently is not).
- IDE tooling cannot auto-complete field names.

For a production hardening pass, this is the highest-priority improvement: replace `Map<String, Object>` with validated record DTOs and a custom Jackson deserializer for the polymorphic `content` field.

### 6.4 Why a hand-rolled JSON serializer in the SSE builder?

The SSE event builder (`buildSseStream`) constructs JSON strings directly using string concatenation and a custom `jsonEscape` method rather than calling `ObjectMapper.writeValueAsString`. Reasons:

1. **No escaping surprises** — Jackson may produce `\u` escapes or numeric formats that differ from what the Anthropic spec shows in examples; the custom serializer produces exactly the characters desired.
2. **No object allocation for intermediate model** — building a `Map`, then serializing it, allocates two objects per event. The string builder approach allocates one.
3. **Predictable output** — The SSE format is a thin, well-defined protocol; the complexity of a full serializer is not needed.

The tradeoff is that `toJson` is a simplified serializer that handles `null`, `String`, `Number`, `Boolean`, `List`, and `Map`. It does not handle `byte[]`, custom objects, or circular references — none of which appear in this context.

### 6.5 Sealed interface for `LLMEvent`

Using a `sealed interface` with `record` implementations means:

- The set of possible event types is closed and **known at compile time**.
- Any `switch` over an `LLMEvent` that misses a case produces a compile error (with `--enable-preview` exhaustive switch or a non-exhaustive one becomes a runtime `MatchException`).
- Records provide structural equality and `toString` for free, which simplifies testing.
- The two cases (`TextChunk`, `ToolCall`) map exactly to the two Anthropic content block types that carry data in a response: `text` and `tool_use`.

---

## 7. Extensibility: Adding a New Backend

Adding a new LLM backend (e.g., vLLM running the OpenAI `/v1/chat/completions` API) requires touching exactly three places:

### Step 1 — Implement `LLMClient`

```java
@Component
public class VllmClient implements LLMClient {

    private final WebClient webClient;

    public VllmClient(@Value("${llm.vllm.url}") String baseUrl) {
        this.webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(10 * 1024 * 1024))
                .build();
    }

    @Override
    public Flux<LLMEvent> stream(List<Map<String, Object>> messages,
                                 String system,
                                 List<Map<String, Object>> tools,
                                 int maxTokens) {
        // 1. Convert Anthropic messages → OpenAI format
        // 2. POST to /v1/chat/completions
        // 3. Parse response → List<LLMEvent>
        // 4. Return Flux.fromIterable(events)
    }
}
```

### Step 2 — Register in `LLMClientFactory`

```java
case "vllm" -> vllm;
```

### Step 3 — Add configuration properties

```properties
llm.vllm.url=http://localhost:8000
```

No changes to the controller, the `LLMEvent` hierarchy, or the SSE builder are required. The interface boundary is clean.

---

## 8. Performance Considerations

### Non-blocking pipeline

The entire request/response pipeline — from inbound HTTP parsing (Reactor Netty) through WebClient outbound call to SSE emission — runs on the Reactor event-loop threads. No `block()` calls are present; there are no synchronization points.

The one non-ideal point is `collectList()` in the controller:

```java
factory.getClient()
    .stream(...)
    .collectList()          // ← buffers all events before emitting SSE
    .flatMapMany(events -> buildSseStream(msgId, events));
```

This collects the full event list in memory before starting SSE emission. For large responses this adds latency (the client sees no output until the backend finishes). The `AnthropicClient` is currently non-streaming anyway (awaits the full JSON response), so `collectList()` adds no additional latency today. When true streaming is added to `AnthropicClient`, this pipeline should be refactored to emit SSE events incrementally without buffering.

### Codec buffer sizing

Both `AnthropicClient` and `OllamaClient` configure a 10 MB in-memory codec buffer:

```java
.codecs(c -> c.defaultCodecs().maxInMemorySize(10 * 1024 * 1024))
```

This allows responses up to 10 MB to be fully buffered. For most text completions this is generous; for responses containing large base64-encoded data (images, files) it may need to be increased.

### Thread model

Spring WebFlux on Reactor Netty runs a small fixed-size event-loop pool (by default, `2 × CPU cores`). Request handling must never block this pool. The current code is compliant. Any future integration that involves blocking I/O (database, file system) must be dispatched to a `Schedulers.boundedElastic()` or `Schedulers.fromExecutor(...)` pool.

### Cold vs. hot publishers

`Flux<LLMEvent>` returned by the clients is **cold** — nothing happens until the controller subscribes. This is the correct Reactor contract: no HTTP call is made until the downstream subscriber is ready. This ensures backpressure propagates correctly through the pipeline.

---

## 9. Known Limitations and Tradeoffs

### Non-streaming Anthropic backend

`AnthropicClient` calls the Anthropic non-streaming endpoint (`"stream": false` is the default; the field is not set). It buffers the entire response JSON into a `Map` before emitting any events. This adds latency proportional to response length and prevents true streaming first-token delivery.

**Fix:** Use `bodyToFlux(String.class)` on the SSE stream endpoint and parse incremental `content_block_delta` events.

### Synchronous tool call ID generation

`OllamaClient` generates tool call IDs using `UUID.randomUUID()`, which is cryptographically strong but potentially contended under high concurrency. For most use cases this is acceptable; for very high throughput, switching to a `ThreadLocalRandom`-based ID generator would reduce lock contention.

### No request validation

The controller accepts any JSON body and silently swallows missing or malformed fields (returning empty defaults). A malformed request that omits `messages` will produce an empty `content` array in the response with no error. This must be replaced with validated DTOs before the service is exposed to untrusted clients.

### Model field is ignored and overridden

The `model` field in the request body is ignored; the backend model is always taken from configuration. The response body always contains `"model": "local-llm"` regardless of which backend or model actually handled the request. This breaks clients that inspect `response.model` for routing or billing purposes.

### Tool call conversations are one-turn only

The message conversion in `OllamaClient` handles `tool_use` and `tool_result` blocks within a single conversation turn. However, the round-trip behavior of a multi-turn tool conversation (model calls tool → client sends result → model continues) has not been integration-tested end-to-end.

### No retry or circuit breaker

If the upstream LLM returns a 5xx error, the `WebClient` will propagate a `WebClientResponseException` unhandled. There is no retry policy, fallback, or circuit breaker. For production use, wrapping the `webClient.post()...retrieve()` chain with Resilience4j or Reactor's `retry()` operator is recommended.

### SSE token usage is zeroed

The `usage` block in all SSE and JSON responses contains `{"input_tokens": 0, "output_tokens": 0}`. Actual token counts are not propagated from either backend. Clients that depend on usage data for billing or context-window management will receive incorrect values.
