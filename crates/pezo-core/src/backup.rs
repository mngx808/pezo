use std::collections::HashMap;
use std::io::{Read, Write};
use std::path::Path;

use chrono::Utc;
use flate2::read::DeflateDecoder;
use flate2::write::DeflateEncoder;
use flate2::Compression;
use serde::{Deserialize, Serialize};

use crate::app_control::{AppControlManager, ModelRegistryConfig, UiConfig};
use crate::brain::Brain;
use crate::error::{PezoError, Result};
use crate::secrets::sha256_hex;
use crate::state::{PortableState, StateStore};

const MAX_UNCOMPRESSED_ZIP_BYTES: usize = 64 * 1024 * 1024;
const LOCAL_FILE_HEADER_SIG: u32 = 0x0403_4b50;
const CENTRAL_DIR_HEADER_SIG: u32 = 0x0201_4b50;
const END_OF_CENTRAL_DIR_SIG: u32 = 0x0605_4b50;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackupManifest {
    pub schema_version: u32,
    pub app_version: String,
    pub created_at: String,
    pub brain_sha256: String,
    pub includes_secrets: bool,
    pub files: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NonSecretSettingsExport {
    pub model_registry: ModelRegistryConfig,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct BackupRestoreReport {
    pub restored_brain: bool,
    pub restored_ui_config: bool,
    pub restored_state: bool,
    pub restored_settings: bool,
    pub nodes_count: i64,
    pub sessions_count: usize,
    pub skills_count: usize,
}

/// Pure-Rust PKZIP writer using DEFLATE (method 8, pure-Rust `miniz_oxide`) + CRC-32.
pub fn build_zip_archive(entries: &[(&str, &[u8])]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    let mut central_dir = Vec::new();

    for (name, data) in entries {
        validate_zip_entry_name(name)?;
        let name_bytes = name.as_bytes();
        let crc = crc32fast::hash(data);
        let uncompressed_len = data.len() as u32;

        let mut encoder = DeflateEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(data)?;
        let compressed = encoder.finish()?;
        let compressed_len = compressed.len() as u32;

        let local_offset = out.len() as u32;

        // Local file header
        out.extend_from_slice(&LOCAL_FILE_HEADER_SIG.to_le_bytes());
        out.extend_from_slice(&20u16.to_le_bytes()); // version needed
        out.extend_from_slice(&0x0800u16.to_le_bytes()); // UTF-8 flag
        out.extend_from_slice(&8u16.to_le_bytes()); // method: deflate
        out.extend_from_slice(&0u16.to_le_bytes()); // mod time
        out.extend_from_slice(&0u16.to_le_bytes()); // mod date
        out.extend_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&compressed_len.to_le_bytes());
        out.extend_from_slice(&uncompressed_len.to_le_bytes());
        out.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes()); // extra len
        out.extend_from_slice(name_bytes);
        out.extend_from_slice(&compressed);

        // Central directory header
        central_dir.extend_from_slice(&CENTRAL_DIR_HEADER_SIG.to_le_bytes());
        central_dir.extend_from_slice(&20u16.to_le_bytes()); // version made by
        central_dir.extend_from_slice(&20u16.to_le_bytes()); // version needed
        central_dir.extend_from_slice(&0x0800u16.to_le_bytes()); // UTF-8 flag
        central_dir.extend_from_slice(&8u16.to_le_bytes()); // method: deflate
        central_dir.extend_from_slice(&0u16.to_le_bytes()); // mod time
        central_dir.extend_from_slice(&0u16.to_le_bytes()); // mod date
        central_dir.extend_from_slice(&crc.to_le_bytes());
        central_dir.extend_from_slice(&compressed_len.to_le_bytes());
        central_dir.extend_from_slice(&uncompressed_len.to_le_bytes());
        central_dir.extend_from_slice(&(name_bytes.len() as u16).to_le_bytes());
        central_dir.extend_from_slice(&0u16.to_le_bytes()); // extra len
        central_dir.extend_from_slice(&0u16.to_le_bytes()); // comment len
        central_dir.extend_from_slice(&0u16.to_le_bytes()); // disk start
        central_dir.extend_from_slice(&0u16.to_le_bytes()); // internal attrs
        central_dir.extend_from_slice(&0u32.to_le_bytes()); // external attrs
        central_dir.extend_from_slice(&local_offset.to_le_bytes());
        central_dir.extend_from_slice(name_bytes);
    }

    let cd_offset = out.len() as u32;
    let cd_size = central_dir.len() as u32;
    let count = entries.len() as u16;

    out.extend_from_slice(&central_dir);
    out.extend_from_slice(&END_OF_CENTRAL_DIR_SIG.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes()); // disk number
    out.extend_from_slice(&0u16.to_le_bytes()); // cd disk
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&cd_size.to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes()); // comment len

    Ok(out)
}

