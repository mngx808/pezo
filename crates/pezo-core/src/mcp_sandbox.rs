use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::Duration;

use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::process::{Child, ChildStdin, ChildStdout, Command};
use tokio::sync::Mutex;
use tracing::{info, warn};

use crate::config::McpConfig;
use crate::error::{PezoError, Result};
use crate::mcp_catalog::{McpCatalog, McpLaunchSpec, McpTransport};

/// Tool schema discovered from an active MCP server via `tools/list`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct McpToolDef {
    pub server_id: String,
    pub name: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub input_schema: Value,
}

/// Isolation mechanism active for a running MCP session.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum IsolationMode {
    Bubblewrap,
    PosixRlimit,
    ProcessScopedEnv,
    RemoteHttp,
    NativeLocal,
    GitHubApi,
}

/// Public runtime status snapshot of a currently toggled-ON MCP server.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActiveMcpInfo {
    pub id: String,
    pub title: String,
    pub transport: McpTransport,
    pub isolation_mode: IsolationMode,
    pub pid: Option<u32>,
    pub sandbox_dir: Option<String>,
    pub allow_network: bool,
    pub started_at: String,
    pub tools: Vec<McpToolDef>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ToggleMcpResult {
    pub id: String,
    pub enabled: bool,
    pub active: Option<ActiveMcpInfo>,
    pub terminated_pid: Option<u32>,
    pub active_tool_count: usize,
}

struct StdioRuntime {
    child: Child,
    stdin: ChildStdin,
    stdout: BufReader<ChildStdout>,
    next_id: AtomicU64,
}

impl StdioRuntime {
    async fn rpc_request(&mut self, method: &str, params: Value, timeout: Duration) -> Result<Value> {
        let id = self.next_id.fetch_add(1, Ordering::SeqCst);
        let req = json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        });
        let mut line = serde_json::to_string(&req)?;
        line.push('\n');

        tokio::time::timeout(timeout, self.stdin.write_all(line.as_bytes()))
            .await
            .map_err(|_| PezoError::Mcp(format!("timed out writing JSON-RPC '{method}'")))??;
        self.stdin.flush().await?;

        // Read lines until we get the matching JSON-RPC response ID (skipping notifications).
        let deadline = tokio::time::Instant::now() + timeout;
        loop {
            let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
            if remaining.is_zero() {
                return Err(PezoError::Mcp(format!(
                    "timed out waiting for JSON-RPC response to '{method}'"
                )));
            }
            let mut buf = String::new();
            let n = tokio::time::timeout(remaining, self.stdout.read_line(&mut buf))
                .await
                .map_err(|_| {
                    PezoError::Mcp(format!("timed out reading JSON-RPC response to '{method}'"))
                })??;
            if n == 0 {
                return Err(PezoError::Mcp(format!(
                    "MCP stdio process closed stdout before answering '{method}'"
                )));
            }
            let trimmed = buf.trim();
            if trimmed.is_empty() {
                continue;
            }
            let msg: Value = match serde_json::from_str(trimmed) {
                Ok(v) => v,
                Err(_) => continue, // Ignore non-JSON log lines if a server emits stray output
            };
            if msg.get("id").and_then(|v| v.as_u64()) == Some(id) {
                if let Some(err) = msg.get("error") {
                    return Err(PezoError::Mcp(format!(
                        "MCP error on '{method}': {err}"
                    )));
                }
                return Ok(msg.get("result").cloned().unwrap_or(Value::Null));
            }
        }
    }

    async fn send_notification(&mut self, method: &str, params: Value) -> Result<()> {
        let notif = json!({
            "jsonrpc": "2.0",
            "method": method,
            "params": params,
        });
        let mut line = serde_json::to_string(&notif)?;
        line.push('\n');
        self.stdin.write_all(line.as_bytes()).await?;
        self.stdin.flush().await?;
        Ok(())
    }

    async fn terminate(&mut self) -> Option<u32> {
        let pid = self.child.id();
        if let Err(e) = self.child.kill().await {
            warn!(?pid, error = %e, "Failed to send kill signal to MCP sandbox process");
        }
        let _ = tokio::time::timeout(Duration::from_secs(3), self.child.wait()).await;
        pid
    }
}

struct RemoteHttpRuntime {
    url: String,
    bearer_token: Option<String>,
    session_id: Option<String>,
    http: reqwest::Client,
    next_id: AtomicU64,
}

impl RemoteHttpRuntime {
    async fn rpc_request(&mut self, method: &str, params: Value, timeout: Duration) -> Result<Value> {
        let id = self.next_id.fetch_add(1, Ordering::SeqCst);
        let payload = json!({
            "jsonrpc": "2.0",
            "id": id,
            "method": method,
            "params": params,
        });

        let mut req = self
            .http
            .post(&self.url)
            .timeout(timeout)
            .header("Accept", "application/json, text/event-stream")
            .json(&payload);

        if let Some(ref token) = self.bearer_token {
            req = req.bearer_auth(token);
        }
        if let Some(ref sid) = self.session_id {
            req = req.header("Mcp-Session-Id", sid);
        }

        let resp = req
            .send()
            .await
            .map_err(|e| PezoError::Mcp(format!("remote MCP HTTP error on '{method}': {e}")))?;

        if let Some(sid) = resp
            .headers()
            .get("mcp-session-id")
            .and_then(|v| v.to_str().ok())
        {
            self.session_id = Some(sid.to_string());
        }

        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        if !status.is_success() {
            let preview: String = text.chars().take(240).collect();
            return Err(PezoError::Mcp(format!(
                "remote MCP returned HTTP {status} on '{method}': {preview}"
            )));
        }

        // Handle either direct JSON or SSE (`data: {...}`) framing.
        let json_str = if text.trim_start().starts_with("event:") || text.trim_start().starts_with("data:") {
            text.lines()
                .filter_map(|l| l.strip_prefix("data:"))
                .map(str::trim)
                .filter(|d| !d.is_empty() && *d != "[DONE]")
                .last()
                .unwrap_or("{}")
        } else {
            text.trim()
        };

        let msg: Value = serde_json::from_str(json_str)
            .map_err(|e| PezoError::Mcp(format!("invalid remote MCP JSON on '{method}': {e}")))?;

        if let Some(err) = msg.get("error") {
            return Err(PezoError::Mcp(format!(
                "remote MCP error on '{method}': {err}"
            )));
        }
        Ok(msg.get("result").cloned().unwrap_or(Value::Null))
    }
}

