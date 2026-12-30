# PEZO — Personal Autonomous Agent (`v0.1` Laptop Core)

**Pezo** is a lightweight, self-learning autonomous AI agent built in **Rust**, designed for seamless continuity across **Laptop, Mobile (Android), and Cloud**.

See the full architecture and roadmap in [`docs/Pezo_Agent_Blueprint.md`](docs/Pezo_Agent_Blueprint.md).

## Phase 1 (`v0.1`) — Implemented Features

- **Clean Rust Workspace (`pezo-core` + `pezo-cli`)**
  - `crates/pezo-core`: Reusable core library (SQLite neural memory, Multi-LLM router, file/shell tools, Safety Gate, 3-retry execution engine, Axum `localhost` HTTP API).
  - `crates/pezo-cli`: Command-line interface (`pezo`) and local server launcher.
- **SQLite Neural Memory (`pezo_brain.db`) + Portable `state.json`**
  - Tables for `nodes`, weighted `synapses`, `tasks`, `checkpoints`, and `approvals`.
  - **Spreading Activation** graph recall across weighted synapses.
  - Atomic `state.json` checkpoint snapshots after every step for cross-device resume.
- **Multi-LLM Router (Gemini API + NVIDIA NIM)**
  - OpenAI-compatible client with `.env` configuration (no hardcoded keys).
  - Role-based routing (`Planner`: Gemini -> NVIDIA NIM fallback; `Coder`: NVIDIA NIM -> Gemini fallback) on missing key, HTTP 429 quota limits, or provider failures.
- **File Tools, Safety Gate & Hard 3-Retry Loop**
  - Workspace-confined tools: `read_file`, `write_file`, `delete_file`, `list_dir`, `search_files`, `run_shell`.
  - **Safety Gate**: Read/search operations run automatically; `delete_file` and non-allowlisted/chained shell commands require explicit human approval (interactive prompt in CLI, pause-and-resume approval workflow via HTTP API).
  - **Hard 3-Retry Limit**: Enforced strictly per task step (`MAX_STEP_RETRIES = 3`) with Coder LLM self-correction and automatic error-node recording.

## Quick Start

1. Copy `.env.example` to `.env` and add your API key(s):
   ```bash
   cp .env.example .env
   ```
2. Run diagnostics:
   ```bash
   cargo run -p pezo-cli -- doctor
   ```
3. Start the `localhost` HTTP API (`127.0.0.1:7420`):
   ```bash
   cargo run -p pezo-cli -- serve
   ```
4. Use the CLI directly:
   ```bash
   # Neural memory
   cargo run -p pezo-cli -- memory add --kind lesson --title "WAL Mode" --content "Enable SQLite WAL for safe concurrent reads" --tags sqlite,db
   cargo run -p pezo-cli -- memory recall "sqlite"

   # Run an autonomous task
   cargo run -p pezo-cli -- run "Inspect the workspace and summarize the crate structure"
   ```

## Localhost HTTP API Endpoints

| Method | Path | Purpose |
| :--- | :--- | :--- |
| `GET` | `/health` | Engine health, workspace path, brain stats, and LLM provider status |
| `GET` | `/api/v1/state` | Current portable `state.json` snapshot |
| `POST` | `/api/v1/tasks` | Create & run a task (`{"goal": "..."}`) |
| `GET` | `/api/v1/tasks` | List recent tasks |
| `GET` | `/api/v1/tasks/{id}` | Inspect task and all step checkpoints |
| `POST` | `/api/v1/tasks/{id}/resume` | Resume a paused/interrupted task from its last checkpoint |
| `GET` | `/api/v1/approvals` | List pending Safety Gate approvals |
| `POST` | `/api/v1/approvals/{id}` | Approve or reject (`{"approve": true, "auto_resume": true}`) |
| `POST` | `/api/v1/memory/nodes` | Add a memory node |
| `GET` | `/api/v1/memory/nodes` | List memory nodes |
| `POST` | `/api/v1/memory/synapses` | Link two nodes with a weighted synapse |
| `GET` | `/api/v1/memory/recall?q=...` | Spreading Activation memory recall |
| `POST` | `/api/v1/tools/execute` | Direct tool execution through the Safety Gate |

## Testing

```bash
cargo test --workspace
```
