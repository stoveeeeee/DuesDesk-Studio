#!/usr/bin/env bash
# Proves on a real Mac that an installed DuesDesk replaces itself. Copies the app to Applications, offers it a release
# that is only on this computer, presses the update button, and waits for the new version to open.
# Meant for a build machine: it installs to /Applications.
set -euo pipefail
source_app=$1; image=$2
app=/Applications/DuesDesk.app
work=$(mktemp -d)
[ -e "$app" ] && { echo "DuesDesk is already installed on this computer. This test needs a clean one." >&2; exit 1; }
version() { /usr/libexec/PlistBuddy -c 'Print CFBundleShortVersionString' "$app/Contents/Info.plist" 2>/dev/null || true; }

ditto "$source_app" "$app"
before=$(version)
cp "$image" "$work/"
name=$(basename "$image")
cat > "$work/latest.json" <<JSON
{"tag_name":"v99.0.0","assets":[{"name":"$name","browser_download_url":"http://127.0.0.1:8799/$name","digest":"sha256:$(shasum -a 256 "$image" | cut -d' ' -f1)"}]}
JSON
python3 -m http.server 8799 --bind 127.0.0.1 --directory "$work" >/dev/null 2>&1 &
server=$!
trap 'kill $server 2>/dev/null; pkill -f "$app/Contents/MacOS/DuesDesk" || true' EXIT

export STORE_FILE_PATH="$work/data/store.json" DUESDESK_PORT=8798 DUESDESK_UPDATE_FEED=http://127.0.0.1:8799/latest.json
"$app/Contents/MacOS/DuesDesk" > "$work/app.log" 2>&1 &
status=
for _ in $(seq 90); do
  status=$(curl -s http://127.0.0.1:8798/updates/status || true)
  case "$status" in *READY*|*MANUAL*|*FAILED*) break;; esac
  sleep 1
done
echo "$status"
case "$status" in *READY*) ;; *) tail -40 "$work/app.log"; exit 1;; esac
curl -s -X POST http://127.0.0.1:8798/updates/install; echo

for _ in $(seq 90); do
  [ "$(version)" = 99.0.0 ] && pgrep -f "$app/Contents/MacOS/DuesDesk" >/dev/null && break
  sleep 1
done
cat "$HOME/Library/Application Support/DuesDesk/updates/install.log" || true
[ "$(version)" = 99.0.0 ] || { echo "Still version $(version) after the update." >&2; exit 1; }
sleep 8
pgrep -f "$app/Contents/MacOS/DuesDesk" >/dev/null || { echo "The new version did not open." >&2; exit 1; }
[ -f "$STORE_FILE_PATH" ]
echo "DuesDesk $before updated itself to $(version) and opened again."
