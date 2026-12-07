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

## Last export

Against Samsung Health's stages on one Galaxy Watch (Cohen's kappa, 4 stages):

| | Rules | Trees |
|---|---|---|
| Motion, nights 12-01..04 (dev) | 0.29 | 0.48 |
| Motion, nights 12-05..07 (held out) | 0.28 | 0.48 |
| Heart, 28 Health Connect nights (11-08..12-07) | 0.30 | 0.40 |
