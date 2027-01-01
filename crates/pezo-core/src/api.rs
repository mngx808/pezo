use std::collections::HashMap;
use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::Arc;

use axum::extract::{Multipart, Path, Query, State};
use axum::http::{header, HeaderMap, HeaderName, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::{delete, get, patch, post};
use axum::{Json, Router};
use base64::Engine as _;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tower_http::cors::CorsLayer;
use tower_http::trace::TraceLayer;
use tracing::info;

use crate::agent::{AgentEngine, ChatAttachment, ChatOptions};
use crate::app_control::{AppControlManager, CustomProviderConfig, UiConfigPatch, UiNavigationAction};
use crate::brain::NewNode;
use crate::browser_bridge::{BrowserBridge, BrowserCommand, BrowserCommandResult};
use crate::cli_bridge::CliProviderBridge;
use crate::error::PezoError;
use crate::llm::{
    curated_model_presets, LlmOverride, ModelPreset, ProviderKind, PulseModelEntry, ThinkingEffort,
};
use crate::mcp_catalog::{CatalogSearchQuery, CustomMcpSpec};
use crate::mcp_sandbox::McpSandboxManager;
use crate::safety::ApprovalPolicy;
use crate::secrets::{sha256_hex, SecretVault};
use crate::self_dev::SelfDevManager;
use crate::ssh::{SshManager, SshServerProfile};
use crate::state::PortableState;
use crate::telegram::TelegramBot;
use crate::tools::ToolCall;
use crate::voice::{SttRequest, TtsRequest, VoiceEngine};
use crate::web::{WebFetchRequest, WebFetcher, WebSearchRequest};
use crate::PezoRuntime;

#[derive(Clone)]
pub struct AppState {
    pub engine: Arc<AgentEngine>,
    pub self_dev: Arc<SelfDevManager>,
    pub app_control: Arc<AppControlManager>,
    pub ssh: Arc<SshManager>,
    pub cli_bridge: Arc<CliProviderBridge>,
    pub browser: Arc<BrowserBridge>,
    pub mcp: Arc<McpSandboxManager>,
    pub voice: Arc<VoiceEngine>,
    pub web: Arc<WebFetcher>,
    pub telegram: Arc<TelegramBot>,
    pub secrets: Arc<SecretVault>,
    pub db_path: PathBuf,
    pub mcp_sync_limit: usize,
}

/// Builds the full `v0.7` Axum HTTP API router for `pezo-core` (used by Desktop UI/CLI and Kotlin Android).
pub fn build_router_from_runtime(runtime: &PezoRuntime) -> Router {
    let state = AppState {
        engine: runtime.engine.clone(),
        self_dev: runtime.self_dev.clone(),
        app_control: runtime.app_control.clone(),
        ssh: runtime.ssh.clone(),
        cli_bridge: runtime.cli_bridge.clone(),
        browser: runtime.browser.clone(),
        mcp: runtime.mcp.clone(),
        voice: runtime.voice.clone(),
        web: runtime.web.clone(),
        telegram: runtime.telegram.clone(),
        secrets: runtime.secrets.clone(),
        db_path: runtime.config.db_path.clone(),
        mcp_sync_limit: runtime.config.mcp.sync_limit,
    };
    build_router_with_state(state)
}

/// Builds the router when constructed with explicit state dependencies.
pub fn build_router_with_state(state: AppState) -> Router {
    Router::new()
        .route("/health", get(health))
        .route("/chat", post(chat_message))
        .route("/api/v1/chat", post(chat_message))
        .route("/models", get(list_models))
        .route("/api/v1/models", get(list_models))
        .route("/api/v1/state", get(get_state))
        .route("/api/v1/tasks", get(list_tasks).post(create_and_run_task))
        .route("/api/v1/tasks/{id}", get(get_task))
        .route("/api/v1/tasks/{id}/resume", post(resume_task))
        .route("/api/v1/approvals", get(list_approvals))
        .route("/api/v1/approvals/{id}", post(resolve_approval))
        .route("/api/v1/memory/nodes", get(list_nodes).post(add_node))
        .route("/api/v1/memory/synapses", post(upsert_synapse))
        .route("/api/v1/memory/recall", get(recall_memory))
        .route("/api/v1/tools/execute", post(execute_tool))
        // ---------------------------------------------------------------------
        // MCP Store (Curated 100-MCP Catalog) + Isolated Sandbox Manager
        // ---------------------------------------------------------------------
        .route("/mcp/catalog", get(search_mcp_catalog))
        .route("/api/v1/mcp/catalog", get(search_mcp_catalog))
        .route("/mcp/catalog/sync", post(sync_mcp_catalog))
        .route("/api/v1/mcp/catalog/sync", post(sync_mcp_catalog))
        .route("/mcp/catalog/custom", post(register_custom_mcp))
        .route("/api/v1/mcp/catalog/custom", post(register_custom_mcp))
        .route("/mcp/active", get(list_active_mcps))
        .route("/api/v1/mcp/active", get(list_active_mcps))
        .route("/mcp/toggle", post(toggle_mcp_body))
        .route("/api/v1/mcp/toggle", post(toggle_mcp_body))
        .route("/mcp/{id}/toggle", post(toggle_mcp_path))
        .route("/api/v1/mcp/{id}/toggle", post(toggle_mcp_path))
        .route("/mcp/{id}/pin", patch(pin_mcp_path))
        .route("/api/v1/mcp/{id}/pin", patch(pin_mcp_path))
        .route("/mcp/{id}/config", patch(update_mcp_config))
        .route("/api/v1/mcp/{id}/config", patch(update_mcp_config))
        .route("/mcp/{id}/verify-token", post(verify_mcp_token))
        .route("/api/v1/mcp/{id}/verify-token", post(verify_mcp_token))
        .route("/mcp/{id}/call", post(call_mcp_tool))
        .route("/api/v1/mcp/{id}/call", post(call_mcp_tool))
        // ---------------------------------------------------------------------
        // Lightweight Bilingual Voice Engine (Arabic + English)
        // ---------------------------------------------------------------------
        .route("/voice/status", get(voice_status))
        .route("/api/v1/voice/status", get(voice_status))
        .route("/voice/tts", post(voice_tts))
        .route("/api/v1/voice/tts", post(voice_tts))
        .route("/voice/stt", post(voice_stt))
        .route("/api/v1/voice/stt", post(voice_stt))
        // ---------------------------------------------------------------------
        // Obscura/HTML-to-Markdown Web Fetcher, Web Search + Telegram Bot
        // ---------------------------------------------------------------------
        .route("/web/status", get(web_status))
        .route("/api/v1/web/status", get(web_status))
        .route("/web/fetch", post(web_fetch))
        .route("/api/v1/web/fetch", post(web_fetch))
        .route("/web/search", post(web_search))
        .route("/api/v1/web/search", post(web_search))
        .route("/telegram/status", get(telegram_status))
        .route("/api/v1/telegram/status", get(telegram_status))
        .route("/telegram/notify", post(telegram_notify))
        .route("/api/v1/telegram/notify", post(telegram_notify))
        .route("/telegram/poll", post(telegram_poll))
        .route("/api/v1/telegram/poll", post(telegram_poll))
        // ---------------------------------------------------------------------
        // Secure API Keys Vault (with live Test Connection) + Custom Providers + Sync
        // ---------------------------------------------------------------------
        .route("/config/keys", get(get_keys_status).post(update_keys_vault))
        .route("/api/v1/config/keys", get(get_keys_status).post(update_keys_vault))
        .route("/config/keys/test", post(test_key_connection))
        .route("/api/v1/config/keys/test", post(test_key_connection))
        .route("/config/custom-providers", get(list_custom_providers).post(upsert_custom_provider))
        .route("/api/v1/config/custom-providers", get(list_custom_providers).post(upsert_custom_provider))
        .route("/config/custom-providers/test", post(test_custom_provider))
        .route("/api/v1/config/custom-providers/test", post(test_custom_provider))
        .route("/config/custom-providers/{id}", delete(delete_custom_provider))
        .route("/api/v1/config/custom-providers/{id}", delete(delete_custom_provider))
        .route("/sync/status", get(sync_status))
        .route("/api/v1/sync/status", get(sync_status))
        .route("/sync/bundle", get(export_sync_bundle).post(import_sync_bundle))
        .route("/api/v1/sync/bundle", get(export_sync_bundle).post(import_sync_bundle))
        // ---------------------------------------------------------------------
        // Live Model Pulse, Chat Sessions & Archive, Neural Graph, Self-Learning & Skills
        // ---------------------------------------------------------------------
        .route("/models/pulse", get(pulse_live_models).post(pulse_live_models))
        .route("/api/v1/models/pulse", get(pulse_live_models).post(pulse_live_models))
        .route("/sessions", get(list_chat_sessions).post(create_chat_session))
        .route("/sessions/{id}", patch(update_chat_session).delete(delete_chat_session))
        .route("/sessions/{id}/messages", get(get_session_messages))
        .route("/memory/graph", get(get_memory_graph))
        .route("/memory/nodes/{id}", patch(update_memory_node).delete(delete_memory_node))
        .route("/learning/rules", get(list_learning_rules).post(create_learning_rule))
        .route("/learning/rules/{id}", patch(toggle_learning_rule).delete(delete_learning_rule))
        .route("/skills", get(list_skills).post(upsert_skill))
        .route("/skills/{id}", patch(toggle_skill).delete(delete_skill))
        .route("/loop/status", get(get_loop_status))
        .route("/api/v1/loop/status", get(get_loop_status))
        // ---------------------------------------------------------------------
        // Layer-2 Self-Understanding, Self-Modification & GitHub PR Publishing
        // ---------------------------------------------------------------------
        .route("/self/status", get(self_status))
        .route("/api/v1/self/status", get(self_status))
        .route("/self/files", get(self_files))
        .route("/api/v1/self/files", get(self_files))
        .route("/self/file", get(self_read_file))
        .route("/api/v1/self/file", get(self_read_file))
        .route("/self/diff", get(self_diff))
        .route("/api/v1/self/diff", get(self_diff))
        .route("/self/rollback", post(self_rollback))
        .route("/api/v1/self/rollback", post(self_rollback))
        .route("/self/publish", post(self_publish))
        .route("/api/v1/self/publish", post(self_publish))
        .route("/self/config", post(self_update_config).patch(self_update_config))
        .route("/api/v1/self/config", post(self_update_config).patch(self_update_config))
        // ---------------------------------------------------------------------
        // Milestone A: Layer-1 Live In-App Control & STM→LTM Dual Memory
        // ---------------------------------------------------------------------
        .route("/app/models/manage", post(app_manage_models))
        .route("/app/ui-config", get(app_get_ui_config).post(app_update_ui_config).patch(app_update_ui_config))
        .route("/app/guide", get(app_guide_handler))
        .route("/app/navigate", post(app_navigate_handler))
        .route("/memory/stm", get(list_stm_handler).post(add_stm_handler))
        .route("/memory/stm/{id}", delete(delete_stm_handler))
        .route("/memory/stm/consolidate", post(consolidate_stm_handler))
        .route("/memory/stm/undo", post(undo_consolidation_handler))
        .route("/memory/stm/idle-check", post(idle_consolidate_stm_handler))
        // ---------------------------------------------------------------------
        // Milestone B: Pure-Rust SSH, Terminal Exec & CLI-to-API Bridge + Thermal Guard
        // ---------------------------------------------------------------------
        .route("/ssh/servers", get(list_ssh_servers).post(upsert_ssh_server))
        .route("/ssh/servers/{id}", delete(delete_ssh_server))
        .route("/ssh/exec", post(exec_ssh_handler))
        .route("/terminal/exec", post(terminal_exec_handler))
        .route("/cli/tools", get(list_cli_tools))
        .route("/cli/tools/{id}/install", post(install_cli_tool))
        .route("/cli/tools/{id}/start", post(start_cli_tool))
        .route("/cli/tools/{id}/stop", post(stop_cli_tool))
        .route("/cli/tools/{id}/uninstall", post(uninstall_cli_tool))
        .route("/cli/config", post(update_cli_config))
        // ---------------------------------------------------------------------
        // Milestone C: Shared Interactive Browser Bridge
        // ---------------------------------------------------------------------
        .route("/browser/state", get(browser_state_handler))
        .route("/browser/command", post(browser_command_handler))
        .route("/browser/poll", get(browser_poll_handler))
        .route("/browser/result", post(browser_result_handler))
        .route("/browser/take-control", post(browser_take_control_handler))
        .route("/browser/release-control", post(browser_release_control_handler))
        // ---------------------------------------------------------------------
        // Phase 3: Live Execution Progress & Stop, Context Meter & Compress,
        // Slash Commands, Scheduled Tasks & Local Encrypted-Secret-Free Backup
        // ---------------------------------------------------------------------
        .route("/chat/progress", get(chat_progress_handler))
        .route("/api/v1/chat/progress", get(chat_progress_handler))
        .route("/chat/cancel", post(chat_cancel_handler))
        .route("/api/v1/chat/cancel", post(chat_cancel_handler))
        .route("/sessions/{id}/context", get(session_context_handler))
        .route("/sessions/{id}/compress", post(compress_session_handler))
        .route("/commands/slash", get(list_slash_commands_handler))
        .route("/api/v1/commands/slash", get(list_slash_commands_handler))
        .route("/scheduled-tasks", get(list_scheduled_tasks_handler).post(upsert_scheduled_task_handler))
        .route("/api/v1/scheduled-tasks", get(list_scheduled_tasks_handler).post(upsert_scheduled_task_handler))
        .route("/scheduled-tasks/{id}", patch(toggle_scheduled_task_handler).delete(delete_scheduled_task_handler))
        .route("/scheduled-tasks/{id}/run", post(run_scheduled_task_handler))
        .route("/backup/export", get(backup_export_handler))
        .route("/api/v1/backup/export", get(backup_export_handler))
        .route("/backup/restore", post(backup_restore_handler))
        .route("/api/v1/backup/restore", post(backup_restore_handler))
        .layer(TraceLayer::new_for_http())
        .layer(CorsLayer::permissive())
        .with_state(state)
}

/// Serves the HTTP API strictly on a loopback address (`127.0.0.1` / `::1`) with graceful
/// shutdown that terminates any active MCP sandbox processes.
pub async fn serve_runtime(runtime: &PezoRuntime, bind_addr: SocketAddr) -> crate::error::Result<()> {
    if !bind_addr.ip().is_loopback() {
        return Err(PezoError::Config(format!(
            "refusing to bind pezo-core API to non-loopback address {bind_addr}"
        )));
    }
    crate::cli_bridge::spawn_thermal_guard_loop(runtime.cli_bridge.clone());
    let router = build_router_from_runtime(runtime);
    let listener = tokio::net::TcpListener::bind(bind_addr).await?;
    info!(%bind_addr, "Pezo Core v0.8.0 localhost HTTP API listening");

    let mcp_for_shutdown = runtime.mcp.clone();
    axum::serve(listener, router)
        .with_graceful_shutdown(async move {
            let _ = tokio::signal::ctrl_c().await;
            info!("Shutdown signal received; terminating active MCP sandboxes");
            mcp_for_shutdown.shutdown_all().await;
        })
        .await?;
    Ok(())
}

struct ApiError(PezoError);

impl From<PezoError> for ApiError {
    fn from(value: PezoError) -> Self {
        Self(value)
    }
}

impl From<std::io::Error> for ApiError {
    fn from(value: std::io::Error) -> Self {
        Self(PezoError::Io(value))
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let (status, body) = match &self.0 {
            PezoError::NotFound(msg) => (
                StatusCode::NOT_FOUND,
                json!({ "error": "not_found", "message": msg }),
            ),
            PezoError::Config(msg) | PezoError::Tool(msg) => (
                StatusCode::BAD_REQUEST,
                json!({ "error": "bad_request", "message": msg }),
            ),
            PezoError::Mcp(msg) => {
                if msg.contains("AUTH_REQUIRED") {
                    (
                        StatusCode::UNAUTHORIZED,
                        json!({ "error": "auth_required", "message": msg }),
                    )
                } else {
                    (
                        StatusCode::BAD_GATEWAY,
                        json!({ "error": "mcp_error", "message": msg }),
                    )
                }
            }
            PezoError::Voice(msg) => (
                StatusCode::BAD_GATEWAY,
                json!({ "error": "voice_error", "message": msg }),
            ),
            PezoError::SafetyRejected(msg) => (
                StatusCode::FORBIDDEN,
                json!({ "error": "safety_rejected", "message": msg }),
            ),
            PezoError::ApprovalRequired {
                approval_id,
                reason,
            } => (
                StatusCode::ACCEPTED,
                json!({
                    "status": "awaiting_approval",
                    "approval_id": approval_id,
                    "reason": reason
                }),
            ),
            PezoError::RetryLimitExceeded {
                max_retries,
                last_error,
            } => (
                StatusCode::UNPROCESSABLE_ENTITY,
                json!({
                    "error": "retry_limit_exceeded",
                    "max_retries": max_retries,
                    "message": last_error
                }),
            ),
            other => (
                StatusCode::INTERNAL_SERVER_ERROR,
                json!({ "error": "internal_error", "message": other.to_string() }),
            ),
        };
        (status, Json(body)).into_response()
    }
}

type ApiResult<T> = std::result::Result<T, ApiError>;

async fn health(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let stats = state.engine.brain().stats()?;
    let providers = state.engine.llm().provider_statuses();
    let total_mcp = state.mcp.catalog().total_count()?;
    let enabled_mcp = state.mcp.catalog().enabled_count()?;
    let active_mcps = state.mcp.list_active().await;

    Ok(Json(json!({
        "status": "ok",
        "name": "pezo-core",
        "version": env!("CARGO_PKG_VERSION"),
        "workspace": state.engine.tools().workspace_root(),
        "brain": stats,
        "providers": providers,
        "mcp": {
            "total_catalog": total_mcp,
            "enabled_count": enabled_mcp,
            "active_sandboxes": active_mcps.len(),
            "bwrap_available": state.mcp.bwrap_available(),
        },
        "voice": state.voice.status(),
        "web": state.web.status(),
        "telegram": state.telegram.status(),
        "self_dev": {
            "source_available": state.self_dev.source_available(),
            "autonomy_enabled": state.self_dev.autonomy_enabled(),
            "modified_count": state.self_dev.modified_rel_paths().len(),
        },
    })))
}

async fn get_state(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let portable = state.engine.state_store().load()?;
    Ok(Json(serde_json::to_value(portable).unwrap_or_default()))
}

#[derive(Deserialize)]
struct CreateTaskBody {
    goal: String,
}

async fn create_and_run_task(
    State(state): State<AppState>,
    Json(body): Json<CreateTaskBody>,
) -> ApiResult<Json<Value>> {
    if body.goal.trim().is_empty() {
        return Err(ApiError(PezoError::Config("goal cannot be empty".into())));
    }
    let result = state
        .engine
        .run_goal(&body.goal, &ApprovalPolicy::PersistAndPause)
        .await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

#[derive(Deserialize)]
struct ListQuery {
    #[serde(default = "default_limit")]
    limit: usize,
    kind: Option<String>,
}

fn default_limit() -> usize {
    25
}

async fn list_tasks(
    State(state): State<AppState>,
    Query(q): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    let tasks = state.engine.brain().list_tasks(q.limit.clamp(1, 200))?;
    Ok(Json(json!({ "tasks": tasks })))
}

async fn get_task(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let task = state
        .engine
        .brain()
        .get_task(&id)?
        .ok_or_else(|| PezoError::NotFound(format!("task '{id}' not found")))?;
    let checkpoints = state.engine.brain().list_checkpoints(&id)?;
    Ok(Json(json!({
        "task": task,
        "checkpoints": checkpoints,
    })))
}

async fn resume_task(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let result = state
        .engine
        .resume_task(&id, &ApprovalPolicy::PersistAndPause)
        .await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

async fn list_approvals(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let approvals = state.engine.brain().list_pending_approvals()?;
    Ok(Json(json!({ "approvals": approvals })))
}

#[derive(Deserialize)]
struct ApprovalDecisionBody {
    approve: bool,
    #[serde(default)]
    auto_resume: bool,
}

async fn resolve_approval(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<ApprovalDecisionBody>,
) -> ApiResult<Json<Value>> {
    let approval = state.engine.brain().resolve_approval(&id, body.approve)?;

    let resumed = if body.approve && body.auto_resume {
        if let Some(ref task_id) = approval.task_id {
            Some(
                state
                    .engine
                    .resume_task(task_id, &ApprovalPolicy::PersistAndPause)
                    .await?,
            )
        } else {
            None
        }
    } else {
        None
    };

    Ok(Json(json!({
        "approval": approval,
        "resumed": resumed,
    })))
}

async fn add_node(
    State(state): State<AppState>,
    Json(body): Json<NewNode>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let node = state.engine.brain().add_node(body)?;
    Ok((
        StatusCode::CREATED,
        Json(serde_json::to_value(node).unwrap_or_default()),
    ))
}

async fn list_nodes(
    State(state): State<AppState>,
    Query(q): Query<ListQuery>,
) -> ApiResult<Json<Value>> {
    let nodes = state
        .engine
        .brain()
        .list_nodes(q.kind.as_deref(), q.limit.clamp(1, 200))?;
    Ok(Json(json!({ "nodes": nodes })))
}

#[derive(Deserialize)]
struct UpsertSynapseBody {
    source_id: String,
    target_id: String,
    relation: String,
    #[serde(default = "default_weight")]
    weight: f64,
}

fn default_weight() -> f64 {
    0.5
}

async fn upsert_synapse(
    State(state): State<AppState>,
    Json(body): Json<UpsertSynapseBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let synapse = state.engine.brain().upsert_synapse(
        &body.source_id,
        &body.target_id,
        &body.relation,
        body.weight,
    )?;
    Ok((
        StatusCode::CREATED,
        Json(serde_json::to_value(synapse).unwrap_or_default()),
    ))
}

#[derive(Deserialize)]
struct RecallQuery {
    q: String,
    #[serde(default = "default_recall_limit")]
    limit: usize,
    #[serde(default = "default_hops")]
    hops: usize,
}

fn default_recall_limit() -> usize {
    6
}

fn default_hops() -> usize {
    2
}

async fn recall_memory(
    State(state): State<AppState>,
    Query(query): Query<RecallQuery>,
) -> ApiResult<Json<Value>> {
    let activated = state.engine.brain().recall_spreading_activation(
        &query.q,
        query.limit.clamp(1, 50),
        query.hops.clamp(0, 4),
    )?;
    Ok(Json(json!({
        "query": query.q,
        "results": activated,
    })))
}

#[derive(Serialize)]
struct DirectToolResponse {
    status: &'static str,
    output: crate::tools::ToolOutput,
}

async fn execute_tool(
    State(state): State<AppState>,
    Json(call): Json<ToolCall>,
) -> ApiResult<Json<DirectToolResponse>> {
    let output = state
        .engine
        .execute_tool_direct(&call, &ApprovalPolicy::PersistAndPause)
        .await?;
    Ok(Json(DirectToolResponse {
        status: "completed",
        output,
    }))
}

// =============================================================================
// MCP Catalog & Isolated Sandbox Endpoints
// =============================================================================

#[derive(Deserialize)]
struct McpCatalogParams {
    q: Option<String>,
    category: Option<String>,
    #[serde(default)]
    enabled_only: bool,
    #[serde(default)]
    pinned_or_enabled_only: bool,
    #[serde(default = "default_mcp_limit")]
    limit: usize,
    #[serde(default)]
    offset: usize,
}

fn default_mcp_limit() -> usize {
    100
}

async fn search_mcp_catalog(
    State(state): State<AppState>,
    Query(p): Query<McpCatalogParams>,
) -> ApiResult<Json<Value>> {
    let res = state.mcp.catalog().search(&CatalogSearchQuery {
        q: p.q,
        category: p.category,
        enabled_only: p.enabled_only,
        pinned_or_enabled_only: p.pinned_or_enabled_only,
        limit: p.limit,
        offset: p.offset,
    })?;
    Ok(Json(serde_json::to_value(res).unwrap_or_default()))
}

#[derive(Deserialize, Default)]
struct SyncCatalogBody {
    limit: Option<usize>,
    registry_url: Option<String>,
}

async fn sync_mcp_catalog(
    State(state): State<AppState>,
    body: Option<Json<SyncCatalogBody>>,
) -> ApiResult<Json<Value>> {
    let parsed = body.map(|b| b.0).unwrap_or_default();
    let limit = parsed.limit.unwrap_or(state.mcp_sync_limit);
    let report = match parsed.registry_url.as_deref().filter(|u| !u.trim().is_empty()) {
        Some(url) => state.mcp.catalog().sync_from_url(url, limit).await?,
        None => state.mcp.catalog().sync_from_registry(limit).await?,
    };
    Ok(Json(serde_json::to_value(report).unwrap_or_default()))
}

#[derive(Deserialize)]
struct PinMcpBody {
    pinned: bool,
}

async fn pin_mcp_path(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<PinMcpBody>,
) -> ApiResult<Json<Value>> {
    let entry = state.mcp.catalog().set_pinned(&id, body.pinned)?;
    Ok(Json(serde_json::to_value(entry).unwrap_or_default()))
}

async fn register_custom_mcp(
    State(state): State<AppState>,
    Json(spec): Json<CustomMcpSpec>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let entry = state.mcp.catalog().register_custom(spec)?;
    Ok((
        StatusCode::CREATED,
        Json(serde_json::to_value(entry).unwrap_or_default()),
    ))
}

async fn list_active_mcps(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let active = state.mcp.list_active().await;
    let tools = state.mcp.active_tools().await;
    Ok(Json(json!({
        "active_count": active.len(),
        "active_tool_count": tools.len(),
        "bwrap_available": state.mcp.bwrap_available(),
        "servers": active,
        "tools": tools,
    })))
}

#[derive(Deserialize)]
struct TogglePathBody {
    enabled: bool,
    #[serde(default)]
    env: Option<HashMap<String, String>>,
    #[serde(default)]
    args: Option<Vec<String>>,
    #[serde(default)]
    allow_network: Option<bool>,
}

async fn toggle_mcp_path(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<TogglePathBody>,
) -> ApiResult<Json<Value>> {
    if body.env.is_some() || body.args.is_some() || body.allow_network.is_some() {
        state
            .mcp
            .catalog()
            .update_config(&id, body.env, body.args, body.allow_network)?;
    }
    let result = state.mcp.toggle(&id, body.enabled).await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

#[derive(Deserialize)]
struct ToggleFullBody {
    id: String,
    enabled: bool,
    #[serde(default)]
    env: Option<HashMap<String, String>>,
    #[serde(default)]
    args: Option<Vec<String>>,
    #[serde(default)]
    allow_network: Option<bool>,
}

async fn toggle_mcp_body(
    State(state): State<AppState>,
    Json(body): Json<ToggleFullBody>,
) -> ApiResult<Json<Value>> {
    if body.env.is_some() || body.args.is_some() || body.allow_network.is_some() {
        state
            .mcp
            .catalog()
            .update_config(&body.id, body.env, body.args, body.allow_network)?;
    }
    let result = state.mcp.toggle(&body.id, body.enabled).await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

#[derive(Deserialize)]
struct UpdateMcpConfigBody {
    #[serde(default)]
    env: Option<HashMap<String, String>>,
    #[serde(default)]
    args: Option<Vec<String>>,
    #[serde(default)]
    allow_network: Option<bool>,
}

async fn update_mcp_config(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<UpdateMcpConfigBody>,
) -> ApiResult<Json<Value>> {
    let entry = state
        .mcp
        .catalog()
        .update_config(&id, body.env, body.args, body.allow_network)?;
    Ok(Json(serde_json::to_value(entry).unwrap_or_default()))
}

#[derive(Deserialize)]
struct VerifyMcpTokenBody {
    token: String,
    #[serde(default)]
    env_key: Option<String>,
}

async fn verify_mcp_token(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<VerifyMcpTokenBody>,
) -> ApiResult<Json<Value>> {
    let result = state
        .mcp
        .verify_and_save_token(&id, body.env_key.as_deref(), &body.token)
        .await?;
    // Sync known vault keys so self-dev / search / telegram share the verified secret seamlessly.
    let vault_key = match id.to_lowercase().as_str() {
        "github" => Some("GITHUB_TOKEN"),
        "telegram" => Some("TELEGRAM_BOT_TOKEN"),
        "brave-search" => Some("BRAVE_API_KEY"),
        "tavily" => Some("TAVILY_API_KEY"),
        _ => None,
    };
    if let Some(vk) = vault_key {
        let mut map = HashMap::new();
        map.insert(vk.to_string(), body.token.trim().to_string());
        let _ = state.secrets.update_keys(&map);
    }
    Ok(Json(result))
}

#[derive(Deserialize)]
struct CallMcpBody {
    tool_name: String,
    #[serde(default)]
    arguments: Value,
}

async fn call_mcp_tool(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<CallMcpBody>,
) -> ApiResult<Json<DirectToolResponse>> {
    let call = ToolCall::McpCall {
        server_id: id,
        tool_name: body.tool_name,
        arguments: body.arguments,
    };
    let output = state
        .engine
        .execute_tool_direct(&call, &ApprovalPolicy::PersistAndPause)
        .await?;
    Ok(Json(DirectToolResponse {
        status: "completed",
        output,
    }))
}

// =============================================================================
// Lightweight Bilingual Voice Endpoints (TTS + STT)
// =============================================================================

async fn voice_status(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.voice.status()).unwrap_or_default())
}

#[derive(Deserialize)]
struct TtsHttpBody {
    text: String,
    #[serde(default)]
    voice: Option<String>,
    #[serde(default = "default_tts_rate")]
    rate: String,
    #[serde(default = "default_tts_pitch")]
    pitch: String,
    #[serde(default)]
    return_base64: bool,
}

fn default_tts_rate() -> String {
    "+0%".to_string()
}

fn default_tts_pitch() -> String {
    "+0Hz".to_string()
}

async fn voice_tts(
    State(state): State<AppState>,
    Json(body): Json<TtsHttpBody>,
) -> ApiResult<Response> {
    let effective_voice = match body.voice.as_deref().map(str::trim).filter(|v| !v.is_empty()) {
        Some(v) if !v.eq_ignore_ascii_case("auto") => Some(v.to_string()),
        _ => {
            let ui_voice = state.app_control.ui_config().default_voice;
            if ui_voice.trim().is_empty() {
                None
            } else {
                Some(ui_voice)
            }
        }
    };
    let res = state
        .voice
        .synthesize(&TtsRequest {
            text: body.text,
            voice: effective_voice,
            rate: body.rate,
            pitch: body.pitch,
        })
        .await?;

    if body.return_base64 {
        let b64 = base64::engine::general_purpose::STANDARD.encode(&res.audio_bytes);
        return Ok(Json(json!({
            "provider": res.provider,
            "voice": res.voice,
            "content_type": res.content_type,
            "fallback_used": res.fallback_used,
            "bytes": res.audio_bytes.len(),
            "audio_base64": b64,
        }))
        .into_response());
    }

    let mut headers = HeaderMap::new();
    if let Ok(ct) = HeaderValue::from_str(&res.content_type) {
        headers.insert(header::CONTENT_TYPE, ct);
    }
    if let Ok(pv) = HeaderValue::from_str(&res.provider.to_string()) {
        headers.insert(HeaderName::from_static("x-pezo-voice-provider"), pv);
    }
    if let Ok(vn) = HeaderValue::from_str(&res.voice) {
        headers.insert(HeaderName::from_static("x-pezo-voice-name"), vn);
    }
    headers.insert(
        HeaderName::from_static("x-pezo-fallback-used"),
        HeaderValue::from_static(if res.fallback_used { "true" } else { "false" }),
    );

    Ok((StatusCode::OK, headers, res.audio_bytes).into_response())
}

#[derive(Deserialize)]
struct SttJsonBody {
    audio_base64: String,
    #[serde(default = "default_audio_mime")]
    mime_type: String,
    #[serde(default = "default_audio_filename")]
    filename: String,
    #[serde(default)]
    language_hint: Option<String>,
}

fn default_audio_mime() -> String {
    "audio/wav".to_string()
}

fn default_audio_filename() -> String {
    "recording.wav".to_string()
}

async fn voice_stt(
    State(state): State<AppState>,
    headers: HeaderMap,
    request: axum::extract::Request,
) -> ApiResult<Json<Value>> {
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_lowercase();

    let stt_req = if ct.starts_with("multipart/form-data") {
        let mut multipart =
            <Multipart as axum::extract::FromRequest<AppState>>::from_request(request, &state)
                .await
                .map_err(|e| {
                    ApiError(PezoError::Voice(format!("invalid multipart request: {e}")))
                })?;

        let mut audio_bytes: Option<Vec<u8>> = None;
        let mut mime_type = "audio/webm".to_string();
        let mut filename = "recording.webm".to_string();
        let mut language_hint: Option<String> = None;

        while let Some(field) = multipart
            .next_field()
            .await
            .map_err(|e| ApiError(PezoError::Voice(format!("multipart read error: {e}"))))?
        {
            let name = field.name().unwrap_or("").to_string();
            if name == "audio" || name == "file" {
                if let Some(f) = field.file_name() {
                    filename = f.to_string();
                }
                if let Some(m) = field.content_type() {
                    mime_type = m.to_string();
                }
                let data = field
                    .bytes()
                    .await
                    .map_err(|e| ApiError(PezoError::Voice(format!("audio bytes read error: {e}"))))?;
                audio_bytes = Some(data.to_vec());
            } else if name == "language_hint" || name == "language" {
                if let Ok(text) = field.text().await {
                    if !text.trim().is_empty() {
                        language_hint = Some(text);
                    }
                }
            }
        }

        let bytes = audio_bytes.ok_or_else(|| {
            ApiError(PezoError::Config(
                "multipart STT upload requires an 'audio' or 'file' field".into(),
            ))
        })?;
        SttRequest {
            audio_bytes: bytes,
            mime_type,
            filename,
            language_hint,
        }
    } else {
        let Json(body) =
            <Json<SttJsonBody> as axum::extract::FromRequest<AppState>>::from_request(
                request, &state,
            )
            .await
            .map_err(|e| ApiError(PezoError::Config(format!("invalid JSON STT body: {e}"))))?;
        let audio_bytes = base64::engine::general_purpose::STANDARD
            .decode(body.audio_base64.trim())
            .map_err(|e| ApiError(PezoError::Config(format!("invalid audio_base64: {e}"))))?;
        SttRequest {
            audio_bytes,
            mime_type: body.mime_type,
            filename: body.filename,
            language_hint: body.language_hint,
        }
    };

    let result = state.voice.transcribe(&stt_req).await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

// =============================================================================
// Obscura / HTML-to-Markdown Web Fetcher & Telegram Bot Endpoints
// =============================================================================

async fn web_status(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.web.status()).unwrap_or_default())
}

async fn web_fetch(
    State(state): State<AppState>,
    Json(body): Json<WebFetchRequest>,
) -> ApiResult<Json<Value>> {
    let result = state.web.fetch(&body).await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

async fn web_search(
    State(state): State<AppState>,
    Json(body): Json<WebSearchRequest>,
) -> ApiResult<Json<Value>> {
    let result = state.web.search(&body, Some(state.browser.as_ref())).await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

async fn telegram_status(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.telegram.status()).unwrap_or_default())
}

#[derive(Deserialize)]
struct TelegramNotifyBody {
    message: String,
}

async fn telegram_notify(
    State(state): State<AppState>,
    Json(body): Json<TelegramNotifyBody>,
) -> ApiResult<Json<Value>> {
    let res = state.telegram.send_message(&body.message, None).await?;
    Ok(Json(serde_json::to_value(res).unwrap_or_default()))
}

#[derive(Deserialize, Default)]
struct TelegramPollBody {
    offset: Option<i64>,
    #[serde(default)]
    timeout_secs: u64,
}

async fn telegram_poll(
    State(state): State<AppState>,
    body: Option<Json<TelegramPollBody>>,
) -> ApiResult<Json<Value>> {
    let p = body.map(|b| b.0).unwrap_or_default();
    let res = state
        .telegram
        .poll_updates(&state.engine, p.offset, p.timeout_secs)
        .await?;
    Ok(Json(serde_json::to_value(res).unwrap_or_default()))
}

// =============================================================================
// v0.3 Secure API Keys Vault & Portable State/Brain Sync Endpoints
// =============================================================================

async fn get_keys_status(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.secrets.status()).unwrap_or_default())
}

