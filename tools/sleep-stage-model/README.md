# Sleep stage model

How `SleepStageTreesMotion.kt` and `SleepStageTreesHeart.kt` (in `src/main/.../insights`) are made,
and how to make them again on more data. This lives on the fork only; upstream does not ship a
model.

## What it is

Gradient-boosted trees (scikit-learn's `HistGradientBoostingClassifier`, 60 rounds, at most 7 leaves,
balanced classes) that give each worn minute of a night a stage: awake, light, deep or REM.
`SleepStageModel` evaluates them in plain Kotlin; the sleep window, sleep and wake and the wear
state stay the rules'. Two models:

| Model | Inputs | Trained on |
|---|---|---|
| Motion | movement, arm angle, heart rate, hours since onset | sleep-accel + DREAMT (DREAMT heart rate only) |
| Heart | heart rate, hours since onset | sleep-accel |

Each heart rate feature is ranked within the night, rounded to six decimals first, so a model
reads "high for this night" rather than beats per minute. DREAMT's movement is left out: the E4's
accelerometer scatters about ten times more than a watch's in deep sleep and reads as wake.

## Data (none of it in the repository)

| Set | What | Access |
|---|---|---|
| sleep-accel | Apple Watch acceleration and heart rate with PSG stages, 31 nights (Walch et al. 2019) | open, ODC-By, physionet.org/content/sleep-accel |
| DREAMT | Empatica E4 signals with PSG stages, 100 nights (Wang, Yang, Shetty & Dunn, v2.2.0) | PhysioNet restricted: sign the data use agreement |
| Health Connect export | the wearer's own nights and Samsung Health's stages | validation only, private |

## Steps

1. Python with `requirements.txt` (scikit-learn is pinned: the trees' layout is read from its internals).
2. sleep-accel and the watch's nights through the watch's own minute aggregation, in OpenWatch
   (`wear/recording-core`, `SleepDatasetEval`, skipped without these variables):

       SLEEP_ACCEL_DIR=... WATCH_SM_LINES=... SLEEP_EVAL_OUT=out ./gradlew :wear:recording-core:test --tests '*SleepDatasetEval*'

   `WATCH_SM_LINES` is the watch's `SM` lines, one per line, e.g.
   `sqlite3 metrics.db "select line from rows where metric='sm' order by time_ms"` on the watch's
   database (the debug app: `adb exec-out run-as <package> cat databases/metrics.db`).
3. DREAMT, compacted to the watch's 5 Hz on the way in: `fetch_dreamt.sh DREAMT_DIR BASE_URL`.
4. Compare and choose, then export:

       export SLEEP_EVAL_OUT=out DREAMT_COMPACT=DREAMT_DIR HC_EXPORT=health_connect_export.db
       python evaluate.py dev 2026-12-04     # nights up to the date: tune as often as needed
       python evaluate.py val 2026-12-04     # the nights after it and the Health Connect nights: once
       python export.py OUT 2026-12-04

   `export.py` writes both `SleepStageTrees*.kt` and `sleep-stage-parity.csv`, and prints the
   exported models' kappa against Samsung. Copy the first two to `src/main/.../insights`, the fixture to
   `src/test/resources`, and run `./gradlew check`: `SleepStageModelTest` holds the Kotlin to the Python.

## Checking a change against PSG

Two scripts score models against the sleep-accel PSG stages, never against Samsung. They read
the same `SLEEP_EVAL_OUT` and `DREAMT_COMPACT` as `evaluate.py`; DREAMT always trains and is never scored.

    python psg_loso.py   # rules, motion and heart model, leave one subject out, with bootstrap CIs and a Wilcoxon test per night
    python -u hpo.py     # nested cross-validation of the model's settings

`hpo.py` searches 16 settings (rounds and learning rate, leaves, minimum samples per leaf, L2)
and a calibration `alpha` (the score plus `alpha * log(class prior)`, which the exported trees
carry as a baseline shift). The outer loop (5 subject folds) only scores; the inner loop (3
subject folds on the outer training people) chooses. It prints kappa with a 95% bootstrap CI over
nights, the median night, and per stage the minutes a night is off, and writes
`hpo_predictions.csv` and `hpo_chosen.json` to `SLEEP_EVAL_OUT`. About 16 x 5 x 3 fits: an hour
on 8 cores. To try other settings, edit `GRID` and `ALPHAS` at its top.

The last run (2026-12-07) chose the same settings in every outer fold: 150 rounds, learning rate
0.07, 7 leaves, at least 100 minutes per leaf, L2 1.0, `alpha` 0.5.

## Last export

Against Samsung Health's stages on one Galaxy Watch (Cohen's kappa, 4 stages):

| | Rules | Trees |
|---|---|---|
| Motion, nights 12-01..04 (dev) | 0.29 | 0.48 |
| Motion, nights 12-05..07 (held out) | 0.28 | 0.48 |
| Heart, 28 Health Connect nights (11-08..12-07) | 0.30 | 0.40 |
