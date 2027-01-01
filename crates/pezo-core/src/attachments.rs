use std::io::Read;

use base64::Engine as _;
use flate2::read::{DeflateDecoder, ZlibDecoder};

use crate::agent::ChatAttachment;
use crate::error::{PezoError, Result};
use crate::llm::ImageAttachment;

/// ~4 MB raw image limit once base64-encoded.
pub const MAX_IMAGE_BASE64_LEN: usize = 5_500_000;
/// Maximum extracted text characters accepted per attached document/file.
pub const MAX_ATTACHMENT_TEXT_CHARS: usize = 12_000;
/// Total character budget across all non-image text/code/PDF attachments in one turn.
pub const MAX_TOTAL_ATTACHMENT_CHARS: usize = 24_000;

#[derive(Debug, Default)]
pub struct ProcessedAttachments {
    pub images: Vec<ImageAttachment>,
    pub doc_context: String,
    pub labels: Vec<String>,
    pub tools_used: Vec<String>,
    pub pending_urls: Vec<String>,
}

/// Normalizes an image attachment (strips optional `data:image/...;base64,` URI prefix,
/// validates non-empty base64 and size limit, and normalizes supported MIME types).
pub fn normalize_image_attachment(mime: &str, raw_b64: &str) -> Result<ImageAttachment> {
    let trimmed = raw_b64.trim();
    if trimmed.is_empty() {
        return Err(PezoError::Config("image attachment base64 data is empty".into()));
    }

    let (detected_mime, payload) = if let Some(rest) = trimmed.strip_prefix("data:") {
        if let Some((meta, data)) = rest.split_once(',') {
            let m = meta.split(';').next().unwrap_or("").trim();
            (Some(m), data.trim())
        } else {
            (None, trimmed)
        }
    } else {
        (None, trimmed)
    };

    let compact: String = payload.chars().filter(|c| !c.is_whitespace()).collect();
    if compact.is_empty() {
        return Err(PezoError::Config("image attachment payload is empty".into()));
    }
    if compact.len() > MAX_IMAGE_BASE64_LEN {
        return Err(PezoError::Config(format!(
            "image attachment too large ({} bytes base64; max {})",
            compact.len(),
            MAX_IMAGE_BASE64_LEN
        )));
    }

    let candidate_mime = detected_mime
        .filter(|s| !s.is_empty())
        .unwrap_or(mime.trim())
        .to_lowercase();
    let normalized_mime = match candidate_mime.as_str() {
        "image/png" | "png" => "image/png",
        "image/webp" | "webp" => "image/webp",
        "image/gif" | "gif" => "image/gif",
        "image/jpg" | "image/jpeg" | "jpeg" | "jpg" | "" => "image/jpeg",
        other if other.starts_with("image/") => "image/jpeg",
        _ => "image/jpeg",
    }
    .to_string();

    Ok(ImageAttachment {
        mime_type: normalized_mime,
        base64_data: compact,
    })
}

