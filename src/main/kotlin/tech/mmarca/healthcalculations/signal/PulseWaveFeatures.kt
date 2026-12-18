package tech.mmarca.healthcalculations.signal

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.stats.medianOrNull

/**
 * One beat of a [PulseWaveWindow]: the shape of the pulse that ends at [peakMillis].
 *
 * All times are milliseconds. A feature that could not be measured on this beat is null; a beat in
 * [PulseWaveWindow.beats] always has an interval, a foot, a rise time and an amplitude.
 *
 * @property peakMillis the systolic peak, on the clock of the window's timestamps.
 * @property intervalMillis the peak-to-peak interval from the previous peak.
 * @property riseMillis the foot (the trough before the upstroke) to the systolic peak.
 * @property widthHalfMillis the pulse width at half the foot-to-peak height; null when the downstroke does
 *   not fall below half height before the next pulse.
 * @property bOverA the second derivative's early-systolic minimum (b) over its upstroke maximum (a); negative.
 * @property augmentationProxy see [PulseWaveFeatures]: (b - c) / a on the second derivative; null with no
 *   late-systolic maximum c.
 * @property amplitude foot-to-peak height in the sensor's own units, only comparable inside one window.
 */
class PulseBeat(
    val peakMillis: Double,
    val intervalMillis: Double,
    val riseMillis: Double,
    val widthHalfMillis: Double?,
    val bOverA: Double?,
    val augmentationProxy: Double?,
    val amplitude: Double,
)

/**
 * The pulse-wave features of one window: the usable [beats] and their medians.
 *
 * @property detectedBeats beats the detector found (before any was dropped).
 * @property signalQuality 0..1, the share of detected beats that gave a full set of base features times
 *   how regular their intervals are. A heuristic ranking, not a calibrated probability.
 * @property motionLevel the caller's motion measure for the window, null when it had none.
 * The medians are over the beats that have the feature, null with fewer than half of the usable beats.
 */
class PulseWaveWindow(
    val beats: List<PulseBeat>,
    val detectedBeats: Int,
    val signalQuality: Double,
    val motionLevel: Double?,
    val intervalMillis: Double,
    val riseMillis: Double,
    val widthHalfMillis: Double?,
    val bOverA: Double?,
    val augmentationProxy: Double?,
) {
    val usableBeats: Int get() = beats.size
}

/**
 * Pulse-wave shape features from a short raw PPG window, such as the 25 Hz window the watch records
 * ([PpgBeats.SAMPLE_RATE_HZ]).
 *
 * Per beat: the rise time (foot to systolic peak), the pulse width at half height, the peak-to-peak
 * interval and a second-derivative reflection proxy; for the window, their medians (a median, not a
 * mean, so one badly detected beat moves nothing) and a quality figure. [extract] returns null when the
 * window is too noisy to say anything.
 *
 * What this is and is not:
 *  - These are descriptors of the waveform. This file makes no claim about blood pressure; whether any
 *    of them tracks it for a given wearer is for a validation against a reference device to find out.
 *  - At 25 Hz one sample is 40 ms. A rise time on a wrist is roughly 100 to 250 ms, so it is only 3 to 6
 *    samples long: the parabola through the foot and the peak and the median over many beats give a
 *    finer number than 40 ms, but not a more accurate one. Expect a bias of a few tens of milliseconds
 *    (the 8 Hz low-pass used here smooths the upstroke), constant for a wearer and window length, and
 *    changes below about 20 ms are inside what this can resolve. Compare a wearer against themselves,
 *    never a figure against another sensor's.
 *  - The reflection feature is a PROXY. The aging index of the acceleration plethysmogram, (b - c - d - e) / a,
 *    needs the waves d and e, which are one or two samples wide at 25 Hz. This keeps a, b and c only:
 *    [PulseBeat.bOverA] and (b - c) / a. It is a shape number, not an arterial-stiffness measurement.
 *  - The amplitude is in the sensor's units; no feature here depends on its scale.
 *
 * Pure; one window is some tens of thousands of operations.
 */
object PulseWaveFeatures {

    /** Pass-band top of the shape signal. Beat detection uses 4 Hz, which would erase the notch and the b/c waves. */
    const val HIGH_CUT_HZ = 8.0

    /** A window shorter than this (first to last sample) is not used: too few beats for a median. */
    const val MIN_WINDOW_MILLIS = 20_000.0

    /** Fewest usable beats for a window; the detector drops 5 s at each end, so a 30 s window at rest keeps about 20 to 30. */
    const val MIN_USABLE_BEATS = 12

    /** Below this [PulseWaveWindow.signalQuality] the window is dropped. */
    const val MIN_SIGNAL_QUALITY = 0.5

