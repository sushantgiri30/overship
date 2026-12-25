# Overship for Android

A native Android app for Overship — the same flow as the browser page served by the laptop, but as an installable APK:

- **Auto-connect.** Finds laptops running `overshipd` on the same Wi-Fi two independent ways and joins one by itself — no "pick a hub/network" tap:
  - **mDNS** (`_overship._tcp.`) through Android's NSD service, and
  - **UDP broadcast** on port 53317: while disconnected (or while the manual chooser is open) the app shouts `OVERSHIP_DISCOVER_V1` at `255.255.255.255` and every interface's subnet broadcast address; every daemon on the LAN answers with its name and port. Hits found this way are tagged "broadcast". This path works on networks that filter multicast, where mDNS silently fails.
  - The laptop used last time (`hub_host`/`hub_port` in prefs) is tried first; when it is not on this Wi-Fi the app takes the laptop that answers (the only one immediately, or the first after 1.5 s when several answer). While it is still looking, the top card shows a spinner — "Looking for your laptop…" — with **Enter IP address** and **Choose manually** (the old list) as ways out. A failed automatic attempt does not drop you into the chooser; it keeps looking and retries the saved address every few seconds.
- **Light and dark theme.** Follows the Android system by default (including the dialog boxes). The pill beside the title cycles **Auto → Dark → Light**; switching rebuilds the screen in place, so the hub connection and running transfers are kept.
- Your phone gets its own device ID and an editable name (defaults to the phone model). It re-joins with the same ID after the app was in the background (and also adopts whatever ID the hub hands back), so the laptop lists it once instead of piling up "Phone" entries every time the screen turns off and on.
- **One tap to send.** Tap a device chip under **Send to** and the attach sheet opens at once for that device (no select-then-tap; the sheet has Cancel). With exactly one device on the network it is selected for you. The hint under the chips reads "Tap a device — then pick what to send."
- **Attach bottom sheet (v0.5).** A modern sheet that slides up from the bottom: rounded top corners, a drag handle, "Send to <name>" title and subtitle, a 3-column grid of round soft-tinted icon buttons and an outlined Cancel:
  - **🖼 Photos & videos** — opens the in-app gallery (`GalleryActivity`): a 3-column grid of the newest photos and videos on the phone (up to 400 photos + 200 videos, newest first), square thumbnails, a ▶ badge and duration on videos. Tap tiles to select them; a numbered badge shows the order and the bottom button reads **Send N → device**. Thumbnails load off the main thread through `ContentResolver.loadThumbnail` with a small memory cache.
  - **📷 Camera** — opens the phone's camera app (`ACTION_IMAGE_CAPTURE`). The shot is written into a private file in Overship's cache, handed to the camera app as `content://dev.overship.app.capture/IMG_<date>.jpg` through the app's own non-exported `CaptureProvider`, and queued (offered first) as soon as you confirm it. No camera or storage permission, nothing lands in your gallery.
  - **🎥 Video** — opens the camcorder (`ACTION_VIDEO_CAPTURE`), same private-cache destination (`VID_<date>.mp4`), then offers the clip. If the camera app ignores the output file and only returns a small bitmap in the result, that bitmap is saved as the photo instead of losing the shot. Cancelling deletes the empty cache file.
  - **🎵 Audio** — the system document picker filtered to `audio/*`.
  - **📄 Files** — the system document picker for any document (`*/*`, multiple allowed).
  Everything picked goes into the same upload queue. Cache files from a capture are deleted once their offer is settled (delivered, declined, expired); leftovers from an interrupted capture are pruned after an hour.

