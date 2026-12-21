package tech.mmarca.healthcalculations.insights

import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.SleepMinuteKind

/**
 * Finds the night's sleep period time window on the grid before any minute
 * is scored, as the actigraphy literature does, from two signals:
 *
 * - the arm angle (HDCZA, van Hees et al. 2018, Sci Rep 8:12975, doi:10.1038/s41598-018-31266-z): the 5-minute rolling median of
 *   the z-angle's successive change falls below a threshold set from the
 *   recording's own quiet level (15 × its 10th percentile, bounded); blocks
 *   of at least 30 minutes, gaps under 60 minutes merged, the longest block
 *   is the window. C-statistic 0.83–0.86 against polysomnography.
 * - the heart rate (Perez-Pozuelo, Posa and colleagues 2022, Sci Rep, doi:10.1038/s41598-022-11792-7): minutes whose
 *   heart rate sits below a quantile of the recording's distribution,
 *   smoothed with a 5-minute median, sequences under 20 minutes dropped and
 *   gaps under 90 minutes merged, the longest sequence is the window.
 *
 * The angle window is the envelope; the heart rate window only tightens
 * its end, never its onset and never widens it, and is ignored when the
 * two barely overlap: the heart rate keeps falling for an hour after sleep
 * onset, so the paper's onsets ran 20 to 40 minutes late against
 * polysomnography while its offsets were within 15 minutes. A minute the
 * watch was not worn for breaks every block. Pure and deterministic.
 */
object SptWindowDetector {

    /**
     * What found the window. [SLEEP_WAKE] is no detector's: neither found one, and
     * [WearSleepEstimator] took the span of [SleepWakeModel]'s sleep instead.
     */
    enum class Source { ANGLE, HEART_RATE, BOTH, SLEEP_WAKE }

    /** Grid indices, `[onset, end)`. */
    data class SptWindow(val onset: Int, val end: Int, val source: Source) {
        val length: Int get() = end - onset
    }

    data class Config(
        /** Half the HDCZA rolling median window: 5 minutes. */
        val angleMedianHalf: Int = 2,
        val anglePercentile: Float = 0.10f,
        val angleThresholdFactor: Float = 15f,
        /**
         * Degrees per five seconds. GGIR bounds the threshold too. On the
         * polysomnography nights the sleeping z-angle change sits at 0.0 to
         * 0.2 degrees, so the 10th percentile is zero and the floor decides:
         * at 0.2 restless sleep broke the window (accuracy 0.73, seven nights
         * unfound), at 1.0 the window mostly held (0.88, two unfound), at 1.5
         * it holds (0.90, one unfound); 2.0 changes nothing more.
         */
        val angleThresholdMinDeg: Float = 1.5f,
        val angleThresholdMaxDeg: Float = 2.5f,
        val angleBlockMinMinutes: Int = 30,
        val angleGapMergeMinutes: Int = 60,
        /**
         * The share of the recording's minutes expected asleep. 0.325 for a
         * 24-hour recording in the paper, 0.80 for a night-only one; the
         * phone pulls the 20-hour night window, where 8 hours is 0.40.
         */
        val heartRateQuantile: Float = 0.40f,
        val heartRateMedianHalf: Int = 2,
        val heartRateMinSequenceMinutes: Int = 20,
        /** The longest stretch between two pulse samples that is drawn as a line, when no window was found without. */
        val heartRateFillMinutes: Int = 30,
        val heartRateGapMergeMinutes: Int = 90,
        /**
         * Whether the heart rate window may tighten the angle window's end.
         * Off: on the polysomnography nights the tightening cut two nights
         * short by an hour or more (REM raises the pulse late in the night)
         * and raised the offset error from 13.6 to 21.9 minutes. The heart
         * rate window still stands in when the arm angle finds no window.
         */
        val useHeartRateWindow: Boolean = false,
        /** Below this overlap with the angle window the heart rate window is ignored. */
        val minOverlapShare: Float = 0.5f,
        /** How far above the window's median pulse a minute before it may still be taken into the night, bpm. */
        val onsetPulseMarginBpm: Int = 10,
        /** The longest stretch an onset is taken back over, minutes. */
        val maxOnsetExtensionMinutes: Int = 300,
        /** Measured minutes with movement, within ten, from which the wearer is up and the onset stops. */
        val onsetMaxTurns: Int = 3,
        /** Pulse readings the window needs for its median to count. */
        val onsetPulseMinSamples: Int = 10,
        /** A window with fewer worn minutes than this is no night. */
        val minWornMinutes: Int = 180,
    )

