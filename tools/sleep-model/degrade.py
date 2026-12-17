"""Copy an SM directory with signals taken away, as a watch with less to offer writes it.

usage: degrade.py <src dir> <dst dir> <spec>
  spec: comma-separated settings, each one optional (default: as recorded)
    hr=gaps       heart rate missing in blocks of 40 to 180 minutes, about a quarter of the night
                  (the author's Galaxy Watch7, 2026-12-02..07)
    hr=short      heart rate missing in many short stretches of 1 to 10 minutes (power save)
    hr=none       no heart rate at all
    acc=powersave the accelerometer missing in stretches of 1 to 33 minutes over about half the night,
                  and a further fifth of the minutes partial (3 to 149 samples), as on 2026-12-03
    acc=none      no accelerometer
    tmp=none      no skin temperature
  spec "random<k>": each night its own random combination, never without both heart rate and movement.
"""
import os
import shutil
import sys
import zlib

import numpy as np

SPARSE = 32
HR = ("full", "gaps", "short", "none")
ACC = ("full", "powersave", "none")
TMP = ("full", "none")


def runs(n, rng, share, lo, hi):
    out = np.zeros(n, bool)
    while out.mean() < share:
        a = rng.integers(0, n); out[a:a + rng.integers(lo, hi + 1)] = True
    return out


def no_hr(f):
    # As the watch writes a minute without heart rate (a Galaxy Watch7, 2026-12): the recording flag
    # off and the kind raw. "Recording but no pulse" is the watch's sign of a bare wrist, not of a gap.
    f[7], f[8], f[9] = "-", "-", "0"
    f[4] = str(int(f[4]) & ~16)
    if f[2] == "U":
        f[2] = "R"


def no_acc(f):
    f[4] = str(int(f[4]) | SPARSE)
    f[5] = f[6] = "0"
    f[10:16] = ["0"] * 6
    f[16:19] = ["-"] * 3


def partial_acc(f, n):
    f[4] = str(int(f[4]) | SPARSE)
    # Field 6 is the movement already normalised to 300 samples (extract_sm.py), so fewer samples leave it as it is.
    f[5] = str(n)


def parse(spec):
    s = dict(kv.split("=") for kv in spec.split(",") if kv)
    out = {"hr": s.get("hr", "full"), "acc": s.get("acc", "full"), "tmp": s.get("tmp", "full")}
    assert out["hr"] in HR and out["acc"] in ACC and out["tmp"] in TMP, spec
    return out


def random_spec(rng):
    while True:
        s = {"hr": HR[rng.integers(len(HR))], "acc": ACC[rng.integers(len(ACC))], "tmp": TMP[rng.integers(len(TMP))]}
        if not (s["hr"] == "none" and s["acc"] == "none"):
            return s


def degrade(lines, s, rng):
    sm = [i for i, l in enumerate(lines) if l.startswith("SM ")]
    n = len(sm)
    hr_off = {"full": np.zeros(n, bool), "none": np.ones(n, bool),
              "gaps": runs(n, rng, 0.25, 40, 180), "short": runs(n, rng, 0.15, 1, 10)}[s["hr"]]
    acc_off = {"full": np.zeros(n, bool), "none": np.ones(n, bool),
               "powersave": runs(n, rng, 0.5, 1, 33)}[s["acc"]]
    acc_part = (rng.random(n) < 0.2) & ~acc_off if s["acc"] == "powersave" else np.zeros(n, bool)
    for k, i in enumerate(sm):
        f = lines[i].split()
        if hr_off[k]:
            no_hr(f)
        if acc_off[k]:
            no_acc(f)
        elif acc_part[k] and int(f[5]) > 3:
            partial_acc(f, int(rng.integers(3, min(150, int(f[5])))))
        lines[i] = " ".join(f)
    return lines


def main():
    src, dst, spec = sys.argv[1:4]
    os.makedirs(dst, exist_ok=True)
    for name in sorted(os.listdir(src)):
        sid, ext = os.path.splitext(name)
        if ext != ".sm":
            continue
        rng = np.random.default_rng(zlib.crc32(f"{sid}{spec}".encode()))
        s = random_spec(rng) if spec.startswith("random") else parse(spec)
        lines = open(os.path.join(src, name)).read().splitlines()
        open(os.path.join(dst, name), "w").write("\n".join(degrade(lines, s, rng)) + "\n")
        shutil.copy(os.path.join(src, sid + ".lab"), dst)
        if s["tmp"] == "full" and os.path.exists(os.path.join(src, sid + ".tmp")):
            shutil.copy(os.path.join(src, sid + ".tmp"), dst)


if __name__ == "__main__":
    main()