**Why the camera was broken in v0.5, and what changed (v0.6).** Two things were wrong. First, `onActivityResult` reset `pendingCaptureKind` to 0 *before* checking it against the kind of capture it expected, so the "did it match?" test always failed and every photo was deleted before it could be queued. Second, the output went through a MediaStore entry the app inserted — camera apps on recent Android often ignore `EXTRA_OUTPUT` unless the `content://` Uri is granted explicitly via `ClipData` + `grantUriPermission`, and some refuse a not-yet-written MediaStore row outright. Now the output is a plain file in `getCacheDir()/capture/` served by `CaptureProvider` (`exported=false`, `grantUriPermissions=true`), the Uri is put in the intent's `ClipData` and explicitly granted (read + write) to every app that answers the capture intent, and the camera's result is checked after the reset-then-compare bug is gone. **This has not been run on a real phone yet** (none or emulator available on this machine) — try **Camera** and **Video** from the attach sheet first if anything looks off.

- **Offer first, then upload (v0.6).** Picking files no longer uploads anything. Each queued item goes `Queued…` → `Preparing…` → `Request sent — waiting for <device> to accept`. Only metadata is sent (`POST /api/offers`, JSON: recipient, name, size, sender id/name and, for pictures, a tiny base64 JPEG preview). All files in a batch are offered one after another straight away, so the recipient sees every request at once. When a poll shows the offer `accepted` and not yet `uploaded`, the bytes are uploaded (`POST /api/offers/<id>/content`, raw body, `Content-Length` = size, `X-Overship-From-Id`), with the bar and "Sending to <device> — 42% · 3.1 MB of 8.0 MB". Delivered items hand over to the Sent list ("accepted by <device> — delivered"); declined/expired/failed ones show "… — nothing was sent" and never upload a byte. Failed requests (offer could not be created, or the upload failed) stay as red cards; tap to dismiss. If the hub no longer lists an offer (laptop restarted, or it expired), the app checks `GET /api/offers/<id>` once and marks it "the request expired — nothing was sent".
- **Previews (v0.6).** For pictures the app makes its own thumbnail before offering (`ImageDecoder` → max 360 px on the long side → drawn on black → JPEG quality 60, dropped to 40 if over 180 KB, skipped if still ≥ 200 KB; EXIF rotation is applied by `ImageDecoder`). The bitmap is shown in the queue card and kept in the Sent list; the base64 JPEG travels with the offer. Incoming pictures show a low-resolution preview: the pop-up sheet and the Incoming card fetch `GET /api/offers/<id>/preview` (a few KB) when `/api/state` says `preview: true`, cache the bitmap in memory, and show it; the sheet's text changes to "wants to send you this picture". Non-pictures have no preview and no preview request is made.
- **Incoming-file pop-up (v0.5).** When an offer arrives while the app is on screen, a bottom sheet in the same style pops up: 📥 icon, "INCOMING FILE", the file name, "from <sender> · <size> wants to send you this file", a chip reading "Saved to Downloads/<file>", and **Decline** (outlined) / **Accept** (accent). Offers queue up one after another. Dismissing the sheet (back / tap outside) leaves the offer as a card in the **Incoming** list with the same Accept / Decline buttons, so nothing is decided by accident.
- **Accepted files go to the phone's Downloads folder.** Accept (from the pop-up, a card, or a notification) first answers the offer, then waits for the sender's upload (`Saver.waitForUpload` polls `GET /api/offers/<id>` every 300 ms until `uploaded` is true, or the hub says the offer failed/expired — it gives up about 3 minutes after Accept), then downloads into `Download/<file>` via MediaStore — the normal Files → Downloads location, not a sub-folder. A progress bar tracks the download in the card; a toast and a "Saved to Downloads/<file>" notification confirm it. An answered card disappears immediately and never flickers back while an older status poll is still in flight; the progress card stays until the download finishes.
- **Background receiving (v0.5, notifications reworked in v0.7).** `ReceiveService` is a foreground service (`dataSync`, `START_STICKY`) with a quiet persistent notification ("Overship is ready to receive — Connected to <laptop> / Looking for your laptop…") and a **Turn off** action. While the app is on screen the service stands by and the app shows its own pop-up; when the app goes to the background the service takes over polling the laptop. The service can be switched off with **Receive in the background** in the app's identity card (pref `background`, on by default) or the notification's **Turn off**; `BootReceiver` starts it again after a phone restart when the switch is on. On Android 13+ the app asks once for notification permission.
- **Notifications when someone sends you a file (v0.7).** Three channels, each with one job:
  - **Incoming files** (`overship_offers`, high importance, default notification sound + vibration). For each pending offer the service posts "Incoming file: <name>" / "from <sender> · <size> — accept to save it to Downloads?" with **Accept** / **Decline** actions (and "Accept saves it to Downloads/<name>" in the expanded text). It is **not auto-cancel** anymore: tapping the body opens the app's own Accept / Decline sheet, and the prompt stays in the shade as a reminder until it is answered (from the notification, or in the app — `MainActivity` then calls `ReceiveService.dismissOffer`), or until the offer is declined elsewhere, expires (180 s on the laptop) or disappears from `/api/state` (`handleIncoming` cancels prompts for offers that are no longer pending). Answering from the shade marks the offer as answered before the HTTP call goes out, so a status poll landing mid-answer cannot re-post the prompt.
  - **Picture offers get their preview in the card.** The prompt is posted at once with text only (so the ring is not delayed); when `/api/state` says `preview: true`, a short-lived `overship-preview` thread fetches `GET /api/offers/<id>/preview` (a few KB, never the file), decodes it and re-posts the *same* notification id with `BigPictureStyle` and `setOnlyAlertOnce(true)` — the picture replaces the text without a second sound or vibration. If the offer was answered or vanished while the picture was loading, the re-post is skipped (`offerNotif.get(id)` no longer matches).
  - **Download progress** (`overship_progress`, low importance, no sound, no vibration, no badge). While a file accepted from the shade downloads, a progress bar ("Saving <name>" — `NOTIF_PROGRESS`, 41003) updates on this quiet channel. `Notification.Builder.setSilent` is a compat-library method and does not exist in the framework, so the quietness comes from the channel itself.
  - **Received files** (`overship_done`, default importance). When the download ends, `postResult` cancels the progress notification and posts the one that rings: "Saved to Downloads/<name>" (or "Couldn't receive the file" / "Couldn't receive <name> — not saved — …" on failure), auto-cancel, taps open the app.