/// Pure-Rust PKZIP reader supporting DEFLATE (8) and STORED (0) entries with Zip-Slip & size guards.
pub fn read_zip_archive(zip_bytes: &[u8]) -> Result<HashMap<String, Vec<u8>>> {
    if zip_bytes.len() < 22 {
        return Err(PezoError::Config("invalid zip archive (too short)".into()));
    }

    let eocd_search_start = zip_bytes.len().saturating_sub(65_557);
    let mut eocd_pos = None;
    for i in (eocd_search_start..=zip_bytes.len() - 22).rev() {
        if read_u32_le(zip_bytes, i) == Some(END_OF_CENTRAL_DIR_SIG) {
            eocd_pos = Some(i);
            break;
        }
    }
    let eocd = eocd_pos.ok_or_else(|| PezoError::Config("invalid zip archive (missing EOCD)".into()))?;
    let entry_count = read_u16_le(zip_bytes, eocd + 10).unwrap_or(0) as usize;
    let cd_offset = read_u32_le(zip_bytes, eocd + 16).unwrap_or(0) as usize;

    let mut pos = cd_offset;
    let mut out = HashMap::new();
    let mut total_uncompressed = 0usize;

    for _ in 0..entry_count {
        if read_u32_le(zip_bytes, pos) != Some(CENTRAL_DIR_HEADER_SIG) {
            return Err(PezoError::Config("corrupted zip central directory".into()));
        }
        let method = read_u16_le(zip_bytes, pos + 10).unwrap_or(0);
        let expected_crc = read_u32_le(zip_bytes, pos + 16).unwrap_or(0);
        let comp_size = read_u32_le(zip_bytes, pos + 20).unwrap_or(0) as usize;
        let name_len = read_u16_le(zip_bytes, pos + 28).unwrap_or(0) as usize;
        let extra_len = read_u16_le(zip_bytes, pos + 30).unwrap_or(0) as usize;
        let comment_len = read_u16_le(zip_bytes, pos + 32).unwrap_or(0) as usize;
        let local_offset = read_u32_le(zip_bytes, pos + 42).unwrap_or(0) as usize;

        let name_start = pos + 46;
        let name_end = name_start + name_len;
        if name_end > zip_bytes.len() {
            return Err(PezoError::Config("truncated zip entry name".into()));
        }
        let name = std::str::from_utf8(&zip_bytes[name_start..name_end])
            .map_err(|_| PezoError::Config("non-UTF8 zip entry name".into()))?
            .to_string();
        validate_zip_entry_name(&name)?;
        pos = name_end + extra_len + comment_len;

        if read_u32_le(zip_bytes, local_offset) != Some(LOCAL_FILE_HEADER_SIG) {
            return Err(PezoError::Config("corrupted zip local file header".into()));
        }
        let l_name_len = read_u16_le(zip_bytes, local_offset + 26).unwrap_or(0) as usize;
        let l_extra_len = read_u16_le(zip_bytes, local_offset + 28).unwrap_or(0) as usize;
        let data_start = local_offset + 30 + l_name_len + l_extra_len;
        let data_end = data_start
            .checked_add(comp_size)
            .ok_or_else(|| PezoError::Config("zip entry size overflow".into()))?;
        if data_end > zip_bytes.len() {
            return Err(PezoError::Config("truncated zip entry payload".into()));
        }
        let raw_payload = &zip_bytes[data_start..data_end];

        let decoded = match method {
            0 => raw_payload.to_vec(),
            8 => {
                let mut buf = Vec::new();
                let limit = (MAX_UNCOMPRESSED_ZIP_BYTES.saturating_sub(total_uncompressed) + 1) as u64;
                DeflateDecoder::new(raw_payload)
                    .take(limit)
                    .read_to_end(&mut buf)?;
                buf
            }
            other => {
                return Err(PezoError::Config(format!(
                    "unsupported zip compression method {other}"
                )));
            }
        };

        total_uncompressed = total_uncompressed.saturating_add(decoded.len());
        if total_uncompressed > MAX_UNCOMPRESSED_ZIP_BYTES {
            return Err(PezoError::Config("zip archive exceeds 64 MB safety limit".into()));
        }
        if expected_crc != 0 && crc32fast::hash(&decoded) != expected_crc {
            return Err(PezoError::Config(format!("CRC mismatch in zip entry '{name}'")));
        }

        if !name.ends_with('/') {
            out.insert(name, decoded);
        }
    }

    Ok(out)
}

