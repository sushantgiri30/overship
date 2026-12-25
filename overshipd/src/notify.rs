//! Laptop notifications: Omarchy pop-ups and sounds.
//!
//! Pop-ups go through Omarchy's own notification helper
//! (`/usr/share/omarchy/bin/omarchy-notification-send`, the script
//! `omarchy notification send` runs): it makes the same D-Bus `Notify` call
//! every desktop app makes, so the `omarchy.notifications` shell service draws
//! a normal Omarchy card — glyph, inline buttons, history, Do Not Disturb.
//! That service draws cards but plays no sound, so the freedesktop sound
//! theme's event sounds are played alongside with `pw-play` (or `paplay`).
//! Without the helper (no Omarchy) everything here quietly does nothing.
//!
//! Three moments raise a pop-up + sound on the laptop:
//! - an offer addressed to this laptop — the card carries Accept / Decline;
//! - an incoming transfer that takes a while (after a short delay, so small
//!   files only show the "received" card);
//! - a file that was saved — replaces the "Receiving…" card when there was one.
//!
//! `OVERSHIP_NOTIFY=0` turns all of it off, `OVERSHIP_SOUND=0` only the
//! sounds, and `OMARCHY_NOTIFICATION_SEND` points at a different helper.

use std::ffi::OsString;
use std::io::Read;
use std::path::PathBuf;
use std::process::{Command, Stdio};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, Sender};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant, SystemTime};

use crate::hub;
use crate::settings;
use crate::state;

const APP: &str = "Overship";
/// Same glyphs the bar widget uses: incoming request, receiving, done.
const GLYPH_OFFER: &str = "󰒊";
const GLYPH_RECEIVING: &str = "󰇚";
const GLYPH_SAVED: &str = "󰗠";
/// The helper's `-t` value is milliseconds; Omarchy stretches normal cards up to 30 s.
const OFFER_TTL_MS: &str = "30000";
const RECEIVING_TTL_MS: &str = "30000";
const SAVED_TTL_MS: &str = "8000";
/// A transfer has to run this long before the "Receiving…” card appears, so a
/// quick file only produces the "received" pop-up (the two would otherwise
/// land on top of each other).
const RECEIVING_DELAY: Duration = Duration::from_millis(1200);
/// Upper bound for one helper call, so a stuck notification daemon can never
/// block the notifier thread for long.
const RUN_TIMEOUT: Duration = Duration::from_secs(4);
const SOUND_ARRIVED: &str = "message-new-instant";
const SOUND_SAVED: &str = "complete";
const PREVIEW_MAX_AGE: Duration = Duration::from_secs(6 * 3600);
const PRUNE_EVERY: Duration = Duration::from_secs(3600);

// ---------------------------------------------------------------------------
// Public hooks (called from the state / hub code). None of them block.

/// A new offer addressed to this laptop. `preview` is the small JPEG shown on
/// picture offers (written to a cache file for the card's image slot).
pub fn offer(id: &str, from: &str, file: &str, size: u64, preview: Option<&[u8]>) {
    submit(Event::Offer {
        id: id.to_string(),
        from: from.to_string(),
        file: file.to_string(),
        size,
        preview: preview.filter(|p| hub::looks_like_jpeg(p)).map(|p| p.to_vec()),
    });
}

/// A file started arriving into this laptop (first bytes of a transfer).
pub fn receiving(file: &str, size: u64, from: &str) {
    submit(Event::Receiving {
        file: file.to_string(),
        size,
        from: from.to_string(),
    });
}

/// A transfer stopped without saving anything (sender went away, checksum
/// failed, …). Drops a "Receiving…” card that has not been shown yet.
pub fn receiving_aborted() {
    submit(Event::Aborted);
}

/// A file was saved into the download folder.
pub fn saved(from: &str, file: &str, size: u64, path: &str) {
    submit(Event::Saved {
        from: from.to_string(),
        file: file.to_string(),
        size,
        path: path.to_string(),
    });
}

// ---------------------------------------------------------------------------
// Events + worker thread.
//
// One dedicated thread owns every helper call, so notifications come out in
// order, the "Receiving…” delay is just a deadline in its loop, and a slow
// sound player or helper never delays the daemon's async tasks.

enum Event {
    Offer { id: String, from: String, file: String, size: u64, preview: Option<Vec<u8>> },
    Receiving { file: String, size: u64, from: String },
    Aborted,
    Saved { from: String, file: String, size: u64, path: String },
}

