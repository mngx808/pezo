use std::path::{Component, Path, PathBuf};

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::process::Command;
use walkdir::WalkDir;

use crate::error::{PezoError, Result};
use crate::self_dev::{is_secret_filename, is_secret_path};

const MAX_OUTPUT_BYTES: usize = 32 * 1024;

/// Built-in & self-evolution tools executed by `pezo-core`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(tag = "tool", rename_all = "snake_case")]
pub enum ToolCall {
    ReadFile {
        path: String,
        #[serde(default)]
        start_line: Option<usize>,
        #[serde(default)]
        end_line: Option<usize>,
    },
    WriteFile {
        path: String,
        content: String,
        #[serde(default)]
        reason: String,
    },
    PatchFile {
        path: String,
        find: String,
        replace: String,
        #[serde(default)]
        replace_all: bool,
        #[serde(default)]
        reason: String,
    },
    DeleteFile {
        path: String,
    },
    ListDir {
        #[serde(default = "default_dot")]
        path: String,
        #[serde(default = "default_depth")]
        max_depth: usize,
    },
    SearchFiles {
        query: String,
        #[serde(default = "default_dot")]
        path: String,
    },
    RunShell {
        command: String,
    },
    McpCall {
        server_id: String,
        tool_name: String,
        #[serde(default)]
        arguments: Value,
    },
    WebFetch {
        url: String,
        #[serde(default)]
        render_js: bool,
    },
    WebSearch {
        query: String,
        #[serde(default = "default_web_search_max")]
        max_results: usize,
    },
    SelfInspect {
        #[serde(default)]
        query: Option<String>,
    },
    SelfDiff,
    RollbackFile {
        #[serde(default)]
        path: Option<String>,
    },
    SelfEvolveRuntime {
        action: String,
        #[serde(default)]
        name: Option<String>,
        #[serde(default)]
        value: Option<String>,
        #[serde(default)]
        description: Option<String>,
        #[serde(default)]
        enabled: Option<bool>,
    },
    SelfPublishGithub {
        branch_slug: String,
        commit_message: String,
        #[serde(default)]
        pr_title: Option<String>,
        #[serde(default)]
        pr_body: Option<String>,
        #[serde(default)]
        trigger_apk_build: bool,
    },
    ManageModels {
        action: String,
        #[serde(default)]
        model_ids: Vec<String>,
        #[serde(default)]
        provider: Option<String>,
        #[serde(default)]
        custom_provider: Option<crate::app_control::CustomProviderConfig>,
    },
    UpdateUiConfig {
        #[serde(flatten)]
        patch: crate::app_control::UiConfigPatch,
    },
    AppGuide {
        #[serde(default)]
        query: Option<String>,
    },
    NavigateApp {
        target: String,
        #[serde(default)]
        tab: Option<String>,
        #[serde(default)]
        toggle_setting: Option<String>,
        #[serde(default)]
        value: Option<Value>,
        #[serde(default)]
        message: String,
    },
    SshExec {
        server_id: String,
        command: String,
        #[serde(default = "default_ssh_timeout")]
        timeout_secs: u64,
    },
    CliBridgeExec {
        cli_id: String,
        prompt_or_command: String,
    },
    BrowserOpen {
        url: String,
    },
    BrowserReadDom {
        #[serde(default)]
        selector: Option<String>,
    },
    BrowserScreenshot,
    BrowserClick {
        selector: String,
    },
    BrowserType {
        selector: String,
        text: String,
    },
    BrowserEvalJs {
        script: String,
    },
    BrowserPreviewHtml {
        html: String,
        #[serde(default)]
        title: Option<String>,
    },
}

fn default_web_search_max() -> usize {
    5
}

fn default_ssh_timeout() -> u64 {
    30
}

fn default_dot() -> String {
    ".".to_string()
}

fn default_depth() -> usize {
    3
}

