# PEZO — Personal Autonomous Agent (`v0.2` Core + MCP Sandboxes + Bilingual Voice)

**Pezo** is a lightweight, self-learning autonomous AI agent built in **Rust**, designed for seamless continuity across **Laptop, Mobile (Android), and Cloud**.

See the full architecture and roadmap in [`docs/Pezo_Agent_Blueprint.md`](docs/Pezo_Agent_Blueprint.md).

## What's Included (`v0.1` + `v0.2`)

### Phase 1 (`v0.1`) — Laptop Core (Rust)
- **Clean Rust Workspace (`pezo-core` + `pezo-cli`)**
- **SQLite Neural Memory (`pezo_brain.db`) + Portable `state.json`** (`nodes`, weighted `synapses`, Spreading Activation recall, `tasks`, `checkpoints`, `approvals`).
- **Multi-LLM Router (Gemini API + NVIDIA NIM)** with `.env` configuration and automatic quota/error fallback.
- **Workspace File/Shell Tools, Mandatory Safety Gate & Hard 3-Retry Loop** (`MAX_STEP_RETRIES = 3`).

### Phase 2 (`v0.2`) — 1000+ MCP Catalog, Isolated Sandboxes & Bilingual Voice
1. **1000+ MCP Settings Catalog (`mcp_catalog`)**
   - Syncs and caches 1000+ live servers from the official public MCP Registry (`https://registry.modelcontextprotocol.io/v0/servers`) into local SQLite alongside curated core entries (`canva`, `github`, `gdrive`, `filesystem`, `obscura`, `telegram`, `fetch`, `sqlite`, `memory`, `sequential-thinking`).
   - Instant local search by keyword, category, and enabled state.
2. **Per-MCP Isolated Sandbox Manager (`mcp_sandbox`)**
   - Instant chat-bar toggle (`POST /mcp/{id}/toggle`) to turn any MCP ON or OFF.
   - **Strict Isolation (`stdio`):** Dedicated sandbox working directory, scrubbed environment (`env_clear()` with only scoped MCP vars — parent API keys never leak), Linux `bubblewrap` namespaces when installed (with optional `--unshare-net`), POSIX `rlimit` memory/FD caps, and per-call timeout.
   - **Remote HTTP/SSE MCPs** (e.g., Canva) connect only while toggled ON.
   - Toggling OFF immediately terminates the sandbox process (`SIGKILL` + wait/reap) and removes its tools from the active LLM Planner prompt.
   - MCP tool calls pass through the mandatory **Safety Gate** and **3-retry cap**.
3. **Lightweight Bilingual Voice Engine (Arabic + English, Zero Local Model Bloat)**
   - **TTS (`POST /voice/tts`):** Native Rust streaming **Microsoft Edge Neural TTS** (default Egyptian Arabic neural voices `ar-EG-SalmaNeural` / `ar-EG-ShakirNeural` handling mixed Arabic/English naturally) with automatic fallback to **Gemini TTS** (WAV-wrapped).
   - **STT (`POST /voice/stt`):** Accepts multipart audio upload or base64 JSON and transcribes Arabic + English code-switching via **Gemini API** with automatic fallback to **Groq Whisper** (`whisper-large-v3-turbo`).

## Quick Start

```bash
cp .env.example .env
cargo run -p pezo-cli -- doctor

# Sync 1000+ MCP servers into local SQLite cache
cargo run -p pezo-cli -- mcp sync --limit 1200
cargo run -p pezo-cli -- mcp search "canva"

# Start localhost HTTP API (127.0.0.1:7420)
cargo run -p pezo-cli -- serve
```

## Localhost HTTP API Endpoints

| Method | Path | Purpose |
| :--- | :--- | :--- |
| `GET` | `/health` | Engine health, brain stats, MCP catalog/sandbox summary, voice status, LLM providers |
| `GET` | `/api/v1/state` | Current portable `state.json` snapshot |
| `POST` | `/api/v1/tasks` | Create & run a task (`{"goal": "..."}`) |
| `GET` | `/api/v1/tasks/{id}` | Inspect task and checkpoints |
| `POST` | `/api/v1/tasks/{id}/resume` | Resume from last saved checkpoint |
| `GET` / `POST` | `/api/v1/approvals` / `/{id}` | Inspect and approve/reject Safety Gate actions |
| `GET` / `POST` | `/api/v1/memory/*` | Nodes, weighted synapses, Spreading Activation recall |
| `GET` | `/mcp/catalog` | Search cached 1000+ MCP catalog (`?q=&category=&enabled_only=&limit=&offset=`) |
| `POST` | `/mcp/catalog/sync` | Sync latest 1000+ entries from official MCP Registry |
| `POST` | `/mcp/{id}/toggle` | Toggle MCP ON (spawn isolated sandbox) or OFF (kill sandbox & strip prompt tools) |
| `PATCH` | `/mcp/{id}/config` | Save scoped env vars, args, or network policy for a specific MCP |
| `GET` | `/mcp/active` | List currently running isolated MCP sandboxes, PIDs, and active tools |
| `POST` | `/mcp/{id}/call` | Invoke an active MCP tool (enforced by Safety Gate) |
| `GET` | `/voice/status` | Check Edge Neural TTS, Gemini TTS/STT, and Groq Whisper availability |
| `POST` | `/voice/tts` | Stream Arabic+English audio (`ar-EG-SalmaNeural` / `ar-EG-ShakirNeural` -> Gemini TTS fallback) |
| `POST` | `/voice/stt` | Transcribe Arabic+English audio (multipart or base64 JSON; Gemini -> Groq Whisper fallback) |

## Testing

```bash
cargo test --workspace
```
