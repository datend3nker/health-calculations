package tech.mmarca.healthcalculations.insights

import java.time.Instant
import tech.mmarca.healthcalculations.model.SleepMinute
import tech.mmarca.healthcalculations.model.SleepMinuteKind
import tech.mmarca.healthcalculations.model.WearSleepMinute

/**
 * The sleep pipeline for the rows the OpenWatch Wear OS app records, in
 * the order the actigraphy literature settled on: the grid, the wear state
 * (a minute the watch was not worn for is a gap to everything after it and
 * can never be sleep), the night's window, sleep or wake per minute inside
 * it, then the stages. Pure and deterministic: the same rows always give
 * the same night.
 */
object WearSleepEstimator {

    data class Config(
        val wear: WearStateDetector.Config = WearStateDetector.Config(),
        val window: SptWindowDetector.Config = SptWindowDetector.Config(),
        val scorer: SleepWakeScorer.Config = SleepWakeScorer.Config(),
        /** LIDS joins the staging: the Wear OS count is about a fifth of Garmin's, hence the scale. */
        val stages: SleepEstimatorConfig = SleepEstimatorConfig(lidsWeight = 0.3f, lidsActivityScale = 0.2f),
        /** The stages from [SleepStageModel]'s trees rather than the rules, where the night has a pulse for them. */
        val stageModel: Boolean = true,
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

    fun estimate(rows: List<WearSleepMinute>, config: Config = Config()): Night? {
        val grid = WearMinuteGrid.of(rows) ?: return null
        val wear = WearStateDetector.detect(grid, config.wear)
        if (wear.wornMinutes < config.window.minWornMinutes) return null
        val window = SptWindowDetector.detect(grid, wear, config.window) ?: return null
        val labels = SleepWakeScorer.score(grid, wear, config.scorer)
        val minutes = List(grid.size) { index ->
            val kind = when {
                !wear.isWorn(index) -> SleepMinuteKind.UNMEASURABLE
                grid.kinds[index] == SleepMinuteKind.AWAKE -> SleepMinuteKind.AWAKE
                else -> SleepMinuteKind.RAW
            }
            val bpm = grid.heartRate[index]
            SleepMinute(grid.timeAt(index), kind, grid.movement[index], if (bpm.isNaN()) null else bpm)
        }
        val ruled = SleepStageEstimator.estimateWindow(minutes, labels, window.onset, window.end, config.stages) ?: return null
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

    /** [session] with [SleepStageModel]'s stages for its worn minutes; null when the trees cannot stage it. */
    private fun restaged(grid: WearMinuteGrid, session: EstimatedSleepSession): EstimatedSleepSession? {
        val onset = grid.indexOf(session.onset) ?: return null
        val end = grid.indexOf(session.end) ?: grid.size
        if (end <= onset) return null
        val known = BooleanArray(end - onset) { offset ->
            val at = grid.timeAt(onset + offset)
            session.stages.firstOrNull { !at.isBefore(it.start) && at.isBefore(it.end) }?.stage
                .let { it != null && it != EstimatedStage.UNKNOWN }
        }
        val stages = SleepStageModel.stages(grid, onset, end, known) ?: return null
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
}