/// Extracts readable text from BOTH uncompressed PDF literal strings `(...)` AND
/// `/FlateDecode` compressed `stream ... endstream` blocks using pure-Rust `flate2`.
pub fn extract_pdf_text_from_bytes(bytes: &[u8], max_chars: usize) -> String {
    if bytes.is_empty() || max_chars == 0 {
        return String::new();
    }

    let mut out = String::new();
    let mut seen_chunks = std::collections::HashSet::new();

    // 1) Inspect PDF streams and decompress `/FlateDecode` blocks when present.
    let stream_marker = b"stream";
    let endstream_marker = b"endstream";
    let mut cursor = 0usize;
    while cursor < bytes.len() && out.chars().count() < max_chars {
        let Some(rel_pos) = find_subslice(&bytes[cursor..], stream_marker) else {
            break;
        };
        let stream_kw_pos = cursor + rel_pos;
        let after_kw = stream_kw_pos + stream_marker.len();

        // Ensure this is an actual `stream` keyword (preceded by whitespace or `>`).
        let prev_ok = stream_kw_pos == 0
            || matches!(bytes[stream_kw_pos - 1], b'\n' | b'\r' | b' ' | b'\t' | b'>');
        let next_start = if bytes.get(after_kw..after_kw + 2) == Some(b"\r\n") {
            Some(after_kw + 2)
        } else if bytes.get(after_kw) == Some(&b'\n') || bytes.get(after_kw) == Some(&b'\r') {
            Some(after_kw + 1)
        } else {
            None
        };

        let Some(data_start) = next_start.filter(|_| prev_ok) else {
            cursor = after_kw;
            continue;
        };

        let Some(rel_end) = find_subslice(&bytes[data_start..], endstream_marker) else {
            break;
        };
        let mut data_end = data_start + rel_end;
        while data_end > data_start && matches!(bytes[data_end - 1], b'\r' | b'\n') {
            data_end -= 1;
        }
        let dict_start = stream_kw_pos.saturating_sub(256);
        let dict_slice = &bytes[dict_start..stream_kw_pos];
        let is_flate = find_subslice(dict_slice, b"FlateDecode").is_some();
        let raw_stream = &bytes[data_start..data_end];

        if is_flate && !raw_stream.is_empty() {
            if let Some(decompressed) = try_decompress_pdf_stream(raw_stream) {
                extract_pdf_literal_strings(&decompressed, &mut out, &mut seen_chunks, max_chars);
            }
        } else if !raw_stream.is_empty() {
            extract_pdf_literal_strings(raw_stream, &mut out, &mut seen_chunks, max_chars);
        }

        cursor = data_start + rel_end + endstream_marker.len();
    }

    // 2) Also scan raw bytes for direct uncompressed literal strings if streams yielded little text.
    if out.chars().count() < 24 {
        extract_pdf_literal_strings(bytes, &mut out, &mut seen_chunks, max_chars);
    }

    let cleaned = out.split_whitespace().collect::<Vec<_>>().join(" ");
    truncate_utf8_chars(&cleaned, max_chars).0
}

fn try_decompress_pdf_stream(raw: &[u8]) -> Option<Vec<u8>> {
    const MAX_DECOMPRESSED: u64 = 4 * 1024 * 1024;
    let mut buf = Vec::new();
    if ZlibDecoder::new(raw)
        .take(MAX_DECOMPRESSED)
        .read_to_end(&mut buf)
        .is_ok()
        && !buf.is_empty()
    {
        return Some(buf);
    }
    buf.clear();
    if DeflateDecoder::new(raw)
        .take(MAX_DECOMPRESSED)
        .read_to_end(&mut buf)
        .is_ok()
        && !buf.is_empty()
    {
        return Some(buf);
    }
    None
}

fn extract_pdf_literal_strings(
    data: &[u8],
    out: &mut String,
    seen: &mut std::collections::HashSet<String>,
    max_chars: usize,
) {
    let mut i = 0usize;
    while i < data.len() && out.chars().count() < max_chars {
        if data[i] != b'(' {
            i += 1;
            continue;
        }
        i += 1;
        let mut depth = 1i32;
        let mut bytes_buf = Vec::new();
        while i < data.len() && depth > 0 {
            let b = data[i];
            if b == b'\\' && i + 1 < data.len() {
                i += 1;
                match data[i] {
                    b'n' => bytes_buf.push(b'\n'),
                    b'r' => bytes_buf.push(b' '),
                    b't' => bytes_buf.push(b' '),
                    b'(' => bytes_buf.push(b'('),
                    b')' => bytes_buf.push(b')'),
                    b'\\' => bytes_buf.push(b'\\'),
                    b'b' | b'f' => bytes_buf.push(b' '),
                    b'\r' => {
                        if data.get(i + 1) == Some(&b'\n') {
                            i += 1;
                        }
                    }
                    b'\n' => {}
                    other => bytes_buf.push(other),
                }
                i += 1;
                continue;
            }
            if b == b'(' {
                depth += 1;
                bytes_buf.push(b);
            } else if b == b')' {
                depth -= 1;
                if depth > 0 {
                    bytes_buf.push(b);
                }
            } else {
                bytes_buf.push(b);
            }
            i += 1;
            if bytes_buf.len() > 4096 {
                break;
            }
        }
        if bytes_buf.len() < 2 {
            continue;
        }
        let decoded = String::from_utf8(bytes_buf.clone())
            .unwrap_or_else(|_| bytes_buf.iter().map(|&c| c as char).collect());
        let chunk = decoded.trim();
        if is_readable_pdf_chunk(chunk) && seen.insert(chunk.to_string()) {
            if !out.is_empty() {
                out.push(' ');
            }
            out.push_str(chunk);
        }
    }
}

