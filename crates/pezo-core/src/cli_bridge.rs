use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};

use crate::error::{PezoError, Result};
use crate::llm::{ProviderKind, PulseModelEntry};

/// Modular on-demand CLI agent spec (`OpenCode`, `agy`, `Gemini CLI`).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CliToolSpec {
    pub id: String,
    pub display_name: String,
    pub description: String,
    pub binary_name: String,
    pub default_port: u16,
    pub api_base_url: String,
    pub download_url: String,
    pub expected_sha256: Option<String>,
    pub default_model: String,
    pub installed: bool,
    pub running: bool,
    pub pid: Option<u32>,
    pub last_used_at: Option<String>,
    pub last_error: Option<String>,
    pub remote_ssh_server_id: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CliBridgeConfig {
    #[serde(default = "default_max_active")]
    pub max_active_cli: usize,
    #[serde(default = "default_idle_secs")]
    pub idle_timeout_secs: u64,
}

fn default_max_active() -> usize {
    1
}
fn default_idle_secs() -> u64 {
    420 // 7 minutes default Thermal/RAM Guard
}

impl Default for CliBridgeConfig {
    fn default() -> Self {
        Self {
            max_active_cli: default_max_active(),
            idle_timeout_secs: default_idle_secs(),
        }
    }
}

struct RunningCli {
    child: Option<std::process::Child>,
    pid: u32,
    _started_at: Instant,
    last_used: Instant,
}

/// Dual-Mode CLI-to-API Bridge (`OpenCode`, `agy`, `Gemini CLI`) with:
/// - Modular on-demand install/SHA-256 verification/start/stop/uninstall
/// - Thermal/RAM Guard: max 1 active heavy CLI at a time + configurable idle auto-stop (default 7 min)
/// - CLI-as-API Provider exposure for Pezo's Model Picker + CLI-as-Execution Engine for Tasks/Terminal
pub struct CliProviderBridge {
    cli_root: PathBuf,
    config_path: PathBuf,
    specs: RwLock<Vec<CliToolSpec>>,
    config: RwLock<CliBridgeConfig>,
    running: Mutex<HashMap<String, RunningCli>>,
}

impl CliProviderBridge {
    pub fn new(workspace_dir: &Path) -> Self {
        let cli_root = workspace_dir.join(".pezo").join("cli_tools");
        let config_path = workspace_dir.join(".pezo").join("cli_bridge_config.json");
        let cfg = std::fs::read_to_string(&config_path)
            .ok()
            .and_then(|s| serde_json::from_str::<CliBridgeConfig>(&s).ok())
            .unwrap_or_default();

        let defaults = vec![
            CliToolSpec {
                id: "opencode".into(),
                display_name: "OpenCode".into(),
                description: "Modular AI coding agent (`opencode serve`) — Dual CLI-as-API + Tasks engine".into(),
                binary_name: "opencode".into(),
                default_port: 4096,
                api_base_url: "http://127.0.0.1:4096/v1".into(),
                download_url: "https://github.com/anomalyco/opencode/releases/latest/download/opencode-linux-arm64.tar.gz".into(),
                expected_sha256: None,
                default_model: "opencode/default".into(),
                installed: false,
                running: false,
                pid: None,
                last_used_at: None,
                last_error: None,
                remote_ssh_server_id: None,
            },
            CliToolSpec {
                id: "agy".into(),
                display_name: "Antigravity CLI (agy)".into(),
                description: "Lightweight Antigravity agent CLI with local/SSH bridge".into(),
                binary_name: "agy".into(),
                default_port: 4097,
                api_base_url: "http://127.0.0.1:4097/v1".into(),
                download_url: "https://github.com/mngx808/pezo/releases/latest/download/agy-linux-arm64".into(),
                expected_sha256: None,
                default_model: "agy/default".into(),
                installed: false,
                running: false,
                pid: None,
                last_used_at: None,
                last_error: None,
                remote_ssh_server_id: None,
            },
            CliToolSpec {
                id: "gemini_cli".into(),
                display_name: "Gemini CLI".into(),
                description: "Google Gemini CLI coding & research agent (local or SSH)".into(),
                binary_name: "gemini".into(),
                default_port: 4098,
                api_base_url: "http://127.0.0.1:4098/v1".into(),
                download_url: "https://registry.npmjs.org/@google/gemini-cli".into(),
                expected_sha256: None,
                default_model: "gemini-cli/2.5-pro".into(),
                installed: false,
                running: false,
                pid: None,
                last_used_at: None,
                last_error: None,
                remote_ssh_server_id: None,
            },
        ];

        let bridge = Self {
            cli_root,
            config_path,
            specs: RwLock::new(defaults),
            config: RwLock::new(cfg),
            running: Mutex::new(HashMap::new()),
        };
        bridge.refresh_installed_flags();
        bridge
    }