    fun detect(grid: WearMinuteGrid, wear: WearStates, config: Config = Config()): SptWindow? =
        findWindow(grid, wear, config)?.let { earlierOnset(it, grid, wear, config) }

    /**
     * The window's onset, taken back through minutes without arm readings while the pulse stays near the
     * night's own. The arm angle can only call a minute still where it has readings, so a night's first hours,
     * recorded while the processor dozed before the sleep hold began, are left out of an angle window although
     * the pulse shows them: a pulse within [Config.onsetPulseMarginBpm] of the window's median (a seven-minute
     * median, so one reading does not decide), no more than [Config.onsetMaxTurns] minutes in ten the arm was measured moving in, the watch worn,
     * and at most [Config.maxOnsetExtensionMinutes]. A minute the arm was measured in is never taken over, and
     * neither is one the watch marked awake (the screen on): a glance at the phone is evidence for that minute
     * alone, not a turn to tally against the budget, since a wearer can lie just as still and low-pulsed
     * watching something as falling asleep.
     */
    private fun earlierOnset(window: SptWindow, grid: WearMinuteGrid, wear: WearStates, config: Config): SptWindow {
        val inside = (window.onset until window.end).mapNotNull { index -> grid.heartRate[index].takeIf { wear.isWorn(index) && !it.isNaN() } }
        if (inside.size < config.onsetPulseMinSamples) return window
        val limit = inside.sorted()[inside.size / 2] + config.onsetPulseMarginBpm
        var onset = window.onset
        var absent = 0
        val moving = ArrayDeque<Boolean>()
        while (onset > 0 && window.onset - onset < config.maxOnsetExtensionMinutes) {
            val before = onset - 1
            // A minute the watch wrote no row for (it was busy, or its write was late) is no reason to stop; a longer gap is.
            if (wear.reasons[before] == NotWornReason.ABSENT && ++absent <= ONSET_ABSENT_BRIDGE_MINUTES) {
                onset = before
                continue
            }
            if (!wear.isWorn(before)) break
            if (grid.kinds[before] == SleepMinuteKind.AWAKE) break
            absent = 0
            // A turn in bed is a measured minute with movement; several in a few minutes are a wearer who is up.
            moving.addFirst(grid.sampleCount[before] > 0 && !grid.flags[before].isSparse && grid.movement[before] > 0f)
            if (moving.size > ONSET_MOVING_SPAN) moving.removeLast()
            if (moving.count { it } > config.onsetMaxTurns) break
            val bpm = pulseNear(grid, before, window.end) ?: break
            if (bpm > limit) break
            onset = before
        }
        return if (onset == window.onset) window else window.copy(onset = onset, source = if (window.source == Source.HEART_RATE) Source.HEART_RATE else Source.BOTH)
    }

    private const val ONSET_MEDIAN_MINUTES = 7
    private const val ONSET_NEAREST_PULSE_MINUTES = 10

    /** The median pulse of the [ONSET_MEDIAN_MINUTES] from [index], or with none in them the nearest pulse within ten minutes either way; null with none. */
    private fun pulseNear(grid: WearMinuteGrid, index: Int, end: Int): Float? {
        val near = (index until minOf(index + ONSET_MEDIAN_MINUTES, end)).mapNotNull { grid.heartRate[it].takeIf { bpm -> !bpm.isNaN() } }
        if (near.isNotEmpty()) return near.sorted()[near.size / 2]
        for (distance in 1..ONSET_NEAREST_PULSE_MINUTES) {
            for (at in intArrayOf(index - distance, index + distance)) {
                if (at in 0 until grid.size && !grid.heartRate[at].isNaN()) return grid.heartRate[at]
            }
        }
        return null
    }
    private const val ONSET_ABSENT_BRIDGE_MINUTES = 5
    private const val ONSET_MOVING_SPAN = 10