fn is_readable_pdf_chunk(chunk: &str) -> bool {
    let total = chunk.chars().count();
    if total < 2 {
        return false;
    }
    let readable = chunk
        .chars()
        .filter(|c| {
            c.is_alphanumeric()
                || *c == ' '
                || *c == '.'
                || *c == ','
                || *c == ':'
                || *c == '-'
                || *c == '/'
                || ('\u{0600}'..='\u{06FF}').contains(c)
        })
        .count();
    (readable as f32 / total as f32) >= 0.65
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || needle.len() > haystack.len() {
        return None;
    }
    haystack.windows(needle.len()).position(|w| w == needle)
}

/// Safely truncates UTF-8 text at a char boundary and reports `(truncated, total_chars)`.
pub fn truncate_utf8_chars(s: &str, max_chars: usize) -> (String, usize) {
    let total = s.chars().count();
    if total <= max_chars {
        return (s.to_string(), total);
    }
    let clipped: String = s.chars().take(max_chars).collect();
    (clipped, total)
}

/// Prepares a text or source code attachment with line count metadata and safe UTF-8 truncation.
pub fn prepare_text_or_code_attachment(name: &str, raw_text: &str, max_chars: usize) -> String {
    let trimmed = raw_text.trim();
    if trimmed.is_empty() {
        return String::new();
    }
    let ext = name
        .rsplit('.')
        .next()
        .filter(|_| name.contains('.'))
        .unwrap_or("txt")
        .to_lowercase();
    let line_count = trimmed.lines().count();
    let (excerpt, total_chars) = truncate_utf8_chars(trimmed, max_chars);
    let shown_chars = excerpt.chars().count();
    if total_chars > max_chars {
        format!(
            "[File: {name} | type: {ext} | lines: {line_count}]\n{excerpt}\n[... truncated, showing {shown_chars} of {total_chars} chars]"
        )
    } else {
        format!("[File: {name} | type: {ext} | lines: {line_count}]\n{excerpt}")
    }
}

