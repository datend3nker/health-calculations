"""Nested CV HPO of the motion model against PSG (sleep-accel). Outer: 5 subject folds, scored only;
inner: 3 subject folds on the outer training people, choose settings. DREAMT (HR only) always trains.
Calibration: raw score + alpha*log(class prior) == a baseline shift in the exported trees."""
import os, sys, time, itertools, json, numpy as np, pandas as pd
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.model_selection import GroupKFold
from sklearn.metrics import cohen_kappa_score
from stagedata import lab, dreamt, cols_of, rank_hr
OUT = os.environ["SLEEP_EVAL_OUT"]
SA, DR = lab(), dreamt()
C = cols_of(SA); HR = [c for c in C if c.startswith(("hr", "hrsd"))]
SAr, DRr = rank_hr(SA, HR), rank_hr(DR, HR)
y, grp = SA.y.values, SA.group.values

SHIPPED = dict(it=60, lr=0.05 * 200 / 60, leaves=7, msl=20, l2=0.0)
GRID = [dict(it=it, lr=lr, leaves=lv, msl=m, l2=l2)
        for (it, lr), lv, m, l2 in itertools.product([(60, 0.167), (150, 0.07)], [7, 15], [20, 100], [0.0, 1.0])]
ALPHAS = [0.0, 0.25, 0.5, 0.75, 1.0]

def fit(T, h):
    return HistGradientBoostingClassifier(max_iter=h["it"], learning_rate=h["lr"], max_leaf_nodes=h["leaves"],
        min_samples_leaf=h["msl"], l2_regularization=h["l2"], class_weight="balanced", random_state=0).fit(T[C], T.y)

def predict(m, X, prior, alpha):
    raw = m.decision_function(X[C]) + alpha * np.log(prior)
    return m.classes_[raw.argmax(1)]

def prior_of(T): 
    f = T.y.value_counts(normalize=True); return None if f is None else f

def nights_mae(yt, p, g):
    out = {}
    for st in "DRW":
        t = pd.Series(yt == st).groupby(g).sum(); e = pd.Series(p == st).groupby(g).sum()
        d = e - t
        out[st] = (float(d.mean()), float(d.abs().mean()), float(t.mean()),
                   int((d > 0).sum()), float(d[d > 0].mean()) if (d > 0).any() else 0.0,
                   int((d < 0).sum()), float(d[d < 0].mean()) if (d < 0).any() else 0.0)
    return out

t0 = time.time()
outer = GroupKFold(5)
P = {"shipped": np.empty(len(SA), object), "tuned": np.empty(len(SA), object), "shipped+cal": np.empty(len(SA), object)}
chosen = []
for k, (tr, te) in enumerate(outer.split(SAr, y, grp)):
    O = SAr.iloc[tr]; inner = GroupKFold(3)
    scores = {}
    for i, h in enumerate(GRID):
        preds = {a: np.empty(len(O), object) for a in ALPHAS}
        for itr, ite in inner.split(O, O.y, O.group):
            T = pd.concat([O.iloc[itr], DRr]); m = fit(T, h); pr = np.array([T.y.value_counts(normalize=True)[c] for c in m.classes_])
            for a in ALPHAS: preds[a][ite] = predict(m, O.iloc[ite], pr, a)
        for a in ALPHAS: scores[(i, a)] = cohen_kappa_score(O.y.values, preds[a])
        print(f"  fold {k} config {i + 1}/{len(GRID)} best-alpha kappa {max(scores[(i, a)] for a in ALPHAS):.3f} ({time.time()-t0:.0f}s)", flush=True)
    (bi, ba), bk = max(scores.items(), key=lambda kv: kv[1])
    sa = max(ALPHAS, key=lambda a: scores.get((GRID.index(SHIPPED), a), -1)) if SHIPPED in GRID else None
    T = pd.concat([O, DRr])
    for name, h, a in (("tuned", GRID[bi], ba), ("shipped", SHIPPED, 0.0)):
        m = fit(T, h); pr = np.array([T.y.value_counts(normalize=True)[c] for c in m.classes_])
        P[name][te] = predict(m, SAr.iloc[te], pr, a)
        if name == "shipped":
            # calibration only, alpha chosen on inner folds for the shipped settings
            pa = {}
            for a in ALPHAS:
                pp = np.empty(len(O), object)
                for itr, ite in inner.split(O, O.y, O.group):
                    TT = pd.concat([O.iloc[itr], DRr]); mm = fit(TT, SHIPPED); prr = np.array([TT.y.value_counts(normalize=True)[c] for c in mm.classes_])
                    pp[ite] = predict(mm, O.iloc[ite], prr, a)
                pa[a] = cohen_kappa_score(O.y.values, pp)
            ca = max(pa, key=pa.get)
            P["shipped+cal"][te] = predict(m, SAr.iloc[te], pr, ca)
    chosen.append(dict(fold=k, **GRID[bi], alpha=ba, inner_kappa=round(bk, 3), cal_alpha_shipped=ca))
    print(f"fold {k}: {chosen[-1]}  ({time.time()-t0:.0f}s)", flush=True)

rng = np.random.default_rng(0); nights = np.unique(grp)
def ci(p):
    ks = [cohen_kappa_score(y[pick], p[pick]) for pick in
          (np.concatenate([np.flatnonzero(grp == n) for n in rng.choice(nights, len(nights))]) for _ in range(1000))]
    return np.percentile(ks, [2.5, 97.5])
res = {"rules": SA.p.values, **P}
for name, p in res.items():
    lo, hi = ci(p); mae = nights_mae(y, p, grp)
    print(f"{name:12} kappa {cohen_kappa_score(y, p):.3f} CI {lo:.2f}-{hi:.2f} median-night {np.median([cohen_kappa_score(y[grp == n], p[grp == n]) for n in nights]):.2f}")
    for s, (b, a, t, no, mo, nu, mu) in mae.items():
        print(f"   {s} PSG {t:.0f} | bias {b:+.0f} MAE {a:.0f} | over in {no} nights by {mo:+.0f} | under in {nu} nights by {mu:+.0f}")
pd.DataFrame({"group": grp, "y": y, **res}).to_csv(os.path.join(OUT, "hpo_predictions.csv"), index=False)
json.dump(chosen, open(os.path.join(OUT, "hpo_chosen.json"), "w"), indent=1)