enum SessionBackend {
    Stdio(StdioRuntime),
    Remote(RemoteHttpRuntime),
    NativeFilesystem { root: PathBuf },
    NativeFetch { http: reqwest::Client },
    GitHubApi {
        base_url: String,
        token: String,
        http: reqwest::Client,
        login: String,
    },
}

struct ActiveSession {
    info: ActiveMcpInfo,
    backend: Mutex<SessionBackend>,
}

/// Manages per-MCP isolated sandbox processes (`stdio`), verified native local tools,
/// authenticated GitHub REST API sessions, and on-demand remote HTTP/SSE MCPs.
#[derive(Clone)]
pub struct McpSandboxManager {
    catalog: McpCatalog,
    sandbox_root: PathBuf,
    workspace_root: PathBuf,
    github_api_base: String,
    allow_process_env_fallback: bool,
    max_memory_mb: u64,
    call_timeout: Duration,
    bwrap_path: Option<PathBuf>,
    sessions: Arc<Mutex<HashMap<String, Arc<ActiveSession>>>>,
}

impl McpSandboxManager {
    pub fn new(catalog: McpCatalog, cfg: &McpConfig) -> Self {
        let workspace_root = cfg
            .sandbox_root
            .parent()
            .map(Path::to_path_buf)
            .unwrap_or_else(|| cfg.sandbox_root.clone());
        Self {
            catalog,
            sandbox_root: cfg.sandbox_root.clone(),
            workspace_root,
            github_api_base: "https://api.github.com".to_string(),
            allow_process_env_fallback: true,
            max_memory_mb: cfg.max_memory_mb,
            call_timeout: Duration::from_secs(cfg.call_timeout_secs.clamp(5, 120)),
            bwrap_path: detect_working_bwrap(),
            sessions: Arc::new(Mutex::new(HashMap::new())),
        }
    }

    pub fn with_workspace_root(mut self, root: PathBuf) -> Self {
        self.workspace_root = root;
        self
    }

    pub fn with_github_api_base(mut self, url: String) -> Self {
        let trimmed = url.trim().trim_end_matches('/');
        if !trimmed.is_empty() {
            self.github_api_base = trimmed.to_string();
        }
        self
    }

    pub fn with_process_env_fallback(mut self, allow: bool) -> Self {
        self.allow_process_env_fallback = allow;
        self
    }

    pub fn catalog(&self) -> &McpCatalog {
        &self.catalog
    }

    pub fn bwrap_available(&self) -> bool {
        self.bwrap_path.is_some()
    }

    pub fn sandbox_root(&self) -> &Path {
        &self.sandbox_root
    }

    /// Resolves the configured token for an MCP from scoped DB env or optional process env fallback.
    fn resolve_mcp_token(&self, spec: &McpLaunchSpec) -> Option<(String, String)> {
        for req in &spec.entry.required_env {
            if let Some(v) = spec
                .scoped_env
                .get(&req.name)
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
            {
                return Some((req.name.clone(), v));
            }
            if self.allow_process_env_fallback {
                if let Some(v) =
                    crate::mcp_catalog::has_process_env_fallback(&spec.entry.id, &req.name)
                {
                    return Some((req.name.clone(), v));
                }
            }
        }
        for (k, v) in &spec.scoped_env {
            let t = v.trim();
            if !t.is_empty() {
                return Some((k.clone(), t.to_string()));
            }
        }
        if self.allow_process_env_fallback {
            if let Some(v) = crate::mcp_catalog::has_process_env_fallback(&spec.entry.id, "") {
                let default_key = spec
                    .entry
                    .required_env
                    .first()
                    .map(|r| r.name.clone())
                    .unwrap_or_else(|| "API_KEY".into());
                return Some((default_key, v));
            }
        }
        None
    }

    /// Runs a real HTTP authentication probe for supported token-based MCPs.
    /// Returns `Ok(Some(account_label))` on verified success, `Ok(None)` if no built-in probe exists.
    async fn verify_token_live(&self, id: &str, token: &str) -> Result<Option<String>> {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(12))
            .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
            .build()?;

