use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use chrono::Utc;
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use tracing::{info, warn};

use crate::error::{PezoError, Result};

/// Transport protocol used to communicate with an MCP server.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum McpTransport {
    Stdio,
    StreamableHttp,
    Sse,
}

impl McpTransport {
    pub fn as_str(&self) -> &'static str {
        match self {
            McpTransport::Stdio => "stdio",
            McpTransport::StreamableHttp => "streamable_http",
            McpTransport::Sse => "sse",
        }
    }

    pub fn from_str_lossy(s: &str) -> Self {
        match s.to_lowercase().as_str() {
            "streamable_http" | "streamable-http" | "http" => McpTransport::StreamableHttp,
            "sse" => McpTransport::Sse,
            _ => McpTransport::Stdio,
        }
    }
}

/// Environment variable requirement declared by an MCP server.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct McpEnvSpec {
    pub name: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub is_required: bool,
    #[serde(default)]
    pub is_secret: bool,
}

/// A single MCP server entry stored in the local searchable SQLite catalog.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct McpCatalogEntry {
    pub id: String,
    pub title: String,
    pub description: String,
    pub source: String,
    pub transport: McpTransport,
    pub command: Option<String>,
    pub args: Vec<String>,
    pub remote_url: Option<String>,
    pub required_env: Vec<McpEnvSpec>,
    pub category: String,
    pub version: Option<String>,
    pub website_url: Option<String>,
    pub repo_url: Option<String>,
    pub enabled: bool,
    /// Only the names of configured scoped env vars are returned over HTTP to prevent secret leaks.
    pub configured_env_keys: Vec<String>,
    pub allow_network: bool,
    pub updated_at: String,
}

/// Internal record including scoped env values (used only when launching this specific MCP's sandbox).
#[derive(Debug, Clone)]
pub struct McpLaunchSpec {
    pub entry: McpCatalogEntry,
    pub scoped_env: HashMap<String, String>,
}