fn validate_zip_entry_name(name: &str) -> Result<()> {
    if name.is_empty()
        || name.starts_with('/')
        || name.contains('\\')
        || name.contains('\0')
        || name.split('/').any(|seg| seg == "..")
    {
        return Err(PezoError::SafetyRejected(format!(
            "unsafe zip entry path rejected: '{name}'"
        )));
    }
    Ok(())
}

fn read_u16_le(bytes: &[u8], offset: usize) -> Option<u16> {
    let slice = bytes.get(offset..offset + 2)?;
    Some(u16::from_le_bytes([slice[0], slice[1]]))
}

fn read_u32_le(bytes: &[u8], offset: usize) -> Option<u32> {
    let slice = bytes.get(offset..offset + 4)?;
    Some(u32::from_le_bytes([slice[0], slice[1], slice[2], slice[3]]))
}

/// Exports `pezo_brain.db`, skills, `ui_config.json`, `state.json`, and non-secret settings
/// into a local `.zip` archive with ZERO plaintext API keys, tokens, or SSH credentials.
pub fn export_backup_zip(
    brain: &Brain,
    db_path: &Path,
    state_store: &StateStore,
    app_control: &AppControlManager,
) -> Result<(Vec<u8>, BackupManifest)> {
    brain.checkpoint_wal()?;
    let db_bytes = if db_path.is_file() {
        std::fs::read(db_path)?
    } else {
        brain.export_sqlite_bytes()?
    };
    let brain_sha = sha256_hex(&db_bytes);

    let skills_json = serde_json::to_vec_pretty(&brain.list_skills()?)?;
    let ui_json = serde_json::to_vec_pretty(&app_control.ui_config())?;
    let state_json = serde_json::to_vec_pretty(&state_store.load()?)?;

    // Explicitly strip every custom provider API key before writing settings_non_secret.json.
    let mut sanitized_registry = app_control.model_registry();
    for cp in &mut sanitized_registry.custom_providers {
        cp.api_key.clear();
    }
    let settings_json = serde_json::to_vec_pretty(&NonSecretSettingsExport {
        model_registry: sanitized_registry,
    })?;

    let files = vec![
        "manifest.json".into(),
        "pezo_brain.db".into(),
        "skills_export.json".into(),
        "ui_config.json".into(),
        "state.json".into(),
        "settings_non_secret.json".into(),
    ];
    let manifest = BackupManifest {
        schema_version: 2,
        app_version: env!("CARGO_PKG_VERSION").into(),
        created_at: Utc::now().to_rfc3339(),
        brain_sha256: brain_sha,
        includes_secrets: false,
        files,
    };
    let manifest_json = serde_json::to_vec_pretty(&manifest)?;

    let zip_bytes = build_zip_archive(&[
        ("manifest.json", &manifest_json),
        ("pezo_brain.db", &db_bytes),
        ("skills_export.json", &skills_json),
        ("ui_config.json", &ui_json),
        ("state.json", &state_json),
        ("settings_non_secret.json", &settings_json),
    ])?;

    Ok((zip_bytes, manifest))
}

