# Sleep model: training and evaluation

These are the tools that trained `SleepWakeModel`, the per-minute sleep-or-wake classifier in `WearSleepEstimator`.
Its trees are generated into `src/main/kotlin/.../insights/SleepWakeModelTrees.kt`. Everything here runs offline,
on a desktop. Nothing in this folder is part of the library build or its tests.

## What the model is

- **Inputs:** `SleepWakeFeatures` (Kotlin) computes 56 features per minute from the watch's grid. They are rolling
  movement, arm-angle and heart-rate statistics over 5 to 81 minutes, the heart rate relative to the night's own
  level, minutes since and until the last movement burst, and the minute's place in the SPT window.
  - A missing signal is NaN, never zero. A heart-rate gap over 10 minutes stays unknown, and a minute without
    accelerometer samples has no movement.
  - Training reads the features that the Kotlin code wrote, through the trainer's `features` command, so the two
    cannot drift apart.
- **Model:** binary LightGBM with 300 trees, 15 leaves each and a learning rate of 0.03. Classes are weighted by
  √(1/frequency).
  - `SleepWakeModel` walks the trees in plain Kotlin: no dependency, and the same on the phone, the watch and in
    OpenVitals.
  - `SleepWakeModelTest` checks the Kotlin output against LightGBM's probabilities (`src/test/resources/sleepwake/parity.txt`).
- **Hard rules over the trees:**
  - A minute that is not worn (absent, charging, off the body, or not worn by `WearStateDetector`) is a gap.
  - A minute with the screen on (kind `A`) is wake.
- **Stages:** these are unchanged. `SleepStageEstimator` stages the sleep minutes that this model labels. We tried
  a 4-class GBDT and a BiGRU for the stages; both learned their training set's stage shares and did worse than the
  hand model on unseen devices (results below).
- **No SPT window:** if neither window detector finds one, the night is still estimated from the model's own sleep
  block, with source `SLEEP_WAKE`. This is the power-saving night, which used to give no session at all.

## Data

The data is not in the repository: the licences don't allow it, and it is large. The default root is `~/datasets`;
set `SLEEP_DATA` to use another.

| Set | Device | Nights | Signals | Licence | How to get it |
|---|---|---|---|---|---|
| DREAMT | Empatica E4 | 100 | ACC 32 Hz, HR, skin temperature, PSG | PhysioNet credentialed (do not redistribute) | `fetch_dreamt.sh` (HF mirror `bsaenz/dreamt`), then `extract_sm.py` |
| Walch 2019 | Apple Watch | 31 | ACC, HR, PSG | ODC-By | PhysioNet `sleep-accel`, then `extract_walch.py` |
| Newcastle 2015 | GENEActiv | 27 (of 28) | ACC 85.7 Hz, temperature, PSG, no HR | open (Newcastle Univ.) | `dataset_psgnewcastle2015`, then `extract_newcastle.py` |
| BIDSleep | various | ~380 | HR 5 s, ACC 50 Hz, Dreem labels | see dataset | `fetch_bidsleep.sh` (slow, resumable). **Not used yet.** |
| own watch | Galaxy Watch7 | 6 | the app's SM minutes, SK, Samsung stages as reference | private | `pull_watch.sh` (debug build, run-as), then `extract_watch.py` |

- **Format:** every extractor writes the watch's own wire format, `<id>.sm` (SM lines, spec v3 in OpenWatch
  `docs/engineering/sleep-minute-features.md`).
  - Alongside it come `<id>.lab` (`epochMillis stage`, stages W/P/N1/N2/N3/R/-) and, where the set has it,
    `<id>.tmp` (`epochMillis °C`).
  - Accelerometers are resampled to the watch's 6.4 Hz grid, and heart rate is thinned to one reading per 10 s, as
    the watch records it.
- **Degraded copies (`degrade.py`, `make_copies.sh`):** each set gets copies with signals taken away the way a
  Wear OS watch loses them.
  - Heart rate: gaps (40 to 180-minute blocks), short power-save gaps, or none.
  - Accelerometer: power-save gaps (half the night, 1 to 33-minute holes, partial minutes), or none.
  - Temperature: none.
  - `<set>__rand1..3` combine these at random and are **training only**. `<set>__s-*` are fixed test scenarios.
  - The patterns come from real nights of a Galaxy Watch7 (2026-12-03 was in power save).

## Pipeline

```sh
cd tools/sleep-model
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
../../gradlew -p trainer installDist          # the Kotlin trainer, built against this library
T=trainer/build/install/sleep-trainer/bin/sleep-trainer
D=${SLEEP_DATA:-~/datasets}

# 1. extract (once per set)
.venv/bin/python -I extract_sm.py $D/dreamt/data_64Hz $D/sm
.venv/bin/python -I extract_walch.py <walch dir> $D/sm_walch
.venv/bin/python -I extract_newcastle.py <newcastle dir> $D/sm_nc
# 2. degraded copies, and the production estimator's predictions (kt*) for each
./make_copies.sh
# 3. the model's inputs, computed by the library itself
for d in $D/sm*; do $T $d features $D/feat/$(basename $d); done
# 4. evaluate: leave one dataset out (its copies are held out with it)
.venv/bin/python -I train_sleepwake.py lodo $D/feat $D
# 5. train on everything and regenerate the trees and the parity fixture
.venv/bin/python -I train_sleepwake.py write $D/feat $D \
  ../../src/main/kotlin/tech/mmarca/healthcalculations/insights/SleepWakeModelTrees.kt \
  --fixture ../../src/test/resources/sleepwake/parity.txt
../../gradlew -p ../.. verifyCi
```

