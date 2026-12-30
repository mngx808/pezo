pub mod agent;
pub mod api;
pub mod brain;
pub mod config;
pub mod error;
pub mod llm;
pub mod safety;
pub mod state;
pub mod tools;

use std::sync::Arc;

use agent::AgentEngine;
use brain::Brain;
use config::PezoConfig;
use error::Result;
use llm::MultiLlmRouter;
use safety::SafetyGate;
use state::StateStore;
use tools::ToolExecutor;

/// Builds a fully wired `AgentEngine` from `PezoConfig`.
pub fn build_engine(config: &PezoConfig) -> Result<Arc<AgentEngine>> {
    let brain = Brain::open(&config.db_path)?;
    let state_store = StateStore::new(&config.state_path);
    let llm = Arc::new(MultiLlmRouter::from_config(config)?);
    let tools = ToolExecutor::new(config.workspace_dir.clone());
    let safety = SafetyGate::default();
    Ok(Arc::new(AgentEngine::new(
        brain,
        state_store,
        llm,
        tools,
        safety,
    )))
}
