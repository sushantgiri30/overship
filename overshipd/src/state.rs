//! Shared daemon state, serialized to ~/.cache/overship/status.json so the
//! Omarchy bar widget can watch the file (FileView watchChanges) instead of
//! spawning a process on a timer. Also served on the local HTTP status API.
use serde::Serialize;
use serde_json::json;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use std::time::{Instant, SystemTime, UNIX_EPOCH};

const PROGRESS_WRITE_INTERVAL_MS: u128 = 150;

struct Transfer {
    file: String,
    done: u64,
    total: u64,
    from: String,
}

/// Another Overship device discovered on the local network (mDNS).
#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct Peer {
    pub name: String,
    pub host: String,
    pub addr: String,
    pub port: u16,
}

/// A selectable recipient: this laptop, a browser client, or another laptop.
#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct DeviceView {
    pub id: String,
    pub name: String,
    /// "laptop" or "browser" (a phone/tablet/other computer on the page).
    pub kind: String,
    pub addr: Option<String>,
}

/// A file offer waiting for this laptop to accept or decline.
#[derive(Clone, Debug, Serialize, PartialEq)]
pub struct IncomingView {
    pub id: String,
    pub from: String,
    pub file: String,
    pub size: u64,
    pub at: u64,
    /// URL of the small preview image shown before accepting (pictures only).
    pub preview: Option<String>,
}

struct State {
    device: String,
    receiving: Option<Transfer>,
    last_file: Option<String>,
    last_from: Option<String>,
    last_size: u64,
    last_at: u64,
    /// Full path of the last file saved on this laptop (for "open file location").
    last_path: Option<String>,
    /// Folder accepted files are currently saved into.
    recv_dir: String,
    addrs: Vec<String>,
    /// Local TCP port we listen on (normally 53317).
    port: u16,
    peers: Vec<Peer>,
    devices: Vec<DeviceView>,
    incoming: Vec<IncomingView>,
}

fn state() -> &'static Mutex<State> {
    static S: OnceLock<Mutex<State>> = OnceLock::new();
    S.get_or_init(|| {
        Mutex::new(State {
            device: String::new(),
            receiving: None,
            last_file: None,
            last_from: None,
            last_size: 0,
            last_at: 0,
            last_path: None,
            recv_dir: String::new(),
            addrs: Vec::new(),
            port: 53317,
            peers: Vec::new(),
            devices: Vec::new(),
            incoming: Vec::new(),
        })
    })
}

fn last_progress_write() -> &'static Mutex<Option<Instant>> {
    static L: OnceLock<Mutex<Option<Instant>>> = OnceLock::new();
    L.get_or_init(|| Mutex::new(None))
}

/// Fixed under ~/.cache (not XDG_CACHE_HOME) so the systemd service and the
/// shell widget always agree on the path; `OVERSHIP_STATUS_FILE` overrides.
pub fn status_path() -> PathBuf {
    if let Some(p) = std::env::var_os("OVERSHIP_STATUS_FILE").filter(|p| !p.is_empty()) {
        return PathBuf::from(p);
    }
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/tmp"));
    home.join(".cache").join("overship").join("status.json")
}

pub fn init(device: &str, addrs: Vec<String>, port: u16) {
    {
        let mut s = state().lock().unwrap();
        s.device = device.to_string();
        s.addrs = addrs;
        s.port = port;
    }
    write_status_file();
}

pub fn device() -> String {
    state().lock().unwrap().device.clone()
}

/// Folder accepted files are saved into; shown in the widget and status file.
pub fn set_recv_dir(dir: &str) {
    {
        let mut s = state().lock().unwrap();
        if s.recv_dir == dir {
            return;
        }
        s.recv_dir = dir.to_string();
    }
    write_status_file();
}

pub fn set_addrs(addrs: Vec<String>) {
    {
        let mut s = state().lock().unwrap();
        s.addrs = addrs;
    }
    write_status_file();
}

/// Replace the discovered-peer list; only rewrites the status file on change.
pub fn set_peers(peers: Vec<Peer>) {
    let mut sorted = peers;
    sorted.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    sorted.dedup_by(|a, b| a.name == b.name && a.addr == b.addr && a.port == b.port);
    {
        let mut s = state().lock().unwrap();
        if s.peers == sorted {
            return;
        }
        s.peers = sorted;
    }
    write_status_file();
}

pub fn peers() -> Vec<Peer> {
    state().lock().unwrap().peers.clone()
}