struct PendingReceiving {
    deadline: Instant,
    file: String,
    from: String,
    size: u64,
}

struct Worker {
    pending_receiving: Option<PendingReceiving>,
    /// Notification id of the "Receiving…” card on screen, so the saved card
    /// can replace it instead of stacking a second one on top.
    receiving_notif: Option<String>,
}

fn submit(ev: Event) {
    if env_off("OVERSHIP_NOTIFY") || notifier().is_none() {
        return;
    }
    let _ = sender().send(ev);
}

fn sender() -> &'static Sender<Event> {
    static TX: OnceLock<Sender<Event>> = OnceLock::new();
    TX.get_or_init(|| {
        let (tx, rx) = mpsc::channel::<Event>();
        let _ = std::thread::Builder::new()
            .name("overship-notify".into())
            .spawn(move || worker(rx));
        tx
    })
}

fn worker(rx: Receiver<Event>) {
    let mut w = Worker {
        pending_receiving: None,
        receiving_notif: None,
    };
    loop {
        // A transfer that is still running once the delay is over gets its card now.
        if w.pending_receiving.as_ref().is_some_and(|p| Instant::now() >= p.deadline) {
            w.show_receiving();
        }
        let wait = match &w.pending_receiving {
            Some(p) => p.deadline.saturating_duration_since(Instant::now()),
            None => Duration::from_secs(3600),
        };
        match rx.recv_timeout(wait) {
            Ok(ev) => w.handle(ev),
            Err(RecvTimeoutError::Timeout) => continue,
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }
}

impl Worker {
    fn handle(&mut self, ev: Event) {
        match ev {
            Event::Offer { id, from, file, size, preview } => self.offer(&id, &from, &file, size, preview.as_deref()),
            Event::Receiving { file, size, from } => {
                self.pending_receiving = Some(PendingReceiving {
                    deadline: Instant::now() + RECEIVING_DELAY,
                    file,
                    from,
                    size,
                });
            }
            Event::Aborted => self.pending_receiving = None,
            Event::Saved { from, file, size, path } => {
                // A quick transfer never showed "Receiving…": nothing to cancel.
                self.pending_receiving = None;
                self.saved(&from, &file, size, &path);
            }
        }
    }

    /// "Incoming file from …" with Accept / Decline right on the card.
    fn offer(&mut self, id: &str, from: &str, file: &str, size: u64, preview: Option<&[u8]>) {
        let port = state::port();
        let image = preview.and_then(|bytes| {
            let path = previews_dir().join(format!("{id}.jpg"));
            std::fs::create_dir_all(previews_dir()).ok()?;
            std::fs::write(&path, bytes).ok()?;
            Some(path)
        });
        let args = offer_args(
            port,
            &curl_path(),
            id,
            &one_line(from),
            &shorten(&one_line(file), 120),
            size,
            image.as_deref(),
        );
        run_notifier(&args);
        play_sound(SOUND_ARRIVED);
    }

    /// The delayed "Receiving …" card (the transfer is still in progress).
    fn show_receiving(&mut self) {
        let Some(p) = self.pending_receiving.take() else { return };
        let headline = format!("Receiving file from {}", one_line(&p.from));
        let desc = format!("{} · {}", shorten(&one_line(&p.file), 120), fmt_size(p.size));
        let mut args = flags(GLYPH_RECEIVING, "normal", RECEIVING_TTL_MS);
        args.push("-p".into());
        args.push(headline.into());
        args.push(desc.into());
        self.receiving_notif = run_notifier(&args).and_then(|out| parse_notif_id(&out));
        play_sound(SOUND_ARRIVED);
    }

    /// "Received …" — replaces the "Receiving …" card when one was shown.
    fn saved(&mut self, from: &str, file: &str, size: u64, path: &str) {
        let headline = format!("Received from {}", one_line(from));
        let dir = std::path::Path::new(path)
            .parent()
            .map(|d| settings::display_dir(&d.to_string_lossy()))
            .unwrap_or_default();
        let desc = if dir.is_empty() {
            format!("{} · {}", shorten(&one_line(file), 120), fmt_size(size))
        } else {
            format!("{} · {} · saved to {}", shorten(&one_line(file), 120), fmt_size(size), one_line(&dir))
        };
        let mut args = flags(GLYPH_SAVED, "normal", SAVED_TTL_MS);
        if let Some(id) = self.receiving_notif.take() {
            args.push("-r".into());
            args.push(id.into());
        }
        args.push(headline.into());
        args.push(desc.into());
        run_notifier(&args);
        play_sound(SOUND_SAVED);
    }
}

// ---------------------------------------------------------------------------
// Argument building (pure, so it can be tested without Omarchy around).

/// The helper's options that come before the headline.
fn flags(glyph: &str, urgency: &str, ttl_ms: &str) -> Vec<OsString> {
    vec![
        "--app-name".into(),
        APP.into(),
        "-g".into(),
        glyph.into(),
        "-u".into(),
        urgency.into(),
        "-t".into(),
        ttl_ms.into(),
    ]
}

/// Full argv (after the helper's own path) for an incoming offer: Accept is
/// the first action, so clicking the card itself accepts — Omarchy's rule
/// that the first `--action` is what the card click runs.
fn offer_args(port: u16, curl: &str, id: &str, from: &str, file: &str, size: u64, image: Option<&std::path::Path>) -> Vec<OsString> {
    let mut args = flags(GLYPH_OFFER, "normal", OFFER_TTL_MS);
    if let Some(img) = image {
        args.push("--image".into());
        args.push(img.as_os_str().to_os_string());
    }
    args.push(format!("Incoming file from {from}").into());
    args.push(format!("{file} · {}", fmt_size(size)).into());
    // The words after a program are passed to it as separate arguments (no
    // shell is involved), so the offer id can never become part of a command.
    for (label, verb) in [("Accept", "accept"), ("Decline", "decline")] {
        let url = format!("http://127.0.0.1:{port}/api/offers/{id}/{verb}");
        args.push("--action".into());
        args.push(label.into());
        args.push(curl.into());
        args.extend(["-s", "-X", "POST"].iter().map(|s| OsString::from(*s)));
        args.push(url.into());
    }
    args
}

/// `-p` prints the notification id (a number) and nothing else.
fn parse_notif_id(out: &str) -> Option<String> {
    let id = out.trim();
    (!id.is_empty() && id.len() <= 10 && id.bytes().all(|b| b.is_ascii_digit())).then(|| id.to_string())
}

// ---------------------------------------------------------------------------
// Finding and running the helpers.

fn env_off(name: &str) -> bool {
    matches!(
        std::env::var(name).ok().as_deref().map(str::trim),
        Some("0" | "off" | "false" | "no")
    )
}

fn find_in_path(program: &str) -> Option<PathBuf> {
    let mut dirs: Vec<PathBuf> = std::env::split_paths(&std::env::var_os("PATH").unwrap_or_default()).collect();
    // The systemd unit runs with a minimal PATH; these cover the usual homes.
    for d in ["/usr/bin", "/usr/local/bin", "/bin"] {
        let p = PathBuf::from(d);
        if !dirs.contains(&p) {
            dirs.push(p);
        }
    }
    dirs.into_iter().map(|d| d.join(program)).find(|p| is_executable(p))
}

#[cfg(unix)]
fn is_executable(p: &std::path::Path) -> bool {
    use std::os::unix::fs::PermissionsExt;
    std::fs::metadata(p).map(|m| m.is_file() && m.permissions().mode() & 0o111 != 0).unwrap_or(false)
}

/// Omarchy's notification helper: `OMARCHY_NOTIFICATION_SEND` override, then
/// PATH, then its fixed install location. `None` = no Omarchy = no pop-ups.
fn notifier() -> Option<&'static PathBuf> {
    static BIN: OnceLock<Option<PathBuf>> = OnceLock::new();
    BIN.get_or_init(|| {
        if let Some(p) = std::env::var_os("OMARCHY_NOTIFICATION_SEND").filter(|p| !p.is_empty()) {
            return Some(PathBuf::from(p));
        }
        find_in_path("omarchy-notification-send").or_else(|| {
            let p = PathBuf::from("/usr/share/omarchy/bin/omarchy-notification-send");
            is_executable(&p).then_some(p)
        })
    })
    .as_ref()
}

