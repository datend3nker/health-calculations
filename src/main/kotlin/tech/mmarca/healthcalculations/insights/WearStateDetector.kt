package tech.mmarca.healthcalculations.insights

import kotlin.math.sqrt

/** Whether the watch was on a wrist during a minute. */
enum class WearState { WORN, NOT_WORN }

/** Why a minute is [WearState.NOT_WORN], in the order the rules fire. */
enum class NotWornReason {
    /** The watch recorded nothing for the minute. */
    ABSENT,

    /** On the charger. Definitive. */
    CHARGING,

    /** The off-body sensor said so. */
    OFF_BODY,

    /** Heart rate was being recorded and the sensor saw no pulse for longer than a dropout. */
    NO_PULSE,

    /** Still by the 13 mg rule (see [WearStateDetector]) for two hours or more, and no pulse anywhere in them. App heuristic. */
    STILL_NO_PULSE,
}

/** The verdict per grid minute, with counts for the night summary. */
class WearStates(val states: Array<WearState>, val reasons: Array<NotWornReason?>) {
    val size: Int get() = states.size
    val wornMinutes: Int get() = states.count { it == WearState.WORN }
    val notWornMinutes: Int get() = size - wornMinutes
    val reasonCounts: Map<NotWornReason, Int>
        get() = reasons.filterNotNull().groupingBy { it }.eachCount()

    fun isWorn(index: Int): Boolean = states[index] == WearState.WORN
}

/**
 * Decides, per minute, whether the watch was worn, so a watch on a table
 * or a charger can never be scored as sleep. Instantaneous evidence first
 * (charging, off-body, no pulse), then an accelerometer rule. The
 * off-body sensor is rule 1 and decides alone where the watch has it.
 *
 * The accelerometer rule takes GGIR's threshold and window length (not GGIR's whole rule: this one tests the
 * standard deviation in a window centred on each minute, so neighbouring windows overlap), adapted from van Hees et al. 2011
 * (PLoS One 6(7):e22922, doi:10.1371/journal.pone.0022922): there a 30-minute block
 * is non-wear when the standard deviation is under 3.0 mg on at least two of the
 * three axes (or the range under 50 mg); GGIR's later default is a 60-minute window
 * with 13 mg, which is what [Config] uses. The 13 mg and 60 minutes are GGIR's
 * choice, not from that paper, and were not re-checked against GGIR's source here.
 * The pulse condition and the two-hour rule below are app heuristics with no
 * published source. A wrist in deep sleep can be that still too, so here the rule
 * fires only when no minute of the hour carried a pulse: a table has no
 * pulse, a sleeper does. Without a pulse to tell them apart (no grant, or
 * the watch saving power) the stillness must also last: a sleeper turns
 * within two hours, a watch left on the nightstand does not (in 156 of 158
 * polysomnography nights no still stretch reached two hours: an observation on
 * this app's own nights, not a published figure).
 *
 * The window's standard deviation is pooled exactly from the per-minute
 * means and standard deviations the watch sends, weighted by sample count.
 * Pure and deterministic.
 */
object WearStateDetector {

    data class Config(
        /** The window, minutes, centred on the minute. GGIR's default hour (van Hees 2011 used 30-minute blocks). */
        val windowMinutes: Int = 60,
        /** GGIR's default: 13 mg (van Hees 2011: 3.0 mg over 30-minute blocks). */
        val stillSdG: Float = 0.013f,
        /** "At least two of three axes." */
        val stillAxes: Int = 2,
        /** A pulse gap this short inside a worn stretch is a sensor dropout, not a bare wrist. */
        val pulseGapToleranceMinutes: Int = 2,
        /** A still stretch without a pulse shorter than this is a sleeper, not a table. */
        val stillNoPulseMinutes: Int = 120,
    )

