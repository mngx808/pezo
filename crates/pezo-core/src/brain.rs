use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::{Arc, Mutex};

use chrono::Utc;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::error::{PezoError, Result};

/// A knowledge node stored in `pezo_brain.db`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MemoryNode {
    pub id: String,
    pub kind: String,
    pub title: String,
    pub content: String,
    pub tags: Vec<String>,
    pub importance: f64,
    pub access_count: i64,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NewNode {
    pub kind: String,
    pub title: String,
    pub content: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default = "default_importance")]
    pub importance: f64,
}

fn default_importance() -> f64 {
    1.0
}

/// A weighted directional edge connecting two memory nodes.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Synapse {
    pub id: String,
    pub source_id: String,
    pub target_id: String,
    pub relation: String,
    pub weight: f64,
    pub updated_at: String,
}

/// A node recalled via Spreading Activation with its computed score.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ActivatedNode {
    pub node: MemoryNode,
    pub activation: f64,
    pub matched_directly: bool,
    pub hops: usize,
}

/// Task record persisted in SQLite for checkpoint & resume across devices.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TaskRecord {
    pub id: String,
    pub goal: String,
    pub status: String,
    pub current_step: i64,
    pub plan_json: Option<String>,
    pub result_summary: Option<String>,
    pub next_task_proposal: Option<String>,
    pub created_at: String,
    pub updated_at: String,
}

/// Per-step execution checkpoint.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CheckpointRecord {
    pub id: String,
    pub task_id: String,
    pub step_index: i64,
    pub step_name: String,
    pub status: String,
    pub payload_json: String,
    pub output_json: Option<String>,
    pub error_message: Option<String>,
    pub retry_count: u32,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Debug, Clone)]
pub struct CheckpointInput {
    pub task_id: String,
    pub step_index: i64,
    pub step_name: String,
    pub status: String,
    pub payload_json: String,
    pub output_json: Option<String>,
    pub error_message: Option<String>,
    pub retry_count: u32,
}

/// Persisted human-in-the-loop approval record for the Safety Gate.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ApprovalRecord {
    pub id: String,
    pub task_id: Option<String>,
    pub step_index: Option<i64>,
    pub tool_name: String,
    pub args_json: String,
    pub risk_level: String,
    pub reason: String,
    pub status: String,
    pub created_at: String,
    pub resolved_at: Option<String>,
}

/// Summary statistics for `pezo_brain.db`.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BrainStats {
    pub nodes: i64,
    pub synapses: i64,
    pub tasks: i64,
    pub checkpoints: i64,
    pub pending_approvals: i64,
}

/// Thread-safe handle to `pezo_brain.db`.
#[derive(Clone)]
pub struct Brain {
    conn: Arc<Mutex<Connection>>,
}

impl Brain {
    /// Opens or initializes `pezo_brain.db` at the specified path.
    pub fn open<P: AsRef<Path>>(path: P) -> Result<Self> {
        if let Some(parent) = path.as_ref().parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let conn = Connection::open(path)?;
        Self::init_connection(conn)
    }

    /// Opens an in-memory SQLite brain (useful for unit and integration tests).
    pub fn open_in_memory() -> Result<Self> {
        let conn = Connection::open_in_memory()?;
        Self::init_connection(conn)
    }

