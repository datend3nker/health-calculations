#!/bin/bash
# Downloads DREAMT's 64 Hz nights one by one and compacts each to the watch's 5 Hz (dreamt_compact.py),
# so the 14 GB never sit on disk at once. Needs the signed DREAMT data use agreement (README.md).
#   fetch_dreamt.sh OUT_DIR BASE_URL           every subject (S041 and S060 do not exist and report failed)
#   fetch_dreamt.sh OUT_DIR BASE_URL S002      one subject
# BASE_URL is the folder holding <subject>_whole_df.csv; PHYSIONET_USER=name for PhysioNet's login.
set -u
OUT=$1
BASE=$2
HERE=$(cd "$(dirname "$0")" && pwd)
mkdir -p "$OUT/.tmp"
fetch() {
    S=$1; T=$OUT/.tmp/$S.csv; O=$OUT/$S.csv
    [ -s "$O" ] && return 0
    curl -sSfL --retry 20 --retry-all-errors --retry-delay 5 --speed-limit 10000 --speed-time 60 -C - \
        ${PHYSIONET_USER:+--user "$PHYSIONET_USER"} -o "$T" "$BASE/${S}_whole_df.csv" || { echo "$S download failed"; return 1; }
    python3 "$HERE/dreamt_compact.py" "$T" "$O.part" && mv "$O.part" "$O" && rm -f "$T"
}
if [ $# -ge 3 ]; then fetch "$3"; else for n in $(seq -f "S%03g" 2 103); do fetch "$n"; done; fi