    private const val STEP_MILLIS = 1000.0 / PpgBeats.SAMPLE_RATE_HZ
    private const val SAMPLE_RATE = PpgBeats.SAMPLE_RATE_HZ

    private const val MIN_INTERVAL_MILLIS = 300.0
    private const val MAX_INTERVAL_MILLIS = 2_000.0

    /** A beat's interval must be within this share of the window's median interval. */
    private const val INTERVAL_TOLERANCE = 0.3

    /** The trough before the upstroke is looked for after this share of the interval past the previous peak. */
    private const val FOOT_SEARCH_START = 0.35

    /** The rise may take at most this share of the interval. */
    private const val MAX_RISE_SHARE = 0.6

    /** A beat whose height is below this share of the window's median height is a mis-detection. */
    private const val MIN_AMPLITUDE_SHARE = 0.4

    /** b is looked for until this long after the systolic peak. */
    private const val B_AFTER_PEAK_MILLIS = 200.0

    /** c is looked for until this share of the interval past the peak. */
    private const val C_SEARCH_SHARE = 0.5

    /** Interval variation (standard deviation over median) at which the regularity factor reaches zero. */
    private const val IRREGULAR_CV = 0.25

    /**
     * The features of a window of raw PPG, or null when it is too noisy, too short, has a gap over
     * [PpgBeats.MAX_GAP_MILLIS], or too moved.
     *
     * @param motionLevel the caller's own motion measure for the window (any unit), null if unknown.
     * @param maxMotionLevel the window is dropped when [motionLevel] is above this; null never drops.
     * @param beatTimesMillis beat times from [PpgBeats.detect] when the caller already has them.
     */
    fun extract(
        timesMillis: DoubleArray,
        values: DoubleArray,
        motionLevel: Double? = null,
        maxMotionLevel: Double? = null,
        beatTimesMillis: DoubleArray? = null,
    ): PulseWaveWindow? {
        require(timesMillis.size == values.size)
        if (motionLevel != null && maxMotionLevel != null && motionLevel > maxMotionLevel) return null
        if (timesMillis.size < 2 || timesMillis.last() - timesMillis.first() < MIN_WINDOW_MILLIS) return null
        val x = PpgBeats.conditioned(timesMillis, values, HIGH_CUT_HZ) ?: return null
        val beatTimes = beatTimesMillis ?: PpgBeats.detect(timesMillis, values) ?: return null
        if (beatTimes.size < 3) return null
        val positions = DoubleArray(beatTimes.size) { (beatTimes[it] - timesMillis[0]) / STEP_MILLIS }
        val medianInterval = (1 until positions.size).map { (positions[it] - positions[it - 1]) * STEP_MILLIS }
            .medianOrNull() ?: return null
        val d2 = DoubleArray(x.size) { i ->
            if (i == 0 || i == x.size - 1) 0.0 else (x[i + 1] - 2 * x[i] + x[i - 1]) * SAMPLE_RATE * SAMPLE_RATE
        }
        val measured = (1 until positions.size).mapNotNull { k ->
            measureBeat(x, d2, positions[k - 1], positions[k], medianInterval, timesMillis[0])
        }
        val typicalAmplitude = measured.map { it.amplitude }.medianOrNull() ?: return null
        val beats = measured.filter { it.amplitude >= MIN_AMPLITUDE_SHARE * typicalAmplitude }
        if (beats.size < MIN_USABLE_BEATS) return null
        val quality = quality(beats.size, positions.size - 1, positions)
        if (quality < MIN_SIGNAL_QUALITY) return null
        return PulseWaveWindow(
            beats = beats,
            detectedBeats = positions.size,
            signalQuality = quality,
            motionLevel = motionLevel,
            intervalMillis = beats.map { it.intervalMillis }.median(),
            riseMillis = beats.map { it.riseMillis }.median(),
            widthHalfMillis = beats.mapNotNull { it.widthHalfMillis }.medianIfHalf(beats.size),
            bOverA = beats.mapNotNull { it.bOverA }.medianIfHalf(beats.size),
            augmentationProxy = beats.mapNotNull { it.augmentationProxy }.medianIfHalf(beats.size),
        )
    }

    private fun List<Double>.median(): Double = checkNotNull(medianOrNull())

    private fun List<Double>.medianIfHalf(of: Int): Double? = if (size * 2 >= of) medianOrNull() else null

    private fun quality(usable: Int, pairs: Int, positions: DoubleArray): Double {
        val intervals = (1 until positions.size).map { positions[it] - positions[it - 1] }
        val mean = intervals.average()
        val sd = sqrt(intervals.sumOf { (it - mean) * (it - mean) } / intervals.size)
        val regularity = (1.0 - (sd / mean) / IRREGULAR_CV).coerceIn(0.0, 1.0)
        return usable.toDouble() / pairs * regularity
    }

