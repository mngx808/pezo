use std::collections::HashMap;
use std::sync::{Arc, RwLock};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use tokio::sync::watch;

use crate::tools::ToolCall;

const MAX_RETAINED_TURNS: usize = 40;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExecutionStep {
    pub index: usize,
    pub icon: String,
    pub tool: String,
    pub label_ar: String,
    pub detail: String,
    /// "running" | "done" | "error" | "cancelled"
    pub status: String,
    pub started_at: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub finished_at: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActiveTurnSnapshot {
    pub turn_id: String,
    pub session_id: String,
    pub active: bool,
    pub cancelled: bool,
    pub current_step_label: String,
    pub steps: Vec<ExecutionStep>,
}

pub struct TurnHandle {
    pub turn_id: String,
    pub session_id: String,
    cancel_tx: watch::Sender<bool>,
    snapshot: RwLock<ActiveTurnSnapshot>,
}

impl TurnHandle {
    pub fn subscribe_cancel(&self) -> watch::Receiver<bool> {
        self.cancel_tx.subscribe()
    }

    pub fn is_cancelled(&self) -> bool {
        *self.cancel_tx.borrow()
    }

    pub fn snapshot(&self) -> ActiveTurnSnapshot {
        self.snapshot
            .read()
            .expect("turn snapshot poisoned")
            .clone()
    }
}

#[derive(Default)]
pub struct TurnTracker {
    turns: RwLock<HashMap<String, Arc<TurnHandle>>>,
    latest_by_session: RwLock<HashMap<String, String>>,
    order: RwLock<Vec<String>>,
}

impl TurnTracker {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn begin_turn(&self, turn_id: String, session_id: String) -> Arc<TurnHandle> {
        let (cancel_tx, _) = watch::channel(false);
        let handle = Arc::new(TurnHandle {
            turn_id: turn_id.clone(),
            session_id: session_id.clone(),
            cancel_tx,
            snapshot: RwLock::new(ActiveTurnSnapshot {
                turn_id: turn_id.clone(),
                session_id: session_id.clone(),
                active: true,
                cancelled: false,
                current_step_label: "🧠 جاري التفكير...".into(),
                steps: Vec::new(),
            }),
        });

        {
            let mut turns = self.turns.write().expect("turns lock poisoned");
            turns.insert(turn_id.clone(), handle.clone());
            let mut order = self.order.write().expect("order lock poisoned");
            order.push(turn_id.clone());
            while order.len() > MAX_RETAINED_TURNS {
                if let Some(idx) = order.iter().position(|id| {
                    turns
                        .get(id)
                        .map(|h| !h.snapshot().active)
                        .unwrap_or(true)
                }) {
                    let old_id = order.remove(idx);
                    turns.remove(&old_id);
                } else {
                    break;
                }
            }
        }
        {
            let mut latest = self
                .latest_by_session
                .write()
                .expect("latest_by_session lock poisoned");
            latest.insert(session_id, turn_id);
        }

        handle
    }

    pub fn push_step(
        &self,
        handle: &TurnHandle,
        icon: &str,
        tool: &str,
        label_ar: &str,
        detail: &str,
    ) {
        let now = Utc::now().to_rfc3339();
        let mut snap = handle.snapshot.write().expect("turn snapshot poisoned");
        for step in &mut snap.steps {
            if step.status == "running" {
                step.status = "done".into();
                step.finished_at = Some(now.clone());
            }
        }
        let idx = snap.steps.len();
        snap.current_step_label = format!("{icon} {label_ar}");
        snap.steps.push(ExecutionStep {
            index: idx,
            icon: icon.to_string(),
            tool: tool.to_string(),
            label_ar: label_ar.to_string(),
            detail: detail.to_string(),
            status: "running".into(),
            started_at: now,
            finished_at: None,
        });
    }

    pub fn finish_turn(&self, handle: &TurnHandle, final_status: &str) {
        let now = Utc::now().to_rfc3339();
        let mut snap = handle.snapshot.write().expect("turn snapshot poisoned");
        snap.active = false;
        for step in &mut snap.steps {
            if step.status == "running" {
                step.status = final_status.to_string();
                step.finished_at = Some(now.clone());
            }
        }
        if final_status == "done" {
            snap.current_step_label = "✅ اكتمل التنفيذ".into();
        } else if final_status == "cancelled" {
            snap.cancelled = true;
            snap.current_step_label = "⏹️ تم الإيقاف بواسطة المستخدم".into();
        } else if final_status == "error" {
            snap.current_step_label = "⚠️ توقف بسبب خطأ".into();
        }
    }

    pub fn cancel(&self, turn_id: Option<&str>, session_id: Option<&str>) -> bool {
        let Some(handle) = self.resolve_handle(turn_id, session_id) else {
            return false;
        };
        let _ = handle.cancel_tx.send_replace(true);
        let now = Utc::now().to_rfc3339();
        let mut snap = handle.snapshot.write().expect("turn snapshot poisoned");
        snap.cancelled = true;
        snap.active = false;
        for step in &mut snap.steps {
            if step.status == "running" {
                step.status = "cancelled".into();
                step.finished_at = Some(now.clone());
            }
        }
        if !snap.steps.iter().any(|s| s.tool == "stop") {
            let idx = snap.steps.len();
            snap.steps.push(ExecutionStep {
                index: idx,
                icon: "⏹️".into(),
                tool: "stop".into(),
                label_ar: "تم الإيقاف بواسطة المستخدم".into(),
                detail: String::new(),
                status: "cancelled".into(),
                started_at: now.clone(),
                finished_at: Some(now),
            });
        }
        snap.current_step_label = "⏹️ تم الإيقاف بواسطة المستخدم".into();
        true
    }

    pub fn snapshot(&self, turn_id: Option<&str>, session_id: Option<&str>) -> Option<ActiveTurnSnapshot> {
        self.resolve_handle(turn_id, session_id)
            .map(|h| h.snapshot())
    }

    fn resolve_handle(&self, turn_id: Option<&str>, session_id: Option<&str>) -> Option<Arc<TurnHandle>> {
        let turns = self.turns.read().expect("turns lock poisoned");
        if let Some(tid) = turn_id.map(str::trim).filter(|s| !s.is_empty()) {
            if let Some(h) = turns.get(tid) {
                return Some(h.clone());
            }
        }
        if let Some(sid) = session_id.map(str::trim).filter(|s| !s.is_empty()) {
            let latest = self
                .latest_by_session
                .read()
                .expect("latest_by_session lock poisoned");
            if let Some(tid) = latest.get(sid) {
                return turns.get(tid).cloned();
            }
        }
        None
    }
}

/// Maps any tool call to an Arabic live execution step indicator without leaking raw internal paths.
pub fn describe_tool_step_ar(call: &ToolCall) -> (&'static str, &'static str, String) {
    let base_name = |p: &str| p.rsplit('/').next().unwrap_or(p).to_string();
    match call {
        ToolCall::WebSearch { query, .. } => ("🔍", "جاري البحث...", query.chars().take(60).collect()),
        ToolCall::WebFetch { url, .. } => ("📄", "قراءة المصدر...", url.chars().take(60).collect()),
        ToolCall::SshExec { server_id, .. } => ("🖥️", "تنفيذ أمر SSH...", server_id.clone()),
        ToolCall::BrowserOpen { url } => ("🌐", "التفاعل مع المتصفح...", url.chars().take(60).collect()),
        ToolCall::BrowserReadDom { .. }
        | ToolCall::BrowserScreenshot
        | ToolCall::BrowserClick { .. }
        | ToolCall::BrowserType { .. }
        | ToolCall::BrowserEvalJs { .. }
        | ToolCall::BrowserPreviewHtml { .. } => ("🌐", "التفاعل مع المتصفح...", String::new()),
        ToolCall::PatchFile { path, .. } | ToolCall::WriteFile { path, .. } => {
            ("✏️", "تعديل الملف...", base_name(path))
        }
        ToolCall::ReadFile { path, .. } => ("📂", "فحص الملفات...", base_name(path)),
        ToolCall::SearchFiles { query, .. } => ("📂", "فحص الملفات...", query.chars().take(40).collect()),
        ToolCall::ListDir { .. } => ("📂", "فحص الملفات...", String::new()),
        ToolCall::McpCall {
            server_id,
            tool_name,
            ..
        } => ("🔌", "تشغيل أداة MCP...", format!("{server_id}/{tool_name}")),
        ToolCall::CliBridgeExec { cli_id, .. } => ("⚡", "تشغيل أداة CLI...", cli_id.clone()),
        _ => ("⚙️", "تنفيذ الأداة...", call.tool_name().to_string()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tracks_steps_and_cancels_cleanly() {
        let tracker = TurnTracker::new();
        let handle = tracker.begin_turn("t1".into(), "s1".into());
        tracker.push_step(&handle, "🔍", "web_search", "جاري البحث...", "Pezo Rust");
        tracker.push_step(&handle, "📄", "web_fetch", "قراءة المصدر...", "https://example.com");

        let mid = tracker.snapshot(Some("t1"), None).unwrap();
        assert!(mid.active);
        assert_eq!(mid.steps.len(), 2);
        assert_eq!(mid.steps[0].status, "done");
        assert_eq!(mid.steps[1].status, "running");

        let cancelled = tracker.cancel(None, Some("s1"));
        assert!(cancelled);
        assert!(handle.is_cancelled());
        let after = tracker.snapshot(Some("t1"), None).unwrap();
        assert!(!after.active);
        assert!(after.cancelled);
        assert_eq!(after.steps.last().unwrap().tool, "stop");

        let (icon, label, detail) = describe_tool_step_ar(&ToolCall::PatchFile {
            path: "/secret/internal/crates/pezo-core/src/agent.rs".into(),
            find: "a".into(),
            replace: "b".into(),
            replace_all: false,
            reason: "test".into(),
        });
        assert_eq!(icon, "✏️");
        assert_eq!(label, "تعديل الملف...");
        assert_eq!(detail, "agent.rs");
    }
}
