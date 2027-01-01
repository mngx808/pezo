use std::sync::Arc;

use serde::{Deserialize, Serialize};

use crate::tools::ToolCall;

/// Classification of a tool call's operational risk.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RiskLevel {
    Safe,
    Moderate,
    Destructive,
}

impl std::fmt::Display for RiskLevel {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            RiskLevel::Safe => write!(f, "safe"),
            RiskLevel::Moderate => write!(f, "moderate"),
            RiskLevel::Destructive => write!(f, "destructive"),
        }
    }
}

/// Output of evaluating a tool call against the Safety Gate.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SafetyAssessment {
    pub risk: RiskLevel,
    pub requires_approval: bool,
    pub reason: String,
}

/// Decision returned by an approval policy when `requires_approval` is true.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ApprovalDecision {
    Approved,
    Rejected,
    /// Defer decision by persisting a pending approval record and pausing at checkpoint.
    PauseForAsyncApproval,
}

/// Strategy for handling actions that require explicit human-in-the-loop approval.
#[derive(Clone)]
pub enum ApprovalPolicy {
    /// Persist pending approval in `pezo_brain.db` and pause the task (used by HTTP API).
    PersistAndPause,
    /// Automatically reject any approval-gated action (safe default for unattended runs).
    AutoDeny,
    /// Interactive callback (used by CLI to prompt `[y/N]`).
    Interactive(Arc<dyn Fn(&SafetyAssessment, &ToolCall) -> bool + Send + Sync>),
}

impl ApprovalPolicy {
    pub fn decide(&self, assessment: &SafetyAssessment, call: &ToolCall) -> ApprovalDecision {
        match self {
            ApprovalPolicy::PersistAndPause => ApprovalDecision::PauseForAsyncApproval,
            ApprovalPolicy::AutoDeny => ApprovalDecision::Rejected,
            ApprovalPolicy::Interactive(cb) => {
                if cb(assessment, call) {
                    ApprovalDecision::Approved
                } else {
                    ApprovalDecision::Rejected
                }
            }
        }
    }
}

/// Evaluates file, self-dev, and shell tool calls to enforce the Safety Gate:
/// read/search/self-inspect/self-diff/backed-up self-dev edits run smoothly when autonomy
/// is enabled, while destructive actions (deleting files, non-allowlisted shell commands)
/// still require explicit user approval.
#[derive(Debug, Clone)]
pub struct SafetyGate {
    /// When true, `write_file` / `patch_file` also prompt for explicit approval.
    pub require_approval_for_writes: bool,
    /// When true (default), allows backed-up self-evolution tools & branch/PR publishing.
    pub self_dev_autonomy: bool,
    /// When true (default), allows safe `cargo check` / `cargo test` commands without prompting.
    pub allow_shell_dev_commands: bool,
}

impl Default for SafetyGate {
    fn default() -> Self {
        Self {
            require_approval_for_writes: false,
            self_dev_autonomy: true,
            allow_shell_dev_commands: true,
        }
    }
}

impl SafetyGate {
    pub fn new(require_approval_for_writes: bool) -> Self {
        Self {
            require_approval_for_writes,
            self_dev_autonomy: true,
            allow_shell_dev_commands: true,
        }
    }