    pub fn config(&self) -> CliBridgeConfig {
        self.config.read().map(|c| c.clone()).unwrap_or_default()
    }

    pub fn update_config(&self, idle_timeout_secs: Option<u64>, max_active_cli: Option<usize>) -> Result<CliBridgeConfig> {
        let mut cfg = self
            .config
            .write()
            .map_err(|_| PezoError::Tool("cli config lock poisoned".into()))?;
        if let Some(secs) = idle_timeout_secs {
            cfg.idle_timeout_secs = secs.clamp(30, 3600);
        }
        if let Some(max) = max_active_cli {
            cfg.max_active_cli = max.clamp(1, 2);
        }
        if let Some(parent) = self.config_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(&self.config_path, serde_json::to_string_pretty(&*cfg)?)?;
        Ok(cfg.clone())
    }

    pub fn binary_path(&self, id: &str) -> PathBuf {
        self.cli_root.join(id).join(id)
    }

    pub fn refresh_installed_flags(&self) {
        if let Ok(mut specs) = self.specs.write() {
            let run_map = self.running.lock().ok();
            for s in specs.iter_mut() {
                let local_bin = self.binary_path(&s.id);
                let in_path = which_in_path(&s.binary_name).is_some();
                s.installed = local_bin.is_file() || in_path;
                if let Some(ref rm) = run_map {
                    if let Some(r) = rm.get(&s.id) {
                        s.running = true;
                        s.pid = Some(r.pid);
                    } else {
                        s.running = false;
                        s.pid = None;
                    }
                }
            }
        }
    }

    pub fn list_tools(&self) -> Vec<CliToolSpec> {
        self.refresh_installed_flags();
        self.specs.read().map(|s| s.clone()).unwrap_or_default()
    }

    pub fn active_count(&self) -> usize {
        self.running.lock().map(|m| m.len()).unwrap_or(0)
    }

    /// Computes SHA-256 hex digest of bytes and compares against expected hash if supplied.
    pub fn verify_sha256(bytes: &[u8], expected_hex: Option<&str>) -> Result<String> {
        let mut hasher = Sha256::new();
        hasher.update(bytes);
        let actual = format!("{:x}", hasher.finalize());
        if let Some(exp) = expected_hex.map(str::trim).filter(|s| !s.is_empty()) {
            if !actual.eq_ignore_ascii_case(exp) {
                return Err(PezoError::Tool(format!(
                    "SHA-256 mismatch: expected {exp}, got {actual}"
                )));
            }
        }
        Ok(actual)
    }

    fn set_last_error(&self, id: &str, err: Option<String>) {
        if let Ok(mut specs) = self.specs.write() {
            if let Some(s) = specs.iter_mut().find(|t| t.id == id) {
                s.last_error = err;
            }
        }
    }

    /// Installs a modular CLI binary from bytes or URL with SHA-256 verification.
    pub async fn install_tool(
        &self,
        id: &str,
        download_url_override: Option<&str>,
        expected_sha256: Option<&str>,
    ) -> Result<Value> {
        let spec = self
            .list_tools()
            .into_iter()
            .find(|t| t.id == id)
            .ok_or_else(|| PezoError::Tool(format!("Unknown CLI tool '{id}'")))?;

        let url = download_url_override
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&spec.download_url);

        let client = reqwest::Client::builder()
            .timeout(Duration::from_secs(60))
            .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
            .build()?;

        let resp = match client.get(url).send().await {
            Ok(r) => r,
            Err(e) => {
                let msg = format!("CLI download failed ({url}): {e}");
                self.set_last_error(id, Some(msg.clone()));
                return Err(PezoError::Tool(msg));
            }
        };
        if !resp.status().is_success() {
            let msg = format!("CLI download returned HTTP {}", resp.status());
            self.set_last_error(id, Some(msg.clone()));
            return Err(PezoError::Tool(msg));
        }
        let bytes = match resp.bytes().await {
            Ok(b) => b,
            Err(e) => {
                let msg = format!("CLI download body failed: {e}");
                self.set_last_error(id, Some(msg.clone()));
                return Err(PezoError::Tool(msg));
            }
        };
        let sha = match Self::verify_sha256(&bytes, expected_sha256.or(spec.expected_sha256.as_deref())) {
            Ok(h) => h,
            Err(e) => {
                self.set_last_error(id, Some(e.to_string()));
                return Err(e);
            }
        };

