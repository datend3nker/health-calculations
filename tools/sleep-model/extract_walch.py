"""Walch 2019 (PhysioNet sleep-accel 1.0.0) -> SM lines + PSG label per minute, through extract_sm.write_sm.

Apple Watch accelerometer in g at ~50 Hz, averaged into 6.4 Hz bins like the DREAMT path; heart rate
as the watch sampled it; 30-s PSG epochs (0 W, 1 N1, 2 N2, 3/4 N3, 5 REM, -1 unscored). Only the
PSG period is kept, as DREAMT's recordings cover the PSG night.

usage: extract_walch.py <walch dir with motion/ heart_rate/ labels/> <out dir>
"""
import os
import sys
from multiprocessing import Pool

import numpy as np
import pandas as pd

from extract_sm import write_sm

BIN_S = 1 / 6.4
STAGE = {0: "W", 1: "N1", 2: "N2", 3: "N3", 4: "N3", 5: "R"}


def process(root, sid, out):
    lab = pd.read_csv(os.path.join(root, "labels", f"{sid}_labeled_sleep.txt"), sep=" ", header=None, names=["t", "s"])
    t0, t1 = lab.t.min(), lab.t.max() + 30
    acc = pd.read_csv(os.path.join(root, "motion", f"{sid}_acceleration.txt"), sep=" ", header=None, names=["t", "x", "y", "z"])
    acc = acc[(acc.t >= t0) & (acc.t < t1)]
    b = np.floor(acc.t.to_numpy() / BIN_S).astype(np.int64)
    g = acc.assign(b=b).groupby("b")[["x", "y", "z"]].mean()
    bt = g.index.to_numpy() * BIN_S
    ba = g.to_numpy(dtype=np.float64)
    hr = pd.read_csv(os.path.join(root, "heart_rate", f"{sid}_heartrate.txt"), header=None, names=["t", "bpm"])
    hr = hr[(hr.t >= t0) & (hr.t < t1) & (hr.bpm > 0)]
    # one sample per 10 s, as the watch stores it and the DREAMT path does
    hr = hr.assign(k=np.floor(hr.t / 10)).drop_duplicates("k")
    # a minute takes its first epoch's stage: two epochs per minute tie whenever they differ
    lab = lab[np.isclose(np.mod(lab.t, 60), 0)]
    stage = np.array([STAGE.get(int(v), "-") for v in lab.s])
    return write_sm(sid, out, bt, ba, hr.t.to_numpy(dtype=np.float64), hr.bpm.to_numpy(dtype=np.float64),
                    lab.t.to_numpy(dtype=np.float64) + 15, stage)


def main():
    root, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    ids = sorted(f.split("_")[0] for f in os.listdir(os.path.join(root, "labels")))
    with Pool(min(len(ids), os.cpu_count())) as p:
        for sid, n in p.starmap(process, [(root, i, out) for i in ids]):
            print(sid, n, flush=True)


if __name__ == "__main__":
    main()
