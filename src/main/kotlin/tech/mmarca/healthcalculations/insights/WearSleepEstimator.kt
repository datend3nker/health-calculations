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
 * when the pulse or the movement is missing), then the stages. A night the
 * window detectors find nothing in is still estimated from the model's sleep.
 * Pure and deterministic: the same rows always give the same night.
 */
object WearSleepEstimator {

    data class Config(
        val wear: WearStateDetector.Config = WearStateDetector.Config(),
        val window: SptWindowDetector.Config = SptWindowDetector.Config(),
        /** LIDS joins the staging: the Wear OS count is about a fifth of Garmin's, hence the scale. */
        val stages: SleepEstimatorConfig = SleepEstimatorConfig(lidsWeight = 0.3f, lidsActivityScale = 0.2f),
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
        val detected = SptWindowDetector.detect(grid, wear, config.window)
        val labels = SleepWakeModel.labels(grid, wear, detected)
        val minutes = List(grid.size) { index ->
            val kind = when {
                !wear.isWorn(index) -> SleepMinuteKind.UNMEASURABLE
                grid.kinds[index] == SleepMinuteKind.AWAKE -> SleepMinuteKind.AWAKE
                else -> SleepMinuteKind.RAW
            }
            val bpm = grid.heartRate[index]
            SleepMinute(grid.timeAt(index), kind, grid.movement[index], if (bpm.isNaN()) null else bpm)
        }
        // Without a window (no pulse to confirm the angle's, a night in power saving) the model's own
        // sleep marks the night: the whole grid is searched for its sleep block.
        val from = detected?.onset ?: 0
        val to = detected?.end ?: grid.size
        val session = SleepStageEstimator.estimateWindow(minutes, labels, from, to, config.stages) ?: return null
        val window = detected ?: SptWindowDetector.SptWindow(
            grid.indexOf(session.onset) ?: from,
            grid.indexOf(session.end.minusSeconds(1))?.plus(1) ?: to,
            SptWindowDetector.Source.SLEEP_WAKE,
        )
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
}