    private fun findWindow(grid: WearMinuteGrid, wear: WearStates, config: Config): SptWindow? {
        val angle = angleWindow(grid, wear, config)
        val heart = if (config.useHeartRateWindow || angle == null) heartRateWindow(grid, wear, config) else null
        val window = when {
            angle == null && heart == null -> return null
            angle == null -> SptWindow(heart!!.first, heart.last + 1, Source.HEART_RATE)
            heart == null -> SptWindow(angle.first, angle.last + 1, Source.ANGLE)
            else -> tighten(angle, heart, config)
        }
        if (wornIn(window, wear) >= config.minWornMinutes) return window
        // The arm angle's window is too short for a night where the movement is thin (a recording the
        // processor dozed through: most minutes have no samples). The heart rate window may still hold one.
        val pulse = heart ?: heartRateWindow(grid, wear, config) ?: return null
        // Where the two windows touch, the night runs from the first onset to the last end: the angle window
        // holds the still stretch the thin movement could find, the heart rate window the rest of the night.
        val fallback = if (angle != null && gapBetween(angle, pulse) <= config.heartRateGapMergeMinutes) {
            SptWindow(minOf(angle.first, pulse.first), maxOf(angle.last, pulse.last) + 1, Source.BOTH)
        } else {
            SptWindow(pulse.first, pulse.last + 1, Source.HEART_RATE)
        }
        return fallback.takeIf { wornIn(it, wear) >= config.minWornMinutes }
    }

    /** Minutes between two inclusive ranges; zero or less where they touch or overlap. */
    private fun gapBetween(a: IntRange, b: IntRange): Int = maxOf(a.first, b.first) - minOf(a.last, b.last) - 1

    private fun wornIn(window: SptWindow, wear: WearStates): Int {
        var worn = 0
        for (index in window.onset until window.end) if (wear.isWorn(index)) worn++
        return worn
    }

    private fun tighten(angle: IntRange, heart: IntRange, config: Config): SptWindow {
        val overlap = maxOf(0, minOf(angle.last, heart.last) - maxOf(angle.first, heart.first) + 1)
        if (overlap < config.minOverlapShare * (angle.last - angle.first + 1)) return SptWindow(angle.first, angle.last + 1, Source.ANGLE)
        val end = if (heart.last in angle) heart.last + 1 else angle.last + 1
        val source = if (end == angle.last + 1) Source.ANGLE else Source.BOTH
        return SptWindow(angle.first, end, source)
    }

    /** HDCZA on the per-minute z-angle change. Inclusive grid indices, or null. */
    fun angleWindow(grid: WearMinuteGrid, wear: WearStates, config: Config): IntRange? {
        val n = grid.size
        val change = FloatArray(n) { index ->
            if (wear.isWorn(index)) grid.zAngleDelta[index] else Float.NaN
        }
        val smoothed = carryForward(rollingMedian(change, config.angleMedianHalf))
        val quiet = percentile(smoothed, config.anglePercentile) ?: return null
        val threshold = (config.angleThresholdFactor * quiet).coerceIn(config.angleThresholdMinDeg, config.angleThresholdMaxDeg)
        val still = BooleanArray(n) { index -> !smoothed[index].isNaN() && smoothed[index] < threshold }
        return longestBlock(still, wear, config.angleBlockMinMinutes, config.angleGapMergeMinutes)
    }

    /**
     * The heart rate quantile method. Inclusive grid indices, or null. A night recorded with a pulse
     * every few minutes (the watch's power save) leaves most minutes without one and so no run long
     * enough; then the minutes between two pulses no more than
     * [Config.heartRateFillMinutes] of it is drawn on the line between two samples, and the method is tried again. A night that was found is not touched.
     */
    fun heartRateWindow(grid: WearMinuteGrid, wear: WearStates, config: Config): IntRange? =
        heartRateWindow(grid, wear, config, fillMinutes = 0) ?: heartRateWindow(grid, wear, config, config.heartRateFillMinutes)

    private fun heartRateWindow(grid: WearMinuteGrid, wear: WearStates, config: Config, fillMinutes: Int): IntRange? {
        val n = grid.size
        val measured = FloatArray(n) { index -> if (wear.isWorn(index)) grid.heartRate[index] else Float.NaN }
        val rate = if (fillMinutes > 0) interpolated(measured, fillMinutes) else measured
        val cutoff = percentile(rate, config.heartRateQuantile) ?: return null
        val low = FloatArray(n) { index -> if (rate[index].isNaN()) Float.NaN else if (rate[index] <= cutoff) 1f else 0f }
        val smoothed = rollingMedian(low, config.heartRateMedianHalf)
        val asleep = BooleanArray(n) { index -> !smoothed[index].isNaN() && smoothed[index] >= 0.5f }
        return longestBlock(asleep, wear, config.heartRateMinSequenceMinutes, config.heartRateGapMergeMinutes)
    }

