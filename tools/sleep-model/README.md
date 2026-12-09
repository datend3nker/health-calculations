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
  - `SleepWakeModelTest` checks the Kotlin output against LightGBM's probabilities (`src/test/resources/sleepwake/parity.txt`,
    and `parity_pulse.txt` for the pulse-only forest).
  - **One forest per signal regime.** `SleepWakeModel.regime` picks by what the night has: the full forest when
    the accelerometer delivered at all, and the pulse-only one when it never did (a missing sensor, not power
    saving's holes — those the full forest's gaps cover). The pulse-only forest is the same features with the
    movement columns NaN. A sparse forest for power save was measured and dropped (below).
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
| BIDSleep | Apple Watch | 253 | ACC ~50 Hz, HR 5 s, Dreem + expert labels | see dataset | `fetch_bidsleep.sh` (slow, resumable), then `extract_bidsleep.py` |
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
.venv/bin/python -I extract_bidsleep.py $D/bidsleep $D/sm_bidsleep
# 2. degraded copies, and the production estimator's predictions (kt*) for each
./make_copies.sh
# 3. the model's inputs, computed by the library itself
for d in $D/sm*; do $T $d features $D/feat/$(basename $d); done
# 4. evaluate: leave one dataset out (its copies are held out with it)
.venv/bin/python -I train_sleepwake.py lodo $D/feat $D
# 5. train on everything and regenerate the trees and the parity fixtures
.venv/bin/python -I train_sleepwake.py write $D/feat $D \
  ../../src/main/kotlin/tech/mmarca/healthcalculations/insights/SleepWakeModelTrees.kt \
  --fixture ../../src/test/resources/sleepwake/parity.txt \
  --pulse-fixture ../../src/test/resources/sleepwake/parity_pulse.txt
