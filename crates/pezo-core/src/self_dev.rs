use std::path::{Component, Path, PathBuf};
use std::sync::RwLock;
use std::time::Duration;

use base64::Engine as _;
use chrono::Utc;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use uuid::Uuid;
use walkdir::WalkDir;

use crate::error::{PezoError, Result};

const MAX_READ_BYTES: usize = 32 * 1024;
const NEW_FILE_MARKER: &str = "__PEZO_NEW_FILE__";

/// Persistent configuration controlling Pezo's autonomous self-understanding & self-evolution rights.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SelfDevConfig {
    #[serde(default = "default_true")]
    pub autonomy_enabled: bool,
    #[serde(default = "default_true")]
    pub allow_shell_dev_commands: bool,
    #[serde(default = "default_repo")]
    pub github_repo: String,
    #[serde(default = "default_branch_prefix")]
    pub github_branch_prefix: String,
    #[serde(default)]
    pub custom_instructions: String,
}

fn default_true() -> bool {
    true
}

fn default_repo() -> String {
    "mngx808/pezo".to_string()
}

fn default_branch_prefix() -> String {
    "pezo-self-evolve".to_string()
}

impl Default for SelfDevConfig {
    fn default() -> Self {
        Self {
            autonomy_enabled: true,
            allow_shell_dev_commands: true,
            github_repo: default_repo(),
            github_branch_prefix: default_branch_prefix(),
            custom_instructions: String::new(),
        }
    }
}

/// Audit record for every self-modification or live runtime evolution performed by Pezo.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SelfEditRecord {
    pub id: String,
    pub timestamp: String,
    pub path: String,
    pub action: String,
    pub summary: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub backup_path: Option<String>,
}

/// Indexed source file entry inside Pezo's own open codebase.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SourceFileInfo {
    pub path: String,
    pub bytes: u64,
    pub lines: usize,
    pub category: String,
}

/// Concise diff entry comparing a modified file against its clean baseline backup.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SelfFileDiff {
    pub path: String,
    pub status: String, // "modified" | "created" | "deleted"
    pub added_lines: usize,
    pub removed_lines: usize,
    pub diff: String,
}

/// Full status payload returned by `GET /api/v1/self/status`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SelfDevStatus {
    pub self_source_dir: String,
    pub source_available: bool,
    pub indexed_files: usize,
    pub modified_files: Vec<String>,
    pub config: SelfDevConfig,
    pub recent_edits: Vec<SelfEditRecord>,
    pub github_token_configured: bool,
}

/// Gives Pezo full read/search/write/patch/diff/rollback/publish access to its own codebase
/// (`crates/` + `android/` + `docs/` + `.github/`), while strictly protecting `.env` secrets
/// and keeping automatic baseline backups for instant 1-tap rollback.
#[derive(Debug)]
pub struct SelfDevManager {
    workspace_dir: PathBuf,
    self_source_dir: PathBuf,
    config_path: PathBuf,
    edits_path: PathBuf,
    baseline_dir: PathBuf,
    history_dir: PathBuf,
    config: RwLock<SelfDevConfig>,
    http: reqwest::Client,
}

