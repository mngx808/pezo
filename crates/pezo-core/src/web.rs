use std::net::IpAddr;
use std::path::PathBuf;
use std::time::Duration;

use reqwest::Url;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::process::Command;
use tracing::{info, warn};

use crate::browser_bridge::{BrowserBridge, BrowserCommand};
use crate::config::WebConfig;
use crate::error::{PezoError, Result};

const MAX_RESPONSE_BYTES: usize = 2 * 1024 * 1024; // 2 MiB hard cap
const DEFAULT_MAX_MARKDOWN_CHARS: usize = 16_000;
const MOBILE_BROWSER_UA: &str = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";
const PEZO_API_UA: &str = "PezoAgent/0.8 (+https://github.com/mngx808/pezo)";

fn default_max_search_results() -> usize {
    5
}

/// Backend that satisfied a web fetch request.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WebFetchBackend {
    Obscura,
    HttpMarkdown,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebLink {
    pub text: String,
    pub href: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebFetchRequest {
    pub url: String,
    #[serde(default)]
    pub render_js: bool,
    #[serde(default)]
    pub max_chars: Option<usize>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebFetchResult {
    pub url: String,
    pub final_url: String,
    pub title: Option<String>,
    pub markdown: String,
    pub links: Vec<WebLink>,
    pub backend: WebFetchBackend,
    pub status_code: Option<u16>,
    pub truncated: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebSearchRequest {
    pub query: String,
    #[serde(default = "default_max_search_results")]
    pub max_results: usize,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct WebSearchItem {
    pub title: String,
    pub url: String,
    pub snippet: String,
    pub source: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebSearchResult {
    pub query: String,
    pub tier_used: String,
    pub provider_used: String,
    pub fallback_chain_tried: Vec<String>,
    pub results: Vec<WebSearchItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct WebFetcherStatus {
    pub obscura_available: bool,
    pub obscura_bin: Option<String>,
    pub http_markdown_enabled: bool,
    pub ssrf_protection: bool,
    pub search_enabled: bool,
    pub search_keys_configured: Vec<String>,
}

#[derive(Clone, Debug)]
struct SearchEndpoints {
    tavily_url: String,
    context_dev_url: String,
    brave_url: String,
    ddg_html_url: String,
    searxng_url_override: Option<String>,
    bing_rss_url: String,
    wiki_ar_url: String,
    wiki_en_url: String,
    ddg_instant_url: String,
}

impl Default for SearchEndpoints {
    fn default() -> Self {
        Self {
            tavily_url: "https://api.tavily.com/search".into(),
            context_dev_url: "https://api.context.dev/v1/search".into(),
            brave_url: "https://api.search.brave.com/res/v1/web/search".into(),
            ddg_html_url: "https://html.duckduckgo.com/html/".into(),
            searxng_url_override: None,
            bing_rss_url: "https://www.bing.com/search".into(),
            wiki_ar_url: "https://ar.wikipedia.org/w/api.php".into(),
            wiki_en_url: "https://en.wikipedia.org/w/api.php".into(),
            ddg_instant_url: "https://api.duckduckgo.com/".into(),
        }
    }
}

/// Lightweight web reader & 3-tier resilient internet search engine supporting:
/// - `web_fetch`: **Obscura** (when installed) + pure-Rust HTTP -> HTML-to-Markdown with SSRF guard
/// - `web_search`:
///   1) Optional Free Key Tier (`TAVILY_API_KEY`, `CONTEXT_DEV_API_KEY`, `BRAVE_API_KEY`)
///   2) Zero-Key Default Tier (DuckDuckGo HTML with `202`/`429` detection -> SearXNG JSON ->
///      ASCII-only Bing RSS -> Bilingual Wikipedia API + OpenSearch -> DDG Instant Answer JSON)
///   3) In-App WebView Fallback (`BrowserBridge` `search_web` when WebView is attached)
#[derive(Clone)]
pub struct WebFetcher {
    http: reqwest::Client,
    obscura_bin: Option<PathBuf>,
    timeout: Duration,
    allow_private_ips: bool,
    endpoints: SearchEndpoints,
}

impl WebFetcher {
    pub fn from_config(cfg: &WebConfig) -> Result<Self> {
        let timeout = Duration::from_secs(cfg.timeout_secs.clamp(5, 60));
        let http = reqwest::Client::builder()
            .timeout(timeout)
            .redirect(reqwest::redirect::Policy::limited(5))
            .user_agent(concat!(
                "Mozilla/5.0 (compatible; PezoBot/",
                env!("CARGO_PKG_VERSION"),
                "; +https://github.com/mngx808/pezo)"
            ))
            .build()?;

        let obscura_bin = cfg
            .obscura_bin
            .as_deref()
            .map(PathBuf::from)
            .filter(|p| p.is_file())
            .or_else(|| find_binary_on_path("obscura"));

        Ok(Self {
            http,
            obscura_bin,
            timeout,
            allow_private_ips: false,
            endpoints: SearchEndpoints::default(),
        })
    }

    pub fn status(&self) -> WebFetcherStatus {
        let mut search_keys_configured = Vec::new();
        for key_name in ["TAVILY_API_KEY", "CONTEXT_DEV_API_KEY", "BRAVE_API_KEY"] {
            if non_empty_env(key_name).is_some() {
                search_keys_configured.push(key_name.to_string());
            }
        }
        WebFetcherStatus {
            obscura_available: self.obscura_bin.is_some(),
            obscura_bin: self
                .obscura_bin
                .as_ref()
                .map(|p| p.display().to_string()),
            http_markdown_enabled: true,
            ssrf_protection: !self.allow_private_ips,
            search_enabled: true,
            search_keys_configured,
        }
    }

    /// Executes a resilient 3-tier internet search returning structured citations
    /// (`title`, `url`, `snippet`, `source`).
    pub async fn search(
        &self,
        req: &WebSearchRequest,
        browser: Option<&BrowserBridge>,
    ) -> Result<WebSearchResult> {
        let query = req.query.trim();
        if query.is_empty() {
            return Err(PezoError::Tool("search query cannot be empty".into()));
        }
        let max_results = req.max_results.clamp(1, 10);
        let has_arabic = query.chars().any(|c| ('\u{0600}'..='\u{06FF}').contains(&c));
        let mut tried: Vec<String> = Vec::new();

        // ---------------------------------------------------------------------
        // Tier 1: Optional Free API Keys (Tavily -> Context.dev -> Brave Search)
        // ---------------------------------------------------------------------
        if let Some(key) = non_empty_env("TAVILY_API_KEY") {
            match self.search_tavily(query, max_results, &key).await {
                Ok(items) if !items.is_empty() => {
                    return Ok(WebSearchResult {
                        query: query.to_string(),
                        tier_used: "api_key".into(),
                        provider_used: "tavily".into(),
                        fallback_chain_tried: {
                            tried.push("tavily:ok".into());
                            tried
                        },
                        results: items,
                    });
                }
                Ok(_) => tried.push("tavily:empty".into()),
                Err(e) => tried.push(format!("tavily:{e}")),
            }
        }

        if let Some(key) = non_empty_env("CONTEXT_DEV_API_KEY") {
            match self.search_context_dev(query, max_results, &key).await {
                Ok(items) if !items.is_empty() => {
                    return Ok(WebSearchResult {
                        query: query.to_string(),
                        tier_used: "api_key".into(),
                        provider_used: "context_dev".into(),
                        fallback_chain_tried: {
                            tried.push("context_dev:ok".into());
                            tried
                        },
                        results: items,
                    });
                }
                Ok(_) => tried.push("context_dev:empty".into()),
                Err(e) => tried.push(format!("context_dev:{e}")),
            }
        }

        if let Some(key) = non_empty_env("BRAVE_API_KEY") {
            match self.search_brave(query, max_results, &key).await {
                Ok(items) if !items.is_empty() => {
                    return Ok(WebSearchResult {
                        query: query.to_string(),
                        tier_used: "api_key".into(),
                        provider_used: "brave".into(),
                        fallback_chain_tried: {
                            tried.push("brave:ok".into());
                            tried
                        },
                        results: items,
                    });
                }
                Ok(_) => tried.push("brave:empty".into()),
                Err(e) => tried.push(format!("brave:{e}")),
            }
        }

        // ---------------------------------------------------------------------
        // Tier 2: Zero-Key Default Fallback Chain
        // ---------------------------------------------------------------------
        // 2a. DuckDuckGo HTML (explicit HTTP 202/429/403/503 & challenge detection)
        match self.search_ddg_html(query, max_results).await {
            Ok(items) if !items.is_empty() => {
                tried.push("duckduckgo_html:ok".into());
                return Ok(WebSearchResult {
                    query: query.to_string(),
                    tier_used: "keyless".into(),
                    provider_used: "duckduckgo_html".into(),
                    fallback_chain_tried: tried,
                    results: items,
                });
            }
            Ok(_) => tried.push("duckduckgo_html:empty".into()),
            Err(e) => tried.push(format!("duckduckgo_html:{e}")),
        }

        // 2b. Optional SearXNG JSON (user-configured SEARXNG_URL or test override)
        let searx_base = self
            .endpoints
            .searxng_url_override
            .clone()
            .or_else(|| non_empty_env("SEARXNG_URL"));
        if let Some(base) = searx_base {
            match self.search_searxng(&base, query, max_results).await {
                Ok(items) if !items.is_empty() => {
                    tried.push("searxng:ok".into());
                    return Ok(WebSearchResult {
                        query: query.to_string(),
                        tier_used: "keyless".into(),
                        provider_used: "searxng".into(),
                        fallback_chain_tried: tried,
                        results: items,
                    });
                }
                Ok(_) => tried.push("searxng:empty".into()),
                Err(e) => tried.push(format!("searxng:{e}")),
            }
        }

        // 2c. Bing RSS (STRICT ASCII-ONLY guard: Bing RSS corrupts non-ASCII/Arabic queries!)
        if !has_arabic && query.is_ascii() {
            match self.search_bing_rss(query, max_results).await {
                Ok(items) if !items.is_empty() => {
                    tried.push("bing_rss:ok".into());
                    return Ok(WebSearchResult {
                        query: query.to_string(),
                        tier_used: "keyless".into(),
                        provider_used: "bing_rss".into(),
                        fallback_chain_tried: tried,
                        results: items,
                    });
                }
                Ok(_) => tried.push("bing_rss:empty".into()),
                Err(e) => tried.push(format!("bing_rss:{e}")),
            }
        }

        // 2d. Bilingual Wikipedia Search API (+ automatic OpenSearch fallback)
        let wiki_order = if has_arabic {
            [
                ("wikipedia_ar", &self.endpoints.wiki_ar_url, "ar"),
                ("wikipedia_en", &self.endpoints.wiki_en_url, "en"),
            ]
        } else {
            [
                ("wikipedia_en", &self.endpoints.wiki_en_url, "en"),
                ("wikipedia_ar", &self.endpoints.wiki_ar_url, "ar"),
            ]
        };

        for (idx, (label, endpoint, lang)) in wiki_order.iter().enumerate() {
            // For ASCII English queries, try DDG Instant before cross-language ar.wikipedia
            if !has_arabic && idx == 1 {
                break;
            }
            match self.search_wikipedia(endpoint, lang, query, max_results).await {
                Ok(items) if !items.is_empty() => {
                    tried.push(format!("{label}:ok"));
                    return Ok(WebSearchResult {
                        query: query.to_string(),
                        tier_used: "keyless".into(),
                        provider_used: (*label).into(),
                        fallback_chain_tried: tried,
                        results: items,
                    });
                }
                Ok(_) => tried.push(format!("{label}:empty")),
                Err(e) => tried.push(format!("{label}:{e}")),
            }
        }

        // 2e. DuckDuckGo Instant Answer JSON
        match self.search_ddg_instant(query, max_results).await {
            Ok(items) if !items.is_empty() => {
                tried.push("duckduckgo_instant:ok".into());
                return Ok(WebSearchResult {
                    query: query.to_string(),
                    tier_used: "keyless".into(),
                    provider_used: "duckduckgo_instant".into(),
                    fallback_chain_tried: tried,
                    results: items,
                });
            }
            Ok(_) => tried.push("duckduckgo_instant:empty".into()),
            Err(e) => tried.push(format!("duckduckgo_instant:{e}")),
        }

        // ---------------------------------------------------------------------
        // Tier 3: In-App WebView Search Fallback via BrowserBridge
        // ---------------------------------------------------------------------
        if let Some(br) = browser {
            if br.is_webview_attached() {
                let encoded = percent_encode_query(query);
                let google_url = format!("https://www.google.com/search?q={encoded}");
                match br
                    .dispatch(
                        BrowserCommand {
                            id: String::new(),
                            action: "search_web".into(),
                            url: Some(google_url),
                            selector: None,
                            text: Some(query.to_string()),
                            script: None,
                            html: None,
                            created_at: String::new(),
                        },
                        8_000,
                    )
                    .await
                {
                    Ok(val) => {
                        let raw_out = val["output"].as_str().unwrap_or("");
                        let items = parse_webview_search_output(raw_out, max_results);
                        if !items.is_empty() {
                            tried.push("browser_webview:ok".into());
                            return Ok(WebSearchResult {
                                query: query.to_string(),
                                tier_used: "webview_fallback".into(),
                                provider_used: "browser_webview".into(),
                                fallback_chain_tried: tried,
                                results: items,
                            });
                        }
                        tried.push("browser_webview:empty".into());
                    }
                    Err(e) => tried.push(format!("browser_webview:{e}")),
                }
            } else {
                tried.push("browser_webview:not_attached".into());
            }
        }

        Ok(WebSearchResult {
            query: query.to_string(),
            tier_used: "none".into(),
            provider_used: "none".into(),
            fallback_chain_tried: tried,
            results: Vec::new(),
        })
    }

    async fn search_tavily(
        &self,
        query: &str,
        max_results: usize,
        api_key: &str,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let resp = self
            .http
            .post(&self.endpoints.tavily_url)
            .timeout(Duration::from_secs(10))
            .json(&json!({
                "api_key": api_key,
                "query": query,
                "max_results": max_results,
                "search_depth": "basic"
            }))
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;

        let code = resp.status().as_u16();
        if code == 429 || code == 202 {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let val: Value = resp.json().await.map_err(|e| format!("json({e})"))?;
        let mut out = Vec::new();
        if let Some(arr) = val["results"].as_array() {
            for r in arr.iter().take(max_results) {
                let title = r["title"].as_str().unwrap_or("").trim();
                let url = r["url"].as_str().unwrap_or("").trim();
                let snippet = r["content"]
                    .as_str()
                    .or_else(|| r["snippet"].as_str())
                    .unwrap_or("")
                    .trim();
                if !title.is_empty() && is_http_url(url) {
                    out.push(WebSearchItem {
                        title: title.to_string(),
                        url: url.to_string(),
                        snippet: truncate_chars(snippet, 280).0,
                        source: "tavily".into(),
                    });
                }
            }
        }
        Ok(out)
    }

    async fn search_context_dev(
        &self,
        query: &str,
        max_results: usize,
        api_key: &str,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let url = format!(
            "{}?q={}&limit={max_results}",
            self.endpoints.context_dev_url,
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&url)
            .timeout(Duration::from_secs(10))
            .bearer_auth(api_key)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;
        let code = resp.status().as_u16();
        if code == 429 || code == 202 {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let val: Value = resp.json().await.map_err(|e| format!("json({e})"))?;
        let arr = val["results"].as_array().or_else(|| val["data"].as_array());
        let mut out = Vec::new();
        if let Some(items) = arr {
            for r in items.iter().take(max_results) {
                let title = r["title"].as_str().unwrap_or("").trim();
                let u = r["url"].as_str().unwrap_or("").trim();
                let snippet = r["snippet"]
                    .as_str()
                    .or_else(|| r["description"].as_str())
                    .or_else(|| r["content"].as_str())
                    .unwrap_or("")
                    .trim();
                if !title.is_empty() && is_http_url(u) {
                    out.push(WebSearchItem {
                        title: title.to_string(),
                        url: u.to_string(),
                        snippet: truncate_chars(snippet, 280).0,
                        source: "context_dev".into(),
                    });
                }
            }
        }
        Ok(out)
    }

    async fn search_brave(
        &self,
        query: &str,
        max_results: usize,
        api_key: &str,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let url = format!(
            "{}?q={}&count={max_results}",
            self.endpoints.brave_url,
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&url)
            .timeout(Duration::from_secs(10))
            .header("X-Subscription-Token", api_key)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;
        let code = resp.status().as_u16();
        if code == 429 || code == 202 {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let val: Value = resp.json().await.map_err(|e| format!("json({e})"))?;
        let mut out = Vec::new();
        if let Some(arr) = val["web"]["results"].as_array() {
            for r in arr.iter().take(max_results) {
                let title = r["title"].as_str().unwrap_or("").trim();
                let u = r["url"].as_str().unwrap_or("").trim();
                let snippet = r["description"].as_str().unwrap_or("").trim();
                if !title.is_empty() && is_http_url(u) {
                    out.push(WebSearchItem {
                        title: strip_html_tags(title),
                        url: u.to_string(),
                        snippet: truncate_chars(&strip_html_tags(snippet), 280).0,
                        source: "brave".into(),
                    });
                }
            }
        }
        Ok(out)
    }

    async fn search_ddg_html(
        &self,
        query: &str,
        max_results: usize,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let sep = if self.endpoints.ddg_html_url.contains('?') { '&' } else { '?' };
        let url = format!(
            "{}{sep}q={}",
            self.endpoints.ddg_html_url,
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&url)
            .timeout(Duration::from_secs(8))
            .header("User-Agent", MOBILE_BROWSER_UA)
            .header("Accept-Language", "ar-EG,ar;q=0.9,en-US;q=0.8,en;q=0.7")
            .header("Accept", "text/html,application/xhtml+xml")
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;

        let code = resp.status().as_u16();
        if matches!(code, 202 | 403 | 429 | 503) {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let body = resp.text().await.map_err(|e| format!("read({e})"))?;
        if body.contains("anomaly-modal")
            || body.contains("challenge-form")
            || body.contains("cc=botnet")
            || body.contains("Too Many Requests")
        {
            return Err("rate_limited(challenge)".into());
        }
        Ok(parse_ddg_html(&body, max_results))
    }

    async fn search_searxng(
        &self,
        base_url: &str,
        query: &str,
        max_results: usize,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let trimmed = base_url.trim().trim_end_matches('/');
        let url = format!(
            "{trimmed}/search?q={}&format=json",
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&url)
            .timeout(Duration::from_secs(8))
            .header("User-Agent", PEZO_API_UA)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;
        let code = resp.status().as_u16();
        if matches!(code, 202 | 403 | 429 | 503) {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let body = resp.text().await.map_err(|e| format!("read({e})"))?;
        let val: Value = serde_json::from_str(&body).map_err(|_| "invalid_json".to_string())?;
        let mut out = Vec::new();
        if let Some(arr) = val["results"].as_array() {
            for r in arr.iter().take(max_results) {
                let title = r["title"].as_str().unwrap_or("").trim();
                let u = r["url"].as_str().unwrap_or("").trim();
                let snippet = r["content"].as_str().unwrap_or("").trim();
                if !title.is_empty() && is_http_url(u) {
                    out.push(WebSearchItem {
                        title: strip_html_tags(title),
                        url: u.to_string(),
                        snippet: truncate_chars(&strip_html_tags(snippet), 280).0,
                        source: "searxng".into(),
                    });
                }
            }
        }
        Ok(out)
    }

    async fn search_bing_rss(
        &self,
        query: &str,
        max_results: usize,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let sep = if self.endpoints.bing_rss_url.contains('?') { '&' } else { '?' };
        let url = format!(
            "{}{sep}q={}&format=rss&setlang=en",
            self.endpoints.bing_rss_url,
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&url)
            .timeout(Duration::from_secs(8))
            .header("User-Agent", MOBILE_BROWSER_UA)
            .header("Accept", "application/rss+xml,application/xml,text/xml")
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;
        let code = resp.status().as_u16();
        if matches!(code, 202 | 403 | 429 | 503) {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let xml = resp.text().await.map_err(|e| format!("read({e})"))?;
        Ok(parse_bing_rss(&xml, max_results))
    }

    async fn search_wikipedia(
        &self,
        endpoint: &str,
        lang: &str,
        query: &str,
        max_results: usize,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let sep = if endpoint.contains('?') { '&' } else { '?' };
        let search_url = format!(
            "{endpoint}{sep}action=query&list=search&srsearch={}&srlimit={max_results}&format=json",
            percent_encode_query(query)
        );
        if let Ok(resp) = self
            .http
            .get(&search_url)
            .timeout(Duration::from_secs(8))
            .header("User-Agent", PEZO_API_UA)
            .send()
            .await
        {
            if resp.status().is_success() {
                if let Ok(val) = resp.json::<Value>().await {
                    if val.get("error").is_none() {
                        if let Some(arr) = val["query"]["search"].as_array() {
                            let mut out = Vec::new();
                            for item in arr.iter().take(max_results) {
                                let title = item["title"].as_str().unwrap_or("").trim();
                                if title.is_empty() {
                                    continue;
                                }
                                let snippet_raw = item["snippet"].as_str().unwrap_or("");
                                let snippet = decode_html_entities(&strip_html_tags(snippet_raw));
                                let slug = percent_encode_query(&title.replace(' ', "_"));
                                let page_url = format!("https://{lang}.wikipedia.org/wiki/{slug}");
                                out.push(WebSearchItem {
                                    title: title.to_string(),
                                    url: page_url,
                                    snippet: truncate_chars(&snippet, 280).0,
                                    source: format!("wikipedia_{lang}"),
                                });
                            }
                            if !out.is_empty() {
                                return Ok(out);
                            }
                        }
                    }
                }
            }
        }

        // OpenSearch fallback (works cleanly even when cirrussearch reports busy)
        let os_url = format!(
            "{endpoint}{sep}action=opensearch&search={}&limit={max_results}&format=json",
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&os_url)
            .timeout(Duration::from_secs(8))
            .header("User-Agent", PEZO_API_UA)
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;
        let code = resp.status().as_u16();
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let val: Value = resp.json().await.map_err(|e| format!("json({e})"))?;
        let Some(arr) = val.as_array() else {
            return Ok(Vec::new());
        };
        let titles = arr.get(1).and_then(|v| v.as_array());
        let descs = arr.get(2).and_then(|v| v.as_array());
        let urls = arr.get(3).and_then(|v| v.as_array());
        let mut out = Vec::new();
        if let (Some(ts), Some(us)) = (titles, urls) {
            for (i, t_val) in ts.iter().take(max_results).enumerate() {
                let title = t_val.as_str().unwrap_or("").trim();
                let u = us.get(i).and_then(|v| v.as_str()).unwrap_or("").trim();
                let d = descs
                    .and_then(|ds| ds.get(i))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .trim();
                if !title.is_empty() && is_http_url(u) {
                    out.push(WebSearchItem {
                        title: title.to_string(),
                        url: u.to_string(),
                        snippet: truncate_chars(d, 280).0,
                        source: format!("wikipedia_{lang}"),
                    });
                }
            }
        }
        Ok(out)
    }

    async fn search_ddg_instant(
        &self,
        query: &str,
        max_results: usize,
    ) -> std::result::Result<Vec<WebSearchItem>, String> {
        let sep = if self.endpoints.ddg_instant_url.contains('?') { '&' } else { '?' };
        let url = format!(
            "{}{sep}q={}&format=json&no_html=1&skip_disambig=1",
            self.endpoints.ddg_instant_url,
            percent_encode_query(query)
        );
        let resp = self
            .http
            .get(&url)
            .timeout(Duration::from_secs(8))
            .header("User-Agent", PEZO_API_UA)
            .send()
            .await
            .map_err(|e| format!("network({e})"))?;
        let code = resp.status().as_u16();
        if matches!(code, 202 | 403 | 429 | 503) {
            return Err(format!("rate_limited(HTTP {code})"));
        }
        if !resp.status().is_success() {
            return Err(format!("http({code})"));
        }
        let val: Value = resp.json().await.map_err(|e| format!("json({e})"))?;
        let mut out = Vec::new();
        let abstract_text = val["AbstractText"].as_str().unwrap_or("").trim();
        let abstract_url = val["AbstractURL"].as_str().unwrap_or("").trim();
        let heading = val["Heading"].as_str().unwrap_or(query).trim();
        if !abstract_text.is_empty() && is_http_url(abstract_url) {
            out.push(WebSearchItem {
                title: heading.to_string(),
                url: abstract_url.to_string(),
                snippet: truncate_chars(abstract_text, 280).0,
                source: "duckduckgo_instant".into(),
            });
        }
        if let Some(topics) = val["RelatedTopics"].as_array() {
            for topic in topics {
                if out.len() >= max_results {
                    break;
                }
                if let (Some(text), Some(first_url)) =
                    (topic["Text"].as_str(), topic["FirstURL"].as_str())
                {
                    if !text.trim().is_empty() && is_http_url(first_url) {
                        let title = text
                            .split(" - ")
                            .next()
                            .unwrap_or(text)
                            .trim()
                            .to_string();
                        out.push(WebSearchItem {
                            title: truncate_chars(&title, 80).0,
                            url: first_url.to_string(),
                            snippet: truncate_chars(text.trim(), 280).0,
                            source: "duckduckgo_instant".into(),
                        });
                    }
                }
            }
        }
        Ok(out)
    }

    /// Fetches a URL using Obscura (when `render_js` is true and Obscura is installed)
    /// or the lightweight native HTTP -> Markdown fetcher.
    pub async fn fetch(&self, req: &WebFetchRequest) -> Result<WebFetchResult> {
        let parsed = self.validate_url(&req.url)?;
        let max_chars = req
            .max_chars
            .unwrap_or(DEFAULT_MAX_MARKDOWN_CHARS)
            .clamp(256, 100_000);

        if req.render_js {
            if let Some(ref bin) = self.obscura_bin {
                match self.fetch_via_obscura(bin, parsed.as_str(), max_chars).await {
                    Ok(res) => return Ok(res),
                    Err(err) => {
                        warn!(
                            url = %parsed,
                            error = %err,
                            "Obscura fetch failed; falling back to native HTML-to-Markdown fetcher"
                        );
                    }
                }
            }
        }

        self.fetch_http_markdown(&parsed, max_chars).await
    }

    fn validate_url(&self, raw: &str) -> Result<Url> {
        let url = Url::parse(raw.trim())
            .map_err(|e| PezoError::Tool(format!("invalid URL '{raw}': {e}")))?;

        if url.scheme() != "http" && url.scheme() != "https" {
            return Err(PezoError::Tool(format!(
                "unsupported URL scheme '{}' (only http and https allowed)",
                url.scheme()
            )));
        }

        if !self.allow_private_ips {
            let host = url
                .host_str()
                .ok_or_else(|| PezoError::Tool("URL is missing a hostname".into()))?;
            let host_lower = host.to_lowercase();
            if host_lower == "localhost"
                || host_lower.ends_with(".localhost")
                || host_lower.ends_with(".local")
                || host_lower == "metadata.google.internal"
            {
                return Err(PezoError::SafetyRejected(format!(
                    "SSRF protection blocked private/local host '{host}'"
                )));
            }
            if let Ok(ip) = host.trim_matches(['[', ']']).parse::<IpAddr>() {
                if is_private_ip(ip) {
                    return Err(PezoError::SafetyRejected(format!(
                        "SSRF protection blocked private/loopback IP '{ip}'"
                    )));
                }
            }
        }

        Ok(url)
    }

    async fn fetch_via_obscura(
        &self,
        bin: &PathBuf,
        url: &str,
        max_chars: usize,
    ) -> Result<WebFetchResult> {
        let output = tokio::time::timeout(
            self.timeout,
            Command::new(bin)
                .arg("fetch")
                .arg("--html")
                .arg(url)
                .output(),
        )
        .await
        .map_err(|_| PezoError::Tool("Obscura timed out".into()))?
        .map_err(|e| PezoError::Tool(format!("failed to spawn Obscura: {e}")))?;

        if !output.status.success() {
            let stderr = String::from_utf8_lossy(&output.stderr);
            return Err(PezoError::Tool(format!(
                "Obscura exited with {}: {}",
                output.status,
                stderr.chars().take(200).collect::<String>()
            )));
        }

        let raw_html = String::from_utf8_lossy(&output.stdout).to_string();
        let (title, md, links) = html_to_markdown(&raw_html);
        let (markdown, truncated) = truncate_chars(&md, max_chars);

        info!(url, backend = "obscura", chars = markdown.len(), "Fetched page via Obscura");
        Ok(WebFetchResult {
            url: url.to_string(),
            final_url: url.to_string(),
            title,
            markdown,
            links,
            backend: WebFetchBackend::Obscura,
            status_code: Some(200),
            truncated,
        })
    }

    async fn fetch_http_markdown(&self, url: &Url, max_chars: usize) -> Result<WebFetchResult> {
        let resp = self
            .http
            .get(url.clone())
            .header(
                "Accept",
                "text/html,application/xhtml+xml,text/markdown,text/plain;q=0.9,*/*;q=0.5",
            )
            .send()
            .await
            .map_err(|e| PezoError::Tool(format!("web fetch error for '{url}': {e}")))?;

        let status_code = resp.status().as_u16();
        let final_url = resp.url().to_string();
        let content_type = resp
            .headers()
            .get(reqwest::header::CONTENT_TYPE)
            .and_then(|v| v.to_str().ok())
            .unwrap_or("text/html")
            .to_lowercase();

        if !resp.status().is_success() {
            return Err(PezoError::Tool(format!(
                "web fetch for '{url}' returned HTTP {status_code}"
            )));
        }

        let bytes = resp
            .bytes()
            .await
            .map_err(|e| PezoError::Tool(format!("failed reading body for '{url}': {e}")))?;
        let slice = if bytes.len() > MAX_RESPONSE_BYTES {
            &bytes[..MAX_RESPONSE_BYTES]
        } else {
            &bytes[..]
        };
        let raw_text = String::from_utf8_lossy(slice).to_string();

        let (title, raw_md, links) = if content_type.contains("html") || content_type.contains("xml")
        {
            html_to_markdown(&raw_text)
        } else {
            (None, raw_text, Vec::new())
        };

        let (markdown, truncated) = truncate_chars(&raw_md, max_chars);
        Ok(WebFetchResult {
            url: url.to_string(),
            final_url,
            title,
            markdown,
            links,
            backend: WebFetchBackend::HttpMarkdown,
            status_code: Some(status_code),
            truncated,
        })
    }
}

fn non_empty_env(name: &str) -> Option<String> {
    std::env::var(name)
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
}

fn is_http_url(u: &str) -> bool {
    let lower = u.to_lowercase();
    lower.starts_with("http://") || lower.starts_with("https://")
}

fn percent_encode_query(input: &str) -> String {
    let mut out = String::with_capacity(input.len() * 2);
    for b in input.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char);
            }
            b' ' => out.push('+'),
            _ => {
                out.push_str(&format!("%{b:02X}"));
            }
        }
    }
    out
}

fn percent_decode_str(input: &str) -> String {
    let bytes = input.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let Ok(hex) = std::str::from_utf8(&bytes[i + 1..i + 3]) {
                if let Ok(val) = u8::from_str_radix(hex, 16) {
                    out.push(val);
                    i += 3;
                    continue;
                }
            }
        } else if bytes[i] == b'+' {
            out.push(b' ');
            i += 1;
            continue;
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).to_string()
}

fn unwrap_ddg_href(raw: &str) -> String {
    let decoded = decode_html_entities(raw.trim());
    if decoded.starts_with("//") {
        let with_scheme = format!("https:{decoded}");
        if let Ok(u) = Url::parse(&with_scheme) {
            if let Some((_, v)) = u.query_pairs().find(|(k, _)| k == "uddg") {
                return percent_decode_str(&v);
            }
        }
        return with_scheme;
    }
    if decoded.starts_with("/l/?") {
        let with_scheme = format!("https://duckduckgo.com{decoded}");
        if let Ok(u) = Url::parse(&with_scheme) {
            if let Some((_, v)) = u.query_pairs().find(|(k, _)| k == "uddg") {
                return percent_decode_str(&v);
            }
        }
    }
    decoded
}

fn parse_ddg_html(html: &str, max_results: usize) -> Vec<WebSearchItem> {
    let mut results = Vec::new();
    let mut snippets = Vec::new();

    // Collect result__snippet contents in order
    let mut s_rest = html;
    while let Some(pos) = s_rest.find("result__snippet") {
        let after = &s_rest[pos..];
        let Some(gt) = after.find('>') else { break };
        let body = &after[gt + 1..];
        let end = body
            .find("</a>")
            .or_else(|| body.find("</div>"))
            .unwrap_or(body.len());
        let txt = collapse_inline_ws(&decode_html_entities(&strip_html_tags(&body[..end])));
        snippets.push(txt);
        s_rest = &body[end..];
    }

    let mut rest = html;
    let mut idx = 0usize;
    while results.len() < max_results {
        let Some(pos) = rest.find("result__a") else { break };
        let tag_start = rest[..pos].rfind('<').unwrap_or(pos);
        let Some(tag_end_rel) = rest[tag_start..].find('>') else { break };
        let raw_tag = &rest[tag_start + 1..tag_start + tag_end_rel];
        let after_tag = &rest[tag_start + tag_end_rel + 1..];
        let Some(close_rel) = after_tag.find("</a>") else { break };

        let title = collapse_inline_ws(&decode_html_entities(&strip_html_tags(
            &after_tag[..close_rel],
        )));
        if let Some(href_raw) = extract_attr(raw_tag, "href") {
            let url = unwrap_ddg_href(&href_raw);
            if !title.is_empty() && is_http_url(&url) {
                let snippet = snippets.get(idx).cloned().unwrap_or_default();
                results.push(WebSearchItem {
                    title,
                    url,
                    snippet: truncate_chars(&snippet, 280).0,
                    source: "duckduckgo_html".into(),
                });
            }
        }
        idx += 1;
        rest = &after_tag[close_rel + 4..];
    }
    results
}

fn parse_bing_rss(xml: &str, max_results: usize) -> Vec<WebSearchItem> {
    let mut out = Vec::new();
    let mut rest = xml;
    while out.len() < max_results {
        let Some(item_start) = rest.find("<item>") else { break };
        let after = &rest[item_start + 6..];
        let Some(item_end) = after.find("</item>") else { break };
        let block = &after[..item_end];

        let title = extract_xml_tag(block, "title").unwrap_or_default();
        let link = extract_xml_tag(block, "link").unwrap_or_default();
        let desc = extract_xml_tag(block, "description").unwrap_or_default();

        if !title.is_empty() && is_http_url(&link) {
            out.push(WebSearchItem {
                title: collapse_inline_ws(&decode_html_entities(&strip_html_tags(&title))),
                url: decode_html_entities(link.trim()),
                snippet: truncate_chars(
                    &collapse_inline_ws(&decode_html_entities(&strip_html_tags(&desc))),
                    280,
                )
                .0,
                source: "bing_rss".into(),
            });
        }
        rest = &after[item_end + 7..];
    }
    out
}

fn extract_xml_tag(block: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let start = block.find(&open)? + open.len();
    let end = block[start..].find(&close)? + start;
    let raw = block[start..end].trim();
    let stripped = raw
        .strip_prefix("<![CDATA[")
        .and_then(|s| s.strip_suffix("]]>"))
        .unwrap_or(raw);
    Some(stripped.to_string())
}

fn parse_webview_search_output(raw: &str, max_results: usize) -> Vec<WebSearchItem> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Vec::new();
    }
    // WebView evaluateJavascript may double-encode a JSON string
    let parsed: Value = match serde_json::from_str(trimmed) {
        Ok(Value::String(inner)) => serde_json::from_str(&inner).unwrap_or(Value::Null),
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };
    let mut out = Vec::new();
    if let Some(arr) = parsed.as_array() {
        for r in arr.iter().take(max_results) {
            let title = r["title"].as_str().unwrap_or("").trim();
            let u = r["url"].as_str().unwrap_or("").trim();
            let snippet = r["snippet"].as_str().unwrap_or("").trim();
            if !title.is_empty() && is_http_url(u) {
                out.push(WebSearchItem {
                    title: title.to_string(),
                    url: u.to_string(),
                    snippet: truncate_chars(snippet, 280).0,
                    source: "browser_webview".into(),
                });
            }
        }
    }
    out
}

fn strip_html_tags(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut in_tag = false;
    for ch in input.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => out.push(ch),
            _ => {}
        }
    }
    out
}

/// Lightweight, pure-Rust HTML-to-Markdown converter preserving Arabic & English UTF-8 text.
pub fn html_to_markdown(html: &str) -> (Option<String>, String, Vec<WebLink>) {
    let title = extract_title(html);
    let cleaned = strip_ignored_blocks(html);

    let mut out = String::with_capacity(cleaned.len() / 2);
    let mut links: Vec<WebLink> = Vec::new();
    let mut seen_hrefs = std::collections::HashSet::new();

    let bytes = cleaned.as_bytes();
    let mut i = 0usize;
    let mut in_pre = false;
    let mut active_link_href: Option<String> = None;
    let mut active_link_text = String::new();

    while i < bytes.len() {
        if bytes[i] == b'<' {
            if let Some(rel_end) = cleaned[i..].find('>') {
                let raw_tag = &cleaned[i + 1..i + rel_end];
                let tag_trimmed = raw_tag.trim();
                let is_closing = tag_trimmed.starts_with('/');
                let name = tag_trimmed
                    .trim_start_matches('/')
                    .split(|c: char| c.is_whitespace() || c == '/')
                    .next()
                    .unwrap_or("")
                    .to_lowercase();

                match (is_closing, name.as_str()) {
                    (false, "h1") => push_block(&mut out, "# "),
                    (false, "h2") => push_block(&mut out, "## "),
                    (false, "h3") => push_block(&mut out, "### "),
                    (false, "h4") => push_block(&mut out, "#### "),
                    (false, "h5") => push_block(&mut out, "##### "),
                    (false, "h6") => push_block(&mut out, "###### "),
                    (true, "h1" | "h2" | "h3" | "h4" | "h5" | "h6") => out.push_str("\n\n"),
                    (false, "p" | "section" | "article" | "main" | "tr") => {
                        push_newline_if_needed(&mut out, 2);
                    }
                    (true, "p" | "div" | "section" | "article" | "tr") => {
                        push_newline_if_needed(&mut out, 1);
                    }
                    (false, "br") => out.push('\n'),
                    (false, "hr") => push_block(&mut out, "---\n"),
                    (false, "li") => {
                        push_newline_if_needed(&mut out, 1);
                        out.push_str("- ");
                    }
                    (true, "li") => push_newline_if_needed(&mut out, 1),
                    (false, "blockquote") => push_block(&mut out, "> "),
                    (true, "blockquote") => out.push_str("\n\n"),
                    (false, "pre") => {
                        in_pre = true;
                        push_block(&mut out, "```\n");
                    }
                    (true, "pre") => {
                        in_pre = false;
                        out.push_str("\n```\n\n");
                    }
                    (false, "code") if !in_pre => out.push('`'),
                    (true, "code") if !in_pre => out.push('`'),
                    (false, "strong" | "b") => out.push_str("**"),
                    (true, "strong" | "b") => out.push_str("**"),
                    (false, "em" | "i") => out.push('*'),
                    (true, "em" | "i") => out.push('*'),
                    (false, "a") => {
                        if let Some(href) = extract_attr(raw_tag, "href") {
                            if !href.starts_with("javascript:") && !href.starts_with('#') {
                                active_link_href = Some(href);
                                active_link_text.clear();
                            }
                        }
                    }
                    (true, "a") => {
                        if let Some(href) = active_link_href.take() {
                            let label = active_link_text.trim().to_string();
                            if !label.is_empty() {
                                out.push('[');
                                out.push_str(&label);
                                out.push_str("](");
                                out.push_str(&href);
                                out.push(')');
                                if links.len() < 50 && seen_hrefs.insert(href.clone()) {
                                    links.push(WebLink { text: label, href });
                                }
                            }
                            active_link_text.clear();
                        }
                    }
                    _ => {}
                }

                i += rel_end + 1;
                continue;
            }
        }

        // Plain text segment until next '<'
        let next_lt = cleaned[i..].find('<').map(|off| i + off).unwrap_or(bytes.len());
        let text_raw = &cleaned[i..next_lt];
        let decoded = decode_html_entities(text_raw);

        if active_link_href.is_some() {
            active_link_text.push_str(&collapse_inline_ws(&decoded));
        } else if in_pre {
            out.push_str(&decoded);
        } else {
            let norm = collapse_inline_ws(&decoded);
            if !norm.is_empty() {
                if !out.is_empty()
                    && !out.ends_with(['\n', ' ', '`', '*', '>', '-', '['])
                    && !norm.starts_with([',', '.', ';', ':', '!', '?', ')', ']'])
                {
                    out.push(' ');
                }
                out.push_str(&norm);
            }
        }

        i = next_lt;
    }

    let markdown = normalize_markdown_whitespace(&out);
    (title, markdown, links)
}

fn extract_title(html: &str) -> Option<String> {
    let lower = html.to_lowercase();
    let start = lower.find("<title")?;
    let after_open = html[start..].find('>')? + start + 1;
    let end = lower[after_open..].find("</title>")? + after_open;
    let title = collapse_inline_ws(&decode_html_entities(&html[after_open..end]));
    if title.is_empty() {
        None
    } else {
        Some(title)
    }
}

fn strip_ignored_blocks(html: &str) -> String {
    let mut s = strip_comments(html);
    for tag in ["script", "style", "noscript", "svg", "template", "head"] {
        s = strip_tag_block(&s, tag);
    }
    s
}

fn strip_comments(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(start) = rest.find("<!--") {
        out.push_str(&rest[..start]);
        if let Some(end) = rest[start + 4..].find("-->") {
            rest = &rest[start + 4 + end + 3..];
        } else {
            rest = "";
            break;
        }
    }
    out.push_str(rest);
    out
}

fn strip_tag_block(input: &str, tag: &str) -> String {
    let open_pat = format!("<{tag}");
    let close_pat = format!("</{tag}>");
    let mut out = String::with_capacity(input.len());
    let mut idx = 0usize;
    let lower = input.to_lowercase();

    while idx < input.len() {
        if let Some(rel) = lower[idx..].find(&open_pat) {
            let start = idx + rel;
            let after_name = start + open_pat.len();
            let valid_boundary = input
                .as_bytes()
                .get(after_name)
                .map(|b| b.is_ascii_whitespace() || *b == b'>' || *b == b'/')
                .unwrap_or(false);
            if !valid_boundary {
                out.push_str(&input[idx..after_name]);
                idx = after_name;
                continue;
            }
            out.push_str(&input[idx..start]);
            if let Some(close_rel) = lower[after_name..].find(&close_pat) {
                idx = after_name + close_rel + close_pat.len();
            } else {
                break;
            }
        } else {
            out.push_str(&input[idx..]);
            break;
        }
    }
    out
}

fn extract_attr(raw_tag: &str, attr: &str) -> Option<String> {
    let lower = raw_tag.to_lowercase();
    let needle = format!("{attr}=");
    let pos = lower.find(&needle)?;
    let rest = raw_tag[pos + needle.len()..].trim_start();
    if let Some(stripped) = rest.strip_prefix('"') {
        let end = stripped.find('"')?;
        Some(decode_html_entities(&stripped[..end]))
    } else if let Some(stripped) = rest.strip_prefix('\'') {
        let end = stripped.find('\'')?;
        Some(decode_html_entities(&stripped[..end]))
    } else {
        let end = rest
            .find(|c: char| c.is_whitespace() || c == '>')
            .unwrap_or(rest.len());
        Some(decode_html_entities(&rest[..end]))
    }
}

fn decode_html_entities(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut chars = s.char_indices().peekable();
    while let Some((idx, ch)) = chars.next() {
        if ch == '&' {
            if let Some(semi_rel) = s[idx..].find(';') {
                if semi_rel <= 12 {
                    let entity = &s[idx + 1..idx + semi_rel];
                    let decoded = match entity {
                        "amp" => Some("&".to_string()),
                        "lt" => Some("<".to_string()),
                        "gt" => Some(">".to_string()),
                        "quot" => Some("\"".to_string()),
                        "apos" | "#39" => Some("'".to_string()),
                        "nbsp" => Some(" ".to_string()),
                        "mdash" => Some("—".to_string()),
                        "ndash" => Some("–".to_string()),
                        "hellip" => Some("…".to_string()),
                        e if e.starts_with("#x") || e.starts_with("#X") => {
                            u32::from_str_radix(&e[2..], 16)
                                .ok()
                                .and_then(char::from_u32)
                                .map(|c| c.to_string())
                        }
                        e if e.starts_with('#') => e[1..]
                            .parse::<u32>()
                            .ok()
                            .and_then(char::from_u32)
                            .map(|c| c.to_string()),
                        _ => None,
                    };
                    if let Some(rep) = decoded {
                        out.push_str(&rep);
                        let target = idx + semi_rel;
                        while let Some(&(ci, _)) = chars.peek() {
                            chars.next();
                            if ci == target {
                                break;
                            }
                        }
                        continue;
                    }
                }
            }
        }
        out.push(ch);
    }
    out
}

fn collapse_inline_ws(s: &str) -> String {
    s.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn push_block(out: &mut String, prefix: &str) {
    push_newline_if_needed(out, 2);
    out.push_str(prefix);
}

fn push_newline_if_needed(out: &mut String, count: usize) {
    if out.is_empty() {
        return;
    }
    let existing = out.chars().rev().take_while(|c| *c == '\n').count();
    for _ in existing..count {
        out.push('\n');
    }
}

fn normalize_markdown_whitespace(raw: &str) -> String {
    let mut lines = Vec::new();
    let mut blank_run = 0usize;
    for line in raw.lines() {
        let trimmed = line.trim_end();
        if trimmed.is_empty() {
            blank_run += 1;
            if blank_run <= 1 && !lines.is_empty() {
                lines.push("");
            }
        } else {
            blank_run = 0;
            lines.push(trimmed);
        }
    }
    lines.join("\n").trim().to_string()
}

fn truncate_chars(s: &str, max_chars: usize) -> (String, bool) {
    if s.chars().count() <= max_chars {
        return (s.to_string(), false);
    }
    let truncated: String = s.chars().take(max_chars).collect();
    (format!("{truncated}\n\n...[truncated]"), true)
}

fn is_private_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_broadcast()
                || v4.is_unspecified()
        }
        IpAddr::V6(v6) => v6.is_loopback() || v6.is_unspecified() || v6.is_unique_local(),
    }
}

fn find_binary_on_path(bin: &str) -> Option<PathBuf> {
    let path_var = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path_var) {
        let candidate = dir.join(bin);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::{http::StatusCode, response::Html, routing::get, Json, Router};

    #[test]
    fn converts_bilingual_html_to_clean_markdown_and_strips_scripts() {
        let html = r#"
        <html>
          <head><title>Pezo &amp; Docs — بيزو</title><style>body{color:red}</style></head>
          <body>
            <script>alert("xss")</script>
            <h1>مرحباً في Pezo</h1>
            <p>Lightweight <strong>Rust</strong> agent with <a href="https://example.com/docs">Docs</a>.</p>
            <ul><li>Fast</li><li>Safe</li></ul>
            <pre><code>cargo test --workspace</code></pre>
          </body>
        </html>
        "#;

        let (title, md, links) = html_to_markdown(html);
        assert_eq!(title.as_deref(), Some("Pezo & Docs — بيزو"));
        assert!(md.contains("# مرحباً في Pezo"));
        assert!(md.contains("**Rust**"));
        assert!(md.contains("[Docs](https://example.com/docs)"));
        assert!(md.contains("- Fast"));
        assert!(md.contains("cargo test --workspace"));
        assert!(!md.contains("alert("));
        assert!(!md.contains("color:red"));
        assert_eq!(links.len(), 1);
    }

    #[tokio::test]
    async fn blocks_ssrf_by_default_and_fetches_http_html_cleanly() {
        let cfg = WebConfig {
            obscura_bin: None,
            timeout_secs: 10,
        };
        let strict = WebFetcher::from_config(&cfg).unwrap();
        let blocked = strict
            .fetch(&WebFetchRequest {
                url: "http://127.0.0.1:8080/secret".into(),
                render_js: false,
                max_chars: None,
            })
            .await;
        assert!(matches!(blocked, Err(PezoError::SafetyRejected(_))));

        let app = Router::new().route(
            "/article",
            get(|| async {
                Html("<html><head><title>Test Page</title></head><body><h2>Hello Pezo</h2><p>Clean markdown output.</p></body></html>")
            }),
        );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let mut test_fetcher = WebFetcher::from_config(&cfg).unwrap();
        test_fetcher.allow_private_ips = true;
        let res = test_fetcher
            .fetch(&WebFetchRequest {
                url: format!("http://{addr}/article"),
                render_js: true,
                max_chars: Some(2000),
            })
            .await
            .unwrap();

        assert_eq!(res.backend, WebFetchBackend::HttpMarkdown);
        assert_eq!(res.title.as_deref(), Some("Test Page"));
        assert!(res.markdown.contains("## Hello Pezo"));
        assert!(res.markdown.contains("Clean markdown output."));
    }

    #[tokio::test]
    async fn web_search_falls_back_on_202_and_429_rate_limits() {
        let app = Router::new()
            .route(
                "/ddg",
                get(|| async { (StatusCode::ACCEPTED, "anomaly-modal challenge") }),
            )
            .route(
                "/searx/search",
                get(|| async { (StatusCode::TOO_MANY_REQUESTS, "rate limited") }),
            )
            .route(
                "/bing",
                get(|| async {
                    r#"<?xml version="1.0"?><rss><channel><item><title>Rust Official</title><link>https://www.rust-lang.org/</link><description>Fast systems language</description></item></channel></rss>"#
                }),
            )
            .route(
                "/wiki_ar",
                get(|| async {
                    Json(json!(["بايثون", ["بايثون"], ["لغة برمجة عالية المستوى"], ["https://ar.wikipedia.org/wiki/%D8%A8%D8%A7%D9%8A%D8%AB%D9%88%D9%86"]]))
                }),
            );
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        let cfg = WebConfig {
            obscura_bin: None,
            timeout_secs: 10,
        };
        let mut fetcher = WebFetcher::from_config(&cfg).unwrap();
        fetcher.endpoints.ddg_html_url = format!("http://{addr}/ddg");
        fetcher.endpoints.searxng_url_override = Some(format!("http://{addr}/searx"));
        fetcher.endpoints.bing_rss_url = format!("http://{addr}/bing");
        fetcher.endpoints.wiki_ar_url = format!("http://{addr}/wiki_ar");

        // English falls back past 202 (DDG) and 429 (SearXNG) to Bing RSS
        let en = fetcher
            .search(
                &WebSearchRequest {
                    query: "rust programming".into(),
                    max_results: 5,
                },
                None,
            )
            .await
            .unwrap();
        assert_eq!(en.provider_used, "bing_rss");
        assert_eq!(en.results[0].url, "https://www.rust-lang.org/");
        assert!(en.fallback_chain_tried.iter().any(|s| s.contains("202")));
        assert!(en.fallback_chain_tried.iter().any(|s| s.contains("429")));

        // Arabic skips Bing RSS and falls back cleanly to Arabic Wikipedia OpenSearch
        let ar = fetcher
            .search(
                &WebSearchRequest {
                    query: "لغة بايثون".into(),
                    max_results: 5,
                },
                None,
            )
            .await
            .unwrap();
        assert_eq!(ar.provider_used, "wikipedia_ar");
        assert!(ar.results[0].url.contains("ar.wikipedia.org"));
        assert!(!ar.fallback_chain_tried.iter().any(|s| s.starts_with("bing_rss")));

        // DDG HTML redirect unwrap test
        let ddg_sample = r#"<a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fguide">Example Guide</a><a class="result__snippet">Helpful summary</a>"#;
        let parsed = parse_ddg_html(ddg_sample, 5);
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].url, "https://example.com/guide");
        assert_eq!(parsed[0].snippet, "Helpful summary");
    }

    #[tokio::test]
    async fn live_web_search_returns_real_results() {
        let cfg = WebConfig {
            obscura_bin: None,
            timeout_secs: 15,
        };
        let fetcher = WebFetcher::from_config(&cfg).unwrap();

        let en = fetcher
            .search(
                &WebSearchRequest {
                    query: "Rust programming language".into(),
                    max_results: 5,
                },
                None,
            )
            .await
            .unwrap();
        assert!(
            !en.results.is_empty(),
            "expected live English search results, tried={:?}",
            en.fallback_chain_tried
        );
        assert!(en.results[0].url.starts_with("http"));
        assert!(!en.results[0].title.is_empty());

        let ar = fetcher
            .search(
                &WebSearchRequest {
                    query: "الذكاء الاصطناعي".into(),
                    max_results: 3,
                },
                None,
            )
            .await
            .unwrap();
        assert!(
            !ar.results.is_empty(),
            "expected live Arabic search results, tried={:?}",
            ar.fallback_chain_tried
        );
        assert!(ar.results[0].url.starts_with("http"));
    }
}