- **After changing features:** a change to `SleepWakeFeatures` means steps 3 to 5 again. The parity test fails until
  the trees are regenerated.
- **End-to-end check of the whole estimator:** run `$T <sm dir> export <out>`, then score with `gbdt.py`'s
  `score`/`show` against the `.lab` files.
- **Night plots:** `inspect_watch.py` draws a night's signals with every model's hypnogram.

## Beside the stage model

On the fork's `review` the stages come from `SleepStageModel` (`feat/sleep-stage-model`, its own trees and
scripts), not from the rules. This model only decides sleep or wake and the night's span; the stage model then
stages the minutes this model called asleep. The results below were measured with the rules' stages ("hybrid"); the
sleep/wake figures don't depend on that.

## Results (2026-12-08)

**Two corrections after a review (2026-12-17).** The figures below are leave-one-dataset-out, which keeps a dataset's degraded copies with it, so the
split did not leak into them. But `gbdt.py`'s default 5-fold run and `--dsclf` cut the pooled nights one by one, so a degraded copy of a night could
train a model tested on that night; they now split by person (`--one-wearer <set>` keeps one wearer's nights in one fold). And `degrade.py` scaled the
already normalised movement of a partial minute by its sample count, which made those minutes too still; it now leaves it as it is. The shipped trees
were trained on copies made before this fix: retrain them (steps 2 to 5 above) before relying on the power-save rows.

All figures are kappa against PSG, with each dataset left out of training together with its copies. TST error is
the total sleep time error in minutes.

| Held-out set | Old (Cole-Kripke + windows) SW κ | SleepWakeModel SW κ |
|---|---|---|
| DREAMT | 0.643 | **0.698** |
| DREAMT, power save | 0.019 | **0.589** |
| DREAMT, no HR | 0 | **0.681** |
| DREAMT, no ACC | 0.258 | 0.067 |
| Walch | 0.419 | **0.465** |
| Walch, power save | 0 | **0.283** |
| Newcastle (no HR) | 0.266 | **0.438** |

These numbers come from the model alone. The full estimator also applies `WearStateDetector`, and that changes some
cases:

- **No pulse at all:** `WearStateDetector` calls a still stretch without a pulse a table only after two hours
  (156 of 158 PSG nights never stay that still while asleep). A watch that records heart rate and sees no pulse is
  still off the wrist at once. On the own watch nights without HR: SW κ 0.08 → 0.22, TST error 134 → 27 min.
- **Power save:** this now works end to end (Walch κ 0 → 0.42).
- **No ACC:** this stays weak for every model we tried. Heart rate alone doesn't separate quiet wake from sleep.

**Own watch** (6 nights, Samsung's stages as a reference, not the truth): SW κ 0.195 → 0.206, 4-stage κ
0.255 → 0.273. The old pipeline's total sleep time error was smaller (12 against 29 min), but Samsung only labels its
own session. Inspected by eye (`inspect_watch.py`), onset and wake-up are right in all six nights.

`degrade.py`'s "no HR" writes the minute as the watch does (the `HR_RECORDING` flag off, kind `R`). "Recording but
no pulse" is the watch's sign of a bare wrist and must not be used to simulate a gap.

**Tried and dropped:**

| Approach | Mean SW/stage κ over 8 LODO scenarios | Verdict |
|---|---|---|
| GBDT sleep/wake + hand stages (this) | 0.498 / 0.319 | kept |
| 4-class GBDT stages | 0.498 / ~0.2 | learns the training set's stage shares |
| BiGRU over the night (`seqnet.py`, 16 to 64 hidden, 1 to 5 seeds) | 0.463 to 0.489 / 0.30 to 0.31 | close but never better; matches Samsung best, which is suspect |
| GBDT + BiGRU average | 0.497 / 0.322 | no gain for two models |
| Per-night rank normalisation of movement | worse | devices stay separable anyway |
| HMM / Viterbi smoothing | no gain | |
| Skin temperature features | ~0 | the watch records it only while the sleep hold runs |

## Open work

- **BIDSleep:** about 380 more nights from consumer devices. It needs an extractor (`hr.csv`, `motion.csv`,
  `labels.mat` with 30 s Dreem stages).
- **A watch left still on a table for under two hours without a heart-rate grant** is worn as far as
  `WearStateDetector` can tell; the off-body flag, which the Galaxy Watch7 sets, is what catches it.
- **Live (causal) estimation:** `gbdt.py --causal` showed a small loss (Walch κ 0.50 → 0.48). The features would
  need a causal variant: trailing windows and an expanding baseline.
- **HRV:** the watch's night windows are too sparse (0 to 20 per night) for a per-minute input. At most they
  could add a night-level feature.