- Sent list shows each offer's live state (`request sent — waiting for <device> to accept`, `<device> accepted — sending the file…`, `accepted by <device> — delivered`, `<device> declined — nothing was sent`, `no answer from <device> — nothing was sent`, `could not send to <device>`) and the picture's thumbnail.

The app speaks the same HTTP API as the browser page (`/api/status`, `/api/join`, `/api/state`, `POST /api/offers` as JSON, `GET /api/offers/<id>`, `/api/offers/<id>/preview`, `/api/offers/<id>/accept|decline`, `POST /api/offers/<id>/content` after Accept, `GET /api/offers/<id>/content` to download). v0.6 changed `HubClient`: the old streaming `offer(...)` is gone, replaced by `createOffer(JSONObject)`, `uploadContent(offerId, fromId, size, InputStream, Progress)`, `offerInfo(offerId)` (typed status incl. `uploaded`/`delivered`) and `preview(offerId)` (JPEG bytes); `Incoming.hasPreview` and `Sent.uploaded` are parsed from `/api/state`.

**Why the phone used to appear several times:** the hub only accepted `web-<8 hex>` client IDs, but pages and the app send `web-<16 hex>` IDs. Every rejoin was therefore treated as a new client and got a new ID, so each close/reopen added another "phone" to the list until the old ones timed out. The daemon now accepts `web-` IDs of 8–32 hex characters (`overshipd/src/hub.rs`, `valid_client_id`), so rejoining reuses the same device entry. Rebuild/reinstall the daemon or just restart the service to pick the fix up; the app side adopts the returned ID too.

