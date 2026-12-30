pub mod agent;
pub mod api;
pub mod brain;
pub mod config;
pub mod error;
pub mod llm;
pub mod mcp_catalog;
pub mod mcp_sandbox;
pub mod safety;
pub mod state;
pub mod tools;
pub mod voice;

use std::sync::Arc;

use agent::AgentEngine;
use brain::Brain;
use config::PezoConfig;
use error::Result;
use llm::MultiLlmRouter;
use mcp_catalog::McpCatalog;
use mcp_sandbox::McpSandboxManager;
use safety::SafetyGate;
use state::StateStore;
use tools::ToolExecutor;
use voice::VoiceEngine;

/// Full `pezo-core` runtime combining the Agent Engine, 1000+ MCP Catalog & Sandbox Manager,
/// and the lightweight bilingual Voice Engine.
#[derive(Clone)]
pub struct PezoRuntime {
    pub config: PezoConfig,
    pub engine: Arc<AgentEngine>,
    pub mcp: Arc<McpSandboxManager>,
    pub voice: Arc<VoiceEngine>,
}

/// Builds the full `v0.2` runtime wired from `PezoConfig`.
pub fn build_runtime(config: &PezoConfig) -> Result<PezoRuntime> {
    let brain = Brain::open(&config.db_path)?;
    let state_store = StateStore::new(&config.state_path);
    let llm = Arc::new(MultiLlmRouter::from_config(config)?);
    let tools = ToolExecutor::new(config.workspace_dir.clone());
    let safety = SafetyGate::default();

    let catalog = McpCatalog::open(&config.db_path, config.mcp.registry_url.clone())?;
    let mcp = Arc::new(McpSandboxManager::new(catalog, &config.mcp));
    let voice = Arc::new(VoiceEngine::from_config(config)?);

    let engine = Arc::new(
        AgentEngine::new(brain, state_store, llm, tools, safety).with_mcp(mcp.clone()),
    );

    Ok(PezoRuntime {
        config: config.clone(),
        engine,
        mcp,
        voice,
    })
}

/// Backwards-compatible helper returning only the wired `AgentEngine`.
pub fn build_engine(config: &PezoConfig) -> Result<Arc<AgentEngine>> {
    Ok(build_runtime(config)?.engine)
}