    fun detect(grid: WearMinuteGrid, config: Config = Config()): WearStates {
        val n = grid.size
        val states = Array(n) { WearState.WORN }
        val reasons = arrayOfNulls<NotWornReason>(n)

        for (index in 0 until n) {
            val reason = when {
                !grid.present[index] -> NotWornReason.ABSENT
                grid.flags[index].isCharging -> NotWornReason.CHARGING
                grid.flags[index].isOffBody -> NotWornReason.OFF_BODY
                else -> null
            }
            if (reason != null) {
                states[index] = WearState.NOT_WORN
                reasons[index] = reason
            }
        }
        markPulseGaps(grid, states, reasons, config)
        markStillWithoutPulse(grid, states, reasons, config)
        return WearStates(states, reasons)
    }

    /** Runs of recorded-but-pulseless minutes longer than the tolerance, while heart rate was being recorded. */
    private fun markPulseGaps(grid: WearMinuteGrid, states: Array<WearState>, reasons: Array<NotWornReason?>, config: Config) {
        var runStart = -1
        for (index in 0..grid.size) {
            val pulseless = index < grid.size && states[index] == WearState.WORN &&
                grid.flags[index].heartRateRecording && !grid.hasPulse(index)
            if (pulseless) {
                if (runStart < 0) runStart = index
                continue
            }
            if (runStart >= 0 && index - runStart > config.pulseGapToleranceMinutes) {
                for (at in runStart until index) {
                    states[at] = WearState.NOT_WORN
                    reasons[at] = NotWornReason.NO_PULSE
                }
            }
            runStart = -1
        }
    }

    /**
     * The accelerometer rule, with prefix sums so every window is O(1): per
     * axis `var = Σn(sd² + mean²)/Σn − (Σn·mean/Σn)²` over the recorded
     * minutes of the window.
     */
    private fun markStillWithoutPulse(grid: WearMinuteGrid, states: Array<WearState>, reasons: Array<NotWornReason?>, config: Config) {
        val n = grid.size
        val half = config.windowMinutes / 2
        val samples = LongArray(n + 1)
        val weightedMean = Array(3) { DoubleArray(n + 1) }
        val weightedSquare = Array(3) { DoubleArray(n + 1) }
        val pulses = IntArray(n + 1)
        for (index in 0 until n) {
            val count = if (grid.present[index]) grid.sampleCount[index] else 0
            samples[index + 1] = samples[index] + count
            pulses[index + 1] = pulses[index] + if (grid.hasPulse(index)) 1 else 0
            for (axis in 0 until 3) {
                val mean = grid.meanG[axis][index].toDouble()
                val sd = grid.sdG[axis][index].toDouble()
                weightedMean[axis][index + 1] = weightedMean[axis][index] + count * mean
                weightedSquare[axis][index + 1] = weightedSquare[axis][index] + count * (sd * sd + mean * mean)
            }
        }
        val still = BooleanArray(n)
        for (index in 0 until n) {
            if (states[index] != WearState.WORN) continue
            val from = maxOf(0, index - half)
            val to = minOf(n, index + half)
            val count = samples[to] - samples[from]
            if (count == 0L || pulses[to] - pulses[from] > 0) continue
            var stillAxes = 0
            for (axis in 0 until 3) {
                val mean = (weightedMean[axis][to] - weightedMean[axis][from]) / count
                val variance = (weightedSquare[axis][to] - weightedSquare[axis][from]) / count - mean * mean
                val sd = if (variance > 0.0) sqrt(variance) else 0.0
                if (sd < config.stillSdG) stillAxes++
            }
            still[index] = stillAxes >= config.stillAxes
        }
        var runStart = -1
        for (index in 0..n) {
            if (index < n && still[index]) {
                if (runStart < 0) runStart = index
                continue
            }
            if (runStart >= 0 && index - runStart >= config.stillNoPulseMinutes) {
                for (at in runStart until index) {
                    states[at] = WearState.NOT_WORN
                    reasons[at] = NotWornReason.STILL_NO_PULSE
                }
            }
            runStart = -1
        }
    }
}