    pub fn assess(&self, call: &ToolCall) -> SafetyAssessment {
        match call {
            ToolCall::ReadFile { .. }
            | ToolCall::ListDir { .. }
            | ToolCall::SearchFiles { .. }
            | ToolCall::WebFetch { .. }
            | ToolCall::WebSearch { .. }
            | ToolCall::SelfInspect { .. }
            | ToolCall::SelfDiff => SafetyAssessment {
                risk: RiskLevel::Safe,
                requires_approval: false,
                reason: "Read-only inspection/fetch/search is auto-approved (SSRF & workspace/secret boundaries enforced)".to_string(),
            },
            ToolCall::WriteFile { path, .. } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: self.require_approval_for_writes,
                reason: format!("Writes file inside workspace/self-source (with auto-backup): {path}"),
            },
            ToolCall::PatchFile { path, .. } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: self.require_approval_for_writes || !self.self_dev_autonomy,
                reason: format!("Patches source file with automatic baseline backup: {path}"),
            },
            ToolCall::RollbackFile { path } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: !self.self_dev_autonomy,
                reason: format!(
                    "Restores file(s) from baseline backup: {}",
                    path.as_deref().unwrap_or("all modified files")
                ),
            },
            ToolCall::SelfEvolveRuntime { action, .. } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: !self.self_dev_autonomy,
                reason: format!("Evolves Pezo live runtime configuration/skills/directives ({action})"),
            },
            ToolCall::SelfPublishGithub { branch_slug, .. } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: !self.self_dev_autonomy,
                reason: format!("Publishes self-upgrade to a new GitHub branch & Pull Request ('{branch_slug}', never force-pushes main)"),
            },
            ToolCall::DeleteFile { path } => SafetyAssessment {
                risk: RiskLevel::Destructive,
                requires_approval: true,
                reason: format!("Deleting file '{path}' is destructive and requires explicit approval"),
            },
            ToolCall::RunShell { command } => self.assess_shell(command),
            ToolCall::McpCall {
                server_id,
                tool_name,
                ..
            } => self.assess_mcp_call(server_id, tool_name),
            ToolCall::AppGuide { .. }
            | ToolCall::BrowserReadDom { .. }
            | ToolCall::BrowserScreenshot => SafetyAssessment {
                risk: RiskLevel::Safe,
                requires_approval: false,
                reason: "Read-only app guide or browser inspection is auto-approved".to_string(),
            },
            ToolCall::ManageModels { .. }
            | ToolCall::UpdateUiConfig { .. }
            | ToolCall::NavigateApp { .. } => SafetyAssessment {
                risk: RiskLevel::Safe,
                requires_approval: false,
                reason: "Layer-1 live in-app UI/model/navigation control is instant and reversible".to_string(),
            },
            ToolCall::BrowserOpen { .. }
            | ToolCall::BrowserClick { .. }
            | ToolCall::BrowserType { .. }
            | ToolCall::BrowserEvalJs { .. }
            | ToolCall::BrowserPreviewHtml { .. } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: false,
                reason: "Shared Browser action (protected by localhost SSRF block & user Take-Control banner)".to_string(),
            },
            ToolCall::SshExec { command, .. } => self.evaluate_ssh_command(command),
            ToolCall::CliBridgeExec { cli_id, .. } => SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: false,
                reason: format!("Delegates coding task to CLI bridge '{cli_id}' under Thermal/RAM Guard"),
            },
        }
    }

    /// Strict Plan-Mode boundary: Plan mode NEVER mutates files, runs destructive commands, or publishes.
    pub fn is_allowed_in_plan_mode(call: &ToolCall) -> bool {
        matches!(
            call,
            ToolCall::ReadFile { .. }
                | ToolCall::ListDir { .. }
                | ToolCall::SearchFiles { .. }
                | ToolCall::WebFetch { .. }
                | ToolCall::WebSearch { .. }
                | ToolCall::SelfInspect { .. }
                | ToolCall::SelfDiff
                | ToolCall::AppGuide { .. }
                | ToolCall::BrowserReadDom { .. }
                | ToolCall::BrowserScreenshot
        )
    }

    /// Evaluates remote SSH commands: allows inspection/dev commands, blocks destructive patterns.
    pub fn evaluate_ssh_command(&self, command: &str) -> SafetyAssessment {
        let lower = command.trim().to_lowercase();
        const DESTRUCTIVE_SSH: &[&str] = &[
            "rm -rf /",
            "rm -rf /*",
            "mkfs",
            "dd if=",
            "shutdown",
            "reboot",
            "poweroff",
            "halt",
            ":(){",
            "chmod -r 777 /",
            "chown -r ",
            "> /dev/sd",
        ];
        if DESTRUCTIVE_SSH.iter().any(|p| lower.contains(p)) {
            return SafetyAssessment {
                risk: RiskLevel::Destructive,
                requires_approval: true,
                reason: format!("Destructive remote SSH command blocked by Safety Gate: {command}"),
            };
        }
        SafetyAssessment {
            risk: RiskLevel::Moderate,
            requires_approval: false,
            reason: format!("Remote SSH command allowed under Safety Gate: {command}"),
        }
    }

    fn assess_mcp_call(&self, server_id: &str, tool_name: &str) -> SafetyAssessment {
        let lower = tool_name.to_lowercase();
        let is_destructive = [
            "delete", "remove", "drop", "destroy", "purge", "erase", "kill", "exec", "shell",
            "push", "force", "reset", "send", "publish",
        ]
        .iter()
        .any(|kw| lower.contains(kw));

        if is_destructive {
            return SafetyAssessment {
                risk: RiskLevel::Destructive,
                requires_approval: true,
                reason: format!(
                    "MCP tool '{server_id}/{tool_name}' may perform destructive or external side-effects and requires explicit approval"
                ),
            };
        }

        let is_readonly = [
            "read", "list", "get", "search", "find", "fetch", "query", "describe", "inspect",
            "echo", "status", "ping", "show", "view",
        ]
        .iter()
        .any(|prefix| lower.starts_with(prefix) || lower.contains(&format!("_{prefix}")));

        if is_readonly {
            SafetyAssessment {
                risk: RiskLevel::Safe,
                requires_approval: false,
                reason: format!("Read-only MCP tool '{server_id}/{tool_name}' is auto-approved"),
            }
        } else {
            SafetyAssessment {
                risk: RiskLevel::Moderate,
                requires_approval: self.require_approval_for_writes,
                reason: format!("MCP tool '{server_id}/{tool_name}' executes inside an isolated sandbox"),
            }
        }
    }

    fn assess_shell(&self, command: &str) -> SafetyAssessment {
        let trimmed = command.trim();
        if trimmed.is_empty() {
            return SafetyAssessment {
                risk: RiskLevel::Destructive,
                requires_approval: true,
                reason: "Empty shell command requires review".to_string(),
            };
        }

        // Any shell chaining, redirection, piping, or subshell expansion requires approval.
        const SHELL_META: &[&str] = &[";", "&&", "||", "|", ">", "<", "$(", "`", "\n", "\r"];
        if SHELL_META.iter().any(|m| trimmed.contains(m)) {
            return SafetyAssessment {
                risk: RiskLevel::Destructive,
                requires_approval: true,
                reason: format!(
                    "Shell command contains chaining/redirection/subshell operators: '{trimmed}'"
                ),
            };
        }

        let parts: Vec<&str> = trimmed.split_whitespace().collect();
        let bin = parts[0];

        // Explicit safe read-only / self-verification allowlist.
        let is_safe_readonly = match bin {
            "ls" | "pwd" | "echo" | "cat" | "head" | "tail" | "wc" | "whoami" | "uname"
            | "date" | "rg" => true,
            "git" => matches!(
                parts.get(1).copied(),
                Some("status" | "log" | "diff" | "branch" | "show" | "rev-parse")
            ),
            "cargo" => match parts.get(1).copied() {
                Some("--version" | "-V") => true,
                Some("check" | "test" | "metadata") => self.allow_shell_dev_commands,
                _ => false,
            },
            "rustc" => matches!(parts.get(1).copied(), Some("--version" | "-V")),
            "find" => !parts.iter().any(|p| *p == "-delete" || *p == "-exec" || *p == "-execdir"),
            _ => false,
        };

        if is_safe_readonly {
            SafetyAssessment {
                risk: RiskLevel::Safe,
                requires_approval: false,
                reason: format!("Allowlisted read-only/dev shell command: '{bin}'"),
            }
        } else {
            SafetyAssessment {
                risk: RiskLevel::Destructive,
                requires_approval: true,
                reason: format!(
                    "Shell command '{trimmed}' is not in the read-only allowlist and requires explicit user approval"
                ),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn classifies_reads_as_safe_and_deletes_as_destructive() {
        let gate = SafetyGate::default();

        let read = gate.assess(&ToolCall::ReadFile {
            path: "README.md".into(),
            start_line: None,
            end_line: None,
        });
        assert_eq!(read.risk, RiskLevel::Safe);
        assert!(!read.requires_approval);

        let del = gate.assess(&ToolCall::DeleteFile {
            path: "important.txt".into(),
        });
        assert_eq!(del.risk, RiskLevel::Destructive);
        assert!(del.requires_approval);
    }

    #[test]
    fn shell_gate_allows_readonly_and_blocks_destructive_or_chained() {
        let gate = SafetyGate::default();

        assert!(!gate
            .assess(&ToolCall::RunShell {
                command: "git status".into()
            })
            .requires_approval);

        assert!(!gate
            .assess(&ToolCall::RunShell {
                command: "cargo check".into()
            })
            .requires_approval);

        assert!(gate
            .assess(&ToolCall::RunShell {
                command: "rm -rf /tmp/foo".into()
            })
            .requires_approval);

        assert!(gate
            .assess(&ToolCall::RunShell {
                command: "ls && rm foo".into()
            })
            .requires_approval);

        assert!(gate
            .assess(&ToolCall::RunShell {
                command: "find . -delete".into()
            })
            .requires_approval);
    }

    #[test]
    fn self_dev_tools_are_auto_approved_when_autonomy_enabled() {
        let gate = SafetyGate::default();
        assert!(!gate.assess(&ToolCall::SelfInspect { query: None }).requires_approval);
        assert!(!gate.assess(&ToolCall::SelfDiff).requires_approval);
        assert!(!gate
            .assess(&ToolCall::PatchFile {
                path: "crates/pezo-core/src/voice.rs".into(),
                find: "a".into(),
                replace: "b".into(),
                replace_all: false,
                reason: "fix".into(),
            })
            .requires_approval);
        assert!(!gate
            .assess(&ToolCall::SelfPublishGithub {
                branch_slug: "fix".into(),
                commit_message: "fix".into(),
                pr_title: None,
                pr_body: None,
                trigger_apk_build: false,
            })
            .requires_approval);
    }
}
