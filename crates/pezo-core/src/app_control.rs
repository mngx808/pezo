use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::sync::RwLock;

use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use crate::error::{PezoError, Result};
use crate::llm::{ModelPreset, ProviderKind, PulseModelEntry};

/// User-added OpenAI-compatible custom provider (e.g., OpenRouter custom, OpenCode Zen, LiteLLM).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CustomProviderConfig {
    pub id: String,
    pub label: String,
    pub base_url: String,
    #[serde(default)]
    pub api_key: String,
    #[serde(default)]
    pub model_ids: Vec<String>,
    #[serde(default = "default_true")]
    pub enabled: bool,
}

fn default_true() -> bool {
    true
}

/// Persistent Layer-1 model visibility, pinning, ordering, and custom providers.
#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ModelRegistryConfig {
    #[serde(default)]
    pub hidden_models: Vec<String>,
    #[serde(default)]
    pub pinned_models: Vec<String>,
    #[serde(default)]
    pub disabled_providers: Vec<String>,
    #[serde(default)]
    pub model_order: Vec<String>,
    #[serde(default)]
    pub custom_providers: Vec<CustomProviderConfig>,
}

/// Reactive UI configuration synced immediately to Android without rebuilding the APK.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiConfig {
    #[serde(default = "default_theme")]
    pub theme_preset: String,
    #[serde(default = "default_accent")]
    pub accent_color: String,
    #[serde(default = "default_primary")]
    pub primary_color: String,
    #[serde(default = "default_surface")]
    pub surface_color: String,
    #[serde(default = "default_bg")]
    pub bg_color: String,
    #[serde(default = "default_one")]
    pub font_scale: f32,
    #[serde(default = "default_density")]
    pub density: String,
    #[serde(default = "default_bubble_style")]
    pub bubble_style: String,
    #[serde(default = "default_true")]
    pub show_mascot: bool,
    #[serde(default)]
    pub follow_system_theme: bool,
    #[serde(default = "default_true")]
    pub show_mode_bar: bool,
    #[serde(default = "default_true")]
    pub show_mcp_strip: bool,
    #[serde(default = "default_true")]
    pub show_thinking_cards: bool,
    #[serde(default)]
    pub hidden_tabs: Vec<String>,
    #[serde(default = "default_voice")]
    pub default_voice: String,
    #[serde(default = "default_one")]
    pub speech_rate: f32,
    #[serde(default = "default_stm_threshold")]
    pub stm_capacity_threshold: usize,
    #[serde(default = "default_language")]
    pub language: String,
    #[serde(default)]
    pub revision: u64,
}

fn default_theme() -> String {
    "paper".into()
}
fn default_accent() -> String {
    "#0D9488".into()
}
fn default_primary() -> String {
    "#4F46E5".into()
}
fn default_surface() -> String {
    "#F6F8FB".into()
}
fn default_bg() -> String {
    "#FFFFFF".into()
}
fn default_density() -> String {
    "comfortable".into()
}
fn default_bubble_style() -> String {
    "rounded".into()
}
fn default_voice() -> String {
    "ar-EG-SalmaNeural".into()
}
fn default_one() -> f32 {
    1.0
}
fn default_stm_threshold() -> usize {
    12
}
fn default_language() -> String {
    "ar".into()
}

