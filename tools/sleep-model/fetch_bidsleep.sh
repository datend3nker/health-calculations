#!/usr/bin/env bash
# BIDSleep 1.0.1 file by file from PhysioNet, ${FETCH_JOBS:-4} in parallel, each checked against SHA256SUMS.txt.
# PhysioNet throttles heavy parallelism (16 connections hung), so the default is low.
set -uo pipefail
cd "${SLEEP_DATA:-$HOME/datasets}/bidsleep"
fetch() {
  sum="$1"; f="$2"
  if [ -f "$f" ] && [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$sum" ]; then echo "have $f"; return; fi
  mkdir -p "$(dirname "$f")"
  curl -sfL --retry 5 --retry-delay 15 --max-time 900 --speed-time 30 --speed-limit 10000 \
    -o "$f.part" "https://physionet.org/files/bidsleep-dataset/1.0.1/$f"
  if [ "$(sha256sum "$f.part" | cut -d' ' -f1)" = "$sum" ]; then mv "$f.part" "$f"; echo "ok $f"; else rm -f "$f.part"; echo "BAD $f"; fi
}
export -f fetch
xargs -P "${FETCH_JOBS:-4}" -n 2 bash -c 'fetch "$0" "$1"' < SHA256SUMS.txt
