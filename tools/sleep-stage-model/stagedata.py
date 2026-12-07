"""Data for the sleep stage model: features, the training sets and the watch's nights against Samsung.

Paths come from the environment (see README.md):
  SLEEP_EVAL_OUT  what OpenWatch's SleepDatasetEval wrote: minutes.csv and epochs.csv (sleep-accel through
                  the watch's MinuteAggregator) and watch-minutes.csv (the watch's own nights)
  DREAMT_COMPACT  DREAMT's nights compacted by dreamt_compact.py (S002.csv ...)
  HC_EXPORT       a Health Connect export (health_connect_export.db): Samsung Health's stages are the reference
  SLEEP_ZONE      the wearer's time zone, for the Health Connect nights' dates (default Europe/Berlin)
Labels: W, L (N1+N2), D (N3), R.
"""
import glob, os, sqlite3
import numpy as np, pandas as pd
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.metrics import cohen_kappa_score

E = os.environ.get("SLEEP_EVAL_OUT", "")
DREAMT = os.environ.get("DREAMT_COMPACT", "")
HC_EXPORT = os.environ.get("HC_EXPORT", "")
ZONE = os.environ.get("SLEEP_ZONE", "Europe/Berlin")


def features(g,on,key):
    g=g.sort_values("t").drop_duplicates("t").set_index("t")
    g=g.reindex(range(int(g.index.min()),int(g.index.max())+60,60))
    mv=g.movement.fillna(0); bpm=g.bpm.interpolate(limit_direction="both")
    f=pd.DataFrame(index=g.index)
    for w in (3,5,11,21,61):
        f[f"mv_c{w}"]=mv.rolling(w,center=True,min_periods=1).mean()
        f[f"mvmax_c{w}"]=mv.rolling(w,center=True,min_periods=1).max()
    for w in (10,30): f[f"mv_tr{w}"]=mv.rolling(w,min_periods=1).mean()
    zr=(g.zMax-g.zMin).fillna(0); zd=g.zDelta.fillna(0)
    for w in (5,11,31):
        f[f"zr_c{w}"]=zr.rolling(w,center=True,min_periods=1).max()
        f[f"zd_c{w}"]=zd.rolling(w,center=True,min_periods=1).median()
    night=bpm.loc[on:]
    med=night.median(); p10=night.quantile(.1); p90=night.quantile(.9); spread=max(3,p90-p10)
    f["hr_rel"]=(bpm-med)/spread; f["hr_rel_p10"]=(bpm-p10)/spread
    for w in (5,11,31):
        f[f"hr_c{w}"]=((bpm.rolling(w,center=True,min_periods=1).mean())-med)/spread
        f[f"hrsd_c{w}"]=bpm.rolling(w,center=True,min_periods=2).std().fillna(0)/spread
    f["hr_dog"]=(bpm.rolling(5,center=True,min_periods=1).mean()-bpm.rolling(21,center=True,min_periods=1).mean())/spread
    f["hr_dog_sd"]=f.hr_dog.rolling(11,center=True,min_periods=2).std().fillna(0)
    f["hrsd_in"]=g.hrSd.fillna(0)/spread
    f["hr_slope"]=bpm.diff(10).fillna(0)/spread
    f["since_onset_h"]=(f.index-on)/3600.0
    f["key"]=key
    return f.reset_index().rename(columns={"index":"t"})