impl Default for UiConfig {
    fn default() -> Self {
        Self {
            theme_preset: default_theme(),
            accent_color: default_accent(),
            primary_color: default_primary(),
            surface_color: default_surface(),
            bg_color: default_bg(),
            font_scale: 1.0,
            density: default_density(),
            bubble_style: default_bubble_style(),
            show_mascot: true,
            follow_system_theme: false,
            show_mode_bar: true,
            show_mcp_strip: true,
            show_thinking_cards: true,
            hidden_tabs: Vec::new(),
            default_voice: default_voice(),
            speech_rate: 1.0,
            stm_capacity_threshold: default_stm_threshold(),
            language: default_language(),
            revision: 1,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct UiConfigPatch {
    pub theme_preset: Option<String>,
    pub accent_color: Option<String>,
    pub primary_color: Option<String>,
    pub surface_color: Option<String>,
    pub bg_color: Option<String>,
    pub font_scale: Option<f32>,
    pub density: Option<String>,
    pub bubble_style: Option<String>,
    pub show_mascot: Option<bool>,
    pub follow_system_theme: Option<bool>,
    pub show_mode_bar: Option<bool>,
    pub show_mcp_strip: Option<bool>,
    pub show_thinking_cards: Option<bool>,
    pub hidden_tabs: Option<Vec<String>>,
    pub default_voice: Option<String>,
    pub speech_rate: Option<f32>,
    pub stm_capacity_threshold: Option<usize>,
    pub language: Option<String>,
    #[serde(default)]
    pub reset: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiNavigationAction {
    pub target: String,
    #[serde(default)]
    pub tab: Option<String>,
    #[serde(default)]
    pub toggle_setting: Option<String>,
    #[serde(default)]
    pub value: Option<Value>,
    #[serde(default)]
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AppGuideEntry {
    pub id: String,
    pub title_ar: String,
    pub title_en: String,
    pub screen: String,
    pub location: String,
    pub how_to: String,
    pub keywords: Vec<String>,
}

/// Layer-1 instant in-app control manager: model visibility/custom providers,
/// live reactive `ui_config.json`, structured App Guide, and UI navigation actions.
pub struct AppControlManager {
    models_path: PathBuf,
    ui_path: PathBuf,
    models: RwLock<ModelRegistryConfig>,
    ui: RwLock<UiConfig>,
    pending_actions: RwLock<Vec<UiNavigationAction>>,
}

impl AppControlManager {
    pub fn new(workspace_dir: &Path) -> Self {
        let meta_dir = workspace_dir.join(".pezo");
        let models_path = meta_dir.join("model_registry.json");
        let ui_path = meta_dir.join("ui_config.json");

        let models = load_json::<ModelRegistryConfig>(&models_path).unwrap_or_default();
        let ui = load_json::<UiConfig>(&ui_path).unwrap_or_default();

        Self {
            models_path,
            ui_path,
            models: RwLock::new(models),
            ui: RwLock::new(ui),
            pending_actions: RwLock::new(Vec::new()),
        }
    }

    pub fn model_registry(&self) -> ModelRegistryConfig {
        self.models.read().map(|g| g.clone()).unwrap_or_default()
    }

    pub fn ui_config(&self) -> UiConfig {
        self.ui.read().map(|g| g.clone()).unwrap_or_default()
    }

    pub fn stm_capacity_threshold(&self) -> usize {
        self.ui_config().stm_capacity_threshold.clamp(10, 15)
    }

    pub fn queue_navigation(&self, action: UiNavigationAction) -> Value {
        if let Ok(mut q) = self.pending_actions.write() {
            q.push(action.clone());
            if q.len() > 20 {
                let start = q.len() - 20;
                *q = q.split_off(start);
            }
        }
        serde_json::to_value(action).unwrap_or_default()
    }

    pub fn drain_pending_actions(&self) -> Vec<UiNavigationAction> {
        if let Ok(mut q) = self.pending_actions.write() {
            std::mem::take(&mut *q)
        } else {
            Vec::new()
        }
    }

    /// Instant Layer-1 model list & custom provider management.
    pub fn manage_models(
        &self,
        action: &str,
        model_ids: &[String],
        provider: Option<&str>,
        custom_provider: Option<CustomProviderConfig>,
    ) -> Result<Value> {
        let mut reg = self
            .models
            .write()
            .map_err(|_| PezoError::Tool("model registry lock poisoned".into()))?;
        let act = action.trim().to_lowercase();

        match act.as_str() {
            "list" | "status" => {
                return Ok(serde_json::to_value(&*reg).unwrap_or_default());
            }
            "hide" | "remove" | "delete" | "disable_model" => {
                for id in model_ids {
                    let clean = id.trim();
                    if !clean.is_empty()
                        && !reg.hidden_models.iter().any(|m| m.eq_ignore_ascii_case(clean))
                    {
                        reg.hidden_models.push(clean.to_string());
                    }
                    reg.pinned_models.retain(|m| !m.eq_ignore_ascii_case(clean));
                }
            }
            "unhide" | "show" | "restore" => {
                for id in model_ids {
                    let clean = id.trim();
                    reg.hidden_models.retain(|m| !m.eq_ignore_ascii_case(clean));
                }
            }
            "pin" => {
                for id in model_ids {
                    let clean = id.trim();
                    if !clean.is_empty()
                        && !reg.pinned_models.iter().any(|m| m.eq_ignore_ascii_case(clean))
                    {
                        reg.pinned_models.push(clean.to_string());
                    }
                    reg.hidden_models.retain(|m| !m.eq_ignore_ascii_case(clean));
                }
            }
            "unpin" => {
                for id in model_ids {
                    let clean = id.trim();
                    reg.pinned_models.retain(|m| !m.eq_ignore_ascii_case(clean));
                }
            }
            "reorder" => {
                reg.model_order = model_ids
                    .iter()
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
                    .collect();
            }
            "disable_provider" => {
                if let Some(p) = provider.map(str::trim).filter(|s| !s.is_empty()) {
                    let norm = p.to_lowercase();
                    if !reg.disabled_providers.contains(&norm) {
                        reg.disabled_providers.push(norm);
                    }
                }
            }
            "enable_provider" => {
                if let Some(p) = provider.map(str::trim).filter(|s| !s.is_empty()) {
                    let norm = p.to_lowercase();
                    reg.disabled_providers.retain(|d| d != &norm);
                }
            }
            "add_custom_provider" | "upsert_custom_provider" => {
                let mut cp = custom_provider.ok_or_else(|| {
                    PezoError::Tool("custom_provider object required for add_custom_provider".into())
                })?;
                cp.id = cp.id.trim().to_lowercase();
                if cp.id.is_empty() || cp.base_url.trim().is_empty() {
                    return Err(PezoError::Tool(
                        "custom_provider requires non-empty id and base_url".into(),
                    ));
                }
                cp.base_url = cp.base_url.trim().trim_end_matches('/').to_string();
                if let Some(existing) = reg.custom_providers.iter_mut().find(|p| p.id == cp.id) {
                    *existing = cp;
                } else {
                    reg.custom_providers.push(cp);
                }
            }
            "remove_custom_provider" => {
                let target = provider
                    .or_else(|| custom_provider.as_ref().map(|c| c.id.as_str()))
                    .map(str::trim)
                    .unwrap_or("");
                reg.custom_providers
                    .retain(|p| !p.id.eq_ignore_ascii_case(target));
            }
            "reset" => {
                *reg = ModelRegistryConfig::default();
            }
            other => {
                return Err(PezoError::Tool(format!(
                    "Unsupported manage_models action '{other}'. Use: list, hide, unhide, pin, unpin, reorder, disable_provider, enable_provider, add_custom_provider, remove_custom_provider, reset"
                )));
            }
        }

        save_json(&self.models_path, &*reg)?;
        Ok(json!({
            "updated": true,
            "action": act,
            "registry": &*reg,
        }))
    }

    /// Applies hidden/disabled filters, custom providers, pinning, and custom ordering to `/models`.
    pub fn apply_to_presets(&self, presets: Vec<ModelPreset>) -> Vec<ModelPreset> {
        let reg = self.model_registry();
        let hidden: HashSet<String> = reg
            .hidden_models
            .iter()
            .map(|s| s.to_lowercase())
            .collect();
        let disabled: HashSet<String> = reg
            .disabled_providers
            .iter()
            .map(|s| s.to_lowercase())
            .collect();

        let mut out: Vec<ModelPreset> = presets
            .into_iter()
            .filter(|p| {
                let pid = p.id.to_lowercase();
                let prov = p.provider.to_string().to_lowercase();
                !hidden.contains(&pid) && !disabled.contains(&prov)
            })
            .collect();

        for cp in &reg.custom_providers {
            if !cp.enabled || disabled.contains(&cp.id.to_lowercase()) {
                continue;
            }
            for mid in &cp.model_ids {
                if hidden.contains(&mid.to_lowercase()) {
                    continue;
                }
                if !out.iter().any(|p| p.id.eq_ignore_ascii_case(mid)) {
                    out.push(ModelPreset {
                        id: mid.clone(),
                        label: format!("{} ({})", mid.rsplit('/').next().unwrap_or(mid), cp.label),
                        provider: ProviderKind::Custom,
                        supports_thinking: true,
                        badge: cp.label.clone(),
                    });
                }
            }
        }

        let pin_pos: HashMap<String, usize> = reg
            .pinned_models
            .iter()
            .enumerate()
            .map(|(i, s)| (s.to_lowercase(), i))
            .collect();
        let order_pos: HashMap<String, usize> = reg
            .model_order
            .iter()
            .enumerate()
            .map(|(i, s)| (s.to_lowercase(), i))
            .collect();

        out.sort_by_key(|p| {
            let k = p.id.to_lowercase();
            let pin_rank = pin_pos.get(&k).copied().unwrap_or(usize::MAX);
            let ord_rank = order_pos.get(&k).copied().unwrap_or(usize::MAX);
            (pin_rank, ord_rank)
        });
        out
    }

    /// Applies hidden/disabled filters, pinning, and ordering to `/models/pulse`.
    pub fn apply_to_pulse_models(&self, models: Vec<PulseModelEntry>) -> Vec<PulseModelEntry> {
        let reg = self.model_registry();
        let hidden: HashSet<String> = reg
            .hidden_models
            .iter()
            .map(|s| s.to_lowercase())
            .collect();
        let disabled: HashSet<String> = reg
            .disabled_providers
            .iter()
            .map(|s| s.to_lowercase())
            .collect();

        let mut out: Vec<PulseModelEntry> = models
            .into_iter()
            .filter(|m| {
                let id = m.id.to_lowercase();
                let prov = m.provider.to_string().to_lowercase();
                !hidden.contains(&id) && !disabled.contains(&prov)
            })
            .collect();

        let pin_pos: HashMap<String, usize> = reg
            .pinned_models
            .iter()
            .enumerate()
            .map(|(i, s)| (s.to_lowercase(), i))
            .collect();
        let order_pos: HashMap<String, usize> = reg
            .model_order
            .iter()
            .enumerate()
            .map(|(i, s)| (s.to_lowercase(), i))
            .collect();

        out.sort_by_key(|m| {
            let k = m.id.to_lowercase();
            let pin_rank = pin_pos.get(&k).copied().unwrap_or(usize::MAX);
            let ord_rank = order_pos.get(&k).copied().unwrap_or(usize::MAX);
            (pin_rank, ord_rank)
        });
        out
    }

    /// Instant Layer-1 live UI theme, font scale, layout density, and visibility update.
    pub fn update_ui_config(&self, patch: UiConfigPatch) -> Result<UiConfig> {
        let mut cfg = self
            .ui
            .write()
            .map_err(|_| PezoError::Tool("ui config lock poisoned".into()))?;

        if patch.reset {
            let next_rev = cfg.revision.saturating_add(1);
            *cfg = UiConfig {
                revision: next_rev,
                ..UiConfig::default()
            };
            save_json(&self.ui_path, &*cfg)?;
            return Ok(cfg.clone());
        }

        if let Some(theme) = patch.theme_preset.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
            let t = theme.to_lowercase();
            match t.as_str() {
                "auto" | "system" | "تلقائي" => {
                    cfg.follow_system_theme = true;
                    cfg.theme_preset = "paper".into();
                    cfg.bg_color = "#FFFFFF".into();
                    cfg.surface_color = "#F6F8FB".into();
                    cfg.primary_color = "#4F46E5".into();
                    cfg.accent_color = "#0D9488".into();
                }
                "paper" | "light" | "فاتح" | "أبيض" | "ابيض" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "paper".into();
                    cfg.bg_color = "#FFFFFF".into();
                    cfg.surface_color = "#F6F8FB".into();
                    cfg.primary_color = "#4F46E5".into();
                    cfg.accent_color = "#0D9488".into();
                }
                "ivory" | "كريمي" | "دافئ" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "ivory".into();
                    cfg.bg_color = "#FAF7F2".into();
                    cfg.surface_color = "#F3ECE1".into();
                    cfg.primary_color = "#B45309".into();
                    cfg.accent_color = "#0F766E".into();
                }
                "sky" | "سماوي" | "أزرق" | "ازرق" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "sky".into();
                    cfg.bg_color = "#F0F7FF".into();
                    cfg.surface_color = "#E3EFFD".into();
                    cfg.primary_color = "#2563EB".into();
                    cfg.accent_color = "#0284C7".into();
                }
                "obsidian" | "dark" | "داكن" | "ليلي" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "obsidian".into();
                    cfg.bg_color = "#090A0F".into();
                    cfg.surface_color = "#12141D".into();
                    cfg.primary_color = "#7C6AFF".into();
                    cfg.accent_color = "#2DD4BF".into();
                }
                "emerald" | "زمردي" | "أخضر" | "اخضر" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "emerald".into();
                    cfg.bg_color = "#06110E".into();
                    cfg.surface_color = "#0D1F1A".into();
                    cfg.primary_color = "#10B981".into();
                    cfg.accent_color = "#34D399".into();
                }
                "midnight" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "midnight".into();
                    cfg.bg_color = "#070B14".into();
                    cfg.surface_color = "#0F172A".into();
                    cfg.primary_color = "#3B82F6".into();
                    cfg.accent_color = "#38BDF8".into();
                }
                "amber" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "amber".into();
                    cfg.bg_color = "#120D08".into();
                    cfg.surface_color = "#1E160E".into();
                    cfg.primary_color = "#F59E0B".into();
                    cfg.accent_color = "#FBBF24".into();
                }
                "crimson" => {
                    cfg.follow_system_theme = false;
                    cfg.theme_preset = "crimson".into();
                    cfg.bg_color = "#13090D".into();
                    cfg.surface_color = "#1F1016".into();
                    cfg.primary_color = "#F43F5E".into();
                    cfg.accent_color = "#FB7185".into();
                }
                _ => {
                    cfg.theme_preset = default_theme();
                    cfg.bg_color = default_bg();
                    cfg.surface_color = default_surface();
                    cfg.primary_color = default_primary();
                    cfg.accent_color = default_accent();
                }
            }
        }
        if let Some(c) = patch.accent_color.filter(|s| s.starts_with('#')) {
            cfg.accent_color = c;
        }
        if let Some(c) = patch.primary_color.filter(|s| s.starts_with('#')) {
            cfg.primary_color = c;
        }
        if let Some(c) = patch.surface_color.filter(|s| s.starts_with('#')) {
            cfg.surface_color = c;
        }
        if let Some(c) = patch.bg_color.filter(|s| s.starts_with('#')) {
            cfg.bg_color = c;
        }
        if let Some(scale) = patch.font_scale {
            cfg.font_scale = scale.clamp(0.8, 1.4);
        }
        if let Some(d) = patch.density.as_deref() {
            cfg.density = if d.eq_ignore_ascii_case("compact") || d.contains("مضغوط") {
                "compact".into()
            } else {
                "comfortable".into()
            };
        }
        if let Some(bs) = patch.bubble_style.as_deref() {
            let b = bs.trim().to_lowercase();
            cfg.bubble_style = if b == "flat" || b.contains("مسطح") || b.contains("عصري") {
                "flat".into()
            } else if b == "bordered" || b == "card" || b.contains("بطاق") || b.contains("إطار") || b.contains("اطار") {
                "bordered".into()
            } else {
                "rounded".into()
            };
        }
        if let Some(v) = patch.show_mascot {
            cfg.show_mascot = v;
        }
        if let Some(v) = patch.follow_system_theme {
            cfg.follow_system_theme = v;
        }
        if let Some(v) = patch.show_mode_bar {
            cfg.show_mode_bar = v;
        }
        if let Some(v) = patch.show_mcp_strip {
            cfg.show_mcp_strip = v;
        }
        if let Some(v) = patch.show_thinking_cards {
            cfg.show_thinking_cards = v;
        }
        if let Some(tabs) = patch.hidden_tabs {
            cfg.hidden_tabs = tabs;
        }
        if let Some(voice) = patch.default_voice.filter(|s| !s.trim().is_empty()) {
            cfg.default_voice = voice.trim().to_string();
        }
        if let Some(rate) = patch.speech_rate {
            cfg.speech_rate = rate.clamp(0.6, 1.8);
        }
        if let Some(th) = patch.stm_capacity_threshold {
            cfg.stm_capacity_threshold = th.clamp(10, 15);
        }
        if let Some(lang) = patch.language.as_deref() {
            cfg.language = if lang.eq_ignore_ascii_case("en") {
                "en".into()
            } else {
                "ar".into()
            };
        }

        cfg.revision = cfg.revision.saturating_add(1);
        save_json(&self.ui_path, &*cfg)?;
        Ok(cfg.clone())
    }

    /// Replaces the live `ui_config.json` from a validated backup archive.
    pub fn replace_ui_config(&self, mut incoming: UiConfig) -> Result<UiConfig> {
        incoming.font_scale = incoming.font_scale.clamp(0.8, 1.4);
        incoming.speech_rate = incoming.speech_rate.clamp(0.6, 1.8);
        incoming.stm_capacity_threshold = incoming.stm_capacity_threshold.clamp(10, 15);
        let mut cfg = self
            .ui
            .write()
            .map_err(|_| PezoError::Tool("ui config lock poisoned".into()))?;
        incoming.revision = cfg.revision.max(incoming.revision).saturating_add(1);
        *cfg = incoming.clone();
        save_json(&self.ui_path, &*cfg)?;
        Ok(incoming)
    }

    /// Replaces the model registry from a non-secret backup while preserving any locally stored
    /// custom-provider API keys for matching provider IDs.
    pub fn replace_model_registry_non_secret(&self, mut incoming: ModelRegistryConfig) -> Result<()> {
        let mut reg = self
            .models
            .write()
            .map_err(|_| PezoError::Tool("model registry lock poisoned".into()))?;
        let existing_keys: HashMap<String, String> = reg
            .custom_providers
            .iter()
            .filter(|p| !p.api_key.trim().is_empty())
            .map(|p| (p.id.to_lowercase(), p.api_key.clone()))
            .collect();
        for cp in &mut incoming.custom_providers {
            if cp.api_key.trim().is_empty() {
                if let Some(local_key) = existing_keys.get(&cp.id.to_lowercase()) {
                    cp.api_key = local_key.clone();
                }
            } else {
                // Never overwrite local keys with unexpected values from a non-secret backup
                cp.api_key = existing_keys
                    .get(&cp.id.to_lowercase())
                    .cloned()
                    .unwrap_or_default();
            }
        }
        *reg = incoming;
        save_json(&self.models_path, &*reg)?;
        Ok(())
    }

    /// Built-in structured map of every screen, button, and setting inside Pezo.
    pub fn app_guide(&self, query: Option<&str>) -> Vec<AppGuideEntry> {
        let all = vec![
            AppGuideEntry {
                id: "modes".into(),
                title_ar: "شريط الأوضاع الأربعة (الدردشة / التعلم / التخطيط / المهام)".into(),
                title_en: "4-Mode Switcher Bar".into(),
                screen: "chat".into(),
                location: "فوق مربع الكتابة مباشرة (يمين لليسار: الدردشة ← التعلم ← التخطيط ← المهام)".into(),
                how_to: "اختر الدردشة للكلام السريع، التعلم لتعليم بيزو مهارات ودروس جديدة، التخطيط لعمل خطة بدون تعديل ملفات، والمهام للتنفيذ الكامل.".into(),
                keywords: vec!["وضع".into(), "mode".into(), "chat".into(), "learn".into(), "plan".into(), "tasks".into(), "الدردشة".into(), "التعلم".into(), "التخطيط".into(), "المهام".into()],
            },
            AppGuideEntry {
                id: "api_keys".into(),
                title_ar: "مفاتيح الـ API والمزودين".into(),
                title_en: "API Keys & Providers Vault".into(),
                screen: "api_keys".into(),
                location: "أيقونة المفتاح 🔑 أعلى الشاشة أو من القائمة الجانبية → API Keys".into(),
                how_to: "الصق أي مفتاح (NVIDIA، Gemini، OpenRouter، Groq، GitHub) في خانة Smart Paste وسيتعرف عليه تلقائياً ويختبره.".into(),
                keywords: vec!["مفتاح".into(), "مفاتيح".into(), "key".into(), "nvidia".into(), "gemini".into(), "github".into(), "api".into()],
            },
            AppGuideEntry {
                id: "models".into(),
                title_ar: "اختيار الموديل والنبضة الحية".into(),
                title_en: "Model Picker & Live Pulse".into(),
                screen: "models".into(),
                location: "زر اسم الموديل أسفل الشاشة فوق مربع الكتابة".into(),
                how_to: "اضغط على اسم الموديل لعرض الموديلات الشغالة، أو اطلب من بيزو في الشات حذف/تثبيت أي موديل فوراً.".into(),
                keywords: vec!["موديل".into(), "model".into(), "pulse".into(), "حذف".into(), "قائمة".into(), "تفكير".into()],
            },
            AppGuideEntry {
                id: "memory_stm_ltm".into(),
                title_ar: "الذاكرة قصيرة وطويلة المدى (STM → LTM)".into(),
                title_en: "Neural Brain (STM → LTM)".into(),
                screen: "neural_brain".into(),
                location: "أيقونة المخ 🧠 أعلى الشاشة أو القائمة الجانبية → Neural Brain".into(),
                how_to: "تُجمع الملاحظات في الذاكرة قصيرة المدى وتُفلتر تلقائياً عند 12 عنصر أو بقول 'فلتر تفكيرك' أو زر 'فلتر الآن' مع إمكانية التراجع (Undo).".into(),
                keywords: vec!["ذاكرة".into(), "فلتر".into(), "stm".into(), "ltm".into(), "memory".into(), "brain".into(), "تفكيرك".into()],
            },
            AppGuideEntry {
                id: "self_dev".into(),
                title_ar: "مختبر التطوير الذاتي والكود".into(),
                title_en: "Self-Evolution & Code Lab".into(),
                screen: "self_dev".into(),
                location: "القائمة الجانبية → Self-Evolution & Code Lab أو تبويب Self-Dev في Neural Brain".into(),
                how_to: "راجع الملفات المعدّلة والـ Diff، اعمل Rollback بضغطة، أو ارفع التعديلات كـ PR على GitHub مع بناء APK.".into(),
                keywords: vec!["تطوير".into(), "كود".into(), "self".into(), "diff".into(), "rollback".into(), "github".into(), "pr".into()],
            },
            AppGuideEntry {
                id: "terminal_ssh_cli".into(),
                title_ar: "الطرفية والـ SSH وجسر أدوات CLI".into(),
                title_en: "Terminal, SSH & CLI Bridge".into(),
                screen: "terminal".into(),
                location: "القائمة الجانبية → Terminal & CLI Lab".into(),
                how_to: "بدّل بين الطرفية المحلية، خوادم SSH المحفوظة (باسورد أو مفتاح خاص)، ومدير أدوات CLI (OpenCode / agy / Gemini CLI).".into(),
                keywords: vec!["طرفية".into(), "terminal".into(), "ssh".into(), "opencode".into(), "agy".into(), "gemini".into(), "cli".into(), "سيرفر".into()],
            },
            AppGuideEntry {
                id: "browser".into(),
                title_ar: "المتصفح التفاعلي المشترك".into(),
                title_en: "Pezo Shared Interactive Browser".into(),
                screen: "browser".into(),
                location: "القائمة الجانبية → Shared Browser".into(),
                how_to: "تصفح المواقع أو عاين تصاميم HTML/CSS/JS مع بيزو، واضغط 'استلام التحكم / إيقاف الوكيل' في أي لحظة.".into(),
                keywords: vec!["متصفح".into(), "browser".into(), "web".into(), "تصميم".into(), "معاينة".into(), "موقع".into()],
            },
            AppGuideEntry {
                id: "voice".into(),
                title_ar: "الإملاء الصوتي المباشر والقراءة بصوت عالي".into(),
                title_en: "Live Dictation & Edge Neural TTS".into(),
                screen: "chat".into(),
                location: "زر الميكروفون 🎤 أسفل الشاشة (اضغط مطولاً لتغيير الوضع واللغة) وزر السماعة 🔊 تحت كل رد".into(),
                how_to: "الإملاء المباشر مجاني بدون مفاتيح ويدعم المصري/العربي/الإنجليزي، والقراءة تعمل بـ Edge Neural V2 مع fallback أوفلاين.".into(),
                keywords: vec!["صوت".into(), "مايك".into(), "إملاء".into(), "تسجيل".into(), "voice".into(), "tts".into(), "stt".into(), "mic".into()],
            },
            AppGuideEntry {
                id: "mcp".into(),
                title_ar: "متجر MCP".into(),
                title_en: "MCP Store".into(),
                screen: "mcp_store".into(),
                location: "زر MCPs فوق مربع الكتابة أو القائمة الجانبية → MCP Store".into(),
                how_to: "فعّل أو أوقف أي خادم MCP من أكثر من 1000 خادم بضغطة واحدة.".into(),
                keywords: vec!["mcp".into(), "أدوات".into(), "متجر".into(), "canva".into(), "drive".into()],
            },
            AppGuideEntry {
                id: "appearance".into(),
                title_ar: "استوديو المظهر والألوان".into(),
                title_en: "Appearance Studio".into(),
                screen: "appearance".into(),
                location: "القائمة الجانبية → استوديو المظهر والألوان أو زر المظهر أعلى مربع الكتابة".into(),
                how_to: "بدّل بين الثيمات الفاتحة (أبيض نقي، كريمي، سماوي) والداكنة (داكن، زمردي) أو تلقائي حسب النظام، وعدّل شكل الفقاعات والكثافة وحجم الخط وتميمة بيزو التفاعلية مع مزامنة فورية.".into(),
                keywords: vec!["مظهر".into(), "ألوان".into(), "ثيم".into(), "فاتح".into(), "داكن".into(), "فقاعات".into(), "خط".into(), "appearance".into(), "theme".into(), "studio".into(), "paper".into(), "ivory".into(), "sky".into()],
            },
            AppGuideEntry {
                id: "scheduled_tasks".into(),
                title_ar: "المهام المجدولة (WorkManager)".into(),
                title_en: "Scheduled Background Tasks".into(),
                screen: "scheduled_tasks".into(),
                location: "القائمة الجانبية → المهام المجدولة".into(),
                how_to: "أنشئ مهاماً مجدولة (يومية، أسبوعية، كل ساعة، أو لمرة واحدة) وفعّلها أو أوقفها. عند وجود 0 مهام مفعّلة لا يعمل أي عامل في الخلفية ولا يوقظ التطبيق نفسه.".into(),
                keywords: vec!["مهام مجدولة".into(), "جدولة".into(), "تذكير".into(), "خلفية".into(), "scheduled".into(), "cron".into(), "workmanager".into()],
            },
        ];

        let Some(q) = query.map(str::trim).filter(|s| !s.is_empty()) else {
            return all;
        };
        let ql = q.to_lowercase();
        let matched: Vec<AppGuideEntry> = all
            .iter()
            .filter(|e| {
                e.id.contains(&ql)
                    || e.title_ar.to_lowercase().contains(&ql)
                    || e.title_en.to_lowercase().contains(&ql)
                    || e.how_to.to_lowercase().contains(&ql)
                    || e.keywords.iter().any(|k| ql.contains(k) || k.contains(&ql))
            })
            .cloned()
            .collect();
        if matched.is_empty() {
            all
        } else {
            matched
        }
    }
}

