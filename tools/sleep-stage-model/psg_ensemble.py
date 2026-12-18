"""Does a bidirectional GRU, alone or averaged with the forest, beat the trees against PSG? (not shipped)

Subject-grouped 8-fold cross validation on sleep-accel, scored against the PSG, never against Samsung.
Torch is needed here and only here (not in requirements.txt): pip install torch.

  python psg_ensemble.py fold 0       # one of the 8 folds, writes psg_ensemble_<fold>.pkl to SLEEP_EVAL_OUT
  python psg_ensemble.py report       # once all 8 exist: kappa per model and per averaged mix

A fold fits a random forest and 3 GRUs per input set (heart rate only; movement and heart rate) and
keeps the probabilities, so the mixes are averages of probabilities. Run the 8 folds as 8 processes
with OMP_NUM_THREADS=1: about 30 minutes on 8 cores.
"""
import glob, os, pickle, sys
import numpy as np, pandas as pd
from sklearn.ensemble import RandomForestClassifier
from sklearn.metrics import cohen_kappa_score
from stagedata import E, lab, cols_of, rank_hr, model

L = "WLDR"
FOLDS, SPLIT_SEED, GRU_STARTS, EPOCHS, CROP = 8, 1, 3, 40, 480


def data():
    SA = lab().reset_index(drop=True)
    C = cols_of(SA); HR = [c for c in C if c.startswith(("hr", "hrsd"))]
    return rank_hr(SA, HR).reset_index(drop=True), C, HR + ["since_onset_h"]


def sequences(D, cols):
    for g, d in D.groupby("group", sort=False):
        d = d.sort_values("t")
        yield np.nan_to_num(d[cols].values.astype("float32")), d.y.map(L.index).values, d.index


def fold(i):
    import torch, torch.nn as nn
    torch.set_num_threads(1)
    SA, C, HRONLY = data()
    nights = np.array(sorted(SA.group.unique())); np.random.RandomState(SPLIT_SEED).shuffle(nights)
    test = SA.group.isin(np.array_split(nights, FOLDS)[i])
    tr, te = SA[~test], SA[test]

    class Net(nn.Module):
        def __init__(s, n):
            super().__init__()
            s.i = nn.Linear(n, 48); s.g = nn.GRU(48, 48, num_layers=2, batch_first=True, bidirectional=True, dropout=.2); s.o = nn.Linear(96, 4)
        def forward(s, x): return s.o(s.g(torch.relu(s.i(x)))[0])

    def gru(cols, seed):
        torch.manual_seed(seed); rng = np.random.RandomState(seed)
        S = list(sequences(tr, cols)); net = Net(len(cols)); opt = torch.optim.AdamW(net.parameters(), 2e-3, weight_decay=1e-3)
        w = torch.tensor((1 / np.bincount(np.concatenate([s[1] for s in S]), minlength=4)) ** .5, dtype=torch.float32)
        loss = nn.CrossEntropyLoss(weight=w / w.mean())
        for _ in range(EPOCHS):
            net.train()
            for k in rng.permutation(len(S)):
                x, y, _ = S[k]; a = rng.randint(0, max(1, len(x) - 240))   # a random crop, and noise
                x = x[a:a + CROP] + rng.normal(0, .03, x[a:a + CROP].shape).astype("float32")
                opt.zero_grad(); loss(net(torch.tensor(x)[None])[0], torch.tensor(y[a:a + CROP])).backward(); opt.step()
        net.eval(); out = np.zeros((len(te), 4)); pos = {ix: n for n, ix in enumerate(te.index)}
        with torch.no_grad():
            for x, _, idx in sequences(te, cols):
                for ix, p in zip(idx, torch.softmax(net(torch.tensor(x)[None])[0], 1).numpy()): out[pos[ix]] = p
        return out

    def order(m): return [list(m.classes_).index(k) for k in L]
    rf = RandomForestClassifier(300, min_samples_leaf=20, class_weight="balanced_subsample", n_jobs=1, random_state=0).fit(np.nan_to_num(tr[C]), tr.y)
    hgb = model().fit(tr[C], tr.y)
    P = {"rf_mv": rf.predict_proba(np.nan_to_num(te[C]))[:, order(rf)], "hgb_mv": hgb.predict_proba(te[C])[:, order(hgb)]}
    for tag, cols in (("gru_HR", HRONLY), ("gru_mv", C)):
        P[tag] = sum(gru(cols, s) for s in range(GRU_STARTS)) / GRU_STARTS
    pickle.dump((te.y.values, te.group.values, P), open(os.path.join(E, f"psg_ensemble_{i}.pkl"), "wb"))


def report():
    parts = [pickle.load(open(f, "rb")) for f in sorted(glob.glob(os.path.join(E, "psg_ensemble_*.pkl")))]
    y = np.concatenate([p[0] for p in parts]); g = np.concatenate([p[1] for p in parts])
    P = {k: np.concatenate([p[2][k] for p in parts]) for k in parts[0][2]}
    mixes = {"rf_mv + gru_HR + gru_mv": ("rf_mv", "gru_HR", "gru_mv"), "gru_HR + gru_mv": ("gru_HR", "gru_mv")}
    P.update({n: sum(P[k] for k in ks) / len(ks) for n, ks in mixes.items()})
    print(f"{len(np.unique(g))} nights, PSG truth: deep {np.mean(y == 'D'):.2f} REM {np.mean(y == 'R'):.2f}")
    for name, pr in P.items():
        p = np.array(list(L))[pr.argmax(1)]
        per = [cohen_kappa_score(y[g == s], p[g == s]) for s in np.unique(g)]
        print(f"{name:26} kappa {cohen_kappa_score(y, p):.3f} median-night {np.median(per):.2f} | wake recall {np.mean(p[y == 'W'] == 'W'):.2f} "
              f"share D {np.mean(p == 'D'):.2f} R {np.mean(p == 'R'):.2f}")


if __name__ == "__main__":
    fold(int(sys.argv[2])) if sys.argv[1] == "fold" else report()
