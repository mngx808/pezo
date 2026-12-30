use std::time::{Duration, Instant};

use async_trait::async_trait;
use reqwest::StatusCode;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tracing::{info, warn};

use crate::config::{PezoConfig, ProviderConfig};
use crate::error::{PezoError, Result};

/// Task role used to pick the best primary model and fallback order.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LlmRole {
    Planner,
    Coder,
}

/// Supported LLM provider backends.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ProviderKind {
    Gemini,
    OpenRouter,
    OpenAi,
    Anthropic,
    NvidiaNim,
    Groq,
    Xai,
    Custom,
    Mock,
}

impl std::fmt::Display for ProviderKind {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ProviderKind::Gemini => write!(f, "gemini"),
            ProviderKind::OpenRouter => write!(f, "openrouter"),
            ProviderKind::OpenAi => write!(f, "openai"),
            ProviderKind::Anthropic => write!(f, "anthropic"),
            ProviderKind::NvidiaNim => write!(f, "nvidia_nim"),
            ProviderKind::Groq => write!(f, "groq"),
            ProviderKind::Xai => write!(f, "xai"),
            ProviderKind::Custom => write!(f, "custom"),
            ProviderKind::Mock => write!(f, "mock"),
        }
    }
}

impl ProviderKind {
    pub fn from_str_opt(raw: &str) -> Option<Self> {
        match raw.trim().to_lowercase().as_str() {
            "gemini" | "google" => Some(ProviderKind::Gemini),
            "openrouter" | "open_router" => Some(ProviderKind::OpenRouter),
            "openai" | "open_ai" | "gpt" => Some(ProviderKind::OpenAi),
            "anthropic" | "claude" => Some(ProviderKind::Anthropic),
            "nvidia" | "nvidia_nim" | "nim" => Some(ProviderKind::NvidiaNim),
            "groq" => Some(ProviderKind::Groq),
            "xai" | "grok" => Some(ProviderKind::Xai),
            "custom" | "openai_compatible" => Some(ProviderKind::Custom),
            "mock" => Some(ProviderKind::Mock),
            _ => None,
        }
    }
}

/// Configurable reasoning / thinking depth wired to each provider's reasoning parameters.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ThinkingEffort {
    #[default]
    Off,
    Low,
    Medium,
    High,
}