impl ToolCall {
    pub fn tool_name(&self) -> &'static str {
        match self {
            ToolCall::ReadFile { .. } => "read_file",
            ToolCall::WriteFile { .. } => "write_file",
            ToolCall::PatchFile { .. } => "patch_file",
            ToolCall::DeleteFile { .. } => "delete_file",
            ToolCall::ListDir { .. } => "list_dir",
            ToolCall::SearchFiles { .. } => "search_files",
            ToolCall::RunShell { .. } => "run_shell",
            ToolCall::McpCall { .. } => "mcp_call",
            ToolCall::WebFetch { .. } => "web_fetch",
            ToolCall::WebSearch { .. } => "web_search",
            ToolCall::SelfInspect { .. } => "self_inspect",
            ToolCall::SelfDiff => "self_diff",
            ToolCall::RollbackFile { .. } => "rollback_file",
            ToolCall::SelfEvolveRuntime { .. } => "self_evolve_runtime",
            ToolCall::SelfPublishGithub { .. } => "self_publish_github",
            ToolCall::ManageModels { .. } => "manage_models",
            ToolCall::UpdateUiConfig { .. } => "update_ui_config",
            ToolCall::AppGuide { .. } => "app_guide",
            ToolCall::NavigateApp { .. } => "navigate_app",
            ToolCall::SshExec { .. } => "ssh_exec",
            ToolCall::CliBridgeExec { .. } => "cli_bridge_exec",
            ToolCall::BrowserOpen { .. } => "browser_open",
            ToolCall::BrowserReadDom { .. } => "browser_read_dom",
            ToolCall::BrowserScreenshot => "browser_screenshot",
            ToolCall::BrowserClick { .. } => "browser_click",
            ToolCall::BrowserType { .. } => "browser_type",
            ToolCall::BrowserEvalJs { .. } => "browser_eval_js",
            ToolCall::BrowserPreviewHtml { .. } => "browser_preview_html",
        }
    }

    pub fn args_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|_| "{}".to_string())
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ToolOutput {
    pub tool: String,
    pub summary: String,
    pub data: Value,
}

/// Executes workspace-sandboxed and optional `self_source_root` file operations & shell commands,
/// strictly blocking `.env` secret access and `..` path traversal escapes.
#[derive(Debug, Clone)]
pub struct ToolExecutor {
    workspace_root: PathBuf,
    self_source_root: Option<PathBuf>,
}

impl ToolExecutor {
    pub fn new(workspace_root: PathBuf) -> Self {
        let canonical = workspace_root
            .canonicalize()
            .unwrap_or(workspace_root);
        Self {
            workspace_root: canonical,
            self_source_root: None,
        }
    }

    pub fn with_self_source_root(mut self, root: PathBuf) -> Self {
        let canonical = root.canonicalize().unwrap_or(root);
        self.self_source_root = Some(canonical);
        self
    }

    pub fn workspace_root(&self) -> &Path {
        &self.workspace_root
    }

    pub fn self_source_root(&self) -> Option<&Path> {
        self.self_source_root.as_deref()
    }

    pub fn is_self_source_hint(raw: &str) -> bool {
        let trimmed = raw
            .trim()
            .strip_prefix("self:")
            .unwrap_or(raw.trim())
            .trim_start_matches("./");
        matches!(
            trimmed,
            "self" | "pezo_source" | "crates" | "android" | "docs" | ".github" | "registry" | "Cargo.toml"
        ) || trimmed.starts_with("pezo_source/")
            || trimmed.starts_with("crates/")
            || trimmed.starts_with("android/")
            || trimmed.starts_with("docs/")
            || trimmed.starts_with(".github/")
            || trimmed.starts_with("registry/")
    }

