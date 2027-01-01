use std::path::{Path, PathBuf};
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use russh::client;
use russh::ChannelMsg;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use crate::error::{PezoError, Result};
use crate::safety::SafetyGate;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SshServerProfile {
    pub id: String,
    pub name: String,
    pub host: String,
    #[serde(default = "default_ssh_port")]
    pub port: u16,
    pub username: String,
    /// `"password"` or `"private_key"`
    #[serde(default = "default_auth_kind")]
    pub auth_kind: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub password: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub private_key_pem: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub key_passphrase: Option<String>,
}

fn default_ssh_port() -> u16 {
    22
}

fn default_auth_kind() -> String {
    "password".into()
}

/// Sanitized SSH server summary (never exposes raw passwords or private keys in API responses).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SshServerSummary {
    pub id: String,
    pub name: String,
    pub host: String,
    pub port: u16,
    pub username: String,
    pub auth_kind: String,
    pub has_password: bool,
    pub has_private_key: bool,
}

impl From<&SshServerProfile> for SshServerSummary {
    fn from(p: &SshServerProfile) -> Self {
        Self {
            id: p.id.clone(),
            name: p.name.clone(),
            host: p.host.clone(),
            port: p.port,
            username: p.username.clone(),
            auth_kind: p.auth_kind.clone(),
            has_password: p.password.as_deref().map(|s| !s.is_empty()).unwrap_or(false),
            has_private_key: p
                .private_key_pem
                .as_deref()
                .map(|s| !s.trim().is_empty())
                .unwrap_or(false),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SshExecResult {
    pub server_id: String,
    pub host: String,
    pub command: String,
    pub exit_code: i32,
    pub stdout: String,
    pub stderr: String,
    pub duration_ms: u64,
}

struct PezoSshClientHandler;

#[async_trait]
impl client::Handler for PezoSshClientHandler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        _server_public_key: &russh_keys::PublicKey,
    ) -> std::result::Result<bool, Self::Error> {
        Ok(true)
    }
}

/// Pure-Rust SSH Client & Saved Server Profile Manager (`russh`).
pub struct SshManager {
    store_path: PathBuf,
    profiles: RwLock<Vec<SshServerProfile>>,
}

impl SshManager {
    pub fn new(workspace_dir: &Path) -> Self {
        let store_path = workspace_dir.join(".pezo").join("ssh_servers.json");
        let loaded = std::fs::read_to_string(&store_path)
            .ok()
            .and_then(|s| serde_json::from_str::<Vec<SshServerProfile>>(&s).ok())
            .unwrap_or_default();
        Self {
            store_path,
            profiles: RwLock::new(loaded),
        }
    }

    pub fn list_summaries(&self) -> Vec<SshServerSummary> {
        self.profiles
            .read()
            .map(|list| list.iter().map(SshServerSummary::from).collect())
            .unwrap_or_default()
    }

    pub fn get_profile(&self, id_or_name: &str) -> Option<SshServerProfile> {
        let q = id_or_name.trim();
        self.profiles.read().ok().and_then(|list| {
            list.iter()
                .find(|p| p.id == q || p.name.eq_ignore_ascii_case(q) || p.host.eq_ignore_ascii_case(q))
                .cloned()
        })
    }

    pub fn upsert_profile(&self, mut profile: SshServerProfile) -> Result<SshServerSummary> {
        if profile.host.trim().is_empty() || profile.username.trim().is_empty() {
            return Err(PezoError::Tool("SSH server requires non-empty host and username".into()));
        }
        if profile.id.trim().is_empty() {
            profile.id = Uuid::new_v4().to_string();
        }
        if profile.name.trim().is_empty() {
            profile.name = format!("{}@{}", profile.username, profile.host);
        }
        if profile.port == 0 {
            profile.port = 22;
        }
        let summary = SshServerSummary::from(&profile);
        let mut list = self
            .profiles
            .write()
            .map_err(|_| PezoError::Tool("ssh profiles lock poisoned".into()))?;
        if let Some(existing) = list.iter_mut().find(|p| p.id == profile.id) {
            *existing = profile;
        } else {
            list.push(profile);
        }
        self.save_locked(&list)?;
        Ok(summary)
    }

    pub fn delete_profile(&self, id: &str) -> Result<bool> {
        let mut list = self
            .profiles
            .write()
            .map_err(|_| PezoError::Tool("ssh profiles lock poisoned".into()))?;
        let before = list.len();
        list.retain(|p| p.id != id);
        let deleted = list.len() != before;
        if deleted {
            self.save_locked(&list)?;
        }
        Ok(deleted)
    }

