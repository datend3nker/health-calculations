"""Train the sleep/wake trees of health-calculations' SleepWakeModel on the features Kotlin computes.

The features come from `sleep-trainer <sm dir> features <feat dir>` (SleepWakeFeatures in
health-calculations), so training and use see the same numbers. Labels come from the `.lab` files
beside the `.sm` files (W and P wake; N1 N2 N3 R sleep; - unscored).

usage:
  train_sleepwake.py lodo  <feat root> <sm root>               leave-one-dataset-out, sleep/wake only
  train_sleepwake.py write <feat root> <sm root> <out.kt> [--holdout <dataset>] [--fixture <out.txt>]
      [--pulse-fixture <out.txt>]

<feat root> holds one directory per dataset (sm, sm_walch, sm_nc, ...); a degraded copy is named
<dataset>__<tag> and shares its source's nights: `__rand*` copies are for training only, `__s-*`
copies are test scenarios. sm_watch* (the author's watch, Samsung's stages) never trains.
"""
import os
import sys

import lightgbm as lgb
import numpy as np
import pandas as pd

SEED = 7
ROUNDS = 300
PARAMS = dict(objective="binary", learning_rate=0.05, num_leaves=15, min_data_in_leaf=100, feature_fraction=0.7,
              bagging_fraction=0.8, bagging_freq=1, lambda_l2=1.0, verbose=-1, num_threads=os.cpu_count(), seed=SEED)
CHUNK = 60000  # characters per Kotlin string literal (the class file limit is 65535 bytes)

WINDOWS = (5, 11, 21, 41, 81)
# The feature columns derived from the accelerometer: what a pulse-only night has no values for.
ACC_FEATURES = {"mv", "zd", "zr", "sdm", "ang", "dang", "since_move", "until_move"} | {
    f"{name}{w}" for w in WINDOWS for name in ("mv_mean", "mv_max", "zd_mean", "sdm_mean", "still")
}


def base(ds):
    return ds.split("__")[0]