fn curl_path() -> String {
    // The action runs in the shell's environment, which normally has curl on
    // PATH; an absolute path also survives a minimal one.
    find_in_path("curl")
        .unwrap_or_else(|| PathBuf::from("/usr/bin/curl"))
        .to_string_lossy()
        .into_owned()
}

/// Runs a prepared command to completion, capturing stdout; killed after
/// `timeout`. `Some(stdout)` when it ran (whatever its exit status).
fn run_capture(mut cmd: Command, timeout: Duration) -> Option<String> {
    cmd.stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null());
    let mut child = cmd.spawn().ok()?;
    let deadline = Instant::now() + timeout;
    loop {
        match child.try_wait() {
            Ok(Some(_)) => {
                let mut out = String::new();
                if let Some(mut so) = child.stdout.take() {
                    let _ = so.read_to_string(&mut out);
                }
                return Some(out);
            }
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    eprintln!("[overship] notification helper timed out");
                    return None;
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(_) => return None,
        }
    }
}

fn run_notifier(args: &[OsString]) -> Option<String> {
    let bin = notifier()?;
    let mut cmd = Command::new(bin);
    cmd.args(args);
    run_capture(cmd, RUN_TIMEOUT)
}

// ---------------------------------------------------------------------------
// Sound: the freedesktop theme's event sounds, played next to the card.