    fn save_locked(&self, list: &[SshServerProfile]) -> Result<()> {
        if let Some(parent) = self.store_path.parent() {
            std::fs::create_dir_all(parent)?;
        }
        let data = serde_json::to_string_pretty(list)?;
        std::fs::write(&self.store_path, data)?;
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = std::fs::set_permissions(&self.store_path, std::fs::Permissions::from_mode(0o600));
        }
        Ok(())
    }

    /// Executes a command over pure-Rust SSH with Safety Gate check on destructive commands.
    pub async fn exec_on_saved(
        &self,
        server_id_or_name: &str,
        command: &str,
        timeout_secs: u64,
        safety: &SafetyGate,
    ) -> Result<SshExecResult> {
        let profile = self.get_profile(server_id_or_name).ok_or_else(|| {
            PezoError::Tool(format!(
                "SSH server '{server_id_or_name}' not found — save it in Terminal → SSH Servers first"
            ))
        })?;
        Self::exec_with_profile(&profile, command, timeout_secs, safety).await
    }

    pub async fn exec_with_profile(
        profile: &SshServerProfile,
        command: &str,
        timeout_secs: u64,
        safety: &SafetyGate,
    ) -> Result<SshExecResult> {
        let cmd = command.trim();
        if cmd.is_empty() {
            return Err(PezoError::Tool("SSH command cannot be empty".into()));
        }

        // Enforce Safety Gate on destructive remote commands
        let verdict = safety.evaluate_ssh_command(cmd);
        if verdict.requires_approval {
            return Err(PezoError::Tool(format!(
                "Safety Gate blocked destructive SSH command: {}",
                verdict.reason
            )));
        }

        let started = Instant::now();
        let timeout = Duration::from_secs(timeout_secs.clamp(5, 120));

        let exec_future = async {
            let config = Arc::new(client::Config {
                inactivity_timeout: Some(timeout),
                ..Default::default()
            });
            let addr = (profile.host.as_str(), profile.port);
            let mut session = client::connect(config, addr, PezoSshClientHandler)
                .await
                .map_err(|e| PezoError::Tool(format!("SSH connect failed ({}:{}): {e}", profile.host, profile.port)))?;

            let authed = if profile.auth_kind.eq_ignore_ascii_case("private_key")
                || profile.private_key_pem.as_deref().map(|k| !k.trim().is_empty()).unwrap_or(false)
            {
                let pem = profile.private_key_pem.as_deref().ok_or_else(|| {
                    PezoError::Tool("SSH profile configured for private_key but key is missing".into())
                })?;
                let key_pair = russh_keys::decode_secret_key(pem, profile.key_passphrase.as_deref())
                    .map_err(|e| PezoError::Tool(format!("Invalid SSH private key: {e}")))?;
                let key_with_alg = russh_keys::key::PrivateKeyWithHashAlg::new(Arc::new(key_pair), None)
                    .map_err(|e| PezoError::Tool(format!("Invalid SSH key hash alg: {e}")))?;
                session
                    .authenticate_publickey(&profile.username, key_with_alg)
                    .await
                    .map_err(|e| PezoError::Tool(format!("SSH public-key auth error: {e}")))?
            } else {
                let pass = profile.password.as_deref().unwrap_or("");
                session
                    .authenticate_password(&profile.username, pass)
                    .await
                    .map_err(|e| PezoError::Tool(format!("SSH password auth error: {e}")))?
            };

            if !authed {
                return Err(PezoError::Tool(format!(
                    "SSH authentication rejected for {}@{}",
                    profile.username, profile.host
                )));
            }

            let mut channel = session
                .channel_open_session()
                .await
                .map_err(|e| PezoError::Tool(format!("SSH open session failed: {e}")))?;
            channel
                .exec(true, cmd)
                .await
                .map_err(|e| PezoError::Tool(format!("SSH exec failed: {e}")))?;

            let mut stdout_buf = Vec::new();
            let mut stderr_buf = Vec::new();
            let mut exit_code: i32 = 0;

            while let Some(msg) = channel.wait().await {
                match msg {
                    ChannelMsg::Data { ref data } => stdout_buf.extend_from_slice(data),
                    ChannelMsg::ExtendedData { ref data, ext } => {
                        if ext == 1 {
                            stderr_buf.extend_from_slice(data);
                        }
                    }
                    ChannelMsg::ExitStatus { exit_status } => {
                        exit_code = exit_status as i32;
                    }
                    ChannelMsg::Eof | ChannelMsg::Close => break,
                    _ => {}
                }
            }

            let _ = session
                .disconnect(russh::Disconnect::ByApplication, "", "English")
                .await;

            Ok::<SshExecResult, PezoError>(SshExecResult {
                server_id: profile.id.clone(),
                host: format!("{}:{}", profile.host, profile.port),
                command: cmd.to_string(),
                exit_code,
                stdout: String::from_utf8_lossy(&stdout_buf).to_string(),
                stderr: String::from_utf8_lossy(&stderr_buf).to_string(),
                duration_ms: started.elapsed().as_millis() as u64,
            })
        };

        tokio::time::timeout(timeout, exec_future)
            .await
            .map_err(|_| PezoError::Tool(format!("SSH command timed out after {}s", timeout.as_secs())))?
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use russh::server::{self, Auth, Msg, Session};
    use russh::{Channel, ChannelId, CryptoVec};
    use std::net::SocketAddr;
    use tempfile::tempdir;

    #[derive(Clone)]
    struct MockSshServer;

    impl server::Server for MockSshServer {
        type Handler = MockSshHandler;
        fn new_client(&mut self, _: Option<SocketAddr>) -> Self::Handler {
            MockSshHandler
        }
    }

    struct MockSshHandler;

    #[async_trait]
    impl server::Handler for MockSshHandler {
        type Error = russh::Error;

        async fn auth_password(
            &mut self,
            user: &str,
            password: &str,
        ) -> std::result::Result<Auth, Self::Error> {
            if user == "pezo" && password == "secret-pass" {
                Ok(Auth::Accept)
            } else {
                Ok(Auth::Reject { proceed_with_methods: None })
            }
        }

        async fn channel_open_session(
            &mut self,
            _channel: Channel<Msg>,
            _session: &mut Session,
        ) -> std::result::Result<bool, Self::Error> {
            Ok(true)
        }

        async fn exec_request(
            &mut self,
            channel: ChannelId,
            data: &[u8],
            session: &mut Session,
        ) -> std::result::Result<(), Self::Error> {
            let cmd = String::from_utf8_lossy(data).to_string();
            let out = format!("SSH_OK:{cmd}\n");
            let _ = session.data(channel, CryptoVec::from_slice(out.as_bytes()));
            let _ = session.extended_data(channel, 1, CryptoVec::from_slice(b"warn:none\n"));
            let _ = session.exit_status_request(channel, 0);
            let _ = session.eof(channel);
            let _ = session.close(channel);
            Ok(())
        }
    }

    #[tokio::test]
    async fn ssh_connects_authenticates_runs_command_and_safety_gate_blocks_destructive() {
        let key = russh_keys::PrivateKey::random(
            &mut russh_keys::ssh_key::rand_core::OsRng,
            russh_keys::Algorithm::Ed25519,
        )
        .unwrap();
        let config = Arc::new(server::Config {
            keys: vec![key],
            auth_rejection_time: Duration::from_millis(50),
            ..Default::default()
        });
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();

        let server_task = tokio::spawn(async move {
            let mut srv = MockSshServer;
            if let Ok((stream, addr)) = listener.accept().await {
                let handler = server::Server::new_client(&mut srv, Some(addr));
                let _ = server::run_stream(config, stream, handler).await;
            }
        });

        let dir = tempdir().unwrap();
        let mgr = SshManager::new(dir.path());
        let saved = mgr
            .upsert_profile(SshServerProfile {
                id: "local-test".into(),
                name: "Test SSH".into(),
                host: "127.0.0.1".into(),
                port,
                username: "pezo".into(),
                auth_kind: "password".into(),
                password: Some("secret-pass".into()),
                private_key_pem: None,
                key_passphrase: None,
            })
            .unwrap();
        assert!(saved.has_password);

        let gate = SafetyGate::default();
        let res = mgr
            .exec_on_saved("local-test", "uname -a", 15, &gate)
            .await
            .unwrap();
        assert_eq!(res.exit_code, 0);
        assert!(res.stdout.contains("SSH_OK:uname -a"));
        assert!(res.stderr.contains("warn:none"));

        // Safety Gate must block destructive remote command before even dialing
        let blocked = mgr.exec_on_saved("local-test", "rm -rf /", 15, &gate).await;
        assert!(blocked.is_err());
        assert!(blocked.unwrap_err().to_string().contains("Safety Gate"));

        server_task.abort();
    }
}
