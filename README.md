# Overship

Fast, LAN-only file sharing between your Arch laptop and your Android phone — no cloud, no account, no internet. The laptop runs a small Rust daemon (`overshipd`); an Omarchy bar widget shows it live, phones can use the built-in browser page served by the daemon **or** the native Android app (`dist/Overship.apk`, source in `android/`), and other laptops join over mDNS.

## What works today (v0.6)

Every device on the network has a **name/ID**; the sender picks **who** to send to, and the receiver must **Accept or Decline** before any bytes are delivered. Since v0.6 it works like this for **every** sender (browser page, Android app, bar widget):

1. **Offer first** — the sender sends only a request: file name, size and, for pictures, a tiny preview. Nothing else leaves the device.
2. **Accept or Decline** — the receiver sees the request (with the preview) and decides. A **Decline transfers nothing**; the sender never uploads the file.
3. **Only after Accept** the sender uploads the file (`POST /api/offers/<id>/content`), with live progress on both sides.

Previews are **never the file**: the sender makes a small JPEG on its own device (at most 360 px on the long side, quality ~60, usually 2–30 KB) and that is all the receiver gets before Accept. Pictures show a preview of what is being sent in the sender's upload queue and sent list, as soon as they are picked; the receiver sees the low-resolution preview on the incoming card / pop-up.

- **Devices**
  - Each laptop daemon = `laptop:<device name>` (found over mDNS, so "Bob's laptop" shows up as `Bob`). This laptop is `self`.
  - Each open browser page registers with the hub and gets an ID `web-<hex>`; the display name is editable in the page and kept in `localStorage`.
  - Reopening the page or app reuses the same ID, so a phone that closed its screen and came back shows up **once** in the device list. (Before v0.4 the daemon rejected the longer `web-<16 hex>` IDs pages actually send and handed out a fresh one on every rejoin — that was the duplicate-phone bug. The daemon now accepts them, and the Android app also adopts whatever ID the hub returns when it re-joins.)
- **Native Android app** (`dist/Overship.apk`, v0.6.0, Android 10+, ~89 KB, see [`android/README.md`](android/README.md))
  - **Connects by itself.** Finds laptops two ways — mDNS (`_overship._tcp.`) **and** a UDP broadcast probe on port 53317 (for phones/APs where multicast is filtered) — and joins the laptop automatically: the one it used last time if it answers, otherwise the only/first laptop found. Early builds asked you to pick a "hub/network" first; now there is nothing to tap. A spinner card says "Looking for your laptop…" until it is connected; a manual chooser (and **Enter IP address**) only opens when you ask for it via **Choose manually**.
  - **One tap to send.** Tap a device chip and the attach sheet opens straight away (no select-then-tap); the sheet has its own Cancel. When only one device is on the network it is selected for you.
  - **Modern attach bottom sheet** — a rounded sheet sliding up from the bottom with a drag handle, title "Send to <name>" and round soft-tinted buttons: **🖼 Photos & videos** (in-app gallery grid with numbered multi-select), **📷 Camera** (opens the camera app, sends the shot), **🎥 Video** (opens the camcorder, sends the clip), **🎵 Audio** and **📄 Files** (system document picker; any document). "Photos & videos" asks for gallery permissions (photos + videos on Android 13+, storage on 12 and older) the first time it is opened, not at launch.
  - **Camera fixed (v0.6)** — the camera/camcorder app now writes into a private file in Overship's cache, shared through the app's own non-exported `CaptureProvider` (`content://dev.overship.app.capture/<name>`) and granted to the camera app for that one shot (ClipData + `grantUriPermission`). No camera or storage permission, nothing left in your gallery; the cache file is deleted once its offer is settled. (The v0.5 code threw every photo away before sending it: it reset the capture marker and then compared against the reset value, so the "did it match?" check always failed — and it relied on a MediaStore write that camera apps on recent Android often refuse.) If a camera app ignores the output file and returns only a tiny bitmap, that bitmap is kept instead of losing the shot. **Not yet tried on a real phone** (none available here).
  - **Offer first, then upload (v0.6)** — picking files only creates requests: each queued item shows the file name, size and (for pictures) its tiny preview, "Preparing…" → "Request sent — waiting for <device> to accept". Nothing but the request is sent. When the device accepts, the item changes to "Sending to <device> — 42% · 3.1 MB of 8.0 MB" and the bytes go; declined or expired items say "declined — nothing was sent" / "no answer from … — nothing was sent" and no bytes were ever uploaded. Failed requests stay as red cards; tap to dismiss.
  - **Previews (v0.6)** — a thumbnail of every picture is shown in the queue and kept in the Sent list; incoming pictures show a low-resolution preview in the pop-up sheet and on the Incoming card (fetched as a tiny JPEG from the hub, never the file).
  - **Accept waits for the sender** — after Accept the app polls the offer until the sender's upload has arrived, then downloads into `Download/<file>` (so accepting from a notification works the same way).
  - Light and dark theme: follows the Android system by default; the pill next to the title cycles **Auto → Dark → Light** without dropping the connection.
  - **Incoming files pop up in the app**: as soon as an offer arrives a bottom sheet shows the file name, sender, size, "Saved to Downloads/<file>" and — for pictures — a low-resolution preview, with **Decline** and **Accept**; pending offers also stay listed as cards with the same buttons, preview and a live progress bar while downloading.
  - **Saved straight to the phone's Downloads folder** (`Download/<file>`, visible in Files → Downloads), not a sub-folder (v0.4 and earlier used `Download/Overship`).
  - **Receives in the background.** A quiet foreground service keeps the phone online for the laptop when the app is closed or the screen is off. An incoming file then raises a high-priority notification with **Accept** / **Decline** buttons (and a progress / "Saved to Downloads/…" notification when accepted). The switch is **Receive in the background** in the app's identity card (on by default); Android 13+ asks once for notification permission. After a phone restart the service starts again on boot if the switch is on.
  - Same flow as the browser page otherwise: offer-first queue with previews and progress, sent list with live state, rename, theme.
