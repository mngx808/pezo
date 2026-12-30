use std::time::Duration;

use async_trait::async_trait;
use reqwest::StatusCode;
use serde::{Deserialize, Serialize};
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
    Mock,
}

impl std::fmt::Display for ProviderKind {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ProviderKind::Gemini => write!(f, "gemini"),
            ProviderKind::NvidiaNim => write!(f, "nvidia_nim"),
            ProviderKind::Mock => write!(f, "mock"),
        }
    }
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

#[derive(Debug, Clone)]
pub struct LlmRequest {
    pub role: LlmRole,
    pub messages: Vec<ChatMessage>,
    pub temperature: f32,
    pub max_tokens: Option<u32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LlmResponse {
    pub content: String,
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

/// Abstraction over LLM routing so tests can swap in deterministic mocks.
#[async_trait]
pub trait LlmClient: Send + Sync {
    async fn complete(&self, request: LlmRequest) -> Result<LlmResponse>;
    fn provider_statuses(&self) -> Vec<ProviderStatus>;
}

/// OpenAI-compatible Multi-LLM Router supporting Gemini API and NVIDIA NIM
/// with automatic quota/error fallback.
#[derive(Clone)]
pub struct MultiLlmRouter {
    http: reqwest::Client,
    gemini: ProviderConfig,
    nvidia: ProviderConfig,
}

#[derive(Serialize)]
struct OpenAiChatRequest<'a> {
    model: &'a str,
    messages: &'a [ChatMessage],
    temperature: f32,
    #[serde(skip_serializing_if = "Option::is_none")]
    max_tokens: Option<u32>,
}

#[derive(Deserialize)]
struct OpenAiChatResponse {
    choices: Vec<OpenAiChoice>,
}

#[derive(Deserialize)]
struct OpenAiChoice {
    message: OpenAiMessage,
}

#[derive(Deserialize)]
struct OpenAiMessage {
    content: Option<String>,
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
        })
    }

    fn route_order(&self, role: LlmRole) -> [(ProviderKind, &ProviderConfig); 2] {
        match role {
            LlmRole::Planner => [
                (ProviderKind::Gemini, &self.gemini),
                (ProviderKind::NvidiaNim, &self.nvidia),
            ],
            LlmRole::Coder => [
                (ProviderKind::NvidiaNim, &self.nvidia),
                (ProviderKind::Gemini, &self.gemini),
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
    ) -> Result<(String, String)> {
        let api_key = self.resolve_provider_key(kind, cfg).ok_or_else(|| {
            PezoError::Llm(format!("{kind} API key is not configured in .env"))
        })?;

        let model = match request.role {
            LlmRole::Planner => cfg.planner_model.as_str(),
            LlmRole::Coder => cfg.coder_model.as_str(),
        };

        let url = format!("{}/chat/completions", cfg.base_url.trim_end_matches('/'));
        let body = OpenAiChatRequest {
            model,
            messages: &request.messages,
            temperature: request.temperature,
            max_tokens: request.max_tokens,
        };

        let resp = self
            .http
            .post(&url)
            .bearer_auth(&api_key)
            .json(&body)
            .send()
            .await
            .map_err(|e| PezoError::Llm(format!("{kind} transport error: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let err_body = resp.text().await.unwrap_or_default();
            let preview: String = err_body.chars().take(240).collect();
            let kind_note = if status == StatusCode::TOO_MANY_REQUESTS {
                "quota/rate-limit (429)"
            } else {
                "HTTP error"
            };
            return Err(PezoError::Llm(format!(
                "{kind} {kind_note} [{status}]: {preview}"
            )));
        }

        let parsed: OpenAiChatResponse = resp
            .json()
            .await
            .map_err(|e| PezoError::Llm(format!("{kind} invalid JSON response: {e}")))?;

        let content = parsed
            .choices
            .into_iter()
            .next()
            .and_then(|c| c.message.content)
            .filter(|s| !s.trim().is_empty())
            .ok_or_else(|| PezoError::Llm(format!("{kind} returned empty completion")))?;

        Ok((content, model.to_string()))
    }
}

#[async_trait]
impl LlmClient for MultiLlmRouter {
    async fn complete(&self, request: LlmRequest) -> Result<LlmResponse> {
        let candidates = self.route_order(request.role);
        let mut errors = Vec::new();

        for (idx, (kind, cfg)) in candidates.iter().enumerate() {
            if self.resolve_provider_key(*kind, cfg).is_none() {
                errors.push(format!("{kind}: not configured"));
                continue;
            }
            match self.call_provider(*kind, cfg, &request).await {
                Ok((content, model)) => {
                    let fallback_used = idx > 0;
                    if fallback_used {
                        info!(provider = %kind, model = %model, "LLM fallback succeeded");
                    }
                    return Ok(LlmResponse {
                        content,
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

        Err(PezoError::Llm(format!(
            "all LLM providers failed for {:?}: {}",
            request.role,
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
        ]
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{http::StatusCode, routing::post, Json, Router};
    use serde_json::json;

    #[tokio::test]
    async fn falls_back_from_quota_limited_primary_to_secondary() {
        // Primary mock returns HTTP 429 (quota exhausted)
        let primary_app = Router::new().route(
            "/chat/completions",
            post(|| async { (StatusCode::TOO_MANY_REQUESTS, "rate limited") }),
        );
        let primary_listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let primary_addr = primary_listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(primary_listener, primary_app).await.unwrap();
        });

        // Fallback mock returns valid OpenAI-compatible response
        let secondary_app = Router::new().route(
            "/chat/completions",
            post(|| async {
                Json(json!({
                    "choices": [{
                        "message": { "content": "Fallback plan ready" }
                    }]
                }))
            }),
        );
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
            })
            .await
            .unwrap();

        assert_eq!(resp.provider, ProviderKind::NvidiaNim);
        assert!(resp.fallback_used);
        assert_eq!(resp.content, "Fallback plan ready");
    }
}
