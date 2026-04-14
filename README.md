# LLM Adapter

**A Claude-compatible API gateway that routes requests to any LLM backend — cloud or local — without changing a single line of client code.**

[![Java](https://img.shields.io/badge/Java-25-orange?logo=openjdk)](https://openjdk.org/projects/jdk/25/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.0.5-brightgreen?logo=springboot)](https://spring.io/projects/spring-boot)
[![Spring WebFlux](https://img.shields.io/badge/WebFlux-Reactive-blue?logo=spring)](https://docs.spring.io/spring-framework/reference/web/webflux.html)
[![Build](https://img.shields.io/badge/build-Maven-red?logo=apachemaven)](https://maven.apache.org/)
[![License](https://img.shields.io/badge/license-MIT-lightgrey)](LICENSE)

---

## Why This Exists

The Anthropic Messages API has become the de-facto standard interface for interacting with large language models. Tools like **Claude Code**, agent frameworks, and internal tooling are all built against it. The problem: you cannot run that tooling against a **local Ollama instance** or a private vLLM deployment without code changes — the wire format is completely different.

**LLM Adapter solves this at the network layer.** It exposes a single `POST /v1/messages` endpoint that speaks the Anthropic Messages API — SSE streaming, JSON responses, tool calls, multi-part content blocks, the full spec — and translates every request in real time to whichever backend you configure: Anthropic's cloud API or a local Ollama server. Swap backends by changing one line in `application.properties`. Your clients never know.

---

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                        LLM Adapter                          │
│                                                             │
│  POST /v1/messages                                          │
│         │                                                   │
│  ┌──────▼──────────────────────────────────────────────┐   │
│  │         ClaudeCompatibleController                  │   │
│  │  • Content-type negotiation (SSE / JSON)            │   │
│  │  • system prompt extraction (String or Block[])     │   │
│  │  • Message ID generation                            │   │
│  └──────┬──────────────────────────────────────────────┘   │
│         │                                                   │
│  ┌──────▼──────────────────────────────────────────────┐   │
│  │              LLMClientFactory                       │   │
│  │        (reads llm.provider at runtime)              │   │
│  └──────┬──────────────────┬──────────────────────────┘   │
│         │                  │                               │
│  ┌──────▼──────┐   ┌───────▼──────────┐                   │
│  │OllamaClient │   │AnthropicClient   │                   │
│  │ /api/chat   │   │ /v1/messages     │                   │
│  │ tool format │   │ native format    │                   │
│  │ conversion  │   │ content parsing  │                   │
│  └──────┬──────┘   └───────┬──────────┘                   │
└─────────┼──────────────────┼──────────────────────────────┘
          │                  │
          ▼                  ▼
   ┌─────────────┐   ┌──────────────────┐
   │Local Ollama │   │ Anthropic Cloud  │
   │ (qwen3.5,  │   │ (claude-sonnet,  │
   │  qwen2.5-  │   │  claude-opus,    │
   │  coder...) │   │  claude-haiku)   │
   └─────────────┘   └──────────────────┘
```

**Request flow:**
1. Client sends a standard Anthropic `POST /v1/messages` request.
2. `ClaudeCompatibleController` parses the body, resolves system prompt polymorphism, and selects response mode (SSE or JSON) from the `Accept` header.
3. `LLMClientFactory` reads `llm.provider` and returns the correct `LLMClient` implementation.
4. The client translates the request into backend-native format, calls the upstream API via a non-blocking `WebClient`, and returns a `Flux<LLMEvent>`.
5. The controller transforms that event stream back into a standards-compliant Anthropic SSE envelope or a JSON response body.

---

## Feature Highlights

- **Drop-in Anthropic API compatibility** — `POST /v1/messages` works with any client already targeting the Anthropic SDK.
- **Dual backend routing** — Switch between Anthropic Cloud and local Ollama with a single config line; zero code changes required.
- **Full SSE streaming** — Emits the complete Anthropic streaming event sequence: `message_start` → `ping` → `content_block_start` → `content_block_delta` → `content_block_stop` → `message_delta` → `message_stop`.
- **Tool call support** — Handles `tool_use` content blocks end-to-end; translates between Anthropic's `input_schema` format and Ollama's OpenAI-compatible `function` format.
- **Content block polymorphism** — System prompts and message content may be plain strings or structured arrays of typed blocks (`text`, `tool_use`, `tool_result`). Both forms are handled transparently.
- **Reactive / non-blocking I/O** — Built on Spring WebFlux and Reactor Netty. Every request is handled without a blocking thread, making it suitable for high-concurrency agentic workloads.
- **Content negotiation** — Returns `text/event-stream` for streaming clients and `application/json` for synchronous clients from the same endpoint.
- **Zero external JSON dependency** — The SSE event serializer uses a hand-rolled, zero-allocation JSON writer to eliminate serialization edge cases at the streaming boundary.
- **Docker-native** — Multi-stage `Dockerfile` and `docker-compose.yml` included; `docker compose up` spins up both the adapter and a local Ollama instance.

---

## Tech Stack

| Component | Technology | Version |
|---|---|---|
| Language | Java | 25 |
| Framework | Spring Boot | 4.0.5 |
| Web Layer | Spring WebFlux | (managed by Boot) |
| HTTP Server | Reactor Netty | (managed by Boot) |
| HTTP Client | Spring WebClient | (managed by Boot) |
| Reactive Streams | Project Reactor | (managed by Boot) |
| Boilerplate reduction | Lombok | (managed by Boot) |
| Build tool | Apache Maven | 3.9+ |
| Container base | Eclipse Temurin | 25-jdk |
| Local LLM runtime | Ollama | any |
| Cloud LLM | Anthropic API | `2023-06-01` |

---

## Getting Started

### Prerequisites

- Java 25+
- Maven 3.9+
- For local LLM: [Ollama](https://ollama.com) running on `localhost:11434`
- For Anthropic: an `ANTHROPIC_API_KEY`

### Clone and Build

```bash
git clone https://github.com/your-org/llm-adapter.git
cd llm-adapter
./mvnw clean package -DskipTests
```

### Run Locally

**Against Ollama (default):**
```bash
# Pull a model first
ollama pull qwen3.5:4b

# Start the adapter
java -jar target/adapter-0.0.1-SNAPSHOT.jar
```

**Against Anthropic Cloud:**
```bash
ANTHROPIC_API_KEY=sk-ant-... \
  java -jar target/adapter-0.0.1-SNAPSHOT.jar \
  --llm.provider=anthropic
```

### Run with Docker Compose

```bash
# Starts both the adapter (port 8080) and a local Ollama instance (port 11434)
docker compose up --build
```

---

## Configuration

All configuration lives in `src/main/resources/application.properties` and can be overridden via environment variables or JVM flags.

| Property | Default | Description |
|---|---|---|
| `llm.provider` | `ollama` | Active backend: `ollama` or `anthropic` |
| `llm.model` | `qwen3.5:4b` | Model name sent to Ollama |
| `llm.ollama.url` | `http://localhost:11434` | Base URL of the Ollama server |
| `llm.anthropic.url` | `https://api.anthropic.com` | Anthropic API base URL |
| `llm.anthropic.apiKey` | *(from `ANTHROPIC_API_KEY`)* | Anthropic API key |
| `llm.anthropic.model` | `claude-sonnet-4-6` | Claude model to use |
| `server.port` | `8080` | Port the adapter listens on |

**Switch to Anthropic at runtime:**
```bash
export ANTHROPIC_API_KEY=sk-ant-...
export LLM_PROVIDER=anthropic          # Spring maps LLM_PROVIDER -> llm.provider
java -jar target/adapter-0.0.1-SNAPSHOT.jar
```

---

## API Usage

The adapter accepts the standard Anthropic Messages API payload at `POST /v1/messages`.

### Streaming response (SSE)

```bash
curl -N http://localhost:8080/v1/messages \
  -H "Content-Type: application/json" \
  -H "Accept: text/event-stream" \
  -d '{
    "model": "ignored-by-adapter",
    "max_tokens": 1024,
    "system": "You are a concise assistant.",
    "messages": [
      {"role": "user", "content": "What is the capital of France?"}
    ]
  }'
```

**Example SSE output:**
```
event: message_start
data: {"type":"message_start","message":{"id":"msg_abc123","type":"message","role":"assistant","content":[],"model":"local-llm","stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":0,"output_tokens":1}}}

event: ping
data: {"type":"ping"}

event: content_block_start
data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

event: content_block_delta
data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Paris"}}

event: content_block_stop
data: {"type":"content_block_stop","index":0}

event: message_delta
data: {"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":0}}

event: message_stop
data: {"type":"message_stop"}
```

### JSON response (synchronous)

```bash
curl -s http://localhost:8080/v1/messages \
  -H "Content-Type: application/json" \
  -H "Accept: application/json" \
  -d '{
    "model": "ignored-by-adapter",
    "max_tokens": 512,
    "messages": [
      {"role": "user", "content": "Summarize reactive programming in one sentence."}
    ]
  }'
```

### With tool use

```bash
curl -s http://localhost:8080/v1/messages \
  -H "Content-Type: application/json" \
  -H "Accept: application/json" \
  -d '{
    "model": "ignored-by-adapter",
    "max_tokens": 1024,
    "tools": [
      {
        "name": "get_weather",
        "description": "Get current weather for a city",
        "input_schema": {
          "type": "object",
          "properties": {
            "city": {"type": "string", "description": "City name"}
          },
          "required": ["city"]
        }
      }
    ],
    "messages": [
      {"role": "user", "content": "What is the weather in Tokyo?"}
    ]
  }'
```

### System prompt as content blocks (beta format)

```bash
curl -s http://localhost:8080/v1/messages \
  -H "Content-Type: application/json" \
  -d '{
    "model": "ignored-by-adapter",
    "max_tokens": 512,
    "system": [
      {"type": "text", "text": "You are a helpful assistant."},
      {"type": "text", "text": "Always reply in bullet points."}
    ],
    "messages": [
      {"role": "user", "content": "List three benefits of reactive programming."}
    ]
  }'
```

---

## Project Structure

```
llm-adapter/
├── src/
│   ├── main/
│   │   ├── java/com/llm/adapter/
│   │   │   ├── AdapterApplication.java          # Spring Boot entry point
│   │   │   ├── LLMEvent.java                    # Sealed event type hierarchy
│   │   │   │                                     #   TextChunk | ToolCall
│   │   │   ├── controller/
│   │   │   │   └── ClaudeCompatibleController.java  # POST /v1/messages
│   │   │   │       # Handles SSE + JSON content negotiation
│   │   │   │       # Builds Anthropic-compliant SSE envelope
│   │   │   │       # Resolves system prompt polymorphism
│   │   │   └── llmclients/
│   │   │       ├── LLMClient.java               # Strategy interface
│   │   │       ├── LLMClientFactory.java        # Reads llm.provider, returns impl
│   │   │       ├── AnthropicClient.java         # Calls Anthropic /v1/messages
│   │   │       └── OllamaClient.java            # Calls Ollama /api/chat
│   │   │           # Converts Anthropic <-> Ollama message/tool formats
│   │   └── resources/
│   │       └── application.properties           # All runtime configuration
│   └── test/
│       └── java/com/llm/adapter/
│           └── AdapterApplicationTests.java     # Spring context smoke test
├── Dockerfile                                   # Multi-stage build (Java 25)
├── docker-compose.yml                           # adapter + ollama services
├── pom.xml                                      # Maven build descriptor
└── mvnw / mvnw.cmd                              # Maven wrapper
```

---

## Claude Memory Compiler

This repo ships with [`claude-memory-compiler/`](claude-memory-compiler/) — a self-contained Python subsystem that gives Claude Code a **persistent, self-building knowledge base** compiled automatically from your own conversations.

### What problem it solves

Every Claude Code session starts cold. Context from yesterday's debugging session, architectural decisions made last week, the gotcha you discovered three sprints ago — none of it carries forward. The memory compiler solves this at the infrastructure level: hooks installed in `.claude/settings.json` fire automatically when sessions end, extract the knowledge worth keeping, and inject it back at the start of every future session. Your AI assistant gets progressively smarter about your specific project the more you use it.

### How it works

```
Claude Code session
       │
       ▼ (SessionEnd / PreCompact hooks fire automatically)
  session-end.py
       │  reads JSONL transcript, extracts conversation turns
       │  spawns background process (no API wait)
       ▼
   flush.py  ──► Claude Agent SDK ──► LLM decides what's worth saving
       │                                  returns structured daily log entry
       │                                  or "FLUSH_OK" (nothing noteworthy)
       ▼
  daily/YYYY-MM-DD.md  (append-only conversation log)
       │
       │  after 6 PM: end-of-day auto-compilation triggered
       ▼
  compile.py  ──► Claude Agent SDK (with file tools)
       │              reads daily log + existing articles
       │              creates/updates knowledge/concepts/*.md
       │              creates knowledge/connections/*.md (cross-cutting insights)
       │              maintains knowledge/index.md (master catalog)
       ▼
  knowledge/index.md
       │
       ▼ (SessionStart hook fires next morning)
  session-start.py  ──► injects index + recent daily log into session context
       │
       ▼
Claude Code session — with full context of everything it has ever learned
```

### Three-layer architecture

| Layer | Directory | Description |
|---|---|---|
| **Source** | `daily/` | Append-only daily logs extracted from conversations. Never edited. |
| **Compiled** | `knowledge/` | LLM-owned structured articles (`concepts/`, `connections/`, `qa/`). |
| **Schema** | `AGENTS.md` | The "compiler spec" — tells the LLM how to maintain the knowledge base. |

The compiler analogy is exact: `daily/` is source code, the LLM is the compiler, `knowledge/` is the executable.

### Knowledge article types

- **`concepts/`** — Atomic articles: one per pattern, decision, tool, or lesson. Full YAML frontmatter, encyclopedia-style prose, `[[wikilinks]]` to related articles, source attribution back to daily logs.
- **`connections/`** — Cross-cutting synthesis: created when a conversation reveals a non-obvious relationship between two or more existing concepts.
- **`qa/`** — Filed query answers: every complex question answered by `query.py` can be permanently stored with `--file-back`, making future queries progressively smarter.

### Why no vector database?

Karpathy's insight: at personal scale (50–500 articles), **the LLM reading a structured `index.md` outperforms cosine similarity**. The LLM understands what you're actually asking; cosine similarity matches words. The index grows, but the retrieval quality stays high. RAG becomes necessary only past ~2,000 articles when the index exceeds the context window.

### Hook architecture

Three hooks, each with a distinct responsibility:

| Hook | Event | What it does |
|---|---|---|
| `session-start.py` | `SessionStart` | Pure local I/O (<1s). Reads `knowledge/index.md` + last 30 lines of today's daily log. Injects up to 20,000 chars as `additionalContext`. No API calls. |
| `session-end.py` | `SessionEnd` | Reads the JSONL transcript, extracts the last 30 conversation turns, writes them to a temp file, spawns `flush.py` as a detached background process, and returns immediately. No API wait in the hook. |
| `pre-compact.py` | `PreCompact` | Same as `session-end.py`. Fires before Claude Code auto-compacts long sessions — a critical safety net that captures context before summarization discards it. |

The recursion guard (`CLAUDE_INVOKED_BY=memory_flush`) prevents the hooks from re-firing when `flush.py` itself invokes the Claude Agent SDK.

### CLI commands

```bash
# Compile new or changed daily logs into knowledge articles
uv run python scripts/compile.py

# Force recompile everything (after changing AGENTS.md schema)
uv run python scripts/compile.py --all

# Ask a question — index-guided retrieval, no RAG
uv run python scripts/query.py "What auth patterns do I use?"

# Ask + permanently file the answer back into the knowledge base
uv run python scripts/query.py "What's my error handling strategy?" --file-back

# Run 7 health checks (broken links, orphans, contradictions, staleness...)
uv run python scripts/lint.py

# Structural checks only — free, no LLM calls
uv run python scripts/lint.py --structural-only
```

### Cost profile

| Operation | Approx. cost |
|---|---|
| Memory flush (per session) | ~$0.02–0.05 |
| Compile one daily log | ~$0.45–0.65 |
| Query (no file-back) | ~$0.15–0.25 |
| Query (with `--file-back`) | ~$0.25–0.40 |
| Full lint (with contradiction check) | ~$0.15–0.25 |
| Structural lint only | $0.00 |

Costs use Claude Code's built-in credentials (`~/.claude/.credentials.json`) — no separate API key required on Max, Team, or Enterprise subscriptions.

### Tech stack

| Component | Technology |
|---|---|
| Language | Python 3.12+ |
| Package manager | [uv](https://docs.astral.sh/uv/) |
| LLM calls | [Claude Agent SDK](https://github.com/anthropics/claude-agent-sdk) ≥ 0.1.29 |
| Hook integration | Claude Code `.claude/settings.json` hooks |
| Storage | Plain markdown files with Obsidian-compatible `[[wikilinks]]` |
| State tracking | `state.json` (SHA-256 hashes), `last-flush.json` (dedup) |

### Quick setup

```bash
# The system is already cloned into claude-memory-compiler/
cd claude-memory-compiler
uv sync

# Hooks are pre-configured in .claude/settings.json
# They activate automatically the next time you open Claude Code in this project
```

From that point, every session end automatically captures knowledge. After 6 PM local time, the next flush triggers end-of-day compilation. No cron job, no manual steps.

---

## Roadmap

- [ ] **vLLM backend** — Add a third `LLMClient` implementation targeting the OpenAI-compatible vLLM server (`/v1/chat/completions`).
- [ ] **True SSE streaming from Anthropic** — The current `AnthropicClient` collects the full response before emitting; wire it to the native Anthropic SSE stream for first-token latency.
- [ ] **Token usage passthrough** — Propagate real `input_tokens` / `output_tokens` from upstream responses into the Anthropic-format usage block.
- [ ] **Model passthrough** — Honor the `model` field in the request body instead of hardcoding `"local-llm"` in the response.
- [ ] **Multi-turn tool call conversation** — Validate and round-trip full tool result blocks through the Anthropic conversation format.
- [ ] **Request validation** — Add `@Validated` DTOs with proper error responses (`400 Bad Request`) instead of raw `Map<String, Object>`.
- [ ] **Observability** — Micrometer metrics + structured logging for per-request latency, token counts, and backend error rates.
- [ ] **Rate limiting** — Token-bucket rate limiter in the WebFlux filter chain to protect upstream APIs.
- [ ] **Authentication** — Optional API key validation middleware for multi-tenant deployments.
- [ ] **GraalVM native image** — AOT compilation for sub-100ms startup.

---

## License

MIT License. See [LICENSE](LICENSE) for details.