- **Offers (offer → prompt → accept → upload)**
  - Sender creates an offer with `POST /api/offers` — JSON only: `{to_id, file, size, from_id, from_name, preview?}`, where `preview` is a base64 tiny JPEG (under 200 KB; for the laptop itself a local `path` may be given instead of `size`, and the daemon makes the preview with ImageMagick). No file bytes are sent.
  - Target is `self` (the laptop itself) → the laptop's bar shows `󰒊 N`; the popup shows the request with its preview and **Accept** / **Decline**. Accept saves a copy of the file into the download folder set in the widget (default `~/Downloads/Overship/`, changeable — see below); the original stays where it is.
  - Target is a browser client or the Android app → the page/app shows an incoming card with the preview and **Accept** / **Decline**. On Accept the sender uploads the bytes (`POST /api/offers/<id>/content`, raw body, size must equal the offer's size, `X-Overship-From-Id`); the receiver's pending `GET /api/offers/<id>/content` then returns them.
  - Target is another laptop → the hub relays the offer (including the preview) to that laptop's daemon (`POST /api/remote-offers`); that daemon's widget prompts; on accept the hub fetches the bytes from this hub and delivers them.
  - **Decline deletes nothing and transfers nothing** (there is nothing held: no bytes were ever sent). Pending offers expire after 180 s (a browser tab that stops polling for 12 s is dropped and its pending offers expire); an offer accepted but not uploaded for 180 s becomes `failed`; finished offers are cleaned up 10 min after they end.
  - Senders see live state in the page/app and via `GET /api/offers/<id>`: `state` (`pending`/`accepted`/`declined`/`expired`/`failed`), `uploaded`, `delivered`, `preview`, `to_name`, `from_id`.
- `overshipd` (Rust, ~2.8 MB binary) listens on **53317/tcp**; also accepts the legacy raw binary protocol and the `overship send` CLI (direct raw TCP, no accept prompt).
- Safety: unsafe filenames (path traversal, control characters) are rejected; duplicates become `name (1).ext`; bytes are only served after accept (409 before).
- Omarchy bar widget (`xebeck.overship`):
  - Bar: `󰓡` idle · `󰒊 N` incoming request(s) (urgent colour) · `󰇚 NN%` while receiving · highlighted while a file is dragged over it.
  - **Drop files on the bar icon** (drag from your file manager, one or several) → the popup opens with "N file(s) dropped — send to:" and the list of nearby devices → click a device and each file is offered as a request (JSON `{to_id, file, from_id, from_name, path}`; the daemon stats the file and makes a preview for pictures — nothing is copied or uploaded yet). The popup shows "Sending 1 of N to …" and then "Sent to … — waiting for them to accept". Sending uses `curl` with an argv list (no shell), so any filename is safe; verified end-to-end against the live daemon (single and queued files, names with spaces/`&`/`'`).
  - **Click a device under "Send to" to pick and send files right from the popup** — no browser needed. It opens Omarchy's file chooser (`omarchy file select --multiple`, the desktop portal), sends everything you picked to that device as one queued batch, and reopens the popup to show "Sending 1 of N to …" → "Sent to … — waiting for them to accept" (or why it failed; the chooser window takes focus while it is open, which is why the popup closes and comes back).
  - **Last received is clickable**: click the card to open the folder containing that file (in your file manager), with the latest file's name, sender, size and time. **Downloads save to** shows where accepted files go (with `~` for your home folder) and has a pencil: click it, pick a folder in Omarchy's directory chooser, and every later accepted file lands there. The choice is saved once (`~/.config/overship/settings.json`) and is changed only from that pencil — it never pops up on its own. (Reset by choosing the default folder or `POST /api/settings {"recv_dir": ""}`.)
  - Popup: incoming request cards (file, sender, size, a preview image for pictures, Accept/Decline), live progress, last received + downloads folder, **Send to** list of nearby devices, phone address + Copy link, **Web page** (opens the local page in the browser with that target preselected), Open folder.
  - Idle widget runs no timers or processes (it watches `~/.cache/overship/status.json`).
- Runs as a systemd user service (`overshipd.service`), started at login, restarted on failure.

## Not done yet (roadmap)

| Milestone | Status |
|---|---|
| Laptop daemon + mDNS discovery | done |
| Device IDs + target picker + accept/decline offers | done |
| Browser (phone) page as a full client | done |
| Omarchy bar widget with requests + device list | done |
| Native Android app (`dist/Overship.apk`: mDNS + broadcast discovery, dark mode, send/receive with Accept/Decline) | built + client protocol-tested; not yet launched on a physical phone (no device here) |
| Android attach bottom sheet (photos & videos, camera, video, audio, files) + in-app gallery | built (v0.5.0); not yet run on a phone |
| Android auto-connect, one-tap send, in-app Accept/Decline pop-up, save to Downloads, background service + notifications, start on boot | built (v0.5.0); not yet run on a phone (no device or emulator here) |
| Offer-first transfer everywhere (offer metadata + preview → Accept → bytes uploaded only then; Decline transfers nothing) | done (daemon, browser page and widget verified end-to-end with the browser test + 32-step phone-protocol run against a live daemon; Android code built and protocol-tested, not run on a phone) |
| Previews: sender's own thumbnails in the queue + sent list, tiny preview for the receiver before Accept (browser, widget, Android) | done (browser + widget verified live: 360-px JPEG, ~2–7 KB; phone protocol verified; Android UI not yet seen on a phone) |
| Android camera fix (private cache file via `CaptureProvider`, granted per shot; no MediaStore, no storage permission) | built (v0.6.0); needs a run on the phone to confirm with the phone's camera app |
| Widget: click Last received → opens the folder; pencil to pick the laptop's download folder (`POST /api/settings`, loopback only) | done and verified live on this laptop |
| Drag files onto the bar icon → device picker → send | done (handler + send pipeline verified in the live bar; a physical mouse drag was not simulated here) |
| Pick files in the widget popup → send from the popup (`omarchy file select`) → **Web page** button for the browser | done (pick→send verified end-to-end with a stand-in chooser; the real chooser window opens and cancels cleanly, an interactive click-through was not automated) |
| Same device re-opening doesn't duplicate in the device list | done (daemon accepts `web-<hex>` IDs of 8–32 chars; verified join-twice returns the same ID) |
| Android share-sheet target ("Share → Overship") | planned |
| `overship send` CLI using the offer flow (now: raw TCP, no prompt) | planned |
| Pairing / PIN or QR trust (today anyone on the LAN can join/accept/decline) | planned |
| Cancel + resume for interrupted large files | planned |
| Arch package (PKGBUILD), plugin published for sharing | planned |

## Install / reinstall

```bash
./overshipd/install.sh
```

Builds the release binaries, installs `overshipd` and `overship` to `~/.local/bin`, installs and enables the systemd user unit, copies `plugin/` to `~/.config/omarchy/plugins/xebeck.overship`.

On the bar (already done on this machine):

```bash
omarchy bar put xebeck.overship --section right
omarchy plugin validate ~/.config/omarchy/plugins/xebeck.overship
```

After changing `BarWidget.qml`, run `omarchy restart shell` — a hot-reloaded widget instance can miss later status-file changes until the shell restarts.

## Use it

1. Phone and laptop on the **same Wi-Fi**.
2. On the phone, open the address shown in the bar popup (`http://<laptop-ip>:53317`, e.g. `http://192.168.1.100:53317`). Give yourself a name (Rename) so others can recognise you.
3. On the laptop popup, under **Send to**, click the device you want to send to → the desktop file chooser opens → pick one or several files → they go out straight from the popup. (**Web page** opens the browser page with that target selected instead. Or in the phone page/app, pick the target chip for the laptop/other device. Or **drag files from your file manager onto the Overship icon in the bar** and pick the device in the popup that opens.)
4. The receiver sees the request — file name, size, sender and, for pictures, a small preview: on the laptop accept/decline in the bar popup; on the phone accept (the sender then uploads the file and the browser/app saves it) or decline (nothing is transferred) in the page/app. The sender's queue shows "waiting for … to accept", then the upload progress, then "delivered".
5. Accepted laptop files land in the folder shown under **Downloads save to** in the popup (default `~/Downloads/Overship/`) — click the pencil to change it, click **Last received** to open the folder with the newest file, or **Open folder** for the current download folder.

### Using the Android app instead of the browser

Build (or take) `dist/Overship.apk`, send it to the phone (Overship itself can deliver it — send the APK to the phone and tap Accept, or copy it over USB), open it from Downloads and allow installs from that app when Android asks. Launch **Overship**: it looks for the laptop on the same Wi-Fi and connects by itself within a second or two (if nothing is found after a while, **Enter IP address** or **Choose manually** is there). Tap the laptop chip once — the attach sheet opens immediately with **Photos & videos**, **Camera**, **Video**, **Audio** and **Files**. Picked files are offered first: the queue shows each one (pictures with a thumbnail) as "waiting for <device> to accept", and the bytes are uploaded only once that device accepts. When the laptop sends you something, a bottom sheet pops up with the file, a low-resolution preview for pictures, and **Accept** / **Decline**; after Accept the app waits for the upload and the file lands in your **Downloads** folder. Keep the **Receive in the background** switch on and Overship stays online when closed: incoming files raise a notification with Accept / Decline. The APK is signed with the same key as earlier builds, so it installs straight over v0.4.

Rebuild after changing `android/` sources:

```bash
export JAVA_HOME=$HOME/.local/opt/jdk-17 ANDROID_HOME=$HOME/Android/Sdk
cd android && ./build-apk.sh
```

Keep `android/keystore/overship.keystore` — updates must be signed with the same key.

Service control:

```bash
systemctl --user status overshipd
journalctl --user -u overshipd -f
```

## Troubleshooting

- **Popup says "Daemon not running"** → click **Start daemon**, or `systemctl --user start overshipd`; check `journalctl --user -u overshipd`.
- **Phone can't open the page** → both devices must be on the same subnet (guest Wi-Fi / AP isolation blocks LAN traffic). If a firewall is active, allow TCP `53317` (e.g. `sudo ufw allow 53317/tcp` or `sudo firewall-cmd --add-port=53317/tcp`).
- **Port already in use** → another `overshipd` is running: `pkill -x overshipd` then restart the service.
- **A second daemon for testing** → env overrides: `OVERSHIP_PORT`, `OVERSHIP_NAME`, `OVERSHIP_STATUS_FILE`, `OVERSHIP_SETTINGS_FILE`, `OVERSHIP_RECV_DIR` (the offer inbox is `<status dir>/inbox`, so instances stay isolated; `OVERSHIP_RECV_DIR` locks the download folder). Never `pkill -f "OVERSHIP_NAME=…"` — it matches your own shell.
- **Phone not shown on the laptop** → open the app once (it auto-connects and joins); the app's **Receive in the background** service only keeps an existing connection alive, so open the app once after installing (it remembers the laptop from then on).
- **Changing the phone's download folder** → there is no setting: accepted files always go to the phone's own Downloads folder. The laptop's download folder is the pencil in the widget popup.
- **Device name** → defaults to `/etc/hostname`; override with `OVERSHIP_NAME="My Laptop"` in the service.

## How it works

```
phone browser / Android app ──HTTP──┐
laptop page                 ──HTTP──┼──▶ hub (overshipd :53317) ──accept──▶ recv_dir (default ~/Downloads/Overship/)  (target self)
other laptop  ──mDNS──┘        │  inbox/<offer>.part
                               ├──▶ browser target: /api/state + /api/offers/<id>/content
                               ├──▶ laptop target: POST /api/remote-offers → peer daemon pulls content
                               └──▶ ~/.cache/overship/status.json ──▶ Omarchy bar widget (file watch)
```

One port, **53317/tcp**, carries two protocols. The first 8 bytes decide: `OVERSHIP` means the binary protocol; anything else is parsed as HTTP/1.1.

**Binary protocol v1** (one file per connection, no accept prompt):

| Field | Type |
|---|---|
| magic `OVERSHIP` | 8 bytes |
| version = 1 | u8 |
| filename length + UTF-8 basename | u16 BE + bytes |
| file size | u64 BE |
| sender name length + UTF-8 | u16 BE + bytes |
| file bytes | raw stream |
| SHA-256 of content | 32 bytes |
| reply: `0x01` OK / `0x00` checksum mismatch | 1 byte |

**HTTP routes** (same port):

| Method + path | Purpose |
|---|---|
| `GET /` | Browser client page (`?to=<device id>` preselects a target) |
| `GET /api/status` | Daemon snapshot (device, addrs, port, peers, devices, incoming, transfer, last_*) |
| `GET /api/devices` | Devices on this hub |
| `POST /api/join` | `{name, id?}` → `{id, name}`; registers/refreshes a browser client |
| `GET /api/state?id=<client>` | Devices (excluding self), incoming requests, sent offers; 410 `{rejoin:true}` if timed out |
| `POST /api/offers` | Create an offer — JSON only: `{to_id, file, size, from_id, from_name, preview?}` → `{ok, id, to_name, size, uploaded}`. `preview` is base64 of a tiny JPEG (< 200 KB, must start `FF D8 FF`). From the laptop itself only: `path` instead of `size` names a local file (the daemon stats it, makes a preview for pictures with `magick`, and the offer is `uploaded: true`). No file bytes are accepted here. |
| `GET /api/offers/<id>` | Offer status: `{id, state, to_name, to_id, file, size, uploaded, delivered, from_id, preview}`; `state` is `pending`/`accepted`/`declined`/`expired`/`failed` |
| `POST /api/offers/<id>/content` | Sender uploads the file **after Accept**: raw body, `Content-Length` must equal the offer's `size`, `X-Overship-From-Id` must match the offer's sender → `{ok, id, delivered}` (409 while pending/declined/…; 400 wrong size) |
| `GET /api/offers/<id>/preview` | The tiny JPEG preview of an offer or relayed offer (`image/jpeg`, 404 if none) |
| `POST /api/offers/<id>/accept` | Receiver accepts (self → saved to the current `recv_dir`; remote target → pulls from hub) |
| `GET /api/settings` | `{recv_dir, default_recv_dir, locked}` — the laptop's download folder |
| `POST /api/settings` | `{recv_dir}` from the laptop itself (loopback only; other machines get 403) → validates/creates the folder, saves it to `~/.config/overship/settings.json`, returns `{ok, recv_dir, display}`; `""` or `{}` resets to the default |
| `POST /api/offers/<id>/decline` | Receiver declines (held bytes deleted) |
| `GET /api/offers/<id>/content` | File bytes — only when accepted (409 otherwise). Waits up to 60 s while the offer is accepted but the sender has not uploaded yet; a recipient waiting on a remote hub retries for up to 180 s. |
| UDP 53317 `OVERSHIP_DISCOVER_V1` | Broadcast probe → JSON identity (discovery fallback, see mDNS section) |
| `POST /api/remote-offers` | Internal: peer daemon relays an offer (JSON `{id, hub, from_id, from_name, file, size, preview?}`) |

**Status file** (`~/.cache/overship/status.json`, watched by the widget): `{device, status: "idle"|"receiving", addrs, port, peers, devices: [{id, name, kind, addr}], incoming: [{id, from, file, size, at, preview}], transfer: {file, done, total, percent, from} | null, last_file, last_from, last_size, last_at, last_path, recv_dir}`. `incoming[].preview` is the URL of the tiny JPEG preview for pictures (absent otherwise); the browser/Android `/api/state` only carries `preview: true|false`. Override the path with `OVERSHIP_STATUS_FILE`.

### mDNS discovery

The daemon registers `_overship._tcp.local` (with `.enable_addr_auto()`) → `<hostname>.local:53317` with TXT `name=<device>`. Verify from any machine on the LAN:

```bash
avahi-browse -rt _overship._tcp
```

Peers found this way become `laptop:<name>` targets, and offers to them are relayed to their daemon.

**UDP broadcast fallback** (same port number, 53317/udp): many phones and guest-Wi-Fi APs drop multicast, which breaks mDNS for the Android app. So `overshipd` also listens on UDP and answers any datagram starting with `OVERSHIP_DISCOVER_V1` with `{"overship":1,"name":<device>,"port":<port>,"addrs":[...]}`. The Android app broadcasts that probe to `255.255.255.255` and every interface's subnet broadcast address while it is disconnected or the manual chooser is open, and merges replies with mDNS results (deduplicated by host:port, stale broadcast entries pruned after ~12 s). Test it by hand:

```bash
python3 -c 'import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.setsockopt(socket.SOL_SOCKET,socket.SO_BROADCAST,1); s.settimeout(2); s.sendto(b"OVERSHIP_DISCOVER_V1",("255.255.255.255",53317)); print(s.recvfrom(2048)[0].decode())'
# → {"addrs":["192.168.1.100"],"name":"<device>","overship":1,"port":53317}
```

## Project layout

```
overshipd/            Rust daemon + CLI (Cargo workspace)
  src/main.rs         TCP listener, protocol sniffing, mDNS, env overrides, cleanup task
  src/hub.rs          Device registry, offers, relay to peer daemons, accept/decline, TTL cleanup, publish()
  src/http.rs         HTTP routes, offer upload/streaming, percent coding
  src/httpc.rs        Minimal HTTP client used for hub↔peer relay
  src/web.rs          Browser client page (embedded HTML/CSS/JS): join, target chips, canvas previews, offer-first queue, upload XHR after Accept, accept/decline with previews, sent list
  src/incoming.rs     Shared receive path (temp file, SHA-256, atomic rename, status updates)
  src/protocol.rs     Wire constants, filename safety, unique names (+ unit tests)
  src/state.rs        Shared state → status.json (incl. last_path, recv_dir)
  src/settings.rs     Download-folder setting (~/.config/overship/settings.json), path validation (+ unit tests)
  src/send.rs         `overship send` CLI (legacy raw TCP)
  systemd/overshipd.service
  install.sh
plugin/               Omarchy bar widget source (copied to ~/.config/omarchy/plugins/xebeck.overship)
  manifest.json, plugin.json, BarWidget.qml, i18n/en.json
android/              Native Android app (plain Java, no Gradle; see android/README.md)
  app/src/main/       AndroidManifest.xml, res/ (theme, launcher icon), java/dev/overship/app/*.java
                      (MainActivity, GalleryActivity, HubClient, Ui, FlowLayout, Saver, ReceiveService, BootReceiver, CaptureProvider)
  build-apk.sh        aapt2 → javac → d8 → zipalign → apksigner
  keystore/           signing key for sideloaded builds
dist/Overship.apk     Signed APK ready to install on a phone
artifacts/            Screenshots: bar widget (incoming request, receiving, drop-to-send picker, pick-to-send result), browser phone page (not the APK's UI — not captured yet)
```

## Security notes

- No pairing yet: anyone who can reach port 53317 on your LAN can join as a browser device, send offers, and accept or decline offers addressed to them. Bytes are never written into `~/Downloads` unless accepted there, and filenames are sanitised, but don't expose the port to the internet. Pairing is planned.
- A `path` offer (local file on the laptop, no upload) is only accepted from loopback; remote machines must upload the bytes themselves and are refused if they name a path. Accepting a `path` offer addressed to the laptop copies the source file and never moves or deletes it.
- Previews are small JPEGs (≤ 360 px, under 200 KB, checked for JPEG magic); nothing else about a picture is visible to the receiver before Accept.
- The page has no remote resources; the daemon binds `0.0.0.0:53317` on all interfaces (intended for LAN use only).
- The legacy binary protocol and `overship send` still deliver directly without an accept prompt; the offer flow is the default in the browser page and the widget.
