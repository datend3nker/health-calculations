"""Newcastle PSG+Accelerometer 2015 (Zenodo 1160410) -> SM lines + PSG label per minute, via extract_sm.write_sm.

GENEActiv .bin on the left wrist (every participant has one), 85.7 Hz, 12-bit raw per axis calibrated
as (raw * 100 - offset) / gain in g; averaged into 6.4 Hz bins like the other datasets. No heart rate:
the minutes are written without HR_RECORDING. PSG: RemLogic export, 30-s epochs, local wall clock,
the same clock the GENEActiv pages carry.

usage: extract_newcastle.py <dataset_psgnewcastle2015_v1.0 dir> <out dir>
"""
import datetime as dt
import os
import re
import sys
from multiprocessing import Pool

import numpy as np

from extract_sm import write_sm, write_tmp

BIN_S = 1 / 6.4


def page_time(s):
    d, ms = s.rsplit(":", 1)
    return dt.datetime.strptime(d, "%Y-%m-%d %H:%M:%S") + dt.timedelta(milliseconds=int(ms))


def read_bin(path):
    lines = open(path, "r", encoding="latin-1").read().splitlines()
    cal = {}
    for l in lines[:60]:
        m = re.match(r"([xyz]) (gain|offset):(-?\d+)", l)
        if m:
            cal[m.group(1) + m.group(2)] = int(m.group(3))
    times, freq, blocks, temps = [], None, [], []
    for i, l in enumerate(lines):
        if l.startswith("Page Time:"):
            times.append(page_time(l[len("Page Time:"):]))
        elif l.startswith("Temperature:") and len(temps) < len(times):
            temps.append(float(l.split(":")[1]))
        elif l.startswith("Measurement Frequency:") and times and len(blocks) < len(times):
            # a page's frequency line comes after its Page Time and before its hex block
            freq = float(l.split(":")[1].split()[0])
            blocks.append(lines[i + 1].strip())
    t0 = times[0]
    ts, xyz = [], []
    for pt, hexs in zip(times, blocks):
        b = np.frombuffer(bytes.fromhex(hexs), dtype=np.uint8).reshape(-1, 6).astype(np.uint64)
        v = np.zeros(len(b), dtype=np.uint64)
        for k in range(6):
            v = (v << np.uint64(8)) | b[:, k]
        raw = np.stack([(v >> np.uint64(s)) & np.uint64(0xFFF) for s in (36, 24, 12)], axis=1).astype(np.int64)
        raw[raw >= 2048] -= 4096
        xyz.append(raw)
        ts.append((pt - t0).total_seconds() + np.arange(len(b)) / freq)
    raw = np.concatenate(xyz).astype(np.float64); t = np.concatenate(ts)
    g = np.stack([(raw[:, j] * 100 - cal[a + "offset"]) / cal[a + "gain"] for j, a in enumerate("xyz")], axis=1)
    tt = np.array([(pt - t0).total_seconds() for pt in times[:len(temps)]])
    return t0, t, g, tt, np.array(temps)


def read_psg(path):
    lines = open(path, "r", encoding="latin-1").read().splitlines()
    day = None
    for l in lines:
        if l.startswith("Recording Date:"):
            day = dt.datetime.strptime(l.split("\t")[-1].strip(), "%d/%m/%Y")
    i = next(k for k, l in enumerate(lines) if l.startswith("Sleep Stage\t"))
    tc = next(j for j, h in enumerate(lines[i].split("\t")) if h.startswith("Time"))
    out, prev = [], None
    for l in lines[i + 1:]:
        f = l.split("\t")
        if len(f) <= tc or not f[tc].strip():
            continue
        clock = dt.datetime.strptime(f[tc].strip(), "%H:%M:%S").time()
        if prev is not None and clock < prev:
            day += dt.timedelta(days=1)
        prev = clock
        st = f[0].strip()
        out.append((dt.datetime.combine(day.date(), clock), st if st in ("W", "N1", "N2", "N3", "R") else "-"))
    return out


def process(root, num, out):
    sid = f"NC{num:02d}"
    acc = [f for f in os.listdir(os.path.join(root, "acc")) if f.upper().startswith(f"MECSLEEP{num:02d}_LEFT")][0]
    t0, t, g, tt, temp = read_bin(os.path.join(root, "acc", acc))
    psg = read_psg(os.path.join(root, "psg", f"mecsleep{num:02d}_psg.txt"))
    p0 = psg[0][0]
    off = (t0 - p0).total_seconds()  # accelerometer time relative to the first epoch
    t = t + off
    keep = (t >= 0) & (t < (psg[-1][0] - p0).total_seconds() + 30)
    t, g = t[keep], g[keep]
    if len(t) == 0:
        return sid, f"skipped: accelerometer {t0} does not overlap PSG {p0}"
    b = np.floor(t / BIN_S).astype(np.int64)
    edges = np.r_[0, np.flatnonzero(np.diff(b)) + 1]
    bt = b[edges] * BIN_S
    ba = np.add.reduceat(g, edges, axis=0) / np.diff(np.r_[edges, len(b)])[:, None]
    lab_t = np.array([(e - p0).total_seconds() for e, _ in psg])
    stage = np.array([s for _, s in psg])
    # a minute takes its first epoch's stage
    first = np.isclose(np.mod(lab_t, 60), 0)
    if first.sum() < len(lab_t) / 3:  # epochs not on whole minutes: take the epoch starting in the first half
        first = np.mod(lab_t, 60) < 30
    write_tmp(sid, out, tt + off, temp)
    return write_sm(sid, out, bt, ba, np.array([]), np.array([]), lab_t[first] + 15, stage[first], hr_recording=False)


def main():
    root, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    nums = sorted(int(re.findall(r"\d+", f)[0]) for f in os.listdir(os.path.join(root, "psg")))
    with Pool(min(len(nums), os.cpu_count())) as p:
        for sid, n in p.starmap(process, [(root, k, out) for k in nums]):
            print(sid, n, flush=True)


if __name__ == "__main__":
    main()