/// Validates and atomically restores a Pezo `.zip` backup into live state without restarting.
pub fn restore_backup_zip(
    zip_bytes: &[u8],
    brain: &Brain,
    state_store: &StateStore,
    app_control: &AppControlManager,
) -> Result<BackupRestoreReport> {
    let entries = read_zip_archive(zip_bytes)?;
    let manifest: Option<BackupManifest> = entries
        .get("manifest.json")
        .map(|b| serde_json::from_slice(b))
        .transpose()?;

    let restored_brain: bool;
    let mut restored_ui_config = false;
    let mut restored_state = false;
    let mut restored_settings = false;

    if let Some(db_bytes) = entries.get("pezo_brain.db") {
        if let Some(ref m) = manifest {
            if !m.brain_sha256.trim().is_empty() {
                let actual = sha256_hex(db_bytes);
                if actual != m.brain_sha256.trim().to_lowercase() {
                    return Err(PezoError::Config(format!(
                        "backup brain SHA-256 mismatch (expected {}, got {actual})",
                        m.brain_sha256
                    )));
                }
            }
        }
        brain.restore_from_sqlite_bytes(db_bytes)?;
        restored_brain = true;
    } else {
        return Err(PezoError::Config(
            "backup zip missing required 'pezo_brain.db' entry".into(),
        ));
    }

    if let Some(ui_bytes) = entries.get("ui_config.json") {
        let cfg: UiConfig = serde_json::from_slice(ui_bytes)?;
        app_control.replace_ui_config(cfg)?;
        restored_ui_config = true;
    }

    if let Some(state_bytes) = entries.get("state.json") {
        let portable: PortableState = serde_json::from_slice(state_bytes)?;
        state_store.save(&portable)?;
        restored_state = true;
    }

    if let Some(settings_bytes) = entries.get("settings_non_secret.json") {
        let parsed: NonSecretSettingsExport = serde_json::from_slice(settings_bytes)?;
        app_control.replace_model_registry_non_secret(parsed.model_registry)?;
        restored_settings = true;
    }

    let stats = brain.stats()?;
    let sessions_count = brain.list_sessions(false, None, 200)?.len()
        + brain.list_sessions(true, None, 200)?.len();
    let skills_count = brain.list_skills()?.len();

    Ok(BackupRestoreReport {
        restored_brain,
        restored_ui_config,
        restored_state,
        restored_settings,
        nodes_count: stats.nodes,
        sessions_count,
        skills_count,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::app_control::{CustomProviderConfig, UiConfigPatch};
    use crate::brain::NewNode;
    use tempfile::tempdir;

    #[test]
    fn zip_rejects_path_traversal_and_corrupt_data() {
        assert!(validate_zip_entry_name("../etc/passwd").is_err());
        assert!(validate_zip_entry_name("/abs/path").is_err());
        assert!(validate_zip_entry_name("a\\b.txt").is_err());
        assert!(read_zip_archive(b"not a zip").is_err());
    }

    #[test]
    fn backup_export_restore_round_trip_excludes_all_api_keys() {
        let dir1 = tempdir().unwrap();
        let db1 = dir1.path().join("pezo_brain.db");
        let brain1 = Brain::open(&db1).unwrap();
        let state1 = StateStore::new(dir1.path().join("state.json"));
        let ctrl1 = AppControlManager::new(dir1.path());

        let secret_gemini = "AIzaSySUPER_SECRET_BACKUP_TEST_9999";
        let secret_custom = "sk-custom-super-secret-token-8888";
        let secret_gh = "ghp_SUPER_SECRET_GITHUB_7777";
        std::env::set_var("GEMINI_API_KEY", secret_gemini);
        std::env::set_var("GITHUB_TOKEN", secret_gh);

        ctrl1
            .manage_models(
                "add_custom_provider",
                &[],
                None,
                Some(CustomProviderConfig {
                    id: "zen".into(),
                    label: "OpenCode Zen".into(),
                    base_url: "https://opencode.ai/zen/v1".into(),
                    api_key: secret_custom.into(),
                    model_ids: vec!["claude-sonnet-4".into()],
                    enabled: true,
                }),
            )
            .unwrap();
        ctrl1
            .update_ui_config(UiConfigPatch {
                theme_preset: Some("sky".into()),
                accent_color: Some("#0284C7".into()),
                ..Default::default()
            })
            .unwrap();

        let sess = brain1.create_session("نسخة احتياطية كاملة", "plan").unwrap();
        brain1
            .append_chat_message(&sess.id, "user", "مرحباً بيزو", None, None, &[], &[])
            .unwrap();
        brain1
            .add_node(NewNode {
                kind: "fact".into(),
                title: "Backup Node".into(),
                content: "Must survive restore".into(),
                tags: vec!["backup".into()],
                importance: 1.5,
            })
            .unwrap();
        brain1
            .upsert_skill(
                Some("custom-backup-skill"),
                "مهارة اختبار",
                "desc",
                "instr",
                "custom",
                true,
            )
            .unwrap();

        let (zip_bytes, manifest) = export_backup_zip(&brain1, &db1, &state1, &ctrl1).unwrap();
        std::env::remove_var("GEMINI_API_KEY");
        std::env::remove_var("GITHUB_TOKEN");

        assert!(!manifest.includes_secrets);
        let zip_latin = String::from_utf8_lossy(&zip_bytes);
        assert!(!zip_latin.contains(secret_gemini));
        assert!(!zip_latin.contains(secret_custom));
        assert!(!zip_latin.contains(secret_gh));

        // Double-check every decompressed entry contains ZERO secrets
        let entries = read_zip_archive(&zip_bytes).unwrap();
        assert!(!entries.contains_key(".env"));
        assert!(!entries.contains_key("ssh_servers.json"));
        for (name, bytes) in &entries {
            let txt = String::from_utf8_lossy(bytes);
            assert!(!txt.contains(secret_gemini), "leaked GEMINI key in {name}");
            assert!(!txt.contains(secret_custom), "leaked custom key in {name}");
            assert!(!txt.contains(secret_gh), "leaked GitHub token in {name}");
        }

        // Restore into a fresh runtime directory (keeping a local key to ensure it isn't wiped)
        let dir2 = tempdir().unwrap();
        let db2 = dir2.path().join("pezo_brain.db");
        let brain2 = Brain::open(&db2).unwrap();
        let state2 = StateStore::new(dir2.path().join("state.json"));
        let ctrl2 = AppControlManager::new(dir2.path());
        ctrl2
            .manage_models(
                "add_custom_provider",
                &[],
                None,
                Some(CustomProviderConfig {
                    id: "zen".into(),
                    label: "OpenCode Zen".into(),
                    base_url: "https://opencode.ai/zen/v1".into(),
                    api_key: "local-existing-key".into(),
                    model_ids: vec![],
                    enabled: true,
                }),
            )
            .unwrap();

        let report = restore_backup_zip(&zip_bytes, &brain2, &state2, &ctrl2).unwrap();
        assert!(report.restored_brain);
        assert!(report.restored_ui_config);
        assert!(report.restored_state);
        assert!(report.restored_settings);
        assert_eq!(ctrl2.ui_config().theme_preset, "sky");
        assert_eq!(report.sessions_count, 1);
        assert!(brain2.list_nodes(None, 20).unwrap().iter().any(|n| n.title == "Backup Node"));
        assert!(brain2.list_skills().unwrap().iter().any(|s| s.id == "custom-backup-skill"));
        // Existing local custom provider API key preserved on non-secret restore
        assert_eq!(
            ctrl2.model_registry().custom_providers[0].api_key,
            "local-existing-key"
        );
    }
}