T4={0:"W",1:"L",2:"L",3:"D",4:"D",5:"R"}
def lab():
    m=pd.read_csv(os.path.join(E,"minutes.csv")); ep=pd.read_csv(os.path.join(E,"epochs.csv")); ep=ep[(ep.truth>=0)&(ep.variant=="FULL")].copy()
    ep["y"]=ep.truth.map(T4); ep["p"]=ep.pred.replace("U","W")
    onset=ep[ep.p!="W"].groupby("subject").t.min()
    F=pd.concat(features(g.rename(columns={"subject":"key"}),onset.get(s,0),s) for s,g in m.groupby("subject"))
    ep["t"]=(ep.t//60)*60
    D=ep.merge(F,left_on=["subject","t"],right_on=["key","t"])
    D["group"]=D.subject.astype(str); return D
def watch():
    db=sqlite3.connect(HC_EXPORT)
    st=pd.read_sql("""select t.stage_start_time/1000 a, t.stage_end_time/1000 b, t.stage_type k from sleep_session_record_table s
     join application_info_table p on p.row_id=s.app_info_id join sleep_stages_table t on t.parent_key=s.row_id
     where p.package_name='com.sec.android.app.shealth' order by t.stage_start_time""",db)
    HC={1:"W",3:"W",7:"W",4:"L",5:"D",6:"R"}
    w=pd.read_csv(os.path.join(E,"watch-minutes.csv")); parts=[]
    for night,g in w.groupby("night"):
        on=g.onset.iloc[0]; end=g.end.iloc[0]
        f=features(g.rename(columns={"night":"key"}).assign(t=g.t-on),0,night); f["t"]=f.t+on
        g=g.merge(f,on="t",suffixes=("","_f")); g=g[(g.t>=on)&(g.t<end)].copy()
        idx=np.searchsorted(st.a.values,g.t.values+30,side="right")-1
        ok=(idx>=0)&(g.t.values+30<st.b.values[np.clip(idx,0,None)])
        g["y"]=[HC.get(int(st.k.values[i])) if o else None for i,o in zip(idx,ok)]
        g["cur"]=g.current.map({"AWAKE":"W","LIGHT":"L","DEEP":"D","REM":"R"})
        parts.append(g[g.y.notna()&g.cur.notna()])
    A=pd.concat(parts); A["group"]=A.night; return A

def cols_of(D): return [c for c in D.columns if c.startswith(("mv","zr","zd","hr_","hrsd","since")) and not c.endswith("_f")]


D4 = {"W": "W", "N1": "L", "N2": "L", "N3": "D", "R": "R"}

def features_na(g, on, key):
    """features(), but a source without motion keeps its motion features missing instead of zero."""
    f = features(g, on, key)
    if g.movement.isna().all():
        for c in f.columns:
            if c.startswith(("mv", "zr", "zd")):
                f[c] = np.nan
    return f

def dreamt():
    parts = []
    for path in sorted(glob.glob(os.path.join(DREAMT, "S*.csv"))):
        if path.endswith(".ibi.csv"):
            continue
        s = os.path.basename(path)[:-4]
        r = pd.read_csv(path, usecols=["TIMESTAMP", "HR", "Sleep_Stage"])
        r["m"] = (r.TIMESTAMP // 60).astype(int) * 60
        # the watch's cadence: one heart rate every 10 s
        hr = r[r.HR.notna()].copy(); hr["slot"] = (hr.TIMESTAMP // 10).astype(int)
        hr = hr.groupby("slot").first()
        M = hr.groupby("m").HR.agg(["mean", "std"]).rename(columns={"mean": "bpm", "std": "hrSd"})
        lab_ = r.groupby("m").Sleep_Stage.agg(lambda x: x.iloc[len(x) // 2])
        g = M.join(lab_, how="outer").reset_index().rename(columns={"m": "t"})
        for c in ("movement", "zDelta", "zMin", "zMax"):
            g[c] = np.nan
        lights_off = g[g.Sleep_Stage != "P"].t.min()       # the PSG's own start, as sleep-accel's
        f = features_na(g.assign(key=s), lights_off, s)
        g = g.merge(f, on="t")
        g["y"] = g.Sleep_Stage.map(D4)
        g = g[g.y.notna() & (g.t >= lights_off)]
        g["group"] = "dreamt-" + s
        parts.append(g)
    return pd.concat(parts) if parts else pd.DataFrame()

def rank_hr(D, cols):
    D = D.copy()
    for c in cols:
        D[c] = D[c].round(6).groupby(D["group"]).rank(pct=True)   # rounded: rolling-window float noise must not break ties
    return D

def report(name, y, p, groups):
    ks = [cohen_kappa_score(y[groups == g], p[groups == g]) for g in np.unique(groups)]
    rec = {k: np.mean(p[y == k] == k) for k in "WLDR"}
    sh = {k: np.mean(p == k) for k in "WLDR"}
    print(f"{name:40} kappa {cohen_kappa_score(y, p):.3f} median-night {np.median(ks):.2f} ({len(ks)}) | "
          f"recall W {rec['W']:.2f} L {rec['L']:.2f} D {rec['D']:.2f} R {rec['R']:.2f} | share D {sh['D']:.2f} R {sh['R']:.2f}")

def model():
    return HistGradientBoostingClassifier(max_iter=200, learning_rate=0.05, max_leaf_nodes=15,
                                          class_weight="balanced", random_state=0)


def hc_nights():
    db=sqlite3.connect(HC_EXPORT)
    q=lambda s: pd.read_sql(s,db)
    hr=q("""select distinct x.epoch_millis/1000 t, x.beats_per_minute bpm from heart_rate_record_series_table x join heart_rate_record_table r on r.row_id=x.parent_key
     join application_info_table p on p.row_id=r.app_info_id where p.package_name like 'tech.mmarca.openwatch%'""").groupby("t").bpm.mean().reset_index()
    hr["m"]=(hr.t//60)*60
    M=hr.groupby("m").bpm.agg(["mean","std","count"]).reset_index().rename(columns={"m":"t","mean":"bpm","std":"hrSd"})
    def sessions(pkg_like):
        s=q(f"""select s.row_id id, s.start_time/1000 a, s.end_time/1000 b, p.package_name pk from sleep_session_record_table s join application_info_table p on p.row_id=s.app_info_id where p.package_name like '{pkg_like}'""")
        st=q(f"""select t.parent_key id, t.stage_start_time/1000 a, t.stage_end_time/1000 b, t.stage_type k from sleep_stages_table t where t.parent_key in (select s.row_id from sleep_session_record_table s join application_info_table p on p.row_id=s.app_info_id where p.package_name like '{pkg_like}')""")
        return s, st.sort_values("a")
    ow, ow_st=sessions("tech.mmarca.openwatch%"); sam, sam_st=sessions("com.sec.android.app.shealth")
    HC={1:"W",3:"W",7:"W",4:"L",5:"D",6:"R"}
    def label(st,t):
        i=np.searchsorted(st.a.values,t,side="right")-1
        ok=(i>=0)&(t<st.b.values[np.clip(i,0,None)])
        return np.array([HC.get(int(st.k.values[j])) if o else None for j,o in zip(i,ok)],dtype=object)
    # one OpenWatch night per end date: the longest (debug preferred on ties)
    ow["night"]=pd.to_datetime(ow.b,unit="s").dt.tz_localize("UTC").dt.tz_convert(ZONE).dt.date.astype(str)
    ow["len"]=ow.b-ow.a
    nights=ow.sort_values("len").groupby("night").tail(1)
    parts=[]
    for _,n in nights.iterrows():
        g=M[(M.t>=n.a-3*3600)&(M.t<n.b+3600)].copy()
        if len(g)<120: continue
        for c in ("movement","zDelta","zMin","zMax"): g[c]=np.nan
        f=features(g.assign(key=n.night).assign(t=g.t-n.a),0,n.night); f["t"]=f.t+n.a
        g=g.merge(f,on="t",suffixes=("","_f")); g=g[(g.t>=n.a)&(g.t<n.b)].copy()
        g["y"]=label(sam_st,g.t.values+30); g["cur"]=label(ow_st[ow_st.id==n.id],g.t.values+30)
        g["night"]=n.night; g["group"]=n.night
        parts.append(g[g.y.notna()])
    H=pd.concat(parts)
    return H[H.cur.notna()]
