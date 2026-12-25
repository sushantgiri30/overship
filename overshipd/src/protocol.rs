//! Overship wire protocol v1 (LAN only).
//!
//! Sender -> receiver, one TCP connection per file:
//!   1. Magic:        "OVERSHIP" (8 bytes)
//!   2. Version:      u8 = 1
//!   3. Filename len: u16 BE, then filename bytes (UTF-8, basename only)
//!   4. File size:    u64 BE
//!   5. Sender name len: u16 BE, then bytes (e.g. "Pixel 9")
//!   6. Raw file bytes (exactly `size` bytes, streamed — no base64/JSON)
//!   7. SHA-256 of file content (32 bytes)
//!
//! Receiver replies one byte: 0x01 = OK, 0x00 = checksum mismatch.

use std::path::{Path, PathBuf};

pub const MAGIC: &[u8; 8] = b"OVERSHIP";
pub const VERSION: u8 = 1;
pub const DEFAULT_PORT: u16 = 53317;
pub const SERVICE_TYPE: &str = "_overship._tcp.local.";
/// UDP broadcast probe for devices whose mDNS is blocked (many Android phones /
/// guest Wi-Fi APs). The daemon answers on UDP, same port as TCP.
pub const DISCOVER_MAGIC: &[u8] = b"OVERSHIP_DISCOVER_V1";
pub const RECV_DIR_NAME: &str = "Overship";

/// Reduce an untrusted sender-supplied filename to a safe basename.
/// Rejects path separators, `..`, control chars, empty and oversized names.
pub fn safe_basename(raw: &str) -> Option<String> {
    let name = raw.trim();
    if name.is_empty() || name.len() > 255 {
        return None;
    }
    if name.contains('\0') || name.chars().any(|c| c.is_control()) {
        return None;
    }
    // Path::file_name strips any directory part on either separator style.
    let base = Path::new(name).file_name()?.to_str()?.to_string();
    if base.is_empty() || base == "." || base == ".." || base.contains('/') || base.contains('\\') {
        return None;
    }
    // No traversal components anywhere in the original.
    for part in name.split(['/', '\\']) {
        if part == ".." {
            return None;
        }
    }
    Some(base)
}

/// Pick a non-colliding destination path inside `dir` for `name`.
/// `report.txt` -> `report (1).txt` -> `report (2).txt` ...
pub fn unique_path(dir: &Path, name: &str) -> PathBuf {
    let first = dir.join(name);
    if !first.exists() {
        return first;
    }
    let (stem, ext) = match name.rfind('.') {
        Some(i) if i > 0 => (&name[..i], &name[i..]),
        _ => (name, ""),
    };
    for n in 1..1000 {
        let cand = dir.join(format!("{stem} ({n}){ext}"));
        if !cand.exists() {
            return cand;
        }
    }
    dir.join(format!("{name}.dup"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn basename_accepts_plain_names() {
        assert_eq!(safe_basename("holiday.mp4").as_deref(), Some("holiday.mp4"));
        assert_eq!(safe_basename("my photo (1).jpg").as_deref(), Some("my photo (1).jpg"));
        assert_eq!(safe_basename("résumé.pdf").as_deref(), Some("résumé.pdf"));
    }

    #[test]
    fn basename_strips_or_rejects_traversal() {
        // Any ".." component rejects the whole name rather than stripping it.
        assert_eq!(safe_basename("../../etc/passwd"), None);
        assert_eq!(safe_basename("sub/../x.txt"), None);
        // On Linux a backslash is just a character, so Windows-style paths are rejected.
        assert_eq!(safe_basename("C:\\Users\\a\\note.txt"), None);
        assert_eq!(safe_basename(".."), None);
        assert_eq!(safe_basename("."), None);
        assert_eq!(safe_basename(""), None);
        assert_eq!(safe_basename("   "), None);
        assert_eq!(safe_basename("bad\0name"), None);
        assert_eq!(safe_basename("bad\nname"), None);
        assert_eq!(safe_basename(&"a".repeat(256)), None);
    }

    #[test]
    fn unique_path_never_overwrites() {
        let dir = std::env::temp_dir().join(format!("overship-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let p0 = unique_path(&dir, "report.txt");
        assert_eq!(p0.file_name().unwrap(), "report.txt");
        fs::write(&p0, b"a").unwrap();
        let p1 = unique_path(&dir, "report.txt");
        assert_eq!(p1.file_name().unwrap(), "report (1).txt");
        fs::write(&p1, b"b").unwrap();
        let p2 = unique_path(&dir, "noext");
        assert_eq!(p2.file_name().unwrap(), "noext");
        fs::write(&p2, b"c").unwrap();
        let p3 = unique_path(&dir, "noext");
        assert_eq!(p3.file_name().unwrap(), "noext (1)");
        let _ = fs::remove_dir_all(&dir);
    }
}
