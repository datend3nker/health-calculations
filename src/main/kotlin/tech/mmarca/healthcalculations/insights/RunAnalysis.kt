package tech.mmarca.healthcalculations.insights

import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * A run read from what the watch and the route give: the splits' pace and heart rate ([ActivitySplits]),
 * the steps of the watch's step minutes, the wearer's weight. No sensor is added for it; every figure
 * here is a calculation, and the two that rest on a model say so ([RunSplitAnalysis.powerWatts] is an
 * estimate of the effort on that grade, not a measurement as a power meter makes it).
 *
 * Both rest on the metabolic cost of running ([RunAnalyzer.runningCost]); a walk's gait follows its own
 * curve, about half as high on the flat, so for a walk or a hike the caller passes no weight (no power).
 * The grade adjusted pace keeps the running curve for every sport; the decoupling, a ratio of two halves
 * on the same curve, is no less fair for it. "Stride" is the distance a step covers, as watches name it.
 *
 * Ground contact and the other figures of the stride come from the watch's motion sensors instead
 * ([RunningDynamics]); they are not here.
 */

/** The steps the watch counted in the minute that starts at [minuteStart]. */
data class StepsInMinute(val minuteStart: Instant, val steps: Int)

data class RunSplitAnalysis(
    val index: Int,
    val paceSecondsPerKilometer: Double?,
    val averageHeartRateBpm: Double?,
    /**
     * Steps a minute while moving; null when the step minutes cover less than [RunAnalyzer.MIN_STEP_COVERAGE]
     * of the split (a gap in the watch's minutes would read as a slow cadence and a long stride).
     */
    val cadenceStepsPerMinute: Double?,
    /** Metres a step; null with [cadenceStepsPerMinute]. */
    val strideLengthMeters: Double?,
    /** Net climb over the split's distance, in percent; null without altitude data. */
    val gradePercent: Double?,
    /** The pace the same effort would give on the flat (Minetti and colleagues 2002), s/km; null without altitude data. */
    val gradeAdjustedPaceSecondsPerKilometer: Double?,
    /** Estimated mechanical power, W; null without the wearer's weight or a pace. */
    val powerWatts: Double?,
)

data class RunAnalysis(
    val splits: List<RunSplitAnalysis>,
    /** The [RunSplitAnalysis.index] of the fastest whole split: the split's own number, from 1, not a list position. */
    val bestSplitIndex: Int?,
    /** Pace of the second half minus the first, s/km: negative is a negative split. Needs four whole splits. */
    val secondHalfPaceDeltaSecondsPerKilometer: Double?,
    /** The spread of the whole splits' speeds, in percent of their mean (the coefficient of variation). */
    val paceVariationPercent: Double?,
    /**
     * How far the heart rate rose against the pace over the run: the fall of speed per heartbeat
     * from the first half to the second, in percent (Friel's aerobic decoupling, on the grade-adjusted speed).
     * Under 5 is a steady effort. Needs four whole splits with a heart rate.
     */
    val aerobicDecouplingPercent: Double?,
    val averageCadenceStepsPerMinute: Double?,
    val averageStrideLengthMeters: Double?,
    val averagePowerWatts: Double?,
)

/**
 * The estimated mechanical power of running at [speedMetresPerSecond] on [grade] (a fraction), W: the metabolic cost
 * of Minetti and colleagues (2002) at a fixed muscular efficiency. An estimate, not what a power meter measures.
 */
fun runningPowerWatts(weightKg: Double, speedMetresPerSecond: Double, grade: Double): Double =
    RunAnalyzer.EFFICIENCY * RunAnalyzer.runningCost(grade) * weightKg * speedMetresPerSecond

object RunAnalyzer {

    /** Minetti and colleagues (J Appl Physiol 2002): the metabolic cost of running, J/kg/m, on a grade as a fraction. */
    internal fun runningCost(grade: Double): Double {
        val g = grade.coerceIn(-0.45, 0.45)
        return 155.4 * g.pow(5) - 30.4 * g.pow(4) - 43.3 * g.pow(3) + 46.3 * g.pow(2) + 19.5 * g + 3.6
    }

    /**
     * The share of the metabolic cost that becomes mechanical work: app heuristic, after the gross efficiency of
     * muscle usually put near 25 %. It scales the power, not its trend over runs.
     */
    internal const val EFFICIENCY = 0.25

    /** App heuristic: fewer whole splits make halves of one or two kilometres, which a single hill decides. */
    private const val MIN_WHOLE_SPLITS_FOR_HALVES = 4

    /** App heuristic: the share of a split its step minutes must cover for a cadence and a stride. */
    const val MIN_STEP_COVERAGE: Double = 0.8

