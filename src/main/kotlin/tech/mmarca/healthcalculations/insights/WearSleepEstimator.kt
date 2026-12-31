package tech.mmarca.healthcalculations.insights

import java.time.Instant
import tech.mmarca.healthcalculations.model.SleepMinute
import tech.mmarca.healthcalculations.model.SleepMinuteKind
import tech.mmarca.healthcalculations.model.WearSleepMinute

/**
 * The sleep pipeline for the rows the OpenWatch Wear OS app records, in
 * the order the actigraphy literature settled on: the grid, the wear state
 * (a minute the watch was not worn for is a gap to everything after it and
 * can never be sleep), the night's window, sleep or wake per minute
 * ([SleepWakeModel], a model trained on polysomnography that keeps working
 * when the pulse or the movement is missing), then the stages ([NightStageModel]'s
 * where the night has a pulse for it, else the rules'). A night without
 * a pulse that the window detectors find nothing in is still estimated from the
 * model's sleep.
 * Pure and deterministic: the same rows always give the same night.
 */
object WearSleepEstimator {

    data class Config(
        val wear: WearStateDetector.Config = WearStateDetector.Config(),
        val window: SptWindowDetector.Config = SptWindowDetector.Config(),
        /** LIDS joins the staging: the Wear OS count is about a fifth of Garmin's, hence the scale. */
        val stages: SleepEstimatorConfig = SleepEstimatorConfig(lidsWeight = 0.3f, lidsActivityScale = 0.2f),
        /**
         * Sleep or wake from [SleepWakeModel]'s trees rather than [SleepWakeScorer]'s rules. The trees need the
         * movement: on nights without any they tell sleep from wake hardly better than chance.
         */
        val sleepWakeModel: Boolean = true,
        /** The stages from [NightStageModel] rather than the rules, where the night has a pulse for it. */
        val stageModel: Boolean = true,
        /**
         * A night has at least this many minutes of sleep that a watch on a table could not have given:
         * with a pulse, or outside [WearStateDetector.motionlessWithoutPulse]. App heuristic.
         */
        val minCertainSleepMinutes: Int = 40,
        /**
         * The wrist has to be still in this share of the night's minutes with movement recorded, or it is no night:
         * [NightStageModel] only knows how a minute compares with the others, and takes an evening of fidgeting for a
         * night like any. On 75 nights of sleep-accel and BIDSleep it was still in 72% of them at least. App heuristic.
         */
        val minStillShare: Float = 0.5f,
    )

