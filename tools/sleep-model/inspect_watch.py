"""Per-night plots of the watch's own signals with every model's hypnogram, for reading the nights by eye.

Trains the GBDT and a small network ensemble on all pooled sleep-lab data (with the dropout copies), then
draws each watch night: heart rate, movement, arm angle change, skin temperature, and the hypnograms of
Samsung, the production estimator, the GBDT hybrid and the network.
usage: inspect_watch.py <out dir> <seqnet-style data args...> --test <sm_watch> <kt_watch>
"""
import os
import sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

os.environ.setdefault("HID", "16"); os.environ.setdefault("SEEDS", "3")
out = sys.argv.pop(1)
import gbdt  # noqa: E402
import seqnet  # noqa: E402

NAMES = ["W", "L", "D", "R"]


def main():
    a = sys.argv
    pairs = [(a[1], a[2])] + [(a[i + 1], a[i + 2]) for i, x in enumerate(a) if x == "--pool"]
    sm, kt = a[a.index("--test") + 1], a[a.index("--test") + 2]
    subs = seqnet.load_many(pairs)
    nets, norm = seqnet.train(subs)
    gb, _ = gbdt.train(subs)
    os.makedirs(out, exist_ok=True)
    for s in seqnet._load((sm, kt)):
        df = gbdt.load(sm, kt, s.id)
        t = pd.to_datetime(df.index, unit="ms", utc=True).tz_convert("Europe/Berlin")
        net = gbdt.override([s], [seqnet.proba(nets, norm, s).argmax(1)])[0]
        g = gbdt.override([s], [gb.predict(s.X).argmax(1)])[0]
        hyb = np.where(g == 0, 0, np.where(s.kt == 0, 1, s.kt))
        y = s.y.to_numpy().astype(float); y[y < 0] = np.nan
        fig, ax = plt.subplots(8, 1, figsize=(18, 14), sharex=True, gridspec_kw=dict(height_ratios=[3, 2, 2, 2, 1, 1, 1, 1]))
        ax[0].plot(t, df.bpm, ".", ms=2); ax[0].set_ylabel("bpm")
        ax[0].plot(t, df.bpm.rolling(15, center=True, min_periods=3).median(), lw=1)
        ax[1].bar(t, df.mv10 / 10, width=1 / 1440, color="k"); ax[1].set_ylabel("movement"); ax[1].set_ylim(0, 15)
        ax[1].plot(t, np.where(df.n == 0, 14, np.nan), "r|", ms=4)
        ax[1].plot(t, np.where(df.notworn > 0, 12, np.nan), "m|", ms=6)
        ax[2].plot(t, df.zd10 / 10, lw=.7); ax[2].set_ylabel("angle Δ°"); ax[2].set_ylim(0, 20)
        ax[3].plot(t, df.tmp, lw=1); ax[3].set_ylabel("skin °C")
        for k, (lab, v) in enumerate([("Samsung", y), ("current", s.kt), ("GBDT hyb", hyb), ("network", net)]):
            ax[4 + k].step(t, -np.asarray(v, float), where="post", lw=1)
            ax[4 + k].set_yticks([0, -1, -2, -3], NAMES); ax[4 + k].set_ylabel(lab, rotation=0, ha="right")
        ax[-1].xaxis.set_major_formatter(matplotlib.dates.DateFormatter("%H:%M", tz=t.tz))
        fig.suptitle(s.id); fig.tight_layout(); fig.savefig(os.path.join(out, s.id + ".png"), dpi=70); plt.close(fig)
        print(s.id, flush=True)


if __name__ == "__main__":
    main()
