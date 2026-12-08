"""The author's own nights: SM minutes pulled from the watch (metrics.db) with Samsung Health's stages
from a Health Connect export as the reference. Samsung is not polysomnography; this is a plausibility check.

usage: extract_watch.py <metrics.db> <health_connect_export.db> <out dir>
Each night is written from 3 h before Samsung's session to 3 h after; only the session's minutes are labelled.
"""
import os
import sqlite3
import sys

import pandas as pd

SAMSUNG_APP = 2
STAGE = {1: "W", 4: "N2", 5: "N3", 6: "R"}  # Health Connect stage types: awake, light, deep, REM


def main():
    mdb, hdb, out = sys.argv[1:4]
    os.makedirs(out, exist_ok=True)
    sm = pd.read_sql("select time_ms t, line from rows where metric='sm' order by time_ms",
                     sqlite3.connect(f"file:{mdb}?mode=ro", uri=True))
    sk = pd.read_sql("select time_ms t, line from rows where metric='sk' order by time_ms",
                     sqlite3.connect(f"file:{mdb}?mode=ro", uri=True))
    sk["c"] = [int(l.split()[2]) / 100 for l in sk.line]  # SK <minuteMillis> <skin100> <ambient100>
    h = sqlite3.connect(f"file:{hdb}?mode=ro", uri=True)
    ses = pd.read_sql(f"select row_id, start_time a, end_time b from sleep_session_record_table "
                      f"where app_info_id={SAMSUNG_APP} and end_time - start_time > 3*3600000", h)
    st = pd.read_sql("select parent_key, stage_start_time a, stage_end_time b, stage_type t from sleep_stages_table", h)
    for _, s in ses.iterrows():
        lo, hi = s.a - 3 * 3600000, s.b + 3 * 3600000
        night = sm[(sm.t >= lo) & (sm.t < hi)]
        inside = night[(night.t >= s.a) & (night.t < s.b)]
        if len(inside) < 0.8 * (s.b - s.a) / 60000:
            continue  # the watch no longer holds most of this night
        sid = "W" + pd.Timestamp(s.a, unit="ms", tz="Europe/Berlin").strftime("%m%d")
        open(os.path.join(out, sid + ".sm"), "w").write("\n".join(night.line) + "\n")
        k = sk[(sk.t >= lo) & (sk.t < hi)]
        open(os.path.join(out, sid + ".tmp"), "w").write("".join(f"{t // 60000 * 60000} {c:.2f}\n" for t, c in zip(k.t, k.c)))
        stages = st[st.parent_key == s.row_id]
        with open(os.path.join(out, sid + ".lab"), "w") as f:
            for t in range(s.a // 60000 * 60000, s.b, 60000):
                mid = t + 30000
                hit = stages[(stages.a <= mid) & (stages.b > mid)]
                f.write(f"{t} {STAGE.get(int(hit.t.iloc[0]), '-') if len(hit) else '-'}\n")
        print(sid, len(night), "minutes,", len(inside), "in Samsung's session")


if __name__ == "__main__":
    main()