../../gradlew -p ../.. verifyCi
```

- **After changing features:** a change to `SleepWakeFeatures` means steps 3 to 5 again. The parity test fails until
  the trees are regenerated.
- **End-to-end check of the whole estimator:** run `$T <sm dir> export <out>`, then score with `gbdt.py`'s
  `score`/`show` against the `.lab` files.
- **Old against new:** `$T <sm dir> export-old <out>` exports the old rule-based pipeline (`SleepWakeScorer`,
  the rule stages, no trees) in the same format; `score_kt.py <sm dir> <kt dir>` scores either export's sleep-or-wake
  against the `.lab` files (SW kappa, TST error), so both pipelines read the same table.
- **Where an export loses against the trees:** `$T <sm dir> export-labels <out>` exports the model's own labels
  with no session or stage rules; `EST_NOWIN=1 $T <sm dir> export <out>` re-runs the estimator with the detected
  window ignored, `STAGE_MODEL=0` with the rule stages. Comparing the four shows whether the window, the session
  or the stage trees cost the night.
- **Night plots:** `inspect_watch.py` draws a night's signals with every model's hypnogram.

## Beside the stage model

On the fork's `review` the stages come from `SleepStageModel` (`feat/sleep-stage-model`, its own trees and
scripts), not from the rules. This model only decides sleep or wake and the night's span; the stage model then
stages the minutes this model called asleep. The results below were measured with the rules' stages ("hybrid"); the
sleep/wake figures don't depend on that.

## Results (2026-12-10)

End to end: the whole estimator (`WearStateDetector`, window, model, session, stages), the old rule pipeline
(`export-old`) against the current one (`export`), both scored the same way with `score_kt.py`. Each dataset's
figures are with the trees that trained on the other sets (BIDSleep partial: 37 of 253 nights).

| Set (SW κ) | Old (Cole-Kripke + windows) | SleepWakeModel | TST error old → new |
|---|---|---|---|
| DREAMT | 0.661 | **0.724** | 61 → 44 min |
| DREAMT, power save | 0.594 | **0.749** | 64 → 35 min |
| DREAMT, HR gaps | 0.662 | **0.701** | 61 → 50 min |
| DREAMT, no HR | 0.661 | **0.703** | 62 → 56 min |
| DREAMT, no ACC | 0.299 | **0.542** | 131 → 78 min |
| Walch | 0.435 | **0.519** | 40 → 37 min |
| Walch, power save | 0.360 | **0.486** | 44 → 41 min |
| Walch, no HR | 0.431 | **0.454** | 39 → 40 min |
| Walch, no ACC | 0.023 | **0.218** | 50 → 103 min |
| Newcastle (no HR) | 0.351 | **0.459** | 62 → 48 min |
| Newcastle, power save | 0.299 | **0.447** | 68 → 53 min |
| BIDSleep (Apple Watch, partial) | — | 0.442 | 30 min |
| BIDSleep, no HR | — | 0.485 | 23 min |
| BIDSleep, no ACC | — | 0.201 | 87 min |
| BIDSleep, power save | — | 0.401 | 32 min |
| own watch (6 nights, Samsung stages as reference) | 0.196 | **0.220** | 12 → 14 min |
| own watch, no HR | 0.184 | **0.222** | 12 → 24 min |
| own watch, no ACC | **0.100** | 0.069 | 44 → 61 min |

Honest hold-out model figures (LODO, trees only, from `train_sleepwake.py lodo`): DREAMT 0.696, Walch 0.493,
Newcastle 0.465, BIDSleep 0.509. BIDSleep in training lifted the no-ACC scenarios most (DREAMT 0.080 → 0.285,
Walch 0.047 → 0.111) — more consumer-device nights teach the pulse-only regime.

- **The watch's own evidence wins over the trees**, as before: `WearStateDetector`'s off-body and charge flags
  and the screen set what no tree may overturn.
- **No ACC stays the weak case** for every model we tried — heart rate alone doesn't separate quiet wake from
  sleep — but BIDSleep's consumer-device nights moved it from hopeless to usable on DREAMT.

**Own watch** (6 nights, Samsung's stages as a reference, not the truth): SW κ 0.196 → 0.220, TST error 12 → 14
min. Inspected by eye (`inspect_watch.py`), onset and wake-up are right in all six nights. Without the
accelerometer the old pipeline still reads the six nights better than the model (0.100 against 0.069) — six
nights are few and the session rules carry them; the no-ACC regime is the model's weakest, as everywhere.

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
| A movement-only forest (no pulse at all) | worse | the full forest's missing-pulse routing is already as good (LODO: DREAMT 0.696 against 0.688, Walch 0.515 against 0.523) |
| A pulse-only forest (no accelerometer) | kept | the full forest reads a pulse-only night poorly (DREAMT 0.080, Walch 0.047, the watch 0.099); its own forest reads DREAMT 0.256, the watch 0.120 with a TST error of 35 instead of 63 min |
| A sparse forest for power save, trained on the `__t-sparse` copies (`degrade.py hr=short,acc=powersave`) | dropped | its first numbers (LODO `__s-power`: DREAMT 0.843, Walch 0.908, Newcastle 0.824) were a leak — the experiment trained it on the held-out group's own degraded copies. Held out honestly (whole group out of the sparse training, BIDSleep's `__t-sparse` included): DREAMT 0.606 against the full forest's 0.601, Walch 0.383 against 0.393, Newcastle 0.234 against 0.367 — no advantage, Newcastle clearly worse. With BIDSleep in training the full forest reads power save as well as a dedicated forest would |
| Pulse-only forest at 600 rounds or `min_data_in_leaf` 20 | no gain | 300 rounds, 100 stays |

- **The stage trees cost a night in power save.** With the labels good (`export-labels`: DREAMT power save 0.804)
  the production export read 0.641: `SleepStageModel`'s trees were trained on clean nights and stage the holes as
  wake. With the rule stages the same nights read 0.749. `WearSleepEstimator` stages a night whose accelerometer
  misses under 0.6 of its worn minutes (power save measures 0.36–0.50, a clean night 1.00) with the rules and
  takes the trees only on a clean night. On clean nights the two stage paths score about the same sleep or wake
  (DREAMT 0.763 rules against 0.724 trees, Walch 0.504 against 0.519); the trees stay for their hypnogram.

## Open work

- **A watch left still on a table for under two hours without a heart-rate grant** is worn as far as
  `WearStateDetector` can tell; the off-body flag, which the Galaxy Watch7 sets, is what catches it.
- **Live (causal) estimation:** `gbdt.py --causal` showed a small loss (Walch κ 0.50 → 0.48). The features would
  need a causal variant: trailing windows and an expanding baseline.
- **HRV:** the watch's night windows are too sparse (0 to 20 per night) for a per-minute input. At most they
  could add a night-level feature.
