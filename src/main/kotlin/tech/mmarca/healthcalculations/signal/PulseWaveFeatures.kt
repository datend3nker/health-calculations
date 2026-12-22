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
 * @property signalQuality 0..1, the window's confidence ([PulseWaveConfidence.value]): how far the window can be
 *   trusted as a measurement of the pulse wave. A heuristic ranking, not a calibrated probability; [reliability]
 *   sorts it into good and low, and the stored name is kept for the rows already written.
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

    /** [signalQuality] under its meaning: 0..1. */
    val confidence: Double get() = signalQuality

    /** The same as a whole percent, for display. */
    val confidencePercent: Int get() = PulseWaveConfidence.percent(signalQuality)

    val reliability: PulseWaveReliability get() = PulseWaveReliability.of(signalQuality)
}

/** How far a window is to be trusted, from its confidence. */
enum class PulseWaveReliability {
    /** At or above [PulseWaveFeatures.HIGH_CONFIDENCE]. */
    HIGH,

    /** At or above [PulseWaveFeatures.GOOD_CONFIDENCE]: usable for the comparison with a cuff. */
    MEDIUM,

    /** Below [PulseWaveFeatures.GOOD_CONFIDENCE]: reported with its confidence, but not used for the comparison. */
    LOW,
    ;

    companion object {
        fun of(confidence: Double): PulseWaveReliability = when {
            confidence >= PulseWaveFeatures.HIGH_CONFIDENCE -> HIGH
            confidence >= PulseWaveFeatures.GOOD_CONFIDENCE -> MEDIUM
            else -> LOW
        }
    }
}

/**
 * How far one window can be trusted, 0..1, as the product of six factors that each lie in 0..1 (one weak factor
 * lowers the whole, which is the point):
 *  - [usableShare]: the square of usable beats over the beats the detector found between its pulses, so a window whose
 *    beats half fail the per-beat gates is paid for twice;
 *  - [regularity]: 1 minus the robust spread of the intervals (1.4826 x the median absolute deviation over the median)
 *    over [PulseWaveFeatures.ROBUST_IRREGULAR_CV]. The median and the deviation about it are not moved by a single
 *    interval that is a mis-detection, where the standard deviation was;
 *  - [cleanliness]: 1 minus four times the share of intervals further than the beat tolerance from the median, so the
 *    outliers the regularity forgives are still paid for, but by their number, not by their size;
 *  - [motion]: 1 at rest down to 0.5 at the caller's own motion limit, or [PulseWaveFeatures.MOTION_SCALE] m/s² without one (1 when the caller had no level);
 *  - [count]: 0.7 with [PulseWaveFeatures.MIN_USABLE_BEATS] usable beats up to 1 with [PulseWaveFeatures.FULL_COUNT_BEATS];
 *  - [polarity]: the skewness of the window's waveform samples, once turned right way up (Elgendi 2016, "Optimal signal
 *    quality index for photoplethysmogram signals", Bioengineering 3(4):21, doi:10.3390/bioengineering3040021: of eight
 *    indices, skewness separated excellent from acceptable and unfit PPG best). A clean pulse train is skewed (positive);
 *    1 from [PulseWaveFeatures.CERTAIN_SKEW] on, down to [PulseWaveFeatures.POLARITY_FLOOR] (0.7, app heuristic) at a symmetric or negatively skewed signal. The name is kept
 *    from the earlier version, which read the skew of the signal's steps: the same factor now sits a little lower or
 *    higher per window, so confidence values shift slightly; which way the sensor points is still decided by the steps.
 *    Elgendi's indices were tested on 106 PPG recordings of 60 s (abstract; the sensor and sampling rate were not re-read here); no validation at the wrist at 25 Hz was found, and
 *    [PulseWaveFeatures.CERTAIN_SKEW] is an app heuristic.
 */
class PulseWaveConfidence(
    val usableShare: Double,
    val regularity: Double,
    val cleanliness: Double,
    val motion: Double,
    val count: Double,
    val polarity: Double,
) {
    val value: Double
        get() = (usableShare * regularity * cleanliness * motion * count * polarity).coerceIn(0.0, 1.0)

    val percent: Int get() = percent(value)

    companion object {
        /**
         * The whole percent of [confidence], cut off and not rounded: 49.6 % is 49 and still low, so a percent never
         * reads as good or high when the confidence itself is not ([PulseWaveReliability.of] on percent / 100 agrees).
         */
        fun percent(confidence: Double): Int = floor(confidence.coerceIn(0.0, 1.0) * 100 + 1e-9).toInt()
    }
}

