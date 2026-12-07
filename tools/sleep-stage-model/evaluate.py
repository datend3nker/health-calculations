"""Compares the rule-based estimator with tree models trained on the lab sets, on the watch's nights against Samsung.

  python evaluate.py dev 2026-12-04    the watch nights up to that date: for choosing settings, run as often as needed
  python evaluate.py val 2026-12-04    the nights after it, and the Health Connect nights: once per final choice

Train: sleep-accel (movement and heart rate) alone, and with DREAMT (heart rate only). See README.md.
"""
import sys
import pandas as pd
from stagedata import lab, dreamt, watch, hc_nights, cols_of, rank_hr, report, model


def main(split, last_dev_night):
    SA = lab()
    DR = dreamt()
    W = watch()
    W = W[W.night <= last_dev_night] if split == "dev" else W[W.night > last_dev_night]
    C = cols_of(W)
    HR = [c for c in C if c.startswith(("hr", "hrsd"))]
    full, hronly = C, HR + ["since_onset_h"]
    print(f"[train: sleep-accel {SA.group.nunique()} nights, DREAMT {DR.group.nunique() if len(DR) else 0} nights | {split}: {sorted(W.night.unique())}]")

    train = {
        "sleep-accel": rank_hr(SA, HR),
        "sleep-accel + DREAMT": rank_hr(pd.concat([SA, DR]) if len(DR) else SA, HR),
    }
    Wr = rank_hr(W, HR)
    y, g = W.y.values, W.group.values
    report("current estimator (movement + HR)", y, W.cur.values, g)
    for tn, T in train.items():
        report(f"{tn}: movement + HR", y, model().fit(T[full], T.y).predict(Wr[full]), g)
        report(f"{tn}: HR only", y, model().fit(T[hronly], T.y).predict(Wr[hronly]), g)

    if split == "val":
        H = hc_nights()
        Hr = rank_hr(H, HR)
        print(f"[Health Connect nights: {H.night.nunique()}, HR only, OpenWatch nights as written vs Samsung]")
        report("OpenWatch as written", H.y.values, H.cur.values, H.group.values)
        for tn, T in train.items():
            report(f"{tn}: HR only", H.y.values, model().fit(T[hronly], T.y).predict(Hr[hronly]), H.group.values)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
