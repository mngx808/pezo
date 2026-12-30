# PEZO — Personal Autonomous Agent (`v0.3` Full Stack: Rust Core + Kotlin Android + Cloud Failover)

**Pezo** is a lightweight, self-learning autonomous AI agent built in **Rust** with a native **Kotlin Android** companion app, designed for seamless continuity across **Laptop, Mobile (Android), and Cloud**.

See the full architecture and roadmap in [`docs/Pezo_Agent_Blueprint.md`](docs/Pezo_Agent_Blueprint.md).

## Architecture Across Phases (`v0.1` + `v0.2` + `v0.3`)

- **Phase 1 (`v0.1`) — Laptop Core (Rust):** `pezo-core` + `pezo-cli`, SQLite neural memory (`pezo_brain.db` + Spreading Activation + `state.json`), Multi-LLM Router (Gemini + NVIDIA NIM fallback), workspace-sandboxed tools, mandatory Safety Gate, and hard 3-retry loop (`MAX_STEP_RETRIES = 3`).
- **Phase 2 (`v0.2`) — Autonomy, MCP Sandboxes, Voice, Web & Telegram:**
  - **1000+ MCP Catalog (`mcp_catalog`)** synced from the official MCP Registry into local SQLite.
  - **Per-MCP Isolated Sandbox Manager (`mcp_sandbox`)** with `POST /mcp/{id}/toggle`, `env_clear()`, `bubblewrap`/POSIX `rlimit` isolation, and instant kill + prompt stripping on toggle OFF.
  - **Bilingual Voice Engine (`voice`)**: native Rust Edge Neural TTS (`ar-EG-SalmaNeural` / `ar-EG-ShakirNeural`) -> Gemini TTS fallback, and Gemini STT -> Groq Whisper fallback.
  - **Obscura / HTML-to-Markdown Web Fetcher (`web`)** with SSRF guard.
  - **Telegram Bot (`telegram`)** for concise task reports, Safety Gate inline approvals, and next-task proposals.
- **Phase 3 (`v0.3`) — Native Android (Kotlin), Secure Keystore & Cloud Continuity:**
  - **Lean Native Kotlin App (`android/`):** Material 3 Chat UI with per-MCP toggle bar, searchable 1000+ MCP Settings screen, Mic (`POST /voice/stt`) & Read-Aloud (`POST /voice/tts`) buttons, and Safety Gate Approve/Reject cards.
  - **Secure API Keys Management:** `.env` (`0600`, gitignored, allowlisted via `/config/keys` with zero raw secret exposure) + Android Keystore `EncryptedSharedPreferences` (`AES256-GCM`) settings screen (`ApiKeysSettingsActivity`).
  - **Background Survival:** `PezoForegroundService` (persistent notification + optional bundled `libpezo_core.so` runner) + `WorkManager` 15-minute `PezoCheckpointWorker` snapshotting `pezo_brain.db` + `state.json` via `/sync/bundle`.
  - **On-Demand Cloud Failover:** Event-driven `.github/workflows/pezo-cloud-failover.yml` (`workflow_dispatch` / `repository_dispatch` only — 0 cloud minutes burned when idle).

## Build & Verify

```bash
# Rust core + CLI tests & diagnostics
cargo test --workspace
cargo run -p pezo-cli -- doctor

# Android Kotlin unit tests & debug APK
cd android && gradle testDebugUnitTest assembleDebug
```
