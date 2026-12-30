use std::io::{self, Write};
use std::net::SocketAddr;
use std::sync::Arc;

use anyhow::Result;
use clap::{Parser, Subcommand};
use pezo_core::brain::NewNode;
use pezo_core::config::PezoConfig;
use pezo_core::safety::ApprovalPolicy;
use tracing_subscriber::EnvFilter;

#[derive(Parser)]
#[command(
    name = "pezo",
    version,
    about = "Pezo v0.1 — Lightweight autonomous AI agent core (Rust + SQLite neural memory)"
)]
struct Cli {
    #[command(subcommand)]
    command: Commands,
}

#[derive(Subcommand)]
enum Commands {
    /// Start the localhost HTTP REST/JSON API server
    Serve {
        /// Optional override for bind address (must be loopback, e.g. 127.0.0.1:7420)
        #[arg(long)]
        bind: Option<SocketAddr>,
    },
    /// Run a new autonomous task goal through the 3-retry execution loop
    Run {
        /// Natural-language goal to accomplish
        goal: String,
        /// Non-interactive mode: pause on approval-gated actions instead of prompting
        #[arg(long)]
        no_interactive: bool,
    },
    /// Resume a paused or interrupted task from its exact last checkpoint
    Resume {
        /// Task UUID to resume
        task_id: String,
        /// Non-interactive mode: pause on approval-gated actions instead of prompting
        #[arg(long)]
        no_interactive: bool,
    },
    /// Show brain statistics, portable state, and LLM provider status
    Status,
    /// Verify .env configuration, workspace path, SQLite brain, and LLM providers
    Doctor,
    /// Manage neural memory nodes, weighted synapses, and Spreading Activation recall
    Memory {
        #[command(subcommand)]
        action: MemoryAction,
    },
    /// Inspect and resolve pending Safety Gate approvals
    Approvals {
        #[command(subcommand)]
        action: ApprovalAction,
    },
}

#[derive(Subcommand)]
enum MemoryAction {
    /// Add a new node to pezo_brain.db
    Add {
        #[arg(long, default_value = "lesson")]
        kind: String,
        #[arg(long)]
        title: String,
        #[arg(long)]
        content: String,
        #[arg(long, value_delimiter = ',')]
        tags: Vec<String>,
        #[arg(long, default_value_t = 1.0)]
        importance: f64,
    },
    /// Create or update a weighted synapse between two memory nodes
    Link {
        #[arg(long)]
        from: String,
        #[arg(long)]
        to: String,
        #[arg(long, default_value = "relates_to")]
        relation: String,
        #[arg(long, default_value_t = 0.6)]
        weight: f64,
    },
    /// Recall memories using Spreading Activation
    Recall {
        query: String,
        #[arg(long, default_value_t = 5)]
        limit: usize,
        #[arg(long, default_value_t = 2)]
        hops: usize,
    },
}

#[derive(Subcommand)]
enum ApprovalAction {
    /// List pending destructive/gated actions awaiting user approval
    List,
    /// Approve or reject a pending action by ID
    Decide {
        id: String,
        #[arg(long)]
        approve: bool,
        #[arg(long)]
        reject: bool,
    },
}

fn interactive_policy() -> ApprovalPolicy {
    ApprovalPolicy::Interactive(Arc::new(|assessment, call| {
        println!("\n[SAFETY GATE — {}]", assessment.risk);
        println!("Tool   : {}", call.tool_name());
        println!("Args   : {}", call.args_json());
        println!("Reason : {}", assessment.reason);
        print!("Approve this action? [y/N]: ");
        let _ = io::stdout().flush();

        let mut line = String::new();
        if io::stdin().read_line(&mut line).is_ok() {
            matches!(line.trim().to_lowercase().as_str(), "y" | "yes")
        } else {
            false
        }
    }))
}

