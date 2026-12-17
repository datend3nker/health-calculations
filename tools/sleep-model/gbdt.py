"""Sleep stage model on SM lines: LightGBM per minute + HMM/Viterbi smoothing, 5-fold CV by subject (a degraded copy stays with its source).

Compared on the same minutes and metrics with the production estimator's default predictions
(exported by the Kotlin trainer to <kt>/<SID>.kt).

usage: gbdt.py <sm dir> <kt dir> [--causal] [--nowin]
  --causal  trailing windows and running baselines only (what a live classifier could see)
  --nowin   no features from the production SPT window
"""
import os
import sys

import lightgbm as lgb
import numpy as np
import pandas as pd

TRUTH = {"W": 0, "P": 0, "N1": 1, "N2": 1, "N3": 2, "R": 3}
NAMES = ["W", "L", "D", "R"]
CAUSAL = "--causal" in sys.argv
NOWIN = "--nowin" in sys.argv
NORM = "--norm" in sys.argv
BALANCE = "--balance" in sys.argv  # every dataset weighs the same in training
SEED = 7
# Datasets that are one wearer's nights (the own watch): all of them stay in one fold. Named on the command line.
ONE_WEARER = {sys.argv[i + 1] for i, a in enumerate(sys.argv) if a == "--one-wearer" and i + 1 < len(sys.argv)}


def group(s):
    """The person a night belongs to: a degraded copy <ds>__<tag> is its source's subject, so it shares the group."""
    base = s.ds.split("__")[0]
    return base if base in ONE_WEARER else (base, s.id)


def folds_by_group(subs, k):
    """k folds that never split a person, a degraded copy of a night, or one wearer's nights across two folds."""
    keys = sorted({group(s) for s in subs}, key=str)
    order = np.random.default_rng(SEED).permutation(len(keys))
    fold_of = {keys[i]: n % k for n, i in enumerate(order)}
    folds = [[] for _ in range(k)]
    for s in subs:
        folds[fold_of[group(s)]].append(s)
    return folds


