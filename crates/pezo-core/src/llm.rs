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
    NvidiaNim,
    Groq,
    Mock,
}

impl std::fmt::Display for ProviderKind {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ProviderKind::Gemini => write!(f, "gemini"),
            ProviderKind::NvidiaNim => write!(f, "nvidia_nim"),
            ProviderKind::Groq => write!(f, "groq"),
            ProviderKind::Mock => write!(f, "mock"),
        }
    }
}

impl ProviderKind {
    pub fn from_str_opt(raw: &str) -> Option<Self> {
        match raw.trim().to_lowercase().as_str() {
            "gemini" | "google" => Some(ProviderKind::Gemini),
            "nvidia" | "nvidia_nim" | "nim" => Some(ProviderKind::NvidiaNim),
            "groq" => Some(ProviderKind::Groq),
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
    ]
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ChatMessage {
    pub role: String,
    pub content: String,
}

impl ChatMessage {
    pub fn system(content: impl Into<String>) -> Self {
        Self {
            role: "system".to_string(),
            content: content.into(),
        }
    }

    pub fn user(content: impl Into<String>) -> Self {
        Self {
            role: "user".to_string(),
            content: content.into(),
        }
    }

    pub fn assistant(content: impl Into<String>) -> Self {
        Self {
            role: "assistant".to_string(),
            content: content.into(),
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
}

/// OpenAI-compatible Multi-LLM Router supporting Gemini API, NVIDIA NIM, and Groq
/// with automatic quota/error fallback, custom model override, and Thinking/Reasoning controls.
#[derive(Clone)]
pub struct MultiLlmRouter {
    http: reqwest::Client,
    gemini: ProviderConfig,
    nvidia: ProviderConfig,
    groq: ProviderConfig,
}

impl MultiLlmRouter {
    pub fn from_config(config: &PezoConfig) -> Result<Self> {
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(config.llm_timeout_secs))
            .build()?;

        Ok(Self {
            http,
            gemini: config.gemini.clone(),
            nvidia: config.nvidia.clone(),
            groq: config.groq.clone(),
        })
    }

    fn config_for(&self, kind: ProviderKind) -> Option<&ProviderConfig> {
        match kind {
            ProviderKind::Gemini => Some(&self.gemini),
            ProviderKind::NvidiaNim => Some(&self.nvidia),
            ProviderKind::Groq => Some(&self.groq),
            ProviderKind::Mock => None,
        }
    }

    fn route_order(&self, request: &LlmRequest) -> Vec<(ProviderKind, &ProviderConfig)> {
        if let Some(preferred) = request.provider_override {
            let mut order = Vec::new();
            if let Some(cfg) = self.config_for(preferred) {
                order.push((preferred, cfg));
            }
            for fallback in [ProviderKind::Gemini, ProviderKind::NvidiaNim, ProviderKind::Groq] {
                if fallback != preferred {
                    if let Some(cfg) = self.config_for(fallback) {
                        order.push((fallback, cfg));
                    }
                }
            }
            return order;
        }

        match request.role {
            LlmRole::Planner => vec![
                (ProviderKind::Gemini, &self.gemini),
                (ProviderKind::NvidiaNim, &self.nvidia),
                (ProviderKind::Groq, &self.groq),
            ],
            LlmRole::Coder => vec![
                (ProviderKind::NvidiaNim, &self.nvidia),
                (ProviderKind::Gemini, &self.gemini),
                (ProviderKind::Groq, &self.groq),
            ],
        }
    }

    fn resolve_provider_key(&self, kind: ProviderKind, cfg: &ProviderConfig) -> Option<String> {
        cfg.api_key
            .as_deref()
            .map(str::trim)
            .filter(|k| !k.is_empty())
            .map(str::to_string)
            .or_else(|| {
                let env_name = match kind {
                    ProviderKind::Gemini => "GEMINI_API_KEY",
                    ProviderKind::NvidiaNim => "NVIDIA_API_KEY",
                    ProviderKind::Groq => "GROQ_API_KEY",
                    ProviderKind::Mock => return None,
                };
                std::env::var(env_name)
                    .ok()
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty())
            })
    }

    async fn call_provider(
        &self,
        kind: ProviderKind,
        cfg: &ProviderConfig,
        request: &LlmRequest,
        use_model_override: bool,
    ) -> Result<(String, Option<String>, String)> {
        let api_key = self.resolve_provider_key(kind, cfg).ok_or_else(|| {
            PezoError::Llm(format!("{kind} API key is not configured — add it in Keys settings"))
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

        let url = format!("{}/chat/completions", cfg.base_url.trim_end_matches('/'));
        let mut body = json!({
            "model": model,
            "messages": request.messages,
            "temperature": request.temperature,
        });
        if let Some(mt) = request.max_tokens {
            body["max_tokens"] = json!(mt);
        }

        // Wire Thinking / Reasoning Effort to each provider's reasoning controls.
        match (kind, request.thinking) {
            (ProviderKind::Gemini | ProviderKind::Groq, ThinkingEffort::Off) => {}
            (ProviderKind::Gemini | ProviderKind::Groq, effort) => {
                body["reasoning_effort"] = json!(effort.as_str());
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

        let resp = self
            .http
            .post(&url)
            .bearer_auth(&api_key)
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
                "No LLM API key configured yet. Open Keys settings and add GEMINI_API_KEY, NVIDIA_API_KEY, or GROQ_API_KEY.".into(),
            ));
        }

        Err(PezoError::Llm(format!(
            "All configured LLM providers failed: {}",
            errors.join(" | ")
        )))
    }

    fn provider_statuses(&self) -> Vec<ProviderStatus> {
        vec![
            ProviderStatus {
                provider: ProviderKind::Gemini,
                configured: self
                    .resolve_provider_key(ProviderKind::Gemini, &self.gemini)
                    .is_some(),
                base_url: self.gemini.base_url.clone(),
                planner_model: self.gemini.planner_model.clone(),
                coder_model: self.gemini.coder_model.clone(),
            },
            ProviderStatus {
                provider: ProviderKind::NvidiaNim,
                configured: self
                    .resolve_provider_key(ProviderKind::NvidiaNim, &self.nvidia)
                    .is_some(),
                base_url: self.nvidia.base_url.clone(),
                planner_model: self.nvidia.planner_model.clone(),
                coder_model: self.nvidia.coder_model.clone(),
            },
            ProviderStatus {
                provider: ProviderKind::Groq,
                configured: self
                    .resolve_provider_key(ProviderKind::Groq, &self.groq)
                    .is_some(),
                base_url: self.groq.base_url.clone(),
                planner_model: self.groq.planner_model.clone(),
                coder_model: self.groq.coder_model.clone(),
            },
        ]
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

        // Lightweight `/models` auth check (0 tokens billed!)
        let url = format!("{}/models", cfg.base_url.trim_end_matches('/'));
        match self.http.get(&url).bearer_auth(&api_key).send().await {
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
}
