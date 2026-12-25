//! `overship send <ip-or-hostname> <file> [sender-name]`
//! Desktop test client — proves the protocol before the Android app exists.
//! Phone/browser can also speak this directly (see README).

mod protocol;

use anyhow::{bail, Context, Result};
use protocol::*;
use sha2::{Digest, Sha256};
use std::path::Path;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

const CHUNK: usize = 256 * 1024;

#[tokio::main]
async fn main() -> Result<()> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.len() < 3 || args[0] != "send" {
        eprintln!("usage: overship send <ip-or-hostname> <file> [sender-name]");
        std::process::exit(2);
    }
    let host = &args[1];
    let path = Path::new(&args[2]);
    let sender = args.get(3).cloned().unwrap_or_else(|| "desktop-test".into());

    let meta = tokio::fs::metadata(path).await.context("metadata")?;
    if !meta.is_file() {
        bail!("{} is not a regular file", path.display());
    }
    let name = path.file_name().and_then(|s| s.to_str()).context("bad filename")?;
    let size = meta.len();

    let addr = format!("{host}:{DEFAULT_PORT}");
    let mut sock = TcpStream::connect(&addr).await.with_context(|| format!("connecting to {addr}"))?;

    let mut header = Vec::new();
    header.extend_from_slice(MAGIC);
    header.push(VERSION);
    header.extend_from_slice(&(name.len() as u16).to_be_bytes());
    header.extend_from_slice(name.as_bytes());
    header.extend_from_slice(&size.to_be_bytes());
    header.extend_from_slice(&(sender.len() as u16).to_be_bytes());
    header.extend_from_slice(sender.as_bytes());
    sock.write_all(&header).await.context("sending header")?;

    let mut file = tokio::fs::File::open(path).await.context("opening file")?;
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; CHUNK];
    let mut sent: u64 = 0;
    loop {
        let n = file.read(&mut buf).await.context("reading file")?;
        if n == 0 { break; }
        hasher.update(&buf[..n]);
        sock.write_all(&buf[..n]).await.context("sending file data")?;
        sent += n as u64;
        if size > 0 {
            print!("\r{:.1}% ({sent}/{size} bytes)", sent as f64 * 100.0 / size as f64);
        }
    }
    sock.write_all(hasher.finalize().as_slice()).await.context("sending checksum")?;

    let mut reply = [0u8; 1];
    sock.read_exact(&mut reply).await.context("waiting for receiver reply")?;
    if reply[0] == 0x01 {
        println!("\nOK: \"{name}\" sent to {host}");
    } else {
        bail!("receiver reported checksum mismatch");
    }
    Ok(())
}
