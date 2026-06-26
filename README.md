# What a Tool Call Really Costs

Companion repo for the Medium article **["What a Tool Call Really Costs: Rebuilding AI Observability Locally with Spring Boot, LangChain4j, and Langfuse"](https://medium.com/@mseemann.io/what-a-tool-call-really-costs-rebuilding-ai-observability-locally-with-spring-boot-langchain4j-6ca0bb6f4044)**.

Builds on [otel-langchain4j-springboot](https://github.com/mseemann/otel-langchain4j-springboot): same manual `ChatModelListener` instrumentation, but the agent endpoint now chains two dependent tool calls (`lookup_order` → `get_tracking_status`) instead of one, and the trace is exported to two places at once — Jaeger for the operational view, and a self-hosted Langfuse instance for a real, per-trace $ cost.

## Prerequisites

- Java 21
- Maven
- Docker + Docker Compose
- An [Anthropic API key](https://console.anthropic.com/) — the demo calls the real Claude Haiku model, cost per test run is a few cents
- A running [Langfuse](https://langfuse.com/) self-host instance (see below) — optional if you only care about the Jaeger/tracing half

## Getting started

### 1. Start Jaeger + the OTel Collector

```bash
docker compose up -d
```

### 2. Start the Spring Boot app

```bash
export ANTHROPIC_API_KEY=sk-ant-...
mvn spring-boot:run
```

### 3. Call the endpoints

```bash
# Tool chain - three billable model calls + two tool spans
curl "http://localhost:8080/lc4j/order-status?orderNumber=ORD-4711"
```

### 4. Open the Jaeger UI

http://localhost:16686 → service `otel-langchain4j-demo` → Find Traces

### 5. Setting up Langfuse (for the cost view)

Langfuse is not part of this repo's root `docker-compose.yml` — it's a separate stack (six containers: web, worker, Postgres, ClickHouse, Redis, MinIO) you'd normally want to keep running across multiple demo repos rather than tear down every time. The official self-host compose file is still bundled here under `langfuse/docker-compose.yml` so the repo is runnable standalone:

```bash
docker compose -f langfuse/docker-compose.yml up -d
```

It starts with zero configuration (all secrets have local-demo defaults baked in). If you already have a Langfuse instance running from another repo, skip this and just point the collector at that one instead. Once Langfuse is up:

1. Open http://localhost:3001, create a project in the UI, then an API key pair under project settings.
2. Base64-encode `public_key:secret_key` and put it in a **repo-root** `.env` file (gitignored, template: `example.env`) as `LANGFUSE_AUTH=...`. This is a *different* `.env` from `langfuse/.env` below — that one configures Langfuse itself, this one tells the collector how to authenticate against it. Both are needed.
3. Restart the collector: `docker compose up -d` picks up the new `.env` value.
4. Hit `/lc4j/order-status` a few times, then open the Langfuse UI's Traces view.

If you skip step 2, the app and the Jaeger pipeline both work fine — you'll just get a `401` on the `otlphttp/langfuse` exporter in the collector logs, which the collector simply logs and otherwise ignores. No crash, no error in the app — just silently no traces in Langfuse.

Tip: copy `langfuse/example.env` to `langfuse/.env` (gitignored) and fill in your own values to skip steps 1–2 entirely on the next fresh start (`down -v` + `up -d`) — Langfuse creates the org/project/user/API-key pair itself instead of asking for it in the UI. You still need the repo-root `.env`/`LANGFUSE_AUTH` from step 2 either way — that's the collector's side of the handshake, not Langfuse's.

## What you'll see in Jaeger

| Endpoint | Spans |
|---|---|
| `/lc4j/order-status` | `chat` → `execute_tool lookup_order` → `chat` → `execute_tool get_tracking_status` → `chat` (final) |

Five spans, three of them billable model calls. `get_tracking_status` needs the tracking ID that `lookup_order` just returned, so the second tool call can't be planned up front — the endpoint runs a generic loop instead of a fixed sequence. See the comment on `orderStatus()` in `LangChain4jController.java`.

Every `chat` span carries the OTel GenAI Semantic Conventions attributes (`gen_ai.system`, `gen_ai.operation.name`, `gen_ai.request.model`, `gen_ai.response.finish_reason`, `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`) plus prompt/response content as span events — all set manually inside `LangChain4jOtelListener`.

## What you'll see in Langfuse

Same trace, same `gen_ai.usage.*` attributes — but Langfuse multiplies the token counts on each `chat` span by Claude Haiku's published per-token price and rolls them up into a cost figure per trace. Open a `/lc4j/order-status` trace in the Langfuse UI and you'll see three separate generations (one per `chat` span) each with its own input/output token count and cost, summed into a total for the whole tool chain.

This number is only trustworthy because of the collector's pipeline split — see the comment block in `otel-collector-config.yml`. The Jaeger pipeline is the one you'd sample down in production once volume gets too high; the `traces/langfuse` pipeline has to stay unsampled, or the cost dashboard quietly starts showing a fraction of what you're really spending.

## Project structure

- `LangChain4jConfig.java` — builds the `AnthropicChatModel` and wires the listener into it
- `LangChain4jOtelListener.java` — the manual OTel instrumentation: span lifecycle, GenAI attributes, token usage, content events
- `LangChain4jController.java` — the `/order-status` tool-chain endpoint
- `otel-collector-config.yml` — the two-pipeline split: `traces` → Jaeger, `traces/langfuse` → Langfuse, unsampled
- `example.env` — repo-root template for `LANGFUSE_AUTH`, the collector's auth header towards Langfuse
- `langfuse/docker-compose.yml` — bundled official Langfuse self-host stack, started separately (see "Setting up Langfuse" above)
- `langfuse/example.env` — optional headless-init values, copy to `langfuse/.env` to skip the manual sign-up

## More context

The background on why LangChain4j needs manual instrumentation on Spring Boot at all is covered in [otel-langchain4j-springboot](https://github.com/mseemann/otel-langchain4j-springboot) and its article. This repo only adds the second tool call and the Langfuse cost pipeline on top.

## License

MIT – use the code however you like.

---

**Author:** Michael Seemann · [GitHub](https://github.com/mseemann) · [Medium](https://medium.com/@mseemann.io) · [LinkedIn](https://www.linkedin.com/in/michael-seemann-1478563bb/)