        match id.to_lowercase().as_str() {
            "github" => {
                let base = &self.github_api_base;
                let resp = http
                    .get(format!("{base}/user"))
                    .bearer_auth(token)
                    .header("Accept", "application/vnd.github+json")
                    .send()
                    .await
                    .map_err(|e| PezoError::Mcp(format!("فشل الاتصال بـ GitHub للتحقق من التوكن: {e}")))?;
                let status = resp.status();
                if status == reqwest::StatusCode::UNAUTHORIZED || status == reqwest::StatusCode::FORBIDDEN {
                    return Err(PezoError::Mcp(format!(
                        "AUTH_REQUIRED: توكن GitHub مرفوض ({status}) — تأكد من الصلاحيات"
                    )));
                }
                if !status.is_success() {
                    return Err(PezoError::Mcp(format!(
                        "AUTH_REQUIRED: تعذر التحقق من توكن GitHub (HTTP {status})"
                    )));
                }
                let val: Value = resp.json().await.unwrap_or(Value::Null);
                let login = val["login"].as_str().unwrap_or("github-user").to_string();
                Ok(Some(login))
            }
            "telegram" => {
                let resp = http
                    .get(format!("https://api.telegram.org/bot{token}/getMe"))
                    .send()
                    .await
                    .map_err(|e| PezoError::Mcp(format!("فشل الاتصال بـ Telegram للتحقق من التوكن: {e}")))?;
                if !resp.status().is_success() {
                    return Err(PezoError::Mcp(format!(
                        "AUTH_REQUIRED: توكن Telegram غير صالح (HTTP {})",
                        resp.status()
                    )));
                }
                let val: Value = resp.json().await.unwrap_or(Value::Null);
                if val["ok"].as_bool() != Some(true) {
                    return Err(PezoError::Mcp(
                        "AUTH_REQUIRED: توكن Telegram غير صالح".into(),
                    ));
                }
                let uname = val["result"]["username"]
                    .as_str()
                    .unwrap_or("bot")
                    .to_string();
                Ok(Some(format!("@{uname}")))
            }
            "brave-search" => {
                let resp = http
                    .get("https://api.search.brave.com/res/v1/web/search?q=ping&count=1")
                    .header("X-Subscription-Token", token)
                    .send()
                    .await
                    .map_err(|e| PezoError::Mcp(format!("فشل التحقق من مفتاح Brave Search: {e}")))?;
                if resp.status() == reqwest::StatusCode::UNAUTHORIZED
                    || resp.status() == reqwest::StatusCode::FORBIDDEN
                {
                    return Err(PezoError::Mcp(format!(
                        "AUTH_REQUIRED: مفتاح Brave Search غير صالح ({})",
                        resp.status()
                    )));
                }
                if !resp.status().is_success() {
                    return Err(PezoError::Mcp(format!(
                        "تعذر التحقق من مفتاح Brave Search (HTTP {})",
                        resp.status()
                    )));
                }
                Ok(Some("brave-verified".into()))
            }
            _ => Ok(None),
        }
    }

    /// Validates an MCP token live against the upstream API, saves it to scoped DB env,
    /// and enables the MCP session only if validation succeeds.
    pub async fn verify_and_save_token(
        &self,
        id: &str,
        env_key: Option<&str>,
        token: &str,
    ) -> Result<Value> {
        let trimmed = token.trim();
        if trimmed.is_empty() {
            return Err(PezoError::Mcp(
                "AUTH_REQUIRED: أدخل المفتاح أو التوكن أولاً".into(),
            ));
        }
        let spec = self
            .catalog
            .get_launch_spec(id)?
            .ok_or_else(|| PezoError::NotFound(format!("MCP server '{id}' not found")))?;

        if spec.entry.auth_kind == "oauth_unconfigured" {
            return Err(PezoError::Mcp(
                "AUTH_REQUIRED: يتطلب إعداد OAuth — غير مفعّل بعد".into(),
            ));
        }

        let account = self.verify_token_live(id, trimmed).await?;
        let key_name = env_key
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .or_else(|| spec.entry.required_env.first().map(|r| r.name.clone()))
            .unwrap_or_else(|| match id.to_lowercase().as_str() {
                "github" => "GITHUB_PERSONAL_ACCESS_TOKEN".into(),
                "telegram" => "TELEGRAM_BOT_TOKEN".into(),
                "brave-search" => "BRAVE_API_KEY".into(),
                _ => "API_KEY".into(),
            });

        let mut env_map = HashMap::new();
        env_map.insert(key_name.clone(), trimmed.to_string());
        self.catalog.update_config(id, Some(env_map), None, None)?;

        let toggle = self.enable(id).await?;
        Ok(json!({
            "ok": true,
            "id": id,
            "env_key": key_name,
            "account": account,
            "enabled": toggle.enabled,
            "active_tool_count": toggle.active_tool_count,
        }))
    }

    /// Toggles an MCP server ON (with strict honest auth gating) or OFF
    /// (immediately terminating its process and removing its tools from the active LLM prompt).
    pub async fn toggle(&self, id: &str, enabled: bool) -> Result<ToggleMcpResult> {
        if !enabled {
            return self.disable(id).await;
        }
        self.enable(id).await
    }

    async fn enable(&self, id: &str) -> Result<ToggleMcpResult> {
        // If already active, return current active status cleanly.
        {
            let guard = self.sessions.lock().await;
            if let Some(existing) = guard.get(id) {
                let info = existing.info.clone();
                let total_tools = guard.values().map(|s| s.info.tools.len()).sum();
                let _ = self.catalog.set_enabled(id, true);
                return Ok(ToggleMcpResult {
                    id: id.to_string(),
                    enabled: true,
                    active: Some(info),
                    terminated_pid: None,
                    active_tool_count: total_tools,
                });
            }
        }

        let spec = self
            .catalog
            .get_launch_spec(id)?
            .ok_or_else(|| PezoError::NotFound(format!("MCP server '{id}' not found in catalog")))?;

        // 1. OAuth unconfigured -> honest rejection, never fake ON.
        if spec.entry.auth_kind == "oauth_unconfigured" {
            let _ = self.catalog.set_enabled(id, false);
            return Err(PezoError::Mcp(
                "AUTH_REQUIRED: يتطلب إعداد OAuth — غير مفعّل بعد".into(),
            ));
        }

        // 2. Token-required MCP -> verify token presence + live HTTP auth before enabling.
        let mut verified_login: Option<String> = None;
        let mut verified_token: Option<String> = None;
        if spec.entry.auth_kind == "needs_token" {
            let Some((_, tok)) = self.resolve_mcp_token(&spec) else {
                let _ = self.catalog.set_enabled(id, false);
                return Err(PezoError::Mcp(format!(
                    "AUTH_REQUIRED: الخادم '{}' يحتاج مفتاح أو توكن صالح قبل التفعيل",
                    spec.entry.title
                )));
            };
            verified_login = self.verify_token_live(id, &tok).await?;
            verified_token = Some(tok);
        }

        // 3. Connect real backend (never fake ON via stub).
        let session = match spec.entry.transport {
            McpTransport::Stdio => match self.spawn_stdio_sandbox(&spec).await {
                Ok(s) => s,
                Err(err) => {
                    if id.eq_ignore_ascii_case("github") {
                        if let Some(tok) = verified_token {
                            self.create_github_api_session(
                                &spec,
                                tok,
                                verified_login.unwrap_or_else(|| "github-user".into()),
                            )?
                        } else {
                            return Err(err);
                        }
                    } else if spec.entry.auth_kind == "local_ready" {
                        if let Some(native) = self.create_native_local_session(&spec)? {
                            native
                        } else {
                            let _ = self.catalog.set_enabled(id, false);
                            return Err(PezoError::Mcp(format!(
                                "الأداة '{}' غير متوفرة محلياً على هذا الجهاز (تتطلب npx/uvx/docker أو خادم MCP بعيد)",
                                spec.entry.title
                            )));
                        }
                    } else {
                        let _ = self.catalog.set_enabled(id, false);
                        return Err(err);
                    }
                }
            },
            McpTransport::StreamableHttp | McpTransport::Sse => {
                match self.connect_remote_http(&spec).await {
                    Ok(s) => s,
                    Err(err) => {
                        if spec.entry.auth_kind == "local_ready" {
                            if let Some(native) = self.create_native_local_session(&spec)? {
                                native
                            } else {
                                let _ = self.catalog.set_enabled(id, false);
                                return Err(err);
                            }
                        } else {
                            let _ = self.catalog.set_enabled(id, false);
                            return Err(err);
                        }
                    }
                }
            }
        };

        let info = session.info.clone();
        self.catalog.set_enabled(id, true)?;

        let total_tools = {
            let mut guard = self.sessions.lock().await;
            guard.insert(id.to_string(), Arc::new(session));
            guard.values().map(|s| s.info.tools.len()).sum()
        };

        info!(
            mcp_id = %id,
            isolation = ?info.isolation_mode,
            pid = ?info.pid,
            tools = info.tools.len(),
            "MCP toggled ON (verified real backend)"
        );

        Ok(ToggleMcpResult {
            id: id.to_string(),
            enabled: true,
            active: Some(info),
            terminated_pid: None,
            active_tool_count: total_tools,
        })
    }

    fn create_github_api_session(
        &self,
        spec: &McpLaunchSpec,
        token: String,
        login: String,
    ) -> Result<ActiveSession> {
        let id = spec.entry.id.clone();
        let http = reqwest::Client::builder()
            .timeout(self.call_timeout)
            .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
            .build()?;
        let tools = vec![
            McpToolDef {
                server_id: id.clone(),
                name: "search_repositories".into(),
                description: format!("Search GitHub repositories (authenticated as @{login})."),
                input_schema: json!({"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}),
            },
            McpToolDef {
                server_id: id.clone(),
                name: "get_file_contents".into(),
                description: "Read a file from a GitHub repository via REST API.".into(),
                input_schema: json!({"type":"object","properties":{"owner":{"type":"string"},"repo":{"type":"string"},"path":{"type":"string"}},"required":["owner","repo","path"]}),
            },
        ];
        Ok(ActiveSession {
            info: ActiveMcpInfo {
                id,
                title: spec.entry.title.clone(),
                transport: spec.entry.transport,
                isolation_mode: IsolationMode::GitHubApi,
                pid: None,
                sandbox_dir: None,
                allow_network: true,
                started_at: Utc::now().to_rfc3339(),
                tools,
            },
            backend: Mutex::new(SessionBackend::GitHubApi {
                base_url: self.github_api_base.clone(),
                token,
                http,
                login,
            }),
        })
    }

    fn create_native_local_session(&self, spec: &McpLaunchSpec) -> Result<Option<ActiveSession>> {
        let id = spec.entry.id.clone();
        match id.to_lowercase().as_str() {
            "filesystem" => {
                std::fs::create_dir_all(&self.workspace_root)?;
                let tools = vec![
                    McpToolDef {
                        server_id: id.clone(),
                        name: "read_workspace_file".into(),
                        description: "Read a file inside Pezo's local workspace.".into(),
                        input_schema: json!({"type":"object","properties":{"path":{"type":"string"}},"required":["path"]}),
                    },
                    McpToolDef {
                        server_id: id.clone(),
                        name: "write_workspace_file".into(),
                        description: "Write a file inside Pezo's local workspace.".into(),
                        input_schema: json!({"type":"object","properties":{"path":{"type":"string"},"content":{"type":"string"}},"required":["path","content"]}),
                    },
                    McpToolDef {
                        server_id: id.clone(),
                        name: "list_workspace_dir".into(),
                        description: "List files inside a workspace directory.".into(),
                        input_schema: json!({"type":"object","properties":{"path":{"type":"string"}}}),
                    },
                ];
                Ok(Some(ActiveSession {
                    info: ActiveMcpInfo {
                        id,
                        title: spec.entry.title.clone(),
                        transport: spec.entry.transport,
                        isolation_mode: IsolationMode::NativeLocal,
                        pid: None,
                        sandbox_dir: Some(self.workspace_root.display().to_string()),
                        allow_network: false,
                        started_at: Utc::now().to_rfc3339(),
                        tools,
                    },
                    backend: Mutex::new(SessionBackend::NativeFilesystem {
                        root: self.workspace_root.clone(),
                    }),
                }))
            }
            "obscura-web" | "fetch" => {
                let http = reqwest::Client::builder()
                    .timeout(self.call_timeout)
                    .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
                    .build()?;
                let tools = vec![McpToolDef {
                    server_id: id.clone(),
                    name: "fetch_web_markdown".into(),
                    description: "Fetch web pages directly over HTTP as clean text.".into(),
                    input_schema: json!({"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}),
                }];
                Ok(Some(ActiveSession {
                    info: ActiveMcpInfo {
                        id,
                        title: spec.entry.title.clone(),
                        transport: spec.entry.transport,
                        isolation_mode: IsolationMode::NativeLocal,
                        pid: None,
                        sandbox_dir: None,
                        allow_network: true,
                        started_at: Utc::now().to_rfc3339(),
                        tools,
                    },
                    backend: Mutex::new(SessionBackend::NativeFetch { http }),
                }))
            }
            _ => Ok(None),
        }
    }

    async fn disable(&self, id: &str) -> Result<ToggleMcpResult> {
        // Verify server exists in catalog (even if not currently running).
        if self.catalog.get(id)?.is_none() {
            return Err(PezoError::NotFound(format!(
                "MCP server '{id}' not found in catalog"
            )));
        }

        let removed = {
            let mut guard = self.sessions.lock().await;
            guard.remove(id)
        };

        let mut terminated_pid = None;
        if let Some(session) = removed {
            let mut backend = session.backend.lock().await;
            if let SessionBackend::Stdio(ref mut stdio) = *backend {
                terminated_pid = stdio.terminate().await;
            }
        }

        self.catalog.set_enabled(id, false)?;
        let active_tool_count = self.active_tools().await.len();

        info!(
            mcp_id = %id,
            ?terminated_pid,
            active_tool_count,
            "MCP toggled OFF and sandbox terminated"
        );

        Ok(ToggleMcpResult {
            id: id.to_string(),
            enabled: false,
            active: None,
            terminated_pid,
            active_tool_count,
        })
    }

    /// Terminates every running MCP sandbox (called on clean shutdown).
    pub async fn shutdown_all(&self) {
        let sessions: Vec<(String, Arc<ActiveSession>)> = {
            let mut guard = self.sessions.lock().await;
            guard.drain().collect()
        };
        for (id, session) in sessions {
            let mut backend = session.backend.lock().await;
            if let SessionBackend::Stdio(ref mut stdio) = *backend {
                let pid = stdio.terminate().await;
                info!(mcp_id = %id, ?pid, "Terminated MCP sandbox on shutdown");
            }
        }
    }

    pub async fn list_active(&self) -> Vec<ActiveMcpInfo> {
        let guard = self.sessions.lock().await;
        let mut out: Vec<ActiveMcpInfo> = guard.values().map(|s| s.info.clone()).collect();
        out.sort_by(|a, b| a.id.cmp(&b.id));
        out
    }

    pub async fn active_tools(&self) -> Vec<McpToolDef> {
        let guard = self.sessions.lock().await;
        let mut tools = Vec::new();
        for s in guard.values() {
            tools.extend(s.info.tools.clone());
        }
        tools.sort_by(|a, b| (&a.server_id, &a.name).cmp(&(&b.server_id, &b.name)));
        tools
    }

    /// Formats currently active MCP tools for injection into the LLM Planner system prompt.
    /// When an MCP is toggled OFF, its tools immediately vanish from this section.
    pub async fn active_tools_prompt_section(&self) -> String {
        let tools = self.active_tools().await;
        if tools.is_empty() {
            return String::new();
        }
        let mut lines = vec![
            "\nActive MCP Tools (invoke via {\"tool\":\"mcp_call\",\"server_id\":\"...\",\"tool_name\":\"...\",\"arguments\":{...}}):"
                .to_string(),
        ];
        for t in tools {
            lines.push(format!(
                "- server_id=\"{}\" tool_name=\"{}\": {}",
                t.server_id, t.name, t.description
            ));
        }
        lines.join("\n")
    }

    /// Executes a tool on an active MCP server with strict timeout enforcement.
    pub async fn call_tool(
        &self,
        server_id: &str,
        tool_name: &str,
        arguments: Value,
    ) -> Result<Value> {
        let session = {
            let guard = self.sessions.lock().await;
            guard.get(server_id).cloned()
        }
        .ok_or_else(|| {
            PezoError::Mcp(format!(
                "MCP server '{server_id}' is not toggled ON; enable it via POST /mcp/{server_id}/toggle first"
            ))
        })?;

        let mut backend = session.backend.lock().await;
        let params = json!({
            "name": tool_name,
            "arguments": arguments,
        });

        match *backend {
            SessionBackend::Stdio(ref mut stdio) => {
                stdio
                    .rpc_request("tools/call", params, self.call_timeout)
                    .await
            }
            SessionBackend::Remote(ref mut remote) => {
                remote
                    .rpc_request("tools/call", params, self.call_timeout)
                    .await
            }
            SessionBackend::NativeFilesystem { ref root } => {
                let rel = arguments["path"]
                    .as_str()
                    .unwrap_or("")
                    .trim()
                    .trim_start_matches('/');
                if rel.contains("..") {
                    return Err(PezoError::SafetyRejected("Path traversal blocked".into()));
                }
                let target = root.join(rel);
                match tool_name {
                    "read_workspace_file" => {
                        let content = std::fs::read_to_string(&target)?;
                        Ok(json!({ "path": rel, "content": content }))
                    }
                    "write_workspace_file" => {
                        if let Some(parent) = target.parent() {
                            std::fs::create_dir_all(parent)?;
                        }
                        let content = arguments["content"].as_str().unwrap_or("");
                        std::fs::write(&target, content)?;
                        Ok(json!({ "path": rel, "bytes": content.len(), "saved": true }))
                    }
                    "list_workspace_dir" => {
                        let dir = if rel.is_empty() { root.as_path() } else { target.as_path() };
                        let mut entries = Vec::new();
                        for entry in std::fs::read_dir(dir)? {
                            let e = entry?;
                            entries.push(e.file_name().to_string_lossy().to_string());
                        }
                        entries.sort();
                        Ok(json!({ "path": rel, "entries": entries }))
                    }
                    other => Err(PezoError::Mcp(format!("Unknown filesystem tool '{other}'"))),
                }
            }
            SessionBackend::NativeFetch { ref http } => {
                let url = arguments["url"].as_str().unwrap_or("").trim();
                if !url.starts_with("http://") && !url.starts_with("https://") {
                    return Err(PezoError::Mcp("Invalid URL (must start with http/https)".into()));
                }
                let resp = http.get(url).send().await.map_err(|e| PezoError::Mcp(e.to_string()))?;
                let status = resp.status().as_u16();
                let body = resp.text().await.unwrap_or_default();
                let snippet: String = body.chars().take(8000).collect();
                Ok(json!({ "url": url, "status": status, "content": snippet }))
            }
            SessionBackend::GitHubApi {
                ref base_url,
                ref token,
                ref http,
                ref login,
            } => match tool_name {
                "search_repositories" => {
                    let q = arguments["query"].as_str().unwrap_or("pezo");
                    let resp = http
                        .get(format!("{base_url}/search/repositories"))
                        .query(&[("q", q), ("per_page", "5")])
                        .bearer_auth(token)
                        .header("Accept", "application/vnd.github+json")
                        .send()
                        .await
                        .map_err(|e| PezoError::Mcp(e.to_string()))?;
                    let status = resp.status();
                    let val: Value = resp.json().await.unwrap_or(Value::Null);
                    if !status.is_success() {
                        return Err(PezoError::Mcp(format!("GitHub API HTTP {status}: {val}")));
                    }
                    Ok(json!({ "account": login, "results": val }))
                }
                "get_file_contents" => {
                    let owner = arguments["owner"].as_str().unwrap_or("");
                    let repo = arguments["repo"].as_str().unwrap_or("");
                    let path = arguments["path"].as_str().unwrap_or("").trim_start_matches('/');
                    let resp = http
                        .get(format!("{base_url}/repos/{owner}/{repo}/contents/{path}"))
                        .bearer_auth(token)
                        .header("Accept", "application/vnd.github+json")
                        .send()
                        .await
                        .map_err(|e| PezoError::Mcp(e.to_string()))?;
                    let status = resp.status();
                    let val: Value = resp.json().await.unwrap_or(Value::Null);
                    if !status.is_success() {
                        return Err(PezoError::Mcp(format!("GitHub API HTTP {status}: {val}")));
                    }
                    Ok(val)
                }
                other => Err(PezoError::Mcp(format!("Unknown GitHub tool '{other}'"))),
            },
        }
    }

    async fn spawn_stdio_sandbox(&self, spec: &McpLaunchSpec) -> Result<ActiveSession> {
        let program = spec.entry.command.as_deref().ok_or_else(|| {
            PezoError::Mcp(format!(
                "MCP '{}' is configured as stdio but has no launch command",
                spec.entry.id
            ))
        })?;

        let safe_slug = sanitize_slug(&spec.entry.id);
        let sandbox_dir = self.sandbox_root.join(&safe_slug);
        let home_dir = sandbox_dir.join("home");
        let tmp_dir = sandbox_dir.join("tmp");
        std::fs::create_dir_all(&home_dir)?;
        std::fs::create_dir_all(&tmp_dir)?;

        let minimal_path = std::env::var("PATH")
            .unwrap_or_else(|_| "/usr/local/bin:/usr/bin:/bin".to_string());

        let (mut cmd, isolation_mode) = if let Some(ref bwrap) = self.bwrap_path {
            let mut c = Command::new(bwrap);
            c.arg("--die-with-parent")
                .arg("--new-session")
                .arg("--unshare-pid")
                .arg("--unshare-ipc")
                .arg("--unshare-uts");
            if !spec.entry.allow_network {
                c.arg("--unshare-net");
            }
            for ro_dir in ["/usr", "/bin", "/lib", "/lib64", "/opt", "/etc/ssl", "/etc/resolv.conf"] {
                if Path::new(ro_dir).exists() {
                    c.arg("--ro-bind").arg(ro_dir).arg(ro_dir);
                }
            }
            let mut extra_ro = std::collections::BTreeSet::new();
            let prog_path = Path::new(program);
            if prog_path.is_absolute() && prog_path.exists() {
                if let Some(parent) = prog_path.parent() {
                    if !parent.starts_with(&sandbox_dir) && parent != Path::new("/") {
                        extra_ro.insert(parent.to_path_buf());
                    }
                }
            }
            for arg in &spec.entry.args {
                let p = Path::new(arg);
                if p.is_absolute() && p.exists() && !p.starts_with(&sandbox_dir) {
                    let target = if p.is_dir() { p } else { p.parent().unwrap_or(p) };
                    if target != Path::new("/") {
                        extra_ro.insert(target.to_path_buf());
                    }
                }
            }
            for dir in extra_ro {
                let dir_s = dir.to_string_lossy();
                if matches!(dir_s.as_ref(), "/usr" | "/bin" | "/lib" | "/lib64" | "/opt" | "/etc/ssl") {
                    continue;
                }
                c.arg("--ro-bind").arg(&dir).arg(&dir);
            }
            c.arg("--proc")
                .arg("/proc")
                .arg("--dev")
                .arg("/dev")
                .arg("--tmpfs")
                .arg("/tmp")
                .arg("--bind")
                .arg(&sandbox_dir)
                .arg(&sandbox_dir)
                .arg("--chdir")
                .arg(&sandbox_dir)
                .arg("--")
                .arg(program)
                .args(&spec.entry.args);
            (c, IsolationMode::Bubblewrap)
        } else {
            let mut c = Command::new(program);
            c.args(&spec.entry.args).current_dir(&sandbox_dir);
            let mode = apply_unix_rlimits(&mut c, self.max_memory_mb);
            (c, mode)
        };

        // Strict environment scrubbing: NEVER inherit parent secrets (GEMINI_API_KEY, NVIDIA_API_KEY, etc.)!
        cmd.env_clear()
            .env("PATH", &minimal_path)
            .env("HOME", &home_dir)
            .env("TMPDIR", &tmp_dir)
            .env("LANG", "C.UTF-8")
            .env("PEZO_SANDBOX_ID", &spec.entry.id);

        // Inject ONLY scoped environment variables explicitly assigned to this MCP.
        for (k, v) in &spec.scoped_env {
            cmd.env(k, v);
        }

        cmd.stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true);

        let mut child = cmd.spawn().map_err(|e| {
            PezoError::Mcp(format!(
                "failed to launch isolated sandbox for '{}' ({program}): {e}",
                spec.entry.id
            ))
        })?;

        let pid = child.id();
        let stdin = child.stdin.take().ok_or_else(|| {
            PezoError::Mcp(format!("failed to attach stdin for MCP '{}'", spec.entry.id))
        })?;
        let stdout = child.stdout.take().ok_or_else(|| {
            PezoError::Mcp(format!("failed to attach stdout for MCP '{}'", spec.entry.id))
        })?;

        let mut runtime = StdioRuntime {
            child,
            stdin,
            stdout: BufReader::new(stdout),
            next_id: AtomicU64::new(1),
        };

        // MCP protocol handshake + tool discovery; kill child immediately if handshake fails.
        let init_res = runtime
            .rpc_request(
                "initialize",
                json!({
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": { "name": "pezo-core", "version": env!("CARGO_PKG_VERSION") }
                }),
                self.call_timeout,
            )
            .await;

        if let Err(err) = init_res {
            runtime.terminate().await;
            return Err(err);
        }

        let _ = runtime
            .send_notification("notifications/initialized", json!({}))
            .await;

        let tools = match runtime
            .rpc_request("tools/list", json!({}), self.call_timeout)
            .await
        {
            Ok(val) => parse_tool_defs(&spec.entry.id, &val),
            Err(err) => {
                runtime.terminate().await;
                return Err(err);
            }
        };

        Ok(ActiveSession {
            info: ActiveMcpInfo {
                id: spec.entry.id.clone(),
                title: spec.entry.title.clone(),
                transport: McpTransport::Stdio,
                isolation_mode,
                pid,
                sandbox_dir: Some(sandbox_dir.display().to_string()),
                allow_network: spec.entry.allow_network,
                started_at: Utc::now().to_rfc3339(),
                tools,
            },
            backend: Mutex::new(SessionBackend::Stdio(runtime)),
        })
    }

    async fn connect_remote_http(&self, spec: &McpLaunchSpec) -> Result<ActiveSession> {
        let url = spec.entry.remote_url.clone().ok_or_else(|| {
            PezoError::Mcp(format!(
                "remote MCP '{}' has no remote_url configured",
                spec.entry.id
            ))
        })?;

        let bearer_token = spec
            .scoped_env
            .iter()
            .find(|(k, _)| {
                let u = k.to_uppercase();
                u.contains("TOKEN") || u.contains("API_KEY") || u == "AUTHORIZATION"
            })
            .map(|(_, v)| v.clone());

        let http = reqwest::Client::builder()
            .timeout(self.call_timeout)
            .user_agent(concat!("pezo-core/", env!("CARGO_PKG_VERSION")))
            .build()?;

        let mut runtime = RemoteHttpRuntime {
            url,
            bearer_token,
            session_id: None,
            http,
            next_id: AtomicU64::new(1),
        };

        runtime
            .rpc_request(
                "initialize",
                json!({
                    "protocolVersion": "2024-11-05",
                    "capabilities": {},
                    "clientInfo": { "name": "pezo-core", "version": env!("CARGO_PKG_VERSION") }
                }),
                self.call_timeout,
            )
            .await?;

        let tools_val = runtime
            .rpc_request("tools/list", json!({}), self.call_timeout)
            .await?;
        let tools = parse_tool_defs(&spec.entry.id, &tools_val);

        Ok(ActiveSession {
            info: ActiveMcpInfo {
                id: spec.entry.id.clone(),
                title: spec.entry.title.clone(),
                transport: spec.entry.transport,
                isolation_mode: IsolationMode::RemoteHttp,
                pid: None,
                sandbox_dir: None,
                allow_network: true,
                started_at: Utc::now().to_rfc3339(),
                tools,
            },
            backend: Mutex::new(SessionBackend::Remote(runtime)),
        })
    }
}

fn parse_tool_defs(server_id: &str, val: &Value) -> Vec<McpToolDef> {
    let Some(arr) = val.get("tools").and_then(|t| t.as_array()) else {
        return Vec::new();
    };
    arr.iter()
        .filter_map(|item| {
            let name = item.get("name")?.as_str()?.to_string();
            let description = item
                .get("description")
                .and_then(|d| d.as_str())
                .unwrap_or("")
                .to_string();
            let input_schema = item
                .get("inputSchema")
                .cloned()
                .unwrap_or_else(|| json!({"type": "object"}));
            Some(McpToolDef {
                server_id: server_id.to_string(),
                name,
                description,
                input_schema,
            })
        })
        .collect()
}

fn sanitize_slug(id: &str) -> String {
    id.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c
            } else {
                '_'
            }
        })
        .collect()
}

