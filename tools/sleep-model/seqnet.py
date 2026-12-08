"""Sleep stages with a small recurrent network over the whole night, against the GBDT on the same features.

Input per minute: gbdt.features() (the same 70 columns), normalised, plus one "missing" flag each for the
heart rate, the movement and the skin temperature; a missing value is 0 after normalisation, and the flag
tells the network it is absent rather than average. The network: a linear projection, a two-layer
bidirectional GRU, a linear head, about 40 k weights, small enough to be written out in plain Kotlin.

usage (same data arguments as gbdt.py):
  seqnet.py <sm> <kt> [--pool <sm> <kt>]... --lodo            leave one dataset out
  seqnet.py <sm> <kt> [--pool <sm> <kt>]... --test <sm> <kt>... train on all pooled, test each set
"""
import os
import pickle
import sys
import time
from multiprocessing import Pool

import numpy as np
import torch
import torch.nn as nn

import gbdt

DEV = "cuda" if torch.cuda.is_available() else "cpu"
STEPS = int(os.environ.get("STEPS", "3000"))
CROP = int(os.environ.get("CROP", "720"))   # minutes per training crop
HID = int(os.environ.get("HID", "32"))
SEEDS = int(os.environ.get("SEEDS", "1"))   # networks averaged
DROP = float(os.environ.get("DROP", "0.2"))
BATCH = 32
SEED = 7
WITH_GBDT = "--gbdt" in sys.argv            # also train the GBDT and report the average of both
CACHE = os.path.join(os.environ.get("SLEEP_DATA", os.path.expanduser("~/datasets")), "cache")


def _load(args):
    sm, kt = args
    key = os.path.join(CACHE, os.path.basename(os.path.normpath(sm)) + ".pkl")
    stamp = max(os.path.getmtime(os.path.join(sm, f)) for f in os.listdir(sm))
    if os.path.exists(key) and os.path.getmtime(key) > stamp and os.path.getmtime(key) > os.path.getmtime(gbdt.__file__):
        return pickle.load(open(key, "rb"))
    subs = gbdt.load_all(sm, kt)
    os.makedirs(CACHE, exist_ok=True)
    pickle.dump(subs, open(key, "wb"))
    return subs


def load_many(pairs):
    with Pool(8) as p:
        return [s for subs in p.map(_load, pairs) for s in subs]


def inputs(s, cols, mu, sd):
    X = s.X.reindex(columns=cols)
    miss = np.stack([X.hrel.isna(), X.mv.isna(), X.trel.isna()], 1).astype(np.float32)
    Z = ((X.to_numpy(np.float32) - mu) / sd)
    Z = np.clip(np.nan_to_num(Z, nan=0.0), -6, 6)
    return np.concatenate([Z, miss], 1).astype(np.float32)


class Net(nn.Module):
    def __init__(self, n_in, h=HID):
        super().__init__()
        self.inp = nn.Sequential(nn.Linear(n_in, 48), nn.GELU(), nn.Dropout(0.1))
        self.gru = nn.GRU(48, h, num_layers=2, batch_first=True, bidirectional=True, dropout=DROP)
        self.out = nn.Linear(2 * h, 4)

    def forward(self, x):
        return self.out(self.gru(self.inp(x))[0])


def train(subs):
    nets = [train_one(subs, SEED + k) for k in range(SEEDS)]
    return [n for n, _ in nets], nets[0][1]


