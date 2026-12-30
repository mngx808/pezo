use std::env;
use std::net::SocketAddr;
use std::path::PathBuf;

use serde::{Deserialize, Serialize};

use crate::error::{PezoError, Result};

/// Hard retry cap enforced across every task step to protect API quotas and battery.
pub const MAX_STEP_RETRIES: u32 = 3;

/// Provider-specific configuration loaded exclusively from environment variables (`.env`).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderConfig {
    /// Never serialized to prevent accidental secret leakage in status/state outputs.
    #[serde(skip_serializing)]
    pub api_key: Option<String>,
    pub base_url: String,
    pub planner_model: String,
    pub coder_model: String,
}

impl ProviderConfig {
    pub fn is_configured(&self) -> bool {
        self.api_key
            .as_deref()
            .map(|k| !k.trim().is_empty())
            .unwrap_or(false)
    }
}

/// Runtime configuration for `pezo-core`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PezoConfig {
    pub bind_addr: SocketAddr,
    pub db_path: PathBuf,
    pub state_path: PathBuf,
    pub workspace_dir: PathBuf,
    pub gemini: ProviderConfig,
    pub nvidia: ProviderConfig,
    /// Optional request timeout in seconds for LLM calls.
    pub llm_timeout_secs: u64,
}

impl PezoConfig {
    /// Loads configuration from `.env` (if present) and process environment variables.
    pub fn from_env() -> Result<Self> {
        // Silently ignore missing `.env` so container/CI env vars still work.
        let _ = dotenvy::dotenv();

        let bind_str = env_or("PEZO_BIND_ADDR", "127.0.0.1:7420");
        let bind_addr: SocketAddr = bind_str
            .parse()
            .map_err(|e| PezoError::Config(format!("invalid PEZO_BIND_ADDR '{bind_str}': {e}")))?;

        if !bind_addr.ip().is_loopback() {
            return Err(PezoError::Config(format!(
                "PEZO_BIND_ADDR must bind to a loopback address (localhost) for safety, got {bind_addr}"
            )));
        }

        let db_path = PathBuf::from(env_or("PEZO_DB_PATH", "pezo_brain.db"));
        let state_path = PathBuf::from(env_or("PEZO_STATE_PATH", "state.json"));
        let workspace_raw = PathBuf::from(env_or("PEZO_WORKSPACE_DIR", "."));
        let workspace_dir = workspace_raw.canonicalize().unwrap_or(workspace_raw);

        let llm_timeout_secs = env::var("PEZO_LLM_TIMEOUT_SECS")
            .ok()
            .and_then(|v| v.parse::<u64>().ok())
            .unwrap_or(60);

        let gemini = ProviderConfig {
            api_key: env_non_empty("GEMINI_API_KEY"),
            base_url: env_or(
                "GEMINI_BASE_URL",
                "https://generativelanguage.googleapis.com/v1beta/openai",
            ),
            planner_model: env_or("GEMINI_PLANNER_MODEL", "gemini-2.5-flash"),
            coder_model: env_or("GEMINI_CODER_MODEL", "gemini-2.5-flash"),
        };

        let nvidia = ProviderConfig {
            api_key: env_non_empty("NVIDIA_API_KEY"),
            base_url: env_or("NVIDIA_BASE_URL", "https://integrate.api.nvidia.com/v1"),
            planner_model: env_or("NVIDIA_PLANNER_MODEL", "meta/llama-3.3-70b-instruct"),
            coder_model: env_or("NVIDIA_CODER_MODEL", "qwen/qwen2.5-coder-32b-instruct"),
        };

        Ok(Self {
            bind_addr,
            db_path,
            state_path,
            workspace_dir,
            gemini,
            nvidia,
            llm_timeout_secs,
        })
    }

    /// Creates a minimal local configuration suitable for tests or embedded usage.
    pub fn for_paths(db_path: PathBuf, state_path: PathBuf, workspace_dir: PathBuf) -> Self {
        Self {
            bind_addr: "127.0.0.1:7420".parse().expect("valid loopback addr"),
            db_path,
            state_path,
            workspace_dir,
            gemini: ProviderConfig {
                api_key: None,
                base_url: "https://generativelanguage.googleapis.com/v1beta/openai".to_string(),
                planner_model: "gemini-2.5-flash".to_string(),
                coder_model: "gemini-2.5-flash".to_string(),
            },
            nvidia: ProviderConfig {
                api_key: None,
                base_url: "https://integrate.api.nvidia.com/v1".to_string(),
                planner_model: "meta/llama-3.3-70b-instruct".to_string(),
                coder_model: "qwen/qwen2.5-coder-32b-instruct".to_string(),
            },
            llm_timeout_secs: 60,
        }
    }
}

fn env_or(key: &str, default: &str) -> String {
    env_non_empty(key).unwrap_or_else(|| default.to_string())
}

fn env_non_empty(key: &str) -> Option<String> {
    env::var(key)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}
