//! Minimal HTTP/1.1 surface on port 53317: the upload page, device registration,
//! the offer (request/accept/decline) API, and file download for accepted offers.
use anyhow::Result;
use serde_json::json;
use std::collections::HashMap;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::hub;
use crate::protocol::safe_basename;
use crate::settings;
use crate::state;
use crate::web;

const MAX_HEADER: usize = 32 * 1024;
const MAX_JSON: usize = 8 * 1024;
/// Offer requests carry the optional preview image (base64, up to 200 KB JPEG).
const MAX_OFFER_JSON: usize = 512 * 1024;
const MAX_NAME_HEADER: usize = 1024;
const CHUNK: usize = 256 * 1024;

fn find_subslice(hay: &[u8], needle: &[u8]) -> Option<usize> {
    hay.windows(needle.len()).position(|w| w == needle)
}

fn hexval(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Percent-decode a header value (used for filenames and display names).
fn pct_decode(s: &str) -> Option<String> {
    let b = s.as_bytes();
    let mut out = Vec::with_capacity(b.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'%' {
            if i + 2 >= b.len() {
                return None;
            }
            let hi = hexval(b[i + 1])?;
            let lo = hexval(b[i + 2])?;
            out.push((hi << 4) | lo);
            i += 3;
        } else {
            out.push(b[i]);
            i += 1;
        }
    }
    String::from_utf8(out).ok()
}

fn pct_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// ASCII-safe fallback filename for the Content-Disposition header.
fn ascii_fallback(name: &str) -> String {
    name.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ' ' | '(' | ')') {
                c
            } else {
                '_'
            }
        })
        .take(120)
        .collect()
}

fn reason(code: u16) -> &'static str {
    match code {
        200 => "OK",
        204 => "No Content",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        405 => "Method Not Allowed",
        409 => "Conflict",
        410 => "Gone",
        411 => "Length Required",
        413 => "Payload Too Large",
        431 => "Request Header Fields Too Large",
        500 => "Internal Server Error",
        502 => "Bad Gateway",
        _ => "Error",
    }
}

async fn respond_bytes(sock: &mut TcpStream, code: u16, ctype: &str, body: &[u8]) -> Result<()> {
    let head = format!(
        "HTTP/1.1 {code} {}\r\nContent-Type: {ctype}\r\nContent-Length: {}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n",
        reason(code),
        body.len()
    );
    let _ = sock.write_all(head.as_bytes()).await;
    let _ = sock.write_all(body).await;
    let _ = sock.flush().await;
    Ok(())
}

async fn respond(sock: &mut TcpStream, code: u16, ctype: &str, body: &str) -> Result<()> {
    respond_bytes(sock, code, ctype, body.as_bytes()).await
}

async fn respond_json(sock: &mut TcpStream, code: u16, value: serde_json::Value) -> Result<()> {
    respond(sock, code, "application/json", &value.to_string()).await
}

/// Settings + the folder actually in effect (hub's copy is authoritative at runtime).
fn settings_json() -> serde_json::Value {
    json!({
        "recv_dir": hub::recv_dir().to_string_lossy(),
        "default_recv_dir": settings::default_recv_dir().to_string_lossy(),
        "locked": settings::env_locked().is_some(),
    })
}

/// `POST /api/settings` with `{"recv_dir": "/some/folder"}` (or `""` / `{"reset": true}`
/// to go back to the default). Creates the folder, persists it, and points the hub at it.
async fn apply_settings(sock: &mut TcpStream, body: &serde_json::Value) -> Result<()> {
    if settings::env_locked().is_some() {
        respond_json(
            sock,
            409,
            json!({"error": "the download folder is fixed by OVERSHIP_RECV_DIR"}),
        )
        .await?;
        return Ok(());
    }
    let raw = body["recv_dir"].as_str().unwrap_or("").trim();
    let reset = raw.is_empty();
    let requested = if reset {
        settings::default_recv_dir().to_string_lossy().into_owned()
    } else {
        raw.to_string()
    };
    let dir = match settings::resolve_dir(&requested) {
        Ok(d) => d,
        Err(e) => {
            respond_json(sock, 400, json!({"error": e})).await?;
            return Ok(());
        }
    };
    let mut s = settings::load();
    s.recv_dir = if reset {
        None
    } else {
        Some(dir.to_string_lossy().into_owned())
    };
    if let Err(e) = settings::save(&s) {
        respond_json(sock, 500, json!({"error": e})).await?;
        return Ok(());
    }
    hub::set_recv_dir(dir.clone());
    state::set_recv_dir(&dir.to_string_lossy());
    println!("[overship] downloads folder is now {}", dir.display());
    respond_json(
        sock,
        200,
        json!({"ok": true, "recv_dir": dir.to_string_lossy(), "display": settings::display_dir(&dir.to_string_lossy())}),
    )
    .await
}