#[derive(Deserialize)]
struct UpdateKeysBody {
    keys: HashMap<String, String>,
}

async fn update_keys_vault(
    State(state): State<AppState>,
    Json(body): Json<UpdateKeysBody>,
) -> ApiResult<Json<Value>> {
    let status = state.secrets.update_keys(&body.keys)?;
    state.engine.llm().on_keys_updated(&body.keys);
    Ok(Json(json!({
        "saved": true,
        "status": status,
    })))
}

fn mask_key_preview(raw: &str) -> String {
    let t = raw.trim();
    if t.is_empty() {
        return String::new();
    }
    if t.len() <= 8 {
        return "••••".to_string();
    }
    format!("{}••••{}", &t[..4], &t[t.len() - 4..])
}

async fn list_custom_providers(State(state): State<AppState>) -> Json<Value> {
    let items: Vec<Value> = state
        .app_control
        .model_registry()
        .custom_providers
        .into_iter()
        .map(|cp| {
            let has_key = !cp.api_key.trim().is_empty();
            let preview = mask_key_preview(&cp.api_key);
            json!({
                "id": cp.id,
                "label": cp.label,
                "base_url": cp.base_url,
                "has_api_key": has_key,
                "api_key_preview": preview,
                "model_ids": cp.model_ids,
                "enabled": cp.enabled,
            })
        })
        .collect();
    Json(json!({ "providers": items }))
}

