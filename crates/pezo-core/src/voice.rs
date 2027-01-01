use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use chrono::{DateTime, SecondsFormat, Utc};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};
use uuid::Uuid;

use crate::config::PezoConfig;
use crate::error::{PezoError, Result};

const EDGE_TRUSTED_CLIENT_TOKEN: &str = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
const EDGE_SEC_MS_GEC_VERSION: &str = "2-143.0.3650.75";
const EDGE_TOKEN_PREFIX: &str = "Copyright (C) Microsoft Corporation. All rights reserved.";
const EDGE_WS_BASE: &str =
    "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1";
const MAX_EDGE_CHUNK_CHARS: usize = 1200;

pub const DEFAULT_AR_EG_FEMALE_VOICE: &str = "ar-EG-SalmaNeural";
pub const DEFAULT_AR_EG_MALE_VOICE: &str = "ar-EG-ShakerNeural";
pub const DEFAULT_AR_SA_FEMALE_VOICE: &str = "ar-SA-ZariyahNeural";
pub const DEFAULT_AR_SA_MALE_VOICE: &str = "ar-SA-HamedNeural";
pub const DEFAULT_EN_US_FEMALE_VOICE: &str = "en-US-AriaNeural";
pub const DEFAULT_EN_US_MALE_VOICE: &str = "en-US-GuyNeural";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct EdgeVoiceSpec {
    pub id: String,
    pub label_ar: String,
    pub label_en: String,
    pub locale: String,
    pub gender: String,
}

pub fn supported_edge_voices() -> Vec<EdgeVoiceSpec> {
    vec![
        EdgeVoiceSpec {
            id: DEFAULT_AR_EG_FEMALE_VOICE.into(),
            label_ar: "سلمى (مصري)".into(),
            label_en: "Salma (Egyptian Arabic)".into(),
            locale: "ar-EG".into(),
            gender: "female".into(),
        },
        EdgeVoiceSpec {
            id: DEFAULT_AR_EG_MALE_VOICE.into(),
            label_ar: "شاكر (مصري)".into(),
            label_en: "Shaker (Egyptian Arabic)".into(),
            locale: "ar-EG".into(),
            gender: "male".into(),
        },
        EdgeVoiceSpec {
            id: DEFAULT_AR_SA_FEMALE_VOICE.into(),
            label_ar: "زارية (خليجي)".into(),
            label_en: "Zariyah (Saudi Arabic)".into(),
            locale: "ar-SA".into(),
            gender: "female".into(),
        },
        EdgeVoiceSpec {
            id: DEFAULT_AR_SA_MALE_VOICE.into(),
            label_ar: "حامد (خليجي)".into(),
            label_en: "Hamed (Saudi Arabic)".into(),
            locale: "ar-SA".into(),
            gender: "male".into(),
        },
        EdgeVoiceSpec {
            id: DEFAULT_EN_US_FEMALE_VOICE.into(),
            label_ar: "Aria (إنجليزي)".into(),
            label_en: "Aria (English US)".into(),
            locale: "en-US".into(),
            gender: "female".into(),
        },
        EdgeVoiceSpec {
            id: DEFAULT_EN_US_MALE_VOICE.into(),
            label_ar: "Guy (إنجليزي)".into(),
            label_en: "Guy (English US)".into(),
            locale: "en-US".into(),
            gender: "male".into(),
        },
    ]
}

