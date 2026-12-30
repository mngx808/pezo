use std::net::SocketAddr;
use std::sync::Arc;

use axum::extract::{Path, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::{Deserialize, Serialize};
use serde_json::json;
use tower_http::cors::CorsLayer;
use tower_http::trace::TraceLayer;
use tracing::info;

use crate::agent::AgentEngine;
use crate::brain::NewNode;
use crate::error::PezoError;
use crate::safety::ApprovalPolicy;
use crate::tools::ToolCall;

#[derive(Clone)]
pub struct AppState {
    pub engine: Arc<AgentEngine>,
}

/// Builds the Axum HTTP API router for `pezo-core`.
pub fn build_router(engine: Arc<AgentEngine>) -> Router {
    let state = AppState { engine };

    Router::new()
        .route("/health", get(health))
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
        .layer(TraceLayer::new_for_http())
        .layer(CorsLayer::permissive())
        .with_state(state)
}

/// Serves the HTTP API strictly on a loopback address (`127.0.0.1` / `::1`).
pub async fn serve(engine: Arc<AgentEngine>, bind_addr: SocketAddr) -> crate::error::Result<()> {
    if !bind_addr.ip().is_loopback() {
        return Err(PezoError::Config(format!(
            "refusing to bind pezo-core API to non-loopback address {bind_addr}"
        )));
    }
    let router = build_router(engine);
    let listener = tokio::net::TcpListener::bind(bind_addr).await?;
    info!(%bind_addr, "Pezo Core localhost HTTP API listening");
    axum::serve(listener, router).await?;
    Ok(())
}

struct ApiError(PezoError);

impl From<PezoError> for ApiError {
    fn from(value: PezoError) -> Self {
        Self(value)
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

async fn health(State(state): State<AppState>) -> ApiResult<Json<serde_json::Value>> {
    let stats = state.engine.brain().stats()?;
    let providers = state.engine.llm().provider_statuses();
    Ok(Json(json!({
        "status": "ok",
        "name": "pezo-core",
        "version": env!("CARGO_PKG_VERSION"),
        "workspace": state.engine.tools().workspace_root(),
        "brain": stats,
        "providers": providers,
    })))
}

async fn get_state(State(state): State<AppState>) -> ApiResult<Json<serde_json::Value>> {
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
) -> ApiResult<Json<serde_json::Value>> {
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
) -> ApiResult<Json<serde_json::Value>> {
    let tasks = state.engine.brain().list_tasks(q.limit.clamp(1, 200))?;
    Ok(Json(json!({ "tasks": tasks })))
}

async fn get_task(
    State(state): State<AppState>,
    Path(id): Path<String>,
) -> ApiResult<Json<serde_json::Value>> {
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
) -> ApiResult<Json<serde_json::Value>> {
    let result = state
        .engine
        .resume_task(&id, &ApprovalPolicy::PersistAndPause)
        .await?;
    Ok(Json(serde_json::to_value(result).unwrap_or_default()))
}

async fn list_approvals(State(state): State<AppState>) -> ApiResult<Json<serde_json::Value>> {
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
) -> ApiResult<Json<serde_json::Value>> {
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
) -> ApiResult<(StatusCode, Json<serde_json::Value>)> {
    let node = state.engine.brain().add_node(body)?;
    Ok((
        StatusCode::CREATED,
        Json(serde_json::to_value(node).unwrap_or_default()),
    ))
}

async fn list_nodes(
    State(state): State<AppState>,
    Query(q): Query<ListQuery>,
) -> ApiResult<Json<serde_json::Value>> {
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
) -> ApiResult<(StatusCode, Json<serde_json::Value>)> {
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
) -> ApiResult<Json<serde_json::Value>> {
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

#[cfg(test)]
mod tests {
    use super::*;
    use crate::brain::Brain;
    use crate::llm::{LlmClient, LlmRequest, LlmResponse, ProviderKind, ProviderStatus};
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
        async fn complete(&self, _request: LlmRequest) -> crate::error::Result<LlmResponse> {
            Ok(LlmResponse {
                content: r#"{"summary":"ok","steps":[{"name":"inspect","description":"list files","action":{"tool":"list_dir","path":".","max_depth":1}}]}"#.into(),
                provider: ProviderKind::Mock,
                model: "mock".into(),
                fallback_used: false,
            })
        }

        fn provider_statuses(&self) -> Vec<ProviderStatus> {
            vec![]
        }
    }

    #[tokio::test]
    async fn health_memory_and_safety_gate_http_endpoints_work() {
        let dir = tempdir().unwrap();
        let engine = Arc::new(AgentEngine::new(
            Brain::open(dir.path().join("pezo_brain.db")).unwrap(),
            StateStore::new(dir.path().join("state.json")),
            Arc::new(DummyLlm),
            ToolExecutor::new(dir.path().to_path_buf()),
            SafetyGate::default(),
        ));
        let app = build_router(engine);

        // 1. Health check
        let res = app
            .clone()
            .oneshot(Request::builder().uri("/health").body(Body::empty()).unwrap())
            .await
            .unwrap();
        assert_eq!(res.status(), StatusCode::OK);

        // 2. Destructive tool call returns 202 Accepted with approval_id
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
}