    /// Resolves a path strictly inside `workspace_root` (or `self_source_root` for self-source prefixes),
    /// rejecting `..` escapes and blocking `.env` secret files.
    pub fn resolve_safe_path(&self, raw: &str) -> Result<PathBuf> {
        let cleaned = raw.trim();
        let without_prefix = cleaned
            .strip_prefix("self:")
            .unwrap_or(cleaned);

        if is_secret_path(without_prefix) {
            return Err(PezoError::SafetyRejected(format!(
                "refusing direct access to secret/env file '{raw}'"
            )));
        }

        let input = Path::new(without_prefix);
        if !input.is_absolute() && Self::is_self_source_hint(cleaned) {
            if let Some(ref self_root) = self.self_source_root {
                let rel = without_prefix
                    .trim_start_matches("./")
                    .strip_prefix("pezo_source/")
                    .unwrap_or(without_prefix.trim_start_matches("./"));
                let rel_clean = if rel == "pezo_source" || rel == "self" {
                    "."
                } else {
                    rel
                };
                // Prefer workspace_root if the exact file already exists there
                let ws_try = normalize_lexical(&self.workspace_root.join(rel_clean));
                let self_try = normalize_lexical(&self_root.join(rel_clean));
                if !ws_try.exists() || self_root == &self.workspace_root || cleaned.starts_with("self:") {
                    return validate_within_root(&self_try, self_root, raw);
                }
                if self_try.exists() && !ws_try.exists() {
                    return validate_within_root(&self_try, self_root, raw);
                }
            }
        }

        let candidate = if input.is_absolute() {
            input.to_path_buf()
        } else {
            self.workspace_root.join(input)
        };
        let normalized = normalize_lexical(&candidate);

        if let Ok(p) = validate_within_root(&normalized, &self.workspace_root, raw) {
            return Ok(p);
        }
        if let Some(ref self_root) = self.self_source_root {
            if let Ok(p) = validate_within_root(&normalized, self_root, raw) {
                return Ok(p);
            }
        }

        Err(PezoError::Tool(format!(
            "path '{raw}' escapes workspace root '{}'",
            self.workspace_root.display()
        )))
    }

    pub async fn execute(&self, call: &ToolCall) -> Result<ToolOutput> {
        match call {
            ToolCall::ReadFile { path, start_line, end_line } => {
                self.read_file(path, *start_line, *end_line)
            }
            ToolCall::WriteFile { path, content, .. } => self.write_file(path, content),
            ToolCall::PatchFile { path, find, replace, replace_all, .. } => {
                self.patch_file(path, find, replace, *replace_all)
            }
            ToolCall::DeleteFile { path } => self.delete_file(path),
            ToolCall::ListDir { path, max_depth } => self.list_dir(path, *max_depth),
            ToolCall::SearchFiles { query, path } => self.search_files(query, path),
            ToolCall::RunShell { command } => self.run_shell(command).await,
            ToolCall::McpCall { server_id, tool_name, .. } => Err(PezoError::Mcp(format!(
                "MCP tool '{server_id}/{tool_name}' must be dispatched through AgentEngine/McpSandboxManager"
            ))),
            ToolCall::WebFetch { url, .. } => Err(PezoError::Tool(format!(
                "WebFetch for '{url}' must be dispatched through AgentEngine/WebFetcher"
            ))),
            ToolCall::WebSearch { query, .. } => Err(PezoError::Tool(format!(
                "WebSearch for '{query}' must be dispatched through AgentEngine/WebFetcher"
            ))),
            ToolCall::SelfInspect { .. }
            | ToolCall::SelfDiff
            | ToolCall::RollbackFile { .. }
            | ToolCall::SelfEvolveRuntime { .. }
            | ToolCall::SelfPublishGithub { .. }
            | ToolCall::ManageModels { .. }
            | ToolCall::UpdateUiConfig { .. }
            | ToolCall::AppGuide { .. }
            | ToolCall::NavigateApp { .. }
            | ToolCall::SshExec { .. }
            | ToolCall::CliBridgeExec { .. }
            | ToolCall::BrowserOpen { .. }
            | ToolCall::BrowserReadDom { .. }
            | ToolCall::BrowserScreenshot
            | ToolCall::BrowserClick { .. }
            | ToolCall::BrowserType { .. }
            | ToolCall::BrowserEvalJs { .. }
            | ToolCall::BrowserPreviewHtml { .. } => Err(PezoError::Tool(format!(
                "Tool '{}' must be dispatched through AgentEngine",
                call.tool_name()
            ))),
        }
    }