impl SelfDevManager {
    pub fn new(workspace_dir: PathBuf, self_source_dir: PathBuf, default_github_repo: String) -> Self {
        let meta_dir = workspace_dir.join(".pezo");
        let config_path = meta_dir.join("self_dev_config.json");
        let edits_path = meta_dir.join("self_edits.json");
        let baseline_dir = meta_dir.join("backups").join("baseline");
        let history_dir = meta_dir.join("backups").join("history");

        let mut loaded = load_json::<SelfDevConfig>(&config_path).unwrap_or_else(|| SelfDevConfig {
            github_repo: if default_github_repo.trim().is_empty() {
                default_repo()
            } else {
                default_github_repo
            },
            ..SelfDevConfig::default()
        });
        if loaded.github_repo.trim().is_empty() {
            loaded.github_repo = default_repo();
        }

        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(30))
            .user_agent(concat!("Pezo-Agent/", env!("CARGO_PKG_VERSION")))
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());

        Self {
            workspace_dir,
            self_source_dir,
            config_path,
            edits_path,
            baseline_dir,
            history_dir,
            config: RwLock::new(loaded),
            http,
        }
    }

    pub fn workspace_dir(&self) -> &Path {
        &self.workspace_dir
    }

    pub fn self_source_dir(&self) -> &Path {
        &self.self_source_dir
    }

    pub fn source_available(&self) -> bool {
        self.self_source_dir.is_dir()
            && (self.self_source_dir.join("crates").is_dir()
                || self.self_source_dir.join("Cargo.toml").is_file()
                || self.self_source_dir.join("android").is_dir())
    }

    pub fn config(&self) -> SelfDevConfig {
        self.config
            .read()
            .map(|c| c.clone())
            .unwrap_or_default()
    }

    pub fn autonomy_enabled(&self) -> bool {
        self.config().autonomy_enabled
    }

    pub fn allow_shell_dev_commands(&self) -> bool {
        self.config().allow_shell_dev_commands
    }

    pub fn update_config(
        &self,
        autonomy_enabled: Option<bool>,
        allow_shell_dev_commands: Option<bool>,
        github_repo: Option<&str>,
        custom_instructions: Option<&str>,
        append_instructions: Option<&str>,
    ) -> Result<SelfDevConfig> {
        let mut cfg = self.config();
        if let Some(a) = autonomy_enabled {
            cfg.autonomy_enabled = a;
        }
        if let Some(s) = allow_shell_dev_commands {
            cfg.allow_shell_dev_commands = s;
        }
        if let Some(repo) = github_repo {
            let trimmed = repo.trim();
            if !trimmed.is_empty() {
                cfg.github_repo = trimmed.to_string();
            }
        }
        if let Some(ci) = custom_instructions {
            cfg.custom_instructions = ci.trim().to_string();
        }
        if let Some(extra) = append_instructions {
            let t = extra.trim();
            if !t.is_empty() {
                if cfg.custom_instructions.is_empty() {
                    cfg.custom_instructions = t.to_string();
                } else if !cfg.custom_instructions.contains(t) {
                    cfg.custom_instructions.push_str("\n- ");
                    cfg.custom_instructions.push_str(t);
                }
            }
        }

        if let Some(parent) = self.config_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(&self.config_path, serde_json::to_string_pretty(&cfg)?)?;

        if let Ok(mut guard) = self.config.write() {
            *guard = cfg.clone();
        }
        Ok(cfg)
    }

    pub fn status(&self) -> SelfDevStatus {
        let files = self.index_source_files(None);
        let modified = self.modified_rel_paths();
        let mut edits = self.recent_edits();
        edits.reverse();
        edits.truncate(20);
        let github_token_configured = std::env::var("GITHUB_TOKEN")
            .ok()
            .map(|v| !v.trim().is_empty())
            .unwrap_or(false);

        SelfDevStatus {
            self_source_dir: self.self_source_dir.display().to_string(),
            source_available: self.source_available(),
            indexed_files: files.len(),
            modified_files: modified,
            config: self.config(),
            recent_edits: edits,
            github_token_configured,
        }
    }

    /// Indexes Pezo's own source files cleanly, excluding build outputs, git internals, binaries, and secrets.
    pub fn index_source_files(&self, query: Option<&str>) -> Vec<SourceFileInfo> {
        if !self.self_source_dir.is_dir() {
            return Vec::new();
        }
        let q = query.map(|s| s.trim().to_lowercase()).filter(|s| !s.is_empty());
        let mut out = Vec::new();

        for entry in WalkDir::new(&self.self_source_dir)
            .into_iter()
            .filter_entry(|e| {
                let name = e.file_name().to_string_lossy();
                if matches!(
                    name.as_ref(),
                    ".git" | "target" | "build" | ".gradle" | ".kotlin" | "jniLibs" | "node_modules" | ".pezo"
                ) {
                    return false;
                }
                if is_secret_filename(&name) {
                    return false;
                }
                true
            })
            .flatten()
        {
            if !entry.file_type().is_file() {
                continue;
            }
            let rel = match entry.path().strip_prefix(&self.self_source_dir) {
                Ok(p) => p.to_string_lossy().replace('\\', "/"),
                Err(_) => continue,
            };
            if rel.ends_with(".apk")
                || rel.ends_with(".so")
                || rel.ends_with(".zip")
                || rel.ends_with(".keystore")
                || rel.ends_with(".jks")
                || rel.ends_with(".db")
            {
                continue;
            }
            if let Some(ref q_str) = q {
                if !rel.to_lowercase().contains(q_str) {
                    continue;
                }
            }
            let bytes = entry.metadata().map(|m| m.len()).unwrap_or(0);
            let lines = if bytes <= 256 * 1024 && is_likely_text(&rel) {
                std::fs::read_to_string(entry.path())
                    .map(|s| s.lines().count())
                    .unwrap_or(0)
            } else {
                0
            };
            out.push(SourceFileInfo {
                category: classify_source_file(&rel).to_string(),
                path: rel,
                bytes,
                lines,
            });
        }

        out.sort_by(|a, b| a.path.cmp(&b.path));
        out
    }

    /// Generates a compact, always-accurate self-architecture summary injected into Pezo's system prompt.
    pub fn architecture_prompt_summary(&self) -> String {
        let cfg = self.config();
        let files = self.index_source_files(None);
        let modified = self.modified_rel_paths();
        let avail = if self.source_available() {
            format!("OPEN ({} indexed files at {})", files.len(), self.self_source_dir.display())
        } else {
            format!("UNPACK PENDING (target: {})", self.self_source_dir.display())
        };
        let mod_line = if modified.is_empty() {
            "none yet".to_string()
        } else {
            modified.iter().take(10).cloned().collect::<Vec<_>>().join(", ")
        };
        let custom_section = if cfg.custom_instructions.trim().is_empty() {
            String::new()
        } else {
            format!(
                "\nActive Self-Evolved Directives (created/updated by Pezo itself):\n{}\n",
                cfg.custom_instructions.trim()
            )
        };

        format!(
            "Pezo Open Self-Architecture (v{}):\n\
             - Autonomy: {} | Self-Source: {avail} | Repo: {}\n\
             - Modified files (backed up in .pezo/backups/baseline): {mod_line}\n\
             - Key Rust Core files (crates/pezo-core/src/): agent.rs (chat loop + 10-step loop), api.rs (Axum REST API), llm.rs (multi-LLM router + pulse + self-heal), brain.rs (SQLite neural graph + sessions + skills + self-learning), voice.rs (Edge Neural TTS Sec-MS-GEC V2 + Gemini/Groq STT), self_dev.rs (open self-modification, diff, rollback, GitHub PR), tools.rs, safety.rs, secrets.rs, mcp_catalog.rs, mcp_sandbox.rs, web.rs, telegram.rs, config.rs.\n\
             - Key Android App files (android/app/src/main/java/com/pezo/agent/): ui/MainActivity.kt, ui/ChatAdapter.kt, ui/ApiKeysSettingsActivity.kt, ui/NeuralBrainActivity.kt, ui/McpSettingsActivity.kt, voice/VoiceController.kt, voice/AndroidSpeechTranscriber.kt, voice/LiveWaveformView.kt, security/SecureKeyStore.kt, security/SmartKeyDetector.kt, service/PezoForegroundService.kt, api/PezoApiClient.kt.\n\
             - You can inspect, search, patch, write, diff, rollback, evolve your own instructions/skills live, and push self-upgrades as a GitHub PR + optional ARM64 APK build (if GITHUB_TOKEN is set).{custom_section}",
            env!("CARGO_PKG_VERSION"),
            if cfg.autonomy_enabled { "ENABLED (Full open-program self-dev rights)" } else { "READ-ONLY (User paused edits)" },
            cfg.github_repo,
        )
    }

    /// Resolves a relative or absolute path strictly inside `self_source_dir`, blocking `..` escapes & `.env`.
    pub fn resolve_self_path(&self, raw: &str) -> Result<(PathBuf, String)> {
        let stripped = raw
            .trim()
            .strip_prefix("self:")
            .unwrap_or(raw.trim())
            .trim_start_matches("./");
        let stripped = stripped
            .strip_prefix("pezo_source/")
            .unwrap_or(stripped);

        if is_secret_path(stripped) {
            return Err(PezoError::SafetyRejected(format!(
                "refusing direct access to secret/env file '{raw}'"
            )));
        }

        let input = Path::new(stripped);
        let root_canon = self
            .self_source_dir
            .canonicalize()
            .unwrap_or_else(|_| self.self_source_dir.clone());

        let candidate = if input.is_absolute() {
            input.to_path_buf()
        } else {
            root_canon.join(input)
        };

        let normalized = normalize_lexical(&candidate);
        let check_path = if normalized.exists() {
            normalized.canonicalize()?
        } else if let Some(parent) = normalized.parent() {
            if parent.exists() {
                parent
                    .canonicalize()?
                    .join(normalized.file_name().unwrap_or_default())
            } else {
                normalized.clone()
            }
        } else {
            normalized.clone()
        };

        if !check_path.starts_with(&root_canon) {
            return Err(PezoError::Tool(format!(
                "path '{raw}' escapes self_source_dir '{}'",
                root_canon.display()
            )));
        }

        let rel = check_path
            .strip_prefix(&root_canon)
            .map_err(|_| PezoError::Tool(format!("failed to compute relative path for '{raw}'")))?
            .to_string_lossy()
            .replace('\\', "/");

        if is_secret_path(&rel) {
            return Err(PezoError::SafetyRejected(format!(
                "refusing access to secret/env file '{rel}'"
            )));
        }

        Ok((check_path, rel))
    }

    /// Reads a Pezo source file with line numbers and optional start/end line slicing.
    pub fn read_source_file(
        &self,
        path: &str,
        start_line: Option<usize>,
        end_line: Option<usize>,
    ) -> Result<Value> {
        let (abs, rel) = self.resolve_self_path(path)?;
        let content = std::fs::read_to_string(&abs)
            .map_err(|e| PezoError::Tool(format!("failed to read source '{rel}': {e}")))?;
        let lines: Vec<&str> = content.lines().collect();
        let total = lines.len();
        let start = start_line.unwrap_or(1).max(1);
        let end = end_line.unwrap_or(total).min(total);

        let mut numbered = String::new();
        if start <= end && total > 0 {
            for idx in start..=end {
                let line = format!("{idx:>4}: {}\n", lines[idx - 1]);
                if numbered.len() + line.len() > MAX_READ_BYTES {
                    numbered.push_str("...[truncated]\n");
                    break;
                }
                numbered.push_str(&line);
            }
        }

        Ok(json!({
            "path": rel,
            "total_lines": total,
            "start_line": start,
            "end_line": end,
            "bytes": content.len(),
            "content": numbered,
        }))
    }

    /// Writes a file inside `self_source_dir` with automatic baseline backup & edit audit record.
    pub fn write_source_file(&self, path: &str, content: &str, reason: &str) -> Result<Value> {
        if !self.autonomy_enabled() {
            return Err(PezoError::SafetyRejected(
                "Autonomous self-modification is currently paused by user".into(),
            ));
        }
        let (abs, rel) = self.resolve_self_path(path)?;
        let backup = self.backup_before_edit(&abs, &rel)?;
        if let Some(parent) = abs.parent() {
            std::fs::create_dir_all(parent)?;
        }
        atomic_write(&abs, content.as_bytes())?;
        let summary = if reason.trim().is_empty() {
            format!("Wrote {} bytes to {rel}", content.len())
        } else {
            reason.trim().to_string()
        };
        self.record_edit(&rel, "write", &summary, backup.clone())?;
        Ok(json!({
            "path": rel,
            "bytes": content.len(),
            "backup": backup,
            "summary": summary,
        }))
    }

    /// Applies an exact search-and-replace patch inside `self_source_dir` (with automatic baseline backup).
    pub fn patch_source_file(
        &self,
        path: &str,
        find: &str,
        replace: &str,
        replace_all: bool,
        reason: &str,
    ) -> Result<Value> {
        if !self.autonomy_enabled() {
            return Err(PezoError::SafetyRejected(
                "Autonomous self-modification is currently paused by user".into(),
            ));
        }
        if find.is_empty() {
            return Err(PezoError::Tool("patch_file 'find' cannot be empty".into()));
        }
        let (abs, rel) = self.resolve_self_path(path)?;
        let original = std::fs::read_to_string(&abs)
            .map_err(|e| PezoError::Tool(format!("failed to read '{rel}' for patch: {e}")))?;

        let occurrences = original.matches(find).count();
        if occurrences == 0 {
            return Err(PezoError::Tool(format!(
                "patch_file target text was not found in '{rel}'"
            )));
        }
        if occurrences > 1 && !replace_all {
            return Err(PezoError::Tool(format!(
                "patch_file target text matched {occurrences} times in '{rel}'; pass more context or set replace_all=true"
            )));
        }

        let updated = if replace_all {
            original.replace(find, replace)
        } else {
            original.replacen(find, replace, 1)
        };

        let backup = self.backup_before_edit(&abs, &rel)?;
        atomic_write(&abs, updated.as_bytes())?;
        let summary = if reason.trim().is_empty() {
            format!("Patched {occurrences} occurrence(s) in {rel}")
        } else {
            reason.trim().to_string()
        };
        self.record_edit(&rel, "patch", &summary, backup.clone())?;

        Ok(json!({
            "path": rel,
            "replacements": if replace_all { occurrences } else { 1 },
            "bytes_before": original.len(),
            "bytes_after": updated.len(),
            "backup": backup,
            "summary": summary,
        }))
    }

    /// Saves baseline copy (only once per file so `self_diff` & full rollback restore the clean original)
    /// plus a timestamped history snapshot before any modification.
    pub fn backup_before_edit(&self, abs_path: &Path, rel_path: &str) -> Result<Option<String>> {
        let baseline_path = self.baseline_dir.join(rel_path);
        if !baseline_path.exists() {
            if let Some(parent) = baseline_path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            if abs_path.is_file() {
                std::fs::copy(abs_path, &baseline_path)?;
            } else {
                std::fs::write(&baseline_path, NEW_FILE_MARKER)?;
            }
        }

        if abs_path.is_file() {
            let ts = Utc::now().format("%Y%m%d_%H%M%S_%3f").to_string();
            let safe_rel = rel_path.replace('/', "__");
            let hist_path = self.history_dir.join(format!("{ts}__{safe_rel}"));
            if let Some(parent) = hist_path.parent() {
                std::fs::create_dir_all(parent)?;
            }
            let _ = std::fs::copy(abs_path, &hist_path);
            return Ok(Some(hist_path.display().to_string()));
        }
        Ok(None)
    }

    /// Computes line diffs for every file modified/created since the clean baseline.
    pub fn diff_modified_files(&self) -> Result<Vec<SelfFileDiff>> {
        let mut diffs = Vec::new();
        for rel in self.modified_rel_paths() {
            let baseline_path = self.baseline_dir.join(&rel);
            let live_path = self.self_source_dir.join(&rel);
            let baseline_raw = std::fs::read_to_string(&baseline_path).unwrap_or_default();
            let is_created = baseline_raw == NEW_FILE_MARKER;

            if is_created {
                if !live_path.is_file() {
                    continue;
                }
                let live = std::fs::read_to_string(&live_path).unwrap_or_default();
                let added = live.lines().count();
                let preview: String = live
                    .lines()
                    .take(80)
                    .map(|l| format!("+{l}"))
                    .collect::<Vec<_>>()
                    .join("\n");
                diffs.push(SelfFileDiff {
                    path: rel,
                    status: "created".into(),
                    added_lines: added,
                    removed_lines: 0,
                    diff: preview,
                });
            } else if !live_path.is_file() {
                let removed = baseline_raw.lines().count();
                diffs.push(SelfFileDiff {
                    path: rel,
                    status: "deleted".into(),
                    added_lines: 0,
                    removed_lines: removed,
                    diff: baseline_raw
                        .lines()
                        .take(40)
                        .map(|l| format!("-{l}"))
                        .collect::<Vec<_>>()
                        .join("\n"),
                });
            } else {
                let live = std::fs::read_to_string(&live_path).unwrap_or_default();
                if live == baseline_raw {
                    continue;
                }
                let (added, removed, unified) = compute_compact_diff(&rel, &baseline_raw, &live);
                diffs.push(SelfFileDiff {
                    path: rel,
                    status: "modified".into(),
                    added_lines: added,
                    removed_lines: removed,
                    diff: unified,
                });
            }
        }
        Ok(diffs)
    }

    /// Restores one modified file (or ALL modified files if `path` is `None`) to its clean baseline.
    pub fn rollback(&self, path: Option<&str>) -> Result<Value> {
        let targets: Vec<String> = match path.map(str::trim).filter(|s| !s.is_empty()) {
            Some(p) => {
                let (_, rel) = self.resolve_self_path(p)?;
                vec![rel]
            }
            None => self.modified_rel_paths(),
        };

        let mut restored = Vec::new();
        for rel in targets {
            let baseline_path = self.baseline_dir.join(&rel);
            if !baseline_path.is_file() {
                continue;
            }
            let live_path = self.self_source_dir.join(&rel);
            let marker = std::fs::read_to_string(&baseline_path).unwrap_or_default();
            if marker == NEW_FILE_MARKER {
                if live_path.is_file() {
                    let _ = std::fs::remove_file(&live_path);
                }
            } else {
                if let Some(parent) = live_path.parent() {
                    std::fs::create_dir_all(parent)?;
                }
                std::fs::copy(&baseline_path, &live_path)?;
            }
            let _ = std::fs::remove_file(&baseline_path);
            restored.push(rel);
        }

        if !restored.is_empty() {
            let mut edits = self.recent_edits();
            edits.push(SelfEditRecord {
                id: Uuid::new_v4().to_string(),
                timestamp: Utc::now().to_rfc3339(),
                path: restored.join(", "),
                action: "rollback".into(),
                summary: format!("Rolled back {} file(s) to baseline", restored.len()),
                backup_path: None,
            });
            self.save_edits(&edits)?;
        }

        Ok(json!({
            "restored_count": restored.len(),
            "restored_files": restored,
        }))
    }

    pub fn record_edit(
        &self,
        path: &str,
        action: &str,
        summary: &str,
        backup_path: Option<String>,
    ) -> Result<()> {
        let mut edits = self.recent_edits();
        edits.push(SelfEditRecord {
            id: Uuid::new_v4().to_string(),
            timestamp: Utc::now().to_rfc3339(),
            path: path.to_string(),
            action: action.to_string(),
            summary: summary.to_string(),
            backup_path,
        });
        if edits.len() > 200 {
            let start = edits.len() - 200;
            edits = edits.split_off(start);
        }
        self.save_edits(&edits)
    }

    pub fn modified_rel_paths(&self) -> Vec<String> {
        if !self.baseline_dir.is_dir() {
            return Vec::new();
        }
        let mut list = Vec::new();
        for entry in WalkDir::new(&self.baseline_dir).into_iter().flatten() {
            if !entry.file_type().is_file() {
                continue;
            }
            if let Ok(rel) = entry.path().strip_prefix(&self.baseline_dir) {
                list.push(rel.to_string_lossy().replace('\\', "/"));
            }
        }
        list.sort();
        list
    }

    pub fn recent_edits(&self) -> Vec<SelfEditRecord> {
        load_json::<Vec<SelfEditRecord>>(&self.edits_path).unwrap_or_default()
    }

    fn save_edits(&self, edits: &[SelfEditRecord]) -> Result<()> {
        if let Some(parent) = self.edits_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(&self.edits_path, serde_json::to_string_pretty(edits)?)?;
        Ok(())
    }

    /// Publishes modified files inside `self_source_dir` straight to GitHub using pure-Rust HTTPS
    /// Git Data API (zero `git` binary needed on Android!): creates a new branch, commits, opens a PR,
    /// and optionally dispatches `.github/workflows/android-release.yml`.
    pub async fn publish_to_github(
        &self,
        branch_slug: &str,
        commit_message: &str,
        pr_title: Option<&str>,
        pr_body: Option<&str>,
        trigger_apk_build: bool,
    ) -> Result<Value> {
        let token = std::env::var("GITHUB_TOKEN")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                PezoError::Config(
                    "GITHUB_TOKEN is not configured. Open API Keys settings and paste a GitHub PAT (with `repo` and `workflow` scopes) so Pezo can push self-upgrades & open Pull Requests."
                        .into(),
                )
            })?;

        let modified = self.modified_rel_paths();
        if modified.is_empty() {
            return Err(PezoError::Config(
                "No modified files in self_source_dir to publish yet.".into(),
            ));
        }

        let cfg = self.config();
        let repo = cfg.github_repo.trim().trim_matches('/');
        let api_base = std::env::var("PEZO_GITHUB_API_BASE")
            .ok()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or_else(|| "https://api.github.com".to_string());
        let api_base = api_base.trim_end_matches('/');

        // 1. Get main ref HEAD commit SHA
        let ref_val: Value = self
            .gh_get(&format!("{api_base}/repos/{repo}/git/ref/heads/main"), &token)
            .await?;
        let base_sha = ref_val["object"]["sha"]
            .as_str()
            .ok_or_else(|| PezoError::Tool("GitHub response missing main HEAD sha".into()))?
            .to_string();

        // 2. Get base tree SHA
        let commit_val: Value = self
            .gh_get(&format!("{api_base}/repos/{repo}/git/commits/{base_sha}"), &token)
            .await?;
        let base_tree_sha = commit_val["tree"]["sha"]
            .as_str()
            .ok_or_else(|| PezoError::Tool("GitHub response missing base tree sha".into()))?
            .to_string();

        // 3. Create blobs for modified/created files (or null sha for deletions)
        let mut tree_entries = Vec::new();
        for rel in &modified {
            let live_path = self.self_source_dir.join(rel);
            if live_path.is_file() {
                let bytes = std::fs::read(&live_path)?;
                let b64 = base64::engine::general_purpose::STANDARD.encode(&bytes);
                let blob_val: Value = self
                    .gh_post(
                        &format!("{api_base}/repos/{repo}/git/blobs"),
                        &token,
                        &json!({ "content": b64, "encoding": "base64" }),
                    )
                    .await?;
                let blob_sha = blob_val["sha"]
                    .as_str()
                    .ok_or_else(|| PezoError::Tool(format!("GitHub blob missing sha for {rel}")))?;
                tree_entries.push(json!({
                    "path": rel,
                    "mode": "100644",
                    "type": "blob",
                    "sha": blob_sha,
                }));
            } else {
                tree_entries.push(json!({
                    "path": rel,
                    "mode": "100644",
                    "type": "blob",
                    "sha": Value::Null,
                }));
            }
        }

        // 4. Create tree
        let new_tree: Value = self
            .gh_post(
                &format!("{api_base}/repos/{repo}/git/trees"),
                &token,
                &json!({ "base_tree": base_tree_sha, "tree": tree_entries }),
            )
            .await?;
        let new_tree_sha = new_tree["sha"]
            .as_str()
            .ok_or_else(|| PezoError::Tool("GitHub response missing new tree sha".into()))?;

        // 5. Create commit
        let new_commit: Value = self
            .gh_post(
                &format!("{api_base}/repos/{repo}/git/commits"),
                &token,
                &json!({
                    "message": commit_message,
                    "tree": new_tree_sha,
                    "parents": [base_sha],
                }),
            )
            .await?;
        let new_commit_sha = new_commit["sha"]
            .as_str()
            .ok_or_else(|| PezoError::Tool("GitHub response missing new commit sha".into()))?;

        // 6. Create new branch (never force-push main)
        let slug: String = branch_slug
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() || c == '-' { c.to_ascii_lowercase() } else { '-' })
            .collect::<String>()
            .trim_matches('-')
            .to_string();
        let slug = if slug.is_empty() { "upgrade".to_string() } else { slug };
        let ts = Utc::now().format("%Y%m%d-%H%M%S").to_string();
        let branch = format!("{}/{ts}-{slug}", cfg.github_branch_prefix);

        self.gh_post(
            &format!("{api_base}/repos/{repo}/git/refs"),
            &token,
            &json!({
                "ref": format!("refs/heads/{branch}"),
                "sha": new_commit_sha,
            }),
        )
        .await?;

        // 7. Open Pull Request
        let title = pr_title
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(commit_message);
        let default_body = format!(
            "Autonomous self-upgrade generated by **Pezo v{}**.\n\nModified files ({}):\n{}",
            env!("CARGO_PKG_VERSION"),
            modified.len(),
            modified.iter().map(|m| format!("- `{m}`")).collect::<Vec<_>>().join("\n")
        );
        let body = pr_body
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or(&default_body);

        let pr_val: Value = self
            .gh_post(
                &format!("{api_base}/repos/{repo}/pulls"),
                &token,
                &json!({
                    "title": title,
                    "body": body,
                    "head": branch,
                    "base": "main",
                }),
            )
            .await?;
        let pr_url = pr_val["html_url"].as_str().unwrap_or("").to_string();

        // 8. Optional APK workflow dispatch
        let mut workflow_triggered = false;
        let mut workflow_note = "not requested".to_string();
        if trigger_apk_build {
            let wf_url = format!("{api_base}/repos/{repo}/actions/workflows/android-release.yml/dispatches");
            match self
                .http
                .post(&wf_url)
                .bearer_auth(&token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28")
                .json(&json!({ "ref": branch }))
                .send()
                .await
            {
                Ok(resp) if resp.status().is_success() || resp.status().as_u16() == 204 => {
                    workflow_triggered = true;
                    workflow_note = "dispatched android-release.yml".into();
                }
                Ok(resp) => {
                    workflow_note = format!("workflow dispatch returned HTTP {}", resp.status());
                }
                Err(e) => {
                    workflow_note = format!("workflow dispatch error: {e}");
                }
            }
        }

        let _ = self.record_edit(
            &modified.join(", "),
            "publish_github",
            &format!("Opened PR {pr_url} on branch {branch}"),
            None,
        );

        Ok(json!({
            "repo": repo,
            "branch": branch,
            "commit_sha": new_commit_sha,
            "pr_url": pr_url,
            "modified_files": modified,
            "workflow_triggered": workflow_triggered,
            "workflow_note": workflow_note,
        }))
    }

    async fn gh_get(&self, url: &str, token: &str) -> Result<Value> {
        let resp = self
            .http
            .get(url)
            .bearer_auth(token)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .send()
            .await
            .map_err(|e| PezoError::Tool(format!("GitHub GET error: {e}")))?;
        let status = resp.status();
        if !status.is_success() {
            let txt: String = resp.text().await.unwrap_or_default().chars().take(240).collect();
            return Err(PezoError::Tool(format!("GitHub GET {url} failed [{status}]: {txt}")));
        }
        resp.json::<Value>()
            .await
            .map_err(|e| PezoError::Tool(format!("GitHub JSON error: {e}")))
    }

    async fn gh_post(&self, url: &str, token: &str, body: &Value) -> Result<Value> {
        let resp = self
            .http
            .post(url)
            .bearer_auth(token)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .json(body)
            .send()
            .await
            .map_err(|e| PezoError::Tool(format!("GitHub POST error: {e}")))?;
        let status = resp.status();
        if !status.is_success() {
            let txt: String = resp.text().await.unwrap_or_default().chars().take(240).collect();
            return Err(PezoError::Tool(format!("GitHub POST {url} failed [{status}]: {txt}")));
        }
        let text = resp.text().await.unwrap_or_default();
        if text.trim().is_empty() {
            return Ok(json!({}));
        }
        serde_json::from_str::<Value>(&text)
            .map_err(|e| PezoError::Tool(format!("GitHub JSON error: {e}")))
    }
}