        let bin_path = self.binary_path(id);
        if let Some(parent) = bin_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(&bin_path, &bytes)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&bin_path, std::fs::Permissions::from_mode(0o755));
        }

        self.set_last_error(id, None);
        self.refresh_installed_flags();
        Ok(json!({
            "id": id,
            "installed": true,
            "bytes": bytes.len(),
            "sha256": sha,
            "path": bin_path.display().to_string(),
        }))
    }

    /// Starts a CLI agent under the Thermal/RAM Guard (max 1 active heavy CLI at a time).
    /// Any previously active heavy CLI is cleanly stopped first to protect phone RAM/thermals.
    pub fn start_tool(&self, id: &str, custom_api_url: Option<&str>, remote_ssh_id: Option<&str>) -> Result<Value> {
        let cfg = self.config();
        let mut stopped_previous = Vec::new();
        let mut spawn_err: Option<String> = None;

        {
            let mut run_map = self
                .running
                .lock()
                .map_err(|_| PezoError::Tool("cli running lock poisoned".into()))?;

            // Thermal/RAM Guard: enforce max_active_cli (default 1)
            let existing_others: Vec<String> = run_map
                .keys()
                .filter(|k| k.as_str() != id)
                .cloned()
                .collect();
            if run_map.len() >= cfg.max_active_cli && !run_map.contains_key(id) {
                for old_id in existing_others {
                    if let Some(mut r) = run_map.remove(&old_id) {
                        if let Some(mut child) = r.child.take() {
                            let _ = child.kill();
                            let _ = child.wait();
                        }
                        stopped_previous.push(old_id);
                    }
                }
            }

            // If binary exists locally and no remote SSH override is set, spawn it;
            // otherwise register as a virtual/remote bridge endpoint cleanly.
            let local_bin = self.binary_path(id);
            let mut spawned_child: Option<std::process::Child> = None;
            let mut pid: u32 = 0;

            if remote_ssh_id.is_none() && local_bin.is_file() {
                match std::process::Command::new(&local_bin)
                    .arg("serve")
                    .stdout(std::process::Stdio::null())
                    .stderr(std::process::Stdio::null())
                    .spawn()
                {
                    Ok(child) => {
                        pid = child.id();
                        spawned_child = Some(child);
                    }
                    Err(e) => {
                        spawn_err = Some(format!("فشل تشغيل الأداة محلياً: {e}"));
                    }
                }
            }

            run_map.insert(
                id.to_string(),
                RunningCli {
                    child: spawned_child,
                    pid,
                    _started_at: Instant::now(),
                    last_used: Instant::now(),
                },
            );
        }

        if let Ok(mut specs) = self.specs.write() {
            if let Some(s) = specs.iter_mut().find(|t| t.id == id) {
                s.running = true;
                s.last_error = spawn_err.clone();
                s.last_used_at = Some(Utc::now().to_rfc3339());
                if let Some(u) = custom_api_url.map(str::trim).filter(|u| !u.is_empty()) {
                    s.api_base_url = u.trim_end_matches('/').to_string();
                }
                if let Some(rid) = remote_ssh_id.map(str::trim).filter(|r| !r.is_empty()) {
                    s.remote_ssh_server_id = Some(rid.to_string());
                }
            }
        }
        self.refresh_installed_flags();

        Ok(json!({
            "id": id,
            "running": true,
            "thermal_guard_stopped": stopped_previous,
            "active_count": self.active_count(),
            "max_active_cli": cfg.max_active_cli,
            "idle_timeout_secs": cfg.idle_timeout_secs,
        }))
    }

    pub fn stop_tool(&self, id: &str) -> Result<bool> {
        let mut run_map = self
            .running
            .lock()
            .map_err(|_| PezoError::Tool("cli running lock poisoned".into()))?;
        let removed = if let Some(mut r) = run_map.remove(id) {
            if let Some(mut child) = r.child.take() {
                let _ = child.kill();
                let _ = child.wait();
            }
            true
        } else {
            false
        };
        drop(run_map);
        self.refresh_installed_flags();
        Ok(removed)
    }

    pub fn uninstall_tool(&self, id: &str) -> Result<bool> {
        let _ = self.stop_tool(id);
        let dir = self.cli_root.join(id);
        let existed = dir.exists();
        if existed {
            std::fs::remove_dir_all(&dir)?;
        }
        self.refresh_installed_flags();
        Ok(existed)
    }

    pub fn touch_used(&self, id: &str) {
        if let Ok(mut run_map) = self.running.lock() {
            if let Some(r) = run_map.get_mut(id) {
                r.last_used = Instant::now();
            }
        }
    }

    /// Thermal/RAM Idle Guard: stops any running CLI idle longer than `idle_timeout_secs`.
    pub fn enforce_idle_guard(&self) -> Vec<String> {
        let max_idle = Duration::from_secs(self.config().idle_timeout_secs);
        self.enforce_idle_guard_with_duration(max_idle)
    }

    pub fn enforce_idle_guard_with_duration(&self, max_idle: Duration) -> Vec<String> {
        let mut stopped = Vec::new();
        if let Ok(mut run_map) = self.running.lock() {
            let expired: Vec<String> = run_map
                .iter()
                .filter(|(_, r)| r.last_used.elapsed() >= max_idle)
                .map(|(k, _)| k.clone())
                .collect();
            for id in expired {
                if let Some(mut r) = run_map.remove(&id) {
                    if let Some(mut child) = r.child.take() {
                        let _ = child.kill();
                        let _ = child.wait();
                    }
                    stopped.push(id);
                }
            }
        }
        if !stopped.is_empty() {
            self.refresh_installed_flags();
        }
        stopped
    }

    /// Dual-Mode Bridge (Mode 1: CLI-as-API Provider): exposes running CLI servers as selectable
    /// models inside Pezo's Model Picker so Pezo keeps full control of STM→LTM, 4 modes, and TTS.
    pub fn active_cli_models(&self) -> Vec<PulseModelEntry> {
        self.list_tools()
            .into_iter()
            .filter(|t| t.running)
            .map(|t| PulseModelEntry {
                id: t.default_model.clone(),
                label: format!("{} (CLI Bridge)", t.display_name),
                provider: ProviderKind::Custom,
                provider_label: format!("CLI • {}", t.display_name),
                latency_ms: 25,
                live: true,
                supports_vision: false,
                supports_pdf: false,
                thinking_levels: vec!["off".into(), "medium".into(), "high".into()],
                badge: "CLI Bridge".into(),
            })
            .collect()
    }

    pub fn active_api_url_for_model(&self, model_id: &str) -> Option<(String, String)> {
        let tools = self.list_tools();
        for t in tools {
            if t.running && (t.default_model.eq_ignore_ascii_case(model_id) || model_id.starts_with(&format!("{}/", t.id))) {
                self.touch_used(&t.id);
                return Some((t.id, t.api_base_url));
            }
        }
        None
    }
}