impl ThinkingEffort {
    pub fn as_str(&self) -> &'static str {
        match self {
            ThinkingEffort::Off => "off",
            ThinkingEffort::Low => "low",
            ThinkingEffort::Medium => "medium",
            ThinkingEffort::High => "high",
        }
    }

    pub fn from_str_lossy(raw: &str) -> Self {
        match raw.trim().to_lowercase().as_str() {
            "low" => ThinkingEffort::Low,
            "medium" | "med" => ThinkingEffort::Medium,
            "high" => ThinkingEffort::High,
            _ => ThinkingEffort::Off,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ModelPreset {
    pub id: String,
    pub label: String,
    pub provider: ProviderKind,
    pub supports_thinking: bool,
    pub badge: String,
}

/// Curated model catalog shown in the Chat Model Picker (plus custom model IDs).
pub fn curated_model_presets() -> Vec<ModelPreset> {
    vec![
        // Google Gemini
        ModelPreset {
            id: "gemini-2.5-flash".into(),
            label: "Gemini 2.5 Flash".into(),
            provider: ProviderKind::Gemini,
            supports_thinking: true,
            badge: "Fast • Thinking".into(),
        },
        ModelPreset {
            id: "gemini-2.5-pro".into(),
            label: "Gemini 2.5 Pro".into(),
            provider: ProviderKind::Gemini,
            supports_thinking: true,
            badge: "Deep Reasoning".into(),
        },
        ModelPreset {
            id: "gemini-2.0-flash".into(),
            label: "Gemini 2.0 Flash".into(),
            provider: ProviderKind::Gemini,
            supports_thinking: false,
            badge: "Ultra Fast".into(),
        },
        // OpenRouter (One key for Claude, GPT, Gemini, DeepSeek, Kimi)
        ModelPreset {
            id: "anthropic/claude-sonnet-4".into(),
            label: "Claude Sonnet 4 (OR)".into(),
            provider: ProviderKind::OpenRouter,
            supports_thinking: true,
            badge: "Flagship".into(),
        },
        ModelPreset {
            id: "openai/gpt-4.1".into(),
            label: "GPT-4.1 (OR)".into(),
            provider: ProviderKind::OpenRouter,
            supports_thinking: false,
            badge: "OpenAI".into(),
        },
        ModelPreset {
            id: "deepseek/deepseek-r1:free".into(),
            label: "DeepSeek R1 Free (OR)".into(),
            provider: ProviderKind::OpenRouter,
            supports_thinking: true,
            badge: "Free • Think".into(),
        },
        ModelPreset {
            id: "google/gemini-2.5-pro".into(),
            label: "Gemini 2.5 Pro (OR)".into(),
            provider: ProviderKind::OpenRouter,
            supports_thinking: true,
            badge: "Google".into(),
        },
        // OpenAI Direct
        ModelPreset {
            id: "gpt-4.1".into(),
            label: "GPT-4.1".into(),
            provider: ProviderKind::OpenAi,
            supports_thinking: false,
            badge: "Flagship".into(),
        },
        ModelPreset {
            id: "gpt-4.1-mini".into(),
            label: "GPT-4.1 Mini".into(),
            provider: ProviderKind::OpenAi,
            supports_thinking: false,
            badge: "Fast".into(),
        },
        ModelPreset {
            id: "o4-mini".into(),
            label: "OpenAI o4-mini".into(),
            provider: ProviderKind::OpenAi,
            supports_thinking: true,
            badge: "Reasoning".into(),
        },
        // Anthropic Claude Direct
        ModelPreset {
            id: "claude-sonnet-4-20250514".into(),
            label: "Claude Sonnet 4".into(),
            provider: ProviderKind::Anthropic,
            supports_thinking: true,
            badge: "Claude • Think".into(),
        },
        ModelPreset {
            id: "claude-3-7-sonnet-20250219".into(),
            label: "Claude 3.7 Sonnet".into(),
            provider: ProviderKind::Anthropic,
            supports_thinking: true,
            badge: "Extended Think".into(),
        },
        ModelPreset {
            id: "claude-3-5-haiku-20241022".into(),
            label: "Claude 3.5 Haiku".into(),
            provider: ProviderKind::Anthropic,
            supports_thinking: false,
            badge: "Fast".into(),
        },
        // NVIDIA NIM (MiniMax, GLM, Kimi, Nemotron, DeepSeek, Qwen, Llama)
        ModelPreset {
            id: "nvidia/llama-3.3-nemotron-super-49b-v1.5".into(),
            label: "Nemotron Super 49B".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: true,
            badge: "NVIDIA • Thinking".into(),
        },
        ModelPreset {
            id: "moonshotai/kimi-k2-thinking".into(),
            label: "Kimi K2 Thinking".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: true,
            badge: "Reasoning".into(),
        },
        ModelPreset {
            id: "z-ai/glm4.7".into(),
            label: "GLM 4.7".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: true,
            badge: "Coding • Thinking".into(),
        },
        ModelPreset {
            id: "minimaxai/minimax-m2".into(),
            label: "MiniMax M2".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: true,
            badge: "Agentic".into(),
        },
        ModelPreset {
            id: "deepseek-ai/deepseek-r1".into(),
            label: "DeepSeek R1".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: true,
            badge: "Deep Thinking".into(),
        },
        ModelPreset {
            id: "qwen/qwen2.5-coder-32b-instruct".into(),
            label: "Qwen 2.5 Coder 32B".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: false,
            badge: "Code Specialist".into(),
        },
        ModelPreset {
            id: "meta/llama-3.3-70b-instruct".into(),
            label: "Llama 3.3 70B".into(),
            provider: ProviderKind::NvidiaNim,
            supports_thinking: false,
            badge: "Balanced".into(),
        },
        // Groq (Ultra low-latency)
        ModelPreset {
            id: "llama-3.3-70b-versatile".into(),
            label: "Llama 3.3 70B (Groq)".into(),
            provider: ProviderKind::Groq,
            supports_thinking: false,
            badge: "Instant".into(),
        },
        ModelPreset {
            id: "qwen/qwen3-32b".into(),
            label: "Qwen 3 32B (Groq)".into(),
            provider: ProviderKind::Groq,
            supports_thinking: true,
            badge: "Fast Thinking".into(),
        },
        ModelPreset {
            id: "deepseek-r1-distill-llama-70b".into(),
            label: "DeepSeek R1 70B (Groq)".into(),
            provider: ProviderKind::Groq,
            supports_thinking: true,
            badge: "Reasoning".into(),
        },
        // xAI Grok
        ModelPreset {
            id: "grok-3-mini".into(),
            label: "Grok 3 Mini".into(),
            provider: ProviderKind::Xai,
            supports_thinking: true,
            badge: "xAI • Think".into(),
        },
        ModelPreset {
            id: "grok-3".into(),
            label: "Grok 3".into(),
            provider: ProviderKind::Xai,
            supports_thinking: false,
            badge: "xAI".into(),
        },
    ]
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ImageAttachment {
    pub mime_type: String,
    pub base64_data: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatMessage {
    pub role: String,
    pub content: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub images: Vec<ImageAttachment>,
}

impl ChatMessage {
    pub fn system(content: impl Into<String>) -> Self {
        Self {
            role: "system".to_string(),
            content: content.into(),
            images: Vec::new(),
        }
    }

    pub fn user(content: impl Into<String>) -> Self {
        Self {
            role: "user".to_string(),
            content: content.into(),
            images: Vec::new(),
        }
    }

    pub fn user_with_images(content: impl Into<String>, images: Vec<ImageAttachment>) -> Self {
        Self {
            role: "user".to_string(),
            content: content.into(),
            images,
        }
    }

    pub fn assistant(content: impl Into<String>) -> Self {
        Self {
            role: "assistant".to_string(),
            content: content.into(),
            images: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct LlmOverride {
    #[serde(default)]
    pub provider: Option<ProviderKind>,
    #[serde(default)]
    pub model: Option<String>,
    #[serde(default)]
    pub thinking: ThinkingEffort,
}

#[derive(Debug, Clone)]
pub struct LlmRequest {
    pub role: LlmRole,
    pub messages: Vec<ChatMessage>,
    pub temperature: f32,
    pub max_tokens: Option<u32>,
    pub provider_override: Option<ProviderKind>,
    pub model_override: Option<String>,
    pub thinking: ThinkingEffort,
}

impl LlmRequest {
    pub fn simple(role: LlmRole, messages: Vec<ChatMessage>, temperature: f32, max_tokens: Option<u32>) -> Self {
        Self {
            role,
            messages,
            temperature,
            max_tokens,
            provider_override: None,
            model_override: None,
            thinking: ThinkingEffort::Off,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LlmResponse {
    pub content: String,
    #[serde(default)]
    pub thinking: Option<String>,
    pub provider: ProviderKind,
    pub model: String,
    pub fallback_used: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderStatus {
    pub provider: ProviderKind,
    pub configured: bool,
    pub base_url: String,
    pub planner_model: String,
    pub coder_model: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderTestResult {
    pub ok: bool,
    pub provider: String,
    pub latency_ms: u64,
    pub message: String,
}

/// Live model discovered inside a configured API key during a lightweight Pulse Scan (`GET /models`).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PulseModelEntry {
    pub id: String,
    pub label: String,
    pub provider: ProviderKind,
    pub provider_label: String,
    pub latency_ms: u64,
    pub live: bool,
    pub supports_vision: bool,
    pub supports_pdf: bool,
    pub thinking_levels: Vec<String>,
    pub badge: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PulseScanReport {
    pub live_providers: usize,
    pub total_models: usize,
    pub scan_ms: u64,
    pub recommended_provider: Option<ProviderKind>,
    pub recommended_model: Option<String>,
    pub models: Vec<PulseModelEntry>,
}

/// Infers unlocked reasoning/difficulty tiers & multimodal capabilities for a model ID.
pub fn infer_model_capabilities(provider: ProviderKind, model_id: &str) -> (Vec<String>, bool, bool, String) {
    let m = model_id.to_lowercase();
    let levels = if m.contains("o1") || m.contains("o3") || m.contains("o4") {
        vec!["low".into(), "medium".into(), "high".into()]
    } else if m.contains("gemini-2.5")
        || m.contains("claude-sonnet-4")
        || m.contains("claude-opus-4")
        || m.contains("claude-3-7")
        || m.contains("thinking")
        || m.contains("deepseek-r1")
        || m.contains("nemotron")
        || m.contains("glm4.7")
        || m.contains("minimax-m2")
        || m.contains("qwen3")
        || m.contains("grok-3-mini")
    {
        vec!["off".into(), "low".into(), "medium".into(), "high".into()]
    } else {
        vec!["off".into()]
    };

    let vision = m.contains("gemini")
        || m.contains("claude-3")
        || m.contains("claude-sonnet-4")
        || m.contains("claude-opus-4")
        || m.contains("gpt-4")
        || m.contains("o4")
        || m.contains("vision")
        || m.contains("vl");
    let pdf = m.contains("gemini") || m.contains("claude") || m.contains("gpt-4");
    let badge = if levels.len() >= 4 && vision {
        "Vision • 4 Tiers".into()
    } else if levels.len() >= 3 {
        format!("{} Thinking Tiers", levels.len())
    } else if vision {
        "Vision • Instant".into()
    } else if provider == ProviderKind::Groq {
        "Ultra-Fast".into()
    } else {
        "Instant".into()
    };
    (levels, vision, pdf, badge)
}

/// Abstraction over LLM routing so tests can swap in deterministic mocks.
#[async_trait]
pub trait LlmClient: Send + Sync {
    async fn complete(&self, request: LlmRequest) -> Result<LlmResponse>;
    fn provider_statuses(&self) -> Vec<ProviderStatus>;
    async fn test_provider(
        &self,
        provider: ProviderKind,
        key_override: Option<&str>,
    ) -> ProviderTestResult;
    async fn pulse_models(&self) -> PulseScanReport {
        let models = curated_model_presets()
            .into_iter()
            .take(6)
            .map(|p| {
                let (levels, vision, pdf, badge) = infer_model_capabilities(p.provider, &p.id);
                PulseModelEntry {
                    id: p.id,
                    label: p.label,
                    provider: p.provider,
                    provider_label: p.provider.to_string(),
                    latency_ms: 42,
                    live: true,
                    supports_vision: vision,
                    supports_pdf: pdf,
                    thinking_levels: levels,
                    badge,
                }
            })
            .collect::<Vec<_>>();
        PulseScanReport {
            live_providers: 1,
            total_models: models.len(),
            scan_ms: 12,
            recommended_provider: models.first().map(|m| m.provider),
            recommended_model: models.first().map(|m| m.id.clone()),
            models,
        }
    }
}

/// Multi-LLM Router supporting Gemini, OpenRouter, OpenAI, Anthropic (native Messages API),
/// NVIDIA NIM, Groq, xAI Grok, and Custom OpenAI-compatible endpoints with automatic fallback
/// and Thinking/Reasoning controls.
#[derive(Clone)]
pub struct MultiLlmRouter {
    http: reqwest::Client,
    gemini: ProviderConfig,
    openrouter: ProviderConfig,
    openai: ProviderConfig,
    anthropic: ProviderConfig,
    nvidia: ProviderConfig,
    groq: ProviderConfig,
    xai: ProviderConfig,
    custom: ProviderConfig,
}

impl MultiLlmRouter {
    pub fn from_config(config: &PezoConfig) -> Result<Self> {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(config.llm_timeout_secs))
            .build()?;

        Ok(Self {
            http,
            gemini: config.gemini.clone(),
            openrouter: config.openrouter.clone(),
            openai: config.openai.clone(),
            anthropic: config.anthropic.clone(),
            nvidia: config.nvidia.clone(),
            groq: config.groq.clone(),
            xai: config.xai.clone(),
            custom: config.custom.clone(),
        })
    }

    fn all_kinds() -> &'static [ProviderKind] {
        &[
            ProviderKind::Gemini,
            ProviderKind::OpenRouter,
            ProviderKind::OpenAi,
            ProviderKind::Anthropic,
            ProviderKind::NvidiaNim,
            ProviderKind::Groq,
            ProviderKind::Xai,
            ProviderKind::Custom,
        ]
    }

    fn config_for(&self, kind: ProviderKind) -> Option<&ProviderConfig> {
        match kind {
            ProviderKind::Gemini => Some(&self.gemini),
            ProviderKind::OpenRouter => Some(&self.openrouter),
            ProviderKind::OpenAi => Some(&self.openai),
            ProviderKind::Anthropic => Some(&self.anthropic),
            ProviderKind::NvidiaNim => Some(&self.nvidia),
            ProviderKind::Groq => Some(&self.groq),
            ProviderKind::Xai => Some(&self.xai),
            ProviderKind::Custom => Some(&self.custom),
            ProviderKind::Mock => None,
        }
    }

    fn effective_base_url(&self, kind: ProviderKind, cfg: &ProviderConfig) -> String {
        if kind == ProviderKind::Custom {
            if let Ok(live) = std::env::var("CUSTOM_BASE_URL") {
                let t = live.trim();
                if !t.is_empty() {
                    return t.trim_end_matches('/').to_string();
                }
            }
        }
        cfg.base_url.trim_end_matches('/').to_string()
    }

    fn route_order(&self, request: &LlmRequest) -> Vec<(ProviderKind, &ProviderConfig)> {
        if let Some(preferred) = request.provider_override {
            let mut order = Vec::new();
            if let Some(cfg) = self.config_for(preferred) {
                order.push((preferred, cfg));
            }
            for &fallback in Self::all_kinds() {
                if fallback != preferred {
                    if let Some(cfg) = self.config_for(fallback) {
                        order.push((fallback, cfg));
                    }
                }
            }
            return order;
        }

        let preferred_list = match request.role {
            LlmRole::Planner => [
                ProviderKind::Gemini,
                ProviderKind::OpenRouter,
                ProviderKind::Anthropic,
                ProviderKind::OpenAi,
                ProviderKind::NvidiaNim,
                ProviderKind::Groq,
                ProviderKind::Xai,
                ProviderKind::Custom,
            ],
            LlmRole::Coder => [
                ProviderKind::NvidiaNim,
                ProviderKind::Anthropic,
                ProviderKind::OpenRouter,
                ProviderKind::OpenAi,
                ProviderKind::Gemini,
                ProviderKind::Groq,
                ProviderKind::Xai,
                ProviderKind::Custom,
            ],
        };

        preferred_list
            .into_iter()
            .filter_map(|k| self.config_for(k).map(|c| (k, c)))
            .collect()
    }

    fn resolve_provider_key(&self, kind: ProviderKind, cfg: &ProviderConfig) -> Option<String> {
        let env_name = match kind {
            ProviderKind::Gemini => Some("GEMINI_API_KEY"),
            ProviderKind::OpenRouter => Some("OPENROUTER_API_KEY"),
            ProviderKind::OpenAi => Some("OPENAI_API_KEY"),
            ProviderKind::Anthropic => Some("ANTHROPIC_API_KEY"),
            ProviderKind::NvidiaNim => Some("NVIDIA_API_KEY"),
            ProviderKind::Groq => Some("GROQ_API_KEY"),
            ProviderKind::Xai => Some("XAI_API_KEY"),
            ProviderKind::Custom => Some("CUSTOM_API_KEY"),
            ProviderKind::Mock => None,
        };

        env_name
            .and_then(|name| std::env::var(name).ok())
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .or_else(|| {
                cfg.api_key
                    .as_deref()
                    .map(str::trim)
                    .filter(|k| !k.is_empty())
                    .map(str::to_string)
            })
    }

    async fn call_anthropic(
        &self,
        base_url: &str,
        api_key: &str,
        model: &str,
        request: &LlmRequest,
    ) -> Result<(String, Option<String>, String)> {
        let mut system_parts = Vec::new();
        let mut messages = Vec::new();
        for msg in &request.messages {
            if msg.role == "system" {
                system_parts.push(msg.content.as_str());
            } else {
                let role = if msg.role == "assistant" {
                    "assistant"
                } else {
                    "user"
                };
                if msg.images.is_empty() {
                    messages.push(json!({ "role": role, "content": msg.content }));
                } else {
                    let mut parts: Vec<Value> = msg
                        .images
                        .iter()
                        .map(|img| {
                            json!({
                                "type": "image",
                                "source": {
                                    "type": "base64",
                                    "media_type": img.mime_type,
                                    "data": img.base64_data,
                                }
                            })
                        })
                        .collect();
                    parts.push(json!({ "type": "text", "text": msg.content }));
                    messages.push(json!({ "role": role, "content": parts }));
                }
            }
        }
        if messages.is_empty() {
            messages.push(json!({ "role": "user", "content": "Hello" }));
        }

        let max_tokens = match request.thinking {
            ThinkingEffort::High => request.max_tokens.unwrap_or(8192).max(4096),
            ThinkingEffort::Medium => request.max_tokens.unwrap_or(4096).max(2500),
            ThinkingEffort::Low => request.max_tokens.unwrap_or(2048).max(1500),
            ThinkingEffort::Off => request.max_tokens.unwrap_or(2048),
        };

        let mut body = json!({
            "model": model,
            "max_tokens": max_tokens,
            "messages": messages,
        });

        if !system_parts.is_empty() {
            body["system"] = json!(system_parts.join("\n\n"));
        }

        match request.thinking {
            ThinkingEffort::Off => {
                body["temperature"] = json!(request.temperature);
            }
            ThinkingEffort::Low => {
                body["thinking"] = json!({ "type": "enabled", "budget_tokens": 1024 });
            }
            ThinkingEffort::Medium => {
                body["thinking"] = json!({ "type": "enabled", "budget_tokens": 2048 });
            }
            ThinkingEffort::High => {
                body["thinking"] = json!({ "type": "enabled", "budget_tokens": 4096 });
            }
        }

        let url = format!("{base_url}/messages");
        let resp = self
            .http
            .post(&url)
            .header("x-api-key", api_key)
            .header("anthropic-version", "2023-06-01")
            .json(&body)
            .send()
            .await
            .map_err(|e| PezoError::Llm(format!("anthropic network error: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let err_body = resp.text().await.unwrap_or_default();
            let preview: String = err_body.chars().take(240).collect();
            return Err(PezoError::Llm(format!(
                "anthropic ({model}) HTTP error [{status}]: {preview}"
            )));
        }

        let parsed: Value = resp
            .json()
            .await
            .map_err(|e| PezoError::Llm(format!("anthropic invalid JSON response: {e}")))?;

        let mut thinking_parts = Vec::new();
        let mut text_parts = Vec::new();
        if let Some(blocks) = parsed["content"].as_array() {
            for block in blocks {
                match block["type"].as_str() {
                    Some("thinking") => {
                        if let Some(t) = block["thinking"].as_str() {
                            if !t.trim().is_empty() {
                                thinking_parts.push(t.trim().to_string());
                            }
                        }
                    }
                    Some("text") => {
                        if let Some(t) = block["text"].as_str() {
                            if !t.trim().is_empty() {
                                text_parts.push(t.trim().to_string());
                            }
                        }
                    }
                    _ => {}
                }
            }
        }

        let thinking = if thinking_parts.is_empty() {
            None
        } else {
            Some(thinking_parts.join("\n\n"))
        };
        let text = text_parts.join("\n\n");
        if text.is_empty() && thinking.is_none() {
            return Err(PezoError::Llm("anthropic returned empty completion".into()));
        }

        Ok((
            if text.is_empty() {
                thinking.clone().unwrap_or_default()
            } else {
                text
            },
            thinking,
            model.to_string(),
        ))
    }

    async fn call_provider(
        &self,
        kind: ProviderKind,
        cfg: &ProviderConfig,
        request: &LlmRequest,
        use_model_override: bool,
    ) -> Result<(String, Option<String>, String)> {
        let api_key = self.resolve_provider_key(kind, cfg).ok_or_else(|| {
            PezoError::Llm(format!(
                "{kind} API key is not configured — add it in API Keys settings"
            ))
        })?;

        let model = if use_model_override {
            request
                .model_override
                .as_deref()
                .map(str::trim)
                .filter(|m| !m.is_empty())
                .unwrap_or_else(|| match request.role {
                    LlmRole::Planner => cfg.planner_model.as_str(),
                    LlmRole::Coder => cfg.coder_model.as_str(),
                })
        } else {
            match request.role {
                LlmRole::Planner => cfg.planner_model.as_str(),
                LlmRole::Coder => cfg.coder_model.as_str(),
            }
        };

        let base_url = self.effective_base_url(kind, cfg);
        if kind == ProviderKind::Anthropic {
            return self.call_anthropic(&base_url, &api_key, model, request).await;
        }

        let url = format!("{base_url}/chat/completions");
        let serialized_messages: Vec<Value> = request
            .messages
            .iter()
            .map(|m| {
                if m.images.is_empty() {
                    json!({ "role": m.role, "content": m.content })
                } else {
                    let mut parts = vec![json!({ "type": "text", "text": m.content })];
                    for img in &m.images {
                        parts.push(json!({
                            "type": "image_url",
                            "image_url": {
                                "url": format!("data:{};base64,{}", img.mime_type, img.base64_data)
                            }
                        }));
                    }
                    json!({ "role": m.role, "content": parts })
                }
            })
            .collect();
        let mut body = json!({
            "model": model,
            "messages": serialized_messages,
            "temperature": request.temperature,
        });
        if let Some(mt) = request.max_tokens {
            body["max_tokens"] = json!(mt);
        }

        // Wire Thinking / Reasoning Effort to each provider's reasoning controls.
        match (kind, request.thinking) {
            (
                ProviderKind::Gemini
                | ProviderKind::Groq
                | ProviderKind::OpenAi
                | ProviderKind::Xai
                | ProviderKind::OpenRouter,
                ThinkingEffort::Off,
            ) => {}
            (
                ProviderKind::Gemini
                | ProviderKind::Groq
                | ProviderKind::OpenAi
                | ProviderKind::Xai,
                effort,
            ) => {
                body["reasoning_effort"] = json!(effort.as_str());
            }
            (ProviderKind::OpenRouter, effort) => {
                body["reasoning"] = json!({ "effort": effort.as_str() });
            }
            (ProviderKind::NvidiaNim, ThinkingEffort::Off) => {
                body["chat_template_kwargs"] = json!({ "thinking": false });
            }
            (ProviderKind::NvidiaNim, effort) => {
                body["chat_template_kwargs"] = json!({ "thinking": true });
                body["reasoning_effort"] = json!(effort.as_str());
            }
            _ => {}
        }

        let mut req_builder = self.http.post(&url).bearer_auth(&api_key);
        if kind == ProviderKind::OpenRouter {
            req_builder = req_builder
                .header("HTTP-Referer", "https://github.com/mngx808/pezo")
                .header("X-Title", "Pezo Agent");
        }

        let resp = req_builder
            .json(&body)
            .send()
            .await
            .map_err(|e| PezoError::Llm(format!("{kind} network error: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let err_body = resp.text().await.unwrap_or_default();
            let preview: String = err_body.chars().take(240).collect();
            let kind_note = if status == StatusCode::TOO_MANY_REQUESTS {
                "quota/rate-limit (429)"
            } else if status == StatusCode::UNAUTHORIZED || status == StatusCode::FORBIDDEN {
                "invalid API key (401/403)"
            } else {
                "HTTP error"
            };
            return Err(PezoError::Llm(format!(
                "{kind} ({model}) {kind_note} [{status}]: {preview}"
            )));
        }

        let parsed: Value = resp
            .json()
            .await
            .map_err(|e| PezoError::Llm(format!("{kind} invalid JSON response: {e}")))?;

        let message = &parsed["choices"][0]["message"];
        let raw_content = message["content"].as_str().unwrap_or("").to_string();
        let explicit_reasoning = message["reasoning_content"]
            .as_str()
            .or_else(|| message["reasoning"].as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);

        let (clean_content, inline_thinking) = extract_think_tags(&raw_content);
        let thinking = explicit_reasoning.or(inline_thinking);

        if clean_content.trim().is_empty() && thinking.is_none() {
            return Err(PezoError::Llm(format!("{kind} returned empty completion")));
        }

        let final_content = if clean_content.trim().is_empty() {
            thinking.clone().unwrap_or_default()
        } else {
            clean_content
        };

        Ok((final_content, thinking, model.to_string()))
    }
}

/// Splits `<think>...</think>` reasoning blocks out of a model reply cleanly.
pub fn extract_think_tags(raw: &str) -> (String, Option<String>) {
    let Some(start) = raw.find("<think>") else {
        return (raw.trim().to_string(), None);
    };
    let after_open = start + "<think>".len();
    if let Some(rel_end) = raw[after_open..].find("</think>") {
        let think_part = raw[after_open..after_open + rel_end].trim().to_string();
        let before = raw[..start].trim();
        let after = raw[after_open + rel_end + "</think>".len()..].trim();
        let combined = match (before.is_empty(), after.is_empty()) {
            (true, true) => String::new(),
            (true, false) => after.to_string(),
            (false, true) => before.to_string(),
            (false, false) => format!("{before}\n\n{after}"),
        };
        let thinking = if think_part.is_empty() {
            None
        } else {
            Some(think_part)
        };
        (combined, thinking)
    } else {
        (raw.trim().to_string(), None)
    }
}

#[async_trait]
impl LlmClient for MultiLlmRouter {
    async fn complete(&self, request: LlmRequest) -> Result<LlmResponse> {
        let candidates = self.route_order(&request);
        let mut errors = Vec::new();
        let mut any_configured = false;

        for (idx, (kind, cfg)) in candidates.iter().enumerate() {
            if self.resolve_provider_key(*kind, cfg).is_none() {
                errors.push(format!("{kind}: key not set"));
                continue;
            }
            any_configured = true;
            // Only apply custom model_override to the primary preferred provider (or when matching provider).
            let apply_override = idx == 0 || request.provider_override == Some(*kind);
            match self.call_provider(*kind, cfg, &request, apply_override).await {
                Ok((content, thinking, model)) => {
                    let fallback_used = idx > 0;
                    if fallback_used {
                        info!(provider = %kind, model = %model, "LLM fallback succeeded");
                    }
                    return Ok(LlmResponse {
                        content,
                        thinking,
                        provider: *kind,
                        model,
                        fallback_used,
                    });
                }
                Err(err) => {
                    warn!(provider = %kind, error = %err, "LLM provider failed; trying fallback");
                    errors.push(err.to_string());
                }
            }
        }

        if !any_configured {
            return Err(PezoError::Llm(
                "No LLM API key configured yet. Open API Keys settings and paste any OpenRouter, OpenAI, Anthropic, Gemini, NVIDIA, Groq, or xAI key.".into(),
            ));
        }

        Err(PezoError::Llm(format!(
            "All configured LLM providers failed: {}",
            errors.join(" | ")
        )))
    }

    fn provider_statuses(&self) -> Vec<ProviderStatus> {
        Self::all_kinds()
            .iter()
            .filter_map(|&kind| {
                let cfg = self.config_for(kind)?;
                Some(ProviderStatus {
                    provider: kind,
                    configured: self.resolve_provider_key(kind, cfg).is_some(),
                    base_url: self.effective_base_url(kind, cfg),
                    planner_model: cfg.planner_model.clone(),
                    coder_model: cfg.coder_model.clone(),
                })
            })
            .collect()
    }

    async fn test_provider(
        &self,
        provider: ProviderKind,
        key_override: Option<&str>,
    ) -> ProviderTestResult {
        let start = Instant::now();
        let Some(cfg) = self.config_for(provider) else {
            return ProviderTestResult {
                ok: false,
                provider: provider.to_string(),
                latency_ms: 0,
                message: "Unsupported provider".into(),
            };
        };

        let key = key_override
            .map(str::trim)
            .filter(|k| !k.is_empty())
            .map(str::to_string)
            .or_else(|| self.resolve_provider_key(provider, cfg));

        let Some(api_key) = key else {
            return ProviderTestResult {
                ok: false,
                provider: provider.to_string(),
                latency_ms: start.elapsed().as_millis() as u64,
                message: format!("Missing API key for {provider}"),
            };
        };

        let base_url = self.effective_base_url(provider, cfg);
        let url = format!("{base_url}/models");
        let req = if provider == ProviderKind::Anthropic {
            self.http
                .get(&url)
                .header("x-api-key", &api_key)
                .header("anthropic-version", "2023-06-01")
        } else if provider == ProviderKind::OpenRouter {
            self.http
                .get(&url)
                .bearer_auth(&api_key)
                .header("HTTP-Referer", "https://github.com/mngx808/pezo")
                .header("X-Title", "Pezo Agent")
        } else {
            self.http.get(&url).bearer_auth(&api_key)
        };

        match req.send().await {
            Ok(resp) => {
                let status = resp.status();
                let latency_ms = start.elapsed().as_millis() as u64;
                if status.is_success() {
                    ProviderTestResult {
                        ok: true,
                        provider: provider.to_string(),
                        latency_ms,
                        message: format!("Connected ({latency_ms}ms)"),
                    }
                } else {
                    let preview: String = resp
                        .text()
                        .await
                        .unwrap_or_default()
                        .chars()
                        .take(120)
                        .collect();
                    ProviderTestResult {
                        ok: false,
                        provider: provider.to_string(),
                        latency_ms,
                        message: format!("HTTP {status}: {preview}"),
                    }
                }
            }
            Err(err) => ProviderTestResult {
                ok: false,
                provider: provider.to_string(),
                latency_ms: start.elapsed().as_millis() as u64,
                message: format!("Network error: {err}"),
            },
        }
    }

    async fn pulse_models(&self) -> PulseScanReport {
        let total_start = Instant::now();
        let presets = curated_model_presets();
        let mut futures = Vec::new();

        for &kind in Self::all_kinds() {
            let Some(cfg) = self.config_for(kind) else {
                continue;
            };
            let Some(api_key) = self.resolve_provider_key(kind, cfg) else {
                continue;
            };
            let base_url = self.effective_base_url(kind, cfg);
            let http = self.http.clone();
            let presets_for_kind: Vec<ModelPreset> = presets
                .iter()
                .filter(|p| p.provider == kind)
                .cloned()
                .collect();

            futures.push(async move {
                let t0 = Instant::now();
                let url = format!("{base_url}/models");
                let req = if kind == ProviderKind::Anthropic {
                    http.get(&url)
                        .header("x-api-key", &api_key)
                        .header("anthropic-version", "2023-06-01")
                } else if kind == ProviderKind::OpenRouter {
                    http.get(&url)
                        .bearer_auth(&api_key)
                        .header("HTTP-Referer", "https://github.com/mngx808/pezo")
                        .header("X-Title", "Pezo Agent")
                } else {
                    http.get(&url).bearer_auth(&api_key)
                };

                let resp = match req.timeout(Duration::from_secs(8)).send().await {
                    Ok(r) if r.status().is_success() => r,
                    _ => return (false, Vec::<PulseModelEntry>::new()),
                };
                let latency_ms = t0.elapsed().as_millis().max(1) as u64;
                let parsed: Value = resp.json().await.unwrap_or(Value::Null);

                let mut live_ids: Vec<String> = Vec::new();
                if let Some(arr) = parsed["data"].as_array().or_else(|| parsed["models"].as_array()) {
                    for item in arr {
                        let raw_id = item["id"]
                            .as_str()
                            .or_else(|| item["name"].as_str())
                            .unwrap_or("")
                            .trim();
                        if raw_id.is_empty() {
                            continue;
                        }
                        let clean = raw_id.strip_prefix("models/").unwrap_or(raw_id).to_string();
                        if !clean.contains("embedding")
                            && !clean.contains("whisper")
                            && !clean.contains("tts")
                            && !clean.contains("moderation")
                            && !clean.contains("dall-e")
                        {
                            live_ids.push(clean);
                        }
                    }
                }

                let provider_label = match kind {
                    ProviderKind::Gemini => "Google Key",
                    ProviderKind::OpenRouter => "OpenRouter Key",
                    ProviderKind::OpenAi => "OpenAI Key",
                    ProviderKind::Anthropic => "Anthropic Key",
                    ProviderKind::NvidiaNim => "NVIDIA Key",
                    ProviderKind::Groq => "Groq Key",
                    ProviderKind::Xai => "xAI Key",
                    ProviderKind::Custom => "Custom Key",
                    ProviderKind::Mock => "Mock",
                }
                .to_string();

                let mut entries: Vec<PulseModelEntry> = Vec::new();
                let mut seen = std::collections::HashSet::new();

                // 1. Prioritize curated flagship models that are confirmed live in this key (or all curated if /models returned empty)
                for p in &presets_for_kind {
                    let confirmed = live_ids.is_empty()
                        || live_ids.iter().any(|lid| {
                            lid.eq_ignore_ascii_case(&p.id)
                                || lid.to_lowercase().starts_with(&p.id.to_lowercase())
                        });
                    if confirmed && seen.insert(p.id.clone()) {
                        let (levels, vision, pdf, badge) = infer_model_capabilities(kind, &p.id);
                        entries.push(PulseModelEntry {
                            id: p.id.clone(),
                            label: p.label.clone(),
                            provider: kind,
                            provider_label: provider_label.clone(),
                            latency_ms,
                            live: true,
                            supports_vision: vision,
                            supports_pdf: pdf,
                            thinking_levels: levels,
                            badge,
                        });
                    }
                }

                // 2. Append additional live models discovered inside the key (up to 12 total per provider)
                for lid in live_ids {
                    if entries.len() >= 12 {
                        break;
                    }
                    if seen.insert(lid.clone()) {
                        let pretty = lid.rsplit('/').next().unwrap_or(&lid).to_string();
                        let (levels, vision, pdf, badge) = infer_model_capabilities(kind, &lid);
                        entries.push(PulseModelEntry {
                            id: lid,
                            label: pretty,
                            provider: kind,
                            provider_label: provider_label.clone(),
                            latency_ms,
                            live: true,
                            supports_vision: vision,
                            supports_pdf: pdf,
                            thinking_levels: levels,
                            badge,
                        });
                    }
                }

                (true, entries)
            });
        }

        let results = futures_util::future::join_all(futures).await;
        let mut live_providers = 0usize;
        let mut all_models = Vec::new();
        for (ok, mut list) in results {
            if ok {
                live_providers += 1;
                all_models.append(&mut list);
            }
        }

        // Rank fastest live models that support thinking & vision first
        all_models.sort_by(|a, b| {
            let score_a = (a.thinking_levels.len() >= 3) as u8 * 2 + a.supports_vision as u8;
            let score_b = (b.thinking_levels.len() >= 3) as u8 * 2 + b.supports_vision as u8;
            score_b.cmp(&score_a).then_with(|| a.latency_ms.cmp(&b.latency_ms))
        });

        let recommended_provider = all_models.first().map(|m| m.provider);
        let recommended_model = all_models.first().map(|m| m.id.clone());

        PulseScanReport {
            live_providers,
            total_models: all_models.len(),
            scan_ms: total_start.elapsed().as_millis().max(1) as u64,
            recommended_provider,
            recommended_model,
            models: all_models,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{http::StatusCode, routing::{get, post}, Json, Router};
    use serde_json::json;

    #[test]
    fn extracts_inline_think_tags_cleanly() {
        let (clean, think) =
            extract_think_tags("<think>Step 1: check keys\nStep 2: reply</think>\nأهلاً يا بيزو!");
        assert_eq!(clean, "أهلاً يا بيزو!");
        assert_eq!(think.as_deref(), Some("Step 1: check keys\nStep 2: reply"));
    }

    #[tokio::test]
    async fn falls_back_from_quota_limited_primary_and_captures_thinking_and_tests_connection() {
        let primary_app = Router::new().route(
            "/chat/completions",
            post(|| async { (StatusCode::TOO_MANY_REQUESTS, "rate limited") }),
        );
        let primary_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let primary_addr = primary_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(primary_listener, primary_app).await.unwrap();
        });

        let secondary_app = Router::new()
            .route(
                "/chat/completions",
                post(|Json(body): Json<Value>| async move {
                    let thinking_on = body["chat_template_kwargs"]["thinking"].as_bool().unwrap_or(false);
                    Json(json!({
                        "choices": [{
                            "message": {
                                "reasoning_content": if thinking_on { "Analyzed with NVIDIA thinking" } else { "" },
                                "content": "Fallback plan ready"
                            }
                        }]
                    }))
                }),
            )
            .route("/models", get(|| async { Json(json!({ "data": [] })) }));
        let secondary_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let secondary_addr = secondary_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(secondary_listener, secondary_app).await.unwrap();
        });

        let mut cfg = PezoConfig::for_paths("test.db".into(), "state.json".into(), ".".into());
        cfg.gemini.api_key = Some("test-gemini-key".into());
        cfg.gemini.base_url = format!("http://{primary_addr}");
        cfg.nvidia.api_key = Some("test-nvidia-key".into());
        cfg.nvidia.base_url = format!("http://{secondary_addr}");

        let router = MultiLlmRouter::from_config(&cfg).unwrap();
        let resp = router
            .complete(LlmRequest {
                role: LlmRole::Planner,
                messages: vec![ChatMessage::user("Plan step 1")],
                temperature: 0.2,
                max_tokens: Some(64),
                provider_override: None,
                model_override: None,
                thinking: ThinkingEffort::High,
            })
            .await
            .unwrap();

        assert_eq!(resp.provider, ProviderKind::NvidiaNim);
        assert!(resp.fallback_used);
        assert_eq!(resp.content, "Fallback plan ready");
        assert_eq!(resp.thinking.as_deref(), Some("Analyzed with NVIDIA thinking"));

        let check = router.test_provider(ProviderKind::NvidiaNim, None).await;
        assert!(check.ok);
    }

    #[tokio::test]
    async fn anthropic_native_messages_thinking_and_key_test_work() {
        let anthropic_app = Router::new()
            .route(
                "/messages",
                post(|headers: axum::http::HeaderMap, Json(body): Json<Value>| async move {
                    assert_eq!(
                        headers.get("x-api-key").and_then(|v| v.to_str().ok()),
                        Some("sk-ant-test-key")
                    );
                    assert_eq!(
                        headers.get("anthropic-version").and_then(|v| v.to_str().ok()),
                        Some("2023-06-01")
                    );
                    assert_eq!(body["thinking"]["type"], "enabled");
                    Json(json!({
                        "content": [
                            { "type": "thinking", "thinking": "Reasoning in Claude extended thinking" },
                            { "type": "text", "text": "أهلاً من Claude!" }
                        ]
                    }))
                }),
            )
            .route(
                "/models",
                get(|headers: axum::http::HeaderMap| async move {
                    assert_eq!(
                        headers.get("x-api-key").and_then(|v| v.to_str().ok()),
                        Some("sk-ant-test-key")
                    );
                    Json(json!({ "data": [] }))
                }),
            );

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, anthropic_app).await.unwrap();
        });

        let mut cfg = PezoConfig::for_paths("test.db".into(), "state.json".into(), ".".into());
        cfg.anthropic.api_key = Some("sk-ant-test-key".into());
        cfg.anthropic.base_url = format!("http://{addr}");

        let router = MultiLlmRouter::from_config(&cfg).unwrap();
        let check = router.test_provider(ProviderKind::Anthropic, None).await;
        assert!(check.ok);

        let resp = router
            .complete(LlmRequest {
                role: LlmRole::Planner,
                messages: vec![
                    ChatMessage::system("You are Pezo"),
                    ChatMessage::user("مرحبا"),
                ],
                temperature: 0.3,
                max_tokens: Some(1024),
                provider_override: Some(ProviderKind::Anthropic),
                model_override: Some("claude-sonnet-4-20250514".into()),
                thinking: ThinkingEffort::High,
            })
            .await
            .unwrap();

        assert_eq!(resp.provider, ProviderKind::Anthropic);
        assert_eq!(resp.content, "أهلاً من Claude!");
        assert_eq!(
            resp.thinking.as_deref(),
            Some("Reasoning in Claude extended thinking")
        );
    }
}
