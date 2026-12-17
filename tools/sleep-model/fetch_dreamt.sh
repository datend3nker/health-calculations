#!/usr/bin/env bash
# Replace LFS pointer files in data_64Hz with the real files, verified by sha256.
set -euo pipefail
cd "${SLEEP_DATA:-$HOME/datasets}/dreamt/data_64Hz"
fetch() {
  f="$1"
  if ! head -c 40 "$f" | grep -q 'git-lfs'; then echo "skip $f"; return; fi
  oid=$(awk '/^oid/{sub("sha256:","",$2); print $2}' "$f")
  curl -sfL --retry 5 -o "$f.part" "https://huggingface.co/datasets/bsaenz/dreamt/resolve/main/data_64Hz/$f"
  got=$(sha256sum "$f.part" | cut -d' ' -f1)
  if [ "$got" = "$oid" ]; then mv "$f.part" "$f"; echo "ok $f"; else echo "BAD $f"; rm -f "$f.part"; fi
}
export -f fetch
ls *.csv | xargs -P 8 -I{} bash -c 'fetch {}'
