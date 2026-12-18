#!/usr/bin/env bash
# BIDSleep 1.0.1 file by file from PhysioNet, 16 in parallel, each checked against SHA256SUMS.txt.
set -uo pipefail
cd "${SLEEP_DATA:-$HOME/datasets}/bidsleep"
fetch() {
  sum="$1"; f="$2"
  if [ -f "$f" ] && [ "$(sha256sum "$f" | cut -d' ' -f1)" = "$sum" ]; then echo "have $f"; return; fi
  mkdir -p "$(dirname "$f")"
  curl -sfL --retry 5 -o "$f.part" "https://physionet.org/files/bidsleep-dataset/1.0.1/$f"
  if [ "$(sha256sum "$f.part" | cut -d' ' -f1)" = "$sum" ]; then mv "$f.part" "$f"; echo "ok $f"; else rm -f "$f.part"; echo "BAD $f"; fi
}
export -f fetch
xargs -P 16 -n 2 bash -c 'fetch "$0" "$1"' < SHA256SUMS.txt