/// Spawns a background Thermal/RAM idle guard loop that reaps idle heavy CLI agents every 30s.
pub fn spawn_thermal_guard_loop(bridge: Arc<CliProviderBridge>) {
    tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_secs(30));
        loop {
            ticker.tick().await;
            let _ = bridge.enforce_idle_guard();
        }
    });
}

fn which_in_path(bin: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let full = dir.join(bin);
        if full.is_file() {
            return Some(full);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn thermal_guard_enforces_max_one_active_cli_and_idle_kill() {
        let dir = tempdir().unwrap();
        let bridge = CliProviderBridge::new(dir.path());

        let r1 = bridge.start_tool("opencode", None, None).unwrap();
        assert_eq!(r1["active_count"], 1);
        assert_eq!(bridge.active_cli_models().len(), 1);

        // Starting a 2nd heavy CLI must auto-stop the 1st (Thermal/RAM Guard)
        let r2 = bridge.start_tool("agy", None, None).unwrap();
        assert_eq!(r2["active_count"], 1);
        assert_eq!(r2["thermal_guard_stopped"], json!(["opencode"]));
        assert!(bridge.active_api_url_for_model("agy/default").is_some());
        assert!(bridge.active_api_url_for_model("opencode/default").is_none());

        // Idle guard stops running CLI when idle exceeds threshold
        let stopped = bridge.enforce_idle_guard_with_duration(Duration::from_nanos(1));
        assert_eq!(stopped, vec!["agy".to_string()]);
        assert_eq!(bridge.active_count(), 0);

        // SHA-256 verification catches mismatches
        let ok_hash = CliProviderBridge::verify_sha256(b"pezo-cli-bin", None).unwrap();
        assert!(CliProviderBridge::verify_sha256(b"pezo-cli-bin", Some(&ok_hash)).is_ok());
        assert!(CliProviderBridge::verify_sha256(b"pezo-cli-bin", Some("deadbeef")).is_err());
    }
}
