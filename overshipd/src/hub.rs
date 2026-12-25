//! The LAN hub: device identities, the "send to" request/accept flow, and
//! laptop-to-laptop offer relay.
//!
//! Every browser on the upload page registers and gets an ID (`web-<hex>`);
//! other laptops are known from mDNS (`laptop:<name>`); this laptop is `self`.
//! Sending is a two-step handshake: the sender first creates an *offer* for one
//! chosen recipient — only the file name, size and (for pictures) a tiny
//! preview travel at this point, never the file itself. The recipient sees the
//! offer and accepts, and only then does the sender upload the bytes
//! (`POST /api/offers/<id>/content`), which are delivered/downloaded straight
//! away. Declining means nothing but a few hundred bytes of metadata was sent.
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::io::AsyncReadExt;

use crate::httpc;
use crate::incoming::Incoming;
use crate::protocol::{safe_basename, unique_path};
use crate::state::{self, DeviceView, IncomingView, Peer};

pub const SELF_ID: &str = "self";
const CLIENT_TIMEOUT: Duration = Duration::from_secs(12);
const OFFER_PENDING_TTL: Duration = Duration::from_secs(180);
const OFFER_DONE_TTL: Duration = Duration::from_secs(600);

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum OfferState {
    Pending,
    Accepted,
    Declined,
    Expired,
    Failed,
}

impl OfferState {
    pub fn as_str(self) -> &'static str {
        match self {
            OfferState::Pending => "pending",
            OfferState::Accepted => "accepted",
            OfferState::Declined => "declined",
            OfferState::Expired => "expired",
            OfferState::Failed => "failed",
        }
    }
}

struct Client {
    name: String,
    last_seen: Instant,
}

struct Offer {
    id: String,
    from_id: String,
    from_name: String,
    to_id: String,
    to_name: String,
    file: String,
    size: u64,
    created: Instant,
    updated: Instant,
    state: OfferState,
    /// Where the file's bytes are (or will be written once the offer is accepted):
    /// `inbox/<id>.part` for offers from browser/app senders, or the sender's own
    /// local file for offers made on this laptop itself (drag-and-drop / widget).
    part: PathBuf,
    /// True when `part` already holds the complete file (a local laptop file).
    /// For client senders it flips to true when the upload after accept completes.
    uploaded: bool,
    /// Small JPEG shown to the recipient before the file is sent (pictures only).
    preview: Option<Vec<u8>>,
    /// Set when the recipient is another laptop (`laptop:<name>`).
    peer: Option<Peer>,
    /// Set once bytes have been handed to the recipient (browser download started,
    /// laptop fetch started, or saved into this laptop's Downloads).
    delivered: bool,
}

/// An offer addressed to this laptop, created by another hub.
struct RemoteOffer {
    id: String,
    hub_addr: String,
    hub_port: u16,
    from_id: String,
    from_name: String,
    file: String,
    size: u64,
    preview: Option<Vec<u8>>,
    created: Instant,
    state: OfferState,
    in_progress: bool,
}

struct Hub {
    recv_dir: PathBuf,
    inbox_dir: PathBuf,
    clients: HashMap<String, Client>,
    offers: HashMap<String, Offer>,
    remote: HashMap<String, RemoteOffer>,
}