    fn read_file(
        &self,
        path: &str,
        start_line: Option<usize>,
        end_line: Option<usize>,
    ) -> Result<ToolOutput> {
        let resolved = self.resolve_safe_path(path)?;
        let content = std::fs::read_to_string(&resolved).map_err(|e| {
            PezoError::Tool(format!("failed to read '{}': {e}", resolved.display()))
        })?;
        let display = if start_line.is_some() || end_line.is_some() {
            let lines: Vec<&str> = content.lines().collect();
            let total = lines.len();
            let start = start_line.unwrap_or(1).max(1);
            let end = end_line.unwrap_or(total).min(total);
            let mut out = String::new();
            if start <= end && total > 0 {
                for idx in start..=end {
                    let row = format!("{idx:>4}: {}\n", lines[idx - 1]);
                    if out.len() + row.len() > MAX_OUTPUT_BYTES {
                        out.push_str("...[truncated]\n");
                        break;
                    }
                    out.push_str(&row);
                }
            }
            out
        } else {
            truncate_str(&content, MAX_OUTPUT_BYTES)
        };
        Ok(ToolOutput {
            tool: "read_file".to_string(),
            summary: format!("Read {} bytes from {path}", content.len()),
            data: json!({
                "path": path,
                "bytes": content.len(),
                "total_lines": content.lines().count(),
                "content": display,
            }),
        })
    }

    fn write_file(&self, path: &str, content: &str) -> Result<ToolOutput> {
        let resolved = self.resolve_safe_path(path)?;
        if let Some(parent) = resolved.parent() {
            std::fs::create_dir_all(parent)?;
        }
        std::fs::write(&resolved, content).map_err(|e| {
            PezoError::Tool(format!("failed to write '{}': {e}", resolved.display()))
        })?;
        Ok(ToolOutput {
            tool: "write_file".to_string(),
            summary: format!("Wrote {} bytes to {path}", content.len()),
            data: json!({
                "path": path,
                "bytes": content.len(),
            }),
        })
    }

    fn patch_file(
        &self,
        path: &str,
        find: &str,
        replace: &str,
        replace_all: bool,
    ) -> Result<ToolOutput> {
        if find.is_empty() {
            return Err(PezoError::Tool("patch_file 'find' cannot be empty".into()));
        }
        let resolved = self.resolve_safe_path(path)?;
        let original = std::fs::read_to_string(&resolved).map_err(|e| {
            PezoError::Tool(format!("failed to read '{}': {e}", resolved.display()))
        })?;
        let occurrences = original.matches(find).count();
        if occurrences == 0 {
            return Err(PezoError::Tool(format!(
                "patch_file target text not found in '{path}'"
            )));
        }
        if occurrences > 1 && !replace_all {
            return Err(PezoError::Tool(format!(
                "patch_file matched {occurrences} times in '{path}'; add more context or set replace_all=true"
            )));
        }
        let updated = if replace_all {
            original.replace(find, replace)
        } else {
            original.replacen(find, replace, 1)
        };
        std::fs::write(&resolved, &updated)?;
        Ok(ToolOutput {
            tool: "patch_file".to_string(),
            summary: format!("Patched {path}"),
            data: json!({
                "path": path,
                "replacements": if replace_all { occurrences } else { 1 },
            }),
        })
    }

    fn delete_file(&self, path: &str) -> Result<ToolOutput> {
        let resolved = self.resolve_safe_path(path)?;
        if !resolved.exists() {
            return Err(PezoError::Tool(format!("file '{path}' does not exist")));
        }
        if resolved.is_dir() {
            return Err(PezoError::Tool(format!(
                "refusing to delete directory '{path}' via delete_file"
            )));
        }
        std::fs::remove_file(&resolved)?;
        Ok(ToolOutput {
            tool: "delete_file".to_string(),
            summary: format!("Deleted file {path}"),
            data: json!({ "path": path, "deleted": true }),
        })
    }