pub fn is_secret_filename(name: &str) -> bool {
    let lower = name.to_lowercase();
    lower == ".env"
        || lower.starts_with(".env.")
        || lower.ends_with(".env")
        || lower.ends_with(".keystore")
        || lower.ends_with(".jks")
        || lower.ends_with(".pem")
}

pub fn is_secret_path(raw: &str) -> bool {
    let p = Path::new(raw);
    if let Some(name) = p.file_name().and_then(|n| n.to_str()) {
        if is_secret_filename(name) {
            return true;
        }
    }
    raw.split(&['/', '\\'][..])
        .any(|seg| is_secret_filename(seg))
}

fn normalize_lexical(path: &Path) -> PathBuf {
    let mut normalized = PathBuf::new();
    for comp in path.components() {
        match comp {
            Component::Prefix(p) => normalized.push(p.as_os_str()),
            Component::RootDir => normalized.push(comp.as_os_str()),
            Component::CurDir => {}
            Component::ParentDir => {
                normalized.pop();
            }
            Component::Normal(part) => normalized.push(part),
        }
    }
    normalized
}

fn classify_source_file(rel: &str) -> &'static str {
    if rel.starts_with("crates/pezo-core/") {
        "rust_core"
    } else if rel.starts_with("crates/pezo-cli/") {
        "rust_cli"
    } else if rel.starts_with("android/") && rel.ends_with(".kt") {
        "android_kotlin"
    } else if rel.contains("/res/layout/") {
        "android_layout"
    } else if rel.starts_with("android/") && rel.contains("/res/") {
        "android_res"
    } else if rel.starts_with(".github/") || rel.ends_with("Cargo.toml") || rel.ends_with(".gradle.kts") {
        "build_ci"
    } else if rel.starts_with("docs/") || rel.ends_with(".md") {
        "docs"
    } else {
        "other"
    }
}

