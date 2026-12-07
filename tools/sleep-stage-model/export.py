"""python export.py OUT_DIR LAST_DEV_NIGHT

Trains the two shipped models and writes them, with a parity fixture, for health-calculations.

Out (in OUT):
  SleepStageTreesMotion.kt, SleepStageTreesHeart.kt   the trees as base64 constants
  sleep-stage-parity.csv                               a synthetic night, Python's features' inputs and its predictions
"""
import base64, struct, sys
import numpy as np, pandas as pd
from sklearn.ensemble import HistGradientBoostingClassifier
from stagedata import lab, dreamt, watch, hc_nights, features, cols_of, rank_hr, report
OUT = sys.argv[1]
LAST_DEV_NIGHT = sys.argv[2]   # the watch nights after it are the held-out ones
ITERS, LEAVES, LR = 60, 7, 0.05 * 200 / 60

SA = lab(); DR = dreamt(); W = watch()
C = cols_of(W)
HR = [c for c in C if c.startswith(("hr", "hrsd"))]
MOTION_COLS, HEART_COLS = C, HR + ["since_onset_h"]
print("motion features", MOTION_COLS)
print("heart features", HEART_COLS)

def fit(T, cols):
    return HistGradientBoostingClassifier(max_iter=ITERS, learning_rate=LR, max_leaf_nodes=LEAVES,
                                          class_weight="balanced", random_state=0).fit(T[cols], T.y)

motion = fit(rank_hr(pd.concat([SA, DR]), HR), MOTION_COLS)
heart = fit(rank_hr(SA, HR), HEART_COLS)
assert list(motion.classes_) == list(heart.classes_) == ["D", "L", "R", "W"]

def encode(m, n_features):
    """Header: classes, trees per class, features; baseline per class (f64). Then every tree in
    iteration-major, class-minor order, its nodes in pre-order: an inner node is
    [feature u8, missing-left u8, threshold f64, right u16] (its left child is the next node),
    a leaf is [0xFF, value f64]."""
    b = bytearray()
    b += struct.pack(">BHB", 4, len(m._predictors), n_features)
    for v in m._baseline_prediction.ravel():
        b += struct.pack(">d", float(v))
    for it in m._predictors:
        for tree in it:
            nodes = tree.nodes
            for i, n in enumerate(nodes):
                if n["is_leaf"]:
                    b += struct.pack(">Bd", 0xFF, float(n["value"]))
                else:
                    assert n["left"] == i + 1 and n["feature_idx"] < 0xFF and n["right"] < 0xFFFF
                    b += struct.pack(">BBdH", int(n["feature_idx"]), int(n["missing_go_to_left"]), float(n["num_threshold"]), int(n["right"]))
    return base64.b64encode(bytes(b)).decode()

def kotlin(name, blob, cols, training):
    lines = [blob[i:i + 120] for i in range(0, len(blob), 120)]
    body = " +\n".join(f'        "{l}"' for l in lines)
    feats = "\n".join(f" *  {i}. `{c}`" for i, c in enumerate(cols))
    return f'''package tech.mmarca.healthcalculations.insights

/**
 * Generated, do not edit: the trees of [SleepStageModel]'s {name.removeprefix("SleepStageTrees").lower()} model, trained on {training}.
 * {ITERS} rounds of 4 trees (one per class: deep, light, REM, awake), at most {LEAVES} leaves each.
 *
 * Features, in order:
{feats}
 */
internal object {name} {{
    const val DATA: String =
{body}
}}
'''

blobs = {
    "SleepStageTreesMotion": (encode(motion, len(MOTION_COLS)), MOTION_COLS,
                              "sleep-accel (Walch 2019, 31 nights, movement and heart rate) and DREAMT (Wang 2024, 100 nights, heart rate)"),
    "SleepStageTreesHeart": (encode(heart, len(HEART_COLS)), HEART_COLS,
                             "sleep-accel (Walch 2019, 31 nights)"),
}
for name, (blob, cols, training) in blobs.items():
    print(name, len(blob), "base64 chars")
    open(f"{OUT}/{name}.kt", "w").write(kotlin(name, blob, cols, training))

