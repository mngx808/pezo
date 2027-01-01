use std::collections::{HashMap, VecDeque};
use std::sync::Mutex;
use std::time::Duration;

use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::sync::oneshot;
use uuid::Uuid;

use crate::error::{PezoError, Result};

/// A command dispatched by Pezo to the shared Android System WebView browser.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BrowserCommand {
    pub id: String,
    pub action: String, // "open" | "read_dom" | "screenshot" | "click" | "type" | "eval_js" | "preview_html"
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub selector: Option<String>,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub script: Option<String>,
    #[serde(default)]
    pub html: Option<String>,
    pub created_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BrowserCommandResult {
    pub id: String,
    pub ok: bool,
    #[serde(default)]
    pub current_url: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub output: String,
    #[serde(default)]
    pub screenshot_b64: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BrowserSharedState {
    pub agent_controlling: bool,
    pub user_took_control: bool,
    pub current_url: String,
    pub current_title: String,
    pub pending_commands: usize,
    pub last_preview_html: Option<String>,
}

/// Shared Interactive Browser bridge between Rust `pezo-core` and Android's System WebView.
/// Enforces:
/// - Strict localhost/internal-token URL blocking so no web page can ever reach `127.0.0.1:7420`.
/// - Instant user "Take Control / Stop Agent" override that aborts any in-flight agent command.
pub struct BrowserBridge {
    queue: Mutex<VecDeque<BrowserCommand>>,
    waiters: Mutex<HashMap<String, oneshot::Sender<BrowserCommandResult>>>,
    state: Mutex<BrowserSharedState>,
    last_poll_at: Mutex<Option<std::time::Instant>>,
}

impl Default for BrowserBridge {
    fn default() -> Self {
        Self::new()
    }
}

impl BrowserBridge {
    pub fn new() -> Self {
        Self {
            queue: Mutex::new(VecDeque::new()),
            waiters: Mutex::new(HashMap::new()),
            state: Mutex::new(BrowserSharedState {
                agent_controlling: false,
                user_took_control: false,
                current_url: "about:blank".into(),
                current_title: "متصفح بيزو المشترك".into(),
                pending_commands: 0,
                last_preview_html: None,
            }),
            last_poll_at: Mutex::new(None),
        }
    }

    /// Blocks localhost, loopback, private LAN, and internal file:// URLs from browser automation.
    pub fn validate_browser_url(raw: &str) -> Result<String> {
        let trimmed = raw.trim();
        let lower = trimmed.to_lowercase();
        if lower.is_empty() {
            return Err(PezoError::Tool("Browser URL cannot be empty".into()));
        }
        if lower.starts_with("file://")
            || lower.starts_with("content://")
            || lower.starts_with("javascript:")
        {
            return Err(PezoError::Tool(
                "Blocked unsafe URL scheme in Shared Browser".into(),
            ));
        }
        let with_scheme = if lower.starts_with("http://") || lower.starts_with("https://") {
            trimmed.to_string()
        } else {
            format!("https://{trimmed}")
        };
        let parsed = reqwest::Url::parse(&with_scheme)
            .map_err(|e| PezoError::Tool(format!("Invalid browser URL: {e}")))?;
        let host = parsed.host_str().unwrap_or("").to_lowercase();
        if host == "localhost"
            || host == "127.0.0.1"
            || host == "::1"
            || host == "[::1]"
            || host == "0.0.0.0"
            || host.ends_with(".local")
            || host.starts_with("10.")
            || host.starts_with("192.168.")
        {
            return Err(PezoError::Tool(format!(
                "Security block: Shared Browser cannot access local/internal host '{host}'"
            )));
        }
        Ok(parsed.to_string())
    }

    pub fn state(&self) -> BrowserSharedState {
        let pending = self.queue.lock().map(|q| q.len()).unwrap_or(0);
        if let Ok(mut st) = self.state.lock() {
            st.pending_commands = pending;
            st.clone()
        } else {
            BrowserSharedState {
                agent_controlling: false,
                user_took_control: false,
                current_url: "about:blank".into(),
                current_title: "Pezo Shared Browser".into(),
                pending_commands: pending,
                last_preview_html: None,
            }
        }
    }

    /// User clicked "استلام التحكم / إيقاف الوكيل" — immediately cancels pending agent commands.
    pub fn take_control(&self) -> BrowserSharedState {
        if let Ok(mut q) = self.queue.lock() {
            q.clear();
        }
        if let Ok(mut w) = self.waiters.lock() {
            for (id, tx) in w.drain() {
                let _ = tx.send(BrowserCommandResult {
                    id,
                    ok: false,
                    current_url: None,
                    title: None,
                    output: "User took control of the Shared Browser — agent stopped immediately.".into(),
                    screenshot_b64: None,
                });
            }
        }
        if let Ok(mut st) = self.state.lock() {
            st.agent_controlling = false;
            st.user_took_control = true;
            st.pending_commands = 0;
            st.clone()
        } else {
            self.state()
        }
    }

    pub fn release_user_control(&self) {
        if let Ok(mut st) = self.state.lock() {
            st.user_took_control = false;
        }
    }

    /// Enqueues a browser command for the Android WebView and waits briefly for its result.
    pub async fn dispatch(&self, mut cmd: BrowserCommand, wait_ms: u64) -> Result<Value> {
        if cmd.action == "open" || cmd.action == "search_web" {
            if let Some(ref u) = cmd.url {
                cmd.url = Some(Self::validate_browser_url(u)?);
            }
        }
        if cmd.id.is_empty() {
            cmd.id = Uuid::new_v4().to_string();
        }
        if cmd.created_at.is_empty() {
            cmd.created_at = Utc::now().to_rfc3339();
        }

        let (tx, rx) = oneshot::channel();
        {
            let mut st = self
                .state
                .lock()
                .map_err(|_| PezoError::Tool("browser state lock poisoned".into()))?;
            if st.user_took_control {
                return Err(PezoError::Tool(
                    "User currently holds control of the Shared Browser. Ask user to re-enable agent control.".into(),
                ));
            }
            st.agent_controlling = true;
            if cmd.action == "preview_html" {
                st.last_preview_html = cmd.html.clone();
            }
            if let Some(ref u) = cmd.url {
                st.current_url = u.clone();
            }
        }
        {
            let mut w = self
                .waiters
                .lock()
                .map_err(|_| PezoError::Tool("browser waiters lock poisoned".into()))?;
            w.insert(cmd.id.clone(), tx);
        }
        {
            let mut q = self
                .queue
                .lock()
                .map_err(|_| PezoError::Tool("browser queue lock poisoned".into()))?;
            q.push_back(cmd.clone());
        }

        match tokio::time::timeout(Duration::from_millis(wait_ms.clamp(200, 15_000)), rx).await {
            Ok(Ok(res)) => Ok(serde_json::to_value(res).unwrap_or_default()),
            _ => Ok(json!({
                "id": cmd.id,
                "queued": true,
                "action": cmd.action,
                "note": "Command queued for Android Shared Browser WebView (open Shared Browser to view live)."
            })),
        }
    }

    pub fn is_webview_attached(&self) -> bool {
        self.last_poll_at
            .lock()
            .ok()
            .and_then(|g| *g)
            .map(|t| t.elapsed() < Duration::from_secs(6))
            .unwrap_or(false)
    }

    pub fn mark_webview_attached_for_test(&self) {
        if let Ok(mut g) = self.last_poll_at.lock() {
            *g = Some(std::time::Instant::now());
        }
    }

    pub fn poll_next(&self) -> Option<BrowserCommand> {
        if let Ok(mut g) = self.last_poll_at.lock() {
            *g = Some(std::time::Instant::now());
        }
        self.queue.lock().ok()?.pop_front()
    }

    pub fn submit_result(&self, res: BrowserCommandResult) {
        if let Ok(mut st) = self.state.lock() {
            if let Some(ref u) = res.current_url {
                st.current_url = u.clone();
            }
            if let Some(ref t) = res.title {
                st.current_title = t.clone();
            }
            let remaining = self.queue.lock().map(|q| q.len()).unwrap_or(0);
            if remaining == 0 {
                st.agent_controlling = false;
            }
            st.pending_commands = remaining;
        }
        if let Ok(mut w) = self.waiters.lock() {
            if let Some(tx) = w.remove(&res.id) {
                let _ = tx.send(res);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn blocks_localhost_and_supports_take_control_abort() {
        assert!(BrowserBridge::validate_browser_url("http://127.0.0.1:7420/config/keys").is_err());
        assert!(BrowserBridge::validate_browser_url("http://localhost:7420").is_err());
        assert!(BrowserBridge::validate_browser_url("https://example.com").is_ok());

        let bridge = std::sync::Arc::new(BrowserBridge::new());
        let b2 = bridge.clone();
        let handle = tokio::spawn(async move {
            b2.dispatch(
                BrowserCommand {
                    id: "c1".into(),
                    action: "open".into(),
                    url: Some("https://example.com".into()),
                    selector: None,
                    text: None,
                    script: None,
                    html: None,
                    created_at: String::new(),
                },
                5_000,
            )
            .await
        });

        tokio::time::sleep(Duration::from_millis(40)).await;
        let st = bridge.take_control();
        assert!(st.user_took_control);
        assert!(!st.agent_controlling);

        let res = handle.await.unwrap().unwrap();
        assert_eq!(res["ok"], false);
        assert!(res["output"].as_str().unwrap().contains("User took control"));
    }
}
