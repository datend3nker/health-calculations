package tech.mmarca.healthcalculations.insights

import kotlin.math.roundToInt
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.ExerciseSegment
import tech.mmarca.healthcalculations.model.ExerciseSessionRecord
import tech.mmarca.healthcalculations.signal.MovementRhythm
import tech.mmarca.healthcalculations.stats.medianOrNull

/**
 * A cardio machine whose movement the wrist follows, and how its repeat is read: the period is
 * looked for from [minPeriodSeconds] to [maxPeriodSeconds] in windows of [windowSeconds];
 * [halving] takes half the period when the autocorrelation there is at least that share of the
 * best (a stepper's rail moves with every step but often repeats only with every second one);
 * each period is [perPeriod] counted movements (an elliptical's handles go round once a stride,
 * two steps).
 */
enum class CardioMachine(
    val exerciseType: Int,
    val segmentType: Int,
    internal val minPeriodSeconds: Double,
    internal val maxPeriodSeconds: Double,
    internal val windowSeconds: Int,
    internal val halving: Double?,
    internal val perPeriod: Int,
) {
    /** Strokes. */
    ROWING_MACHINE(
        ExerciseSessionRecord.EXERCISE_TYPE_ROWING_MACHINE, ExerciseSegment.EXERCISE_SEGMENT_TYPE_ROWING_MACHINE,
        1.5, 5.0, 15, null, 1,
    ),

    /** Steps. */
    ELLIPTICAL(
        ExerciseSessionRecord.EXERCISE_TYPE_ELLIPTICAL, ExerciseSegment.EXERCISE_SEGMENT_TYPE_ELLIPTICAL,
        0.6, 2.0, 10, null, 2,
    ),

    /** Steps. */
    STAIR_CLIMBING_MACHINE(
        ExerciseSessionRecord.EXERCISE_TYPE_STAIR_CLIMBING_MACHINE, ExerciseSegment.EXERCISE_SEGMENT_TYPE_STAIR_CLIMBING_MACHINE,
        0.4, 1.5, 10, 0.6, 1,
    ),
    ;

    companion object {
        /** The machine of Health Connect's exercise [exerciseType], null for any other exercise. */
        fun ofExerciseType(exerciseType: Int): CardioMachine? = entries.firstOrNull { it.exerciseType == exerciseType }
    }
}

/** One minute on a machine: from and to, in seconds from the recording's start, its rate and count. */
data class MachineMinute(
    val startSeconds: Double,
    val endSeconds: Double,
    /** Strokes or steps a minute. */
    val rate: Double,
    /** Strokes or steps in the minute. */
    val count: Int,
)

/** A machine workout's moving minutes and their totals. */
data class MachineSummary(val machine: CardioMachine, val minutes: List<MachineMinute>) {
    val count: Int get() = minutes.sumOf { it.count }

    /** Strokes or steps a minute over the moving time, null without one. */
    val meanRate: Double?
        get() = minutes.sumOf { it.endSeconds - it.startSeconds }.takeIf { it > 0 }?.let { count * 60.0 / it }
}

/**
 * A rowing machine's strokes, an elliptical's or a stepper's steps from the wrist's accelerometer at
 * [MovementRhythm.HZ], in g, a minute at a time: the median period of the minute's windows (each half
 * a window after the last), the autocorrelation's best lag in [CardioMachine]'s range. A minute in
 * which the wrist barely moves (under [STILL_SD_G]) counts nothing; a last minute shorter than a
 * window is read from the recording's last window. A minute in which the wrist moves without the
 * machine's rhythm (getting on or off it) is counted at its best lag all the same: on the same data
 * set, moving about or playing basketball reaches the autocorrelation a rowing machine's arm does,
 * so no floor tells them apart.
 *
 * Checked on UCI's Daily and Sports Activities (Altun and Barshan, CC BY 4.0): eight people five
 * minutes each on a rowing machine, an elliptical and a stepper, either arm, against the period of
 * a knee's unit where both knees agreed. Minutes within 10 %: rowing 96 %, elliptical 100 %, stepper
 * 99 %; the five minutes' count off by a median of 1.2 %, 0.7 % and 1.1 %, at most 5.8 %, 1.9 % and
 * 4.8 %. Pure.
 */
object MachineAnalysis {
    const val STILL_SD_G: Double = 0.02

    private const val MINUTE = 60 * MovementRhythm.HZ

    fun analyse(x: DoubleArray, y: DoubleArray, z: DoubleArray, machine: CardioMachine): MachineSummary {
        val n = minOf(x.size, y.size, z.size)
        val magnitude = DoubleArray(n) { sqrt(x[it] * x[it] + y[it] * y[it] + z[it] * z[it]) }
        val window = machine.windowSeconds * MovementRhythm.HZ
        val minutes = ArrayList<MachineMinute>()
        var from = 0
        while (from < n) {
            val to = minOf(from + MINUTE, n)
            minuteOf(magnitude, from, to, window, machine)?.let { minutes += it }
            from = to
        }
        return MachineSummary(machine, minutes)
    }

    private fun minuteOf(magnitude: DoubleArray, from: Int, to: Int, window: Int, machine: CardioMachine): MachineMinute? {
        if (sd(magnitude, from, to) < STILL_SD_G) return null
        val periods = ArrayList<Double>()
        var start = from
        while (start + window <= to) {
            period(magnitude, start, window, machine)?.let { periods += it }
            start += window / 2
        }
        // A minute shorter than a window (only the last can be) is read from the window that ends with it.
        if (periods.isEmpty() && to >= window) period(magnitude, to - window, window, machine)?.let { periods += it }
        val period = periods.medianOrNull() ?: return null
        val seconds = (to - from).toDouble() / MovementRhythm.HZ
        val rate = 60.0 / period * machine.perPeriod
        return MachineMinute(from.toDouble() / MovementRhythm.HZ, to.toDouble() / MovementRhythm.HZ, rate, (rate * seconds / 60).roundToInt())
    }

    /** A window's period in seconds, null without movement. */
    private fun period(magnitude: DoubleArray, start: Int, length: Int, machine: CardioMachine): Double? {
        val hz = MovementRhythm.HZ
        val minLag = (machine.minPeriodSeconds * hz).roundToInt()
        val maxLag = minOf((machine.maxPeriodSeconds * hz).roundToInt(), length - 1)
        val r = MovementRhythm.correlations(magnitude, start, length, minLag, maxLag) ?: return null
        fun at(lag: Int) = r[lag - minLag]
        var best = minLag
        for (lag in minLag..maxLag) if (at(lag) > at(best)) best = lag
        machine.halving?.let { share ->
            val half = (best / 2.0).roundToInt()
            val near = (half - 2..half + 2).filter { it in minLag..maxLag }.maxByOrNull { at(it) }
            if (near != null && at(near) >= share * at(best)) best = near
        }
        return best.toDouble() / hz
    }

    private fun sd(values: DoubleArray, from: Int, to: Int): Double {
        val count = to - from
        if (count < 2) return 0.0
        val mean = (from until to).sumOf { values[it] } / count
        return sqrt((from until to).sumOf { (values[it] - mean) * (values[it] - mean) } / count)
    }
}
