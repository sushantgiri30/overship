#!/usr/bin/env bash
# Overship installer: builds the Rust daemon, installs the binaries, the
# systemd user service, and the Omarchy bar widget. Idempotent.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
BIN_DIR="$HOME/.local/bin"
UNIT_DIR="$HOME/.config/systemd/user"
PLUGIN_SRC="$HERE/../plugin"   # workspace copy if present
PLUGIN_DST="$HOME/.config/omarchy/plugins/xebeck.overship"

echo "==> Building overshipd and overship (release)"
if ! command -v cargo >/dev/null 2>&1; then
  if [ -x "$HOME/.cargo/bin/cargo" ]; then
    export PATH="$HOME/.cargo/bin:$PATH"
  else
    echo "cargo not found. Install Rust first: sudo pacman -S rust  (or https://rustup.rs)" >&2
    exit 1
  fi
fi
(cd "$HERE" && cargo build --release)

echo "==> Installing binaries to $BIN_DIR"
install -Dm755 "$HERE/target/release/overshipd" "$BIN_DIR/overshipd"
install -Dm755 "$HERE/target/release/overship" "$BIN_DIR/overship"

echo "==> Preparing receive folder and status folder"
mkdir -p "$HOME/Downloads/Overship" "$HOME/.cache/overship"

echo "==> Installing systemd user service"
install -Dm644 "$HERE/systemd/overshipd.service" "$UNIT_DIR/overshipd.service"
systemctl --user daemon-reload
systemctl --user enable --now overshipd.service
sleep 1
systemctl --user --no-pager --lines=0 status overshipd.service || true

if [ -d "$PLUGIN_DST/.git" ]; then
  # Installed with `omarchy plugin add`: leave the git checkout alone so
  # `omarchy plugin update xebeck.overship` keeps working.
  echo "==> Omarchy plugin at $PLUGIN_DST is git-managed — leaving it (update with: omarchy plugin update xebeck.overship)"
elif [ -d "$PLUGIN_SRC" ]; then
  echo "==> Installing Omarchy plugin to $PLUGIN_DST"
  mkdir -p "$PLUGIN_DST"
  # Never overwrite a plugin folder the user has been editing in place.
  if [ "$(cd "$PLUGIN_SRC" && pwd -P)" != "$(cd "$PLUGIN_DST" && pwd -P)" ]; then
    cp -r "$PLUGIN_SRC/." "$PLUGIN_DST/"
  fi
elif [ -f "$PLUGIN_DST/manifest.json" ]; then
  echo "==> Omarchy plugin already installed at $PLUGIN_DST"
else
  echo "==> Omarchy plugin not found at $PLUGIN_SRC or $PLUGIN_DST — skipping"
fi

if command -v omarchy >/dev/null 2>&1 && [ -d "$PLUGIN_DST" ]; then
  omarchy plugin validate "$PLUGIN_DST" || true
fi

cat <<EOF

Done.
  Receive folder : ~/Downloads/Overship
  Status         : ~/.cache/overship/status.json
  Service        : systemctl --user status overshipd
  Logs           : journalctl --user -u overshipd -f
  Phone URL      : see "Overship" popup in the bar, or:
                   http://<laptop-ip>:53317/
EOF
