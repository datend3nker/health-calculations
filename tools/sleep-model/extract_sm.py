"""DREAMT 64 Hz CSV -> SM lines (docs/engineering/sleep-minute-features.md, v3) + PSG label per minute.

E4 accelerometer: 32 Hz, 1/64 g, forward-filled to 64 Hz in the file. The watch delivers ~5-6.25 Hz,
so blocks of 10 rows (6.4 Hz) are averaged before the spec's features. HR: the E4's 1 Hz HR column,
sampled every 10 s as the watch stores it. No wall clock in DREAMT: the recording starts at a
synthetic 22:00 UTC, offset 0.

Output per subject: <out>/<SID>.sm (SM lines) and <out>/<SID>.lab (epochMillis stage), stage one of
W N1 N2 N3 R P (preparation, awake before lights out) or - (missing).
"""
import math
import os
import sys
from multiprocessing import Pool

import numpy as np
import pandas as pd

START_MS = 1_767_225_600_000 - 2 * 3_600_000  # 2025-12-31 22:00 UTC
BLOCK = 10
JERK_G = 0.051
HR_STEP_S = 10


def rnd(x):
    """Round half away from zero... spec says round; Kotlin Math.round is half up. Use floor(x+0.5)."""
    return int(math.floor(x + 0.5))


def median(v):
    return float(np.median(v))


def process(path, out):
    """DREAMT: E4 accelerometer at 1/64 g, the 1 Hz HR column, a stage per row."""
    sid = os.path.basename(path).split("_")[0]
    df = pd.read_csv(path, engine="pyarrow", usecols=["TIMESTAMP", "ACC_X", "ACC_Y", "ACC_Z", "HR", "TEMP", "Sleep_Stage"])
    write_tmp(sid, out, df["TIMESTAMP"].to_numpy(dtype=np.float64), df["TEMP"].to_numpy(dtype=np.float64))
    t = df["TIMESTAMP"].to_numpy()
    acc = df[["ACC_X", "ACC_Y", "ACC_Z"]].to_numpy(dtype=np.float64) / 64.0
    hr = df["HR"].to_numpy(dtype=np.float64)
    stage = df["Sleep_Stage"].astype(str).to_numpy()

    nb = len(t) // BLOCK
    bt = t[: nb * BLOCK].reshape(nb, BLOCK)[:, 0]
    ba = acc[: nb * BLOCK].reshape(nb, BLOCK, 3).mean(axis=1)

    # HR every 10 s
    sec = np.floor(t).astype(np.int64)
    first_of_sec = np.r_[True, sec[1:] != sec[:-1]]
    hsel = first_of_sec & (sec % HR_STEP_S == 0) & np.isfinite(hr) & (hr > 0)
    return write_sm(sid, out, bt, ba, sec[hsel].astype(np.float64), hr[hsel], t, stage)


def write_tmp(sid, out, t_s, temp_c):
    """Write <sid>.tmp: the mean skin temperature (°C) of each minute, on write_sm's clock."""
    ok = np.isfinite(temp_c) & (temp_c > 15) & (temp_c < 45)
    m = (START_MS + np.round(t_s[ok] * 1000).astype(np.int64)) // 60000 * 60000
    s = pd.Series(temp_c[ok]).groupby(m).mean()
    with open(os.path.join(out, sid + ".tmp"), "w") as f:
        for k, v in s.items():
            f.write(f"{k} {v:.2f}\n")