/// `omarchy-shell notifications isDnd` — the same switch the shell honours
/// for cards. While it is on, the sound stays quiet too.
fn dnd_on() -> bool {
    let shell = find_in_path("omarchy-shell").or_else(|| {
        let p = PathBuf::from("/usr/share/omarchy/bin/omarchy-shell");
        is_executable(&p).then_some(p)
    });
    let Some(shell) = shell else { return false };
    let mut cmd = Command::new(shell);
    cmd.args(["notifications", "isDnd"]);
    matches!(run_capture(cmd, RUN_TIMEOUT), Some(out) if out.trim() == "on")
}

fn sound_player() -> Option<&'static str> {
    static PLAYER: OnceLock<Option<&'static str>> = OnceLock::new();
    *PLAYER.get_or_init(|| {
        for p in ["pw-play", "paplay"] {
            if find_in_path(p).is_some() {
                return Some(p);
            }
        }
        None
    })
}

/// `<name>.oga` from the freedesktop sound theme (user copies first).
fn sound_file(name: &str) -> Option<PathBuf> {
    let file = format!("{name}.oga");
    let mut dirs: Vec<PathBuf> = Vec::new();
    if let Some(xdg) = std::env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
        dirs.push(PathBuf::from(xdg).join("sounds/freedesktop/stereo"));
    }
    if let Some(home) = std::env::var_os("HOME").filter(|v| !v.is_empty()) {
        dirs.push(PathBuf::from(&home).join(".local/share/sounds/freedesktop/stereo"));
        dirs.push(PathBuf::from(&home).join(".local/share/sounds/__custom/stereo"));
    }
    if let Some(list) = std::env::var_os("XDG_DATA_DIRS").filter(|v| !v.is_empty()) {
        for d in std::env::split_paths(&list) {
            dirs.push(d.join("sounds/freedesktop/stereo"));
        }
    }
    dirs.push(PathBuf::from("/usr/share/sounds/freedesktop/stereo"));
    dirs.into_iter().map(|d| d.join(&file)).find(|p| p.is_file())
}

fn play_sound(name: &str) {
    if env_off("OVERSHIP_SOUND") || dnd_on() {
        return;
    }
    let (Some(player), Some(file)) = (sound_player(), sound_file(name)) else { return };
    let mut cmd = Command::new(player);
    cmd.arg(&file).stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
    if let Ok(mut child) = cmd.spawn() {
        // The player exits on its own after a second or two; reap it in the
        // background so it does not linger as a zombie.
        let _ = std::thread::Builder::new()
            .name("overship-sound".into())
            .spawn(move || {
                let _ = child.wait();
            });
    }
}

// ---------------------------------------------------------------------------
// Preview pictures for the cards (the helper's `--image` wants a file path
// the shell can read, so the in-memory JPEG goes to ~/.cache/overship/previews).

fn previews_dir() -> PathBuf {
    state::status_path()
        .parent()
        .map(|p| p.join("previews"))
        .unwrap_or_else(|| PathBuf::from("previews"))
}