#[derive(Deserialize)]
struct UpsertCustomProviderBody {
    #[serde(default)]
    id: String,
    label: String,
    base_url: String,
    #[serde(default)]
    api_key: String,
    #[serde(default)]
    model_ids: Vec<String>,
    #[serde(default = "default_true_api")]
    enabled: bool,
}

fn default_true_api() -> bool {
    true
}

fn slugify_provider_id(raw: &str) -> String {
    let mut out = String::new();
    let mut prev_dash = false;
    for c in raw.trim().to_lowercase().chars() {
        if c.is_ascii_alphanumeric() {
            out.push(c);
            prev_dash = false;
        } else if !prev_dash && !out.is_empty() {
            out.push('-');
            prev_dash = true;
        }
    }
    let trimmed = out.trim_matches('-').to_string();
    if trimmed.is_empty() {
        format!("custom-{}", uuid::Uuid::new_v4().simple())
    } else {
        trimmed
    }
}

async fn upsert_custom_provider(
    State(state): State<AppState>,
    Json(body): Json<UpsertCustomProviderBody>,
) -> ApiResult<Json<Value>> {
    let label = body.label.trim().to_string();
    let base_url = body.base_url.trim().trim_end_matches('/').to_string();
    if label.is_empty() || base_url.is_empty() {
        return Err(ApiError(PezoError::Config(
            "اسم المزود ورابط Base URL مطلوبان".into(),
        )));
    }
    let id = if body.id.trim().is_empty() {
        slugify_provider_id(&label)
    } else {
        slugify_provider_id(&body.id)
    };
    let existing_key = state
        .app_control
        .model_registry()
        .custom_providers
        .into_iter()
        .find(|p| p.id == id)
        .map(|p| p.api_key)
        .unwrap_or_default();
    let effective_key = if body.api_key.trim().is_empty() {
        existing_key
    } else {
        body.api_key.trim().to_string()
    };
    let model_ids: Vec<String> = body
        .model_ids
        .into_iter()
        .map(|m| m.trim().to_string())
        .filter(|m| !m.is_empty())
        .collect();
    let cp = CustomProviderConfig {
        id: id.clone(),
        label,
        base_url,
        api_key: effective_key,
        model_ids,
        enabled: body.enabled,
    };
    let has_api_key = !cp.api_key.is_empty();
    let api_key_preview = mask_key_preview(&cp.api_key);
    let _ = state
        .app_control
        .manage_models("add_custom_provider", &[], None, Some(cp.clone()))?;
    Ok(Json(json!({
        "saved": true,
        "provider": {
            "id": cp.id,
            "label": cp.label,
            "base_url": cp.base_url,
            "has_api_key": has_api_key,
            "api_key_preview": api_key_preview,
            "model_ids": cp.model_ids,
            "enabled": cp.enabled,
        }
    })))
}

