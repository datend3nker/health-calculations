"""Score a night's exported per-minute predictions (<id>.kt) against its .lab labels, averaged over a directory.

The same numbers the README's tables give: SW kappa (sleep or wake against PSG) and the total sleep
time error in minutes. Works for both exporters: `sleep-trainer export` (the production estimator)
and `sleep-trainer export-old` (the old rule-based pipeline).

usage: score_kt.py <sm dir> <kt dir>
"""
import os
import sys

import numpy as np


def kappa(a, b):
    po = np.mean(a == b)
    pe = sum(np.mean(a == k) * np.mean(b == k) for k in (0, 1))
    return (po - pe) / (1 - pe) if pe < 1 else 0.0


def main():
    sm, kt = sys.argv[1], sys.argv[2]
    sw, tst, found = [], [], 0
    for f in sorted(os.listdir(sm)):
        if not f.endswith(".sm"):
            continue
        sid = f[:-3]
        path = os.path.join(kt, sid + ".kt")
        if not os.path.exists(path):
            continue
        lab = {}
        for line in open(os.path.join(sm, f.replace(".sm", ".lab"))):
            a = line.split()
            if len(a) == 2 and a[1] in ("W", "P", "N1", "N2", "N3", "R"):
                lab[int(a[0]) // 60000] = int(a[1] not in ("W", "P"))  # asleep 1, wake 0, as the predictions count
        pred = {}
        for i, line in enumerate(open(path)):
            if i == 0:
                continue
            a = line.split()
            pred[int(a[0]) // 60000] = int(a[1]) > 0  # any stage counts as sleep, as the session's stages give it
        t = np.array([v for m, v in sorted(lab.items()) if m in pred])
        p = np.array([pred[m] for m in sorted(lab) if m in pred])
        if len(t) == 0:
            continue
        sw.append(kappa(t, p))
        tst.append(abs((t == 0).sum() - (p == 0).sum()))
        found += 1
    print(f"{os.path.basename(sm):28} n={found:3d}  SWkappa={np.mean(sw):.3f}  TSTerr={np.mean(tst):5.1f}min")


if __name__ == "__main__":
    main()