fn status_for(msg: &str) -> u16 {
    let m = msg.to_lowercase();
    if m.contains("unknown") {
        404
    } else if m.contains("bad")
        || m.contains("unsafe")
        || m.contains("missing")
        || m.contains("required")
        || m.contains("must be")
        || m.contains("does not match")
        || m.contains("only accepted")
    {
        400
    } else {
        // already …, no longer …, offer is pending, belongs to another sender, …
        409
    }
}

pub async fn handle(mut sock: TcpStream, first8: [u8; 8]) -> Result<()> {
    // Changing settings (download folder) is only allowed from this machine itself.
    let from_this_machine = sock.peer_addr().map(|a| a.ip().is_loopback()).unwrap_or(false);
    let mut buf: Vec<u8> = Vec::with_capacity(4096);
    buf.extend_from_slice(&first8);
    let header_end = loop {
        if let Some(pos) = find_subslice(&buf, b"\r\n\r\n") {
            break pos;
        }
        if buf.len() > MAX_HEADER {
            respond(&mut sock, 431, "text/plain; charset=utf-8", "headers too large").await?;
            return Ok(());
        }
        let mut chunk = [0u8; 4096];
        let n = sock.read(&mut chunk).await?;
        if n == 0 {
            return Ok(());
        }
        buf.extend_from_slice(&chunk[..n]);
    };

    let head = String::from_utf8_lossy(&buf[..header_end]).to_string();
    let mut lines = head.split("\r\n");
    let req_line = lines.next().unwrap_or("");
    let mut parts = req_line.split_whitespace();
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("/").to_string();
    let (path, query) = match target.split_once('?') {
        Some((p, q)) => (p.to_string(), q.to_string()),
        None => (target.clone(), String::new()),
    };
    let mut headers: HashMap<String, String> = HashMap::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    let prefix: &[u8] = &buf[header_end + 4..];
    let qparam = |key: &str| -> Option<String> {
        query.split('&').find_map(|kv| {
            let (k, v) = kv.split_once('=')?;
            if k == key {
                pct_decode(&v.replace('+', " ")).or_else(|| Some(v.to_string()))
            } else {
                None
            }
        })
    };

    if method == "OPTIONS" {
        respond(&mut sock, 204, "text/plain", "").await?;
        return Ok(());
    }

    // /api/offers/<id>[/action]
    if let Some(rest) = path.strip_prefix("/api/offers/") {
        let segs: Vec<&str> = rest.split('/').filter(|s| !s.is_empty()).collect();
        match (method.as_str(), segs.as_slice()) {
            ("GET", [id]) => match hub::offer_status(id) {
                Some(body) => respond(&mut sock, 200, "application/json", &body).await?,
                None => respond_json(&mut sock, 404, json!({"error": "unknown offer"})).await?,
            },
            ("POST", [id, "accept"]) => match hub::accept(id).await {
                Ok(()) => respond_json(&mut sock, 200, json!({"ok": true})).await?,
                Err(e) => respond_json(&mut sock, status_for(&e), json!({"error": e})).await?,
            },
            ("POST", [id, "decline"]) => match hub::decline(id).await {
                Ok(()) => respond_json(&mut sock, 200, json!({"ok": true})).await?,
                Err(e) => respond_json(&mut sock, status_for(&e), json!({"error": e})).await?,
            },
            ("GET", [id, "preview"]) => match hub::preview(id) {
                Some(bytes) => respond_bytes(&mut sock, 200, "image/jpeg", &bytes).await?,
                None => respond_json(&mut sock, 404, json!({"error": "no preview for this offer"})).await?,
            },
            ("GET", [id, "content"]) => match hub::content(id).await {
                Ok(c) => stream_file(&mut sock, c).await?,
                Err(e) => respond_json(&mut sock, status_for(&e), json!({"error": e})).await?,
            },
            ("POST", [id, "content"]) => receive_content(&mut sock, prefix, &headers, id).await?,
            _ => respond_json(&mut sock, 404, json!({"error": "not found"})).await?,
        }
        return Ok(());
    }

    match (method.as_str(), path.as_str()) {
        ("GET", "/") | ("GET", "/index.html") => {
            let recv_display = settings::display_dir(&hub::recv_dir().to_string_lossy());
            let page = web::upload_page(&state::device(), &recv_display);
            respond(&mut sock, 200, "text/html; charset=utf-8", &page).await?;
        }
        ("GET", "/api/status") => {
            respond(&mut sock, 200, "application/json", &state::status_json()).await?;
        }
        ("GET", "/api/devices") => {
            respond(&mut sock, 200, "application/json", &state::status_json()).await?;
        }
        ("GET", "/api/state") => {
            let id = qparam("id").unwrap_or_default();
            match hub::poll_state(&id) {
                Some(body) => respond(&mut sock, 200, "application/json", &body).await?,
                None => {
                    respond_json(&mut sock, 410, json!({"error": "unknown device", "rejoin": true})).await?
                }
            }
        }
        ("POST", "/api/join") => {
            let body = match read_json_body(&mut sock, prefix, &headers).await {
                Ok(b) => b,
                Err(code) => {
                    respond_json(&mut sock, code, json!({"error": "invalid body"})).await?;
                    return Ok(());
                }
            };
            let name = body["name"].as_str().unwrap_or("");
            let existing = body["id"].as_str();
            let (id, name) = hub::join(name, existing);
            respond_json(&mut sock, 200, json!({"id": id, "name": name})).await?;
        }
        ("POST", "/api/offers") => {
            create_offer(&mut sock, prefix, &headers, from_this_machine).await?;
        }
        ("POST", "/api/remote-offers") => {
            let body = match read_json_body(&mut sock, prefix, &headers).await {
                Ok(b) => b,
                Err(code) => {
                    respond_json(&mut sock, code, json!({"error": "invalid body"})).await?;
                    return Ok(());
                }
            };
            match hub::add_remote_offer(&body) {
                Ok(()) => respond_json(&mut sock, 200, json!({"ok": true})).await?,
                Err(e) => respond_json(&mut sock, 400, json!({"error": e})).await?,
            }
        }
        ("GET", "/api/settings") => {
            respond_json(&mut sock, 200, settings_json()).await?;
        }
        ("POST", "/api/settings") => {
            if !from_this_machine {
                respond_json(&mut sock, 403, json!({"error": "settings can only be changed on the laptop itself"})).await?;
                return Ok(());
            }
            let body = match read_json_body(&mut sock, prefix, &headers).await {
                Ok(b) => b,
                Err(code) => {
                    respond_json(&mut sock, code, json!({"error": "invalid body"})).await?;
                    return Ok(());
                }
            };
            apply_settings(&mut sock, &body).await?;
        }
        ("GET", "/favicon.ico") => respond(&mut sock, 204, "image/x-icon", "").await?,
        (
            _,
            "/" | "/index.html" | "/api/join" | "/api/offers" | "/api/remote-offers" | "/api/state"
            | "/api/settings",
        ) => {
            respond_json(&mut sock, 405, json!({"error": "method not allowed"})).await?;
        }
        _ => respond_json(&mut sock, 404, json!({"error": "not found"})).await?,
    }
    Ok(())
}