async fn delete_custom_provider(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let _ = state
        .app_control
        .manage_models("remove_custom_provider", &[], Some(&id), None)?;
    Ok(Json(json!({ "deleted": true, "id": id })))
}

#[derive(Deserialize)]
struct TestCustomProviderBody {
    base_url: String,
    #[serde(default)]
    api_key: String,
    #[serde(default)]
    model_id: Option<String>,
}

async fn test_custom_provider(Json(body): Json<TestCustomProviderBody>) -> Json<Value> {
    let start = std::time::Instant::now();
    let base = body.base_url.trim().trim_end_matches('/');
    if base.is_empty() || (!base.starts_with("http://") && !base.starts_with("https://")) {
        return Json(json!({
            "ok": false,
            "latency_ms": 0,
            "message": "رابط Base URL غير صالح (يجب أن يبدأ بـ http:// أو https://)",
            "discovered_models": []
        }));
    }
    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(12))
        .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
        .build()
        .unwrap_or_else(|_| reqwest::Client::new());

    let mut models_req = client.get(format!("{base}/models"));
    if !body.api_key.trim().is_empty() {
        models_req = models_req.bearer_auth(body.api_key.trim());
    }
    if let Ok(resp) = models_req.send().await {
        let latency_ms = start.elapsed().as_millis() as u64;
        let status = resp.status();
        if status.is_success() {
            let val: Value = resp.json().await.unwrap_or(Value::Null);
            let discovered: Vec<String> = val["data"]
                .as_array()
                .or_else(|| val["models"].as_array())
                .map(|arr| {
                    arr.iter()
                        .filter_map(|item| {
                            item["id"]
                                .as_str()
                                .or_else(|| item["name"].as_str())
                                .map(str::trim)
                                .filter(|s| !s.is_empty())
                                .map(str::to_string)
                        })
                        .take(12)
                        .collect()
                })
                .unwrap_or_default();
            return Json(json!({
                "ok": true,
                "latency_ms": latency_ms,
                "message": format!("تم الاتصال بنجاح ({latency_ms}ms) — تم اكتشاف {} موديل", discovered.len()),
                "discovered_models": discovered
            }));
        }
        if status != StatusCode::NOT_FOUND && status != StatusCode::METHOD_NOT_ALLOWED {
            return Json(json!({
                "ok": false,
                "latency_ms": latency_ms,
                "message": format!("رفض الخادم الاتصال (HTTP {status})"),
                "discovered_models": []
            }));
        }
    }

    if let Some(mid) = body.model_id.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        let mut chat_req = client.post(format!("{base}/chat/completions")).json(&json!({
            "model": mid,
            "messages": [{ "role": "user", "content": "hi" }],
            "max_tokens": 4
        }));
        if !body.api_key.trim().is_empty() {
            chat_req = chat_req.bearer_auth(body.api_key.trim());
        }
        match chat_req.send().await {
            Ok(resp) => {
                let latency_ms = start.elapsed().as_millis() as u64;
                if resp.status().is_success() {
                    return Json(json!({
                        "ok": true,
                        "latency_ms": latency_ms,
                        "message": format!("تم التحقق من الموديل '{mid}' ({latency_ms}ms)"),
                        "discovered_models": [mid]
                    }));
                }
                return Json(json!({
                    "ok": false,
                    "latency_ms": latency_ms,
                    "message": format!("فشل اختبار الموديل (HTTP {})", resp.status()),
                    "discovered_models": []
                }));
            }
            Err(e) => {
                return Json(json!({
                    "ok": false,
                    "latency_ms": start.elapsed().as_millis() as u64,
                    "message": format!("خطأ شبكة: {e}"),
                    "discovered_models": []
                }));
            }
        }
    }

    Json(json!({
        "ok": false,
        "latency_ms": start.elapsed().as_millis() as u64,
        "message": "تعذر الاتصال بـ /models — جرّب إضافة Model ID واحد للاختبار المباشر",
        "discovered_models": []
    }))
}

async fn sync_status(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let _ = state.engine.brain().checkpoint_wal();
    let portable = state.engine.state_store().load()?;
    let (brain_bytes, brain_sha256) = if state.db_path.is_file() {
        let bytes = std::fs::read(&state.db_path)?;
        (bytes.len(), Some(sha256_hex(&bytes)))
    } else {
        (0, None)
    };
    let stats = state.engine.brain().stats()?;

    Ok(Json(json!({
        "brain_path": state.db_path,
        "brain_bytes": brain_bytes,
        "brain_sha256": brain_sha256,
        "brain_stats": stats,
        "state": portable,
    })))
}

async fn export_sync_bundle(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    state.engine.brain().checkpoint_wal()?;
    let portable = state.engine.state_store().load()?;
    let db_bytes = if state.db_path.is_file() {
        std::fs::read(&state.db_path)?
    } else {
        Vec::new()
    };
    let sha = sha256_hex(&db_bytes);
    let b64 = base64::engine::general_purpose::STANDARD.encode(&db_bytes);

    Ok(Json(json!({
        "schema_version": 1,
        "brain_bytes": db_bytes.len(),
        "brain_sha256": sha,
        "brain_db_base64": b64,
        "state": portable,
    })))
}

#[derive(Deserialize)]
struct ImportSyncBundleBody {
    state: Option<PortableState>,
    brain_db_base64: Option<String>,
    expected_sha256: Option<String>,
}

async fn import_sync_bundle(
    State(state): State<AppState>,
    Json(body): Json<ImportSyncBundleBody>,
) -> ApiResult<Json<Value>> {
    let mut restored_state = false;
    let mut restored_brain_bytes = 0usize;

    if let Some(ref portable) = body.state {
        state.engine.state_store().save(portable)?;
        restored_state = true;
    }

    if let Some(ref b64) = body.brain_db_base64 {
        let bytes = base64::engine::general_purpose::STANDARD
            .decode(b64.trim())
            .map_err(|e| ApiError(PezoError::Config(format!("invalid brain_db_base64: {e}"))))?;
        if let Some(ref expected) = body.expected_sha256 {
            let actual = sha256_hex(&bytes);
            if actual != expected.to_lowercase() {
                return Err(ApiError(PezoError::Config(format!(
                    "brain_sha256 mismatch: expected {expected}, got {actual}"
                ))));
            }
        }
        // Save verified backup snapshot alongside pezo_brain.db without corrupting an open WAL.
        let snapshot_path = state.db_path.with_extension("db.synced");
        std::fs::write(&snapshot_path, &bytes)?;
        restored_brain_bytes = bytes.len();
    }

    Ok(Json(json!({
        "restored_state": restored_state,
        "synced_brain_bytes": restored_brain_bytes,
    })))
}

#[derive(Deserialize)]
struct ChatRequestBody {
    #[serde(default)]
    message: String,
    #[serde(default)]
    provider: Option<String>,
    #[serde(default)]
    model: Option<String>,
    #[serde(default)]
    thinking: Option<String>,
    #[serde(default)]
    session_id: Option<String>,
    #[serde(default)]
    mode: Option<String>,
    #[serde(default)]
    attachments: Vec<ChatAttachment>,
    #[serde(default)]
    turn_id: Option<String>,
}

async fn chat_message(
    State(state): State<AppState>,
    Json(body): Json<ChatRequestBody>,
) -> ApiResult<Json<Value>> {
    let provider = body
        .provider
        .as_deref()
        .filter(|p| !p.eq_ignore_ascii_case("auto"))
        .and_then(ProviderKind::from_str_opt);
    let thinking_raw = body.thinking.as_deref().unwrap_or("off").trim().to_lowercase();
    let thinking_auto = thinking_raw == "auto";
    let thinking = if thinking_auto {
        ThinkingEffort::Medium
    } else {
        ThinkingEffort::from_str_lossy(&thinking_raw)
    };

    let reply = state
        .engine
        .chat_with_options(
            &body.message,
            &LlmOverride {
                provider,
                model: body.model.filter(|m| !m.trim().is_empty() && !m.eq_ignore_ascii_case("auto")),
                thinking,
            },
            &ChatOptions {
                session_id: body.session_id,
                mode: body.mode.unwrap_or_else(|| "chat".into()),
                thinking_auto,
                attachments: body.attachments,
                turn_id: body.turn_id,
            },
        )
        .await?;
    Ok(Json(serde_json::to_value(reply).unwrap_or_default()))
}

