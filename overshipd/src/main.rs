mod http;
mod httpc;
mod hub;
mod incoming;
mod notify;
mod protocol;
mod settings;
mod state;
mod web;

use anyhow::{bail, Context, Result};
use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use std::collections::HashMap;
use std::net::Ipv4Addr;
use std::path::PathBuf;
use std::time::Instant;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};

use incoming::Incoming;
use protocol::*;
use state::Peer;

const HOST: &str = "0.0.0.0";
const CHUNK: usize = 256 * 1024;

fn listen_port() -> u16 {
    std::env::var("OVERSHIP_PORT")
        .ok()
        .and_then(|s| s.parse::<u16>().ok())
        .filter(|p| *p > 0)
        .unwrap_or(DEFAULT_PORT)
}

/// Browse mDNS for other Overship devices on the LAN and keep the peer list
/// in shared state (the widget popup and the phone page read it).
fn spawn_peer_discovery(mdns: ServiceDaemon, device: String, my_port: u16) {
    std::thread::spawn(move || {
        let rx = match mdns.browse(SERVICE_TYPE) {
            Ok(r) => r,
            Err(e) => {
                eprintln!("[overship] mDNS browse failed: {e}");
                return;
            }
        };
        let mut found: HashMap<String, Peer> = HashMap::new();
        loop {
            let ev = match rx.recv() {
                Ok(ev) => ev,
                Err(_) => break,
            };
            match ev {
                ServiceEvent::ServiceResolved(info) => {
                    let name = match info.get_property_val_str("name").map(|s| s.trim().to_string()) {
                        Some(s) if !s.is_empty() => s,
                        _ => info.get_hostname().trim_end_matches('.').to_string(),
                    };
                    let fullname = info.get_fullname().to_string();
                    let port = info.get_port();
                    // Our own advertisement comes back through the browse too.
                    if name == device && port == my_port {
                        continue;
                    }
                    let Some(addr) = info
                        .get_addresses_v4()
                        .into_iter()
                        .find(|a| !a.is_loopback())
                        .map(|a| a.to_string())
                    else {
                        continue;
                    };
                    let peer = Peer {
                        name: name.chars().take(64).collect(),
                        host: info.get_hostname().trim_end_matches('.').to_string(),
                        addr,
                        port,
                    };
                    let changed = found.get(&fullname) != Some(&peer);
                    if changed {
                        println!(
                            "[overship] peer found: {} at {}:{}",
                            peer.name, peer.addr, peer.port
                        );
                    }
                    found.insert(fullname, peer);
                }
                ServiceEvent::ServiceRemoved(_, fullname) => {
                    if let Some(p) = found.remove(&fullname) {
                        println!("[overship] peer left: {} ({}:{})", p.name, p.addr, p.port);
                    }
                }
                _ => continue,
            }
            state::set_peers(found.values().cloned().collect());
            crate::hub::refresh();
        }
    });
}

fn device_name() -> String {
    std::env::var("OVERSHIP_NAME")
        .ok()
        .filter(|s| !s.trim().is_empty() && s.len() <= 64)
        .unwrap_or_else(|| {
            std::fs::read_to_string("/etc/hostname")
                .map(|s| s.trim().to_string())
                .ok()
                .filter(|s| !s.is_empty())
                .unwrap_or_else(|| "laptop".into())
        })
}

/// Non-loopback IPv4 addresses, for showing the phone where to connect.
fn lan_addrs() -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    if let Ok(o) = std::process::Command::new("ip")
        .args(["-4", "-o", "addr", "show", "scope", "global"])
        .output()
    {
        for line in String::from_utf8_lossy(&o.stdout).lines() {
            if let Some(pos) = line.find("inet ") {
                if let Some(ip) = line[pos + 5..].split_whitespace().next() {
                    if let Ok(v4) = ip.parse::<Ipv4Addr>() {
                        if !v4.is_loopback() && !out.contains(&ip.to_string()) {
                            out.push(ip.to_string());
                        }
                    }
                }
            }
        }
    }
    if out.is_empty() {
        // Fallback: the kernel picks the source address for our default route.
        if let Ok(sock) = std::net::UdpSocket::bind("0.0.0.0:0") {
            if sock.connect("192.0.2.1:80").is_ok() {
                if let Ok(a) = sock.local_addr() {
                    if !a.ip().is_loopback() {
                        out.push(a.ip().to_string());
                    }
                }
            }
        }
    }
    out
}