# Parity fixture: a synthetic night on a 900-minute grid, session minutes 120..660.
rs = np.random.RandomState(7)
n = 900; t = np.arange(n) * 60
bpm = 62 + 6 * np.sin(np.arange(n) / 37.0) + rs.randn(n) * 2
bpm[300:320] = np.nan; bpm[rs.rand(n) < 0.05] = np.nan
move = np.where(rs.rand(n) < 0.12, rs.exponential(6, n), 0.0); move[:100] = rs.exponential(10, 100)
zd = np.abs(rs.randn(n)) * np.where(move > 0, 3, 0.3)
zmin = -10 + rs.randn(n) * 5; zmax = zmin + np.abs(rs.randn(n)) * np.where(move > 0, 8, 1)
hrsd = np.where(np.isnan(bpm), np.nan, np.abs(rs.randn(n)) * 1.5)
absent = np.zeros(n, bool); absent[450:455] = True
onset, end = 120, 660
known = np.ones(end - onset, bool); known[200:210] = False      # a not-worn gap inside the night
g = pd.DataFrame(dict(t=t, movement=move, bpm=bpm, hrSd=hrsd, zDelta=zd, zMin=zmin, zMax=zmax))
g.loc[absent, ["movement", "bpm", "hrSd", "zDelta", "zMin", "zMax"]] = np.nan
for c in ["movement", "bpm", "hrSd", "zDelta", "zMin", "zMax"]:
    g[c] = g[c].round(3).astype(np.float32).astype(np.float64)   # the grid holds floats
inp = g[~absent].copy()
f = features(inp.assign(key="x").assign(t=inp.t - t[onset]), 0, "x")
f["t"] = f.t + t[onset]
f = f[(f.t >= t[onset]) & (f.t < t[end])].reset_index(drop=True)
f = f[known].copy(); f["group"] = "x"
f = rank_hr(f, HR)
pm = motion.predict(f[MOTION_COLS]); ph = heart.predict(f[HEART_COLS])
rm = motion._raw_predict(f[MOTION_COLS].values); rh = heart._raw_predict(f[HEART_COLS].values)
fix = g.copy(); fix["present"] = ~absent
fix["minute"] = np.arange(n)
fix["motion"] = ""; fix["heart"] = ""
idx = (f.t // 60).astype(int).values
fix.loc[idx, "motion"] = pm; fix.loc[idx, "heart"] = ph
for c in range(4):
    fix[f"motion_raw{c}"] = np.nan; fix.loc[idx, f"motion_raw{c}"] = rm[:, c]
    fix[f"heart_raw{c}"] = np.nan; fix.loc[idx, f"heart_raw{c}"] = rh[:, c]
fix["known"] = True; fix.loc[onset:end - 1, "known"] = known
fix.drop(columns=["t"]).to_csv(f"{OUT}/sleep-stage-parity.csv", index=False, float_format="%.9g", na_rep="")
print("fixture onset", onset, "end", end, "minutes", len(idx), "motion classes", pd.Series(pm).value_counts().to_dict())

# --- the shipped models, scored against Samsung: dev and val nights, and the Health Connect nights (heart only)
Wr = rank_hr(W, HR)
for split, sel in (("dev", W.night <= LAST_DEV_NIGHT), ("val", W.night > LAST_DEV_NIGHT)):
    s = sel.values
    report(f"shipped movement model, {split}", W.y.values[s], motion.predict(Wr[MOTION_COLS])[s], W.group.values[s])
    report(f"shipped heart model, {split}", W.y.values[s], heart.predict(Wr[HEART_COLS])[s], W.group.values[s])
    report(f"current estimator, {split}", W.y.values[s], W.cur.values[s], W.group.values[s])
H = hc_nights(); Hr = rank_hr(H, HR)
report("shipped heart model, HC nights", H.y.values, heart.predict(Hr[HEART_COLS]), H.group.values)
report("OpenWatch as written, HC nights", H.y.values, H.cur.values, H.group.values)
