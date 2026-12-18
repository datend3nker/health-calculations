"""Rules vs the trees against PSG, leave one subject out (the model never saw the scored person)."""
import sys, numpy as np, pandas as pd
from sklearn.ensemble import HistGradientBoostingClassifier
from stagedata import lab, dreamt, cols_of, rank_hr, report
ITERS, LEAVES, LR = 60, 7, 0.05 * 200 / 60
def fit(T, cols):
    return HistGradientBoostingClassifier(max_iter=ITERS, learning_rate=LR, max_leaf_nodes=LEAVES,
                                          class_weight="balanced", random_state=0).fit(T[cols], T.y)
SA, DR = lab(), dreamt()
C = cols_of(SA); HR = [c for c in C if c.startswith(("hr", "hrsd"))]
MOT, HRT = C, HR + ["since_onset_h"]
SAr, DRr = rank_hr(SA, HR), rank_hr(DR, HR)
pm = np.empty(len(SA), object); ph = np.empty(len(SA), object)
for g in SA.group.unique():
    out = (SA.group == g).values
    pm[out] = fit(pd.concat([SAr[~out], DRr]), MOT).predict(SAr[out][MOT])
    ph[out] = fit(SAr[~out], HRT).predict(SAr[out][HRT])
y, grp = SA.y.values, SA.group.values
print(f"sleep-accel vs PSG, {SA.group.nunique()} nights, minutes {len(SA)}")
report("rules (current)", y, SA.p.values, grp)
report("motion model (LOSO)", y, pm, grp)
report("heart model (LOSO)", y, ph, grp)
print(f"DREAMT vs PSG, {DR.group.nunique()} nights (heart model trained on sleep-accel only, never saw DREAMT)")
report("heart model", DR.y.values, fit(SAr, HRT).predict(DRr[HRT]), DR.group.values)

# --- uncertainty: per-night kappa, bootstrap over nights, paired Wilcoxon
from sklearn.metrics import cohen_kappa_score
from scipy.stats import wilcoxon
rng = np.random.default_rng(0)
nights = np.unique(grp)
def per_night(p): return np.array([cohen_kappa_score(y[grp == n], p[grp == n]) for n in nights])
def boot(p):
    ks = []
    for _ in range(2000):
        pick = np.concatenate([np.flatnonzero(grp == n) for n in rng.choice(nights, len(nights))])
        ks.append(cohen_kappa_score(y[pick], p[pick]))
    return np.percentile(ks, [2.5, 97.5])
kr, km, kh = per_night(SA.p.values), per_night(pm), per_night(ph)
for name, p, k in (("rules", SA.p.values, kr), ("motion", pm, km), ("heart", ph, kh)):
    lo, hi = boot(p); print(f"{name:7} kappa {cohen_kappa_score(y, p):.3f}  95% CI {lo:.2f}-{hi:.2f}")
for name, k in (("motion", km), ("heart", kh)):
    d = k - kr
    print(f"{name} - rules per night: median {np.median(d):+.2f}, better in {np.sum(d > 0)}/{len(d)} nights, Wilcoxon p={wilcoxon(k, kr).pvalue:.1e}")
# minutes per night vs PSG (mean bias, minutes)
for st in "DRW":
    t = pd.Series(y == st).groupby(grp).sum()
    print(st, "PSG mean min", round(t.mean()), "| bias rules", round((pd.Series(SA.p.values == st).groupby(grp).sum() - t).mean()),
          "motion", round((pd.Series(pm == st).groupby(grp).sum() - t).mean()), "heart", round((pd.Series(ph == st).groupby(grp).sum() - t).mean()))