    fn init_connection(conn: Connection) -> Result<Self> {
        conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA foreign_keys = ON;

            CREATE TABLE IF NOT EXISTS nodes (
                id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                title TEXT NOT NULL,
                content TEXT NOT NULL,
                tags_json TEXT NOT NULL DEFAULT '[]',
                importance REAL NOT NULL DEFAULT 1.0,
                access_count INTEGER NOT NULL DEFAULT 0,
                embedding BLOB,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_nodes_kind ON nodes(kind);
            CREATE INDEX IF NOT EXISTS idx_nodes_updated ON nodes(updated_at DESC);

            CREATE TABLE IF NOT EXISTS synapses (
                id TEXT PRIMARY KEY,
                source_id TEXT NOT NULL,
                target_id TEXT NOT NULL,
                relation TEXT NOT NULL,
                weight REAL NOT NULL DEFAULT 0.5,
                updated_at TEXT NOT NULL,
                UNIQUE(source_id, target_id, relation),
                FOREIGN KEY(source_id) REFERENCES nodes(id) ON DELETE CASCADE,
                FOREIGN KEY(target_id) REFERENCES nodes(id) ON DELETE CASCADE
            );

            CREATE INDEX IF NOT EXISTS idx_synapses_source ON synapses(source_id);
            CREATE INDEX IF NOT EXISTS idx_synapses_target ON synapses(target_id);

            CREATE TABLE IF NOT EXISTS tasks (
                id TEXT PRIMARY KEY,
                goal TEXT NOT NULL,
                status TEXT NOT NULL,
                current_step INTEGER NOT NULL DEFAULT 0,
                plan_json TEXT,
                result_summary TEXT,
                next_task_proposal TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_tasks_status ON tasks(status);

            CREATE TABLE IF NOT EXISTS checkpoints (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL,
                step_index INTEGER NOT NULL,
                step_name TEXT NOT NULL,
                status TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                output_json TEXT,
                error_message TEXT,
                retry_count INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                FOREIGN KEY(task_id) REFERENCES tasks(id) ON DELETE CASCADE
            );

            CREATE INDEX IF NOT EXISTS idx_checkpoints_task_step
                ON checkpoints(task_id, step_index, updated_at DESC);

            CREATE TABLE IF NOT EXISTS approvals (
                id TEXT PRIMARY KEY,
                task_id TEXT,
                step_index INTEGER,
                tool_name TEXT NOT NULL,
                args_json TEXT NOT NULL,
                risk_level TEXT NOT NULL,
                reason TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'pending',
                created_at TEXT NOT NULL,
                resolved_at TEXT
            );

            CREATE INDEX IF NOT EXISTS idx_approvals_status ON approvals(status);
            ",
        )?;

        Ok(Self {
            conn: Arc::new(Mutex::new(conn)),
        })
    }

    // -------------------------------------------------------------------------
    // Memory Nodes & Synapses
    // -------------------------------------------------------------------------

    pub fn add_node(&self, input: NewNode) -> Result<MemoryNode> {
        let now = Utc::now().to_rfc3339();
        let id = Uuid::new_v4().to_string();
        let tags_json = serde_json::to_string(&input.tags)?;
        let importance = input.importance.clamp(0.1, 10.0);

        let conn = self.conn.lock().expect("brain mutex poisoned");
        conn.execute(
            "INSERT INTO nodes (id, kind, title, content, tags_json, importance, access_count, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, 0, ?7, ?8)",
            params![id, input.kind, input.title, input.content, tags_json, importance, now, now],
        )?;

        Ok(MemoryNode {
            id,
            kind: input.kind,
            title: input.title,
            content: input.content,
            tags: input.tags,
            importance,
            access_count: 0,
            created_at: now.clone(),
            updated_at: now,
        })
    }

    pub fn get_node(&self, id: &str) -> Result<Option<MemoryNode>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, kind, title, content, tags_json, importance, access_count, created_at, updated_at
             FROM nodes WHERE id = ?1",
        )?;
        let node = stmt.query_row(params![id], row_to_node).optional()?;
        Ok(node)
    }

    pub fn list_nodes(&self, kind: Option<&str>, limit: usize) -> Result<Vec<MemoryNode>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut out = Vec::new();
        if let Some(k) = kind {
            let mut stmt = conn.prepare(
                "SELECT id, kind, title, content, tags_json, importance, access_count, created_at, updated_at
                 FROM nodes WHERE kind = ?1 ORDER BY updated_at DESC LIMIT ?2",
            )?;
            let rows = stmt.query_map(params![k, limit as i64], row_to_node)?;
            for row in rows {
                out.push(row?);
            }
        } else {
            let mut stmt = conn.prepare(
                "SELECT id, kind, title, content, tags_json, importance, access_count, created_at, updated_at
                 FROM nodes ORDER BY updated_at DESC LIMIT ?1",
            )?;
            let rows = stmt.query_map(params![limit as i64], row_to_node)?;
            for row in rows {
                out.push(row?);
            }
        }
        Ok(out)
    }

    pub fn upsert_synapse(
        &self,
        source_id: &str,
        target_id: &str,
        relation: &str,
        weight: f64,
    ) -> Result<Synapse> {
        let clamped = weight.clamp(0.05, 1.0);
        let now = Utc::now().to_rfc3339();
        let conn = self.conn.lock().expect("brain mutex poisoned");

        let existing_id: Option<String> = conn
            .query_row(
                "SELECT id FROM synapses WHERE source_id = ?1 AND target_id = ?2 AND relation = ?3",
                params![source_id, target_id, relation],
                |row| row.get(0),
            )
            .optional()?;

        let id = match existing_id {
            Some(eid) => {
                conn.execute(
                    "UPDATE synapses SET weight = ?1, updated_at = ?2 WHERE id = ?3",
                    params![clamped, now, eid],
                )?;
                eid
            }
            None => {
                let new_id = Uuid::new_v4().to_string();
                conn.execute(
                    "INSERT INTO synapses (id, source_id, target_id, relation, weight, updated_at)
                     VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
                    params![new_id, source_id, target_id, relation, clamped, now],
                )?;
                new_id
            }
        };

        Ok(Synapse {
            id,
            source_id: source_id.to_string(),
            target_id: target_id.to_string(),
            relation: relation.to_string(),
            weight: clamped,
            updated_at: now,
        })
    }

    pub fn adjust_synapse_weight(&self, synapse_id: &str, delta: f64) -> Result<Synapse> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let existing: Option<Synapse> = conn
            .query_row(
                "SELECT id, source_id, target_id, relation, weight, updated_at FROM synapses WHERE id = ?1",
                params![synapse_id],
                row_to_synapse,
            )
            .optional()?;

        let mut syn = existing.ok_or_else(|| {
            PezoError::NotFound(format!("synapse '{synapse_id}' not found"))
        })?;

        syn.weight = (syn.weight + delta).clamp(0.05, 1.0);
        syn.updated_at = Utc::now().to_rfc3339();
        conn.execute(
            "UPDATE synapses SET weight = ?1, updated_at = ?2 WHERE id = ?3",
            params![syn.weight, syn.updated_at, syn.id],
        )?;
        Ok(syn)
    }

    /// Strengthens or weakens synapses connected to a set of recalled nodes based on outcome.
    pub fn reinforce_nodes(&self, node_ids: &[String], delta: f64) -> Result<usize> {
        if node_ids.is_empty() {
            return Ok(0);
        }
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let now = Utc::now().to_rfc3339();
        let mut updated = 0usize;
        for nid in node_ids {
            let changed = conn.execute(
                "UPDATE synapses
                 SET weight = MIN(1.0, MAX(0.05, weight + ?1)), updated_at = ?2
                 WHERE source_id = ?3 OR target_id = ?3",
                params![delta, now, nid],
            )?;
            updated += changed;
        }
        Ok(updated)
    }

    /// Queries `pezo_brain.db` using Spreading Activation over the node/synapse graph.
    pub fn recall_spreading_activation(
        &self,
        query: &str,
        limit: usize,
        hops: usize,
    ) -> Result<Vec<ActivatedNode>> {
        let tokens = tokenize(query);
        let conn = self.conn.lock().expect("brain mutex poisoned");

        let mut node_stmt = conn.prepare(
            "SELECT id, kind, title, content, tags_json, importance, access_count, created_at, updated_at
             FROM nodes",
        )?;
        let nodes: Vec<MemoryNode> = node_stmt
            .query_map([], row_to_node)?
            .collect::<std::result::Result<Vec<_>, _>>()?;

        if nodes.is_empty() {
            return Ok(Vec::new());
        }

        let mut node_map: HashMap<String, MemoryNode> = HashMap::with_capacity(nodes.len());
        let mut activation: HashMap<String, f64> = HashMap::new();
        let mut direct_hits: HashSet<String> = HashSet::new();
        let mut hop_distance: HashMap<String, usize> = HashMap::new();

        for node in nodes {
            let score = if tokens.is_empty() {
                0.2 * node.importance
            } else {
                lexical_score(&node, &tokens)
            };
            if score > 0.0 {
                activation.insert(node.id.clone(), score);
                direct_hits.insert(node.id.clone());
                hop_distance.insert(node.id.clone(), 0);
            }
            node_map.insert(node.id.clone(), node);
        }

        if activation.is_empty() {
            return Ok(Vec::new());
        }

        // Load adjacency list from weighted synapses.
        let mut syn_stmt = conn.prepare(
            "SELECT id, source_id, target_id, relation, weight, updated_at FROM synapses",
        )?;
        let synapses: Vec<Synapse> = syn_stmt
            .query_map([], row_to_synapse)?
            .collect::<std::result::Result<Vec<_>, _>>()?;

        let mut adj: HashMap<String, Vec<(String, f64)>> = HashMap::new();
        for syn in synapses {
            adj.entry(syn.source_id.clone())
                .or_default()
                .push((syn.target_id.clone(), syn.weight));
            // Allow weaker reverse propagation so related concepts still activate.
            adj.entry(syn.target_id)
                .or_default()
                .push((syn.source_id, syn.weight * 0.75));
        }

        // Spread activation across weighted synapses.
        const DECAY: f64 = 0.55;
        let mut frontier = activation.clone();
        for step in 1..=hops {
            let mut next_frontier: HashMap<String, f64> = HashMap::new();
            for (src_id, src_energy) in &frontier {
                if let Some(neighbors) = adj.get(src_id) {
                    for (dst_id, weight) in neighbors {
                        let transferred = src_energy * DECAY * weight;
                        if transferred > 0.01 {
                            *next_frontier.entry(dst_id.clone()).or_insert(0.0) += transferred;
                            *activation.entry(dst_id.clone()).or_insert(0.0) += transferred;
                            hop_distance.entry(dst_id.clone()).or_insert(step);
                        }
                    }
                }
            }
            if next_frontier.is_empty() {
                break;
            }
            frontier = next_frontier;
        }

        let mut ranked: Vec<ActivatedNode> = activation
            .into_iter()
            .filter_map(|(id, raw_score)| {
                let node = node_map.remove(&id)?;
                let final_score = raw_score * (1.0 + 0.1 * node.importance);
                Some(ActivatedNode {
                    matched_directly: direct_hits.contains(&id),
                    hops: *hop_distance.get(&id).unwrap_or(&0),
                    node,
                    activation: (final_score * 1000.0).round() / 1000.0,
                })
            })
            .collect();

        ranked.sort_by(|a, b| {
            b.activation
                .partial_cmp(&a.activation)
                .unwrap_or(std::cmp::Ordering::Equal)
        });
        ranked.truncate(limit);

        // Bump access counts for recalled nodes.
        let now = Utc::now().to_rfc3339();
        for item in &mut ranked {
            conn.execute(
                "UPDATE nodes SET access_count = access_count + 1, updated_at = ?1 WHERE id = ?2",
                params![now, item.node.id],
            )?;
            item.node.access_count += 1;
        }

        Ok(ranked)
    }

    // -------------------------------------------------------------------------
    // Tasks & Checkpoints
    // -------------------------------------------------------------------------

    pub fn create_task(&self, goal: &str) -> Result<TaskRecord> {
        let now = Utc::now().to_rfc3339();
        let id = Uuid::new_v4().to_string();
        let conn = self.conn.lock().expect("brain mutex poisoned");
        conn.execute(
            "INSERT INTO tasks (id, goal, status, current_step, created_at, updated_at)
             VALUES (?1, ?2, 'queued', 0, ?3, ?4)",
            params![id, goal, now, now],
        )?;

        Ok(TaskRecord {
            id,
            goal: goal.to_string(),
            status: "queued".to_string(),
            current_step: 0,
            plan_json: None,
            result_summary: None,
            next_task_proposal: None,
            created_at: now.clone(),
            updated_at: now,
        })
    }

    pub fn get_task(&self, id: &str) -> Result<Option<TaskRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, goal, status, current_step, plan_json, result_summary, next_task_proposal, created_at, updated_at
             FROM tasks WHERE id = ?1",
        )?;
        Ok(stmt.query_row(params![id], row_to_task).optional()?)
    }

    pub fn list_tasks(&self, limit: usize) -> Result<Vec<TaskRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, goal, status, current_step, plan_json, result_summary, next_task_proposal, created_at, updated_at
             FROM tasks ORDER BY updated_at DESC LIMIT ?1",
        )?;
        let rows = stmt.query_map(params![limit as i64], row_to_task)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn update_task(
        &self,
        id: &str,
        status: &str,
        current_step: i64,
        plan_json: Option<&str>,
        result_summary: Option<&str>,
        next_task_proposal: Option<&str>,
    ) -> Result<()> {
        let now = Utc::now().to_rfc3339();
        let conn = self.conn.lock().expect("brain mutex poisoned");
        conn.execute(
            "UPDATE tasks
             SET status = ?1,
                 current_step = ?2,
                 plan_json = COALESCE(?3, plan_json),
                 result_summary = COALESCE(?4, result_summary),
                 next_task_proposal = COALESCE(?5, next_task_proposal),
                 updated_at = ?6
             WHERE id = ?7",
            params![
                status,
                current_step,
                plan_json,
                result_summary,
                next_task_proposal,
                now,
                id
            ],
        )?;
        Ok(())
    }

    pub fn save_checkpoint(&self, input: CheckpointInput) -> Result<CheckpointRecord> {
        let now = Utc::now().to_rfc3339();
        let id = Uuid::new_v4().to_string();
        let conn = self.conn.lock().expect("brain mutex poisoned");
        conn.execute(
            "INSERT INTO checkpoints
             (id, task_id, step_index, step_name, status, payload_json, output_json, error_message, retry_count, created_at, updated_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11)",
            params![
                id,
                input.task_id,
                input.step_index,
                input.step_name,
                input.status,
                input.payload_json,
                input.output_json,
                input.error_message,
                input.retry_count,
                now,
                now
            ],
        )?;

        Ok(CheckpointRecord {
            id,
            task_id: input.task_id,
            step_index: input.step_index,
            step_name: input.step_name,
            status: input.status,
            payload_json: input.payload_json,
            output_json: input.output_json,
            error_message: input.error_message,
            retry_count: input.retry_count,
            created_at: now.clone(),
            updated_at: now,
        })
    }

    pub fn list_checkpoints(&self, task_id: &str) -> Result<Vec<CheckpointRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, task_id, step_index, step_name, status, payload_json, output_json, error_message, retry_count, created_at, updated_at
             FROM checkpoints WHERE task_id = ?1 ORDER BY step_index ASC, created_at ASC",
        )?;
        let rows = stmt.query_map(params![task_id], row_to_checkpoint)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn last_checkpoint(&self, task_id: &str) -> Result<Option<CheckpointRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, task_id, step_index, step_name, status, payload_json, output_json, error_message, retry_count, created_at, updated_at
             FROM checkpoints WHERE task_id = ?1 ORDER BY updated_at DESC, rowid DESC LIMIT 1",
        )?;
        Ok(stmt.query_row(params![task_id], row_to_checkpoint).optional()?)
    }

    // -------------------------------------------------------------------------
    // Safety Gate Approvals
    // -------------------------------------------------------------------------

    pub fn create_approval(
        &self,
        task_id: Option<&str>,
        step_index: Option<i64>,
        tool_name: &str,
        args_json: &str,
        risk_level: &str,
        reason: &str,
    ) -> Result<ApprovalRecord> {
        let now = Utc::now().to_rfc3339();
        let id = Uuid::new_v4().to_string();
        let conn = self.conn.lock().expect("brain mutex poisoned");
        conn.execute(
            "INSERT INTO approvals (id, task_id, step_index, tool_name, args_json, risk_level, reason, status, created_at)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 'pending', ?8)",
            params![id, task_id, step_index, tool_name, args_json, risk_level, reason, now],
        )?;

        Ok(ApprovalRecord {
            id,
            task_id: task_id.map(str::to_string),
            step_index,
            tool_name: tool_name.to_string(),
            args_json: args_json.to_string(),
            risk_level: risk_level.to_string(),
            reason: reason.to_string(),
            status: "pending".to_string(),
            created_at: now,
            resolved_at: None,
        })
    }

    pub fn get_approval(&self, id: &str) -> Result<Option<ApprovalRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, task_id, step_index, tool_name, args_json, risk_level, reason, status, created_at, resolved_at
             FROM approvals WHERE id = ?1",
        )?;
        Ok(stmt.query_row(params![id], row_to_approval).optional()?)
    }

    pub fn list_pending_approvals(&self) -> Result<Vec<ApprovalRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, task_id, step_index, tool_name, args_json, risk_level, reason, status, created_at, resolved_at
             FROM approvals WHERE status = 'pending' ORDER BY created_at ASC",
        )?;
        let rows = stmt.query_map([], row_to_approval)?;
        let mut out = Vec::new();
        for row in rows {
            out.push(row?);
        }
        Ok(out)
    }

    pub fn find_approved_for_step(
        &self,
        task_id: &str,
        step_index: i64,
        tool_name: &str,
    ) -> Result<Option<ApprovalRecord>> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, task_id, step_index, tool_name, args_json, risk_level, reason, status, created_at, resolved_at
             FROM approvals
             WHERE task_id = ?1 AND step_index = ?2 AND tool_name = ?3 AND status = 'approved'
             ORDER BY resolved_at DESC LIMIT 1",
        )?;
        Ok(stmt
            .query_row(params![task_id, step_index, tool_name], row_to_approval)
            .optional()?)
    }

    pub fn resolve_approval(&self, id: &str, approved: bool) -> Result<ApprovalRecord> {
        let status = if approved { "approved" } else { "rejected" };
        let now = Utc::now().to_rfc3339();
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let changed = conn.execute(
            "UPDATE approvals SET status = ?1, resolved_at = ?2 WHERE id = ?3",
            params![status, now, id],
        )?;
        if changed == 0 {
            return Err(PezoError::NotFound(format!("approval '{id}' not found")));
        }
        let mut stmt = conn.prepare(
            "SELECT id, task_id, step_index, tool_name, args_json, risk_level, reason, status, created_at, resolved_at
             FROM approvals WHERE id = ?1",
        )?;
        Ok(stmt.query_row(params![id], row_to_approval)?)
    }

    pub fn stats(&self) -> Result<BrainStats> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let nodes: i64 = conn.query_row("SELECT COUNT(*) FROM nodes", [], |r| r.get(0))?;
        let synapses: i64 = conn.query_row("SELECT COUNT(*) FROM synapses", [], |r| r.get(0))?;
        let tasks: i64 = conn.query_row("SELECT COUNT(*) FROM tasks", [], |r| r.get(0))?;
        let checkpoints: i64 =
            conn.query_row("SELECT COUNT(*) FROM checkpoints", [], |r| r.get(0))?;
        let pending_approvals: i64 = conn.query_row(
            "SELECT COUNT(*) FROM approvals WHERE status = 'pending'",
            [],
            |r| r.get(0),
        )?;
        Ok(BrainStats {
            nodes,
            synapses,
            tasks,
            checkpoints,
            pending_approvals,
        })
    }

    /// Flushes WAL frames into the main `pezo_brain.db` file before creating portable sync backups.
    pub fn checkpoint_wal(&self) -> Result<()> {
        let conn = self.conn.lock().expect("brain mutex poisoned");
        let _ = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE);");
        Ok(())
    }
}