/// UDP broadcast discovery fallback for clients that cannot use mDNS
/// (notably the Android app on networks where multicast is filtered):
/// a probe starting with `DISCOVER_MAGIC` gets back a small JSON identity.
/// Never logged per packet, so idle networks stay quiet.
async fn serve_discovery(device: String, port: u16) {
    let sock = match tokio::net::UdpSocket::bind((HOST, port)).await {
        Ok(s) => s,
        Err(e) => {
            eprintln!("[overship] UDP discovery disabled (cannot bind udp/{port}: {e}); mDNS + manual address still work");
            return;
        }
    };
    let mut buf = [0u8; 256];
    loop {
        let (n, from) = match sock.recv_from(&mut buf).await {
            Ok(v) => v,
            Err(_) => continue,
        };
        // Accept the magic with or without a trailing version suffix / newline.
        if !buf[..n].starts_with(protocol::DISCOVER_MAGIC) {
            continue;
        }
        let reply = serde_json::json!({
            "overship": 1,
            "name": device,
            "port": port,
            "addrs": lan_addrs(),
        })
        .to_string();
        let _ = sock.send_to(reply.as_bytes(), from).await;
    }
}

/// Binary protocol v1, one file per connection (see protocol.rs).
async fn handle_file(mut sock: TcpStream, first8: [u8; 8], dir: PathBuf) -> Result<()> {
    let peer = sock.peer_addr().context("peer addr")?;
    let start = Instant::now();

    let mut hdr = [0u8; 3];
    sock.read_exact(&mut hdr).await.context("reading header")?;
    if &first8 != MAGIC {
        bail!("bad magic from {peer}");
    }
    if hdr[0] != VERSION {
        bail!("unsupported version {} from {peer}", hdr[0]);
    }
    let name_len = u16::from_be_bytes([hdr[1], hdr[2]]) as usize;
    if name_len == 0 || name_len > 1024 {
        bail!("bad filename length {name_len} from {peer}");
    }
    let mut name_buf = vec![0u8; name_len];
    sock.read_exact(&mut name_buf).await.context("reading filename")?;
    let raw_name = String::from_utf8_lossy(&name_buf).to_string();

    let mut sz = [0u8; 8];
    sock.read_exact(&mut sz).await.context("reading size")?;
    let total = u64::from_be_bytes(sz);

    let mut sl = [0u8; 2];
    sock.read_exact(&mut sl).await.context("reading sender name len")?;
    let s_len = u16::from_be_bytes(sl) as usize;
    if s_len > 256 {
        bail!("sender name too long from {peer}");
    }
    let mut s_buf = vec![0u8; s_len];
    sock.read_exact(&mut s_buf).await.context("reading sender name")?;
    let sender = String::from_utf8_lossy(&s_buf).to_string();

    let mut inc = Incoming::begin(&dir, &raw_name, total, &sender).await?;
    let mut buf = vec![0u8; CHUNK];
    while inc.written() < inc.total() {
        let want = (inc.total() - inc.written()).min(CHUNK as u64) as usize;
        let n = match sock.read(&mut buf[..want]).await {
            Ok(0) => {
                inc.abort().await;
                bail!("connection closed early from {peer}");
            }
            Ok(n) => n,
            Err(e) => {
                inc.abort().await;
                return Err(e).context("reading file data");
            }
        };
        if let Err(e) = inc.write(&buf[..n]).await {
            inc.abort().await;
            return Err(e);
        }
    }

    let mut expected = [0u8; 32];
    sock.read_exact(&mut expected).await.context("reading checksum")?;
    let name = inc.name().to_string();
    match inc.finish(Some(expected)).await {
        Ok(dest) => {
            let secs = start.elapsed().as_secs_f64();
            let mbps = if secs > 0.0 { (total as f64 / 1e6) / secs } else { 0.0 };
            println!(
                "[overship] received \"{name}\" ({total} bytes) from {sender} ({peer}) in {secs:.2}s ({mbps:.1} MB/s) -> {}",
                dest.display()
            );
            let _ = sock.write_all(&[0x01]).await;
            Ok(())
        }
        Err(e) => {
            let _ = sock.write_all(&[0x00]).await;
            Err(e)
        }
    }
}