#[tokio::main]
async fn main() -> Result<()> {
    let _ = dotenvy::dotenv();
    tracing_subscriber::fmt()
        .with_env_filter(
            EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| EnvFilter::new("pezo_core=info,pezo_cli=info")),
        )
        .init();

    let cli = Cli::parse();
    let config = PezoConfig::from_env()?;
    let engine = pezo_core::build_engine(&config)?;

    match cli.command {
        Commands::Serve { bind } => {
            let addr = bind.unwrap_or(config.bind_addr);
            pezo_core::api::serve(engine, addr).await?;
        }
        Commands::Run {
            goal,
            no_interactive,
        } => {
            let policy = if no_interactive {
                ApprovalPolicy::PersistAndPause
            } else {
                interactive_policy()
            };
            let result = engine.run_goal(&goal, &policy).await?;
            println!("{}", serde_json::to_string_pretty(&result)?);
        }
        Commands::Resume {
            task_id,
            no_interactive,
        } => {
            let policy = if no_interactive {
                ApprovalPolicy::PersistAndPause
            } else {
                interactive_policy()
            };
            let result = engine.resume_task(&task_id, &policy).await?;
            println!("{}", serde_json::to_string_pretty(&result)?);
        }
        Commands::Status => {
            let stats = engine.brain().stats()?;
            let state = engine.state_store().load()?;
            let providers = engine.llm().provider_statuses();
            println!(
                "{}",
                serde_json::to_string_pretty(&serde_json::json!({
                    "version": env!("CARGO_PKG_VERSION"),
                    "bind_addr": config.bind_addr.to_string(),
                    "db_path": config.db_path,
                    "state_path": config.state_path,
                    "workspace_dir": config.workspace_dir,
                    "brain": stats,
                    "state": state,
                    "providers": providers,
                }))?
            );
        }
        Commands::Doctor => {
            let stats = engine.brain().stats()?;
            let providers = engine.llm().provider_statuses();
            let configured_count = providers.iter().filter(|p| p.configured).count();
            println!("Pezo Core Doctor (v{})", env!("CARGO_PKG_VERSION"));
            println!("  SQLite Brain : OK ({} — {} nodes, {} synapses, {} checkpoints)", config.db_path.display(), stats.nodes, stats.synapses, stats.checkpoints);
            println!("  Workspace    : {}", config.workspace_dir.display());
            println!("  Bind Address : {} (localhost enforced)", config.bind_addr);
            for p in &providers {
                println!(
                    "  LLM {:<10}: {} (planner={}, coder={})",
                    p.provider.to_string(),
                    if p.configured { "CONFIGURED" } else { "missing key in .env" },
                    p.planner_model,
                    p.coder_model
                );
            }
            if configured_count == 0 {
                println!("\nHint: Copy .env.example to .env and set GEMINI_API_KEY and/or NVIDIA_API_KEY.");
            }
        }
        Commands::Memory { action } => match action {
            MemoryAction::Add {
                kind,
                title,
                content,
                tags,
                importance,
            } => {
                let node = engine.brain().add_node(NewNode {
                    kind,
                    title,
                    content,
                    tags,
                    importance,
                })?;
                println!("{}", serde_json::to_string_pretty(&node)?);
            }
            MemoryAction::Link {
                from,
                to,
                relation,
                weight,
            } => {
                let syn = engine.brain().upsert_synapse(&from, &to, &relation, weight)?;
                println!("{}", serde_json::to_string_pretty(&syn)?);
            }
            MemoryAction::Recall { query, limit, hops } => {
                let results = engine
                    .brain()
                    .recall_spreading_activation(&query, limit, hops)?;
                println!("{}", serde_json::to_string_pretty(&results)?);
            }
        },
        Commands::Approvals { action } => match action {
            ApprovalAction::List => {
                let approvals = engine.brain().list_pending_approvals()?;
                println!("{}", serde_json::to_string_pretty(&approvals)?);
            }
            ApprovalAction::Decide {
                id,
                approve,
                reject,
            } => {
                if approve == reject {
                    anyhow::bail!("specify exactly one of --approve or --reject");
                }
                let record = engine.brain().resolve_approval(&id, approve)?;
                println!("{}", serde_json::to_string_pretty(&record)?);
            }
        },
    }

    Ok(())
}