fn row_to_node(row: &rusqlite::Row<'_>) -> rusqlite::Result<MemoryNode> {
    let tags_str: String = row.get(4)?;
    let tags: Vec<String> = serde_json::from_str(&tags_str).unwrap_or_default();
    Ok(MemoryNode {
        id: row.get(0)?,
        kind: row.get(1)?,
        title: row.get(2)?,
        content: row.get(3)?,
        tags,
        importance: row.get(5)?,
        access_count: row.get(6)?,
        created_at: row.get(7)?,
        updated_at: row.get(8)?,
    })
}

fn row_to_synapse(row: &rusqlite::Row<'_>) -> rusqlite::Result<Synapse> {
    Ok(Synapse {
        id: row.get(0)?,
        source_id: row.get(1)?,
        target_id: row.get(2)?,
        relation: row.get(3)?,
        weight: row.get(4)?,
        updated_at: row.get(5)?,
    })
}

fn row_to_task(row: &rusqlite::Row<'_>) -> rusqlite::Result<TaskRecord> {
    Ok(TaskRecord {
        id: row.get(0)?,
        goal: row.get(1)?,
        status: row.get(2)?,
        current_step: row.get(3)?,
        plan_json: row.get(4)?,
        result_summary: row.get(5)?,
        next_task_proposal: row.get(6)?,
        created_at: row.get(7)?,
        updated_at: row.get(8)?,
    })
}