/// Read and parse a small JSON body (bounded by MAX_JSON).
async fn read_json_body(
    sock: &mut TcpStream,
    prefix: &[u8],
    headers: &HashMap<String, String>,
) -> Result<serde_json::Value, u16> {
    read_json_body_limit(sock, prefix, headers, MAX_JSON).await
}

async fn read_json_body_limit(
    sock: &mut TcpStream,
    prefix: &[u8],
    headers: &HashMap<String, String>,
    max: usize,
) -> Result<serde_json::Value, u16> {
    let total = headers
        .get("content-length")
        .and_then(|v| v.trim().parse::<usize>().ok())
        .unwrap_or(0);
    if total > max {
        return Err(413);
    }
    let mut body = prefix[..prefix.len().min(total)].to_vec();
    while body.len() < total {
        let mut chunk = [0u8; 2048];
        let want = (total - body.len()).min(chunk.len());
        let n = sock.read(&mut chunk[..want]).await.map_err(|_| 400u16)?;
        if n == 0 {
            return Err(400);
        }
        body.extend_from_slice(&chunk[..n]);
    }
    serde_json::from_slice(&body).map_err(|_| 400)
}

/// `POST /api/offers`: create an offer from JSON metadata only. Nothing but the
/// name, size and an optional preview image (a tiny JPEG, base64) is sent now; the
/// recipient is asked first and the bytes follow only after they accept
/// (`POST /api/offers/<id>/content`).
///
/// Body: `{to_id, file, size, from_id, from_name, preview?, path?}`.
/// `path` names a file that already lives on this laptop (widget / drag-and-drop);
/// it is only accepted from loopback and the file itself is handed over on accept.
async fn create_offer(
    sock: &mut TcpStream,
    prefix: &[u8],
    headers: &HashMap<String, String>,
    from_this_machine: bool,
) -> Result<()> {
    let body = match read_json_body_limit(sock, prefix, headers, MAX_OFFER_JSON).await {
        Ok(b) => b,
        Err(code) => {
            let msg = if code == 413 { "offer request too large" } else { "invalid JSON body" };
            respond_json(sock, code, json!({"error": msg})).await?;
            return Ok(());
        }
    };
    let to_id = body["to_id"].as_str().unwrap_or("").trim().to_string();
    if to_id.is_empty() || to_id.len() > 80 {
        respond_json(sock, 400, json!({"error": "missing recipient"})).await?;
        return Ok(());
    }
    let path_raw = body["path"].as_str().unwrap_or("").trim().to_string();
    let mut raw_name = body["file"].as_str().unwrap_or("").to_string();
    if raw_name.is_empty() && !path_raw.is_empty() {
        raw_name = std::path::Path::new(&path_raw)
            .file_name()
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_default();
    }
    let Some(file) = safe_basename(&raw_name) else {
        respond_json(sock, 400, json!({"error": "unsafe filename"})).await?;
        return Ok(());
    };
    let target = match hub::resolve_target(&to_id) {
        Ok(t) => t,
        Err(e) => {
            respond_json(sock, 409, json!({"error": e})).await?;
            return Ok(());
        }
    };
    let from_id: String = body["from_id"]
        .as_str()
        .unwrap_or("")
        .chars()
        .filter(|c| !c.is_control())
        .take(80)
        .collect();
    let from_name = hub::clean_name(body["from_name"].as_str().unwrap_or(""));

    // Optional preview: a tiny JPEG as base64 (never the file itself).
    let mut preview: Option<Vec<u8>> = None;
    if let Some(raw) = body["preview"].as_str().filter(|s| !s.is_empty()) {
        match hub::b64_decode(raw) {
            Some(bytes) if hub::looks_like_jpeg(&bytes) => preview = Some(bytes),
            _ => {
                respond_json(sock, 400, json!({"error": "preview must be a JPEG under 200 KB"})).await?;
                return Ok(());
            }
        }
    }

    let id = hub::new_id("");
    let (size, part, uploaded) = if !path_raw.is_empty() {
        // A file that already lives on this laptop: only this machine may name a local path.
        if !from_this_machine {
            respond_json(sock, 403, json!({"error": "path is only accepted from the laptop itself"})).await?;
            return Ok(());
        }
        let canon = match tokio::fs::canonicalize(&path_raw).await {
            Ok(p) => p,
            Err(_) => {
                respond_json(sock, 400, json!({"error": "bad path: file not found"})).await?;
                return Ok(());
            }
        };
        let meta = match tokio::fs::metadata(&canon).await {
            Ok(m) if m.is_file() => m,
            _ => {
                respond_json(sock, 400, json!({"error": "bad path: not a regular file"})).await?;
                return Ok(());
            }
        };
        if preview.is_none() && looks_like_image(&file) {
            preview = generate_preview(&canon).await;
        }
        (meta.len(), canon, true)
    } else {
        let Some(size) = body["size"].as_u64() else {
            respond_json(sock, 400, json!({"error": "missing size"})).await?;
            return Ok(());
        };
        let inbox = hub::inbox_dir();
        (size, inbox.join(format!("{id}.part")), false)
    };

    let new_offer = hub::NewOffer {
        id: id.clone(),
        from_id,
        from_name,
        file,
        size,
        part,
        uploaded,
        preview,
    };
    match hub::register_offer(new_offer, target) {
        Ok(to_name) => {
            respond_json(
                sock,
                200,
                json!({"ok": true, "id": id, "to_name": to_name, "size": size, "uploaded": uploaded}),
            )
            .await?;
        }
        Err(e) => respond_json(sock, 409, json!({"error": e})).await?,
    }
    Ok(())
}