## Install on the phone

`dist/Overship.apk` is the signed build (v0.7.0, versionCode 7, Android 10 / API 29 or newer). It is signed with the same key as the earlier builds, so it installs straight over v0.4/v0.5/v0.6.

1. Get the APK onto the phone — easiest is to send it with Overship itself: open the browser page on the laptop (or use the widget's drop-to-send) and send `dist/Overship.apk` to your phone, then **Accept** it in the app. A file manager or USB copy works too.
2. Open the APK from Downloads / Files. Android will ask to allow installs from that app ("Install unknown apps") — allow it for this one file.
3. Launch **Overship**. It looks for the laptop on the same Wi-Fi and connects by itself (within a second or two via broadcast, or after mDNS resolves); the top card shows "Connected to <laptop>". If nothing is found at all, the Wi-Fi likely has client isolation on — use **Enter IP address** and type the one from the bar popup, e.g. `192.168.1.100:53317`, or **Choose manually** to pick from what was discovered.
4. The laptop remembers nothing special: the phone shows up next to browser tabs as a device. Pick it in the laptop popup's **Send to** list (which lets you choose files on the laptop and send straight from the popup), or tap the laptop chip once inside the app — the attach sheet opens and you pick Photos & videos / Camera / Video / Audio / Files.
5. When the laptop sends you something, a sheet pops up: **Accept** saves it into Downloads; **Decline** throws it away. To receive with the app closed, leave **Receive in the background** on (the default) and allow notifications when asked.

The first launch asks only for **notifications** (Android 13+), once, for the background-receiving notification; nothing else is needed for mDNS, broadcast discovery, the camera/camcorder (private cache file + `CaptureProvider`) or saving to Downloads on API 29+. Deny it and the app still works in the foreground; allow it to get incoming-file notifications. The gallery asks for photo/video access only the first time you open **Photos & videos**:
- Android 14+ (API 34): `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`, `READ_MEDIA_VISUAL_USER_SELECTED` — choosing "Select photos and videos" (partial access) is accepted and the gallery simply lists the photos you allowed.
- Android 13 (API 33): `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`.
- Android 10–12: `READ_EXTERNAL_STORAGE` (declared with `maxSdkVersion="32"`).

If you deny access, the gallery shows an explanation with an **Allow access** button; **Files** and **Audio** keep working without any permission.

## Build from source

No Gradle needed — `build-apk.sh` runs `aapt2` → `javac` → `d8` → `zipalign` → `apksigner`.

Tools used here (all in user space, no sudo):

- JDK 17 at `~/.local/opt/jdk-17` (Temurin)
- Android SDK at `~/Android/Sdk` with `platforms;android-34` and `build-tools;34.0.0` (cmdline-tools)

```bash
export JAVA_HOME=$HOME/.local/opt/jdk-17
export ANDROID_HOME=$HOME/Android/Sdk
cd android && ./build-apk.sh            # → ../dist/Overship.apk
```

`./build-apk.sh /some/path/Overship.apk` writes elsewhere. The script needs `java` on `PATH` for `d8` and exports it from `JAVA_HOME` itself.

Signing: the keystore is `keystore/overship.keystore` (alias `overship`, store/key password `android`; created on first build if missing). **Keep this file** — future updates must be signed with the same key or Android refuses to install them over the old app. It is a self-signed key for sideloading only.

To reproduce the toolchain on another Arch machine:

```bash
# JDK
mkdir -p ~/.local/opt && cd ~/.local/opt
curl -L -o jdk.tar.gz 'https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse'
tar xzf jdk.tar.gz && mv jdk-17* jdk-17
# Android SDK command-line tools (see developer.android.com/studio#command-line-tools-only for the current build)
mkdir -p ~/Android/Sdk/cmdline-tools && cd ~/Android/Sdk/cmdline-tools
unzip commandlinetools-linux-*_latest.zip && mv cmdline-tools latest
export JAVA_HOME=$HOME/.local/opt/jdk-17 ANDROID_HOME=$HOME/Android/Sdk
yes | $ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --sdk_root=$ANDROID_HOME --licenses
$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager --sdk_root=$ANDROID_HOME 'platforms;android-34' 'build-tools;34.0.0'
```

Check the result:

```bash
BT=$ANDROID_HOME/build-tools/34.0.0
$BT/aapt2 dump badging ../dist/Overship.apk | head -5
$BT/apksigner verify --verbose ../dist/Overship.apk
```

## What is verified, what is not

Verified here:

- Build succeeds; `aapt2 dump badging` shows package `dev.overship.app`, label Overship, versionCode 7 / versionName 0.7.0, minSdk 29, targetSdk 34, launchable `dev.overship.app.MainActivity`, and permissions INTERNET, ACCESS_NETWORK_STATE, ACCESS_WIFI_STATE, CHANGE_WIFI_MULTICAST_STATE, READ_EXTERNAL_STORAGE (maxSdk 32), READ_MEDIA_IMAGES, READ_MEDIA_VIDEO, READ_MEDIA_VISUAL_USER_SELECTED, FOREGROUND_SERVICE, FOREGROUND_SERVICE_DATA_SYNC, POST_NOTIFICATIONS, RECEIVE_BOOT_COMPLETED. The manifest declares `CaptureProvider` (`dev.overship.app.capture`, `exported=false`, `grantUriPermissions=true`), `ReceiveService` (`foregroundServiceType="dataSync"`, not exported) and `BootReceiver` (BOOT_COMPLETED / QUICKBOOT_POWERON); the dex contains `MainActivity`, `GalleryActivity`, `HubClient`, `Saver`, `ReceiveService`, `BootReceiver`, `CaptureProvider`.
- **v0.7 notification code compiles against `android.jar`** and is in the dex (`overship_progress`, the "Download progress" channel, `overship-preview`, `postOffer`); the size is 90,936 bytes, signed with the same certificate (SHA-256 `296e5f06…65e587`). Two framework mistakes were caught by the compiler and fixed before this build: `Notification.Builder.setSilent` and `NotificationChannel.setVibrationEnabled` do not exist in the framework (the channel uses `enableVibration(false)` and low importance instead). The notification logic itself — persistent offer prompt, the silent `BigPictureStyle` re-post guarded by `offerNotif.get(id) == nid`, the answered-before-POST flag in `handleCommand`, cancelling NOTIF_PROGRESS in `postResult` — was reviewed by hand only and has not run on a phone.
- `apksigner verify` passes (APK Signature Scheme v3) and verifies for SDK 29–34.
- **Phone protocol run (v0.6):** no JSON library for a desktop JVM exists on this machine, so instead of running `HubClient` itself, a script (`/tmp/ovtest6/phone.py`, not part of the repo) walked the exact HTTP calls the new code makes against a fresh standalone `overshipd` on port 53999 — same URLs, JSON fields and headers — and all 32 checks passed: JSON offer with preview → recipient `/api/state` shows `preview: true` → `/preview` returns the tiny JPEG → nothing stored before Accept → `GET /content` refused (409) while pending → Accept → sender sees `accepted, uploaded:false` → upload with `X-Overship-From-Id` → waiting recipient download gets the exact bytes → sender's `sent` list shows `accepted, uploaded:true, delivered:true`; wrong sender id (409) and wrong size (400) refused; text file without preview; decline → upload refused, nothing stored, `sent` shows `declined, uploaded:false`; phone as recipient: `preview:true` for a picture and `preview:false` for text, `/preview` works for pictures only, Accept → `accepted, uploaded:false` (the `waitForUpload` state) → sender uploads → `uploaded:true` → download gets the exact bytes → retry gets them again. The browser page's own end-to-end test (headless Chrome, sender + recipient pages) and the live widget send against the real daemon passed too.
- `HubClient.java` v0.5 calls (join, poll, 410 → re-join hint, accept/decline, download, unicode names, unknown target) were run on the JVM against the live daemon in an earlier round; the v0.6 `HubClient` has no `android.*` imports, is compiled against `android.jar` (so every `org.json`/`java.net` signature is checked) and its wire format is what the protocol run above exercised.
- The broadcast discovery protocol the app speaks is live-tested from this machine: a `OVERSHIP_DISCOVER_V1` datagram to `255.255.255.255:53317` gets the JSON identity back from the running daemon, and junk datagrams are ignored.
- `MainActivity.java`, `GalleryActivity.java`, `Ui.java`, `FlowLayout.java`, `Saver.java`, `ReceiveService.java`, `BootReceiver.java`, `CaptureProvider.java` compile against `android.jar` and are in the dex; the sheet layouts, auto-connect/prompt-queue logic, notification channels, the state machine in `MainActivity` (`pumpOffers`/`driveUploads`/`startUpload`/`renderQueue`) and `CaptureProvider` were reviewed by hand only.
- The duplicate-device fix on the daemon is live-verified: joining twice with the same `web-<16 hex>` ID returns that same ID both times, while malformed IDs get a fresh one.

Not verified here: the app has not been launched on a physical phone or emulator (no `adb`/device on this machine). So on-device behaviour — the actual broadcast send/receive from a phone's Wi-Fi stack (some routers block broadcast between clients too), NSD discovery, auto-connect timing, the attach bottom sheet and its slide animation, the pop-up sheet and its queue, **camera/video capture through `CaptureProvider` with the phone's real camera app** (whether it accepts the granted `content://` output, and the `DISPLAY_NAME`/`SIZE` the provider reports back), **thumbnail generation with `ImageDecoder`** (orientation, HEIC/PNG/WebP, memory on very large photos), **the drawn previews on a real screen**, the gallery grid/thumbnails and its permission prompts (including partial access on Android 14+), the file picker, saving into `Download/`, the dark palette, the notification permission prompt, notification Accept/Decline actions, **the v0.7 background notifications** (whether the offer prompt actually rings with sound and vibration, stays in the shade until answered, shows the preview picture in the expanded card, the progress bar stays silent on its channel, and "Saved to Downloads/…" rings when the file lands), the foreground service surviving the app being swiped away, and the start-on-boot receiver (Android 14+ restricts starting `dataSync` foreground services from the background; the notification action and boot paths may need a follow-up fix) — still needs one run on the phone. If something misbehaves, `adb logcat` or a crash stack trace from the phone is the place to start.

### If the phone still can't find the laptop

1. Check both are on the same Wi-Fi/subnet and the laptop shows a `192.168.x.x` address in its popup.
2. On the laptop: `journalctl --user -u overshipd -n 20` should show no "UDP discovery disabled" line, and the one-liner in the root README's mDNS section should print the JSON reply.
3. Many routers have "AP isolation" / "guest network" that blocks phone↔laptop traffic entirely. In that case discovery can't help; use the laptop's address manually (it will also fail to connect if isolation is on).

## Source map

```
app/src/main/AndroidManifest.xml          permissions (network, media for the gallery, foreground service, notifications, boot), MainActivity + GalleryActivity + ReceiveService + BootReceiver + CaptureProvider, cleartext HTTP allowed (LAN only)
app/src/main/res/values/                  app name, colours, theme, sheet dialog + animation styles
app/src/main/res/anim/                    sheet_in / sheet_out (bottom-sheet slide)
app/src/main/res/drawable/ic_stat_overship.xml  status-bar icon for notifications
app/src/main/res/mipmap-*/ic_launcher.png launcher icon (blue rounded square, two arrows)
app/src/main/java/dev/overship/app/
  HubClient.java    HTTP + JSON client, no android.* imports (JVM-testable): join, state, createOffer, offerInfo/offerStatus, accept/decline, uploadContent, download, preview
  MainActivity.java discovery (mDNS + UDP broadcast), auto-connect, connect/join, chips, theme cycling, bottom sheets (attach + incoming pop-up with preview), camera/video capture, offer-first queue (pumpOffers → driveUploads → startUpload), thumbnails, incoming cards with preview, sent list with thumbnails, rename, background toggle
  CaptureProvider.java  non-exported ContentProvider handing the camera app one private cache file per shot (content://dev.overship.app.capture/<name>)
  GalleryActivity.java  photo/video gallery grid: MediaStore query, thumbnail pool + LRU cache, numbered selection, returns chosen Uris
  Saver.java        accepts an offer, waits for the sender's upload (waitForUpload), then streams it into the phone's Downloads folder (MediaStore, IS_PENDING)
  ReceiveService.java   foreground service: polls the laptop in the background; persistent offer notifications with Accept/Decline + preview picture (CH_OFFERS), quiet download-progress channel (CH_PROGRESS), ringing result notification (CH_DONE)
  BootReceiver.java     starts ReceiveService after a phone restart when background receiving is on
  Ui.java           dp helpers, rounded/dashed/top-rounded backgrounds, ripple helpers, text/button factories
  FlowLayout.java   wrapping layout for target chips
build-apk.sh        aapt2 → javac → d8 → zipalign → apksigner
keystore/           signing key (keep it!)
```

## Known limits

- Background receiving is a polling foreground service (about every 1.4 s), not a push socket; Android may still stop it under aggressive battery savers — keep Overship exempt from battery optimisation if notifications stop arriving. The **Accept** action from a notification starts the service from the background, which Android 14+ may refuse if the service was not already running; Accept inside the app always works.
- The background service only knows the laptop saved by the app (`hub_host`/`hub_port`): open the app once after installing, and after switching to a different laptop, before relying on background receive.
- The incoming-file notification is a reminder, not a ring-until-answered alarm: it rings once when posted, stays in the shade, and goes away when the offer is answered, declined, or expires on the laptop (180 s). Sound and vibration for **Incoming files** and **Received files** follow the phone's notification settings for those two channels (turn them silent there if you want the shade entries without sound). The preview picture is only added for offers that carry one (pictures); for everything else the expanded card is text.
- There is no share-sheet ("Share → Overship") target yet.
- Cleartext HTTP on the LAN, same trust model as the browser page: anyone on the Wi-Fi can join and send you offers; you still have to tap Accept.
- Large downloads go straight into MediaStore with `IS_PENDING`; an interrupted download is deleted rather than resumed. There is no cancel button mid-transfer yet (declining/accepting covers the common cases).
- Discovery scans only run while the app is disconnected or the manual chooser is on screen (a broadcast probe every 4 s), not while you're connected and sending, to keep battery use low.
- The gallery lists photos and videos from MediaStore only (no albums picker), caps at 400 photos + 200 videos, and does not show a full-size preview — tap selects, Send sends. Camera and Video open the phone's own camera/camcorder apps instead of an in-app viewfinder.
- An offer that is accepted but not uploaded within 180 s is marked `failed` by the laptop; the phone then shows "not delivered — nothing was sent" in the Sent list. Uploads start immediately after Accept, so this only happens on a dropped connection.
- Preview thumbnails and incoming previews live in memory for the current run only; they are not stored, and the Sent list doesn't show thumbnails for offers made before the app was last restarted.
- A capture offered to the laptop lives in the app's cache only; once it is delivered/declined/expired the cache file is deleted (so it does not appear in the phone's Gallery — use Screenshots/Gallery or Files for anything you want to keep on the phone too).
- The attach sheet's emoji icons are drawn with the system emoji font; on a phone without that font they would show as boxes (most Android phones have it).
- Switching the theme does not interrupt a running upload/download, but it does redraw the screen from scratch (scroll position resets to the top).