fn row_to_checkpoint(row: &rusqlite::Row<'_>) -> rusqlite::Result<CheckpointRecord> {
    Ok(CheckpointRecord {
        id: row.get(0)?,
        task_id: row.get(1)?,
        step_index: row.get(2)?,
        step_name: row.get(3)?,
        status: row.get(4)?,
        payload_json: row.get(5)?,
        output_json: row.get(6)?,
        error_message: row.get(7)?,
        retry_count: row.get(8)?,
        created_at: row.get(9)?,
        updated_at: row.get(10)?,
    })
}

fn row_to_approval(row: &rusqlite::Row<'_>) -> rusqlite::Result<ApprovalRecord> {
    Ok(ApprovalRecord {
        id: row.get(0)?,
        task_id: row.get(1)?,
        step_index: row.get(2)?,
        tool_name: row.get(3)?,
        args_json: row.get(4)?,
        risk_level: row.get(5)?,
        reason: row.get(6)?,
        status: row.get(7)?,
        created_at: row.get(8)?,
        resolved_at: row.get(9)?,
    })
}

fn tokenize(text: &str) -> Vec<String> {
    text.split(|c: char| !c.is_alphanumeric() && c != '_' && c != '-')
        .map(|s| s.to_lowercase())
        .filter(|s| s.chars().count() >= 2)
        .collect()
}