fn hub() -> &'static Mutex<Hub> {
    static H: OnceLock<Mutex<Hub>> = OnceLock::new();
    H.get_or_init(|| {
        Mutex::new(Hub {
            recv_dir: PathBuf::from("."),
            inbox_dir: PathBuf::from("."),
            clients: HashMap::new(),
            offers: HashMap::new(),
            remote: HashMap::new(),
        })
    })
}

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Base64 for the tiny preview image that travels inside JSON (offer relay).
pub fn b64_encode(data: &[u8]) -> String {
    const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for c in data.chunks(3) {
        let b = [c[0], *c.get(1).unwrap_or(&0), *c.get(2).unwrap_or(&0)];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(T[(n >> 18) as usize & 63] as char);
        out.push(T[(n >> 12) as usize & 63] as char);
        out.push(if c.len() > 1 { T[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if c.len() > 2 { T[n as usize & 63] as char } else { '=' });
    }
    out
}

/// Strict-ish base64 decode (ignores whitespace); None on bad input.
pub fn b64_decode(s: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(s.len() / 4 * 3);
    let mut acc: u32 = 0;
    let mut bits = 0u32;
    let mut pad = 0;
    for ch in s.bytes() {
        if ch.is_ascii_whitespace() {
            continue;
        }
        if ch == b'=' {
            pad += 1;
            continue;
        }
        if pad > 0 {
            return None;
        }
        let v = match ch {
            b'A'..=b'Z' => ch - b'A',
            b'a'..=b'z' => ch - b'a' + 26,
            b'0'..=b'9' => ch - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            _ => return None,
        };
        acc = (acc << 6) | v as u32;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((acc >> bits) as u8);
            acc &= (1 << bits) - 1;
        }
    }
    if pad > 2 {
        return None;
    }
    Some(out)
}

/// Hard cap for a preview image (it is kept in memory and sent inside JSON).
pub const MAX_PREVIEW: usize = 200 * 1024;

/// Preview images must at least look like a JPEG (FF D8 FF).
pub fn looks_like_jpeg(data: &[u8]) -> bool {
    data.len() >= 64 && data.len() <= MAX_PREVIEW && data[0] == 0xFF && data[1] == 0xD8 && data[2] == 0xFF
}

/// 16 hex chars from OS-independent entropy (SHA-256 of time, pid, counter).
pub fn new_id(prefix: &str) -> String {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let c = COUNTER.fetch_add(1, Ordering::Relaxed);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    // RandomState is seeded from the OS RNG per process; hashing it too adds entropy.
    let rs = std::collections::hash_map::RandomState::new();
    let seed = format!("{nanos}-{}-{c}-{:?}", std::process::id(), rs);
    let digest = Sha256::digest(seed.as_bytes());
    let hex: String = digest.iter().take(8).map(|b| format!("{b:02x}")).collect();
    format!("{prefix}{hex}")
}

/// Valid offer id: 4..=32 lowercase hex chars (ours are 16).
pub fn valid_offer_id(id: &str) -> bool {
    (4..=32).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Client id must look like `web-<8 hex>`; anything else is regenerated.
fn valid_client_id(id: &str) -> bool {
    // new_id("web-") produces 16 hex chars, but older clients only ever held
    // 8-char ids: accept both so a re-joining client keeps its identity instead
    // of piling up as a duplicate device.
    match id.strip_prefix("web-") {
        Some(rest) => (8..=32).contains(&rest.len()) && rest.bytes().all(|b| b.is_ascii_hexdigit()),
        None => false,
    }
}

/// Trim/clean a self-chosen display name.
pub fn clean_name(raw: &str) -> String {
    let cleaned: String = raw
        .chars()
        .filter(|c| !c.is_control() && *c != '<' && *c != '>')
        .collect::<String>()
        .trim()
        .chars()
        .take(40)
        .collect();
    if cleaned.is_empty() {
        "Device".to_string()
    } else {
        cleaned
    }
}

pub fn init(recv_dir: PathBuf, inbox_dir: PathBuf) {
    let mut h = hub().lock().unwrap();
    h.recv_dir = recv_dir;
    h.inbox_dir = inbox_dir;
}

pub fn inbox_dir() -> PathBuf {
    hub().lock().unwrap().inbox_dir.clone()
}

/// Folder accepted files are saved into. Read at accept time, so a change made
/// in the widget applies to the next accepted file without restarting anything.
pub fn recv_dir() -> PathBuf {
    hub().lock().unwrap().recv_dir.clone()
}

pub fn set_recv_dir(dir: PathBuf) {
    hub().lock().unwrap().recv_dir = dir;
}

// ---------------------------------------------------------------------------
// Publish the widget-facing snapshot (devices + incoming offers for `self`).

fn publish(h: &Hub) {
    let now = Instant::now();
    let mut devices = vec![DeviceView {
        id: SELF_ID.to_string(),
        name: state::device(),
        kind: "laptop".to_string(),
        addr: state::addrs().into_iter().next().map(|a| format!("{a}:{}", state::port())),
    }];
    for p in state::peers() {
        devices.push(DeviceView {
            id: format!("laptop:{}", p.name),
            name: p.name.clone(),
            kind: "laptop".to_string(),
            addr: Some(format!("{}:{}", p.addr, p.port)),
        });
    }
    for (id, c) in &h.clients {
        if now.duration_since(c.last_seen) < CLIENT_TIMEOUT {
            devices.push(DeviceView {
                id: id.clone(),
                name: c.name.clone(),
                kind: "browser".to_string(),
                addr: None,
            });
        }
    }
    state::set_devices(devices);

    let local = state::port();
    let mut incoming: Vec<IncomingView> = Vec::new();
    for o in h.offers.values() {
        if o.state == OfferState::Pending && o.to_id == SELF_ID {
            incoming.push(IncomingView {
                id: o.id.clone(),
                from: o.from_name.clone(),
                file: o.file.clone(),
                size: o.size,
                at: now_secs(),
                preview: o.preview.as_ref().map(|_| format!("http://127.0.0.1:{local}/api/offers/{}/preview", o.id)),
            });
        }
    }
    for r in h.remote.values() {
        if r.state == OfferState::Pending {
            incoming.push(IncomingView {
                id: r.id.clone(),
                from: r.from_name.clone(),
                file: r.file.clone(),
                size: r.size,
                at: now_secs(),
                preview: r.preview.as_ref().map(|_| {
                    format!("http://{}:{}/api/offers/{}/preview", r.hub_addr, r.hub_port, r.id)
                }),
            });
        }
    }
    state::set_incoming(incoming);
}

/// Refresh device/incoming snapshot (called when mDNS peers change).
pub fn refresh() {
    let h = hub().lock().unwrap();
    publish(&h);
}

// ---------------------------------------------------------------------------
// Browser clients.

/// Register or refresh a browser device. Returns (id, name).
pub fn join(name: &str, existing_id: Option<&str>) -> (String, String) {
    let name = clean_name(name);
    let id = match existing_id {
        Some(id) if valid_client_id(id) => id.to_string(),
        _ => new_id("web-"),
    };
    {
        let mut h = hub().lock().unwrap();
        h.clients.insert(
            id.clone(),
            Client {
                name: name.clone(),
                last_seen: Instant::now(),
            },
        );
        publish(&h);
    }
    (id, name)
}

/// Poll endpoint: heartbeat for `client_id` + everything that page needs.
pub fn poll_state(client_id: &str) -> Option<String> {
    let mut h = hub().lock().unwrap();
    let now = Instant::now();
    let c = h.clients.get_mut(client_id)?;
    if now.duration_since(c.last_seen) >= CLIENT_TIMEOUT {
        return None;
    }
    c.last_seen = now;
    let my_name = c.name.clone();

    let mut devices: Vec<Value> = Vec::new();
    for d in {
        let mut v = vec![DeviceView {
            id: SELF_ID.to_string(),
            name: state::device(),
            kind: "laptop".to_string(),
            addr: None,
        }];
        for p in state::peers() {
            v.push(DeviceView {
                id: format!("laptop:{}", p.name),
                name: p.name,
                kind: "laptop".to_string(),
                addr: None,
            });
        }
        for (id, cl) in &h.clients {
            if now.duration_since(cl.last_seen) < CLIENT_TIMEOUT && id != client_id {
                v.push(DeviceView {
                    id: id.clone(),
                    name: cl.name.clone(),
                    kind: "browser".to_string(),
                    addr: None,
                });
            }
        }
        v
    } {
        devices.push(json!({"id": d.id, "name": d.name, "kind": d.kind}));
    }
    devices.sort_by(|a, b| {
        a["name"].as_str().unwrap_or("").to_lowercase().cmp(&b["name"].as_str().unwrap_or("").to_lowercase())
    });

    let mut incoming: Vec<Value> = Vec::new();
    for o in h.offers.values() {
        if o.state == OfferState::Pending && o.to_id == client_id {
            incoming.push(json!({
                "id": o.id, "from": o.from_name, "file": o.file, "size": o.size, "at": now_secs(),
                "preview": o.preview.is_some(),
            }));
        }
    }
    let mut sent: Vec<Value> = Vec::new();
    for o in h.offers.values() {
        if o.from_id == client_id {
            sent.push(json!({
                "id": o.id, "to_id": o.to_id, "to_name": o.to_name,
                "file": o.file, "size": o.size, "state": o.state.as_str(),
                "uploaded": o.uploaded, "delivered": o.delivered,
            }));
        }
    }
    sent.sort_by(|a, b| b["id"].as_str().cmp(&a["id"].as_str()));

    Some(
        json!({
            "me": {"id": client_id, "name": my_name},
            "device": state::device(),
            "devices": devices,
            "incoming": incoming,
            "sent": sent,
        })
        .to_string(),
    )
}

// ---------------------------------------------------------------------------
// Offers created on this hub.

/// Who an offer is addressed to.
pub enum Target {
    SelfLaptop { name: String },
    Client { id: String, name: String },
    Laptop { name: String, peer: Peer },
}

/// Validate a recipient id from the sender against the live device list.
pub fn resolve_target(to_id: &str) -> Result<Target, String> {
    if to_id == SELF_ID {
        return Ok(Target::SelfLaptop {
            name: state::device(),
        });
    }
    if to_id.starts_with("laptop:") {
        let name = &to_id["laptop:".len()..];
        let peer = state::find_peer(name).ok_or_else(|| "that device is no longer on the network".to_string())?;
        return Ok(Target::Laptop {
            name: peer.name.clone(),
            peer,
        });
    }
    let h = hub().lock().unwrap();
    match h.clients.get(to_id) {
        Some(c) if c.last_seen.elapsed() < CLIENT_TIMEOUT => Ok(Target::Client {
            id: to_id.to_string(),
            name: c.name.clone(),
        }),
        _ => Err("that device is no longer connected".to_string()),
    }
}

pub struct NewOffer {
    pub id: String,
    pub from_id: String,
    pub from_name: String,
    pub file: String,
    pub size: u64,
    /// Inbox part the sender uploads into after accept, or the sender's own
    /// local file when `uploaded` is true.
    pub part: PathBuf,
    pub uploaded: bool,
    pub preview: Option<Vec<u8>>,
}

/// Register a pending offer. Only metadata (+ optional preview) is known now;
/// the bytes arrive later, after the recipient accepts.
/// Returns the recipient's display name.
pub fn register_offer(offer: NewOffer, target: Target) -> Result<String, String> {
    let (to_id, to_name, peer) = match target {
        Target::SelfLaptop { name } => (SELF_ID.to_string(), name, None),
        Target::Client { id, name } => (id, name, None),
        Target::Laptop { name, peer } => (format!("laptop:{name}"), name, Some(peer)),
    };
    let now = Instant::now();
    let o = Offer {
        id: offer.id.clone(),
        from_id: offer.from_id.clone(),
        from_name: offer.from_name.clone(),
        to_id: to_id.clone(),
        to_name: to_name.clone(),
        file: offer.file.clone(),
        size: offer.size,
        created: now,
        updated: now,
        state: OfferState::Pending,
        part: offer.part.clone(),
        uploaded: offer.uploaded,
        preview: offer.preview.clone(),
        peer: peer.clone(),
        delivered: false,
    };
    {
        let mut h = hub().lock().unwrap();
        h.offers.insert(offer.id.clone(), o);
        publish(&h);
    }
    println!(
        "[overship] offer {} — \"{}\" ({} bytes) from {} to {} (waiting for accept; no bytes sent yet)",
        offer.id, offer.file, offer.size, offer.from_name, to_name
    );
    // Addressed to this laptop: an Omarchy pop-up (with sound) carrying Accept / Decline.
    if to_id == SELF_ID {
        crate::notify::offer(&offer.id, &offer.from_name, &offer.file, offer.size, offer.preview.as_deref());
    }

    // Another laptop: tell its daemon about the offer so its bar prompts the user.
    if let (Some(p), Some(addr)) = (peer, state::addrs().into_iter().next()) {
        let hub_base = format!("http://{addr}:{}", state::port());
        let id = offer.id.clone();
        let from_id = offer.from_id.clone();
        let from_name = offer.from_name.clone();
        let file = offer.file.clone();
        let size = offer.size;
        let preview = offer.preview.as_ref().map(|p| b64_encode(p));
        tokio::spawn(async move {
            let body = json!({
                "id": id, "from_id": from_id, "from_name": from_name,
                "file": file, "size": size, "hub": hub_base, "preview": preview,
            })
            .to_string();
            let res = httpc::post_json(&p.addr, p.port, "/api/remote-offers", &body, &[]).await;
            let ok = matches!(&res, Ok((200, _)));
            if ok {
                println!("[overship] offer {id} forwarded to {} at {}:{}", p.name, p.addr, p.port);
            } else {
                let reason = match res {
                    Ok((code, body)) => format!("HTTP {code}: {body}"),
                    Err(e) => format!("{e:#}"),
                };
                eprintln!("[overship] forwarding offer {id} to {} failed: {reason}", p.name);
                let part_to_delete = {
                    let mut h = hub().lock().unwrap();
                    let part = match h.offers.get_mut(&id) {
                        Some(o) if o.state == OfferState::Pending => {
                            o.state = OfferState::Failed;
                            o.updated = Instant::now();
                            Some(o.part.clone())
                        }
                        _ => None,
                    };
                    publish(&h);
                    part
                };
                if let Some(part) = part_to_delete {
                    // Only ever remove a half-written upload in our own inbox — never a local file.
                    if part.parent() == Some(inbox_dir().as_path()) {
                        let _ = tokio::fs::remove_file(&part).await;
                    }
                }
            }
        });
    }
    Ok(to_name)
}

/// Status of an offer created here (for the sender's page to poll).
/// `uploaded` is false until the sender has sent the bytes; once the receiver has
/// accepted and `uploaded` is still false, it is the sender's turn to upload.
/// `delivered` tells the sender the recipient got the file.
pub fn offer_status(id: &str) -> Option<String> {
    let h = hub().lock().unwrap();
    let o = h.offers.get(id)?;
    Some(
        json!({
            "id": o.id, "state": o.state.as_str(), "to_name": o.to_name,
            "to_id": o.to_id, "file": o.file, "size": o.size,
            "uploaded": o.uploaded, "delivered": o.delivered,
            "from_id": o.from_id, "preview": o.preview.is_some(),
        })
        .to_string(),
    )
}

/// The preview image of an offer or a relayed offer, when it has one.
pub fn preview(id: &str) -> Option<Vec<u8>> {
    if !valid_offer_id(id) {
        return None;
    }
    let h = hub().lock().unwrap();
    if let Some(o) = h.offers.get(id) {
        return o.preview.clone();
    }
    h.remote.get(id).and_then(|r| r.preview.clone())
}

/// Accepted offer the bytes should be uploaded for next:
/// (file, size, sender display name, addressed to this laptop).
/// Refuses while the offer is still pending — bytes are only wanted after accept.
pub fn upload_target(id: &str, from_id: &str) -> Result<(String, u64, String, bool), String> {
    if !valid_offer_id(id) {
        return Err("bad offer id".into());
    }
    let h = hub().lock().unwrap();
    let Some(o) = h.offers.get(id) else {
        return Err("unknown offer".into());
    };
    if o.state != OfferState::Accepted {
        return Err(format!(
            "offer is {} — wait until it is accepted before sending the file",
            o.state.as_str()
        ));
    }
    if o.uploaded {
        return Err("the file for this offer has already been sent".into());
    }
    if !from_id.is_empty() && !o.from_id.is_empty() && from_id != o.from_id {
        return Err("this offer belongs to another sender".into());
    }
    Ok((o.file.clone(), o.size, o.from_name.clone(), o.to_id == SELF_ID))
}

/// Take the complete, size-checked upload at `tmp`:
/// - offer addressed to this laptop: saved into the download folder right away;
/// - offer addressed to a browser/another laptop: moved into the inbox part,
///   where `content()` serves it.
/// Returns the recipient's name when the file was delivered on this laptop.
pub async fn store_content(id: &str, tmp: &std::path::Path) -> Result<Option<String>, String> {
    if !valid_offer_id(id) {
        return Err("bad offer id".into());
    }
    let (part, to_self) = {
        let mut h = hub().lock().unwrap();
        let Some(o) = h.offers.get_mut(id) else {
            return Err("unknown offer".into());
        };
        if o.state != OfferState::Accepted {
            return Err(format!("offer is {}", o.state.as_str()));
        }
        if o.uploaded {
            return Err("the file for this offer has already been sent".into());
        }
        if o.to_id == SELF_ID {
            (o.part.clone(), true)
        } else {
            let part = o.part.clone();
            o.uploaded = true;
            o.updated = Instant::now();
            publish(&h);
            (part, false)
        }
    };
    if to_self {
        let name = complete_self_delivery(id, tmp.to_path_buf()).await?;
        return Ok(Some(name));
    }
    if let Some(dir) = part.parent() {
        let _ = tokio::fs::create_dir_all(dir).await;
    }
    tokio::fs::rename(tmp, &part)
        .await
        .map_err(|e| format!("could not store the file: {e}"))?;
    println!("[overship] file for offer {id} received ({}), waiting for the recipient to download it", part.display());
    Ok(None)
}

/// Moves a complete upload (`tmp`) into the download folder for an offer addressed to this laptop.
async fn complete_self_delivery(id: &str, tmp: PathBuf) -> Result<String, String> {
    let (recv_dir, from, file, size, to_name) = {
        let h = hub().lock().unwrap();
        let Some(o) = h.offers.get(id) else {
            return Err("unknown offer".into());
        };
        (h.recv_dir.clone(), o.from_name.clone(), o.file.clone(), o.size, o.to_name.clone())
    };
    if tokio::fs::create_dir_all(&recv_dir).await.is_err() {
        let _ = tokio::fs::remove_file(&tmp).await;
        return Err("could not create the download folder".into());
    }
    let dest = unique_path(&recv_dir, &file);
    // rename is atomic on one filesystem; fall back to copy across mounts.
    if tokio::fs::rename(&tmp, &dest).await.is_err() {
        if let Err(e) = tokio::fs::copy(&tmp, &dest).await {
            let _ = tokio::fs::remove_file(&tmp).await;
            return Err(format!("could not save the file: {e}"));
        }
        let _ = tokio::fs::remove_file(&tmp).await;
    }
    state::note_received(&from, &file, size, &dest.to_string_lossy());
    {
        let mut h = hub().lock().unwrap();
        if let Some(o) = h.offers.get_mut(id) {
            o.uploaded = true;
            o.delivered = true;
            o.updated = Instant::now();
        }
        publish(&h);
    }
    println!("[overship] accepted offer {id}: saved \"{file}\" ({size} bytes) from {from} -> {}", dest.display());
    Ok(to_name)
}

/// Receiver accepts an offer: hosted (self or browser) or remote (another hub's).
pub async fn accept(id: &str) -> Result<(), String> {
    if !valid_offer_id(id) {
        return Err("bad offer id".into());
    }
    enum Action {
        /// Offer made on this laptop from one of its own files (bytes are already here):
        /// copy the file into the download folder.
        SelfDeliverLocal { part: PathBuf, recv_dir: PathBuf, file: String, size: u64 },
        MarkAccepted,
        Remote { hub_addr: String, hub_port: u16, from_name: String, file: String, size: u64 },
        Err(String),
    }

    // Decide under the lock, act outside it.
    let action = {
        let mut h = hub().lock().unwrap();
        let recv_dir = h.recv_dir.clone();
        if let Some(o) = h.offers.get_mut(id) {
            if o.state != OfferState::Pending {
                Action::Err(format!("offer is already {}", o.state.as_str()))
            } else {
                o.state = OfferState::Accepted;
                o.updated = Instant::now();
                if o.to_id == SELF_ID && o.uploaded {
                    Action::SelfDeliverLocal { part: o.part.clone(), recv_dir, file: o.file.clone(), size: o.size }
                } else {
                    // A browser/app sender now sees the accept and uploads the bytes; for
                    // this laptop `store_content` saves them into the download folder.
                    Action::MarkAccepted
                }
            }
        } else if let Some(r) = h.remote.get_mut(id) {
            if r.state != OfferState::Pending {
                Action::Err(format!("offer is already {}", r.state.as_str()))
            } else {
                r.state = OfferState::Accepted;
                r.in_progress = true;
                Action::Remote {
                    hub_addr: r.hub_addr.clone(),
                    hub_port: r.hub_port,
                    from_name: r.from_name.clone(),
                    file: r.file.clone(),
                    size: r.size,
                }
            }
        } else {
            Action::Err("unknown offer".into())
        }
    };

    match action {
        Action::Err(e) => Err(e),
        Action::MarkAccepted => {
            let waiting = {
                let h = hub().lock().unwrap();
                publish(&h);
                h.offers.get(id).map(|o| (!o.uploaded, o.file.clone())).unwrap_or((false, String::new()))
            };
            if waiting.0 {
                println!("[overship] offer {id} accepted — waiting for the sender to send \"{}\"", waiting.1);
            }
            Ok(())
        }
        Action::SelfDeliverLocal { part, recv_dir, file, size } => {
            let _ = tokio::fs::create_dir_all(&recv_dir).await;
            let dest = unique_path(&recv_dir, &file);
            // `part` is the sender's own file on this laptop: always copy, never move it away.
            tokio::fs::copy(&part, &dest)
                .await
                .map_err(|e| format!("could not save the file: {e}"))?;
            let from = {
                let h = hub().lock().unwrap();
                h.offers.get(id).map(|o| o.from_name.clone()).unwrap_or_else(|| "unknown".into())
            };
            state::note_received(&from, &file, size, &dest.to_string_lossy());
            {
                let mut h = hub().lock().unwrap();
                if let Some(o) = h.offers.get_mut(id) {
                    o.delivered = true;
                    o.updated = Instant::now();
                }
                publish(&h);
            }
            println!("[overship] accepted offer {id}: saved \"{file}\" ({size} bytes) from {from} -> {}", dest.display());
            Ok(())
        }
        Action::Remote { hub_addr, hub_port, from_name, file, size } => {
            {
                let h = hub().lock().unwrap();
                publish(&h);
            }
            let id_owned = id.to_string();
            let recv_dir = hub().lock().unwrap().recv_dir.clone();
            tokio::spawn(async move {
                let res = fetch_remote(&hub_addr, hub_port, &id_owned, &recv_dir, &file, size, &from_name).await;
                let mut h = hub().lock().unwrap();
                if let Some(r) = h.remote.get_mut(&id_owned) {
                    r.in_progress = false;
                    if res.is_err() {
                        r.state = OfferState::Failed;
                    }
                }
                publish(&h);
                if let Err(e) = res {
                    eprintln!("[overship] downloading accepted offer {id_owned} failed: {e:#}");
                }
            });
            Ok(())
        }
    }
}

/// Receiver declines: drop the offer and delete any stored bytes.
pub async fn decline(id: &str) -> Result<(), String> {
    if !valid_offer_id(id) {
        return Err("bad offer id".into());
    }
    enum Action {
        None,
        Remote { hub_addr: String, hub_port: u16 },
        Err(String),
    }
    let mut action = Action::None;
    let mut part_to_delete: Option<PathBuf> = None;
    {
        let mut h = hub().lock().unwrap();
        if let Some(o) = h.offers.get_mut(id) {
            if o.state != OfferState::Pending {
                return Err(format!("offer is already {}", o.state.as_str()));
            }
            o.state = OfferState::Declined;
            o.updated = Instant::now();
            part_to_delete = Some(o.part.clone());
        } else if let Some(r) = h.remote.get_mut(id) {
            if r.state != OfferState::Pending {
                return Err(format!("offer is already {}", r.state.as_str()));
            }
            r.state = OfferState::Declined;
            action = Action::Remote {
                hub_addr: r.hub_addr.clone(),
                hub_port: r.hub_port,
            };
        } else {
            return Err("unknown offer".into());
        }
        publish(&h);
    }
    if part_to_delete.is_some() {
        // Nothing was uploaded before the accept, so there is nothing to delete here;
        // this is only a safety net for a stale partial upload.
        println!("[overship] offer {id} declined (nothing was transferred)");
    }
    if let Action::Remote { hub_addr, hub_port } = action {
        let id_owned = id.to_string();
        tokio::spawn(async move {
            let _ = httpc::post_json(&hub_addr, hub_port, &format!("/api/offers/{id_owned}/decline"), "", &[]).await;
        });
        println!("[overship] offer {id} declined");
    }
    Ok(())
}

/// Bytes for an accepted hosted offer (streamed by the HTTP layer).
pub struct Content {
    pub path: PathBuf,
    pub file: String,
    pub size: u64,
}

/// If the sender has not finished sending the file yet, waits up to this long for it.
pub async fn content(id: &str) -> Result<Content, String> {
    if !valid_offer_id(id) {
        return Err("bad offer id".into());
    }
    const CONTENT_WAIT: Duration = Duration::from_secs(60);
    let started = Instant::now();
    loop {
        {
            let mut h = hub().lock().unwrap();
            let Some(o) = h.offers.get_mut(id) else {
                return Err("unknown offer".into());
            };
            if o.state != OfferState::Accepted {
                return Err(format!("offer is {}", o.state.as_str()));
            }
            if o.uploaded {
                o.delivered = true;
                return Ok(Content {
                    path: o.part.clone(),
                    file: o.file.clone(),
                    size: o.size,
                });
            }
        }
        if started.elapsed() > CONTENT_WAIT {
            return Err("the sender did not send the file in time".into());
        }
        tokio::time::sleep(Duration::from_millis(120)).await;
    }
}

/// Register an offer forwarded by another hub, addressed to this laptop.
pub fn add_remote_offer(v: &Value) -> Result<(), String> {
    let id = v["id"].as_str().unwrap_or("");
    if !valid_offer_id(id) {
        return Err("bad offer id".into());
    }
    let hub_url = v["hub"].as_str().unwrap_or("");
    let (addr, port) = parse_http_base(hub_url).ok_or("bad hub address")?;
    let from_name = clean_name(v["from_name"].as_str().unwrap_or(""));
    let from_id = v["from_id"].as_str().unwrap_or("").chars().take(64).collect::<String>();
    let file = safe_basename(v["file"].as_str().unwrap_or("")).ok_or("unsafe filename")?;
    let size = v["size"].as_u64().ok_or("bad size")?;
    let preview = v["preview"].as_str().and_then(b64_decode).filter(|p| looks_like_jpeg(p));
    let mut h = hub().lock().unwrap();
    if h.remote.contains_key(id) {
        return Ok(());
    }
    h.remote.insert(
        id.to_string(),
        RemoteOffer {
            id: id.to_string(),
            hub_addr: addr,
            hub_port: port,
            from_id,
            from_name: from_name.clone(),
            file: file.clone(),
            size,
            preview: preview.clone(),
            created: Instant::now(),
            state: OfferState::Pending,
            in_progress: false,
        },
    );
    publish(&h);
    drop(h);
    println!("[overship] incoming offer {id}: \"{file}\" ({size} bytes) from {from_name} (waiting for your answer)");
    // Also ring the bell here: the offer was made on another hub but it is this
    // laptop's user who has to accept or decline it.
    crate::notify::offer(id, &from_name, &file, size, preview.as_deref());
    Ok(())
}

fn parse_http_base(s: &str) -> Option<(String, u16)> {
    let rest = s.strip_prefix("http://")?;
    let (host, port) = rest.split_once(':')?;
    let port: u16 = port.parse().ok()?;
    if port == 0 || host.is_empty() || host.len() > 64 {
        return None;
    }
    if !host.bytes().all(|b| b.is_ascii_digit() || b == b'.') {
        return None;
    }
    Some((host.to_string(), port))
}

async fn fetch_remote(
    hub_addr: &str,
    hub_port: u16,
    id: &str,
    recv_dir: &std::path::Path,
    file: &str,
    size: u64,
    from_name: &str,
) -> anyhow::Result<()> {
    use anyhow::{bail, Context};
    // Tell the hub the offer is accepted (only then will it serve the bytes).
    let (status, body) = httpc::post_json(hub_addr, hub_port, &format!("/api/offers/{id}/accept"), "", &[]).await?;
    if status != 200 {
        bail!("hub refused the accept ({status}): {body}");
    }
    // The sender only starts sending once it sees the accept, so the bytes may not be
    // there yet: keep asking until they are (the hub itself waits a little, we retry on top).
    let wait_until = Instant::now() + Duration::from_secs(180);
    let mut resp = loop {
        match httpc::get(hub_addr, hub_port, &format!("/api/offers/{id}/content")).await {
            Ok(r) if r.status == 200 => break r,
            Ok(r) if r.status == 409 || r.status == 404 => {
                if Instant::now() >= wait_until {
                    bail!("the sender did not send the file in time ({})", r.status);
                }
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
            Ok(r) => bail!("hub content request failed ({})", r.status),
            Err(e) => {
                if Instant::now() >= wait_until {
                    return Err(e);
                }
                tokio::time::sleep(Duration::from_millis(500)).await;
            }
        }
    };
    let mut inc = Incoming::begin(recv_dir, file, size, from_name).await?;
    let take = (resp.prefix.len() as u64).min(size) as usize;
    if take > 0 {
        inc.write(&resp.prefix[..take]).await?;
    }
    let mut buf = vec![0u8; 256 * 1024];
    while inc.written() < inc.total() {
        let want = (inc.total() - inc.written()).min(buf.len() as u64) as usize;
        let n = resp.sock.read(&mut buf[..want]).await?;
        if n == 0 {
            inc.abort().await;
            bail!("connection closed early");
        }
        if let Err(e) = inc.write(&buf[..n]).await {
            inc.abort().await;
            return Err(e);
        }
    }
    let name = inc.name().to_string();
    let dest = inc.finish(None).await.context("finalising download")?;
    println!(
        "[overship] received \"{name}\" ({size} bytes) from {from_name} -> {}",
        dest.display()
    );
    Ok(())
}

// ---------------------------------------------------------------------------
// Housekeeping.

/// Expire stale clients and offers. Runs every few seconds.
pub async fn cleanup() {
    let mut removed_clients: Vec<String> = Vec::new();
    let mut parts_to_delete: Vec<PathBuf> = Vec::new();
    let now = Instant::now();
    {
        let mut h = hub().lock().unwrap();
        let before = h.clients.len();
        h.clients.retain(|_, c| now.duration_since(c.last_seen) < CLIENT_TIMEOUT);
        if h.clients.len() != before {
            // Collect ids that left so their pending offers expire with them.
            let alive: Vec<String> = h.clients.keys().cloned().collect();
            for o in h.offers.values_mut() {
                if o.state == OfferState::Pending
                    && o.to_id.starts_with("web-")
                    && !alive.contains(&o.to_id)
                {
                    o.state = OfferState::Expired;
                    o.updated = now;
                    parts_to_delete.push(o.part.clone());
                    removed_clients.push(o.to_id.clone());
                }
            }
        }
        h.offers.retain(|_, o| {
            let keep = match o.state {
                OfferState::Pending => {
                    if now.duration_since(o.created) > OFFER_PENDING_TTL {
                        o.state = OfferState::Expired;
                        o.updated = now;
                        parts_to_delete.push(o.part.clone());
                        true // keep for the sender to see "expired" briefly
                    } else {
                        true
                    }
                }
                OfferState::Accepted if !o.uploaded => {
                    // Accepted, but the sender never sent the file (app closed, left the Wi-Fi…).
                    if now.duration_since(o.updated) > OFFER_PENDING_TTL {
                        o.state = OfferState::Failed;
                        o.updated = now;
                        parts_to_delete.push(o.part.clone());
                        true
                    } else {
                        true
                    }
                }
                _ => {
                    if now.duration_since(o.updated) > OFFER_DONE_TTL {
                        parts_to_delete.push(o.part.clone());
                        false
                    } else {
                        true
                    }
                }
            };
            keep
        });
        h.remote.retain(|_, r| {
            if r.state == OfferState::Pending && now.duration_since(r.created) > OFFER_PENDING_TTL {
                r.state = OfferState::Expired;
            }
            match r.state {
                OfferState::Pending => true,
                _ => now.duration_since(r.created) <= OFFER_DONE_TTL && !r.in_progress,
            }
        });
        publish(&h);
    }
    for p in parts_to_delete {
        // Never delete a file that has already been moved into Downloads.
        if p.parent() == Some(inbox_dir().as_path()) {
            let _ = tokio::fs::remove_file(&p).await;
        }
    }
    for c in removed_clients {
        println!("[overship] device left: {c}");
    }
    // Old preview pictures written for notification cards.
    crate::notify::prune_previews();
}