/** Why [PulseWaveFeatures.diagnose] returned no window. */
enum class PulseWaveRejection {
    /** The caller's motion level was above its limit. */
    MOTION,

    /** The window spans less than [PulseWaveFeatures.MIN_WINDOW_MILLIS]. */
    TOO_SHORT,

    /** Two samples are further apart than [PpgBeats.MAX_GAP_MILLIS]. */
    GAP,

    /** The beat detector found no rhythm, or fewer than three beats. */
    NO_RHYTHM,

    /** Fewer than [PulseWaveFeatures.MIN_USABLE_BEATS] beats kept their base features and their height. */
    FEW_USABLE_BEATS,

    /** The window's confidence is below [PulseWaveFeatures.MIN_CONFIDENCE]: it is not a pulse signal worth reporting. */
    LOW_QUALITY,
}

/** Why one detected beat gave no measured pulse; counted in [PulseWaveDiagnosis.beatRejections]. */
enum class BeatRejection {
    INTERVAL_RANGE,
    INTERVAL_DEVIATION,
    FOOT_WINDOW,
    NO_HEIGHT,
    RISE_TOO_SHORT,
    RISE_TOO_LONG,
}

/**
 * What [PulseWaveFeatures.diagnose] saw: the [window] (null when [rejection] is set) and the counts at
 * each gate. Only numbers about the window, never its samples.
 *
 * @property samples the number of samples.
 * @property spanMillis first to last sample.
 * @property longestGapMillis the largest distance between two samples.
 * @property detectedBeats beats the detector found (0 when it did not run).
 * @property measuredBeats beats that gave their base features.
 * @property usableBeats measured beats that also passed the amplitude filter.
 * @property signalQuality the window's confidence, null when it was not computed.
 * @property confidence its parts, null when it was not computed.
 * @property medianIntervalMillis the detected beats' median interval, null when not computed.
 * @property beatRejections per reason, the beats dropped (only non-zero counts).
 * @property upsideDown the sensor's signal fell with each pulse and was turned around before measuring.
 */