fn lexical_score(node: &MemoryNode, tokens: &[String]) -> f64 {
    let title_l = node.title.to_lowercase();
    let content_l = node.content.to_lowercase();
    let tags_l: Vec<String> = node.tags.iter().map(|t| t.to_lowercase()).collect();

    let mut score = 0.0;
    for tok in tokens {
        if title_l.contains(tok) {
            score += 3.0;
        }
        if tags_l.iter().any(|t| t.contains(tok)) {
            score += 2.5;
        }
        if content_l.contains(tok) {
            score += 1.0;
        }
    }
    score
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn spreading_activation_propagates_across_weighted_synapses() {
        let brain = Brain::open_in_memory().unwrap();
        let n1 = brain
            .add_node(NewNode {
                kind: "error".into(),
                title: "SQLite lock error".into(),
                content: "Database was locked during concurrent write".into(),
                tags: vec!["sqlite".into(), "db".into()],
                importance: 1.5,
            })
            .unwrap();
        let n2 = brain
            .add_node(NewNode {
                kind: "lesson".into(),
                title: "Enable WAL mode".into(),
                content: "PRAGMA journal_mode=WAL prevents reader/writer contention".into(),
                tags: vec!["concurrency".into()],
                importance: 2.0,
            })
            .unwrap();
        let n3 = brain
            .add_node(NewNode {
                kind: "rule".into(),
                title: "Unrelated cooking tip".into(),
                content: "Boil pasta for 9 minutes".into(),
                tags: vec!["food".into()],
                importance: 1.0,
            })
            .unwrap();

        brain
            .upsert_synapse(&n1.id, &n2.id, "fixes", 0.9)
            .unwrap();

        let recalled = brain.recall_spreading_activation("sqlite lock", 5, 2).unwrap();
        let ids: Vec<&str> = recalled.iter().map(|r| r.node.id.as_str()).collect();
        assert!(ids.contains(&n1.id.as_str()));
        assert!(ids.contains(&n2.id.as_str()));
        assert!(!ids.contains(&n3.id.as_str()));
        assert!(recalled.iter().find(|r| r.node.id == n2.id).unwrap().hops == 1);
    }

    #[test]
    fn checkpoints_and_approvals_round_trip() {
        let brain = Brain::open_in_memory().unwrap();
        let task = brain.create_task("Clean temporary build artifacts").unwrap();
        let cp = brain
            .save_checkpoint(CheckpointInput {
                task_id: task.id.clone(),
                step_index: 0,
                step_name: "delete stale cache".into(),
                status: "awaiting_approval".into(),
                payload_json: r#"{"tool":"delete_file"}"#.into(),
                output_json: None,
                error_message: None,
                retry_count: 0,
            })
            .unwrap();
        assert_eq!(brain.last_checkpoint(&task.id).unwrap().unwrap().id, cp.id);

        let app = brain
            .create_approval(
                Some(&task.id),
                Some(0),
                "delete_file",
                r#"{"path":"cache.tmp"}"#,
                "destructive",
                "Deleting files requires explicit user approval",
            )
            .unwrap();
        assert_eq!(brain.list_pending_approvals().unwrap().len(), 1);

        let resolved = brain.resolve_approval(&app.id, true).unwrap();
        assert_eq!(resolved.status, "approved");
        assert!(brain
            .find_approved_for_step(&task.id, 0, "delete_file")
            .unwrap()
            .is_some());
    }
}
