#!/bin/bash
# Pulls the watch app's metrics.db (the SM minutes, kept a week) over Wi-Fi adb.
# usage: pull_watch.sh [package]   (default tech.mmarca.openwatch.debug; run-as needs a debuggable build)
set -euo pipefail
PKG=${1:-tech.mmarca.openwatch.debug}
OUT=${SLEEP_DATA:-$HOME/datasets}/watch/$(date +%Y%m%d-%H%M)
P=$(avahi-browse -rtp _adb-tls-connect._tcp 2>/dev/null | awk -F';' '/^=/{print $8":"$9; exit}')
[ -n "$P" ] || { echo "watch not announced"; exit 1; }
adb connect "$P" >/dev/null; export ANDROID_SERIAL=$P
adb wait-for-device
mkdir -p "$OUT"
for f in metrics.db metrics.db-wal metrics.db-shm; do
  adb exec-out run-as "$PKG" cat "databases/$f" > "$OUT/$f" 2>/dev/null || rm -f "$OUT/$f"
done
ls -la "$OUT"
sqlite3 -readonly "$OUT/metrics.db" "select metric, count(*), datetime(min(time_ms)/1000,'unixepoch'), datetime(max(time_ms)/1000,'unixepoch') from rows group by 1" 2>&1 || sqlite3 -readonly "$OUT/metrics.db" ".tables"