class PulseWaveDiagnosis(
    val window: PulseWaveWindow?,
    val rejection: PulseWaveRejection?,
    val samples: Int,
    val spanMillis: Double,
    val longestGapMillis: Double,
    val detectedBeats: Int,
    val measuredBeats: Int,
    val usableBeats: Int,
    val signalQuality: Double?,
    val medianIntervalMillis: Double?,
    val beatRejections: Map<BeatRejection, Int>,
    val upsideDown: Boolean = false,
    val confidence: PulseWaveConfidence? = null,
)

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
 *  - Evidence: method from finger PPG, unvalidated on wrist PPG at 25 Hz: the second derivative of the finger PPG and its b/a ratio (Takazawa et al., Hypertension 1998;32:365,
 *    doi:10.1161/01.hyp.32.2.365; Millasseau et al., J Hypertens 2006;24:1449, doi:10.1097/01.hjh.0000239277.05068.87).
 *    Those are finger PPG at high sampling rates; no validation from 25 Hz wrist PPG was found. App heuristic:
 *    no published source for the constants here (the 8 Hz low-pass, the beat bounds, the confidence score).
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

    /** App heuristic: from this [PulseWaveWindow.signalQuality] (the confidence) a window is good: the cuff comparison uses it. */
    const val GOOD_CONFIDENCE = 0.5

    /** App heuristic: from this confidence a window is high, in words. */
    const val HIGH_CONFIDENCE = 0.75

    /** App heuristic: below this confidence the window is dropped as no pulse signal: the one hard rejection for quality. */
    const val MIN_CONFIDENCE = 0.1

    /** App heuristic: usable beats from which the beat count adds nothing to the confidence. */
    const val FULL_COUNT_BEATS = 30

    /** App heuristic: the robust interval spread (over the median) at which the regularity factor reaches zero. */
    const val ROBUST_IRREGULAR_CV = 0.4

    /** App heuristic: the motion level, m/s², at which the motion factor is 0.5, when the caller gave no limit of its own (else that limit). */
    const val MOTION_SCALE = 0.3

    /** App heuristic: the least the polarity factor gives, so a wide, nearly symmetric pulse (skew near 0) is lowered, not rejected. */
    const val POLARITY_FLOOR = 0.7

    /** App heuristic: the skewness of the (upright) waveform samples from which the polarity factor is 1: set so the synthetic clean pulse trains of the tests (about 0.4 to 0.5) reach it, not fitted to wrist recordings. */
    const val CERTAIN_SKEW = 0.4

    private const val STEP_MILLIS = 1000.0 / PpgBeats.SAMPLE_RATE_HZ
    private const val SAMPLE_RATE = PpgBeats.SAMPLE_RATE_HZ

    /** App heuristic: what each outlier interval costs the cleanliness: four times its share of the intervals. */
    private const val OUTLIER_WEIGHT = 4.0

    /** The standard deviation of a normal distribution over its median absolute deviation. */
    private const val MAD_TO_SD = 1.4826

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

    /**
     * The features of a window of raw PPG, or null when it is too noisy, too short, has a gap over
     * [PpgBeats.MAX_GAP_MILLIS], or too moved.
     *
     * @param motionLevel the caller's own motion measure for the window (any unit), null if unknown.
     * @param maxMotionLevel the window is dropped when [motionLevel] is above this; null never drops.
     * @param beatTimesMillis beat times from [PpgBeats.detect] on [values] as they came, when the caller already
     *   has them: the pulse peaks when the signal is upright, the feet (the maxima of a signal that falls with
     *   each pulse) when it is upside down. Both ways [PpgBeats.detect] is run on [values], never on a turned copy.
     */
    fun extract(
        timesMillis: DoubleArray,
        values: DoubleArray,
        motionLevel: Double? = null,
        maxMotionLevel: Double? = null,
        beatTimesMillis: DoubleArray? = null,
    ): PulseWaveWindow? = diagnose(timesMillis, values, motionLevel, maxMotionLevel, beatTimesMillis).window

    /**
     * [extract] with the reason when it returns nothing and the counts at each gate: which gate a real
     * sensor's windows fail is read from here. The counts are numbers about the window, never its samples.
     * [PulseWaveDiagnosis.window] is exactly what [extract] returns.
     */
    fun diagnose(
        timesMillis: DoubleArray,
        values: DoubleArray,
        motionLevel: Double? = null,
        maxMotionLevel: Double? = null,
        beatTimesMillis: DoubleArray? = null,
    ): PulseWaveDiagnosis {
        require(timesMillis.size == values.size)
        val span = if (timesMillis.size < 2) 0.0 else timesMillis.last() - timesMillis.first()
        var longestGap = 0.0
        for (i in 1 until timesMillis.size) longestGap = maxOf(longestGap, timesMillis[i] - timesMillis[i - 1])
        val beatRejects = IntArray(BeatRejection.entries.size)
        var upsideDown = false
        fun report(
            rejection: PulseWaveRejection?,
            window: PulseWaveWindow? = null,
            detected: Int = 0,
            measured: Int = 0,
            usable: Int = 0,
            confidence: PulseWaveConfidence? = null,
            interval: Double? = null,
        ) = PulseWaveDiagnosis(
            window, rejection, timesMillis.size, span, longestGap, detected, measured, usable, confidence?.value, interval,
            BeatRejection.entries.associateWith { beatRejects[it.ordinal] }.filterValues { it > 0 },
            upsideDown, confidence,
        )
        if (motionLevel != null && maxMotionLevel != null && motionLevel > maxMotionLevel) {
            return report(PulseWaveRejection.MOTION)
        }
        if (timesMillis.size < 2 || span < MIN_WINDOW_MILLIS) return report(PulseWaveRejection.TOO_SHORT)
        var x = PpgBeats.conditioned(timesMillis, values, HIGH_CUT_HZ) ?: return report(PulseWaveRejection.GAP)
        // A sensor may report light absorbed (it falls with each pulse) or light returned (it rises); the
        // beat is the rise either way. Decide by which edge is steeper, and turn the signal around if the
        // falling one is.
        val skew = stepSkew(x)
        val inverted = skew < 0
        upsideDown = inverted
        if (inverted) x = DoubleArray(x.size) { -x[it] }
        // Detection runs on the signal as it came, so it finds the same edge in both cases: the systolic
        // peak when upright, the foot when upside down. A turned-around copy would let the dicrotic wave pass
        // for a second beat. When upside down, each systolic peak is then the top of the turned signal
        // between two feet, and the rhythm (median interval, regularity) is read from the feet.
        val detected = beatTimesMillis ?: PpgBeats.detect(timesMillis, values)
            ?: return report(PulseWaveRejection.NO_RHYTHM)
        if (detected.size < 3) return report(PulseWaveRejection.NO_RHYTHM, detected = detected.size)
        val rhythm = DoubleArray(detected.size) { (detected[it] - timesMillis[0]) / STEP_MILLIS }
        val positions = if (inverted) peaksBetween(x, rhythm) else rhythm
        if (positions.size < 3) return report(PulseWaveRejection.NO_RHYTHM, detected = detected.size)
        val medianInterval = (1 until rhythm.size).map { (rhythm[it] - rhythm[it - 1]) * STEP_MILLIS }
            .medianOrNull() ?: return report(PulseWaveRejection.NO_RHYTHM, detected = detected.size)
        val d2 = DoubleArray(x.size) { i ->
            if (i == 0 || i == x.size - 1) 0.0 else (x[i + 1] - 2 * x[i] + x[i - 1]) * SAMPLE_RATE * SAMPLE_RATE
        }
        val measured = (1 until positions.size).mapNotNull { k ->
            measureBeat(x, d2, positions[k - 1], positions[k], medianInterval, timesMillis[0], beatRejects)
        }
        val typicalAmplitude = measured.map { it.amplitude }.medianOrNull()
            ?: return report(PulseWaveRejection.FEW_USABLE_BEATS, detected = rhythm.size, interval = medianInterval)
        val beats = measured.filter { it.amplitude >= MIN_AMPLITUDE_SHARE * typicalAmplitude }
        if (beats.size < MIN_USABLE_BEATS) {
            return report(
                PulseWaveRejection.FEW_USABLE_BEATS, detected = rhythm.size, measured = measured.size,
                usable = beats.size, interval = medianInterval,
            )
        }
        val confidence = confidence(beats.size, positions.size - 1, rhythm, motionLevel, maxMotionLevel, waveformSkew(x))
        if (confidence.value < MIN_CONFIDENCE) {
            return report(
                PulseWaveRejection.LOW_QUALITY, detected = rhythm.size, measured = measured.size,
                usable = beats.size, confidence = confidence, interval = medianInterval,
            )
        }
        val window = PulseWaveWindow(
            beats = beats,
            detectedBeats = rhythm.size,
            signalQuality = confidence.value,
            motionLevel = motionLevel,
            intervalMillis = beats.map { it.intervalMillis }.median(),
            riseMillis = beats.map { it.riseMillis }.median(),
            widthHalfMillis = beats.mapNotNull { it.widthHalfMillis }.medianIfHalf(beats.size),
            bOverA = beats.mapNotNull { it.bOverA }.medianIfHalf(beats.size),
            augmentationProxy = beats.mapNotNull { it.augmentationProxy }.medianIfHalf(beats.size),
        )
        return report(
            null, window, rhythm.size, measured.size, beats.size, confidence, medianInterval,
        )
    }

    /**
     * The skew of the signal's first difference. A pulse rises faster than it decays, so it is positive for a
     * right-way-up pulse train and negative for an upside-down one; its size says how sure that is. Needs a rhythm to
     * say anything; a flat signal reads as 0, which is taken as right way up.
     */
    private fun stepSkew(x: DoubleArray): Double {
        if (x.size < 3) return 0.0
        return skewness(DoubleArray(x.size - 1) { x[it + 1] - x[it] })
    }

    /** The skewness of the waveform's own samples (Elgendi 2016): the third standardised moment; 0 when flat. */
    private fun waveformSkew(x: DoubleArray): Double = if (x.size < 3) 0.0 else skewness(x)

    private fun skewness(d: DoubleArray): Double {
        val mean = d.average()
        val variance = d.sumOf { (it - mean) * (it - mean) } / d.size
        if (variance <= 0.0) return 0.0
        return d.sumOf { (it - mean) * (it - mean) * (it - mean) } / d.size / (variance * sqrt(variance))
    }

    private fun List<Double>.median(): Double = checkNotNull(medianOrNull())

    private fun List<Double>.medianIfHalf(of: Int): Double? = if (size * 2 >= of) medianOrNull() else null

    private fun confidence(usable: Int, pairs: Int, positions: DoubleArray, motionLevel: Double?, maxMotionLevel: Double?, waveformSkew: Double): PulseWaveConfidence {
        // The caller's unit: the limit it dropped by when it gave one, otherwise m/s².
        val motionScale = maxMotionLevel?.takeIf { it > 0.0 } ?: MOTION_SCALE
        val intervals = (1 until positions.size).map { positions[it] - positions[it - 1] }
        val median = intervals.median()
        val deviation = intervals.map { abs(it - median) }.median()
        val regularity = (1.0 - (MAD_TO_SD * deviation / median) / ROBUST_IRREGULAR_CV).coerceIn(0.0, 1.0)
        val outliers = intervals.count { abs(it - median) > INTERVAL_TOLERANCE * median }.toDouble() / intervals.size
        return PulseWaveConfidence(
            usableShare = (usable.toDouble() / pairs).coerceIn(0.0, 1.0).let { it * it },
            regularity = regularity,
            cleanliness = (1.0 - OUTLIER_WEIGHT * outliers).coerceIn(0.0, 1.0),
            motion = motionLevel?.let { 1.0 - 0.5 * (it / motionScale).coerceIn(0.0, 1.0) } ?: 1.0,
            count = 0.7 + 0.3 * ((usable - MIN_USABLE_BEATS).toDouble() / (FULL_COUNT_BEATS - MIN_USABLE_BEATS)).coerceIn(0.0, 1.0),
            polarity = POLARITY_FLOOR + (1.0 - POLARITY_FLOOR) * (waveformSkew / CERTAIN_SKEW).coerceIn(0.0, 1.0),
        )
    }

    /** The beat that ends at [peak] (a position in samples), or null when its base features do not hold. */
    private fun measureBeat(
        x: DoubleArray,
        d2: DoubleArray,
        previousPeak: Double,
        peak: Double,
        medianIntervalMillis: Double,
        startMillis: Double,
        rejects: IntArray,
    ): PulseBeat? {
        fun no(why: BeatRejection): PulseBeat? {
            rejects[why.ordinal]++
            return null
        }
        val interval = (peak - previousPeak) * STEP_MILLIS
        if (interval !in MIN_INTERVAL_MILLIS..MAX_INTERVAL_MILLIS) return no(BeatRejection.INTERVAL_RANGE)
        if (abs(interval - medianIntervalMillis) > INTERVAL_TOLERANCE * medianIntervalMillis) {
            return no(BeatRejection.INTERVAL_DEVIATION)
        }
        val span = peak - previousPeak
        val footFrom = ceil(previousPeak + FOOT_SEARCH_START * span).toInt()
        val peakIndex = localMax(x, peak.roundToInt())
        if (footFrom < 1 || peakIndex + 2 >= x.size || footFrom >= peakIndex - 1) {
            return no(BeatRejection.FOOT_WINDOW)
        }
        val footIndex = (footFrom until peakIndex).minBy { x[it] }
        val foot = refine(x, footIndex, minimum = true)
        val top = refine(x, peakIndex, minimum = false)
        val height = x[peakIndex] - x[footIndex]
        if (height <= 0) return no(BeatRejection.NO_HEIGHT)
        val rise = (top - foot) * STEP_MILLIS
        if (rise < 2 * STEP_MILLIS) return no(BeatRejection.RISE_TOO_SHORT)
        if (rise > MAX_RISE_SHARE * interval) return no(BeatRejection.RISE_TOO_LONG)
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

    /**
     * The systolic peak between each two consecutive [feet] (positions in samples) of a turned-around signal:
     * the highest sample after one foot up to the next, refined to a sub-sample position.
     */
    private fun peaksBetween(x: DoubleArray, feet: DoubleArray): DoubleArray = DoubleArray(feet.size - 1) { k ->
        val from = (floor(feet[k]).toInt() + 1).coerceIn(0, x.size - 1)
        val to = floor(feet[k + 1]).toInt().coerceIn(from, x.size - 1)
        refine(x, (from..to).maxBy { x[it] }, minimum = false)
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