def load_night(feat_path, lab_path):
    cols = open(feat_path).readline().split()
    df = pd.read_csv(feat_path, sep=" ", na_values="nan", engine="c",
                     dtype={c: (np.int64 if c == "ms" else np.float32) for c in cols}).set_index("ms")
    lab = {}
    if os.path.exists(lab_path):
        for line in open(lab_path):
            t, st = line.split()
            lab[int(t) // 60000 * 60000] = -1 if st == "-" else int(st in ("W", "P"))  # P: DREAMT's preparation, awake
    y = np.array([lab.get(int(m), -1) for m in df.index])
    return df.drop(columns=["awake"]), df["awake"].to_numpy() > 0, y


def load_root(feat_root, sm_root):
    sets = {}
    for ds in sorted(os.listdir(feat_root)):
        nights = []
        for f in sorted(os.listdir(os.path.join(feat_root, ds))):
            sid = f[:-5]
            X, awake, y = load_night(os.path.join(feat_root, ds, f), os.path.join(sm_root, ds, sid + ".lab"))
            nights.append((sid, X, awake, y))
        sets[ds] = nights
        print(f"{ds}: {len(nights)} nights", flush=True)
    return sets


def train(nights):
    X = pd.concat([n[1] for n in nights]); y = np.concatenate([n[3] for n in nights])
    keep = y >= 0
    X, y = X[keep], y[keep]
    w = np.where(y == 1, (1 / y.mean()) ** 0.5, (1 / (1 - y.mean())) ** 0.5)
    return lgb.train(PARAMS, lgb.Dataset(X, y, weight=w), ROUNDS)


def predict(model, night):
    _, X, awake, _ = night
    return np.where(awake, 1, (model.predict(X) >= 0.5).astype(int))


def pulse_only(night):
    """The night as a watch without any accelerometer sees it: the movement columns NaN."""
    sid, X, awake, y = night
    X = X.copy()
    X[list(ACC_FEATURES & set(X.columns))] = np.nan
    return (sid, X, awake, y)


def kappa(a, b):
    po = np.mean(a == b); pe = sum(np.mean(a == k) * np.mean(b == k) for k in (0, 1))
    return (po - pe) / (1 - pe) if pe < 1 else 0.0


def report(tag, nights, preds):
    t = np.concatenate([n[3] for n in nights]); p = np.concatenate(preds); m = t >= 0
    tst = np.mean([abs(((n[3] >= 0) & (n[3] == 0)).sum() - ((n[3] >= 0) & (q == 0)).sum()) for n, q in zip(nights, preds)])
    print(f"{tag:32} SWkappa={kappa(t[m], p[m]):.3f} TSTerr={tst:5.1f}min", flush=True)


def trainable(sets, holdout=None):
    return [n for ds, ns in sets.items() for n in ns
            if not ds.startswith("sm_watch") and "__s-" not in ds and base(ds) != holdout]


def lodo(sets):
    for held in sorted({base(ds) for ds in sets if not ds.startswith("sm_watch")}):
        model = train(trainable(sets, held))
        for ds in sorted(d for d in sets if base(d) == held and "__rand" not in d):
            report(f"lodo {ds}", sets[ds], [predict(model, n) for n in sets[ds]])
    model = train(trainable(sets))
    for ds in sorted(d for d in sets if d.startswith("sm_watch")):
        report(ds, sets[ds], [predict(model, n) for n in sets[ds]])


def kotlin(models, names, out, note):
    """Write the generated trees file: one Kotlin string-array val per (name, model)."""
    arrays = []
    for name, model in models:
        trees = []
        for t in model.dump_model()["tree_info"]:
            feat, thr, dec, left, right, leaves = [], [], [], [], [], []

            def walk(node):
                if "leaf_value" in node:
                    leaves.append(node["leaf_value"]); return -len(leaves)
                i = len(feat)
                feat.append(names.index(node["split_feature"]) if isinstance(node["split_feature"], str) else node["split_feature"])
                thr.append(node["threshold"])
                missing = {"None": 0, "Zero": 1, "NaN": 2}[node["missing_type"]]
                dec.append((2 if node["default_left"] else 0) | (missing << 2))
                left.append(None); right.append(None)
                left[i] = walk(node["left_child"]); right[i] = walk(node["right_child"])
                return i

            root = walk(t["tree_structure"])
            if root < 0:
                feat, thr, dec, left, right = [], [], [], [], []
            else:
                left = [c if c >= 0 else c for c in left]
            fmt = lambda xs: ",".join(repr(float(x)) if isinstance(x, float) else str(x) for x in xs)
            trees.append("|".join([fmt(feat), fmt(thr), fmt(dec), fmt(left), fmt(right), fmt(leaves)]) + ";")
        text = "".join(trees)
        chunks = [text[i:i + CHUNK] for i in range(0, len(text), CHUNK)]
        arrays.append((name, chunks, len(trees), len(text)))
    with open(out, "w") as f:
        f.write("package tech.mmarca.healthcalculations.insights\n\n")
        f.write("// Generated by tools/sleep-model/train_sleepwake.py: do not edit; retrain instead.\n")
        f.write(f"// {note}\n")
        f.write("internal object SleepWakeModelTrees {\n")
        for name, chunks, n, size in arrays:
            f.write(f"    val {name}: Array<String> = arrayOf(\n")
            for c in chunks:
                f.write(f"        \"{c}\",\n")
            f.write("    )\n")
        f.write("}\n")
    for name, _, n, size in arrays:
        print(f"wrote {name}: {n} trees, {size} characters", flush=True)


def fixture(model, night, out):
    """Feature rows and LightGBM's wake probability of one night, for the Kotlin parity test."""
    _, X, _, _ = night
    rows = X.iloc[::3]
    raw = model.predict(rows)  # the probability, as SleepWakeModel.wakeProbabilities gives it
    with open(out, "w") as f:
        for (_, r), s in zip(rows.iterrows(), raw):
            f.write(" ".join("nan" if np.isnan(v) else repr(float(v)) for v in r.to_numpy()) + f" {float(s)!r}\n")
    print(f"wrote {out}: {len(rows)} rows")


def main():
    mode, feat_root, sm_root = sys.argv[1:4]
    sets = load_root(feat_root, sm_root)
    if mode == "lodo":
        return lodo(sets)
    out = sys.argv[4]
    holdout = sys.argv[sys.argv.index("--holdout") + 1] if "--holdout" in sys.argv else None
    nights = trainable(sets, holdout)
    used = sorted({base(ds) for ds in sets if not ds.startswith("sm_watch") and base(ds) != holdout})
    full = train(nights)
    pulse = train([pulse_only(n) for n in nights])
    kotlin([("Trees", full), ("TreesPulseOnly", pulse)], list(nights[0][1].columns), out,
           f"Trained on {', '.join(used)} and their __rand copies: {len(nights)} nights, {ROUNDS} rounds. "
           f"TreesPulseOnly is the same nights with the movement columns NaN (a night without accelerometer).")
    if "--fixture" in sys.argv:
        # a Walch night: that dataset is open (ODC-By), DREAMT's licence forbids passing its data on, and the watch nights are the author's own
        fixture(full, sets["sm_walch"][0], sys.argv[sys.argv.index("--fixture") + 1])
        if "--pulse-fixture" in sys.argv:
            fixture(pulse, pulse_only(sets["sm_walch"][0]), sys.argv[sys.argv.index("--pulse-fixture") + 1])


if __name__ == "__main__":
    main()