/// Devices offered to the widget/page picker (self + laptops + browser clients).
pub fn set_devices(devices: Vec<DeviceView>) {
    let mut sorted = devices;
    sorted.sort_by(|a, b| a.name.to_lowercase().cmp(&b.name.to_lowercase()));
    sorted.dedup_by(|a, b| a.id == b.id);
    {
        let mut s = state().lock().unwrap();
        if s.devices == sorted {
            return;
        }
        s.devices = sorted;
    }
    write_status_file();
}

/// Offers waiting for this laptop's answer.
pub fn set_incoming(incoming: Vec<IncomingView>) {
    let mut sorted = incoming;
    sorted.sort_by_key(|i| i.at);
    {
        let mut s = state().lock().unwrap();
        if s.incoming == sorted {
            return;
        }
        s.incoming = sorted;
    }
    write_status_file();
}

pub fn port() -> u16 {
    state().lock().unwrap().port
}

pub fn addrs() -> Vec<String> {
    state().lock().unwrap().addrs.clone()
}

/// Resolve a target typed by the user: peer name (case-insensitive), then
/// hostname, then IP. Returns the peer record when a name matches.
pub fn find_peer(target: &str) -> Option<Peer> {
    let t = target.trim().to_lowercase();
    if t.is_empty() {
        return None;
    }
    let s = state().lock().unwrap();
    s.peers
        .iter()
        .find(|p| p.name.to_lowercase() == t)
        .or_else(|| s.peers.iter().find(|p| p.host.trim_end_matches('.').to_lowercase() == t))
        .cloned()
}

pub fn set_transfer(file: &str, done: u64, total: u64, from: &str) {
    let started = {
        let mut s = state().lock().unwrap();
        // First bytes of a new transfer (same file + sender is still the same one).
        let same = matches!(&s.receiving, Some(t) if t.file == file && t.from == from && t.total == total);
        s.receiving = Some(Transfer {
            file: file.to_string(),
            done,
            total,
            from: from.to_string(),
        });
        !same
    };
    if started {
        crate::notify::receiving(file, total, from);
    }
    let now = Instant::now();
    let mut last = last_progress_write().lock().unwrap();
    let due = match *last {
        None => true,
        Some(t) => now.duration_since(t).as_millis() >= PROGRESS_WRITE_INTERVAL_MS,
    };
    if due {
        *last = Some(now);
        drop(last);
        write_status_file();
    }
}

pub fn clear_transfer() {
    let had = {
        let mut s = state().lock().unwrap();
        s.receiving.take().is_some()
    };
    if had {
        // Stopped without saving anything (or the upload is complete and
        // `note_received` follows at once): drop a "Receiving" pop-up that
        // was still waiting to appear.
        crate::notify::receiving_aborted();
    }
    write_status_file();
}

pub fn note_received(from: &str, file: &str, size: u64, path: &str) {
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    {
        let mut s = state().lock().unwrap();
        s.receiving = None;
        s.last_file = Some(file.to_string());
        s.last_from = Some(from.to_string());
        s.last_size = size;
        s.last_at = ts;
        s.last_path = if path.is_empty() { None } else { Some(path.to_string()) };
    }
    write_status_file();
    // Every path that saves an incoming file ends up here: pop-up + sound.
    crate::notify::saved(from, file, size, path);
}

/// Snapshot as JSON: `{device,status,addrs,port,peers,devices,incoming,transfer,last_file,last_from,last_size,last_at,last_path,recv_dir}`.
pub fn status_json() -> String {
    let s = state().lock().unwrap();
    let (status, transfer) = match &s.receiving {
        Some(t) => (
            "receiving",
            json!({
                "file": t.file,
                "done": t.done,
                "total": t.total,
                "from": t.from,
                "percent": if t.total > 0 { (t.done.min(t.total) * 100 / t.total) as u32 } else { 100 },
            }),
        ),
        None => ("idle", json!(null)),
    };
    json!({
        "device": s.device,
        "status": status,
        "addrs": s.addrs,
        "port": s.port,
        "peers": s.peers,
        "devices": s.devices,
        "incoming": s.incoming,
        "transfer": transfer,
        "last_file": s.last_file,
        "last_from": s.last_from,
        "last_size": s.last_size,
        "last_at": s.last_at,
        "last_path": s.last_path,
        "recv_dir": s.recv_dir,
    })
    .to_string()
}

/// Write the status file in place (truncate + single small write). The widget
/// watches this file; an atomic rename would break its inotify watch.
pub fn write_status_file() {
    let path = status_path();
    if let Some(dir) = path.parent() {
        let _ = std::fs::create_dir_all(dir);
    }
    let data = status_json();
    let _ = std::fs::write(&path, data.as_bytes());
}