    fn list_dir(&self, path: &str, max_depth: usize) -> Result<ToolOutput> {
        let depth = max_depth.clamp(1, 6);
        let mut entries = Vec::new();
        let resolved = self.resolve_safe_path(path)?;
        let base_root = if let Some(ref self_root) = self.self_source_root {
            if resolved.starts_with(self_root) && !resolved.starts_with(&self.workspace_root) {
                self_root.as_path()
            } else {
                self.workspace_root.as_path()
            }
        } else {
            self.workspace_root.as_path()
        };

        collect_dir_entries(&resolved, base_root, "", depth, &mut entries, 200);

        if path.trim() == "." {
            if let Some(ref self_root) = self.self_source_root {
                if self_root != &self.workspace_root && self_root.is_dir() && entries.len() < 200 {
                    collect_dir_entries(self_root, self_root, "pezo_source/", depth.min(3), &mut entries, 200);
                }
            }
        }

        Ok(ToolOutput {
            tool: "list_dir".to_string(),
            summary: format!("Listed {} entries under {path}", entries.len()),
            data: json!({ "entries": entries }),
        })
    }

    fn search_files(&self, query: &str, path: &str) -> Result<ToolOutput> {
        let q_lower = query.to_lowercase();
        let mut matches = Vec::new();
        let resolved = self.resolve_safe_path(path)?;
        let base_root = if let Some(ref self_root) = self.self_source_root {
            if resolved.starts_with(self_root) && !resolved.starts_with(&self.workspace_root) {
                self_root.as_path()
            } else {
                self.workspace_root.as_path()
            }
        } else {
            self.workspace_root.as_path()
        };

        search_tree(&resolved, base_root, "", &q_lower, &mut matches, 50);

        if path.trim() == "." && matches.len() < 50 {
            if let Some(ref self_root) = self.self_source_root {
                if self_root != &self.workspace_root && self_root.is_dir() {
                    search_tree(self_root, self_root, "pezo_source/", &q_lower, &mut matches, 50);
                }
            }
        }

        Ok(ToolOutput {
            tool: "search_files".to_string(),
            summary: format!("Found {} matches for '{query}'", matches.len()),
            data: json!({ "query": query, "matches": matches }),
        })
    }

    async fn run_shell(&self, command: &str) -> Result<ToolOutput> {
        let cwd = match &self.self_source_root {
            Some(self_root)
                if (command.contains("cargo ") || command.contains("git "))
                    && self_root.is_dir() =>
            {
                self_root.as_path()
            }
            _ => self.workspace_root.as_path(),
        };
        let output = Command::new("sh")
            .arg("-c")
            .arg(command)
            .current_dir(cwd)
            .output()
            .await
            .map_err(|e| PezoError::Tool(format!("failed to spawn shell: {e}")))?;

        let code = output.status.code().unwrap_or(-1);
        let stdout = truncate_str(&String::from_utf8_lossy(&output.stdout), MAX_OUTPUT_BYTES);
        let stderr = truncate_str(&String::from_utf8_lossy(&output.stderr), MAX_OUTPUT_BYTES);

        if !output.status.success() {
            return Err(PezoError::Tool(format!(
                "shell command exited with code {code}: {}",
                if stderr.is_empty() { stdout } else { stderr }
            )));
        }

        Ok(ToolOutput {
            tool: "run_shell".to_string(),
            summary: format!("Shell command succeeded (exit 0): {command}"),
            data: json!({
                "command": command,
                "exit_code": code,
                "stdout": stdout,
                "stderr": stderr,
            }),
        })
    }
}