/// Maps the requested display/config voice ID to Microsoft Edge TTS's real wire name.
pub fn normalize_edge_wire_voice(voice: &str) -> String {
    let trimmed = voice.trim();
    if trimmed.eq_ignore_ascii_case("ar-eg-shakerneural") {
        "ar-EG-ShakirNeural".to_string()
    } else {
        trimmed.to_string()
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum VoiceProvider {
    EdgeNeural,
    GeminiTts,
    GeminiStt,
    GroqWhisper,
}

impl std::fmt::Display for VoiceProvider {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            VoiceProvider::EdgeNeural => write!(f, "edge_neural"),
            VoiceProvider::GeminiTts => write!(f, "gemini_tts"),
            VoiceProvider::GeminiStt => write!(f, "gemini_stt"),
            VoiceProvider::GroqWhisper => write!(f, "groq_whisper"),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TtsRequest {
    pub text: String,
    #[serde(default)]
    pub voice: Option<String>,
    #[serde(default = "default_rate")]
    pub rate: String,
    #[serde(default = "default_pitch")]
    pub pitch: String,
}

fn default_rate() -> String {
    "+0%".to_string()
}

fn default_pitch() -> String {
    "+0Hz".to_string()
}

#[derive(Debug, Clone)]
pub struct TtsResult {
    pub audio_bytes: Vec<u8>,
    pub content_type: String,
    pub provider: VoiceProvider,
    pub voice: String,
    pub fallback_used: bool,
}

#[derive(Debug, Clone)]
pub struct SttRequest {
    pub audio_bytes: Vec<u8>,
    pub mime_type: String,
    pub filename: String,
    pub language_hint: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SttResult {
    pub text: String,
    pub provider: VoiceProvider,
    pub model: String,
    pub fallback_used: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VoiceStatus {
    pub default_tts_voice: String,
    pub edge_neural_enabled: bool,
    pub edge_token_scheme: String,
    pub gemini_voice_configured: bool,
    pub groq_whisper_configured: bool,
    pub supported_default_voices: Vec<String>,
    pub voices: Vec<EdgeVoiceSpec>,
}

/// Lightweight bilingual (Arabic + English) Voice Engine with zero local model bloat:
/// - TTS: Microsoft Edge Neural TTS (`Sec-MS-GEC` V2, `ar-EG-SalmaNeural` / `en-US-AriaNeural`)
///   with clock-skew retry, Markdown/code cleaning, long-text chunking -> Gemini TTS fallback
/// - STT: Gemini API audio transcription -> Groq Whisper fallback
#[derive(Clone)]
pub struct VoiceEngine {
    http: reqwest::Client,
    edge_ws_base: String,
    default_tts_voice: String,
    gemini_api_key: Option<String>,
    gemini_native_base_url: String,
    gemini_tts_model: String,
    gemini_tts_voice: String,
    gemini_stt_model: String,
    groq_api_key: Option<String>,
    groq_base_url: String,
    groq_whisper_model: String,
    timeout: Duration,
}

impl VoiceEngine {
    pub fn from_config(cfg: &PezoConfig) -> Result<Self> {
        let timeout = Duration::from_secs(cfg.voice.timeout_secs.clamp(10, 120));
        let http = reqwest::Client::builder()
            .timeout(timeout)
            .user_agent(concat!("pezo-core/", env!("CARGO_PKG_VERSION")))
            .build()?;

        Ok(Self {
            http,
            edge_ws_base: EDGE_WS_BASE.to_string(),
            default_tts_voice: cfg.voice.default_tts_voice.clone(),
            gemini_api_key: cfg.gemini.api_key.clone(),
            gemini_native_base_url: cfg.voice.gemini_native_base_url.clone(),
            gemini_tts_model: cfg.voice.gemini_tts_model.clone(),
            gemini_tts_voice: cfg.voice.gemini_tts_voice.clone(),
            gemini_stt_model: cfg.voice.gemini_stt_model.clone(),
            groq_api_key: cfg.voice.groq_api_key.clone(),
            groq_base_url: cfg.voice.groq_base_url.clone(),
            groq_whisper_model: cfg.voice.groq_whisper_model.clone(),
            timeout,
        })
    }

    fn resolve_gemini_key(&self) -> Option<String> {
        std::env::var("GEMINI_API_KEY")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .or_else(|| {
                self.gemini_api_key
                    .as_deref()
                    .map(str::trim)
                    .filter(|k| !k.is_empty())
                    .map(str::to_string)
            })
    }

    fn resolve_groq_key(&self) -> Option<String> {
        std::env::var("GROQ_API_KEY")
            .ok()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .or_else(|| {
                self.groq_api_key
                    .as_deref()
                    .map(str::trim)
                    .filter(|k| !k.is_empty())
                    .map(str::to_string)
            })
    }

    pub fn status(&self) -> VoiceStatus {
        let voices = supported_edge_voices();
        VoiceStatus {
            default_tts_voice: self.default_tts_voice.clone(),
            edge_neural_enabled: true,
            edge_token_scheme: EDGE_SEC_MS_GEC_VERSION.to_string(),
            gemini_voice_configured: self.resolve_gemini_key().is_some(),
            groq_whisper_configured: self.resolve_groq_key().is_some(),
            supported_default_voices: voices.iter().map(|v| v.id.clone()).collect(),
            voices,
        }
    }

    /// Synthesizes Arabic/English speech using Microsoft Edge Neural TTS (V2 DRM token)
    /// with aggressive Markdown/path cleaning, automatic voice selection, seamless chunking,
    /// ID3v2 header stripping between chunks, and Gemini TTS fallback.
    pub async fn synthesize(&self, req: &TtsRequest) -> Result<TtsResult> {
        let cleaned = clean_text_for_speech(&req.text);
        let text = cleaned.trim().to_string();
        if text.is_empty() {
            return Err(PezoError::Voice("TTS text cannot be empty after sanitization".into()));
        }

        let has_arabic = text.chars().any(|c| ('\u{0600}'..='\u{06FF}').contains(&c));
        let voice = match req.voice.as_deref().map(str::trim).filter(|v| !v.is_empty()) {
            Some(v) if !v.eq_ignore_ascii_case("auto") => v.to_string(),
            _ => {
                if has_arabic {
                    self.default_tts_voice.clone()
                } else {
                    DEFAULT_EN_US_FEMALE_VOICE.to_string()
                }
            }
        };

        let chunks = split_speech_chunks(&text, MAX_EDGE_CHUNK_CHARS);
        let mut combined_audio = Vec::new();
        let mut edge_failure: Option<PezoError> = None;
        for (idx, chunk) in chunks.iter().enumerate() {
            let mut chunk_res = self
                .synthesize_edge_neural(chunk, &voice, &req.rate, &req.pitch)
                .await;
            if chunk_res.is_err() {
                // One automatic retry per chunk on transient WebSocket drop
                chunk_res = self
                    .synthesize_edge_neural(chunk, &voice, &req.rate, &req.pitch)
                    .await;
            }
            match chunk_res {
                Ok(bytes) => {
                    let slice = if idx > 0 {
                        strip_leading_id3v2(&bytes)
                    } else {
                        bytes.as_slice()
                    };
                    combined_audio.extend_from_slice(slice);
                }
                Err(err) => {
                    edge_failure = Some(err);
                    break;
                }
            }
        }

        if edge_failure.is_none() && !combined_audio.is_empty() {
            info!(
                provider = "edge_neural",
                %voice,
                chunks = chunks.len(),
                bytes = combined_audio.len(),
                "TTS succeeded"
            );
            return Ok(TtsResult {
                audio_bytes: combined_audio,
                content_type: "audio/mpeg".to_string(),
                provider: VoiceProvider::EdgeNeural,
                voice,
                fallback_used: false,
            });
        }

        let edge_err = edge_failure.unwrap_or_else(|| PezoError::Voice("Edge TTS returned 0 bytes".into()));
        warn!(error = %edge_err, "Edge Neural TTS failed; attempting Gemini TTS fallback");
        match self.synthesize_gemini_tts(&text).await {
            Ok((audio_bytes, content_type)) => {
                info!(provider = "gemini_tts", bytes = audio_bytes.len(), "Gemini TTS fallback succeeded");
                Ok(TtsResult {
                    audio_bytes,
                    content_type,
                    provider: VoiceProvider::GeminiTts,
                    voice: self.gemini_tts_voice.clone(),
                    fallback_used: true,
                })
            }
            Err(gemini_err) => Err(PezoError::Voice(format!(
                "all TTS providers failed: edge_neural=({edge_err}) | gemini_tts=({gemini_err})"
            ))),
        }
    }

    /// Transcribes bilingual Arabic + English audio via Gemini API with automatic Groq Whisper fallback.
    pub async fn transcribe(&self, req: &SttRequest) -> Result<SttResult> {
        if req.audio_bytes.is_empty() {
            return Err(PezoError::Voice("STT audio payload is empty".into()));
        }

        let mut errors = Vec::new();

        // Primary: Gemini API multimodal audio transcription
        if self.resolve_gemini_key().is_some() {
            match self.transcribe_gemini(req).await {
                Ok(text) => {
                    return Ok(SttResult {
                        text,
                        provider: VoiceProvider::GeminiStt,
                        model: self.gemini_stt_model.clone(),
                        fallback_used: false,
                    });
                }
                Err(err) => {
                    warn!(error = %err, "Gemini STT failed; trying Groq Whisper fallback");
                    errors.push(format!("gemini_stt=({err})"));
                }
            }
        } else {
            errors.push("gemini_stt=(GEMINI_API_KEY not configured)".to_string());
        }

        // Fallback: Groq Whisper (`whisper-large-v3-turbo`)
        if self.resolve_groq_key().is_some() {
            match self.transcribe_groq_whisper(req).await {
                Ok(text) => {
                    return Ok(SttResult {
                        text,
                        provider: VoiceProvider::GroqWhisper,
                        model: self.groq_whisper_model.clone(),
                        fallback_used: true,
                    });
                }
                Err(err) => {
                    errors.push(format!("groq_whisper=({err})"));
                }
            }
        } else {
            errors.push("groq_whisper=(GROQ_API_KEY not configured)".to_string());
        }

        Err(PezoError::Voice(format!(
            "all STT providers failed: {}",
            errors.join(" | ")
        )))
    }

    async fn connect_edge_ws(&self, unix_secs: u64) -> std::result::Result<(
        tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>,
        String,
    ), (PezoError, Option<i64>)> {
        let conn_id = Uuid::new_v4().simple().to_string();
        let muid = Uuid::new_v4().simple().to_string().to_uppercase();
        let gec = generate_sec_ms_gec(unix_secs);
        let gec_version = std::env::var("PEZO_EDGE_SEC_MS_GEC_VERSION")
            .ok()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| EDGE_SEC_MS_GEC_VERSION.to_string());
        let ws_url = format!(
            "{}?TrustedClientToken={}&ConnectionId={}&Sec-MS-GEC={}&Sec-MS-GEC-Version={}",
            self.edge_ws_base, EDGE_TRUSTED_CLIENT_TOKEN, conn_id, gec, gec_version
        );

        let mut request = ws_url
            .into_client_request()
            .map_err(|e| (PezoError::Voice(format!("invalid Edge TTS WS URL: {e}")), None))?;

        let headers = request.headers_mut();
        headers.insert(
            "Origin",
            HeaderValue::from_static("chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"),
        );
        headers.insert(
            "User-Agent",
            HeaderValue::from_static(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0",
            ),
        );
        headers.insert(
            "Accept-Encoding",
            HeaderValue::from_static("gzip, deflate, br, zstd"),
        );
        headers.insert(
            "Accept-Language",
            HeaderValue::from_static("en-US,en;q=0.9"),
        );
        if let Ok(cookie_val) = HeaderValue::from_str(&format!("muid={muid};")) {
            headers.insert("Cookie", cookie_val);
        }
        headers.insert("Pragma", HeaderValue::from_static("no-cache"));
        headers.insert("Cache-Control", HeaderValue::from_static("no-cache"));

        match tokio::time::timeout(self.timeout, tokio_tungstenite::connect_async(request)).await {
            Ok(Ok((ws, _))) => Ok((ws, conn_id)),
            Ok(Err(e)) => {
                let mut skew: Option<i64> = None;
                if let tokio_tungstenite::tungstenite::Error::Http(ref resp) = e {
                    if resp.status().as_u16() == 403 {
                        if let Some(date_hdr) = resp.headers().get("date").and_then(|v| v.to_str().ok()) {
                            if let Ok(server_dt) = DateTime::parse_from_rfc2822(date_hdr) {
                                let server_secs = server_dt.timestamp();
                                skew = Some(server_secs - (unix_secs as i64));
                            }
                        }
                    }
                }
                Err((PezoError::Voice(format!("Edge TTS WebSocket connect failed: {e}")), skew))
            }
            Err(_) => Err((PezoError::Voice("Edge TTS WebSocket connect timed out".into()), None)),
        }
    }

    async fn synthesize_edge_neural(
        &self,
        text: &str,
        voice: &str,
        rate: &str,
        pitch: &str,
    ) -> Result<Vec<u8>> {
        let now_secs = current_unix_secs();
        let (mut ws, conn_id) = match self.connect_edge_ws(now_secs).await {
            Ok(pair) => pair,
            Err((err, Some(skew))) if skew.abs() > 1 => {
                let adjusted = (now_secs as i64 + skew).max(0) as u64;
                warn!(skew_secs = skew, "Edge TTS 403 clock skew detected; retrying once with server time");
                self.connect_edge_ws(adjusted).await.map_err(|(e2, _)| e2).or(Err(err))?
            }
            Err((err, _)) => return Err(err),
        };

        let timestamp = Utc::now().to_rfc3339_opts(SecondsFormat::Millis, true);

        let speech_config = format!(
            "X-Timestamp:{timestamp}\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n{{\"context\":{{\"synthesis\":{{\"audio\":{{\"metadataoptions\":{{\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"false\"}},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}}}}}"
        );
        ws.send(Message::Text(speech_config.into()))
            .await
            .map_err(|e| PezoError::Voice(format!("Edge TTS failed sending speech.config: {e}")))?;

        let wire_voice = normalize_edge_wire_voice(voice);
        let lang = voice_locale(&wire_voice);
        let escaped_text = xml_escape(text);
        let escaped_voice = xml_escape(&wire_voice);
        let escaped_rate = xml_escape(normalize_signed_param(rate, "0%"));
        let escaped_pitch = xml_escape(normalize_signed_param(pitch, "0Hz"));
        let ssml_msg = format!(
            "X-RequestId:{conn_id}\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:{timestamp}\r\nPath:ssml\r\n\r\n<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='{lang}'><voice name='{escaped_voice}'><prosody pitch='{escaped_pitch}' rate='{escaped_rate}' volume='+0%'>{escaped_text}</prosody></voice></speak>"
        );
        ws.send(Message::Text(ssml_msg.into()))
            .await
            .map_err(|e| PezoError::Voice(format!("Edge TTS failed sending SSML: {e}")))?;

        let mut audio_out: Vec<u8> = Vec::new();
        let deadline = tokio::time::Instant::now() + self.timeout;

        loop {
            let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
            if remaining.is_zero() {
                return Err(PezoError::Voice("Edge TTS timed out waiting for audio stream".into()));
            }
            let next = tokio::time::timeout(remaining, ws.next())
                .await
                .map_err(|_| PezoError::Voice("Edge TTS stream read timed out".into()))?;

            match next {
                Some(Ok(Message::Binary(bin))) => {
                    if bin.len() >= 2 {
                        let header_len = u16::from_be_bytes([bin[0], bin[1]]) as usize;
                        let payload_start = 2 + header_len;
                        if payload_start <= bin.len() {
                            let header_str = String::from_utf8_lossy(&bin[2..payload_start]);
                            if header_str.contains("Path:audio") {
                                audio_out.extend_from_slice(&bin[payload_start..]);
                            }
                        }
                    }
                }
                Some(Ok(Message::Text(txt))) => {
                    if txt.contains("Path:turn.end") {
                        break;
                    }
                }
                Some(Ok(Message::Close(_))) | None => break,
                Some(Err(e)) => {
                    return Err(PezoError::Voice(format!("Edge TTS stream error: {e}")));
                }
                _ => {}
            }
        }

        let _ = ws.close(None).await;

        if audio_out.is_empty() {
            return Err(PezoError::Voice("Edge TTS returned 0 audio bytes".into()));
        }
        Ok(audio_out)
    }

    async fn synthesize_gemini_tts(&self, text: &str) -> Result<(Vec<u8>, String)> {
        let api_key = self
            .resolve_gemini_key()
            .ok_or_else(|| PezoError::Voice("GEMINI_API_KEY not configured for TTS fallback".into()))?;

        let url = format!(
            "{}/models/{}:generateContent",
            self.gemini_native_base_url.trim_end_matches('/'),
            self.gemini_tts_model
        );

        let body = json!({
            "contents": [{ "parts": [{ "text": text }] }],
            "generationConfig": {
                "responseModalities": ["AUDIO"],
                "speechConfig": {
                    "voiceConfig": {
                        "prebuiltVoiceConfig": {
                            "voiceName": self.gemini_tts_voice
                        }
                    }
                }
            }
        });

        let resp = self
            .http
            .post(&url)
            .header("x-goog-api-key", &api_key)
            .json(&body)
            .send()
            .await
            .map_err(|e| PezoError::Voice(format!("Gemini TTS transport error: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let preview: String = resp.text().await.unwrap_or_default().chars().take(240).collect();
            return Err(PezoError::Voice(format!(
                "Gemini TTS HTTP {status}: {preview}"
            )));
        }

        let parsed: Value = resp
            .json()
            .await
            .map_err(|e| PezoError::Voice(format!("invalid Gemini TTS JSON: {e}")))?;

        let inline = parsed["candidates"][0]["content"]["parts"]
            .as_array()
            .and_then(|parts| parts.iter().find_map(|p| p.get("inlineData")))
            .ok_or_else(|| PezoError::Voice("Gemini TTS response missing inlineData audio".into()))?;

        let b64 = inline["data"]
            .as_str()
            .ok_or_else(|| PezoError::Voice("Gemini TTS inlineData missing base64 data".into()))?;
        let mime = inline["mimeType"].as_str().unwrap_or("audio/pcm");

        let raw = base64::engine::general_purpose::STANDARD
            .decode(b64)
            .map_err(|e| PezoError::Voice(format!("invalid Gemini TTS base64: {e}")))?;

        if mime.contains("pcm") || mime.contains("L16") {
            let wav = wrap_pcm16_as_wav(&raw, 24_000, 1);
            Ok((wav, "audio/wav".to_string()))
        } else {
            Ok((raw, mime.to_string()))
        }
    }

    async fn transcribe_gemini(&self, req: &SttRequest) -> Result<String> {
        let api_key = self
            .resolve_gemini_key()
            .ok_or_else(|| PezoError::Voice("GEMINI_API_KEY not configured".into()))?;

        let url = format!(
            "{}/models/{}:generateContent",
            self.gemini_native_base_url.trim_end_matches('/'),
            self.gemini_stt_model
        );

        let b64 = base64::engine::general_purpose::STANDARD.encode(&req.audio_bytes);
        let hint = req
            .language_hint
            .as_deref()
            .unwrap_or("Arabic (including Egyptian Arabic) and English");

        let prompt = format!(
            "Transcribe the attached audio accurately in its original spoken language ({hint}). Preserve natural Arabic/English code-switching without translating. Return ONLY the clean transcription text."
        );

        let body = json!({
            "contents": [{
                "parts": [
                    { "text": prompt },
                    { "inlineData": { "mimeType": req.mime_type, "data": b64 } }
                ]
            }],
            "generationConfig": { "temperature": 0.0 }
        });

        let resp = self
            .http
            .post(&url)
            .header("x-goog-api-key", &api_key)
            .json(&body)
            .send()
            .await
            .map_err(|e| PezoError::Voice(format!("Gemini STT transport error: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let preview: String = resp.text().await.unwrap_or_default().chars().take(240).collect();
            return Err(PezoError::Voice(format!(
                "Gemini STT HTTP {status}: {preview}"
            )));
        }

        let parsed: Value = resp
            .json()
            .await
            .map_err(|e| PezoError::Voice(format!("invalid Gemini STT JSON: {e}")))?;

        let transcript = parsed["candidates"][0]["content"]["parts"][0]["text"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| PezoError::Voice("Gemini STT returned empty transcript".into()))?;

        Ok(transcript.to_string())
    }

    async fn transcribe_groq_whisper(&self, req: &SttRequest) -> Result<String> {
        let api_key = self
            .resolve_groq_key()
            .ok_or_else(|| PezoError::Voice("GROQ_API_KEY not configured".into()))?;

        let url = format!("{}/audio/transcriptions", self.groq_base_url.trim_end_matches('/'));
        let file_part = reqwest::multipart::Part::bytes(req.audio_bytes.clone())
            .file_name(req.filename.clone())
            .mime_str(&req.mime_type)
            .map_err(|e| PezoError::Voice(format!("invalid audio mime type: {e}")))?;

        let mut form = reqwest::multipart::Form::new()
            .part("file", file_part)
            .text("model", self.groq_whisper_model.clone())
            .text("response_format", "json")
            .text("prompt", "Bilingual Egyptian Arabic and English speech.");

        if let Some(ref lang) = req.language_hint {
            let trimmed = lang.trim();
            if trimmed.len() == 2 {
                form = form.text("language", trimmed.to_lowercase());
            }
        }

        let resp = self
            .http
            .post(&url)
            .bearer_auth(api_key)
            .multipart(form)
            .send()
            .await
            .map_err(|e| PezoError::Voice(format!("Groq Whisper transport error: {e}")))?;

        let status = resp.status();
        if !status.is_success() {
            let preview: String = resp.text().await.unwrap_or_default().chars().take(240).collect();
            return Err(PezoError::Voice(format!(
                "Groq Whisper HTTP {status}: {preview}"
            )));
        }

        let parsed: Value = resp
            .json()
            .await
            .map_err(|e| PezoError::Voice(format!("invalid Groq Whisper JSON: {e}")))?;

        let text = parsed["text"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| PezoError::Voice("Groq Whisper returned empty text".into()))?;

        Ok(text.to_string())
    }
}

fn current_unix_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn swap_term(word: u32, key: u32, abc: [u32; 3]) -> u32 {
    let sum = word.wrapping_mul(key).wrapping_add(word.rotate_left(16).wrapping_mul(abc[0]));
    let prod = sum.rotate_left(16).wrapping_mul(abc[1]);
    prod.rotate_left(16).wrapping_mul(abc[2]).wrapping_add(prod)
}

fn mix_term(mut value: u32, mults: [u32; 4]) -> u32 {
    for m in mults {
        value = value.rotate_left(16).wrapping_mul(m);
    }
    value
}

fn sec_ms_gec_v2_checksum(message: &[u8], digest: &[u8]) -> [u8; 8] {
    let first_key = u32::from_le_bytes([digest[0], digest[1], digest[2], digest[3]]) | 1;
    let second_key = u32::from_le_bytes([digest[4], digest[5], digest[6], digest[7]]) | 1;
    let pad_len = message.len().div_ceil(8) * 8;
    let mut padded = Vec::with_capacity(pad_len);
    padded.extend_from_slice(message);
    padded.resize(pad_len, 0);

    let mut swap_sum = 0u32;
    let mut last_swap = 0u32;
    let mut mix = 0u32;
    let mut mix_sum = 0u32;

    for chunk in padded.chunks_exact(8) {
        let w1 = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]);
        let w2 = u32::from_le_bytes([chunk[4], chunk[5], chunk[6], chunk[7]]);
        let s1 = swap_term(w1, first_key, [0xef0569fb, 0x76f50f34, 0xc3efea97]);
        last_swap = swap_term(w2, second_key, [0xc31713db, 0x1881ce3c, 0x35bd1ec9]);
        swap_sum = swap_sum.wrapping_add(s1).wrapping_add(last_swap);

        mix = mix_term(
            mix.wrapping_add(w1).wrapping_mul(first_key),
            [0xcf98b111, 0x87085b9f, 0x12ceb96d, 0x257e1d83],
        );
        mix_sum = mix_sum.wrapping_add(mix);

        mix = mix_term(
            mix.wrapping_add(w2).wrapping_mul(second_key),
            [0xa27416f5, 0xd38396ff, 0x7c932b89, 0xbfa49f69],
        );
        mix_sum = mix_sum.wrapping_add(mix);
    }

    let mut out = [0u8; 8];
    out[0..4].copy_from_slice(&(last_swap ^ mix).to_le_bytes());
    out[4..8].copy_from_slice(&(swap_sum ^ mix_sum).to_le_bytes());
    out
}

/// Generates Microsoft Edge ReadAloud `Sec-MS-GEC` V2 token (`<16-HEX>-<64-HEX>`, 81 chars uppercase).
pub fn generate_sec_ms_gec(unix_secs: u64) -> String {
    const WIN_EPOCH_OFFSET: u64 = 11_644_473_600;
    let mut ticks = unix_secs.saturating_add(WIN_EPOCH_OFFSET);
    ticks -= ticks % 300;
    let filetime_100ns = (ticks as u128) * 10_000_000u128;
    let message = format!("{EDGE_TOKEN_PREFIX}{filetime_100ns}{EDGE_TRUSTED_CLIENT_TOKEN}");
    let digest = Sha256::digest(message.as_bytes());
    let checksum = sec_ms_gec_v2_checksum(message.as_bytes(), &digest);

    let mut out = String::with_capacity(81);
    for b in checksum {
        out.push_str(&format!("{b:02X}"));
    }
    out.push('-');
    for b in digest {
        out.push_str(&format!("{b:02X}"));
    }
    out
}

/// Strips leading ID3v2 metadata tag when concatenating subsequent MP3 chunks so playback is gapless.
pub fn strip_leading_id3v2(bytes: &[u8]) -> &[u8] {
    if bytes.len() >= 10 && &bytes[0..3] == b"ID3" {
        let size = ((bytes[6] as usize & 0x7F) << 21)
            | ((bytes[7] as usize & 0x7F) << 14)
            | ((bytes[8] as usize & 0x7F) << 7)
            | (bytes[9] as usize & 0x7F);
        let total = 10 + size;
        if total < bytes.len() {
            return &bytes[total..];
        }
    }
    bytes
}

fn is_raw_path_token(raw_word: &str) -> bool {
    let trimmed = raw_word.trim_matches(|c: char| {
        matches!(c, '`' | '(' | ')' | '[' | ']' | '{' | '}' | '"' | '\'' | ',' | ';' | ':' | '!' | '?' | '،' | '؛' | '؟')
    });
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_lowercase();
    if lower.starts_with("http://")
        || lower.starts_with("https://")
        || lower.starts_with("file://")
        || lower.starts_with("www.")
    {
        return true;
    }
    // Unix absolute paths (/home/..., /data/..., /usr/..., etc.)
    if trimmed.starts_with('/') && trimmed.len() > 2 && trimmed[1..].contains('/') {
        return true;
    }
    // Windows absolute paths (C:\... or D:\...)
    if trimmed.len() >= 4
        && trimmed.as_bytes()[0].is_ascii_alphabetic()
        && trimmed.as_bytes()[1] == b':'
        && (trimmed.as_bytes()[2] == b'\\' || trimmed.as_bytes()[2] == b'/')
    {
        return true;
    }
    // Repo/relative paths (crates/..., android/..., src/..., docs/..., etc.)
    const REPO_PREFIXES: &[&str] = &[
        "crates/", "android/", "src/", "docs/", "registry/", ".github/", "app/", "target/", "./", "../",
    ];
    if REPO_PREFIXES.iter().any(|p| lower.starts_with(p)) {
        return true;
    }
    // Any ASCII slash-separated path ending with a common code/config/binary extension
    const FILE_EXTS: &[&str] = &[
        ".rs", ".kt", ".xml", ".json", ".md", ".toml", ".py", ".js", ".ts", ".java",
        ".gradle", ".kts", ".yml", ".yaml", ".so", ".apk", ".db", ".sh", ".txt", ".cfg",
        ".env", ".lock", ".pem",
    ];
    if (trimmed.contains('/') || trimmed.contains('\\'))
        && trimmed.is_ascii()
        && FILE_EXTS.iter().any(|ext| lower.ends_with(ext))
    {
        return true;
    }
    false
}

/// Strips fenced code blocks, `<pezo_tool>` tags, Markdown syntax (`###`, `**`, `---`),
/// raw URLs, and filesystem/repository paths (`/home/...`, `crates/...`) so TTS sounds natural.
pub fn clean_text_for_speech(raw: &str) -> String {
    let mut s = raw.to_string();

    // Remove <pezo_tool>...</pezo_tool> blocks
    while let Some(start) = s.find("<pezo_tool>") {
        if let Some(rel_end) = s[start..].find("</pezo_tool>") {
            s.replace_range(start..start + rel_end + "</pezo_tool>".len(), " ");
        } else {
            s.truncate(start);
            break;
        }
    }

    // Remove fenced code blocks ```...```
    while let Some(start) = s.find("```") {
        let after = start + 3;
        if let Some(rel_end) = s[after..].find("```") {
            s.replace_range(start..after + rel_end + 3, " ");
        } else {
            s.truncate(start);
            break;
        }
    }

    // Remove Markdown images ![alt](url) -> alt (if not path/url)
    let mut no_imgs = String::with_capacity(s.len());
    let mut r_img = s.as_str();
    while let Some(pos) = r_img.find("![") {
        no_imgs.push_str(&r_img[..pos]);
        let after = &r_img[pos + 2..];
        if let Some(rb) = after.find("](") {
            let label = &after[..rb];
            let after_mid = &after[rb + 2..];
            if let Some(rp) = after_mid.find(')') {
                if !is_raw_path_token(label) {
                    no_imgs.push_str(label);
                }
                r_img = &after_mid[rp + 1..];
                continue;
            }
        }
        r_img = after;
    }
    no_imgs.push_str(r_img);

    // Convert Markdown links [label](url) -> label (drop if label is itself a URL or path)
    let mut linked = String::with_capacity(no_imgs.len());
    let mut rest = no_imgs.as_str();
    while let Some(lb) = rest.find('[') {
        linked.push_str(&rest[..lb]);
        let after_lb = &rest[lb + 1..];
        if let Some(rb) = after_lb.find("](") {
            let label = &after_lb[..rb];
            let after_mid = &after_lb[rb + 2..];
            if let Some(rp) = after_mid.find(')') {
                if !is_raw_path_token(label) {
                    linked.push_str(label);
                }
                rest = &after_mid[rp + 1..];
                continue;
            }
        }
        linked.push('[');
        rest = after_lb;
    }
    linked.push_str(rest);

    // Drop bare URLs, filesystem paths, horizontal rules, and Markdown punctuation per line
    let mut out_lines = Vec::new();
    for line in linked.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty()
            || trimmed.starts_with("|---")
            || trimmed
                .chars()
                .all(|c| matches!(c, '-' | '=' | '|' | '*' | '_' | '#' | '~' | ' '))
        {
            continue;
        }
        let cleaned_words: Vec<String> = trimmed
            .split_whitespace()
            .filter(|w| !is_raw_path_token(w))
            .map(|w| {
                w.replace('`', "")
                    .replace("**", "")
                    .replace("__", "")
                    .replace("~~", "")
                    .replace("---", "")
                    .replace(['*', '#', '~', '>', '|'], "")
            })
            .map(|w| w.trim_matches(|c: char| c == '`' || c == '_').to_string())
            .filter(|w| !w.is_empty() && !w.chars().all(|c| c == '-' || c == '='))
            .collect();
        if !cleaned_words.is_empty() {
            let joined = cleaned_words.join(" ");
            let stripped = joined
                .trim_start_matches(['•', '-', '✦', '●', '—', '–'])
                .trim();
            if !stripped.is_empty() {
                out_lines.push(stripped.to_string());
            }
        }
    }

    let mut result = out_lines.join(". ");
    while result.contains("..") {
        result = result.replace("..", ".");
    }
    result.replace(". .", ".").trim().to_string()
}

/// Splits long cleaned speech text into natural sentence-bounded chunks under `max_chars`.
pub fn split_speech_chunks(text: &str, max_chars: usize) -> Vec<String> {
    let clean = text.trim();
    if clean.is_empty() {
        return Vec::new();
    }
    let limit = max_chars.max(200);
    if clean.chars().count() <= limit {
        return vec![clean.to_string()];
    }

    let mut chunks = Vec::new();
    let mut current = String::new();
    let mut sentence = String::new();

    for ch in clean.chars() {
        sentence.push(ch);
        let is_boundary = matches!(ch, '.' | '؟' | '?' | '!' | '\n');
        if is_boundary || sentence.chars().count() >= limit {
            let s_trim = sentence.trim();
            if !s_trim.is_empty() {
                if !current.is_empty() && current.chars().count() + s_trim.chars().count() + 1 > limit {
                    chunks.push(current.trim().to_string());
                    current.clear();
                }
                if !current.is_empty() {
                    current.push(' ');
                }
                current.push_str(s_trim);
            }
            sentence.clear();
        }
    }

    let tail = sentence.trim();
    if !tail.is_empty() {
        if !current.is_empty() && current.chars().count() + tail.chars().count() + 1 > limit {
            chunks.push(current.trim().to_string());
            current.clear();
        }
        if !current.is_empty() {
            current.push(' ');
        }
        current.push_str(tail);
    }
    if !current.trim().is_empty() {
        chunks.push(current.trim().to_string());
    }
    chunks
}

fn normalize_signed_param<'a>(raw: &'a str, fallback: &'a str) -> &'a str {
    let t = raw.trim();
    if t.is_empty() {
        fallback
    } else {
        t
    }
}

fn voice_locale(voice: &str) -> &str {
    let parts: Vec<&str> = voice.split('-').collect();
    if parts.len() >= 2 {
        let len = parts[0].len() + 1 + parts[1].len();
        &voice[..len]
    } else {
        "ar-EG"
    }
}

fn xml_escape(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    for c in input.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            _ => out.push(c),
        }
    }
    out
}

/// Wraps signed 16-bit little-endian PCM bytes in a standard RIFF/WAV container.
pub fn wrap_pcm16_as_wav(pcm: &[u8], sample_rate: u32, channels: u16) -> Vec<u8> {
    let bits_per_sample: u16 = 16;
    let byte_rate = sample_rate * (channels as u32) * (bits_per_sample as u32 / 8);
    let block_align = channels * (bits_per_sample / 8);
    let data_len = pcm.len() as u32;
    let riff_len = 36u32.saturating_add(data_len);

    let mut out = Vec::with_capacity(44 + pcm.len());
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&riff_len.to_le_bytes());
    out.extend_from_slice(b"WAVE");
    out.extend_from_slice(b"fmt ");
    out.extend_from_slice(&16u32.to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes()); // PCM format
    out.extend_from_slice(&channels.to_le_bytes());
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&byte_rate.to_le_bytes());
    out.extend_from_slice(&block_align.to_le_bytes());
    out.extend_from_slice(&bits_per_sample.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&data_len.to_le_bytes());
    out.extend_from_slice(pcm);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{http::StatusCode, routing::post, Json, Router};

    #[test]
    fn sec_ms_gec_v2_format_and_wav_header_are_valid() {
        let token = generate_sec_ms_gec(1_735_560_000);
        let parts: Vec<&str> = token.split('-').collect();
        assert_eq!(parts.len(), 2, "expected <16-hex>-<64-hex>, got {token}");
        assert_eq!(parts[0].len(), 16);
        assert_eq!(parts[1].len(), 64);
        assert!(token
            .chars()
            .all(|c| c == '-' || (c.is_ascii_hexdigit() && !c.is_ascii_lowercase())));
        assert_eq!(token, generate_sec_ms_gec(1_735_560_000));

        let wav = wrap_pcm16_as_wav(&[0u8; 32], 24_000, 1);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(wav.len(), 44 + 32);

        assert_eq!(voice_locale("ar-EG-SalmaNeural"), "ar-EG");
        assert_eq!(xml_escape("أهلاً & <Pezo>"), "أهلاً &amp; &lt;Pezo&gt;");
    }

    #[test]
    fn cleans_markdown_and_splits_long_speech_chunks() {
        let dirty = "## أهلاً!\n**شاهد** [الموقع](https://example.com) و ```rust\nfn x(){}\n``` https://foo.bar <pezo_tool>{\"tool\":\"self_diff\"}</pezo_tool>";
        let clean = clean_text_for_speech(dirty);
        assert!(clean.contains("أهلاً!"));
        assert!(clean.contains("الموقع"));
        assert!(!clean.contains("fn x()"));
        assert!(!clean.contains("https://"));
        assert!(!clean.contains("<pezo_tool>"));
        assert!(!clean.contains("**"));

        let long_text = "أهلاً يا بيزو دي جملة طويلة شوية. ".repeat(40);
        let chunks = split_speech_chunks(&long_text, 250);
        assert!(chunks.len() > 2);
        assert!(chunks.iter().all(|c| c.chars().count() <= 250));
    }

    #[tokio::test]
    async fn tts_falls_back_to_gemini_and_stt_falls_back_to_groq_whisper() {
        let pcm_b64 = base64::engine::general_purpose::STANDARD.encode([1u8, 2, 3, 4]);
        let mock_app = Router::new()
            .route(
                "/v1beta/models/gemini-2.5-flash-preview-tts:generateContent",
                post(move || {
                    let data = pcm_b64.clone();
                    async move {
                        Json(json!({
                            "candidates": [{
                                "content": {
                                    "parts": [{
                                        "inlineData": {
                                            "mimeType": "audio/pcm",
                                            "data": data
                                        }
                                    }]
                                }
                            }]
                        }))
                    }
                }),
            )
            .route(
                "/v1beta/models/gemini-2.5-flash:generateContent",
                post(|| async { (StatusCode::TOO_MANY_REQUESTS, "quota") }),
            )
            .route(
                "/openai/v1/audio/transcriptions",
                post(|| async { Json(json!({ "text": "شغّل Pezo على اللابتوب" })) }),
            );

        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, mock_app).await.unwrap();
        });

        let mut cfg = PezoConfig::for_paths("t.db".into(), "s.json".into(), ".".into());
        cfg.gemini.api_key = Some("test-gemini".into());
        cfg.voice.gemini_native_base_url = format!("http://{addr}/v1beta");
        cfg.voice.groq_api_key = Some("test-groq".into());
        cfg.voice.groq_base_url = format!("http://{addr}/openai/v1");

        let mut engine = VoiceEngine::from_config(&cfg).unwrap();
        engine.edge_ws_base = "ws://127.0.0.1:1/edge".into();

        let tts = engine
            .synthesize(&TtsRequest {
                text: "أهلاً يا Pezo".into(),
                voice: Some("ar-EG-SalmaNeural".into()),
                rate: "+0%".into(),
                pitch: "+0Hz".into(),
            })
            .await
            .unwrap();
        assert_eq!(tts.provider, VoiceProvider::GeminiTts);
        assert!(tts.fallback_used);
        assert_eq!(tts.content_type, "audio/wav");
        assert_eq!(&tts.audio_bytes[0..4], b"RIFF");

        let stt = engine
            .transcribe(&SttRequest {
                audio_bytes: vec![0u8; 64],
                mime_type: "audio/wav".into(),
                filename: "clip.wav".into(),
                language_hint: Some("ar-EG,en".into()),
            })
            .await
            .unwrap();
        assert_eq!(stt.provider, VoiceProvider::GroqWhisper);
        assert!(stt.fallback_used);
        assert_eq!(stt.text, "شغّل Pezo على اللابتوب");
    }

    #[test]
    fn supports_six_voices_and_strips_markdown_and_raw_paths() {
        let cfg = PezoConfig::for_paths("t.db".into(), "s.json".into(), ".".into());
        let engine = VoiceEngine::from_config(&cfg).unwrap();
        let status = engine.status();
        assert_eq!(status.voices.len(), 6);
        for expected in [
            "ar-EG-SalmaNeural",
            "ar-EG-ShakerNeural",
            "ar-SA-ZariyahNeural",
            "ar-SA-HamedNeural",
            "en-US-AriaNeural",
            "en-US-GuyNeural",
        ] {
            assert!(
                status.supported_default_voices.iter().any(|v| v == expected),
                "missing voice {expected}"
            );
        }
        assert_eq!(normalize_edge_wire_voice("ar-EG-ShakerNeural"), "ar-EG-ShakirNeural");
        assert_eq!(normalize_edge_wire_voice("ar-EG-SalmaNeural"), "ar-EG-SalmaNeural");

        let dirty = "### عنوان التجربة\n---\nتم تعديل **الملف** في `/home/antigravity/mngx808/pezo/crates/pezo-core/src/agent.rs` و crates/pezo-core/src/voice.rs بنجاح!\n```rust\nlet x = 1;\n```\n[الموقع](https://example.com) — ممتاز جداً.";
        let clean = clean_text_for_speech(dirty);
        assert!(clean.contains("عنوان التجربة"), "got: {clean}");
        assert!(clean.contains("ممتاز جداً"), "got: {clean}");
        assert!(clean.contains("الموقع"), "got: {clean}");
        assert!(!clean.contains("###"), "got: {clean}");
        assert!(!clean.contains("**"), "got: {clean}");
        assert!(!clean.contains("---"), "got: {clean}");
        assert!(!clean.contains("/home/"), "got: {clean}");
        assert!(!clean.contains("agent.rs"), "got: {clean}");
        assert!(!clean.contains("crates/"), "got: {clean}");
        assert!(!clean.contains("voice.rs"), "got: {clean}");
        assert!(!clean.contains("let x"), "got: {clean}");

        // Verify ID3v2 stripping between concatenated MP3 chunks
        let mut chunk_with_id3 = vec![b'I', b'D', b'3', 3, 0, 0, 0, 0, 0, 4, 1, 2, 3, 4];
        chunk_with_id3.extend_from_slice(&[0xFF, 0xFB, 0x90, 0x00]);
        assert_eq!(strip_leading_id3v2(&chunk_with_id3), &[0xFF, 0xFB, 0x90, 0x00]);
    }
}