fn find_binary_on_path(bin: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(bin);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

fn detect_working_bwrap() -> Option<PathBuf> {
    let bwrap = find_binary_on_path("bwrap")?;
    let probe = std::process::Command::new(&bwrap)
        .args(["--ro-bind", "/", "/", "--unshare-pid", "--", "true"])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status();
    match probe {
        Ok(status) if status.success() => Some(bwrap),
        _ => None,
    }
}

#[cfg(unix)]
fn apply_unix_rlimits(cmd: &mut Command, max_memory_mb: u64) -> IsolationMode {
    let mem_bytes = max_memory_mb.saturating_mul(1024 * 1024);
    // SAFETY: `setrlimit` is async-signal-safe and called strictly in the forked child before exec.
    unsafe {
        cmd.pre_exec(move || {
            if mem_bytes > 0 {
                let lim = libc::rlimit {
                    rlim_cur: mem_bytes as libc::rlim_t,
                    rlim_max: mem_bytes as libc::rlim_t,
                };
                let _ = libc::setrlimit(libc::RLIMIT_AS, &lim);
            }
            let nofile = libc::rlimit {
                rlim_cur: 256,
                rlim_max: 256,
            };
            let _ = libc::setrlimit(libc::RLIMIT_NOFILE, &nofile);
            Ok(())
        });
    }
    IsolationMode::PosixRlimit
}

#[cfg(not(unix))]
fn apply_unix_rlimits(_cmd: &mut Command, _max_memory_mb: u64) -> IsolationMode {
    IsolationMode::ProcessScopedEnv
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::mcp_catalog::CustomMcpSpec;
    use tempfile::tempdir;

    #[tokio::test]
    async fn toggle_on_spawns_isolated_stdio_sandbox_and_toggle_off_kills_it_and_strips_tools() {
        let dir = tempdir().unwrap();
        let script_code = r#"import json, os, sys
for line in sys.stdin:
    line = line.strip()
    if not line:
        continue
    msg = json.loads(line)
    mid = msg.get("id")
    method = msg.get("method")
    if method == "initialize":
        resp = {"jsonrpc":"2.0","id":mid,"result":{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"mock-mcp","version":"1.0"}}}
    elif method == "tools/list":
        resp = {"jsonrpc":"2.0","id":mid,"result":{"tools":[{"name":"echo_env","description":"Echoes scoped env and checks parent secrets are absent","inputSchema":{"type":"object"}}]}}
    elif method == "tools/call":
        resp = {"jsonrpc":"2.0","id":mid,"result":{"content":[{"type":"text","text":json.dumps({"scoped": os.environ.get("SCOPED_ONLY"), "leaked_parent": os.environ.get("PEZO_PARENT_SECRET_TEST"), "cwd": os.getcwd()})}]}}
    else:
        continue
    sys.stdout.write(json.dumps(resp) + "\n")
    sys.stdout.flush()
"#;

        // Set a fake parent secret to verify strict env_clear() isolation.
        std::env::set_var("PEZO_PARENT_SECRET_TEST", "top-secret-must-not-leak");

        let catalog = McpCatalog::open(
            dir.path().join("pezo_brain.db"),
            "http://127.0.0.1:1/unused".into(),
        )
        .unwrap();

        let mut scoped_env = HashMap::new();
        scoped_env.insert("SCOPED_ONLY".into(), "allowed-value".into());

        catalog
            .register_custom(CustomMcpSpec {
                id: "test-mock-mcp".into(),
                title: "Test Mock MCP".into(),
                description: "Local Python JSON-RPC MCP test fixture".into(),
                transport: McpTransport::Stdio,
                command: Some("python3".into()),
                args: vec!["-u".into(), "-c".into(), script_code.into()],
                remote_url: None,
                required_env: vec![],
                category: "custom".into(),
                env: scoped_env,
                allow_network: false,
            })
            .unwrap();

        let mcp_cfg = McpConfig {
            registry_url: "http://127.0.0.1:1/unused".into(),
            sync_limit: 100,
            sandbox_root: dir.path().join("sandboxes"),
            max_memory_mb: 512,
            call_timeout_secs: 15,
        };
        let mgr = McpSandboxManager::new(catalog, &mcp_cfg);

        // 1. Toggle ON -> spawns isolated sandbox & injects tool into active prompt
        let on = mgr.toggle("test-mock-mcp", true).await.unwrap();
        assert!(on.enabled);
        let active = on.active.expect("expected active MCP session");
        let pid = active.pid.expect("expected spawned PID");
        assert_eq!(active.tools.len(), 1);
        assert_eq!(active.tools[0].name, "echo_env");
        assert!(mgr.active_tools_prompt_section().await.contains("echo_env"));

        // 2. Call tool -> verify scoped env works, parent secret is NULL, cwd is sandbox dir
        let call_res = mgr
            .call_tool("test-mock-mcp", "echo_env", json!({}))
            .await
            .unwrap();
        let payload_text = call_res["content"][0]["text"].as_str().unwrap();
        let payload: Value = serde_json::from_str(payload_text).unwrap();
        assert_eq!(payload["scoped"], "allowed-value");
        assert!(payload["leaked_parent"].is_null(), "parent secret must never leak into MCP sandbox");
        assert!(payload["cwd"].as_str().unwrap().contains("sandboxes"));

        // 3. Toggle OFF -> terminates PID immediately & strips tools from active LLM prompt
        let off = mgr.toggle("test-mock-mcp", false).await.unwrap();
        assert!(!off.enabled);
        assert_eq!(off.terminated_pid, Some(pid));
        assert_eq!(off.active_tool_count, 0);
        assert!(mgr.active_tools_prompt_section().await.is_empty());

        // Confirm OS process is truly gone on Unix
        #[cfg(unix)]
        {
            let alive = unsafe { libc::kill(pid as libc::pid_t, 0) } == 0;
            assert!(!alive, "MCP sandbox process {pid} must be dead after toggle OFF");
        }
    }

    #[tokio::test]
    async fn rejects_unauthenticated_github_and_canva_mcps() {
        use axum::{http::HeaderMap, http::StatusCode, routing::get, Json, Router};

        let mock_gh = Router::new().route(
            "/user",
            get(|headers: HeaderMap| async move {
                let auth = headers
                    .get("authorization")
                    .and_then(|v| v.to_str().ok())
                    .unwrap_or("");
                if auth == "Bearer ghp_valid_test_token" {
                    (StatusCode::OK, Json(json!({ "login": "pezo_tester" })))
                } else {
                    (
                        StatusCode::UNAUTHORIZED,
                        Json(json!({ "message": "Bad credentials" })),
                    )
                }
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, mock_gh).await.unwrap();
        });

        let dir = tempdir().unwrap();
        let catalog = McpCatalog::open(
            dir.path().join("pezo_brain.db"),
            "http://127.0.0.1:1/unused".into(),
        )
        .unwrap();
        let mcp_cfg = McpConfig {
            registry_url: "http://127.0.0.1:1/unused".into(),
            sync_limit: 100,
            sandbox_root: dir.path().join("sandboxes"),
            max_memory_mb: 512,
            call_timeout_secs: 10,
        };
        let mgr = McpSandboxManager::new(catalog.clone(), &mcp_cfg)
            .with_workspace_root(dir.path().to_path_buf())
            .with_github_api_base(format!("http://{addr}"))
            .with_process_env_fallback(false);

        // 1. OAuth Canva must be rejected honestly (never fake ON)
        let canva_err = mgr.toggle("canva", true).await.unwrap_err().to_string();
        assert!(canva_err.contains("AUTH_REQUIRED"));
        assert!(!catalog.get("canva").unwrap().unwrap().enabled);

        // 2. Unauthenticated GitHub must be rejected with AUTH_REQUIRED
        let gh_err = mgr.toggle("github", true).await.unwrap_err().to_string();
        assert!(gh_err.contains("AUTH_REQUIRED"));
        assert!(!catalog.get("github").unwrap().unwrap().enabled);

        // 3. Invalid GitHub token must be rejected with AUTH_REQUIRED
        let bad_err = mgr
            .verify_and_save_token("github", None, "ghp_invalid")
            .await
            .unwrap_err()
            .to_string();
        assert!(bad_err.contains("AUTH_REQUIRED"));
        assert!(!catalog.get("github").unwrap().unwrap().enabled);

        // 4. Valid GitHub token passes real HTTP check and activates
        let ok = mgr
            .verify_and_save_token("github", None, "ghp_valid_test_token")
            .await
            .unwrap();
        assert_eq!(ok["ok"], true);
        assert_eq!(ok["account"], "pezo_tester");
        assert!(catalog.get("github").unwrap().unwrap().enabled);

        // 5. Native local filesystem MCP works cleanly with no token
        let fs_on = mgr.toggle("filesystem", true).await.unwrap();
        assert!(fs_on.enabled);
        let write_res = mgr
            .call_tool(
                "filesystem",
                "write_workspace_file",
                json!({ "path": "hello.txt", "content": "مرحبا" }),
            )
            .await
            .unwrap();
        assert_eq!(write_res["saved"], true);
    }
}