/// Processes all chat attachments under strict image size and total text character guards.
pub fn process_attachments(attachments: &[ChatAttachment]) -> ProcessedAttachments {
    let mut out = ProcessedAttachments::default();
    let mut remaining_budget = MAX_TOTAL_ATTACHMENT_CHARS;

    for att in attachments {
        let kind = att.kind.trim().to_lowercase();
        let label = if att.name.trim().is_empty() {
            att.url.clone().unwrap_or_else(|| kind.clone())
        } else {
            att.name.clone()
        };
        out.labels.push(label.clone());

        match kind.as_str() {
            "image" => {
                if let Some(ref b64) = att.base64_data {
                    if let Ok(img) = normalize_image_attachment(&att.mime_type, b64) {
                        out.images.push(img);
                        if !out.tools_used.iter().any(|t| t == "Vision") {
                            out.tools_used.push("Vision".into());
                        }
                    }
                }
            }
            "document" | "pdf" | "file" => {
                if remaining_budget == 0 {
                    continue;
                }
                let per_file_cap = MAX_ATTACHMENT_TEXT_CHARS.min(remaining_budget);
                let is_pdf = kind == "pdf"
                    || att.mime_type.to_lowercase().contains("pdf")
                    || label.to_lowercase().ends_with(".pdf");

                let extracted = att
                    .text_content
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(|s| s.to_string())
                    .or_else(|| {
                        if is_pdf {
                            att.base64_data.as_deref().and_then(|b64| {
                                let cleaned = b64
                                    .split_once(',')
                                    .map(|(_, d)| d)
                                    .unwrap_or(b64)
                                    .trim();
                                let bytes = base64::engine::general_purpose::STANDARD
                                    .decode(cleaned)
                                    .ok()?;
                                let text = extract_pdf_text_from_bytes(&bytes, per_file_cap);
                                (!text.trim().is_empty()).then_some(text)
                            })
                        } else {
                            None
                        }
                    });

                if let Some(content) = extracted {
                    let formatted = prepare_text_or_code_attachment(&label, &content, per_file_cap);
                    let used = formatted.chars().count();
                    remaining_budget = remaining_budget.saturating_sub(used);
                    out.doc_context.push_str(&format!(
                        "\n\n--- Attached File ({label}) ---\n{formatted}\n--- End File ---"
                    ));
                    let tag = if is_pdf { "Read PDF" } else { "Read File" };
                    if !out.tools_used.iter().any(|t| t == tag) {
                        out.tools_used.push(tag.into());
                    }
                }
            }
            "url" => {
                if let Some(ref url_str) = att.url {
                    let u = url_str.trim();
                    if !u.is_empty() {
                        out.pending_urls.push(u.to_string());
                    }
                }
            }
            _ => {}
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::ZlibEncoder;
    use flate2::Compression;
    use std::io::Write;

    #[test]
    fn normalizes_image_data_uri_and_rejects_oversized() {
        let img = normalize_image_attachment("", "data:image/png;base64,iVBORw0KGgo=\n").unwrap();
        assert_eq!(img.mime_type, "image/png");
        assert_eq!(img.base64_data, "iVBORw0KGgo=");

        let huge = "A".repeat(MAX_IMAGE_BASE64_LEN + 10);
        assert!(normalize_image_attachment("image/jpeg", &huge).is_err());
        assert!(normalize_image_attachment("image/jpeg", "   ").is_err());
    }

    #[test]
    fn extracts_pdf_text_from_uncompressed_and_flatedecode_streams() {
        let uncompressed = b"%PDF-1.4\n1 0 obj\n<< /Length 44 >>\nstream\nBT (Hello Pezo PDF) Tj (Arabic Report 2027) Tj ET\nendstream\nendobj\n";
        let got_plain = extract_pdf_text_from_bytes(uncompressed, 5000);
        assert!(got_plain.contains("Hello Pezo PDF"), "got: {got_plain}");
        assert!(got_plain.contains("Arabic Report 2027"), "got: {got_plain}");

        let payload = b"BT /F1 12 Tf (FlateDecode Compressed Summary) Tj (Phase 3 Verified) Tj ET";
        let mut enc = ZlibEncoder::new(Vec::new(), Compression::default());
        enc.write_all(payload).unwrap();
        let compressed = enc.finish().unwrap();

        let mut pdf = Vec::new();
        pdf.extend_from_slice(b"%PDF-1.4\n1 0 obj\n<< /Filter /FlateDecode /Length ");
        pdf.extend_from_slice(compressed.len().to_string().as_bytes());
        pdf.extend_from_slice(b" >>\nstream\n");
        pdf.extend_from_slice(&compressed);
        pdf.extend_from_slice(b"\nendstream\nendobj\n%%EOF");

        let got_flate = extract_pdf_text_from_bytes(&pdf, 5000);
        assert!(
            got_flate.contains("FlateDecode Compressed Summary"),
            "got: {got_flate}"
        );
        assert!(got_flate.contains("Phase 3 Verified"), "got: {got_flate}");
    }

    #[test]
    fn truncates_arabic_and_rust_code_safely_at_utf8_boundaries() {
        let sample = "fn مرحبا() {\n    // شرح عربي طويل جداً للاختبار\n}\n".repeat(400);
        let prepared = prepare_text_or_code_attachment("main.rs", &sample, 200);
        assert!(prepared.contains("[File: main.rs | type: rs | lines:"));
        assert!(prepared.contains("truncated, showing 200 of"));
    }
}