/// Deletes preview files older than six hours; cheap enough to call from the
/// hub's housekeeping loop (it prunes at most once an hour).
pub fn prune_previews() {
    static LAST: OnceLock<Mutex<Option<Instant>>> = OnceLock::new();
    {
        let mut last = LAST.get_or_init(|| Mutex::new(None)).lock().unwrap();
        if last.is_some_and(|t| t.elapsed() < PRUNE_EVERY) {
            return;
        }
        *last = Some(Instant::now());
    }
    let Ok(entries) = std::fs::read_dir(previews_dir()) else { return };
    for e in entries.flatten() {
        let path = e.path();
        if path.extension().and_then(|s| s.to_str()) != Some("jpg") {
            continue;
        }
        let old = e
            .metadata()
            .ok()
            .and_then(|m| m.modified().ok())
            .and_then(|t| SystemTime::now().duration_since(t).ok())
            .is_some_and(|age| age > PREVIEW_MAX_AGE);
        if old {
            let _ = std::fs::remove_file(&path);
        }
    }
}

// ---------------------------------------------------------------------------
// Small text helpers.

/// Control characters in names would break the one-line card layout.
fn one_line(s: &str) -> String {
    s.chars().map(|c| if c.is_control() { ' ' } else { c }).collect::<String>().trim().to_string()
}

/// Shorten around the middle, keeping the extension/end visible.
fn shorten(s: &str, max: usize) -> String {
    let n = s.chars().count();
    if n <= max {
        return s.to_string();
    }
    let head = max / 2;
    let tail = max - head - 1;
    let mut out: String = s.chars().take(head).collect();
    out.push('…');
    out.extend(s.chars().skip(n - tail));
    out
}

fn fmt_size(n: u64) -> String {
    if n < 1024 {
        return format!("{n} B");
    }
    let units = ["KB", "MB", "GB", "TB"];
    let mut v = n as f64 / 1024.0;
    let mut i = 0;
    while v >= 1024.0 && i < units.len() - 1 {
        v /= 1024.0;
        i += 1;
    }
    if v < 10.0 {
        format!("{v:.1} {}", units[i])
    } else {
        format!("{v:.0} {}", units[i])
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::Path;

    fn strs(args: &[OsString]) -> Vec<String> {
        args.iter().map(|a| a.to_string_lossy().into_owned()).collect()
    }

    #[test]
    fn size_formatting() {
        assert_eq!(fmt_size(0), "0 B");
        assert_eq!(fmt_size(1023), "1023 B");
        assert_eq!(fmt_size(1024), "1.0 KB");
        assert_eq!(fmt_size(2_500_000), "2.4 MB");
        assert_eq!(fmt_size(15 * 1024 * 1024), "15 MB");
        assert_eq!(fmt_size(3 * 1024 * 1024 * 1024), "3.0 GB");
    }

    #[test]
    fn offer_argv_carries_actions_and_preview() {
        let args = strs(&offer_args(
            53317,
            "/usr/bin/curl",
            "abcdef0123456789",
            "Pixel 8",
            "photo.jpg",
            2_500_000,
            Some(Path::new("/home/u/.cache/overship/previews/abcdef0123456789.jpg")),
        ));
        assert_eq!(
            args,
            vec![
                "--app-name", "Overship", "-g", GLYPH_OFFER, "-u", "normal", "-t", "30000",
                "--image", "/home/u/.cache/overship/previews/abcdef0123456789.jpg",
                "Incoming file from Pixel 8", "photo.jpg · 2.4 MB",
                "--action", "Accept", "/usr/bin/curl", "-s", "-X", "POST",
                "http://127.0.0.1:53317/api/offers/abcdef0123456789/accept",
                "--action", "Decline", "/usr/bin/curl", "-s", "-X", "POST",
                "http://127.0.0.1:53317/api/offers/abcdef0123456789/decline",
            ]
        );
    }

    #[test]
    fn offer_without_preview_has_no_image_flag() {
        let args = strs(&offer_args(53317, "/usr/bin/curl", "abcdef0123456789", "Phone", "a.pdf", 10, None));
        assert!(!args.iter().any(|a| a == "--image"));
        assert!(args.contains(&"a.pdf · 10 B".to_string()));
    }

    #[test]
    fn notif_id_parsing() {
        assert_eq!(parse_notif_id("19\n"), Some("19".into()));
        assert_eq!(parse_notif_id(""), None);
        assert_eq!(parse_notif_id("not a number"), None);
        assert_eq!(parse_notif_id("1 2"), None);
    }

    #[test]
    fn text_helpers() {
        assert_eq!(one_line(" a\nb\tc "), "a b c");
        assert_eq!(shorten("short.txt", 20), "short.txt");
        let long = "x".repeat(200) + ".jpg";
        let s = shorten(&long, 40);
        assert_eq!(s.chars().count(), 40);
        assert!(s.contains('…') && s.ends_with(".jpg"));
    }
}
