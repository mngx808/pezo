# PEZO — Personal Autonomous Agent (`v0.2` Complete)

**Pezo** is a lightweight, self-learning autonomous AI agent built in **Rust**, designed for seamless continuity across **Laptop, Mobile (Android), and Cloud**.

See the full architecture and roadmap in [`docs/Pezo_Agent_Blueprint.md`](docs/Pezo_Agent_Blueprint.md).

## What's Included (`v0.1` + `v0.2` Complete)

### Phase 1 (`v0.1`) — Laptop Core (Rust)
- **Clean Rust Workspace (`pezo-core` + `pezo-cli`)**
- **SQLite Neural Memory (`pezo_brain.db`) + Portable `state.json`** (`nodes`, weighted `synapses`, Spreading Activation recall, `tasks`, `checkpoints`, `approvals`).
- **Multi-LLM Router (Gemini API + NVIDIA NIM)** with `.env` configuration and automatic quota/error fallback.
- **Workspace File/Shell Tools, Mandatory Safety Gate & Hard 3-Retry Loop** (`MAX_STEP_RETRIES = 3`).

### Phase 2 (`v0.2`) — Autonomy, MCP Sandboxes, Bilingual Voice, Web & Telegram
1. **1000+ MCP Settings Catalog (`mcp_catalog`)**
   - Syncs and caches 1000+ live servers from the official public MCP Registry (`https://registry.modelcontextprotocol.io/v0/servers`) into local SQLite alongside curated core entries (`canva`, `github`, `gdrive`, `filesystem`, `obscura`, `telegram`, `fetch`, `sqlite`, `memory`, `sequential-thinking`).
2. **Per-MCP Isolated Sandbox Manager (`mcp_sandbox`)**
   - Instant chat-bar toggle (`POST /mcp/{id}/toggle`) to turn any MCP ON or OFF.
   - Dedicated sandbox working directory, scrubbed environment (`env_clear()`), Linux `bubblewrap` namespaces when installed, POSIX `rlimit` memory/FD caps, and instant `SIGKILL` + prompt tool removal on toggle OFF.
3. **Lightweight Bilingual Voice Engine (`voice`)**
   - **TTS (`POST /voice/tts`):** Native Rust streaming **Microsoft Edge Neural TTS** (`ar-EG-SalmaNeural` / `ar-EG-ShakirNeural`) with automatic fallback to **Gemini TTS**.
   - **STT (`POST /voice/stt`):** Multipart or base64 JSON transcription via **Gemini API** with automatic fallback to **Groq Whisper** (`whisper-large-v3-turbo`).
4. **Obscura + Lightweight HTML-to-Markdown Web Fetcher (`web`)**
   - Zero-Chromium pure-Rust HTTP -> HTML-to-Markdown reader with SSRF protection and optional **Obscura** headless Rust browser dispatch (`render_js: true`).
   - Exposed to the Planner as `web_fetch`, via HTTP (`POST /web/fetch`), and CLI (`pezo web fetch <url>`).
5. **Telegram Bot (`telegram`)**
   - Sends concise task completion reports + **Next Task Proposals** with interactive inline buttons (`Approve Next Task` / `Skip`).
   - Sends **Safety Gate** approval prompts with inline `Approve & Resume` / `Reject` buttons.
   - Long-polling support (`pezo telegram listen` / `POST /telegram/poll`) restricted strictly to `TELEGRAM_CHAT_ID`.

## Quick Start

```bash
cp .env.example .env
cargo run -p pezo-cli -- doctor

# Sync 1000+ MCP servers
cargo run -p pezo-cli -- mcp sync --limit 1200

# Fetch a webpage as Markdown
cargo run -p pezo-cli -- web fetch https://example.com

# Start localhost HTTP API (127.0.0.1:7420)
cargo run -p pezo-cli -- serve
```

## Localhost HTTP API Endpoints

| Method | Path | Purpose |
| :--- | :--- | :--- |
| `GET` | `/health` | Engine health, brain stats, MCP, voice, web, Telegram, and LLM status |
| `GET` | `/api/v1/state` | Current portable `state.json` snapshot |
| `POST` / `GET` | `/api/v1/tasks` | Run or list autonomous tasks |
| `POST` | `/api/v1/tasks/{id}/resume` | Resume from last saved checkpoint |
| `GET` / `POST` | `/api/v1/approvals` / `/{id}` | Inspect and approve/reject Safety Gate actions |
| `GET` / `POST` | `/api/v1/memory/*` | Nodes, weighted synapses, Spreading Activation recall |
| `GET` / `POST` | `/mcp/catalog` / `/mcp/catalog/sync` | Search or sync 1000+ MCP servers |
| `POST` | `/mcp/{id}/toggle` | Toggle MCP ON (spawn sandbox) or OFF (kill sandbox & strip prompt tools) |
| `PATCH` / `POST` | `/mcp/{id}/config` / `/mcp/{id}/call` | Configure scoped MCP env or invoke an active tool (Safety Gate enforced) |
| `GET` / `POST` | `/voice/status` / `/voice/tts` / `/voice/stt` | Bilingual Arabic+English TTS & STT |
| `GET` / `POST` | `/web/status` / `/web/fetch` | Obscura / HTML-to-Markdown web fetcher |
| `GET` / `POST` | `/telegram/status` / `/telegram/notify` / `/telegram/poll` | Telegram notifications, approvals & next-task polling |

## Testing

```bash
cargo test --workspace
```
