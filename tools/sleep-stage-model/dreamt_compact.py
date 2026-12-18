import sys, pandas as pd, numpy as np
# Compacts one DREAMT 64 Hz file to the watch's 5 Hz: the mean of every 0.2 s slot (a 5 Hz sensor
# low-passes; taking one sample of each slot would alias the E4's 1/64 g steps into fake movement).
src, dst = sys.argv[1], sys.argv[2]
acc = []; ibis = []
AGG = dict(TIMESTAMP=("TIMESTAMP", "first"), ACC_X=("ACC_X", "sum"), ACC_Y=("ACC_Y", "sum"), ACC_Z=("ACC_Z", "sum"),
           k=("k", "sum"), TEMP=("TEMP", "first"), HR=("HR", "first"), Sleep_Stage=("Sleep_Stage", "first"))
for ch in pd.read_csv(src, usecols=["TIMESTAMP", "ACC_X", "ACC_Y", "ACC_Z", "TEMP", "HR", "IBI", "Sleep_Stage"], chunksize=500_000):
    ch["slot"] = np.floor(ch.TIMESTAMP / 0.2).astype(np.int64)
    ch["k"] = 1
    acc.append(ch.groupby("slot").agg(**AGG))
    ibis.append(ch[ch.IBI.notna() & (ch.IBI.diff() != 0)][["TIMESTAMP", "IBI"]])
A = pd.concat(acc).groupby(level=0).agg(**AGG)  # a slot split across two chunks
for c in ("ACC_X", "ACC_Y", "ACC_Z"):
    A[c] = A[c] / A.k / 64.0  # E4: 1/64 g
A["IBI"] = np.nan
A.reset_index(drop=True)[["TIMESTAMP", "ACC_X", "ACC_Y", "ACC_Z", "TEMP", "HR", "IBI", "Sleep_Stage"]].to_csv(dst, index=False, float_format="%.4f")
base = dst.removesuffix(".part").removesuffix(".csv")
pd.concat(ibis).to_csv(base + ".ibi.csv", index=False, float_format="%.4f")
print(base, len(A), "rows", round((A.TIMESTAMP.iloc[-1] - A.TIMESTAMP.iloc[0]) / 3600, 2), "h")
