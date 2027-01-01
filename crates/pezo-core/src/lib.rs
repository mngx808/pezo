pub mod agent;
pub mod api;
pub mod app_control;
pub mod attachments;
pub mod backup;
pub mod brain;
pub mod browser_bridge;
pub mod cli_bridge;
pub mod config;
pub mod error;
pub mod llm;
pub mod mcp_catalog;
pub mod mcp_sandbox;
pub mod safety;
pub mod secrets;
pub mod self_dev;
pub mod ssh;
pub mod state;
pub mod telegram;
pub mod tools;
pub mod turn_tracker;
pub mod voice;
pub mod web;

use std::sync::Arc;

use agent::AgentEngine;
use app_control::AppControlManager;
use brain::Brain;
use browser_bridge::BrowserBridge;
use cli_bridge::CliProviderBridge;
use config::PezoConfig;
use error::Result;
use llm::MultiLlmRouter;
use mcp_catalog::McpCatalog;
use mcp_sandbox::McpSandboxManager;
use safety::SafetyGate;
use secrets::SecretVault;
use self_dev::SelfDevManager;
use ssh::SshManager;
use state::StateStore;
use telegram::TelegramBot;
use tools::ToolExecutor;
use voice::VoiceEngine;
use web::WebFetcher;

/// Full `pezo-core` v0.7 runtime combining the Agent Engine, Layer-1 App Control,
/// Layer-2 Self-Dev, Dual Memory (STM→LTM), Pure-Rust SSH, CLI Bridge, Shared Browser Bridge,
/// 1000+ MCP Catalog & Sandbox Manager, Voice Engine, Web Fetcher, Telegram Bot, and SecretVault.
#[derive(Clone)]
pub struct PezoRuntime {
    pub config: PezoConfig,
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
}

/// Builds the full `v0.7` runtime wired from `PezoConfig`.
pub fn build_runtime(config: &PezoConfig) -> Result<PezoRuntime> {
    let brain = Brain::open(&config.db_path)?;
    let state_store = StateStore::new(&config.state_path);
    let app_control = Arc::new(AppControlManager::new(&config.workspace_dir));
    let llm = Arc::new(
        MultiLlmRouter::from_config(config)?.with_app_control(app_control.clone()),
    );
    let self_dev = Arc::new(SelfDevManager::new(
        config.workspace_dir.clone(),
        config.self_source_dir.clone(),
        config.github_repo.clone(),
    ));
    let ssh = Arc::new(SshManager::new(&config.workspace_dir));
    let cli_bridge = Arc::new(CliProviderBridge::new(&config.workspace_dir));
    let browser = Arc::new(BrowserBridge::new());
    let tools = ToolExecutor::new(config.workspace_dir.clone())
        .with_self_source_root(config.self_source_dir.clone());
    let mut safety = SafetyGate::default();
    safety.self_dev_autonomy = self_dev.autonomy_enabled();
    safety.allow_shell_dev_commands = self_dev.allow_shell_dev_commands();

    let catalog = McpCatalog::open(&config.db_path, config.mcp.registry_url.clone())?;
    let mcp = Arc::new(
        McpSandboxManager::new(catalog, &config.mcp)
            .with_workspace_root(config.workspace_dir.clone()),
    );
    let voice = Arc::new(VoiceEngine::from_config(config)?);
    let web = Arc::new(WebFetcher::from_config(&config.web)?);
    let telegram = Arc::new(TelegramBot::from_config(&config.telegram)?);
    let secrets = Arc::new(SecretVault::new(config.workspace_dir.join(".env")));

    let engine = Arc::new(
        AgentEngine::new(brain, state_store, llm, tools, safety)
            .with_self_dev(self_dev.clone())
            .with_app_control(app_control.clone())
            .with_ssh(ssh.clone())
            .with_cli_bridge(cli_bridge.clone())
            .with_browser(browser.clone())
            .with_mcp(mcp.clone())
            .with_web(web.clone())
            .with_telegram(telegram.clone()),
    );

    Ok(PezoRuntime {
        config: config.clone(),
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
    })
}

/// Backwards-compatible helper returning only the wired `AgentEngine`.
pub fn build_engine(config: &PezoConfig) -> Result<Arc<AgentEngine>> {
    Ok(build_runtime(config)?.engine)
}
