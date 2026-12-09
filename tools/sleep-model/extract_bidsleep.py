"""BIDSleep 1.0.1 (PhysioNet, Apple Watch) -> SM lines + PSG label per minute, through extract_sm.write_sm.

Accelerometer in g at ~50 Hz, averaged into 6.4 Hz bins like the Walch path; heart rate at ~0.2 Hz,
thinned to one reading per 10 s as the watch stores it. labels.mat: `recStart` as a human-readable
U.S. Eastern time, `dreem_label` and `expert_label` (manually reviewed) over 30 s epochs from
recStart, 0 W, 1 N1, 2 N2, 3 N3, 4 REM, 5 unknown. The expert labels are the truth; unknown stays
"-". Only the labelled span is kept: hours of quiet wake outside it would shift the night's own
heart-rate baseline. A night missing any of the three files is skipped.

usage: extract_bidsleep.py <bidsleep dir with BidslabXX/k/> <out dir>
"""
import os
import sys
from datetime import datetime
from multiprocessing import Pool
from zoneinfo import ZoneInfo

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # -I keeps the script dir off the path

import numpy as np
import pandas as pd
import scipy.io as sio

from extract_sm import write_sm

BIN_S = 1 / 6.4
STAGE = {0: "W", 1: "N1", 2: "N2", 3: "N3", 4: "R", 5: "-"}
EASTERN = ZoneInfo("America/New_York")
EPOCH_S = 30


def process(root, sid, out):
    night = os.path.join(root, *sid.split("_"))
    if os.path.exists(os.path.join(out, sid + ".lab")):
        return sid, -2
    for f in ("motion.csv", "hr.csv", "labels.mat"):
        if not os.path.exists(os.path.join(night, f)):
            return sid, -1
    mat = sio.loadmat(os.path.join(night, "labels.mat"))
    rec_start = int(datetime.strptime(str(mat["recStart"].ravel()[0]), "%Y-%m-%d %H:%M:%S")
                    .replace(tzinfo=EASTERN).timestamp())
    stage = np.array([STAGE[int(v)] for v in mat["expert_label"].ravel()])
    lab_t = rec_start + EPOCH_S * np.arange(len(stage), dtype=np.float64) + EPOCH_S / 2

    t0, t1 = rec_start, lab_t[-1] + EPOCH_S / 2
    acc = pd.read_csv(os.path.join(night, "motion.csv"))
    acc = acc[(acc.Timestamp >= t0) & (acc.Timestamp < t1)]
    if acc.empty:
        return sid, -1
    b = np.floor(acc.Timestamp.to_numpy() / BIN_S).astype(np.int64)
    g = acc.assign(b=b).groupby("b")[["x", "y", "z"]].mean()
    bt = g.index.to_numpy() * BIN_S
    ba = g.to_numpy(dtype=np.float64)
    hr = pd.read_csv(os.path.join(night, "hr.csv"), header=None, names=["t", "bpm"])
    hr = hr[(hr.t >= t0) & (hr.t < t1) & (hr.bpm > 0)]
    hr = hr.assign(k=np.floor(hr.t / 10)).drop_duplicates("k")
    return write_sm(sid, out, bt, ba, hr.t.to_numpy(dtype=np.float64), hr.bpm.to_numpy(dtype=np.float64),
                    lab_t, stage)


def main():
    root, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    ids = [f"{s}_{n}" for s in sorted(os.listdir(root)) if s.startswith("Bidslab")
           for n in sorted(os.listdir(os.path.join(root, s)))]
    with Pool(min(len(ids), os.cpu_count())) as p:
        for sid, n in p.starmap(process, [(root, i, out) for i in ids]):
            print(sid, n, flush=True)



if __name__ == "__main__":
    main()