def train_one(subs, seed):
    torch.manual_seed(seed); rng = np.random.default_rng(seed)
    cols = list(subs[0].X.columns)
    allX = np.concatenate([s.X.reindex(columns=cols).to_numpy(np.float64) for s in subs])
    mu = np.nanmean(allX, 0).astype(np.float32); sd = (np.nanstd(allX, 0) + 1e-6).astype(np.float32)
    mu = np.nan_to_num(mu); sd = np.nan_to_num(sd, nan=1.0)
    data = [(inputs(s, cols, mu, sd), s.y.to_numpy().astype(np.int64)) for s in subs if (s.y.to_numpy() >= 0).sum() > 30]
    y = np.concatenate([d[1] for d in data]); freq = np.bincount(y[y >= 0], minlength=4) / (y >= 0).sum()
    w = torch.tensor((1 / freq) ** 0.5 / ((1 / freq) ** 0.5).mean(), dtype=torch.float32, device=DEV)
    net = Net(data[0][0].shape[1]).to(DEV)
    opt = torch.optim.AdamW(net.parameters(), lr=2e-3, weight_decay=1e-2)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=3e-3, total_steps=STEPS)
    lossf = nn.CrossEntropyLoss(weight=w, ignore_index=-1)
    net.train()
    for step in range(STEPS):
        xb = np.zeros((BATCH, CROP, data[0][0].shape[1]), np.float32); yb = np.full((BATCH, CROP), -1, np.int64)
        for b, i in enumerate(rng.integers(0, len(data), BATCH)):
            x, yy = data[i]
            a = rng.integers(0, max(1, len(x) - CROP + 1))
            n = min(CROP, len(x) - a); xb[b, :n] = x[a:a + n]; yb[b, :n] = yy[a:a + n]
        xb = torch.from_numpy(xb).to(DEV); yb = torch.from_numpy(yb).to(DEV)
        loss = lossf(net(xb).reshape(-1, 4), yb.reshape(-1))
        opt.zero_grad(); loss.backward(); nn.utils.clip_grad_norm_(net.parameters(), 1.0); opt.step(); sched.step()
    net.eval()
    return net, (cols, mu, sd)


@torch.no_grad()
def proba(nets, norm, s):
    x = torch.from_numpy(inputs(s, *norm)).unsqueeze(0).to(DEV)
    return np.mean([torch.softmax(n(x)[0], 1).cpu().numpy() for n in nets], 0)


def hybrid(preds, test):
    return [np.where(p == 0, 0, np.where(s.kt == 0, 1, s.kt)) for p, s in zip(preds, test)]


def evaluate(model, test, tag):
    nets, norm, gb = model
    gbdt.show(f"production default [{tag}]", gbdt.score(test, [s.kt for s in test]))
    ps = [proba(nets, norm, s) for s in test]
    g = gbdt.override(test, [p.argmax(1) for p in ps])
    gbdt.show(f"seqnet [{tag}]", gbdt.score(test, g))
    gbdt.show(f"seqhybrid [{tag}]", gbdt.score(test, hybrid(g, test)))
    if gb is not None:
        pg = [gb.predict(s.X) for s in test]
        gbdt.show(f"gbdt [{tag}]", gbdt.score(test, [p.argmax(1) for p in pg]))
        av = [(a + b).argmax(1) / 1 for a, b in zip(ps, pg)]
        av = gbdt.override(test, [a.astype(int) for a in av])
        gbdt.show(f"avg [{tag}]", gbdt.score(test, av))
        gbdt.show(f"avghybrid [{tag}]", gbdt.score(test, hybrid(av, test)))


def fit(subs):
    nets, norm = train(subs)
    gb = gbdt.train(subs)[0] if WITH_GBDT else None
    return nets, norm, gb


def main():
    a = sys.argv
    pairs = [(a[1], a[2])] + [(a[i + 1], a[i + 2]) for i, x in enumerate(a) if x == "--pool"]
    tests = [(a[i + 1], a[i + 2]) for i, x in enumerate(a) if x == "--test"]
    t0 = time.time()
    subs = load_many(pairs)
    print(f"nights {len(subs)} device {DEV} steps {STEPS} crop {CROP} hid {HID} seeds {SEEDS} drop {DROP} loaded in {time.time() - t0:.0f}s", flush=True)
    if tests:
        model = fit(subs)
        print(f"weights {sum(p.numel() for p in model[0][0].parameters())} x{len(model[0])}", flush=True)
        for sm, kt in tests:
            evaluate(model, _load((sm, kt)), os.path.basename(os.path.normpath(sm)))
        return
    if "--lodo" in a:
        base = lambda ds: ds.split("__")[0]
        for g in sorted({base(s.ds) for s in subs}):
            model = fit([s for s in subs if base(s.ds) != g])
            for ds in sorted({s.ds for s in subs if base(s.ds) == g and "__rand" not in s.ds}):
                evaluate(model, [s for s in subs if s.ds == ds], f"lodo {ds}")
            sys.stdout.flush()


if __name__ == "__main__":
    main()