def write_sm(sid, out, bt, ba, hr_t, hr_v, lab_t, stage, hr_recording=True):
    """Write <sid>.sm and <sid>.lab. bt: accelerometer sample times (s, ~6.4 Hz), ba: samples in g,
    hr_t/hr_v: heart rate samples (s, bpm), lab_t/stage: label samples (s, W N1 N2 N3 R P)."""
    ok = np.isfinite(ba).all(axis=1)
    bt, ba = bt[ok], ba[ok]
    order = np.argsort(bt, kind="stable"); bt, ba = bt[order], ba[order]
    tms = START_MS + np.round(bt * 1000).astype(np.int64)
    mag = np.sqrt((ba ** 2).sum(axis=1))
    jerk = np.zeros(len(mag), dtype=bool)
    jerk[1:] = np.abs(np.diff(mag)) > JERK_G
    minute = tms // 60000

    ho = np.argsort(hr_t, kind="stable"); hr_t, hr_v = hr_t[ho], hr_v[ho]
    hr_min = (START_MS + np.round(hr_t * 1000).astype(np.int64)) // 60000

    # labels: majority per minute
    lo = np.argsort(lab_t, kind="stable"); lab_t, stage = lab_t[lo], stage[lo]
    lab_min = (START_MS + np.round(lab_t * 1000).astype(np.int64)) // 60000

    lines, labs = [], []
    m0, m1 = int(minute.min()), int(minute.max())
    a_idx = np.searchsorted(minute, np.arange(m0, m1 + 2))
    h_idx = np.searchsorted(hr_min, np.arange(m0, m1 + 2))
    l_idx = np.searchsorted(lab_min, np.arange(m0, m1 + 2))
    for k, m in enumerate(range(m0, m1 + 1)):
        a0, a1 = a_idx[k], a_idx[k + 1]
        n = a1 - a0
        if n == 0:
            continue
        ms = m * 60000
        x = ba[a0:a1]
        counts = int(jerk[a0:a1].sum())
        cn = counts * 300.0 / n
        mv = 0.0 if cn < 3 else min(30.0, 0.2 * cn)
        mean = x.mean(axis=0)
        sd = np.sqrt(((x - mean) ** 2).mean(axis=0))
        ep = (tms[a0:a1] - ms) // 5000
        angles = []
        for e in range(12):
            sel = ep == e
            if sel.sum() < 3:
                continue
            mx, my, mz = (median(x[sel, i]) for i in range(3))
            angles.append(math.atan2(mz, math.sqrt(mx * mx + my * my)) * 180.0 / math.pi)
        h = hr_v[h_idx[k]:h_idx[k + 1]]
        hn = len(h)
        # HR_RECORDING only for a device that records heart rate; SPARSE as the spec
        flags = (16 if hr_recording else 0) | (32 if n < 150 else 0)
        kind = "U" if hr_recording and hn == 0 else "R"
        if hn:
            hm = h.mean()
            bpm, hsd = str(rnd(hm)), str(rnd(math.sqrt(((h - hm) ** 2).mean()) * 10))
        else:
            bpm = hsd = "-"
        if angles:
            zmin, zmax = str(rnd(min(angles))), str(rnd(max(angles)))
            zd = str(rnd(np.mean(np.abs(np.diff(angles))) * 10)) if len(angles) > 1 else "-"
        else:
            zmin = zmax = zd = "-"
        lines.append(
            f"SM {ms} {kind} 0 {flags} {n} {rnd(mv * 10)} {bpm} {hsd} {hn} "
            f"{rnd(mean[0]*1000)} {rnd(mean[1]*1000)} {rnd(mean[2]*1000)} "
            f"{rnd(sd[0]*1000)} {rnd(sd[1]*1000)} {rnd(sd[2]*1000)} {zmin} {zmax} {zd}"
        )
        s = stage[l_idx[k]:l_idx[k + 1]]
        s = s[s != "nan"]
        if len(s):
            vals, cnt = np.unique(s, return_counts=True)
            lab = vals[cnt.argmax()]
        else:
            lab = "-"
        labs.append(f"{ms} {lab if lab in ('W','N1','N2','N3','R','P') else '-'}")
    with open(os.path.join(out, sid + ".sm"), "w") as f:
        f.write("\n".join(lines) + "\n")
    with open(os.path.join(out, sid + ".lab"), "w") as f:
        f.write("\n".join(labs) + "\n")
    return sid, len(lines)


def main():
    src, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    files = sorted(os.path.join(src, f) for f in os.listdir(src) if f.endswith("_whole_df.csv"))
    files = [f for f in files if not open(f, "rb").read(40).startswith(b"version https://git-lfs")]
    files = [f for f in files if not os.path.exists(os.path.join(out, os.path.basename(f).split("_")[0] + ".lab"))]
    with Pool(int(os.environ.get("PROCS", "16"))) as p:
        for sid, n in p.starmap(process, [(f, out) for f in files]):
            print(sid, n, flush=True)


if __name__ == "__main__":
    main()
