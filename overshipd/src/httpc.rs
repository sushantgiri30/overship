//! Minimal HTTP/1.1 client used for hub-to-hub offer relay (POST JSON, streamed
//! GET). Server-to-server over the same LAN; every response is bounded.
use anyhow::{bail, Context, Result};
use std::collections::HashMap;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

const MAX_HEADER: usize = 16 * 1024;
const MAX_BODY: usize = 64 * 1024;

fn find_subslice(hay: &[u8], needle: &[u8]) -> Option<usize> {
    hay.windows(needle.len()).position(|w| w == needle)
}

fn parse_head(raw: &[u8]) -> (u16, HashMap<String, String>) {
    let text = String::from_utf8_lossy(raw);
    let mut lines = text.split("\r\n");
    let status = lines
        .next()
        .and_then(|l| l.split_whitespace().nth(1))
        .and_then(|c| c.parse::<u16>().ok())
        .unwrap_or(0);
    let mut headers = HashMap::new();
    for line in lines {
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }
    (status, headers)
}

/// POST a small JSON body, wait for the response headers + body, return (status, body).
pub async fn post_json(
    addr: &str,
    port: u16,
    path: &str,
    body: &str,
    extra_headers: &[(&str, &str)],
) -> Result<(u16, String)> {
    let fut = async {
        let mut sock = TcpStream::connect((addr, port))
            .await
            .with_context(|| format!("connecting to {addr}:{port}"))?;
        let mut req = format!(
            "POST {path} HTTP/1.1\r\nHost: {addr}:{port}\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n",
            body.len()
        );
        for (k, v) in extra_headers {
            req.push_str(&format!("{k}: {v}\r\n"));
        }
        req.push_str("\r\n");
        sock.write_all(req.as_bytes()).await?;
        sock.write_all(body.as_bytes()).await?;
        sock.flush().await?;

        let mut buf: Vec<u8> = Vec::with_capacity(1024);
        let header_end = loop {
            if let Some(p) = find_subslice(&buf, b"\r\n\r\n") {
                break p;
            }
            if buf.len() > MAX_HEADER {
                bail!("response headers too large");
            }
            let mut chunk = [0u8; 2048];
            let n = sock.read(&mut chunk).await?;
            if n == 0 {
                bail!("connection closed before response headers");
            }
            buf.extend_from_slice(&chunk[..n]);
        };
        let (status, headers) = parse_head(&buf[..header_end]);
        if let Some(cl) = headers.get("content-length").and_then(|v| v.parse::<usize>().ok()) {
            if cl > MAX_BODY {
                bail!("response body too large");
            }
        }
        let mut body_bytes = buf[header_end + 4..].to_vec();
        while body_bytes.len() < MAX_BODY {
            if let Some(cl) = headers.get("content-length").and_then(|v| v.parse::<usize>().ok()) {
                if body_bytes.len() >= cl {
                    break;
                }
            } else {
                break;
            }
            let mut chunk = [0u8; 4096];
            let n = sock.read(&mut chunk).await?;
            if n == 0 {
                break;
            }
            body_bytes.extend_from_slice(&chunk[..n]);
        }
        Ok((status, String::from_utf8_lossy(&body_bytes).to_string()))
    };
    tokio::time::timeout(Duration::from_secs(10), fut)
        .await
        .map_err(|_| anyhow::anyhow!("request to {addr}:{port} timed out"))?
}

/// Result of a streamed GET: status, headers, bytes already read past the
/// header block, and the still-open socket for the rest of the body.
pub struct GetStream {
    pub status: u16,
    pub headers: HashMap<String, String>,
    pub prefix: Vec<u8>,
    pub sock: TcpStream,
}

/// GET `path` and return once the response headers have arrived.
pub async fn get(addr: &str, port: u16, path: &str) -> Result<GetStream> {
    let fut = async {
        let mut sock = TcpStream::connect((addr, port))
            .await
            .with_context(|| format!("connecting to {addr}:{port}"))?;
        let req = format!("GET {path} HTTP/1.1\r\nHost: {addr}:{port}\r\nConnection: close\r\n\r\n");
        sock.write_all(req.as_bytes()).await?;
        sock.flush().await?;

        let mut buf: Vec<u8> = Vec::with_capacity(1024);
        let header_end = loop {
            if let Some(p) = find_subslice(&buf, b"\r\n\r\n") {
                break p;
            }
            if buf.len() > MAX_HEADER {
                bail!("response headers too large");
            }
            let mut chunk = [0u8; 2048];
            let n = sock.read(&mut chunk).await?;
            if n == 0 {
                bail!("connection closed before response headers");
            }
            buf.extend_from_slice(&chunk[..n]);
        };
        let (status, headers) = parse_head(&buf[..header_end]);
        let prefix = buf[header_end + 4..].to_vec();
        Ok(GetStream {
            status,
            headers,
            prefix,
            sock,
        })
    };
    tokio::time::timeout(Duration::from_secs(10), fut)
        .await
        .map_err(|_| anyhow::anyhow!("request to {addr}:{port} timed out"))?
}