    /** The beat that ends at [peak] (a position in samples), or null when its base features do not hold. */
    private fun measureBeat(
        x: DoubleArray,
        d2: DoubleArray,
        previousPeak: Double,
        peak: Double,
        medianIntervalMillis: Double,
        startMillis: Double,
    ): PulseBeat? {
        val interval = (peak - previousPeak) * STEP_MILLIS
        if (interval !in MIN_INTERVAL_MILLIS..MAX_INTERVAL_MILLIS) return null
        if (abs(interval - medianIntervalMillis) > INTERVAL_TOLERANCE * medianIntervalMillis) return null
        val span = peak - previousPeak
        val footFrom = ceil(previousPeak + FOOT_SEARCH_START * span).toInt()
        val peakIndex = localMax(x, peak.roundToInt())
        if (footFrom < 1 || peakIndex + 2 >= x.size || footFrom >= peakIndex - 1) return null
        val footIndex = (footFrom until peakIndex).minBy { x[it] }
        val foot = refine(x, footIndex, minimum = true)
        val top = refine(x, peakIndex, minimum = false)
        val height = x[peakIndex] - x[footIndex]
        if (height <= 0) return null
        val rise = (top - foot) * STEP_MILLIS
        if (rise < 2 * STEP_MILLIS || rise > MAX_RISE_SHARE * interval) return null
        val half = x[footIndex] + 0.5 * height
        val width = widthAt(x, footIndex, peakIndex, half, (peakIndex + 0.9 * span).toInt())
        val (bOverA, proxy) = secondDerivative(d2, footIndex, peakIndex, span)
        return PulseBeat(
            peakMillis = startMillis + top * STEP_MILLIS,
            intervalMillis = interval,
            riseMillis = rise,
            widthHalfMillis = width,
            bOverA = bOverA,
            augmentationProxy = proxy,
            amplitude = height,
        )
    }

    /** The highest sample within one of [index]. */
    private fun localMax(x: DoubleArray, index: Int): Int {
        val from = (index - 1).coerceAtLeast(0)
        val to = (index + 1).coerceAtMost(x.size - 1)
        return (from..to).maxBy { x[it] }
    }

    /** The extremum of the parabola through [i] and its neighbours, in samples. */
    private fun refine(x: DoubleArray, i: Int, minimum: Boolean): Double {
        if (i < 1 || i > x.size - 2) return i.toDouble()
        val denominator = x[i - 1] - 2 * x[i] + x[i + 1]
        if (denominator == 0.0 || (denominator > 0) != minimum) return i.toDouble()
        return i + (0.5 * (x[i - 1] - x[i + 1]) / denominator).coerceIn(-0.5, 0.5)
    }

    /** Time above [level] around the peak, interpolated at both crossings; null when the downstroke never crosses. */
    private fun widthAt(x: DoubleArray, footIndex: Int, peakIndex: Int, level: Double, lastIndex: Int): Double? {
        var up = peakIndex
        while (up > footIndex && x[up] > level) up--
        if (x[up] > level) return null
        val upCross = up + (level - x[up]) / (x[up + 1] - x[up])
        var down = peakIndex
        val limit = lastIndex.coerceAtMost(x.size - 1)
        while (down < limit && x[down] > level) down++
        if (x[down] > level) return null
        val downCross = down - 1 + (x[down - 1] - level) / (x[down - 1] - x[down])
        return (downCross - upCross) * STEP_MILLIS
    }

    /** b over a, and (b - c) over a; each null when its wave is not a clear extremum. */
    private fun secondDerivative(d2: DoubleArray, footIndex: Int, peakIndex: Int, span: Double): Pair<Double?, Double?> {
        val ia = (footIndex..peakIndex).maxBy { d2[it] }
        val a = d2[ia]
        if (a <= 0) return null to null
        val bEnd = (peakIndex + ceil(B_AFTER_PEAK_MILLIS / STEP_MILLIS).toInt()).coerceAtMost(d2.size - 2)
        if (ia + 1 > bEnd) return null to null
        val ib = (ia..bEnd).minBy { d2[it] }
        val b = d2[ib]
        if (b >= 0 || ib == ia || ib == bEnd) return null to null
        val cEnd = (peakIndex + floor(C_SEARCH_SHARE * span).toInt()).coerceAtMost(d2.size - 2)
        val c = (ib + 1 until cEnd).filter { d2[it] > d2[it - 1] && d2[it] >= d2[it + 1] }.maxByOrNull { d2[it] }
        return b / a to c?.let { (b - d2[it]) / a }
    }
}