    /**
     * [values], a pulse every few minutes, as a pulse every minute: each sample first becomes the median of
     * itself and its two neighbouring samples (one lone spike, an arm lifted, is not carried to its
     * neighbours), then the minutes between two samples no more than [gap] apart are drawn on the line between
     * them. A minute further from a sample than that stays NaN.
     */
    private fun interpolated(values: FloatArray, gap: Int): FloatArray {
        val at = values.indices.filter { !values[it].isNaN() }
        val steady = at.mapIndexed { i, index ->
            val around = listOf(values[at[maxOf(0, i - 1)]], values[index], values[at[minOf(at.size - 1, i + 1)]]).sorted()
            around[1]
        }
        val out = FloatArray(values.size) { Float.NaN }
        for (i in at.indices) {
            out[at[i]] = steady[i]
            val next = at.getOrNull(i + 1) ?: continue
            if (next - at[i] > gap) continue
            for (index in at[i] + 1 until next) {
                val share = (index - at[i]).toFloat() / (next - at[i])
                out[index] = steady[i] + (steady[i + 1] - steady[i]) * share
            }
        }
        return out
    }

    /**
     * Runs of [flag] at least [minMinutes] long; a gap shorter than
     * [mergeMinutes] between two runs joins them unless the watch was not
     * worn somewhere in it. The longest merged run wins, the earlier on a tie.
     */
    private fun longestBlock(flag: BooleanArray, wear: WearStates, minMinutes: Int, mergeMinutes: Int): IntRange? {
        val runs = ArrayList<IntRange>()
        var start = -1
        for (index in 0..flag.size) {
            val on = index < flag.size && flag[index] && wear.isWorn(index)
            if (on && start < 0) start = index
            if (!on && start >= 0) {
                if (index - start >= minMinutes) runs += start until index
                start = -1
            }
        }
        if (runs.isEmpty()) return null
        val merged = ArrayList<IntRange>()
        for (run in runs) {
            val previous = merged.lastOrNull()
            if (previous != null && run.first - previous.last - 1 < mergeMinutes &&
                (previous.last + 1 until run.first).all { wear.isWorn(it) }
            ) {
                merged[merged.size - 1] = previous.first..run.last
            } else {
                merged += run
            }
        }
        return merged.maxWithOrNull(compareBy<IntRange> { it.last - it.first }.thenByDescending { it.first })
    }

    /**
     * A minute without a value takes the last one seen (and the first one
     * seen, before any). A watch that dozes keeps only the last 48 seconds
     * of its accelerometer buffer between wake-ups, so a quiet night is
     * mostly minutes with a handful of samples and no valid angle epoch;
     * the arm was no less still for it.
     */
    internal fun carryForward(values: FloatArray): FloatArray {
        val out = values.copyOf()
        var last = Float.NaN
        for (index in out.indices) {
            if (out[index].isNaN()) out[index] = last else last = out[index]
        }
        val first = out.firstOrNull { !it.isNaN() } ?: return out
        for (index in out.indices) {
            if (out[index].isNaN()) out[index] = first else break
        }
        return out
    }

    /** The median of the finite values within ±[half]; NaN where none. */
    internal fun rollingMedian(values: FloatArray, half: Int): FloatArray = FloatArray(values.size) { index ->
        val picked = ArrayList<Float>(2 * half + 1)
        for (at in maxOf(0, index - half)..minOf(values.size - 1, index + half)) {
            if (!values[at].isNaN()) picked += values[at]
        }
        if (picked.isEmpty()) Float.NaN else {
            picked.sort()
            val n = picked.size
            if (n % 2 == 1) picked[n / 2] else (picked[n / 2 - 1] + picked[n / 2]) / 2f
        }
    }

    /** The [share] quantile of the finite values (nearest rank), or null when there are none. */
    internal fun percentile(values: FloatArray, share: Float): Float? {
        val finite = values.filter { !it.isNaN() }.sorted()
        if (finite.isEmpty()) return null
        val rank = (share * finite.size).toInt().coerceIn(0, finite.size - 1)
        return finite[rank]
    }

    /** Population standard deviation of the finite values within ±[half]; NaN with fewer than four. */
    internal fun rollingSd(values: FloatArray, half: Int): FloatArray = FloatArray(values.size) { index ->
        var count = 0
        var sum = 0.0
        for (at in maxOf(0, index - half)..minOf(values.size - 1, index + half)) {
            if (values[at].isNaN()) continue
            count++
            sum += values[at]
        }
        if (count < 4) Float.NaN else {
            val mean = sum / count
            var squares = 0.0
            for (at in maxOf(0, index - half)..minOf(values.size - 1, index + half)) {
                if (values[at].isNaN()) continue
                squares += (values[at] - mean) * (values[at] - mean)
            }
            sqrt(squares / count).toFloat()
        }
    }
}