    fun analyze(splits: ActivitySplits, steps: List<StepsInMinute>, weightKg: Double?): RunAnalysis? {
        val rows = splits.splits
        if (rows.isEmpty()) return null
        val perSplit = rows.map { analyzeSplit(it, steps, weightKg) }
        val whole = rows.indices.filter { !rows[it].isPartial && perSplit[it].paceSecondsPerKilometer != null }
        val best = whole.minByOrNull { perSplit[it].paceSecondsPerKilometer!! }?.let { perSplit[it].index }
        val halves = if (whole.size >= MIN_WHOLE_SPLITS_FOR_HALVES) whole.chunkedHalves() else null
        return RunAnalysis(
            splits = perSplit,
            bestSplitIndex = best,
            secondHalfPaceDeltaSecondsPerKilometer = halves?.let { (a, b) -> halfPace(rows, b) - halfPace(rows, a) },
            paceVariationPercent = variation(whole.map { 1000.0 / perSplit[it].paceSecondsPerKilometer!! }),
            aerobicDecouplingPercent = halves?.let { (a, b) -> decoupling(rows, perSplit, a, b) },
            averageCadenceStepsPerMinute = weighted(rows, perSplit) { it.cadenceStepsPerMinute },
            averageStrideLengthMeters = weighted(rows, perSplit) { it.strideLengthMeters },
            averagePowerWatts = weighted(rows, perSplit) { it.powerWatts },
        )
    }

    private fun analyzeSplit(split: ActivitySplit, steps: List<StepsInMinute>, weightKg: Double?): RunSplitAnalysis {
        val pace = split.paceSecondsPerUnit(1000.0)
        val movingMinutes = split.elapsedMs / 60_000.0
        val span = split.endTime.toEpochMilli() - split.startTime.toEpochMilli()
        val counted = stepsIn(steps, split.startTime, split.endTime)
            ?.takeIf { (_, coveredMs) -> span > 0 && coveredMs >= MIN_STEP_COVERAGE * span }?.first
        val cadence = counted?.takeIf { movingMinutes > 0 }?.let { it / movingMinutes }
        val stride = counted?.takeIf { it > 0 && split.distanceMeters > 0 }?.let { split.distanceMeters / it }
        val gain = split.elevationGainMeters
        val loss = split.elevationLossMeters
        val grade = if (gain != null && loss != null && split.distanceMeters > 0) (gain - loss) / split.distanceMeters else null
        val speed = pace?.let { 1000.0 / it }
        val cost = grade?.let { runningCost(it) }
        val flatPace = if (pace != null && cost != null) pace * runningCost(0.0) / cost else null
        val power = if (weightKg != null && speed != null) runningPowerWatts(weightKg, speed, grade ?: 0.0) else null
        return RunSplitAnalysis(
            index = split.index,
            paceSecondsPerKilometer = pace,
            averageHeartRateBpm = split.averageHeartRateBpm,
            cadenceStepsPerMinute = cadence,
            strideLengthMeters = stride,
            gradePercent = grade?.let { it * 100 },
            gradeAdjustedPaceSecondsPerKilometer = flatPace,
            powerWatts = power,
        )
    }

    /** The steps in [from, to), each minute counting by its overlap, and the milliseconds the minutes cover; null when none overlaps. */
    private fun stepsIn(steps: List<StepsInMinute>, from: Instant, to: Instant): Pair<Double, Long>? {
        var total = 0.0
        var covered = 0L
        for (minute in steps) {
            val start = minute.minuteStart.toEpochMilli()
            val overlap = min(to.toEpochMilli(), start + 60_000) - max(from.toEpochMilli(), start)
            if (overlap <= 0) continue
            covered += overlap
            total += minute.steps * (overlap / 60_000.0)
        }
        return if (covered > 0) total to covered else null
    }

    private fun List<Int>.chunkedHalves(): Pair<List<Int>, List<Int>> = take(size / 2) to takeLast(size / 2)

    private fun halfPace(rows: List<ActivitySplit>, indices: List<Int>): Double =
        indices.sumOf { rows[it].elapsedMs } / 1000.0 / (indices.sumOf { rows[it].distanceMeters } / 1000.0)

    private fun decoupling(rows: List<ActivitySplit>, analysis: List<RunSplitAnalysis>, first: List<Int>, second: List<Int>): Double? {
        fun efficiency(indices: List<Int>): Double? {
            // On the flat-equivalent pace where the route has altitudes, else on the pace itself.
            fun pace(i: Int) = analysis[i].gradeAdjustedPaceSecondsPerKilometer ?: analysis[i].paceSecondsPerKilometer
            // App heuristic: most of a half's splits need a heart rate.
            val usable = indices.filter { analysis[it].averageHeartRateBpm != null && pace(it) != null }
            if (usable.size < indices.size / 2 + 1) return null
            val speed = usable.sumOf { 1000.0 / pace(it)!! } / usable.size
            val bpm = usable.sumOf { analysis[it].averageHeartRateBpm!! } / usable.size
            return speed / bpm
        }
        val a = efficiency(first) ?: return null
        val b = efficiency(second) ?: return null
        return (a - b) / a * 100
    }

    private fun variation(speeds: List<Double>): Double? {
        if (speeds.size < 3) return null
        val mean = speeds.average()
        return sqrt(speeds.sumOf { (it - mean).pow(2) } / speeds.size) / mean * 100
    }

    /** The mean of a figure over the splits that have it, weighted by their moving time. */
    private fun weighted(rows: List<ActivitySplit>, analysis: List<RunSplitAnalysis>, figure: (RunSplitAnalysis) -> Double?): Double? {
        var sum = 0.0
        var weight = 0.0
        for (i in rows.indices) {
            val value = figure(analysis[i]) ?: continue
            sum += value * rows[i].elapsedMs
            weight += rows[i].elapsedMs
        }
        return if (weight > 0) sum / weight else null
    }
}