async fn connection(mut sock: TcpStream) {
    // First 8 bytes decide the protocol: "OVERSHIP" -> binary, anything else -> HTTP.
    let mut first8 = [0u8; 8];
    if let Err(e) = sock.read_exact(&mut first8).await {
        eprintln!("[overship] handshake read failed: {e}");
        return;
    }
    let res = if &first8 == MAGIC {
        // Read per connection: the user can change the download folder at any time.
        handle_file(sock, first8, hub::recv_dir()).await
    } else {
        http::handle(sock, first8).await
    };
    if let Err(e) = res {
        eprintln!("[overship] error handling transfer: {e:#}");
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let device = device_name();
    let dir = settings::recv_dir();
    let port = listen_port();
    tokio::fs::create_dir_all(&dir).await.context("creating receive dir")?;

    state::init(&device, lan_addrs(), port);
    state::set_recv_dir(&dir.to_string_lossy());
    // Pending offers (files awaiting the receiver's accept/decline) live next
    // to the status file, so test instances with their own status path stay isolated.
    let inbox = state::status_path()
        .parent()
        .map(|p| p.join("inbox"))
        .unwrap_or_else(|| PathBuf::from("inbox"));
    tokio::fs::create_dir_all(&inbox).await.context("creating offer inbox")?;
    hub::init(dir.clone(), inbox);

    // mDNS announcement: other Overship devices on the same Wi-Fi find us by name.
    let host_name = format!("{}.local.", device.replace([' ', '.'], "-"));
    let ip: std::net::IpAddr = "0.0.0.0".parse().unwrap();
    let txt: HashMap<String, String> = [("name".to_string(), device.clone())].into_iter().collect();
    // enable_addr_auto: publish the real interface addresses instead of the
    // 0.0.0.0 placeholder, otherwise resolvers drop the A record.
    let info = ServiceInfo::new(SERVICE_TYPE, &device, &host_name, ip, port, Some(txt))
        .with_context(|| format!("building mDNS service for {device}"))?
        .enable_addr_auto();
    let mdns = ServiceDaemon::new().context("starting mDNS daemon")?;
    mdns.register(info).context("registering mDNS service")?;

    // Browse for the other people on the network so we can send to a chosen one.
    spawn_peer_discovery(mdns.clone(), device.clone(), port);

    println!("[overship] \"{device}\" advertising {SERVICE_TYPE} on port {port}");
    println!("[overship] receiving into {}", dir.display());
    println!("[overship] status file {}", state::status_path().display());
    for ip in lan_addrs() {
        println!("[overship] phone/browser: http://{ip}:{port}/");
    }

    // Expire stale browser devices and unanswered offers; delete undelivered bytes.
    tokio::spawn(async {
        let mut tick = tokio::time::interval(std::time::Duration::from_secs(3));
        loop {
            tick.tick().await;
            hub::cleanup().await;
        }
    });

    // Keep the address list fresh (Wi-Fi switches, DHCP renewals).
    tokio::spawn(async {
        let mut tick = tokio::time::interval(std::time::Duration::from_secs(10));
        loop {
            tick.tick().await;
            let now = lan_addrs();
            if !now.is_empty() {
                state::set_addrs(now);
            }
        }
    });

    let listener = TcpListener::bind((HOST, port))
        .await
        .with_context(|| format!("binding {HOST}:{port} (is another overshipd running?)"))?;
    tokio::spawn(serve_discovery(device.clone(), port));
    loop {
        let (sock, peer) = listener.accept().await.context("accepting connection")?;
        println!("[overship] connection from {peer}");
        tokio::spawn(connection(sock));
    }
}
