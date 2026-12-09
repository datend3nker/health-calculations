#!/bin/bash
# Degraded copies of every dataset (degrade.py) and the production estimator's predictions for each.
TOOLS=$(cd "$(dirname "$0")" && pwd)
export TOOLS PY=${PY:-$TOOLS/.venv/bin/python}
cd "${SLEEP_DATA:-$HOME/datasets}"
declare -A SC=(
  [rand1]=random1 [rand2]=random2 [rand3]=random3
  [s-hrgaps]=hr=gaps [s-nohr]=hr=none [s-noacc]=acc=none [s-power]=hr=short,acc=powersave
  [s-notmp]=tmp=none [s-nohr-notmp]=hr=none,tmp=none [s-noacc-notmp]=acc=none,tmp=none
)
job() {
  d=$1 tag=$2 spec=$3
  [ "$d" = sm_nc ] && case $tag in s-hrgaps|s-nohr|s-noacc|s-noacc-notmp) return;; esac  # no heart rate to take away
  $PY -I $TOOLS/degrade.py $d ${d}__$tag $spec &&
  $TOOLS/trainer/build/install/sleep-trainer/bin/sleep-trainer ${d}__$tag export kt${d#sm}__$tag > /dev/null 2>&1 &&
  echo "${d}__$tag $(ls kt${d#sm}__$tag | wc -l)"
}
export -f job
for d in sm sm_walch sm_nc sm_watch sm_bidsleep; do for t in "${!SC[@]}"; do echo "$d $t ${SC[$t]}"; done; done | xargs -P 8 -n 3 bash -c 'job "$@"' _