/// Search parameters for the MCP Settings Catalog API/CLI.
#[derive(Debug, Clone, Default)]
pub struct CatalogSearchQuery {
    pub q: Option<String>,
    pub category: Option<String>,
    pub enabled_only: bool,
    pub limit: usize,
    pub offset: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CatalogSearchResult {
    pub total_catalog: i64,
    pub enabled_count: i64,
    pub matched: i64,
    pub items: Vec<McpCatalogEntry>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RegistrySyncReport {
    pub registry_url: String,
    pub pages_fetched: usize,
    pub servers_upserted: usize,
    pub total_catalog: i64,
}

/// Searchable SQLite-backed catalog of 1000+ MCP servers synced from official public registries.
#[derive(Clone)]
pub struct McpCatalog {
    conn: Arc<Mutex<Connection>>,
    registry_url: String,
    http: reqwest::Client,
}

impl McpCatalog {
    /// Opens the `mcp_catalog` tables inside `pezo_brain.db` and seeds curated core MCPs.
    pub fn open<P: AsRef<Path>>(db_path: P, registry_url: String) -> Result<Self> {
        if let Some(parent) = db_path.as_ref().parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)?;
            }
        }
        let conn = Connection::open(db_path)?;
        Self::init(conn, registry_url)
    }

    /// Opens an in-memory catalog (useful for tests).
    pub fn open_in_memory(registry_url: String) -> Result<Self> {
        let conn = Connection::open_in_memory()?;
        Self::init(conn, registry_url)
    }

    fn init(conn: Connection, registry_url: String) -> Result<Self> {
        conn.execute_batch(
            "
            PRAGMA journal_mode = WAL;
            PRAGMA busy_timeout = 5000;
            PRAGMA foreign_keys = ON;

            CREATE TABLE IF NOT EXISTS mcp_catalog (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                description TEXT NOT NULL,
                source TEXT NOT NULL,
                transport TEXT NOT NULL,
                command TEXT,
                args_json TEXT NOT NULL DEFAULT '[]',
                remote_url TEXT,
                required_env_json TEXT NOT NULL DEFAULT '[]',
                category TEXT NOT NULL DEFAULT 'general',
                version TEXT,
                website_url TEXT,
                repo_url TEXT,
                enabled INTEGER NOT NULL DEFAULT 0,
                user_env_json TEXT NOT NULL DEFAULT '{}',
                allow_network INTEGER NOT NULL DEFAULT 1,
                updated_at TEXT NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_mcp_catalog_enabled ON mcp_catalog(enabled);
            CREATE INDEX IF NOT EXISTS idx_mcp_catalog_category ON mcp_catalog(category);
            CREATE INDEX IF NOT EXISTS idx_mcp_catalog_title ON mcp_catalog(title);
            ",
        )?;

        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(20))
            .user_agent(concat!("pezo-core/", env!("CARGO_PKG_VERSION")))
            .build()?;

        let catalog = Self {
            conn: Arc::new(Mutex::new(conn)),
            registry_url,
            http,
        };
        catalog.seed_core_entries()?;
        Ok(catalog)
    }

    pub fn registry_url(&self) -> &str {
        &self.registry_url
    }

    /// Seeds essential Pezo integrations (Canva, GitHub, Drive, Filesystem, Obscura, Telegram, etc.)
    /// without overwriting existing user-configured flags or secrets.
    fn seed_core_entries(&self) -> Result<()> {
        let seeds = vec![
            SeedServer::remote(
                "canva",
                "Canva",
                "Design presentations, social posts, banners, and brand assets via Canva's official remote MCP server.",
                "https://mcp.canva.com/mcp",
                "design",
                vec![McpEnvSpec {
                    name: "CANVA_ACCESS_TOKEN".into(),
                    description: "OAuth Bearer token for Canva MCP".into(),
                    is_required: false,
                    is_secret: true,
                }],
            ),
            SeedServer::stdio(
                "github",
                "GitHub",
                "Repositories, pull requests, issues, code search, and GitHub Actions automation.",
                "npx",
                &["-y", "@modelcontextprotocol/server-github"],
                "developer",
                true,
                vec![McpEnvSpec {
                    name: "GITHUB_PERSONAL_ACCESS_TOKEN".into(),
                    description: "Scoped GitHub token for this MCP sandbox".into(),
                    is_required: true,
                    is_secret: true,
                }],
            ),
            SeedServer::stdio(
                "gdrive",
                "Google Drive",
                "Search, inspect, and read documents, sheets, and files stored in Google Drive.",
                "npx",
                &["-y", "@modelcontextprotocol/server-gdrive"],
                "storage",
                true,
                vec![McpEnvSpec {
                    name: "GDRIVE_CREDENTIALS_PATH".into(),
                    description: "Path to scoped Google Drive OAuth credentials".into(),
                    is_required: false,
                    is_secret: false,
                }],
            ),
            SeedServer::stdio(
                "filesystem",
                "Filesystem (Sandboxed)",
                "Sandboxed local directory & file read/write tools via official MCP filesystem server.",
                "npx",
                &["-y", "@modelcontextprotocol/server-filesystem", "."],
                "storage",
                false,
                vec![],
            ),
            SeedServer::stdio(
                "obscura",
                "Obscura Headless Browser",
                "Lightweight Rust headless browser MCP for fast web reading and DOM interaction without Chromium.",
                "obscura-mcp",
                &[],
                "web",
                true,
                vec![],
            ),
            SeedServer::stdio(
                "telegram",
                "Telegram Bot",
                "Send concise status updates, approval requests, and next-task proposals via Telegram.",
                "npx",
                &["-y", "telegram-mcp"],
                "communication",
                true,
                vec![McpEnvSpec {
                    name: "TELEGRAM_BOT_TOKEN".into(),
                    description: "Telegram Bot API token".into(),
                    is_required: true,
                    is_secret: true,
                }],
            ),
            SeedServer::stdio(
                "fetch",
                "Web Fetch (HTML to Markdown)",
                "Lightweight HTTP fetcher converting web pages and docs to clean Markdown.",
                "uvx",
                &["mcp-server-fetch"],
                "web",
                true,
                vec![],
            ),
            SeedServer::stdio(
                "sqlite",
                "SQLite Inspector",
                "Query, inspect schemas, and analyze local SQLite databases.",
                "uvx",
                &["mcp-server-sqlite"],
                "database",
                false,
                vec![],
            ),
            SeedServer::stdio(
                "memory",
                "Knowledge Graph Memory",
                "Auxiliary entity-relation knowledge graph server over stdio.",
                "npx",
                &["-y", "@modelcontextprotocol/server-memory"],
                "ai",
                false,
                vec![],
            ),
            SeedServer::stdio(
                "sequential-thinking",
                "Sequential Thinking",
                "Structured multi-step reasoning and hypothesis verification MCP.",
                "npx",
                &["-y", "@modelcontextprotocol/server-sequential-thinking"],
                "ai",
                false,
                vec![],
            ),
        ];

        let now = Utc::now().to_rfc3339();
        let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
        for s in seeds {
            let args_json = serde_json::to_string(&s.args)?;
            let env_json = serde_json::to_string(&s.required_env)?;
            conn.execute(
                "INSERT OR IGNORE INTO mcp_catalog
                 (id, title, description, source, transport, command, args_json, remote_url, required_env_json, category, version, website_url, repo_url, enabled, user_env_json, allow_network, updated_at)
                 VALUES (?1, ?2, ?3, 'curated', ?4, ?5, ?6, ?7, ?8, ?9, '1.0.0', NULL, NULL, 0, '{}', ?10, ?11)",
                params![
                    s.id,
                    s.title,
                    s.description,
                    s.transport.as_str(),
                    s.command,
                    args_json,
                    s.remote_url,
                    env_json,
                    s.category,
                    if s.allow_network { 1 } else { 0 },
                    now
                ],
            )?;
        }
        Ok(())
    }

    /// Fetches and caches 1000+ MCP server definitions from the official public MCP Registry
    /// using cursor pagination, storing them in SQLite for instant offline search.
    pub async fn sync_from_registry(&self, max_entries: usize) -> Result<RegistrySyncReport> {
        let target = max_entries.clamp(10, 5000);
        let mut cursor: Option<String> = None;
        let mut pages_fetched = 0usize;
        let mut collected: HashMap<String, RegistryNormalized> = HashMap::new();
        let mut seen_cursors: HashSet<String> = HashSet::new();

        while collected.len() < target {
            let mut url = format!(
                "{}?limit=100&version=latest",
                self.registry_url.trim_end_matches('/')
            );
            if let Some(ref c) = cursor {
                url.push_str("&cursor=");
                url.push_str(&percent_encode_query_val(c));
            }

            let resp = self
                .http
                .get(&url)
                .send()
                .await
                .map_err(|e| PezoError::Mcp(format!("registry fetch failed: {e}")))?;

            if !resp.status().is_success() {
                let status = resp.status();
                let preview: String = resp.text().await.unwrap_or_default().chars().take(200).collect();
                return Err(PezoError::Mcp(format!(
                    "MCP registry returned HTTP {status}: {preview}"
                )));
            }

            let page: RegistryPage = resp
                .json()
                .await
                .map_err(|e| PezoError::Mcp(format!("invalid MCP registry JSON: {e}")))?;

            pages_fetched += 1;
            let batch_len = page.servers.len();

            for item in page.servers {
                if let Some(norm) = normalize_registry_item(item) {
                    collected.entry(norm.id.clone()).or_insert(norm);
                }
                if collected.len() >= target {
                    break;
                }
            }

            let next = page
                .metadata
                .and_then(|m| m.next_cursor)
                .filter(|c| !c.trim().is_empty());

            match next {
                Some(c) if batch_len > 0 && seen_cursors.insert(c.clone()) => {
                    cursor = Some(c);
                }
                _ => break,
            }
        }

        let upserted = self.upsert_registry_batch(collected.into_values().collect())?;
        let total = self.total_count()?;
        info!(
            pages_fetched,
            upserted,
            total_catalog = total,
            "Synced MCP catalog from official registry"
        );

        Ok(RegistrySyncReport {
            registry_url: self.registry_url.clone(),
            pages_fetched,
            servers_upserted: upserted,
            total_catalog: total,
        })
    }

    fn upsert_registry_batch(&self, items: Vec<RegistryNormalized>) -> Result<usize> {
        let now = Utc::now().to_rfc3339();
        let mut conn = self.conn.lock().expect("mcp catalog mutex poisoned");
        let tx = conn.transaction()?;
        let mut count = 0usize;

        {
            let mut stmt = tx.prepare(
                "INSERT INTO mcp_catalog
                 (id, title, description, source, transport, command, args_json, remote_url, required_env_json, category, version, website_url, repo_url, enabled, user_env_json, allow_network, updated_at)
                 VALUES (?1, ?2, ?3, 'official_registry', ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, 0, '{}', 1, ?13)
                 ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    description = excluded.description,
                    source = CASE WHEN mcp_catalog.source = 'curated' THEN 'curated' ELSE excluded.source END,
                    transport = excluded.transport,
                    command = COALESCE(excluded.command, mcp_catalog.command),
                    args_json = CASE WHEN excluded.args_json != '[]' THEN excluded.args_json ELSE mcp_catalog.args_json END,
                    remote_url = COALESCE(excluded.remote_url, mcp_catalog.remote_url),
                    required_env_json = excluded.required_env_json,
                    category = excluded.category,
                    version = excluded.version,
                    website_url = COALESCE(excluded.website_url, mcp_catalog.website_url),
                    repo_url = COALESCE(excluded.repo_url, mcp_catalog.repo_url),
                    updated_at = excluded.updated_at",
            )?;

            for item in items {
                let args_json = serde_json::to_string(&item.args)?;
                let env_json = serde_json::to_string(&item.required_env)?;
                stmt.execute(params![
                    item.id,
                    item.title,
                    item.description,
                    item.transport.as_str(),
                    item.command,
                    args_json,
                    item.remote_url,
                    env_json,
                    item.category,
                    item.version,
                    item.website_url,
                    item.repo_url,
                    now
                ])?;
                count += 1;
            }
        }

        tx.commit()?;
        Ok(count)
    }

    /// Registers or updates a custom MCP server entry (useful for local custom tools or tests).
    pub fn register_custom(&self, spec: CustomMcpSpec) -> Result<McpCatalogEntry> {
        let now = Utc::now().to_rfc3339();
        let args_json = serde_json::to_string(&spec.args)?;
        let env_spec_json = serde_json::to_string(&spec.required_env)?;
        let user_env_json = serde_json::to_string(&spec.env)?;

        {
            let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
            conn.execute(
                "INSERT INTO mcp_catalog
                 (id, title, description, source, transport, command, args_json, remote_url, required_env_json, category, version, website_url, repo_url, enabled, user_env_json, allow_network, updated_at)
                 VALUES (?1, ?2, ?3, 'custom', ?4, ?5, ?6, ?7, ?8, ?9, 'custom', NULL, NULL, 0, ?10, ?11, ?12)
                 ON CONFLICT(id) DO UPDATE SET
                    title = excluded.title,
                    description = excluded.description,
                    transport = excluded.transport,
                    command = excluded.command,
                    args_json = excluded.args_json,
                    remote_url = excluded.remote_url,
                    required_env_json = excluded.required_env_json,
                    category = excluded.category,
                    user_env_json = excluded.user_env_json,
                    allow_network = excluded.allow_network,
                    updated_at = excluded.updated_at",
                params![
                    spec.id,
                    spec.title,
                    spec.description,
                    spec.transport.as_str(),
                    spec.command,
                    args_json,
                    spec.remote_url,
                    env_spec_json,
                    spec.category,
                    user_env_json,
                    if spec.allow_network { 1 } else { 0 },
                    now
                ],
            )?;
        }

        self.get(&spec.id)?
            .ok_or_else(|| PezoError::NotFound(format!("MCP '{id}' missing after insert", id = spec.id)))
    }

    pub fn search(&self, query: &CatalogSearchQuery) -> Result<CatalogSearchResult> {
        let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
        let total_catalog: i64 =
            conn.query_row("SELECT COUNT(*) FROM mcp_catalog", [], |r| r.get(0))?;
        let enabled_count: i64 = conn.query_row(
            "SELECT COUNT(*) FROM mcp_catalog WHERE enabled = 1",
            [],
            |r| r.get(0),
        )?;

        let mut clauses: Vec<String> = Vec::new();
        let mut values: Vec<rusqlite::types::Value> = Vec::new();

        if let Some(ref q) = query.q {
            let trimmed = q.trim();
            if !trimmed.is_empty() {
                let pattern = format!("%{}%", trimmed.to_lowercase());
                clauses.push(
                    "(LOWER(id) LIKE ? OR LOWER(title) LIKE ? OR LOWER(description) LIKE ? OR LOWER(category) LIKE ?)"
                        .to_string(),
                );
                for _ in 0..4 {
                    values.push(rusqlite::types::Value::Text(pattern.clone()));
                }
            }
        }

        if let Some(ref cat) = query.category {
            let trimmed = cat.trim();
            if !trimmed.is_empty() {
                clauses.push("LOWER(category) = ?".to_string());
                values.push(rusqlite::types::Value::Text(trimmed.to_lowercase()));
            }
        }

        if query.enabled_only {
            clauses.push("enabled = 1".to_string());
        }

        let where_sql = if clauses.is_empty() {
            String::new()
        } else {
            format!("WHERE {}", clauses.join(" AND "))
        };

        let count_sql = format!("SELECT COUNT(*) FROM mcp_catalog {where_sql}");
        let matched: i64 = conn.query_row(
            &count_sql,
            rusqlite::params_from_iter(values.iter()),
            |r| r.get(0),
        )?;

        let limit = if query.limit == 0 {
            50
        } else {
            query.limit.clamp(1, 200)
        };
        let list_sql = format!(
            "SELECT id, title, description, source, transport, command, args_json, remote_url,
                    required_env_json, category, version, website_url, repo_url, enabled,
                    user_env_json, allow_network, updated_at
             FROM mcp_catalog
             {where_sql}
             ORDER BY enabled DESC, CASE source WHEN 'curated' THEN 0 WHEN 'custom' THEN 1 ELSE 2 END, title ASC
             LIMIT ? OFFSET ?"
        );

        let mut list_vals = values;
        list_vals.push(rusqlite::types::Value::Integer(limit as i64));
        list_vals.push(rusqlite::types::Value::Integer(query.offset as i64));

        let mut stmt = conn.prepare(&list_sql)?;
        let rows = stmt.query_map(rusqlite::params_from_iter(list_vals.iter()), row_to_launch_spec)?;
        let mut items = Vec::new();
        for row in rows {
            items.push(row?.entry);
        }

        Ok(CatalogSearchResult {
            total_catalog,
            enabled_count,
            matched,
            items,
        })
    }

    pub fn get(&self, id: &str) -> Result<Option<McpCatalogEntry>> {
        Ok(self.get_launch_spec(id)?.map(|s| s.entry))
    }

    pub fn get_launch_spec(&self, id: &str) -> Result<Option<McpLaunchSpec>> {
        let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
        let mut stmt = conn.prepare(
            "SELECT id, title, description, source, transport, command, args_json, remote_url,
                    required_env_json, category, version, website_url, repo_url, enabled,
                    user_env_json, allow_network, updated_at
             FROM mcp_catalog WHERE id = ?1",
        )?;
        Ok(stmt.query_row(params![id], row_to_launch_spec).optional()?)
    }

    pub fn set_enabled(&self, id: &str, enabled: bool) -> Result<McpCatalogEntry> {
        let now = Utc::now().to_rfc3339();
        {
            let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
            let changed = conn.execute(
                "UPDATE mcp_catalog SET enabled = ?1, updated_at = ?2 WHERE id = ?3",
                params![if enabled { 1 } else { 0 }, now, id],
            )?;
            if changed == 0 {
                return Err(PezoError::NotFound(format!("MCP server '{id}' not found in catalog")));
            }
        }
        self.get(id)?
            .ok_or_else(|| PezoError::NotFound(format!("MCP server '{id}' not found")))
    }

    pub fn update_config(
        &self,
        id: &str,
        env_updates: Option<HashMap<String, String>>,
        args_override: Option<Vec<String>>,
        allow_network: Option<bool>,
    ) -> Result<McpCatalogEntry> {
        let mut spec = self
            .get_launch_spec(id)?
            .ok_or_else(|| PezoError::NotFound(format!("MCP server '{id}' not found")))?;

        if let Some(updates) = env_updates {
            for (k, v) in updates {
                if v.trim().is_empty() {
                    spec.scoped_env.remove(&k);
                } else {
                    spec.scoped_env.insert(k, v);
                }
            }
        }
        let args = args_override.unwrap_or(spec.entry.args);
        let allow_net = allow_network.unwrap_or(spec.entry.allow_network);
        let now = Utc::now().to_rfc3339();

        {
            let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
            conn.execute(
                "UPDATE mcp_catalog
                 SET user_env_json = ?1, args_json = ?2, allow_network = ?3, updated_at = ?4
                 WHERE id = ?5",
                params![
                    serde_json::to_string(&spec.scoped_env)?,
                    serde_json::to_string(&args)?,
                    if allow_net { 1 } else { 0 },
                    now,
                    id
                ],
            )?;
        }

        self.get(id)?
            .ok_or_else(|| PezoError::NotFound(format!("MCP server '{id}' not found")))
    }

    pub fn total_count(&self) -> Result<i64> {
        let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
        Ok(conn.query_row("SELECT COUNT(*) FROM mcp_catalog", [], |r| r.get(0))?)
    }

    pub fn enabled_count(&self) -> Result<i64> {
        let conn = self.conn.lock().expect("mcp catalog mutex poisoned");
        Ok(conn.query_row(
            "SELECT COUNT(*) FROM mcp_catalog WHERE enabled = 1",
            [],
            |r| r.get(0),
        )?)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CustomMcpSpec {
    pub id: String,
    pub title: String,
    pub description: String,
    pub transport: McpTransport,
    pub command: Option<String>,
    #[serde(default)]
    pub args: Vec<String>,
    pub remote_url: Option<String>,
    #[serde(default)]
    pub required_env: Vec<McpEnvSpec>,
    #[serde(default = "default_custom_category")]
    pub category: String,
    #[serde(default)]
    pub env: HashMap<String, String>,
    #[serde(default = "default_true")]
    pub allow_network: bool,
}

fn default_custom_category() -> String {
    "custom".to_string()
}

fn default_true() -> bool {
    true
}

struct SeedServer {
    id: String,
    title: String,
    description: String,
    transport: McpTransport,
    command: Option<String>,
    args: Vec<String>,
    remote_url: Option<String>,
    required_env: Vec<McpEnvSpec>,
    category: String,
    allow_network: bool,
}

impl SeedServer {
    fn stdio(
        id: &str,
        title: &str,
        description: &str,
        command: &str,
        args: &[&str],
        category: &str,
        allow_network: bool,
        required_env: Vec<McpEnvSpec>,
    ) -> Self {
        Self {
            id: id.into(),
            title: title.into(),
            description: description.into(),
            transport: McpTransport::Stdio,
            command: Some(command.into()),
            args: args.iter().map(|s| (*s).to_string()).collect(),
            remote_url: None,
            required_env,
            category: category.into(),
            allow_network,
        }
    }

    fn remote(
        id: &str,
        title: &str,
        description: &str,
        url: &str,
        category: &str,
        required_env: Vec<McpEnvSpec>,
    ) -> Self {
        Self {
            id: id.into(),
            title: title.into(),
            description: description.into(),
            transport: McpTransport::StreamableHttp,
            command: None,
            args: Vec::new(),
            remote_url: Some(url.into()),
            required_env,
            category: category.into(),
            allow_network: true,
        }
    }
}

// -----------------------------------------------------------------------------
// Official MCP Registry JSON models (`https://registry.modelcontextprotocol.io/v0/servers`)
// -----------------------------------------------------------------------------

#[derive(Deserialize)]
struct RegistryPage {
    #[serde(default)]
    servers: Vec<RegistryEntryEnvelope>,
    metadata: Option<RegistryMetadata>,
}

#[derive(Deserialize)]
struct RegistryMetadata {
    #[serde(rename = "nextCursor")]
    next_cursor: Option<String>,
}

#[derive(Deserialize)]
struct RegistryEntryEnvelope {
    server: RegistryServerObj,
}

#[derive(Deserialize)]
struct RegistryServerObj {
    name: String,
    title: Option<String>,
    #[serde(default)]
    description: String,
    version: Option<String>,
    #[serde(rename = "websiteUrl")]
    website_url: Option<String>,
    repository: Option<RegistryRepo>,
    #[serde(default)]
    remotes: Vec<RegistryRemote>,
    #[serde(default)]
    packages: Vec<RegistryPackage>,
}

#[derive(Deserialize)]
struct RegistryRepo {
    url: Option<String>,
}

#[derive(Deserialize)]
struct RegistryRemote {
    #[serde(rename = "type", default)]
    kind: String,
    url: Option<String>,
}

#[derive(Deserialize)]
struct RegistryPackage {
    #[serde(rename = "registryType", default)]
    registry_type: String,
    identifier: Option<String>,
    #[serde(rename = "runtimeHint")]
    runtime_hint: Option<String>,
    #[serde(rename = "runtimeArguments", default)]
    runtime_arguments: Vec<RegistryArg>,
    #[serde(rename = "environmentVariables", default)]
    environment_variables: Vec<RegistryEnvVar>,
}

#[derive(Deserialize)]
struct RegistryArg {
    value: Option<String>,
}

#[derive(Deserialize)]
struct RegistryEnvVar {
    name: String,
    #[serde(default)]
    description: String,
    #[serde(rename = "isRequired", default)]
    is_required: bool,
    #[serde(rename = "isSecret", default)]
    is_secret: bool,
}

struct RegistryNormalized {
    id: String,
    title: String,
    description: String,
    transport: McpTransport,
    command: Option<String>,
    args: Vec<String>,
    remote_url: Option<String>,
    required_env: Vec<McpEnvSpec>,
    category: String,
    version: Option<String>,
    website_url: Option<String>,
    repo_url: Option<String>,
}

fn normalize_registry_item(env: RegistryEntryEnvelope) -> Option<RegistryNormalized> {
    let s = env.server;
    if s.name.trim().is_empty() {
        return None;
    }

    let mut transport = McpTransport::Stdio;
    let mut command: Option<String> = None;
    let mut args: Vec<String> = Vec::new();
    let mut remote_url: Option<String> = None;
    let mut required_env: Vec<McpEnvSpec> = Vec::new();

    if let Some(pkg) = s.packages.first() {
        transport = McpTransport::Stdio;
        let hint = pkg.runtime_hint.as_deref().unwrap_or("");
        let (cmd, default_prefix): (&str, Vec<String>) = match (pkg.registry_type.as_str(), hint) {
            (_, "npx") | ("npm", _) => ("npx", vec!["-y".to_string()]),
            (_, "uvx") | ("pypi", _) => ("uvx", vec![]),
            (_, "docker") | ("oci", _) => ("docker", vec!["run".into(), "-i".into(), "--rm".into()]),
            (_, other) if !other.is_empty() => (other, vec![]),
            _ => ("npx", vec!["-y".to_string()]),
        };
        command = Some(cmd.to_string());
        if pkg.runtime_arguments.is_empty() {
            args.extend(default_prefix);
        } else {
            for ra in &pkg.runtime_arguments {
                if let Some(ref v) = ra.value {
                    args.push(v.clone());
                }
            }
        }
        if let Some(ref ident) = pkg.identifier {
            args.push(ident.clone());
        }
        for ev in &pkg.environment_variables {
            required_env.push(McpEnvSpec {
                name: ev.name.clone(),
                description: ev.description.clone(),
                is_required: ev.is_required,
                is_secret: ev.is_secret,
            });
        }
    } else if let Some(rem) = s.remotes.first() {
        transport = McpTransport::from_str_lossy(&rem.kind);
        remote_url = rem.url.clone();
    } else {
        warn!(server = %s.name, "MCP registry entry has neither packages nor remotes");
    }

    let title = s
        .title
        .filter(|t| !t.trim().is_empty())
        .unwrap_or_else(|| s.name.split('/').last().unwrap_or(&s.name).to_string());
    let category = infer_category(&s.name, &title, &s.description);

    Some(RegistryNormalized {
        id: s.name,
        title,
        description: s.description,
        transport,
        command,
        args,
        remote_url,
        required_env,
        category,
        version: s.version,
        website_url: s.website_url,
        repo_url: s.repository.and_then(|r| r.url),
    })
}

fn infer_category(id: &str, title: &str, desc: &str) -> String {
    let hay = format!("{id} {title} {desc}").to_lowercase();
    if hay.contains("canva") || hay.contains("figma") || hay.contains("design") || hay.contains("image") {
        "design".into()
    } else if hay.contains("github") || hay.contains("git") || hay.contains("code") || hay.contains("docker") || hay.contains("kubernetes") {
        "developer".into()
    } else if hay.contains("drive") || hay.contains("file") || hay.contains("s3") || hay.contains("storage") || hay.contains("dropbox") {
        "storage".into()
    } else if hay.contains("sql") || hay.contains("postgres") || hay.contains("mongo") || hay.contains("redis") || hay.contains("database") {
        "database".into()
    } else if hay.contains("telegram") || hay.contains("slack") || hay.contains("discord") || hay.contains("mail") || hay.contains("whatsapp") {
        "communication".into()
    } else if hay.contains("browser") || hay.contains("web") || hay.contains("scrape") || hay.contains("search") || hay.contains("fetch") {
        "web".into()
    } else if hay.contains("memory") || hay.contains("rag") || hay.contains("vector") || hay.contains("llm") || hay.contains("ai") {
        "ai".into()
    } else {
        "general".into()
    }
}

fn row_to_launch_spec(row: &rusqlite::Row<'_>) -> rusqlite::Result<McpLaunchSpec> {
    let transport_str: String = row.get(4)?;
    let args_str: String = row.get(6)?;
    let req_env_str: String = row.get(8)?;
    let enabled_int: i64 = row.get(13)?;
    let user_env_str: String = row.get(14)?;
    let allow_net_int: i64 = row.get(15)?;

    let args: Vec<String> = serde_json::from_str(&args_str).unwrap_or_default();
    let required_env: Vec<McpEnvSpec> = serde_json::from_str(&req_env_str).unwrap_or_default();
    let scoped_env: HashMap<String, String> = serde_json::from_str(&user_env_str).unwrap_or_default();
    let mut configured_env_keys: Vec<String> = scoped_env.keys().cloned().collect();
    configured_env_keys.sort();

    let entry = McpCatalogEntry {
        id: row.get(0)?,
        title: row.get(1)?,
        description: row.get(2)?,
        source: row.get(3)?,
        transport: McpTransport::from_str_lossy(&transport_str),
        command: row.get(5)?,
        args,
        remote_url: row.get(7)?,
        required_env,
        category: row.get(9)?,
        version: row.get(10)?,
        website_url: row.get(11)?,
        repo_url: row.get(12)?,
        enabled: enabled_int != 0,
        configured_env_keys,
        allow_network: allow_net_int != 0,
        updated_at: row.get(16)?,
    };

    Ok(McpLaunchSpec { entry, scoped_env })
}

fn percent_encode_query_val(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            _ => {
                out.push_str(&format!("%{:02X}", b));
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{extract::Query, routing::get, Json, Router};
    use serde_json::json;

    #[tokio::test]
    async fn seeds_core_mcps_and_syncs_paginated_registry_into_searchable_sqlite_cache() {
        #[derive(Deserialize)]
        struct Params {
            cursor: Option<String>,
        }

        let mock_registry = Router::new().route(
            "/v0/servers",
            get(|Query(p): Query<Params>| async move {
                if p.cursor.is_none() {
                    Json(json!({
                        "servers": [
                            {
                                "server": {
                                    "name": "io.example/linear-mcp",
                                    "title": "Linear Issues",
                                    "description": "Manage Linear issues and projects",
                                    "version": "1.2.0",
                                    "remotes": [{ "type": "streamable-http", "url": "https://mcp.linear.app/mcp" }]
                                }
                            }
                        ],
                        "metadata": { "nextCursor": "page2" }
                    }))
                } else {
                    Json(json!({
                        "servers": [
                            {
                                "server": {
                                    "name": "io.example/notion-mcp",
                                    "title": "Notion Docs",
                                    "description": "Search and edit Notion workspaces",
                                    "version": "0.9.0",
                                    "packages": [{
                                        "registryType": "npm",
                                        "identifier": "@notionhq/notion-mcp-server",
                                        "runtimeHint": "npx"
                                    }]
                                }
                            }
                        ],
                        "metadata": {}
                    }))
                }
            }),
        );

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, mock_registry).await.unwrap();
        });

        let catalog = McpCatalog::open_in_memory(format!("http://{addr}/v0/servers")).unwrap();
        assert!(catalog.get("canva").unwrap().is_some());
        assert!(catalog.get("obscura").unwrap().is_some());

        let report = catalog.sync_from_registry(100).await.unwrap();
        assert_eq!(report.pages_fetched, 2);
        assert_eq!(report.servers_upserted, 2);

        let found = catalog
            .search(&CatalogSearchQuery {
                q: Some("notion".into()),
                limit: 10,
                ..Default::default()
            })
            .unwrap();
        assert_eq!(found.matched, 1);
        assert_eq!(found.items[0].command.as_deref(), Some("npx"));
    }
}