fn normalize_lexical(candidate: &Path) -> PathBuf {
    let mut normalized = PathBuf::new();
    for comp in candidate.components() {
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

fn validate_within_root(normalized: &Path, root: &Path, raw: &str) -> Result<PathBuf> {
    let root_canon = root.canonicalize().unwrap_or_else(|_| root.to_path_buf());
    let check_path = if normalized.exists() {
        normalized.canonicalize()?
    } else if let Some(parent) = normalized.parent() {
        if parent.exists() {
            parent
                .canonicalize()?
                .join(normalized.file_name().unwrap_or_default())
        } else {
            normalized.to_path_buf()
        }
    } else {
        normalized.to_path_buf()
    };

    if !check_path.starts_with(&root_canon) {
        return Err(PezoError::Tool(format!(
            "path '{raw}' escapes root '{}'",
            root_canon.display()
        )));
    }
    Ok(check_path)
}

fn collect_dir_entries(
    resolved: &Path,
    base_root: &Path,
    prefix: &str,
    depth: usize,
    entries: &mut Vec<Value>,
    limit: usize,
) {
    for entry in WalkDir::new(resolved)
        .max_depth(depth)
        .into_iter()
        .filter_entry(|e| {
            let name = e.file_name().to_string_lossy();
            !matches!(
                name.as_ref(),
                ".git" | "target" | "node_modules" | "build" | ".gradle" | ".pezo"
            ) && !is_secret_filename(&name)
        })
        .flatten()
    {
        if entry.path() == resolved {
            continue;
        }
        let rel = entry
            .path()
            .strip_prefix(base_root)
            .unwrap_or(entry.path())
            .to_string_lossy()
            .replace('\\', "/");
        entries.push(json!({
            "path": format!("{prefix}{rel}"),
            "is_dir": entry.file_type().is_dir(),
        }));
        if entries.len() >= limit {
            break;
        }
    }
}

fn search_tree(
    resolved: &Path,
    base_root: &Path,
    prefix: &str,
    q_lower: &str,
    matches: &mut Vec<Value>,
    limit: usize,
) {
    for entry in WalkDir::new(resolved)
        .into_iter()
        .filter_entry(|e| {
            let name = e.file_name().to_string_lossy();
            !matches!(
                name.as_ref(),
                ".git" | "target" | "node_modules" | "build" | ".gradle" | ".pezo" | "jniLibs"
            ) && !is_secret_filename(&name)
        })
        .flatten()
    {
        if !entry.file_type().is_file() {
            continue;
        }
        if let Ok(text) = std::fs::read_to_string(entry.path()) {
            for (idx, line) in text.lines().enumerate() {
                if line.to_lowercase().contains(q_lower) {
                    let rel = entry
                        .path()
                        .strip_prefix(base_root)
                        .unwrap_or(entry.path())
                        .to_string_lossy()
                        .replace('\\', "/");
                    matches.push(json!({
                        "path": format!("{prefix}{rel}"),
                        "line": idx + 1,
                        "snippet": truncate_str(line.trim(), 200),
                    }));
                    if matches.len() >= limit {
                        return;
                    }
                }
            }
        }
    }
}

fn truncate_str(s: &str, max_bytes: usize) -> String {
    if s.len() <= max_bytes {
        return s.to_string();
    }
    let mut end = max_bytes;
    while !s.is_char_boundary(end) && end > 0 {
        end -= 1;
    }
    format!("{}...[truncated]", &s[..end])
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[tokio::test]
    async fn file_tools_work_and_block_workspace_escape() {
        let dir = tempdir().unwrap();
        let exec = ToolExecutor::new(dir.path().to_path_buf());

        exec.execute(&ToolCall::WriteFile {
            path: "notes/hello.txt".into(),
            content: "Hello Pezo Core".into(),
            reason: String::new(),
        })
        .await
        .unwrap();

        let read = exec
            .execute(&ToolCall::ReadFile {
                path: "notes/hello.txt".into(),
                start_line: None,
                end_line: None,
            })
            .await
            .unwrap();
        assert_eq!(read.data["content"], "Hello Pezo Core");

        let search = exec
            .execute(&ToolCall::SearchFiles {
                query: "pezo".into(),
                path: ".".into(),
            })
            .await
            .unwrap();
        assert_eq!(search.data["matches"].as_array().unwrap().len(), 1);

        let escape = exec
            .execute(&ToolCall::ReadFile {
                path: "../../etc/passwd".into(),
                start_line: None,
                end_line: None,
            })
            .await;
        assert!(escape.is_err());

        // Block secret .env access
        let env_block = exec
            .execute(&ToolCall::ReadFile {
                path: ".env".into(),
                start_line: None,
                end_line: None,
            })
            .await;
        assert!(env_block.is_err());
    }
}