async fn list_models(State(state): State<AppState>) -> Json<Value> {
    let mut presets = state.app_control.apply_to_presets(curated_model_presets());
    for cli_m in state.cli_bridge.active_cli_models() {
        if !presets.iter().any(|p| p.id.eq_ignore_ascii_case(&cli_m.id)) {
            presets.push(ModelPreset {
                id: cli_m.id,
                label: cli_m.label,
                provider: cli_m.provider,
                supports_thinking: true,
                badge: cli_m.badge,
            });
        }
    }
    Json(json!({
        "presets": presets,
        "providers": state.engine.llm().provider_statuses(),
        "thinking_levels": ["auto", "off", "low", "medium", "high"],
        "registry": state.app_control.model_registry(),
    }))
}

async fn pulse_live_models(State(state): State<AppState>) -> Json<Value> {
    let mut report = state.engine.llm().pulse_models().await;
    let mut models = state.app_control.apply_to_pulse_models(report.models);
    for cp in state.app_control.model_registry().custom_providers {
        if !cp.enabled {
            continue;
        }
        for mid in cp.model_ids {
            let trimmed = mid.trim();
            if trimmed.is_empty() || models.iter().any(|m| m.id.eq_ignore_ascii_case(trimmed)) {
                continue;
            }
            let pretty = trimmed.rsplit('/').next().unwrap_or(trimmed).to_string();
            let (levels, vision, pdf, _) = crate::llm::infer_model_capabilities(ProviderKind::Custom, trimmed);
            models.push(PulseModelEntry {
                id: trimmed.to_string(),
                label: format!("{pretty} ({})", cp.label),
                provider: ProviderKind::Custom,
                provider_label: cp.label.clone(),
                latency_ms: 0,
                live: true,
                supports_vision: vision,
                supports_pdf: pdf,
                thinking_levels: if levels.len() > 1 {
                    levels
                } else {
                    vec!["off".into(), "medium".into(), "high".into()]
                },
                badge: if vision { "Custom • Vision".into() } else { "Custom".into() },
            });
        }
    }
    for cli_m in state.cli_bridge.active_cli_models() {
        if !models.iter().any(|m| m.id.eq_ignore_ascii_case(&cli_m.id)) {
            models.push(cli_m);
        }
    }
    report.total_models = models.len();
    report.models = models;
    Json(serde_json::to_value(report).unwrap_or_default())
}

#[derive(Deserialize, Default)]
struct SessionsQuery {
    #[serde(default)]
    archived: bool,
    q: Option<String>,
    #[serde(default = "default_sessions_limit")]
    limit: usize,
}

fn default_sessions_limit() -> usize {
    50
}

async fn list_chat_sessions(
    State(state): State<AppState>,
    Query(q): Query<SessionsQuery>,
) -> ApiResult<Json<Value>> {
    let sessions = state
        .engine
        .brain()
        .list_sessions(q.archived, q.q.as_deref(), q.limit.clamp(1, 200))?;
    Ok(Json(json!({ "sessions": sessions })))
}

#[derive(Deserialize)]
struct CreateSessionBody {
    #[serde(default)]
    title: String,
    #[serde(default = "default_mode")]
    mode: String,
}

fn default_mode() -> String {
    "chat".into()
}

async fn create_chat_session(
    State(state): State<AppState>,
    Json(body): Json<CreateSessionBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let session = state.engine.brain().create_session(&body.title, &body.mode)?;
    Ok((StatusCode::CREATED, Json(serde_json::to_value(session).unwrap_or_default())))
}

#[derive(Deserialize)]
struct UpdateSessionBody {
    title: Option<String>,
    mode: Option<String>,
    pinned: Option<bool>,
    archived: Option<bool>,
}

async fn update_chat_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<UpdateSessionBody>,
) -> ApiResult<Json<Value>> {
    let session = state.engine.brain().update_session(
        &id,
        body.title.as_deref(),
        body.mode.as_deref(),
        body.pinned,
        body.archived,
    )?;
    Ok(Json(serde_json::to_value(session).unwrap_or_default()))
}

