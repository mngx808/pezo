# PEZO — Personal Autonomous Agent Blueprint

> **Goal:** Build **Pezo**, a lightweight, self-learning autonomous AI agent that combines the execution power of Claude Code & Antigravity, built-in task automation, a brain-like neural memory, and seamless continuity across **Laptop, Mobile (Android), and Cloud**.

---

## 1. Core Architecture & Tech Stack

| Layer | Technology | Purpose |
| :--- | :--- | :--- |
| **Core Engine** | **Rust** (exposed via local `localhost` REST/JSON API) | Ultra-low RAM, single codebase shared across Laptop, Mobile, and Cloud. |
| **Mobile Wrapper** | **Kotlin Native** (`Foreground Service` + `WorkManager`) | Keeps Pezo alive on Android without being killed by the OS. Talks to the Rust core via `localhost` API. |
| **Neural Memory** | **SQLite (`pezo_brain.db`)** + `sqlite-vec` + Graph Edges | Single portable file acting as a brain-like memory (Nodes + Weighted Synapses). |
| **Web & Media** | **Obscura** (Rust headless browser) + HTML-to-Markdown fetcher | Fast web reading/interaction without Chromium. Video analysis via Gemini API / NVIDIA NIM. |
| **LLM Router** | OpenAI-compatible client (**Gemini API**, **NVIDIA NIM**) | Multi-model routing (Planner vs. Coder) with automatic quota fallback. |
| **Tools** | **MCP (Model Context Protocol)** + Native CLI/File tools | Extensible tool execution. |

---

## 2. Hybrid Continuity (Laptop + Mobile + Cloud Failover)

To ensure Pezo works seamlessly across devices—even if the laptop shuts down or internet drops—without burning free cloud quotas (e.g., GitHub Actions 2,000 mins/month):

1. **Single Portable State:** All memory and active task progress live in `pezo_brain.db` and `state.json` (synced via Git/Cloud storage after every completed step).
2. **Local-First Execution (0 Cloud Minutes):** Both Laptop and Mobile run the Rust core locally for 90% of tasks (API calls, planning, memory updates, lightweight tools).
3. **Checkpoint & Resume:** Every step in a task saves a checkpoint. If the internet drops or the laptop closes, the next active device (Mobile or Cloud) resumes from the exact last saved checkpoint.
4. **On-Demand Cloud Failover (Event-Driven):** **GitHub Actions** is triggered *only* via Webhook/Dispatch for heavy builds or when a long-running task needs cloud continuation—never on a wasteful polling schedule.

---

## 3. The 10-Step Autonomous Loop

1. **Automation & Scheduler:** Monitors time-based triggers (Cron / `WorkManager`) and event-based triggers (APIs/Webhooks).
2. **Agent Trigger:** Launches the task session via CLI or Android Service.
3. **Neural Memory Recall:** Queries `pezo_brain.db` using **Spreading Activation** (retrieves linked lessons, rules, skills, and past errors).
4. **Planning & Research:** Breaks the goal into small steps; uses Obscura or the lightweight fetcher if external docs/articles are needed.
5. **Execution:** Runs code, edits files, calls MCP servers, or interacts with APIs.
6. **Review & Self-Correction:** Analyzes results and fixes errors (**Strict Limit: Max 3 retries** to prevent infinite loops).
7. **Output Storage:** Saves final deliverables into organized project folders.
8. **Self-Learning & Memory Update (2-Tier):**
   * *Tier 1 (Fast Index):* Updates SQLite index and increases/decreases **Synapse Weights** based on task success/failure.
   * *Tier 2 (Deep Knowledge):* Stores detailed lessons, code snippets, or video summaries (exportable to Obsidian Markdown if needed).
9. **Notification:** Sends a concise status report via **Telegram** or **WhatsApp**.
10. **Next Task Proposal:** Suggests the next logical step for user approval.

---

## 4. Safety & Guardrails (Mandatory)

* **Secrets Management:** All API keys (Gemini, NVIDIA, Telegram, GitHub) MUST be loaded from `.env` (never hardcoded).
* **Safety Gate (Human-in-the-Loop):** Read/search operations run automatically; destructive actions (deleting files, sensitive shell commands) require explicit user approval.
* **Loop Cap:** Hard limit of **3 retry cycles** per task step to protect API quotas and mobile battery.

---

## 5. Phased Implementation Roadmap (Instructions for Antigravity)

> **Directive:** Build this project incrementally. Do NOT attempt to build all phases at once. Complete and verify `v0.1` first.

### Phase 1 (`v0.1`) — Laptop Core (Rust)
* Initialize a clean Rust workspace (`pezo-core`).
* Build the `localhost` HTTP API (Axum/Actix) + CLI interface.
* Implement `pezo_brain.db` (SQLite schema for `nodes`, `synapses` with weights, and `checkpoints`).
* Build the Multi-LLM Router (Gemini API + NVIDIA NIM with `.env` config and fallback).
* Implement basic file tools, shell safety gate, and the 3-retry execution loop.

### Phase 2 (`v0.2`) — Autonomy, Web & Notifications
* Integrate **Obscura** (headless Rust browser) + lightweight HTML-to-Markdown fetcher.
* Add **MCP** client support.
* Implement the 2-tier Self-Learning & Synapse Weighting engine.
* Connect **Telegram Bot** for notifications, approvals, and next-task proposals.

### Phase 3 (`v0.3`) — Mobile (Kotlin) & Cloud Sync
* Build a lightweight **Kotlin Native** Android app with a `Foreground Service` + `WorkManager`.
* Embed/run `pezo-core` on Android and connect Kotlin UI to its `localhost` API.
* Set up automatic Git/Cloud sync for `pezo_brain.db` & `state.json` + on-demand GitHub Actions workflow for heavy/failover tasks.