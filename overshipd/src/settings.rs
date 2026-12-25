//! User settings that survive restarts. For now one thing: the folder accepted
//! files are saved into. Stored in `~/.config/overship/settings.json`
//! (`OVERSHIP_SETTINGS_FILE` overrides for test instances).
use serde::{Deserialize, Serialize};
use std::path::{Component, Path, PathBuf};

use crate::protocol::RECV_DIR_NAME;

#[derive(Clone, Debug, Default, Serialize, Deserialize)]
pub struct Settings {
    /// Absolute folder chosen by the user; `None` = the default (~/Downloads/Overship).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub recv_dir: Option<String>,
}

fn home() -> PathBuf {
    std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."))
}

/// `OVERSHIP_SETTINGS_FILE` or `~/.config/overship/settings.json`.
pub fn settings_path() -> PathBuf {
    if let Some(p) = std::env::var_os("OVERSHIP_SETTINGS_FILE").filter(|p| !p.is_empty()) {
        return PathBuf::from(p);
    }
    home().join(".config").join("overship").join("settings.json")
}

pub fn default_recv_dir() -> PathBuf {
    home().join("Downloads").join(RECV_DIR_NAME)
}

/// `OVERSHIP_RECV_DIR` pins the folder for a test instance; the setting can't change it then.
pub fn env_locked() -> Option<PathBuf> {
    std::env::var_os("OVERSHIP_RECV_DIR")
        .filter(|p| !p.is_empty())
        .map(PathBuf::from)
}

pub fn load() -> Settings {
    std::fs::read_to_string(settings_path())
        .ok()
        .and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

pub fn save(s: &Settings) -> Result<(), String> {
    let path = settings_path();
    if let Some(dir) = path.parent() {
        std::fs::create_dir_all(dir).map_err(|e| format!("could not create {}: {e}", dir.display()))?;
    }
    let data = serde_json::to_string_pretty(s).map_err(|e| e.to_string())?;
    std::fs::write(&path, format!("{data}\n")).map_err(|e| format!("could not write {}: {e}", path.display()))
}

/// The folder in effect at startup: env override, then the saved setting, then the default.
pub fn recv_dir() -> PathBuf {
    if let Some(p) = env_locked() {
        return p;
    }
    match load().recv_dir {
        Some(p) if !p.trim().is_empty() => PathBuf::from(p),
        _ => default_recv_dir(),
    }
}

/// Clean up a user-typed folder path without touching the filesystem.
/// Expands `~` / `~/…`, requires an absolute path, collapses `.` / `..` / `//`,
/// and refuses the filesystem root (the whole disk is never a sensible inbox).
pub fn expand_dir(raw: &str, home: &Path) -> Result<PathBuf, String> {
    let s = raw.trim();
    if s.is_empty() {
        return Err("the folder path is empty".into());
    }
    if s.len() > 1024 {
        return Err("the folder path is too long".into());
    }
    if s.chars().any(|c| c.is_control()) {
        return Err("the folder path contains control characters".into());
    }
    let expanded: PathBuf = if s == "~" {
        home.to_path_buf()
    } else if let Some(rest) = s.strip_prefix("~/") {
        home.join(rest)
    } else {
        PathBuf::from(s)
    };
    if !expanded.is_absolute() {
        return Err("use an absolute path (or one starting with ~/)".into());
    }
    let mut clean = PathBuf::new();
    for comp in expanded.components() {
        match comp {
            Component::Prefix(p) => clean.push(p.as_os_str()),
            Component::RootDir => clean.push("/"),
            Component::CurDir => {}
            Component::ParentDir => {
                clean.pop();
            }
            Component::Normal(c) => clean.push(c),
        }
    }
    if clean.parent().is_none() {
        return Err("pick a folder, not the filesystem root".into());
    }
    Ok(clean)
}

/// Expand + create the folder; returns the absolute path to save into.
pub fn resolve_dir(raw: &str) -> Result<PathBuf, String> {
    let clean = expand_dir(raw, &home())?;
    std::fs::create_dir_all(&clean).map_err(|e| format!("could not create {}: {e}", clean.display()))?;
    if !clean.is_dir() {
        return Err(format!("{} is not a folder", clean.display()));
    }
    Ok(clean)
}

/// Shorten `$HOME/...` to `~/...` for display.
pub fn display_dir(path: &str) -> String {
    let h = home().to_string_lossy().into_owned();
    if path == h {
        return "~".into();
    }
    match path.strip_prefix(&format!("{h}/")) {
        Some(rest) => format!("~/{rest}"),
        None => path.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn expand_accepts_tilde_and_absolute() {
        let home = Path::new("/home/tester");
        assert_eq!(expand_dir("~/Videos/Overship", home).unwrap(), PathBuf::from("/home/tester/Videos/Overship"));
        assert_eq!(expand_dir("~/", home).unwrap(), PathBuf::from("/home/tester"));
        assert_eq!(expand_dir("  /mnt/usb/inbox/  ", home).unwrap(), PathBuf::from("/mnt/usb/inbox"));
        assert_eq!(expand_dir("/mnt/a/../b//c", home).unwrap(), PathBuf::from("/mnt/b/c"));
    }

    #[test]
    fn expand_rejects_bad_input() {
        let home = Path::new("/home/tester");
        assert!(expand_dir("", home).is_err());
        assert!(expand_dir("   ", home).is_err());
        assert!(expand_dir("relative/dir", home).is_err());
        assert!(expand_dir("/", home).is_err());
        assert!(expand_dir("~/../../..", home).is_err());
        assert!(expand_dir("/tmp/bad\nname", home).is_err());
    }

    #[test]
    fn display_shortens_home() {
        let h = home().to_string_lossy().into_owned();
        assert_eq!(display_dir(&format!("{h}/Downloads/Overship")), "~/Downloads/Overship");
        assert_eq!(display_dir("/mnt/usb/inbox"), "/mnt/usb/inbox");
    }
}
