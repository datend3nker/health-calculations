package tech.mmarca.healthcalculations.insights

/**
 * The stages of a night with the flicker taken out. The trees of [SleepStageModel] decide each
 * minute alone, so a night comes out as runs of one or two minutes where a person sleeps in stretches.
 *
 * Two passes, each with its own switch:
 * 1. a majority vote over [VOTE_MINUTES] around each minute, a tie keeping the minute's own stage:
 *    off ([VOTE_ENABLED]);
 * 2. a run shorter than its stage's minimum joins the longer of its neighbours, the shortest first,
 *    until none is left: [MIN_DEEP_MINUTES], [MIN_REM_MINUTES], [MIN_LIGHT_MINUTES], 3 minutes each (on).
 *
 * Awake is the trees' own call and is never smoothed ([MIN_AWAKE_MINUTES] is 1, it was 5): an awake run
 * is not folded, no vote touches it, and a short run joins the longer neighbour that is not awake, the
 * other one when the longer is awake, and stays as it is when only awake is next to it. Samsung Health
 * shows many very small awake spots, and the wearer chose to see them as the model sees them.
 *
 * What was measured, on five nights next to Samsung Health (aggregates): Samsung has 6 to 8 deep and
 * REM stretches of 13 to 14 minutes a night; the trees unsmoothed give 18 to 30 of 5 to 6 minutes, which
 * reads as flicker, and the old smoothing (vote 5, deep 5, REM 5, light 3, awake 5) gave 5 to 6 of 22 to
 * 25 minutes and hid nearly all awake. The wearer chose the minimum of 3 for deep, REM and light, no vote,
 * awake untouched. The awake 5 was an app heuristic: on eight nights of one wearer who slept through, the
 * trees put 14 minutes of awake in the middle of a night in three stretches.
 * A minute with no stage ([EstimatedStage.UNKNOWN], the watch was not worn) is never changed and
 * never voted on: a run does not join across it.
 *
 * App heuristic: no published source for the 3-minute minima, the 1-minute awake minimum or the vote;
 * AASM scores one stage per 30 s epoch and sets no minimum stage bout.
 */
internal object SleepStageSmoothing {
    /** Off at the wearer's wish (it was on, with 5). */
    const val VOTE_ENABLED = false
    const val VOTE_MINUTES = 5
    const val MIN_DEEP_MINUTES = 3
    const val MIN_REM_MINUTES = 3
    const val MIN_LIGHT_MINUTES = 3
    const val MIN_AWAKE_MINUTES = 1

    fun smooth(stages: Array<EstimatedStage>): Array<EstimatedStage> = smoothed(stages, VOTE_ENABLED)

    /** The passes, the vote when [vote] says so: what the tests pin of the logic. */
    internal fun smoothed(stages: Array<EstimatedStage>, vote: Boolean = true): Array<EstimatedStage> {
        val voted = if (vote) vote(stages) else stages.copyOf()
        mergeShortRuns(voted)
        return voted
    }

    private fun vote(stages: Array<EstimatedStage>): Array<EstimatedStage> {
        val half = VOTE_MINUTES / 2
        return Array(stages.size) { index ->
            val own = stages[index]
            if (own == EstimatedStage.UNKNOWN) return@Array own
            val counts = IntArray(EstimatedStage.entries.size)
            for (at in maxOf(0, index - half)..minOf(stages.size - 1, index + half)) {
                val stage = stages[at]
                if (stage != EstimatedStage.UNKNOWN) counts[stage.ordinal]++
            }
            val top = counts.max()
            // The stage's own minute wins a tie; else the first of the stages in their declared order, so a night is always the same.
            if (counts[own.ordinal] == top) own else EstimatedStage.entries[counts.indexOfFirst { it == top }]
        }
    }

    private class Run(val stage: EstimatedStage, var start: Int, var length: Int)

    private fun mergeShortRuns(stages: Array<EstimatedStage>) {
        val runs = ArrayList<Run>()
        var start = 0
        for (index in 1..stages.size) {
            if (index == stages.size || stages[index] != stages[start]) {
                runs += Run(stages[start], start, index - start)
                start = index
            }
        }
        while (true) {
            var shortest = -1
            for ((position, run) in runs.withIndex()) {
                if (run.stage == EstimatedStage.UNKNOWN || run.length >= minimumOf(run.stage)) continue
                if (neighbour(runs, position) == null) continue
                if (shortest < 0 || run.length < runs[shortest].length) shortest = position
            }
            if (shortest < 0) break
            val run = runs[shortest]
            val into = neighbour(runs, shortest)!!
            for (index in run.start until run.start + run.length) stages[index] = into.stage
            runs.removeAt(shortest)
            // The neighbour and the run after it may now be one stage: the list is rebuilt from the minutes.
            rebuild(runs, stages)
        }
    }

    private fun rebuild(runs: MutableList<Run>, stages: Array<EstimatedStage>) {
        runs.clear()
        var start = 0
        for (index in 1..stages.size) {
            if (index == stages.size || stages[index] != stages[start]) {
                runs += Run(stages[start], start, index - start)
                start = index
            }
        }
    }

    /** The longer of the runs next to [position] that are deep, REM or light; null when neither is. */
    private fun neighbour(runs: List<Run>, position: Int): Run? {
        val before = runs.getOrNull(position - 1)?.takeIf { it.stage.joinable() }
        val after = runs.getOrNull(position + 1)?.takeIf { it.stage.joinable() }
        return when {
            before == null -> after
            after == null -> before
            else -> if (after.length > before.length) after else before
        }
    }

    private fun EstimatedStage.joinable() = this != EstimatedStage.UNKNOWN && this != EstimatedStage.AWAKE

    private fun minimumOf(stage: EstimatedStage): Int = when (stage) {
        EstimatedStage.DEEP -> MIN_DEEP_MINUTES
        EstimatedStage.REM -> MIN_REM_MINUTES
        EstimatedStage.LIGHT -> MIN_LIGHT_MINUTES
        EstimatedStage.AWAKE -> MIN_AWAKE_MINUTES
        EstimatedStage.UNKNOWN -> 0
    }
}