fn load_json<T: for<'de> Deserialize<'de>>(path: &Path) -> Option<T> {
    let raw = std::fs::read_to_string(path).ok()?;
    serde_json::from_str(&raw).ok()
}

fn save_json<T: Serialize>(path: &Path, val: &T) -> Result<()> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let text = serde_json::to_string_pretty(val)?;
    std::fs::write(path, text)?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn manages_models_updates_ui_config_and_serves_app_guide() {
        let dir = tempdir().unwrap();
        let ctrl = AppControlManager::new(dir.path());

        let presets = vec![
            ModelPreset {
                id: "qwen/qwen4-35b-a3b".into(),
                label: "Qwen4".into(),
                provider: ProviderKind::NvidiaNim,
                supports_thinking: true,
                badge: "Fast".into(),
            },
            ModelPreset {
                id: "nvidia/nemotron-3-ultra-550b-a55b".into(),
                label: "Ultra".into(),
                provider: ProviderKind::NvidiaNim,
                supports_thinking: true,
                badge: "Ultra".into(),
            },
        ];

        // Hide one model and add custom provider
        ctrl.manage_models("hide", &["nvidia/nemotron-3-ultra-550b-a55b".into()], None, None)
            .unwrap();
        ctrl.manage_models(
            "add_custom_provider",
            &[],
            None,
            Some(CustomProviderConfig {
                id: "opencode-zen".into(),
                label: "OpenCode Zen".into(),
                base_url: "https://opencode.ai/zen/v1".into(),
                api_key: String::new(),
                model_ids: vec!["zen/big-pickle".into()],
                enabled: true,
            }),
        )
        .unwrap();

        let filtered = ctrl.apply_to_presets(presets);
        assert_eq!(filtered.len(), 2);
        assert!(filtered.iter().all(|m| m.id != "nvidia/nemotron-3-ultra-550b-a55b"));
        assert!(filtered.iter().any(|m| m.id == "zen/big-pickle"));

        // Update UI config and verify revision bumps + persistence
        let ui = ctrl
            .update_ui_config(UiConfigPatch {
                theme_preset: Some("emerald".into()),
                font_scale: Some(1.15),
                density: Some("compact".into()),
                stm_capacity_threshold: Some(14),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(ui.theme_preset, "emerald");
        assert_eq!(ui.density, "compact");
        assert_eq!(ui.stm_capacity_threshold, 14);
        assert!(ui.revision >= 2);

        // Reload from disk
        let reloaded = AppControlManager::new(dir.path());
        assert_eq!(reloaded.ui_config().theme_preset, "emerald");
        assert_eq!(reloaded.model_registry().hidden_models.len(), 1);

        // App guide lookup
        let guide = reloaded.app_guide(Some("فلتر"));
        assert!(guide.iter().any(|g| g.id == "memory_stm_ltm"));
    }

    #[test]
    fn phase2_light_dark_presets_bubble_style_and_mascot_persist() {
        let dir = tempdir().unwrap();
        let ctrl = AppControlManager::new(dir.path());

        // Light-first default
        let def = ctrl.ui_config();
        assert_eq!(def.theme_preset, "paper");
        assert_eq!(def.bg_color, "#FFFFFF");
        assert_eq!(def.bubble_style, "rounded");
        assert!(def.show_mascot);
        assert!(!def.follow_system_theme);

        // Arabic aliases & bubble style
        let ivory = ctrl
            .update_ui_config(UiConfigPatch {
                theme_preset: Some("كريمي".into()),
                bubble_style: Some("بطاقات".into()),
                show_mascot: Some(false),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(ivory.theme_preset, "ivory");
        assert_eq!(ivory.bg_color, "#FAF7F2");
        assert_eq!(ivory.bubble_style, "bordered");
        assert!(!ivory.show_mascot);

        let sky = ctrl
            .update_ui_config(UiConfigPatch {
                theme_preset: Some("سماوي".into()),
                bubble_style: Some("مسطح".into()),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(sky.theme_preset, "sky");
        assert_eq!(sky.bg_color, "#F0F7FF");
        assert_eq!(sky.bubble_style, "flat");

        let obs = ctrl
            .update_ui_config(UiConfigPatch {
                theme_preset: Some("داكن".into()),
                follow_system_theme: Some(true),
                show_mascot: Some(true),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(obs.theme_preset, "obsidian");
        assert_eq!(obs.bg_color, "#090A0F");
        assert!(obs.follow_system_theme);
        assert!(obs.show_mascot);

        // Reload from disk verifies persistence
        let reloaded = AppControlManager::new(dir.path());
        let persisted = reloaded.ui_config();
        assert_eq!(persisted.theme_preset, "obsidian");
        assert_eq!(persisted.bubble_style, "flat");
        assert!(persisted.follow_system_theme);
        assert!(persisted.show_mascot);

        // App guide includes Appearance Studio
        assert!(reloaded
            .app_guide(Some("مظهر"))
            .iter()
            .any(|g| g.id == "appearance"));
    }
}