def load(sm_dir, kt_dir, sid):
    rows = []
    for line in open(os.path.join(sm_dir, sid + ".sm")):
        f = line.split()
        if not f or f[0] != "SM":
            continue
        v = [np.nan if x == "-" else float(x) for x in f[5:19]]
        # not worn: on the charger or off the body (the watch's own flags), or the screen in use
        notworn = int(f[4]) & 3 != 0
        rows.append([int(f[1]) // 60000 * 60000, float(notworn), float(f[2] == "A")] + v)
    df = pd.DataFrame(rows, columns=["ms", "notworn", "screen", "n", "mv10", "bpm", "hsd10", "hn", "mx", "my", "mz", "sx", "sy", "sz", "zmin", "zmax", "zd10"])
    df = df.drop_duplicates("ms").set_index("ms")
    full = np.arange(df.index.min(), df.index.max() + 60000, 60000)
    df = df.reindex(full)
    lab = {}
    for line in open(os.path.join(sm_dir, sid + ".lab")):
        a = line.split()
        if len(a) == 2 and a[1] in TRUTH:
            lab[int(a[0])] = TRUTH[a[1]]
    df["y"] = [lab.get(m, -1) for m in df.index]
    tp = os.path.join(sm_dir, sid + ".tmp")
    tmp = dict((int(a), float(b)) for a, b in (l.split() for l in open(tp))) if os.path.exists(tp) else {}
    df["tmp"] = [tmp.get(m, np.nan) for m in df.index]
    kt = open(os.path.join(kt_dir, sid + ".kt")).read().split("\n")
    on, end = (int(x) for x in kt[0].split()[1:3])
    kp = {int(a): int(b) for a, b in (l.split() for l in kt[1:] if l.strip())}
    df["kt"] = [kp.get(m, 0) for m in df.index]
    df.attrs["win"] = (on, end)
    return df


def roll(s, w, fn):
    r = s.rolling(w, center=not CAUSAL, min_periods=1)
    return getattr(r, fn)()


def features(df):
    df = df.copy()
    nw = df.notworn > 0  # a watch off the wrist measures nothing about sleep: every signal unknown
    df.loc[nw, ["n", "mv10", "bpm", "hsd10", "mx", "my", "mz", "sx", "sy", "sz", "zmin", "zmax", "zd10", "tmp"]] = np.nan
    df.loc[nw, "n"] = 0
    X = pd.DataFrame(index=df.index)
    mv = df.mv10 / 10
    hr = df.bpm.interpolate(limit=10, limit_area="inside")  # bridge short dropouts only; a long gap stays unknown
    zd = df.zd10 / 10
    zr = df.zmax - df.zmin
    sdm = np.sqrt(df.sx ** 2 + df.sy ** 2 + df.sz ** 2)
    ang = np.degrees(np.arctan2(df.mz, np.sqrt(df.mx ** 2 + df.my ** 2)))
    noacc = df.n == 0  # no accelerometer sample this minute: movement unknown, not still
    mv, zd, zr, sdm, ang = (v.mask(noacc) for v in (mv, zd, zr, sdm, ang))
    mv_raw = mv
    if NORM:  # device-independent: each movement series as its rank within the night
        rk = (lambda v: v.expanding(min_periods=1).rank(pct=True)) if CAUSAL else (lambda v: v.rank(pct=True))
        mv, zd, sdm = rk(mv), rk(zd), rk(sdm)
    if CAUSAL:
        base = hr.expanding(min_periods=1).quantile(0.1)
        scale = (hr.expanding(min_periods=1).quantile(0.75) - hr.expanding(min_periods=1).quantile(0.25)).clip(lower=2)
    else:
        base = hr.quantile(0.1)
        scale = max(hr.quantile(0.75) - hr.quantile(0.25), 2)
    hrel = (hr - base) / scale
    X["mv"], X["hrel"], X["hsd"], X["zd"], X["zr"], X["sdm"], X["ang"] = mv, hrel, df.hsd10 / 10, zd, zr, sdm, ang
    X["dang"] = ang.diff().abs()
    for w in (3, 5, 11, 21, 41, 81):
        X[f"mv_mean{w}"] = roll(mv, w, "mean")
        X[f"mv_max{w}"] = roll(mv, w, "max")
        X[f"zd_mean{w}"] = roll(zd, w, "mean")
        X[f"sdm_mean{w}"] = roll(sdm, w, "mean")
        X[f"hrel_mean{w}"] = roll(hrel, w, "mean")
        X[f"hrel_sd{w}"] = roll(hrel, w, "std")
        X[f"hsd_mean{w}"] = roll(X.hsd, w, "mean")
        X[f"still{w}"] = roll((mv_raw < 0.5).astype(float).mask(mv_raw.isna()), w, "mean")
    X["hr_dev_5_61"] = X.hrel_mean5 - roll(hrel, 61, "mean")
    X["hr_dev_11_121"] = X.hrel_mean11 - roll(hrel, 121, "mean")
    # skin temperature: its level against the night's, and its trend (the wrist warms as sleep comes)
    tmp = df.tmp.interpolate(limit=10, limit_area="inside")
    tbase = tmp.expanding(min_periods=1).median() if CAUSAL else tmp.median()
    X["trel"] = tmp - tbase
    for w in (11, 41):
        X[f"trel_mean{w}"] = roll(X.trel, w, "mean")
    X["tslope10"] = tmp - tmp.shift(10)
    X["tslope30"] = tmp - tmp.shift(30)
    if not CAUSAL:
        X["tslope_f30"] = tmp.shift(-30) - tmp
    # minutes since the last movement burst, both directions offline
    burst = (mv_raw > 3).to_numpy()
    since = np.zeros(len(burst)); c = 999
    for i, b in enumerate(burst):
        c = 0 if b else c + 1; since[i] = min(c, 240)
    X["since_move"] = since
    if not CAUSAL:
        until = np.zeros(len(burst)); c = 999
        for i in range(len(burst) - 1, -1, -1):
            c = 0 if burst[i] else c + 1; until[i] = min(c, 240)
        X["until_move"] = until
    # no position in the recording: DREAMT starts at lights out, the watch's grid spans 20 hours
    if not NOWIN and not CAUSAL:
        on, end = df.attrs["win"]
        ms = df.index.to_numpy()
        if on > 0:
            X["t_on"] = (ms - on) / 60000
            X["t_end"] = (end - ms) / 60000
            X["inwin"] = ((ms >= on) & (ms < end)).astype(float)
            X["frac_win"] = (ms - on) / max(end - on, 60000)
        else:
            X["t_on"] = X["t_end"] = X["inwin"] = X["frac_win"] = np.nan
    return X


def kappa(t, p, k):
    cm = np.zeros((k, k))
    np.add.at(cm, (t, p), 1)
    n = cm.sum()
    if n == 0:
        return 0.0
    po = np.trace(cm) / n
    pe = (cm.sum(1) * cm.sum(0)).sum() / n / n
    return 0.0 if pe >= 1 else (po - pe) / (1 - pe)


def viterbi(logp, logT, alpha):
    n, k = logp.shape
    d = alpha * logp[0]; back = np.zeros((n, k), int)
    for i in range(1, n):
        s = d[:, None] + logT
        back[i] = s.argmax(0)
        d = s.max(0) + alpha * logp[i]
    path = np.zeros(n, int); path[-1] = d.argmax()
    for i in range(n - 1, 0, -1):
        path[i - 1] = back[i, path[i]]
    return path


def transitions(subs):
    T = np.ones((4, 4))
    for s in subs:
        y = s.y.to_numpy()
        for a, b in zip(y[:-1], y[1:]):
            if a >= 0 and b >= 0:
                T[a, b] += 1
    return np.log(T / T.sum(1, keepdims=True))


PARAMS = dict(objective="multiclass", num_class=4, learning_rate=0.03, num_leaves=15, min_data_in_leaf=100,
              feature_fraction=0.7, bagging_fraction=0.8, bagging_freq=1, lambda_l2=1.0, verbose=-1,
              num_threads=os.cpu_count(), seed=SEED)
ROUNDS = 500


def train(subs):
    X = pd.concat([s.X for s in subs]); y = np.concatenate([s.y.to_numpy() for s in subs])
    m = y >= 0
    freq = np.bincount(y[m], minlength=4) / m.sum()
    w = (1 / freq[y[m]]) ** 0.5
    if BALANCE:
        n = {}
        for s in subs:
            n[s.ds] = n.get(s.ds, 0) + len(s.X)
        per_row = np.concatenate([np.full(len(s.X), 1.0 / n[s.ds]) for s in subs])[m]
        w = w * per_row / per_row.mean()
    model = lgb.train(PARAMS, lgb.Dataset(X[m], y[m], weight=w), ROUNDS)
    return model, freq


def decode(model, freq, s, logT, alpha):
    p = model.predict(s.X)
    if alpha is None:
        return p.argmax(1)
    if CAUSAL:  # forward filtering only, no look-ahead
        return forward_argmax(np.log(p + 1e-9), logT, alpha)
    return viterbi(np.log(p + 1e-9), logT, alpha)


def forward_argmax(logp, logT, alpha):
    n, k = logp.shape
    a = alpha * logp[0]; out = np.zeros(n, int); out[0] = a.argmax()
    for i in range(1, n):
        a = np.logaddexp.reduce(a[:, None] + logT, axis=0) + alpha * logp[i]
        a -= np.logaddexp.reduce(a); out[i] = a.argmax()
    return out


def score(subs, preds):
    sw, st, tst = [], [], []
    T, P = [], []
    for s, p in zip(subs, preds):
        y = s.y.to_numpy(); m = y >= 0
        t, q = y[m], p[m]
        sw.append(kappa((t > 0).astype(int), (q > 0).astype(int), 2)); st.append(kappa(t, q, 4))
        tst.append(abs((q > 0).sum() - (t > 0).sum()))
        T.append(t); P.append(q)
    T = np.concatenate(T); P = np.concatenate(P)
    f1 = []
    for c in range(4):
        tp = ((T == c) & (P == c)).sum(); pr = tp / max((P == c).sum(), 1); rc = tp / max((T == c).sum(), 1)
        f1.append(0 if tp == 0 else 2 * pr * rc / (pr + rc))
    rec = [((T == c) & (P == c)).sum() / max((T == c).sum(), 1) for c in range(4)]
    return dict(sw=np.mean(sw), st=np.mean(st), tst=np.mean(tst), mf1=np.mean(f1), f1=f1, rec=rec,
                ptrue=np.bincount(T, minlength=4) / len(T), ppred=np.bincount(P, minlength=4) / len(P))


def show(tag, r):
    print(f"{tag:<26} SWkappa={r['sw']:.3f} 4stageKappa={r['st']:.3f} macroF1={r['mf1']:.3f} TSTerr={r['tst']:5.1f}min  "
          f"F1 W/L/D/R={'/'.join(f'{x:.2f}' for x in r['f1'])}  recall={'/'.join(f'{x:.2f}' for x in r['rec'])}  "
          f"share true={'/'.join(f'{x:.2f}' for x in r['ptrue'])} pred={'/'.join(f'{x:.2f}' for x in r['ppred'])}")


class S:
    pass


def load_all(sm_dir, kt_dir):
    subs = []
    for sid in sorted(f[:-3] for f in os.listdir(sm_dir) if f.endswith(".sm")):
        df = load(sm_dir, kt_dir, sid)
        s = S(); s.id = sid; s.ds = os.path.basename(os.path.normpath(sm_dir)); s.y = df.y; s.kt = df.kt.to_numpy(); s.X = features(df)
        s.awake = ((df.notworn > 0) | (df.screen > 0)).to_numpy(); subs.append(s)
    return subs


def override(subs, preds):
    """Not worn or the screen in use is awake, whatever the model says (the watch's own evidence)."""
    return [np.where(getattr(s, "awake", np.zeros(len(p), bool)), 0, p) for s, p in zip(subs, preds)]


def evaluate(model, fr, test_subs, tag):
    show(f"production default [{tag}]", score(test_subs, [s.kt for s in test_subs]))
    g = override(test_subs, [decode(model, fr, s, None, None) for s in test_subs])
    show(f"gbdt [{tag}]", score(test_subs, g))
    # hybrid: the GBDT says asleep or awake, the hand model names the stage (light where it said awake)
    show(f"hybrid [{tag}]", score(test_subs, [np.where(p == 0, 0, np.where(s.kt == 0, 1, s.kt)) for p, s in zip(g, test_subs)]))


def cross(train_subs, test_subs, tag):
    """Train on one dataset, test on another: no subject and no device in common."""
    evaluate(*train(train_subs), test_subs, tag)


def dataset_classifier(subs):
    """How well the features tell the datasets apart (by subject, 5-fold): a device fingerprint."""
    names = sorted({s.ds for s in subs})
    folds = folds_by_group(subs, 5)
    hit = tot = 0
    for k in range(5):
        te = folds[k]; tr = [s for j in range(5) if j != k for s in folds[j]]
        X = pd.concat([s.X for s in tr]); y = np.concatenate([[names.index(s.ds)] * len(s.X) for s in tr])
        m = lgb.train(dict(objective="multiclass", num_class=len(names), verbose=-1, num_leaves=15, seed=SEED), lgb.Dataset(X, y), 100)
        for s in te:
            hit += int(m.predict(s.X).mean(0).argmax() == names.index(s.ds)); tot += 1
    print(f"dataset classifier: {hit}/{tot} nights assigned to the right dataset (chance {1/len(names):.2f})")


def main():
    sm_dir, kt_dir = sys.argv[1], sys.argv[2]
    subs = load_all(sm_dir, kt_dir)
    print(f"subjects {len(subs)} features {subs[0].X.shape[1]} causal={CAUSAL} nowin={NOWIN}")
    for i, a in enumerate(sys.argv):
        if a == "--pool":
            subs = subs + load_all(sys.argv[i + 1], sys.argv[i + 2])
    print(f"pooled subjects {len(subs)} norm={NORM}")
    tests = [(sys.argv[i + 1], sys.argv[i + 2]) for i, a in enumerate(sys.argv) if a == "--test"]
    if tests:  # train once on everything pooled, then test each set
        model, fr = train(subs)
        for sm, kt in tests:
            evaluate(model, fr, load_all(sm, kt), os.path.basename(os.path.normpath(sm)))
        return
    if "--dsclf" in sys.argv:
        return dataset_classifier(subs)
    if "--lodo" in sys.argv:
        extra = []  # training-only datasets (no heart rate, not the target device)
        for i, a in enumerate(sys.argv):
            if a == "--extra":
                extra += load_all(sys.argv[i + 1], sys.argv[i + 2])
        base = lambda ds: ds.split("__")[0]  # a degraded copy <ds>__<tag> shares its source's subjects
        rand = lambda ds: "__rand" in ds     # random-combination copies: training only
        noaug = "--noaug" in sys.argv
        for g in sorted({base(s.ds) for s in subs}):
            tr = [s for s in subs if base(s.ds) != g and not (noaug and "__" in s.ds)] + extra
            model, fr = train(tr)
            for ds in sorted({s.ds for s in subs if base(s.ds) == g and not rand(s.ds)}):
                evaluate(model, fr, [s for s in subs if s.ds == ds], f"lodo {ds}")
        return
    folds = folds_by_group(subs, 5)
    show("production default", score(subs, [s.kt for s in subs]))
    out = {"raw": [], "hmm": []}; test_all = []
    alphas = [0.3, 0.5, 0.7, 1.0, 1.5]
    for k in range(5):
        test = folds[k]; train_ = [s for j in range(5) if j != k for s in folds[j]]
        # inner OOF on the training subjects to choose the HMM's emission weight
        inner = folds_by_group(train_, 4)
        oof = {a: [] for a in alphas}; ref = []
        logT = transitions(train_)
        for j in range(4):
            m, fr = train([s for i in range(4) if i != j for s in inner[i]])
            for s in inner[j]:
                ref.append(s)
                for a in alphas:
                    oof[a].append(decode(m, fr, s, logT, a))
        best = max(alphas, key=lambda a: score(ref, oof[a])["st"])
        model, fr = train(train_)
        for s in test:
            out["raw"].append(decode(model, fr, s, logT, None))
            out["hmm"].append(decode(model, fr, s, logT, best))
        test_all += test
        r = score(test, out["hmm"][-len(test):])
        print(f"fold {k}: alpha={best}  4stageKappa={r['st']:.3f}", file=sys.stderr)
    show("gbdt (held-out)", score(test_all, out["raw"]))
    show("gbdt+hmm (held-out)", score(test_all, out["hmm"]))
    for ds in sorted({s.ds for s in test_all}):
        sel = [i for i, s in enumerate(test_all) if s.ds == ds]
        sub = [test_all[i] for i in sel]
        show(f"production [{ds}]", score(sub, [s.kt for s in sub]))
        show(f"gbdt held-out [{ds}]", score(sub, [out["raw"][i] for i in sel]))
    model, _ = train(subs)
    imp = sorted(zip(model.feature_importance("gain"), subs[0].X.columns), reverse=True)[:15]
    print("top features:", ", ".join(f"{n}" for _, n in imp))


if __name__ == "__main__":
    main()