    /**
     * One estimated night with what the wear state and the window said about
     * the rows. [bedTime] is when the SPT window opens: the wearer settled
     * in, before [session]'s onset says sleep actually started. The gap
     * between them is sleep latency.
     */
    data class Night(
        val session: EstimatedSleepSession,
        val window: SptWindowDetector.SptWindow,
        val bedTime: Instant,
        val bedTimeEnd: Instant,
        val wornMinutes: Int,
        val notWornMinutes: Int,
        val notWornReasons: Map<NotWornReason, Int>,
    ) {
        /** One line for the log. */
        fun summary(): String {
            val reasons = notWornReasons.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key} ${it.value}" }
            return "${session.onset} → ${session.end}, sleep=${session.sleepMinutes}m awake=${session.awakeMinutes}m " +
                "unknown=${session.unknownMinutes}m, window ${window.length}m by ${window.source}, " +
                "worn=$wornMinutes, not worn=$notWornMinutes" + if (reasons.isEmpty()) "" else " ($reasons)"
        }
    }

    /** The night in [rows], in the window [windowOf] finds: [SptWindowDetector]'s, unless the caller has a better way for its rows. */
    fun estimate(
        rows: List<WearSleepMinute>,
        config: Config = Config(),
        windowOf: (WearMinuteGrid, WearStates) -> SptWindowDetector.SptWindow? = { grid, wear -> SptWindowDetector.detect(grid, wear, config.window) },
    ): Night? {
        val grid = WearMinuteGrid.of(rows) ?: return null
        val wear = WearStateDetector.detect(grid, config.wear)
        if (wear.wornMinutes < config.window.minWornMinutes) return null
        val detected = windowOf(grid, wear)
        val labels = if (config.sleepWakeModel) SleepWakeModel.labels(grid, wear, detected) else SleepWakeScorer.score(grid, wear)
        val minutes = List(grid.size) { index ->
            val kind = when {
                !wear.isWorn(index) -> SleepMinuteKind.UNMEASURABLE
                grid.kinds[index] == SleepMinuteKind.AWAKE -> SleepMinuteKind.AWAKE
                else -> SleepMinuteKind.RAW
            }
            val bpm = grid.heartRate[index]
            SleepMinute(grid.timeAt(index), kind, grid.movement[index], if (bpm.isNaN()) null else bpm)
        }
        val window = detected ?: sleepBlock(grid, wear, labels, config) ?: return null
        val ruled = SleepStageEstimator.estimateWindow(minutes, labels, window.onset, window.end, config.stages) ?: return null
        val motionless = WearStateDetector.motionlessWithoutPulse(grid, wear, config.wear)
        val certainSleep = (window.onset until window.end).count { labels[it] == SleepLabels.Sleep && !motionless[it] }
        if (certainSleep < config.minCertainSleepMinutes) return null
        if (!restful(grid, wear, ruled, config)) return null
        val session = if (config.stageModel) restaged(grid, ruled) ?: ruled else ruled
        return Night(
            session,
            window,
            grid.timeAt(window.onset),
            grid.timeAt(window.end),
            wear.wornMinutes,
            wear.notWornMinutes,
            wear.reasonCounts,
        )
    }

    /**
     * The night by the model's own sleep, for a recording without a pulse in which no detector found a
     * window (power saving, no grant): the block with the most sleep between two long breaks. With a pulse
     * in it there is no such night: the heart rate had its say and showed none, and the quiet stretches of
     * a day awake add up to a night of any length.
     */
    private fun sleepBlock(grid: WearMinuteGrid, wear: WearStates, labels: CharArray, config: Config): SptWindowDetector.SptWindow? {
        // Hours without a movement do not split the night: a sleeper can lie so still, and the minutes stay a gap in it.
        val joined = CharArray(grid.size) { if (wear.reasons[it] == NotWornReason.STILL_NO_PULSE) SleepLabels.Sleep else labels[it] }
        val block = SleepStageEstimator.findBlocks(joined, config.stages).maxByOrNull { it.sleepCount } ?: return null
        val pulses = (block.onset until block.end).count { grid.hasPulse(it) }
        if (pulses >= config.window.onsetPulseMinSamples) return null
        return SptWindowDetector.SptWindow(block.onset, block.end, SptWindowDetector.Source.SLEEP_WAKE)
    }

    private fun restful(grid: WearMinuteGrid, wear: WearStates, session: EstimatedSleepSession, config: Config): Boolean {
        val onset = grid.indexOf(session.onset) ?: return true
        val recorded = (onset until (grid.indexOf(session.end) ?: grid.size)).filter { wear.isWorn(it) && grid.sampleCount[it] > 0 }
        return recorded.count { grid.movement[it] < STILL } >= config.minStillShare * recorded.size
    }

    /** [session] with [NightStageModel]'s stages for its worn minutes; null when it cannot stage the night. */
    private fun restaged(grid: WearMinuteGrid, session: EstimatedSleepSession): EstimatedSleepSession? {
        val onset = grid.indexOf(session.onset) ?: return null
        val end = grid.indexOf(session.end) ?: grid.size
        if (end <= onset) return null
        val known = BooleanArray(end - onset) { offset ->
            val at = grid.timeAt(onset + offset)
            session.stages.firstOrNull { !at.isBefore(it.start) && at.isBefore(it.end) }?.stage
                .let { it != null && it != EstimatedStage.UNKNOWN }
        }
        val stages = NightStageModel.stages(grid, onset, end, known) ?: return null
        // The watch was sure of these minutes (the screen was on): the network does not overrule it.
        for (offset in stages.indices) {
            if (known[offset] && grid.kinds[onset + offset] == SleepMinuteKind.AWAKE) stages[offset] = EstimatedStage.AWAKE
        }
        val spans = mutableListOf<EstimatedStageSpan>()
        var runStart = 0
        for (index in 1..stages.size) {
            if (index == stages.size || stages[index] != stages[runStart]) {
                spans += EstimatedStageSpan(grid.timeAt(onset + runStart), grid.timeAt(onset + index), stages[runStart])
                runStart = index
            }
        }
        return session.copy(
            stages = spans,
            sleepMinutes = stages.count { it == EstimatedStage.LIGHT || it == EstimatedStage.DEEP || it == EstimatedStage.REM },
            awakeMinutes = stages.count { it == EstimatedStage.AWAKE },
            unknownMinutes = stages.count { it == EstimatedStage.UNKNOWN },
        )
    }

    /** Less movement than this in a minute is none: a turn in bed counts several. */
    private const val STILL = 1f
}