async fn delete_chat_session(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.engine.brain().delete_session(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

async fn get_session_messages(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let messages = state.engine.brain().list_chat_messages(&id, 200)?;
    Ok(Json(json!({ "session_id": id, "messages": messages })))
}

async fn get_memory_graph(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let graph = state.engine.brain().export_neural_graph(60)?;
    Ok(Json(serde_json::to_value(graph).unwrap_or_default()))
}

#[derive(Deserialize)]
struct UpdateNodeBody {
    title: Option<String>,
    content: Option<String>,
    importance: Option<f64>,
}

async fn update_memory_node(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<UpdateNodeBody>,
) -> ApiResult<Json<Value>> {
    let node = state.engine.brain().update_node(
        &id,
        body.title.as_deref(),
        body.content.as_deref(),
        body.importance,
    )?;
    Ok(Json(serde_json::to_value(node).unwrap_or_default()))
}

async fn delete_memory_node(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.engine.brain().delete_node(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

async fn list_learning_rules(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let rules = state.engine.brain().list_learning_rules(false)?;
    Ok(Json(json!({ "rules": rules })))
}

#[derive(Deserialize)]
struct CreateRuleBody {
    title: String,
    rule_text: String,
    #[serde(default = "default_rule_source")]
    source: String,
    #[serde(default = "default_confidence")]
    confidence: f64,
}

fn default_rule_source() -> String {
    "manual".into()
}
fn default_confidence() -> f64 {
    0.95
}

async fn create_learning_rule(
    State(state): State<AppState>,
    Json(body): Json<CreateRuleBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let rule = state.engine.brain().add_learning_rule(
        &body.title,
        &body.rule_text,
        &body.source,
        body.confidence,
    )?;
    Ok((StatusCode::CREATED, Json(serde_json::to_value(rule).unwrap_or_default())))
}

#[derive(Deserialize)]
struct ToggleEnabledBody {
    enabled: bool,
}

async fn toggle_learning_rule(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<ToggleEnabledBody>,
) -> ApiResult<Json<Value>> {
    let ok = state.engine.brain().set_learning_rule_enabled(&id, body.enabled)?;
    Ok(Json(json!({ "updated": ok, "enabled": body.enabled })))
}

async fn delete_learning_rule(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.engine.brain().delete_learning_rule(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

async fn list_skills(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let skills = state.engine.brain().list_skills()?;
    Ok(Json(json!({ "skills": skills })))
}

#[derive(Deserialize)]
struct UpsertSkillBody {
    id: Option<String>,
    name: String,
    #[serde(default)]
    description: String,
    instructions: String,
    #[serde(default = "default_skill_cat")]
    category: String,
    #[serde(default = "default_skill_enabled")]
    enabled: bool,
}

fn default_skill_cat() -> String {
    "custom".into()
}
fn default_skill_enabled() -> bool {
    true
}

async fn upsert_skill(
    State(state): State<AppState>,
    Json(body): Json<UpsertSkillBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let skill = state.engine.brain().upsert_skill(
        body.id.as_deref(),
        &body.name,
        &body.description,
        &body.instructions,
        &body.category,
        body.enabled,
    )?;
    Ok((StatusCode::CREATED, Json(serde_json::to_value(skill).unwrap_or_default())))
}

async fn toggle_skill(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<ToggleEnabledBody>,
) -> ApiResult<Json<Value>> {
    let ok = state.engine.brain().set_skill_enabled(&id, body.enabled)?;
    Ok(Json(json!({ "updated": ok, "enabled": body.enabled })))
}

async fn delete_skill(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.engine.brain().delete_skill(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

#[derive(Deserialize)]
struct TestKeyBody {
    provider: String,
    #[serde(default)]
    api_key: Option<String>,
}

async fn test_key_connection(
    State(state): State<AppState>,
    Json(body): Json<TestKeyBody>,
) -> Json<Value> {
    let p = body.provider.trim().to_lowercase();
    let res = if p == "telegram" {
        state
            .telegram
            .test_connection(body.api_key.as_deref())
            .await
    } else if p == "github" {
        test_github_token(body.api_key.as_deref()).await
    } else if let Some(kind) = ProviderKind::from_str_opt(&p) {
        state
            .engine
            .llm()
            .test_provider(kind, body.api_key.as_deref())
            .await
    } else {
        crate::llm::ProviderTestResult {
            ok: false,
            provider: p,
            latency_ms: 0,
            message: "Unknown provider (expected openrouter, openai, anthropic, gemini, nvidia_nim, groq, xai, custom, github, or telegram)".into(),
        }
    };
    Json(serde_json::to_value(res).unwrap_or_default())
}

async fn test_github_token(key_override: Option<&str>) -> crate::llm::ProviderTestResult {
    let start = std::time::Instant::now();
    let token = key_override
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
        .or_else(|| {
            std::env::var("GITHUB_TOKEN")
                .ok()
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
        });
    let Some(tok) = token else {
        return crate::llm::ProviderTestResult {
            ok: false,
            provider: "github".into(),
            latency_ms: 0,
            message: "Missing GITHUB_TOKEN".into(),
        };
    };

    let client = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(12))
        .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
        .build()
        .unwrap_or_else(|_| reqwest::Client::new());

    match client
        .get("https://api.github.com/user")
        .bearer_auth(&tok)
        .header("Accept", "application/vnd.github+json")
        .send()
        .await
    {
        Ok(resp) => {
            let latency_ms = start.elapsed().as_millis() as u64;
            let status = resp.status();
            if status.is_success() {
                let parsed: Value = resp.json().await.unwrap_or(Value::Null);
                let login = parsed["login"].as_str().unwrap_or("user");
                crate::llm::ProviderTestResult {
                    ok: true,
                    provider: "github".into(),
                    latency_ms,
                    message: format!("GitHub connected (@{login})"),
                }
            } else {
                crate::llm::ProviderTestResult {
                    ok: false,
                    provider: "github".into(),
                    latency_ms,
                    message: format!("GitHub HTTP {status}"),
                }
            }
        }
        Err(e) => crate::llm::ProviderTestResult {
            ok: false,
            provider: "github".into(),
            latency_ms: start.elapsed().as_millis() as u64,
            message: format!("Network error: {e}"),
        },
    }
}

async fn get_loop_status(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let status = state.engine.loop_status().await?;
    Ok(Json(status))
}

// =============================================================================
// v0.7 Open Self-Understanding, Self-Modification & GitHub PR Handlers
// =============================================================================

async fn self_status(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.self_dev.status()).unwrap_or_default())
}

#[derive(Deserialize, Default)]
struct SelfFilesQuery {
    q: Option<String>,
}

async fn self_files(
    State(state): State<AppState>,
    Query(q): Query<SelfFilesQuery>,
) -> Json<Value> {
    let files = state.self_dev.index_source_files(q.q.as_deref());
    Json(json!({
        "source_available": state.self_dev.source_available(),
        "total": files.len(),
        "files": files,
    }))
}

#[derive(Deserialize)]
struct SelfReadFileQuery {
    path: String,
    start_line: Option<usize>,
    end_line: Option<usize>,
}

async fn self_read_file(
    State(state): State<AppState>,
    Query(q): Query<SelfReadFileQuery>,
) -> ApiResult<Json<Value>> {
    let data = state
        .self_dev
        .read_source_file(&q.path, q.start_line, q.end_line)?;
    Ok(Json(data))
}

async fn self_diff(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let diffs = state.self_dev.diff_modified_files()?;
    Ok(Json(json!({
        "modified_count": diffs.len(),
        "diffs": diffs,
    })))
}

#[derive(Deserialize, Default)]
struct SelfRollbackBody {
    path: Option<String>,
}

async fn self_rollback(
    State(state): State<AppState>,
    body: Option<Json<SelfRollbackBody>>,
) -> ApiResult<Json<Value>> {
    let path = body.and_then(|b| b.0.path);
    let data = state.self_dev.rollback(path.as_deref())?;
    Ok(Json(data))
}

#[derive(Deserialize)]
struct SelfPublishBody {
    #[serde(default = "default_branch_slug")]
    branch_slug: String,
    #[serde(default = "default_commit_msg")]
    commit_message: String,
    #[serde(default)]
    pr_title: Option<String>,
    #[serde(default)]
    pr_body: Option<String>,
    #[serde(default)]
    trigger_apk_build: bool,
}

fn default_branch_slug() -> String {
    "self-upgrade".into()
}

fn default_commit_msg() -> String {
    "feat(self): autonomous Pezo self-upgrade".into()
}

async fn self_publish(
    State(state): State<AppState>,
    Json(body): Json<SelfPublishBody>,
) -> ApiResult<Json<Value>> {
    let data = state
        .self_dev
        .publish_to_github(
            &body.branch_slug,
            &body.commit_message,
            body.pr_title.as_deref(),
            body.pr_body.as_deref(),
            body.trigger_apk_build,
        )
        .await?;
    Ok(Json(data))
}

#[derive(Deserialize, Default)]
struct SelfConfigPatchBody {
    autonomy_enabled: Option<bool>,
    allow_shell_dev_commands: Option<bool>,
    github_repo: Option<String>,
    custom_instructions: Option<String>,
}

async fn self_update_config(
    State(state): State<AppState>,
    Json(body): Json<SelfConfigPatchBody>,
) -> ApiResult<Json<Value>> {
    let cfg = state.self_dev.update_config(
        body.autonomy_enabled,
        body.allow_shell_dev_commands,
        body.github_repo.as_deref(),
        body.custom_instructions.as_deref(),
        None,
    )?;
    Ok(Json(serde_json::to_value(cfg).unwrap_or_default()))
}

// =============================================================================
// Milestone A: Layer-1 Live In-App Control & STM→LTM Dual Memory Handlers
// =============================================================================

#[derive(Deserialize)]
struct ManageModelsBody {
    action: String,
    #[serde(default)]
    model_ids: Vec<String>,
    #[serde(default)]
    provider: Option<String>,
    #[serde(default)]
    custom_provider: Option<CustomProviderConfig>,
}

async fn app_manage_models(
    State(state): State<AppState>,
    Json(body): Json<ManageModelsBody>,
) -> ApiResult<Json<Value>> {
    let res = state.app_control.manage_models(
        &body.action,
        &body.model_ids,
        body.provider.as_deref(),
        body.custom_provider,
    )?;
    Ok(Json(res))
}

async fn app_get_ui_config(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.app_control.ui_config()).unwrap_or_default())
}

async fn app_update_ui_config(
    State(state): State<AppState>,
    Json(patch): Json<UiConfigPatch>,
) -> ApiResult<Json<Value>> {
    let cfg = state.app_control.update_ui_config(patch)?;
    Ok(Json(serde_json::to_value(cfg).unwrap_or_default()))
}

#[derive(Deserialize, Default)]
struct AppGuideQuery {
    q: Option<String>,
}

async fn app_guide_handler(
    State(state): State<AppState>,
    Query(q): Query<AppGuideQuery>,
) -> Json<Value> {
    let entries = state.app_control.app_guide(q.q.as_deref());
    Json(json!({ "total": entries.len(), "entries": entries }))
}

async fn app_navigate_handler(
    State(state): State<AppState>,
    Json(action): Json<UiNavigationAction>,
) -> Json<Value> {
    Json(state.app_control.queue_navigation(action))
}

#[derive(Deserialize, Default)]
struct StmListQuery {
    status: Option<String>,
    #[serde(default = "default_stm_limit")]
    limit: usize,
}
fn default_stm_limit() -> usize {
    60
}

async fn list_stm_handler(
    State(state): State<AppState>,
    Query(q): Query<StmListQuery>,
) -> ApiResult<Json<Value>> {
    let items = state
        .engine
        .brain()
        .list_stm_items(q.status.as_deref(), q.limit)?;
    let pending = state.engine.brain().pending_stm_count()?;
    let batches = state.engine.brain().list_consolidation_batches(10)?;
    Ok(Json(json!({
        "pending_count": pending,
        "capacity_threshold": state.app_control.stm_capacity_threshold(),
        "items": items,
        "batches": batches,
    })))
}

#[derive(Deserialize)]
struct AddStmBody {
    #[serde(default)]
    session_id: String,
    #[serde(default = "default_stm_mode")]
    mode: String,
    #[serde(default = "default_stm_kind")]
    kind: String,
    content: String,
    #[serde(default)]
    tags: Vec<String>,
    #[serde(default = "default_stm_imp")]
    importance: f64,
}
fn default_stm_mode() -> String {
    "learn".into()
}
fn default_stm_kind() -> String {
    "observation".into()
}
fn default_stm_imp() -> f64 {
    0.8
}

async fn add_stm_handler(
    State(state): State<AppState>,
    Json(body): Json<AddStmBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let item = state.engine.brain().add_stm_item(
        &body.session_id,
        &body.mode,
        &body.kind,
        &body.content,
        body.tags,
        body.importance,
    )?;
    let pending = state.engine.brain().pending_stm_count()?;
    let threshold = state.app_control.stm_capacity_threshold();
    let auto_report = if pending >= threshold {
        state.engine.brain().consolidate_stm("capacity_auto").ok()
    } else {
        None
    };
    Ok((
        StatusCode::CREATED,
        Json(json!({
            "item": item,
            "pending_count": state.engine.brain().pending_stm_count().unwrap_or(0),
            "auto_consolidation": auto_report,
        })),
    ))
}

async fn delete_stm_handler(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.engine.brain().delete_stm_item(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

#[derive(Deserialize, Default)]
struct ConsolidateBody {
    #[serde(default = "default_manual_trigger")]
    trigger: String,
}
fn default_manual_trigger() -> String {
    "manual".into()
}

async fn consolidate_stm_handler(
    State(state): State<AppState>,
    body: Option<Json<ConsolidateBody>>,
) -> ApiResult<Json<Value>> {
    let trig = body.map(|b| b.0.trigger).unwrap_or_else(default_manual_trigger);
    let report = state.engine.brain().consolidate_stm(&trig)?;
    Ok(Json(serde_json::to_value(report).unwrap_or_default()))
}

#[derive(Deserialize)]
struct UndoConsolidationBody {
    batch_id: String,
}

async fn undo_consolidation_handler(
    State(state): State<AppState>,
    Json(body): Json<UndoConsolidationBody>,
) -> ApiResult<Json<Value>> {
    let res = state.engine.brain().undo_consolidation(&body.batch_id)?;
    Ok(Json(serde_json::to_value(res).unwrap_or_default()))
}

#[derive(Deserialize, Default)]
struct IdleCheckBody {
    #[serde(default)]
    idle_seconds: u64,
    #[serde(default)]
    session_end: bool,
}

async fn idle_consolidate_stm_handler(
    State(state): State<AppState>,
    body: Option<Json<IdleCheckBody>>,
) -> ApiResult<Json<Value>> {
    let b = body.map(|j| j.0).unwrap_or_default();
    let pending = state.engine.brain().pending_stm_count()?;
    if pending >= 3 && (b.session_end || b.idle_seconds >= 300) {
        let report = state
            .engine
            .brain()
            .consolidate_stm(if b.session_end { "session_end" } else { "idle_5m" })?;
        Ok(Json(json!({ "triggered": true, "report": report })))
    } else {
        Ok(Json(json!({ "triggered": false, "pending_count": pending })))
    }
}

// =============================================================================
// Milestone B: Pure-Rust SSH, Terminal Exec & CLI-to-API Bridge Handlers
// =============================================================================

async fn list_ssh_servers(State(state): State<AppState>) -> Json<Value> {
    let servers = state.ssh.list_summaries();
    Json(json!({ "servers": servers }))
}

async fn upsert_ssh_server(
    State(state): State<AppState>,
    Json(profile): Json<SshServerProfile>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    let saved = state.ssh.upsert_profile(profile)?;
    Ok((StatusCode::CREATED, Json(serde_json::to_value(saved).unwrap_or_default())))
}

async fn delete_ssh_server(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.ssh.delete_profile(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

#[derive(Deserialize)]
struct SshExecBody {
    server_id: String,
    command: String,
    #[serde(default = "default_ssh_exec_timeout")]
    timeout_secs: u64,
}
fn default_ssh_exec_timeout() -> u64 {
    30
}

async fn exec_ssh_handler(
    State(state): State<AppState>,
    Json(body): Json<SshExecBody>,
) -> ApiResult<Json<Value>> {
    let res = state
        .ssh
        .exec_on_saved(&body.server_id, &body.command, body.timeout_secs, &crate::safety::SafetyGate::default())
        .await?;
    Ok(Json(serde_json::to_value(res).unwrap_or_default()))
}

#[derive(Deserialize)]
struct TerminalExecBody {
    #[serde(default = "default_term_target")]
    target: String, // "local" | "ssh" | "cli"
    command: String,
    #[serde(default)]
    server_id: Option<String>,
    #[serde(default)]
    cli_id: Option<String>,
}
fn default_term_target() -> String {
    "local".into()
}

async fn terminal_exec_handler(
    State(state): State<AppState>,
    Json(body): Json<TerminalExecBody>,
) -> ApiResult<Json<Value>> {
    match body.target.trim().to_lowercase().as_str() {
        "ssh" => {
            let sid = body.server_id.as_deref().ok_or_else(|| {
                PezoError::Tool("server_id is required when target='ssh'".into())
            })?;
            let res = state
                .ssh
                .exec_on_saved(sid, &body.command, 30, &crate::safety::SafetyGate::default())
                .await?;
            Ok(Json(serde_json::to_value(res).unwrap_or_default()))
        }
        "cli" => {
            let cid = body.cli_id.as_deref().unwrap_or("opencode");
            let call = ToolCall::CliBridgeExec {
                cli_id: cid.to_string(),
                prompt_or_command: body.command.clone(),
            };
            let out = state
                .engine
                .execute_tool_direct(&call, &ApprovalPolicy::PersistAndPause)
                .await?;
            Ok(Json(serde_json::to_value(out).unwrap_or_default()))
        }
        _ => {
            let call = ToolCall::RunShell {
                command: body.command.clone(),
            };
            let out = state
                .engine
                .execute_tool_direct(&call, &ApprovalPolicy::PersistAndPause)
                .await?;
            Ok(Json(serde_json::to_value(out).unwrap_or_default()))
        }
    }
}

async fn list_cli_tools(State(state): State<AppState>) -> Json<Value> {
    Json(json!({
        "tools": state.cli_bridge.list_tools(),
        "config": state.cli_bridge.config(),
        "active_count": state.cli_bridge.active_count(),
    }))
}

#[derive(Deserialize, Default)]
struct CliInstallBody {
    download_url: Option<String>,
    expected_sha256: Option<String>,
}

async fn install_cli_tool(
    State(state): State<AppState>,
    Path(id): Path<String>,
    body: Option<Json<CliInstallBody>>,
) -> ApiResult<Json<Value>> {
    let b = body.map(|j| j.0).unwrap_or_default();
    let res = state
        .cli_bridge
        .install_tool(&id, b.download_url.as_deref(), b.expected_sha256.as_deref())
        .await?;
    Ok(Json(res))
}

#[derive(Deserialize, Default)]
struct CliStartBody {
    api_base_url: Option<String>,
    remote_ssh_server_id: Option<String>,
}

async fn start_cli_tool(
    State(state): State<AppState>,
    Path(id): Path<String>,
    body: Option<Json<CliStartBody>>,
) -> ApiResult<Json<Value>> {
    let b = body.map(|j| j.0).unwrap_or_default();
    let res = state
        .cli_bridge
        .start_tool(&id, b.api_base_url.as_deref(), b.remote_ssh_server_id.as_deref())?;
    Ok(Json(res))
}

async fn stop_cli_tool(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let stopped = state.cli_bridge.stop_tool(&id)?;
    Ok(Json(json!({ "id": id, "stopped": stopped })))
}

async fn uninstall_cli_tool(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let removed = state.cli_bridge.uninstall_tool(&id)?;
    Ok(Json(json!({ "id": id, "uninstalled": removed })))
}

#[derive(Deserialize, Default)]
struct CliConfigBody {
    idle_timeout_secs: Option<u64>,
    max_active_cli: Option<usize>,
}

async fn update_cli_config(
    State(state): State<AppState>,
    Json(body): Json<CliConfigBody>,
) -> ApiResult<Json<Value>> {
    let cfg = state
        .cli_bridge
        .update_config(body.idle_timeout_secs, body.max_active_cli)?;
    Ok(Json(serde_json::to_value(cfg).unwrap_or_default()))
}

// =============================================================================
// Milestone C: Shared Interactive Browser Bridge Handlers
// =============================================================================

async fn browser_state_handler(State(state): State<AppState>) -> Json<Value> {
    Json(serde_json::to_value(state.browser.state()).unwrap_or_default())
}

async fn browser_command_handler(
    State(state): State<AppState>,
    Json(cmd): Json<BrowserCommand>,
) -> ApiResult<Json<Value>> {
    let res = state.browser.dispatch(cmd, 5_000).await?;
    Ok(Json(res))
}

async fn browser_poll_handler(State(state): State<AppState>) -> Json<Value> {
    let next = state.browser.poll_next();
    Json(json!({ "command": next }))
}

async fn browser_result_handler(
    State(state): State<AppState>,
    Json(res): Json<BrowserCommandResult>,
) -> Json<Value> {
    state.browser.submit_result(res);
    Json(json!({ "ok": true }))
}

async fn browser_take_control_handler(State(state): State<AppState>) -> Json<Value> {
    let st = state.browser.take_control();
    Json(serde_json::to_value(st).unwrap_or_default())
}

async fn browser_release_control_handler(State(state): State<AppState>) -> Json<Value> {
    state.browser.release_user_control();
    Json(serde_json::to_value(state.browser.state()).unwrap_or_default())
}

// =============================================================================
// Phase 3: Live Step Progress & Stop, Context Meter & Compress,
// Slash Commands, Scheduled Tasks & Local Secret-Free Backup
// =============================================================================

#[derive(Deserialize, Default)]
struct TurnLookupQuery {
    turn_id: Option<String>,
    session_id: Option<String>,
}

async fn chat_progress_handler(
    State(state): State<AppState>,
    Query(q): Query<TurnLookupQuery>,
) -> Json<Value> {
    match state
        .engine
        .turn_tracker()
        .snapshot(q.turn_id.as_deref(), q.session_id.as_deref())
    {
        Some(snap) => Json(serde_json::to_value(snap).unwrap_or_default()),
        None => Json(json!({
            "turn_id": q.turn_id.unwrap_or_default(),
            "session_id": q.session_id.unwrap_or_default(),
            "active": false,
            "cancelled": false,
            "current_step_label": "",
            "steps": []
        })),
    }
}

#[derive(Deserialize, Default)]
struct CancelChatBody {
    turn_id: Option<String>,
    session_id: Option<String>,
}

async fn chat_cancel_handler(
    State(state): State<AppState>,
    body: Option<Json<CancelChatBody>>,
) -> Json<Value> {
    let b = body.map(|j| j.0).unwrap_or_default();
    let cancelled = state
        .engine
        .turn_tracker()
        .cancel(b.turn_id.as_deref(), b.session_id.as_deref());
    Json(json!({
        "cancelled": cancelled,
        "turn_id": b.turn_id,
        "session_id": b.session_id,
    }))
}

#[derive(Deserialize, Default)]
struct ContextStatsQuery {
    max_tokens: Option<usize>,
}

async fn session_context_handler(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Query(q): Query<ContextStatsQuery>,
) -> ApiResult<Json<Value>> {
    let max_tokens = q
        .max_tokens
        .unwrap_or(crate::brain::DEFAULT_MAX_CONTEXT_TOKENS);
    let stats = state
        .engine
        .brain()
        .session_context_stats(&id, max_tokens)?;
    Ok(Json(serde_json::to_value(stats).unwrap_or_default()))
}

#[derive(Deserialize, Default)]
struct CompressSessionBody {
    #[serde(default = "default_keep_recent")]
    keep_recent: usize,
    provider: Option<String>,
    model: Option<String>,
}

fn default_keep_recent() -> usize {
    4
}

async fn compress_session_handler(
    State(state): State<AppState>,
    Path(id): Path<String>,
    body: Option<Json<CompressSessionBody>>,
) -> ApiResult<Json<Value>> {
    let b = body.map(|j| j.0).unwrap_or_default();
    let override_cfg = LlmOverride {
        provider: b.provider.as_deref().and_then(ProviderKind::from_str_opt),
        model: b.model.filter(|m| !m.trim().is_empty() && !m.eq_ignore_ascii_case("auto")),
        thinking: ThinkingEffort::Off,
    };
    let result = state
        .engine
        .compress_session_context(&id, b.keep_recent, &override_cfg)
        .await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

async fn list_slash_commands_handler(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let commands = state.engine.list_slash_commands()?;
    Ok(Json(json!({ "commands": commands })))
}

async fn list_scheduled_tasks_handler(State(state): State<AppState>) -> ApiResult<Json<Value>> {
    let tasks = state.engine.brain().list_scheduled_tasks()?;
    let active_count = tasks.iter().filter(|t| t.enabled).count();
    Ok(Json(json!({
        "tasks": tasks,
        "active_count": active_count,
    })))
}

#[derive(Deserialize)]
struct UpsertScheduledTaskBody {
    id: Option<String>,
    title: String,
    prompt: String,
    #[serde(default = "default_schedule_kind")]
    schedule_kind: String,
    #[serde(default = "default_interval_mins")]
    interval_minutes: i64,
    #[serde(default)]
    enabled: bool,
}

fn default_schedule_kind() -> String {
    "daily".into()
}

fn default_interval_mins() -> i64 {
    1440
}

async fn upsert_scheduled_task_handler(
    State(state): State<AppState>,
    Json(body): Json<UpsertScheduledTaskBody>,
) -> ApiResult<(StatusCode, Json<Value>)> {
    if body.title.trim().is_empty() || body.prompt.trim().is_empty() {
        return Err(ApiError(PezoError::Config(
            "title and prompt are required for scheduled tasks".into(),
        )));
    }
    let rec = state.engine.brain().upsert_scheduled_task(
        body.id.as_deref(),
        &body.title,
        &body.prompt,
        &body.schedule_kind,
        body.interval_minutes,
        body.enabled,
    )?;
    Ok((
        StatusCode::CREATED,
        Json(serde_json::to_value(rec).unwrap_or_default()),
    ))
}

async fn toggle_scheduled_task_handler(
    State(state): State<AppState>,
    Path(id): Path<String>,
    Json(body): Json<ToggleEnabledBody>,
) -> ApiResult<Json<Value>> {
    let updated = state
        .engine
        .brain()
        .set_scheduled_task_enabled(&id, body.enabled)?;
    Ok(Json(json!({ "updated": updated, "enabled": body.enabled })))
}

async fn delete_scheduled_task_handler(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let deleted = state.engine.brain().delete_scheduled_task(&id)?;
    Ok(Json(json!({ "deleted": deleted })))
}

async fn run_scheduled_task_handler(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<Value>> {
    let task = state
        .engine
        .brain()
        .get_scheduled_task(&id)?
        .ok_or_else(|| PezoError::NotFound(format!("scheduled task '{id}' not found")))?;

    match state
        .engine
        .chat_with_options(
            &task.prompt,
            &LlmOverride::default(),
            &ChatOptions {
                session_id: Some(format!("sched-{id}")),
                mode: "chat".into(),
                thinking_auto: false,
                attachments: Vec::new(),
                turn_id: None,
            },
        )
        .await
    {
        Ok(reply) => {
            let _ = state
                .engine
                .brain()
                .record_scheduled_task_run(&id, "ok", &reply.reply);
            Ok(Json(json!({
                "ok": true,
                "task_id": id,
                "status": "ok",
                "result": reply.reply,
            })))
        }
        Err(err) => {
            let msg = err.to_string();
            let _ = state
                .engine
                .brain()
                .record_scheduled_task_run(&id, "error", &msg);
            Ok(Json(json!({
                "ok": false,
                "task_id": id,
                "status": "error",
                "result": msg,
            })))
        }
    }
}

#[derive(Deserialize, Default)]
struct BackupExportQuery {
    format: Option<String>,
}

async fn backup_export_handler(
    State(state): State<AppState>,
    Query(q): Query<BackupExportQuery>,
) -> ApiResult<Response> {
    let (zip_bytes, manifest) = crate::backup::export_backup_zip(
        state.engine.brain(),
        &state.db_path,
        state.engine.state_store(),
        &state.app_control,
    )?;

    if q.format.as_deref() == Some("json") {
        let b64 = base64::engine::general_purpose::STANDARD.encode(&zip_bytes);
        return Ok(Json(json!({
            "manifest": manifest,
            "zip_bytes": zip_bytes.len(),
            "zip_base64": b64,
        }))
        .into_response());
    }

    let mut headers = HeaderMap::new();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/zip"),
    );
    headers.insert(
        header::CONTENT_DISPOSITION,
        HeaderValue::from_static("attachment; filename=\"pezo-backup-v0.8.0.zip\""),
    );
    if let Ok(sha) = HeaderValue::from_str(&manifest.brain_sha256) {
        headers.insert(HeaderName::from_static("x-pezo-backup-sha256"), sha);
    }
    Ok((StatusCode::OK, headers, zip_bytes).into_response())
}

#[derive(Deserialize)]
struct BackupRestoreJsonBody {
    zip_base64: String,
}

async fn backup_restore_handler(
    State(state): State<AppState>,
    headers: HeaderMap,
    request: axum::extract::Request,
) -> ApiResult<Json<Value>> {
    let ct = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_lowercase();

    let zip_bytes = if ct.contains("application/json") {
        let Json(body) =
            <Json<BackupRestoreJsonBody> as axum::extract::FromRequest<AppState>>::from_request(
                request, &state,
            )
            .await
            .map_err(|e| ApiError(PezoError::Config(format!("invalid backup JSON: {e}"))))?;
        base64::engine::general_purpose::STANDARD
            .decode(body.zip_base64.trim())
            .map_err(|e| ApiError(PezoError::Config(format!("invalid zip_base64: {e}"))))?
    } else {
        let bytes = axum::body::to_bytes(request.into_body(), 64 * 1024 * 1024)
            .await
            .map_err(|e| ApiError(PezoError::Config(format!("failed reading backup zip: {e}"))))?;
        bytes.to_vec()
    };

    let report = crate::backup::restore_backup_zip(
        &zip_bytes,
        state.engine.brain(),
        state.engine.state_store(),
        &state.app_control,
    )?;
    Ok(Json(serde_json::to_value(report).unwrap_or_default()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::brain::Brain;
    use crate::config::PezoConfig;
    use crate::llm::{
        is_chat_capable_model, LlmClient, LlmRequest, LlmResponse, ProviderKind, ProviderStatus,
        ProviderTestResult,
    };
    use crate::mcp_catalog::McpCatalog;
    use crate::safety::SafetyGate;
    use crate::state::StateStore;
    use crate::tools::ToolExecutor;
    use async_trait::async_trait;
    use axum::body::Body;
    use axum::http::Request;
    use tempfile::tempdir;
    use tower::ServiceExt;

    struct DummyLlm;

    #[async_trait]
    impl LlmClient for DummyLlm {
        async fn complete(&self, request: LlmRequest) -> crate::error::Result<LlmResponse> {
            let model = request
                .model_override
                .unwrap_or_else(|| "mock-model".to_string());
            let thinking = if request.thinking != ThinkingEffort::Off {
                Some(format!("Reasoning at {:?} effort", request.thinking))
            } else {
                None
            };
            Ok(LlmResponse {
                content: format!("Reply via {model}"),
                thinking,
                provider: request.provider_override.unwrap_or(ProviderKind::Mock),
                model,
                fallback_used: false,
            })
        }

        fn provider_statuses(&self) -> Vec<ProviderStatus> {
            vec![]
        }

        async fn test_provider(
            &self,
            provider: ProviderKind,
            _key_override: Option<&str>,
        ) -> ProviderTestResult {
            ProviderTestResult {
                ok: true,
                provider: provider.to_string(),
                latency_ms: 5,
                message: "Connected (5ms)".into(),
            }
        }
    }

    #[tokio::test]
    async fn e2e_keys_model_thinking_chat_mcp_and_safety_gate_work() {
        let dir = tempdir().unwrap();
        let cfg = PezoConfig::for_paths(
            dir.path().join("pezo_brain.db"),
            dir.path().join("state.json"),
            dir.path().to_path_buf(),
        );
        let catalog = McpCatalog::open(&cfg.db_path, cfg.mcp.registry_url.clone()).unwrap();
        let mcp = Arc::new(
            McpSandboxManager::new(catalog, &cfg.mcp)
                .with_workspace_root(dir.path().to_path_buf())
                .with_process_env_fallback(false),
        );
        let voice = Arc::new(VoiceEngine::from_config(&cfg).unwrap());
        let web = Arc::new(WebFetcher::from_config(&cfg.web).unwrap());
        let telegram = Arc::new(TelegramBot::from_config(&cfg.telegram).unwrap());
        let secrets = Arc::new(SecretVault::new(dir.path().join(".env")));
        let self_dev = Arc::new(SelfDevManager::new(
            dir.path().to_path_buf(),
            cfg.self_source_dir.clone(),
            cfg.github_repo.clone(),
        ));
        let app_control = Arc::new(AppControlManager::new(dir.path()));
        let ssh = Arc::new(SshManager::new(dir.path()));
        let cli_bridge = Arc::new(CliProviderBridge::new(dir.path()));
        let browser = Arc::new(BrowserBridge::new());
        let engine = Arc::new(
            AgentEngine::new(
                Brain::open(&cfg.db_path).unwrap(),
                StateStore::new(&cfg.state_path),
                Arc::new(DummyLlm),
                ToolExecutor::new(dir.path().to_path_buf())
                    .with_self_source_root(cfg.self_source_dir.clone()),
                SafetyGate::default(),
            )
            .with_self_dev(self_dev.clone())
            .with_app_control(app_control.clone())
            .with_ssh(ssh.clone())
            .with_cli_bridge(cli_bridge.clone())
            .with_browser(browser.clone())
            .with_mcp(mcp.clone())
            .with_web(web.clone())
            .with_telegram(telegram.clone()),
        );
        let app = build_router_with_state(AppState {
            engine,
            self_dev,
            app_control,
            ssh,
            cli_bridge,
            browser,
            mcp,
            voice,
            web,
            telegram,
            secrets,
            db_path: cfg.db_path.clone(),
            mcp_sync_limit: 100,
        });

        // 0. Strict chat-capable model filter excludes non-chat NVIDIA/Groq models
        assert!(!is_chat_capable_model("nvidia/llama-3.1-nemotron-safety-guard-8b-v3"));
        assert!(!is_chat_capable_model("fastino/gliner2-pii"));
        assert!(!is_chat_capable_model("bigcode/starcoder2-15b"));
        assert!(!is_chat_capable_model("canopylabs/orpheus-arabic-saudi"));
        assert!(is_chat_capable_model("qwen/qwen4-35b-a3b"));
        assert!(is_chat_capable_model("nvidia/nemotron-3-nano-omni-30b-a3b-reasoning"));
        assert!(is_chat_capable_model("openai/gpt-oss-120b"));

        // 1. Health & Models endpoints
        let res = app
            .clone()
            .oneshot(Request::builder().uri("/health").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);

        let res = app
            .clone()
            .oneshot(Request::builder().uri("/models").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);

        // 2. Save key + test provider connection
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/config/keys")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"keys":{"TELEGRAM_CHAT_ID":"424242"}}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        std::env::remove_var("TELEGRAM_CHAT_ID");

        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/config/keys/test")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"provider":"nvidia_nim"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);

        // 3. Multi-turn chat stays in ONE single session (never creates 1 session per message!)
        let shared_sid = "chat-thread-001";
        for msg in ["مرحباً يا بيزو", "دايما رد عليا باختصار بالمصري", "كمل الشرح"] {
            let body = serde_json::json!({
                "message": msg,
                "session_id": shared_sid,
                "provider": "nvidia_nim",
                "model": "qwen/qwen4-35b-a3b",
                "thinking": "high"
            })
            .to_string();
            let res = app
                .clone()
                .oneshot(
                    Request::builder()
                        .method("POST")
                        .uri("/chat")
                        .header("content-type", "application/json")
                        .body(Body::from(body))
                        .unwrap(),
                )
                .await
                .unwrap();
            assert_eq!(res.status(), StatusCode::OK);
            let bytes = axum::body::to_bytes(res.into_body(), 1024 * 64).await.unwrap();
            let json: Value = serde_json::from_slice(&bytes).unwrap();
            assert_eq!(json["session_id"], shared_sid);
        }

        let sess_res = app
            .clone()
            .oneshot(Request::builder().uri("/sessions").body(Body::empty()).unwrap())
            .await
            .unwrap();
        let sess_bytes = axum::body::to_bytes(sess_res.into_body(), 1024 * 64).await.unwrap();
        let sess_json: Value = serde_json::from_slice(&sess_bytes).unwrap();
        assert_eq!(sess_json["sessions"].as_array().unwrap().len(), 1);

        let msgs_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/sessions/chat-thread-001/messages")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let msgs_bytes = axum::body::to_bytes(msgs_res.into_body(), 1024 * 64).await.unwrap();
        let msgs_json: Value = serde_json::from_slice(&msgs_bytes).unwrap();
        assert_eq!(msgs_json["messages"].as_array().unwrap().len(), 6);

        // 4. Famous MCPs appear FIRST in default catalog listing (never Amadeus Flights Auto!)
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/mcp/catalog?limit=10")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let mcp_bytes = axum::body::to_bytes(res.into_body(), 1024 * 128).await.unwrap();
        let mcp_json: Value = serde_json::from_slice(&mcp_bytes).unwrap();
        let first_id = mcp_json["items"][0]["id"].as_str().unwrap();
        assert_eq!(first_id, "github");
        let second_id = mcp_json["items"][1]["id"].as_str().unwrap();
        assert_eq!(second_id, "canva");

        // 5. Honest MCP auth gate: unconfigured OAuth Canva & unauthenticated GitHub return 401;
        //    local_ready filesystem MCP activates cleanly with 200 OK.
        let canva_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/mcp/canva/toggle")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"enabled":true}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(canva_res.status(), StatusCode::UNAUTHORIZED);

        let gh_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/mcp/github/toggle")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"enabled":true}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(gh_res.status(), StatusCode::UNAUTHORIZED);

        let fs_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/mcp/filesystem/toggle")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"enabled":true}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(fs_res.status(), StatusCode::OK);

        // 6. 10-Step Continuous Loop executes, writes deliverable file, learns, and proposes next task
        let task_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/tasks")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"goal":"Summarize workspace architecture"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(task_res.status(), StatusCode::OK);
        let task_bytes = axum::body::to_bytes(task_res.into_body(), 1024 * 64).await.unwrap();
        let task_json: Value = serde_json::from_slice(&task_bytes).unwrap();
        assert_eq!(task_json["stages"].as_array().unwrap().len(), 10);
        let deliv = task_json["deliverable_path"].as_str().unwrap();
        assert!(dir.path().join(deliv).exists());

        let loop_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/api/v1/loop/status")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(loop_res.status(), StatusCode::OK);

        // 7. Destructive tool call returns 202 Accepted with approval_id
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/api/v1/tools/execute")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"tool":"delete_file","path":"secret.txt"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::ACCEPTED);
    }

    #[tokio::test]
    async fn phase3_http_endpoints_work_end_to_end() {
        let dir = tempdir().unwrap();
        let cfg = PezoConfig::for_paths(
            dir.path().join("pezo_brain.db"),
            dir.path().join("state.json"),
            dir.path().to_path_buf(),
        );
        let catalog = McpCatalog::open(&cfg.db_path, cfg.mcp.registry_url.clone()).unwrap();
        let mcp = Arc::new(
            McpSandboxManager::new(catalog, &cfg.mcp)
                .with_workspace_root(dir.path().to_path_buf())
                .with_process_env_fallback(false),
        );
        let brain = Brain::open(&cfg.db_path).unwrap();
        let app_control = Arc::new(AppControlManager::new(dir.path()));
        let engine = Arc::new(
            AgentEngine::new(
                brain.clone(),
                StateStore::new(&cfg.state_path),
                Arc::new(DummyLlm),
                ToolExecutor::new(dir.path().to_path_buf()),
                SafetyGate::default(),
            )
            .with_app_control(app_control.clone()),
        );
        let app = build_router_with_state(AppState {
            engine,
            self_dev: Arc::new(SelfDevManager::new(
                dir.path().to_path_buf(),
                cfg.self_source_dir.clone(),
                cfg.github_repo.clone(),
            )),
            app_control,
            ssh: Arc::new(SshManager::new(dir.path())),
            cli_bridge: Arc::new(CliProviderBridge::new(dir.path())),
            browser: Arc::new(BrowserBridge::new()),
            mcp,
            voice: Arc::new(VoiceEngine::from_config(&cfg).unwrap()),
            web: Arc::new(WebFetcher::from_config(&cfg.web).unwrap()),
            telegram: Arc::new(TelegramBot::from_config(&cfg.telegram).unwrap()),
            secrets: Arc::new(SecretVault::new(dir.path().join(".env"))),
            db_path: cfg.db_path.clone(),
            mcp_sync_limit: 100,
        });

        // 1. Slash commands list includes built-ins
        let res = app
            .clone()
            .oneshot(Request::builder().uri("/commands/slash").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);
        let bytes = axum::body::to_bytes(res.into_body(), 1024 * 64).await.unwrap();
        let slash_json: Value = serde_json::from_slice(&bytes).unwrap();
        assert!(slash_json["commands"].as_array().unwrap().len() >= 6);

        // 2. Chat + progress + context + compress + message-body search
        let res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/chat")
                    .header("content-type", "application/json")
                    .body(Body::from(
                        r#"{"message":"كلمة مفتاحية فريدة للبحث داخل المحادثة","session_id":"p3-sess","turn_id":"p3-turn"}"#,
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);

        let prog = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/chat/progress?turn_id=p3-turn")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(prog.status(), StatusCode::OK);

        let cancel_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/chat/cancel")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"turn_id":"p3-turn"}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(cancel_res.status(), StatusCode::OK);

        let search_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/sessions?q=%D9%81%D8%B1%D9%8A%D8%AF%D8%A9")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        let search_bytes = axum::body::to_bytes(search_res.into_body(), 1024 * 64).await.unwrap();
        let search_json: Value = serde_json::from_slice(&search_bytes).unwrap();
        assert_eq!(search_json["sessions"].as_array().unwrap().len(), 1);

        let ctx_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/sessions/p3-sess/context")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(ctx_res.status(), StatusCode::OK);

        let comp_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/sessions/p3-sess/compress")
                    .header("content-type", "application/json")
                    .body(Body::from(r#"{"keep_recent":1}"#))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(comp_res.status(), StatusCode::OK);

        // 3. Scheduled Tasks CRUD + /run
        let create_task = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/scheduled-tasks")
                    .header("content-type", "application/json")
                    .body(Body::from(
                        r#"{"title":"ملخص يومي","prompt":"لخّص أهم المهام","schedule_kind":"daily","interval_minutes":1440,"enabled":false}"#,
                    ))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(create_task.status(), StatusCode::CREATED);
        let task_bytes = axum::body::to_bytes(create_task.into_body(), 1024 * 64).await.unwrap();
        let task_json: Value = serde_json::from_slice(&task_bytes).unwrap();
        let tid = task_json["id"].as_str().unwrap().to_string();

        let run_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri(format!("/scheduled-tasks/{tid}/run"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(run_res.status(), StatusCode::OK);

        let del_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .method("DELETE")
                    .uri(format!("/scheduled-tasks/{tid}"))
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(del_res.status(), StatusCode::OK);

        // 4. Backup export (application/zip) -> restore round-trip
        let exp_res = app
            .clone()
            .oneshot(
                Request::builder()
                    .uri("/backup/export")
                    .body(Body::empty())
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(exp_res.status(), StatusCode::OK);
        let zip_bytes = axum::body::to_bytes(exp_res.into_body(), 10 * 1024 * 1024).await.unwrap();
        assert!(zip_bytes.starts_with(b"PK"));

        let rest_res = app
            .oneshot(
                Request::builder()
                    .method("POST")
                    .uri("/backup/restore")
                    .header("content-type", "application/zip")
                    .body(Body::from(zip_bytes))
                    .unwrap(),
            )
            .await
            .unwrap();
        assert_eq!(rest_res.status(), StatusCode::OK);
    }
}