fn is_likely_text(rel: &str) -> bool {
    const EXTS: &[&str] = &[
        ".rs", ".kt", ".kts", ".xml", ".toml", ".yml", ".yaml", ".json", ".md", ".txt", ".pro",
        ".gradle", ".properties", ".sh",
    ];
    let lower = rel.to_lowercase();
    EXTS.iter().any(|e| lower.ends_with(e))
}

fn atomic_write(path: &Path, bytes: &[u8]) -> Result<()> {
    let tmp = path.with_extension("pezo_tmp");
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, path)?;
    Ok(())
}

fn load_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Option<T> {
    let raw = std::fs::read_to_string(path).ok()?;
    serde_json::from_str(&raw).ok()
}

fn compute_compact_diff(path: &str, before: &str, after: &str) -> (usize, usize, String) {
    let a: Vec<&str> = before.lines().collect();
    let b: Vec<&str> = after.lines().collect();
    let mut prefix = 0usize;
    while prefix < a.len() && prefix < b.len() && a[prefix] == b[prefix] {
        prefix += 1;
    }
    let mut suffix = 0usize;
    while suffix < a.len().saturating_sub(prefix)
        && suffix < b.len().saturating_sub(prefix)
        && a[a.len() - 1 - suffix] == b[b.len() - 1 - suffix]
    {
        suffix += 1;
    }
    let a_end = a.len().saturating_sub(suffix);
    let b_end = b.len().saturating_sub(suffix);
    let removed = a_end.saturating_sub(prefix);
    let added = b_end.saturating_sub(prefix);

    let ctx_start = prefix.saturating_sub(2);
    let mut out = format!("--- a/{path}\n+++ b/{path}\n@@ -{},{} +{},{} @@\n", ctx_start + 1, (a_end - ctx_start) + 2.min(suffix), ctx_start + 1, (b_end - ctx_start) + 2.min(suffix));
    for line in &a[ctx_start..prefix] {
        out.push(' ');
        out.push_str(line);
        out.push('\n');
    }
    for line in a[prefix..a_end].iter().take(40) {
        out.push('-');
        out.push_str(line);
        out.push('\n');
    }
    for line in b[prefix..b_end].iter().take(40) {
        out.push('+');
        out.push_str(line);
        out.push('\n');
    }
    for line in b[b_end..].iter().take(2) {
        out.push(' ');
        out.push_str(line);
        out.push('\n');
    }
    (added, removed, out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{routing::{get, post}, Json, Router};
    use tempfile::tempdir;

    #[test]
    fn indexes_patches_diffs_rolls_back_and_blocks_env_secrets() {
        let dir = tempdir().unwrap();
        let ws = dir.path().join("workspace");
        let src = dir.path().join("pezo_source");
        std::fs::create_dir_all(src.join("crates/pezo-core/src")).unwrap();
        std::fs::create_dir_all(&ws).unwrap();
        std::fs::write(src.join("Cargo.toml"), "[workspace]\nversion = \"0.7.0\"\n").unwrap();
        std::fs::write(
            src.join("crates/pezo-core/src/voice.rs"),
            "pub fn greet() -> &'static str {\n    \"old\"\n}\n",
        )
        .unwrap();
        std::fs::write(src.join(".env"), "NVIDIA_API_KEY=secret").unwrap();

        let mgr = SelfDevManager::new(ws, src.clone(), "mngx808/pezo".into());
        assert!(mgr.source_available());

        let indexed = mgr.index_source_files(None);
        assert!(indexed.iter().any(|f| f.path == "crates/pezo-core/src/voice.rs"));
        assert!(!indexed.iter().any(|f| f.path.contains(".env")));

        // Secret protection
        assert!(mgr.read_source_file(".env", None, None).is_err());
        assert!(mgr.write_source_file(".env", "HACK=1", "bad").is_err());
        assert!(mgr.read_source_file("../../etc/passwd", None, None).is_err());

        // Patch & diff
        let patched = mgr
            .patch_source_file(
                "crates/pezo-core/src/voice.rs",
                "\"old\"",
                "\"new_v2\"",
                false,
                "upgrade voice greeting",
            )
            .unwrap();
        assert_eq!(patched["replacements"], 1);
        assert!(std::fs::read_to_string(src.join("crates/pezo-core/src/voice.rs"))
            .unwrap()
            .contains("new_v2"));

        let diffs = mgr.diff_modified_files().unwrap();
        assert_eq!(diffs.len(), 1);
        assert_eq!(diffs[0].status, "modified");
        assert!(diffs[0].diff.contains("-\"old\"") || diffs[0].diff.contains("-    \"old\""));
        assert!(diffs[0].diff.contains("new_v2"));

        // Rollback
        let rb = mgr.rollback(Some("crates/pezo-core/src/voice.rs")).unwrap();
        assert_eq!(rb["restored_count"], 1);
        assert!(std::fs::read_to_string(src.join("crates/pezo-core/src/voice.rs"))
            .unwrap()
            .contains("\"old\""));
        assert!(mgr.modified_rel_paths().is_empty());

        // Created file rollback removes file cleanly
        mgr.write_source_file("docs/NEW_NOTE.md", "# Self note\n", "create note")
            .unwrap();
        assert!(src.join("docs/NEW_NOTE.md").is_file());
        mgr.rollback(None).unwrap();
        assert!(!src.join("docs/NEW_NOTE.md").exists());
    }

    #[tokio::test]
    async fn publishes_self_edits_to_github_pr_via_rest_api() {
        let dir = tempdir().unwrap();
        let ws = dir.path().join("workspace");
        let src = dir.path().join("pezo_source");
        std::fs::create_dir_all(src.join("crates/pezo-core/src")).unwrap();
        std::fs::create_dir_all(&ws).unwrap();
        std::fs::write(src.join("crates/pezo-core/src/lib.rs"), "pub fn v() -> u32 { 1 }\n").unwrap();

        let mgr = SelfDevManager::new(ws, src, "mngx808/pezo".into());
        mgr.patch_source_file("crates/pezo-core/src/lib.rs", "{ 1 }", "{ 2 }", false, "bump")
            .unwrap();

        let mock = Router::new()
            .route("/repos/mngx808/pezo/git/ref/heads/main", get(|| async { Json(json!({ "object": { "sha": "base123" } })) }))
            .route("/repos/mngx808/pezo/git/commits/base123", get(|| async { Json(json!({ "tree": { "sha": "tree123" } })) }))
            .route("/repos/mngx808/pezo/git/blobs", post(|| async { Json(json!({ "sha": "blob123" })) }))
            .route("/repos/mngx808/pezo/git/trees", post(|| async { Json(json!({ "sha": "newtree123" })) }))
            .route("/repos/mngx808/pezo/git/commits", post(|| async { Json(json!({ "sha": "newcommit123" })) }))
            .route("/repos/mngx808/pezo/git/refs", post(|| async { Json(json!({ "ref": "refs/heads/ok" })) }))
            .route("/repos/mngx808/pezo/pulls", post(|| async { Json(json!({ "html_url": "https://github.com/mngx808/pezo/pull/42" })) }))
            .route("/repos/mngx808/pezo/actions/workflows/android-release.yml/dispatches", post(|| async { axum::http::StatusCode::NO_CONTENT }));

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, mock).await.unwrap();
        });

        std::env::set_var("GITHUB_TOKEN", "ghp_mock_token_12345");
        std::env::set_var("PEZO_GITHUB_API_BASE", format!("http://{addr}"));
        let res = mgr
            .publish_to_github("bump-v", "chore: bump v", None, None, true)
            .await
            .unwrap();
        std::env::remove_var("GITHUB_TOKEN");
        std::env::remove_var("PEZO_GITHUB_API_BASE");

        assert_eq!(res["pr_url"], "https://github.com/mngx808/pezo/pull/42");
        assert_eq!(res["workflow_triggered"], true);
    }
}