fn looks_like_image(name: &str) -> bool {
    let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
    matches!(
        ext.as_str(),
        "jpg" | "jpeg" | "png" | "gif" | "webp" | "bmp" | "tif" | "tiff" | "heic" | "heif" | "avif"
    )
}

/// Tiny JPEG preview for a picture on this laptop, using ImageMagick when it is installed.
async fn generate_preview(path: &std::path::Path) -> Option<Vec<u8>> {
    use std::process::Stdio;
    let fut = tokio::process::Command::new("magick")
        .arg(path)
        .args(["-auto-orient", "-thumbnail", "360x360>", "-quality", "60", "jpg:-"])
        .stdin(Stdio::null())
        .stderr(Stdio::null())
        .output();
    let out = tokio::time::timeout(std::time::Duration::from_secs(6), fut).await.ok()?.ok()?;
    if !out.status.success() {
        return None;
    }
    if hub::looks_like_jpeg(&out.stdout) {
        Some(out.stdout)
    } else {
        None
    }
}

/// `POST /api/offers/<id>/content`: the sender's bytes. Refused unless the recipient
/// already accepted the offer; the body must be exactly the size announced in the offer.
/// For an offer addressed to this laptop the file is saved straight into the download
/// folder; otherwise it is kept until the recipient downloads it.
async fn receive_content(
    sock: &mut TcpStream,
    prefix: &[u8],
    headers: &HashMap<String, String>,
    id: &str,
) -> Result<()> {
    let hdr = |name: &str| headers.get(name).map(|s| s.as_str()).unwrap_or("");
    let from_id: String = pct_decode(hdr("x-overship-from-id"))
        .unwrap_or_default()
        .chars()
        .filter(|c| !c.is_control())
        .take(80)
        .collect();
    let (file, size, from_name, to_self) = match hub::upload_target(id, &from_id) {
        Ok(v) => v,
        Err(e) => {
            respond_json(sock, status_for(&e), json!({"error": e})).await?;
            return Ok(());
        }
    };
    let Some(total) = headers.get("content-length").and_then(|v| v.trim().parse::<u64>().ok()) else {
        respond_json(sock, 411, json!({"error": "Content-Length required"})).await?;
        return Ok(());
    };
    if total != size {
        respond_json(sock, 400, json!({"error": "bad upload: the size does not match the offer"})).await?;
        return Ok(());
    }
    let inbox = hub::inbox_dir();
    let _ = tokio::fs::create_dir_all(&inbox).await;
    let tmp = inbox.join(format!("{id}.upload.tmp"));
    let mut written: u64 = 0;
    {
        let mut f = match tokio::fs::File::create(&tmp).await {
            Ok(f) => f,
            Err(e) => {
                respond_json(sock, 500, json!({"error": format!("cannot store upload: {e}")})).await?;
                return Ok(());
            }
        };
        let take = (prefix.len() as u64).min(total) as usize;
        if take > 0 {
            f.write_all(&prefix[..take]).await?;
            written += take as u64;
        }
        let mut chunk = vec![0u8; CHUNK];
        while written < total {
            let want = (total - written).min(CHUNK as u64) as usize;
            let n = match sock.read(&mut chunk[..want]).await {
                Ok(0) => break,
                Ok(n) => n,
                Err(_) => break,
            };
            if f.write_all(&chunk[..n]).await.is_err() {
                break;
            }
            written += n as u64;
            if to_self {
                state::set_transfer(&file, written, total, &from_name);
            }
        }
        if written == total {
            f.flush().await?;
        }
        if to_self {
            state::clear_transfer();
        }
    }
    if written != total {
        let _ = tokio::fs::remove_file(&tmp).await;
        respond_json(sock, 400, json!({"error": "upload interrupted"})).await?;
        return Ok(());
    }
    match hub::store_content(id, &tmp).await {
        Ok(delivered_to) => {
            respond_json(sock, 200, json!({"ok": true, "id": id, "delivered": delivered_to.is_some()})).await?;
        }
        Err(e) => {
            let _ = tokio::fs::remove_file(&tmp).await;
            respond_json(sock, status_for(&e), json!({"error": e})).await?;
        }
    }
    Ok(())
}

async fn stream_file(sock: &mut TcpStream, c: hub::Content) -> Result<()> {
    let mut f = match tokio::fs::File::open(&c.path).await {
        Ok(f) => f,
        Err(_) => {
            respond_json(sock, 404, json!({"error": "file no longer available"})).await?;
            return Ok(());
        }
    };
    let head = format!(
        "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\nContent-Disposition: attachment; filename=\"{}\"; filename*=UTF-8''{}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n",
        c.size,
        ascii_fallback(&c.file),
        pct_encode(&c.file)
    );
    if sock.write_all(head.as_bytes()).await.is_err() {
        return Ok(());
    }
    let mut buf = vec![0u8; CHUNK];
    loop {
        let n = match f.read(&mut buf).await {
            Ok(0) => break,
            Ok(n) => n,
            Err(_) => break,
        };
        if sock.write_all(&buf[..n]).await.is_err() {
            break;
        }
    }
    let _ = sock.flush().await;
    Ok(())
}
