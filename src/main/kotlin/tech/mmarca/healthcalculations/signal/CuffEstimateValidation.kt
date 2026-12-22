package tech.mmarca.healthcalculations.signal

import kotlin.math.abs
import kotlin.math.sqrt

/** A pulse-wave feature, or a context value, a cuff estimate could rest on. */
enum class CuffEstimateFeature { INTERVAL, RISE, WIDTH, B_OVER_A, AUGMENTATION, HOUR_OF_DAY, PULSE }

/**
 * One cuff reading with the pulse-wave window paired to it ([CuffPulseWavePairing]), as the offline validation
 * needs it. Plain numbers: the app maps its own rows onto this. A feature the window did not give is null.
 *
 * @property cuffAtMillis when the cuff reading was taken; the identity of the reading, so a reading counts once.
 * @property gapMillis the distance of the window's middle from the cuff reading.
 * @property signalQuality 0..1, the window's confidence ([PulseWaveWindow.confidence]); a window below
 *   [PulseWaveFeatures.GOOD_CONFIDENCE] is kept but not used.
 * @property motionLevel the window's accelerometer spread in m/s², null when the watch had no reading.
 */
class CuffEstimateSample(
    val cuffAtMillis: Long,
    val gapMillis: Long,
    val usableBeats: Int,
    val signalQuality: Double,
    val motionLevel: Double?,
    val intervalMillis: Double,
    val riseMillis: Double?,
    val widthHalfMillis: Double?,
    val bOverA: Double?,
    val augmentationProxy: Double?,
    val hourOfDay: Int?,
    val pulseBpm: Int,
    val systolicMmHg: Int,
    val diastolicMmHg: Int,
) {
    internal fun value(feature: CuffEstimateFeature): Double? = when (feature) {
        CuffEstimateFeature.INTERVAL -> intervalMillis
        CuffEstimateFeature.RISE -> riseMillis
        CuffEstimateFeature.WIDTH -> widthHalfMillis
        CuffEstimateFeature.B_OVER_A -> bOverA
        CuffEstimateFeature.AUGMENTATION -> augmentationProxy
        CuffEstimateFeature.HOUR_OF_DAY -> hourOfDay?.toDouble()
        CuffEstimateFeature.PULSE -> pulseBpm.toDouble()
    }
}

enum class CuffEstimateStatus {
    /** Fewer than [CuffEstimateValidation.MIN_PAIRS] pairs survive the quality filter. */
    NOT_ENOUGH_PAIRS,

    /** Enough pairs, but the model does not beat the constant mean clearly enough, or its effect flips sign. */
    NOT_VALIDATED,

    /** A model on one or two features beat the baseline for both pressures and held its sign. */
    VALIDATED,
}

/** Pearson r of one [feature] with each pressure over the [pairs] that have the feature; null when undefined (under 3 pairs, or no spread). */
data class FeatureCorrelation(
    val feature: CuffEstimateFeature,
    val pairs: Int,
    val systolicR: Double?,
    val diastolicR: Double?,
)

/**
 * The cross-validated outcome for one pressure. Every figure is from leave-one-out predictions made without the
 * reading predicted, the choice of [features] included (a nested selection), in mmHg.
 *
 * @property features the one or two features that did best over all pairs; what a later estimate would use.
 * @property improvement how much smaller the model's MAE is than the baseline's, 0..1 (negative when worse).
 * @property signStable every refit without one pair gave each feature's effect the sign it has over all pairs.
 * @property rangeMmHg 1.96 times [modelSd]: the error range an estimate would be shown with.
 */
data class CuffTargetValidation(
    val features: List<CuffEstimateFeature>,
    val baselineMae: Double,
    val baselineSd: Double,
    val modelMae: Double,
    val modelSd: Double,
    val improvement: Double,
    val signStable: Boolean,
    val rangeMmHg: Double,
) {
    val passes: Boolean
        get() = improvement >= CuffEstimateValidation.MIN_IMPROVEMENT && signStable
}

/**
 * The outcome of [CuffEstimateValidation.validate]. [systolic] and [diastolic] are null when the pairs are
 * too few or no feature was present in every pair.
 */
data class CuffEstimateResult(
    val status: CuffEstimateStatus,
    val inputPairs: Int,
    val validPairs: Int,
    val requiredPairs: Int,
    val correlations: List<FeatureCorrelation>,
    val systolic: CuffTargetValidation?,
    val diastolic: CuffTargetValidation?,
)

/**
 * The offline check whether a blood-pressure estimate from the pulse-wave features is worth showing at all.
 * Nothing here estimates a pressure for the wearer: it reports whether a simple model, a straight line on one or
 * two of [CuffEstimateFeature], predicts a cuff reading it has not seen better than the constant mean of the other readings.
 *
 * The pairs are filtered first ([MAX_GAP_MILLIS], [PulseWaveFeatures.MIN_USABLE_BEATS],
 * [PulseWaveFeatures.GOOD_CONFIDENCE], [MAX_MOTION_LEVEL]); fewer than [MIN_PAIRS] left is
 * [CuffEstimateStatus.NOT_ENOUGH_PAIRS]. Only features present in every remaining pair are candidates. The
 * model is leave-one-out cross-validated, and the choice among the candidate lines is made inside each fold
 * so picking the best of many does not flatter the result. It is [CuffEstimateStatus.VALIDATED] only when, for
 * systolic and for diastolic, the cross-validated MAE is at least [MIN_IMPROVEMENT] below the baseline's and
 * every refit keeps the sign of each feature's effect. The thresholds are app heuristics, not a standard, and a
 * pass is a gate for showing a labelled experimental estimate, not a claim of accuracy. Pure.
 *
 * Pairs: a calibration point is 3 cuff readings per point (Lee et al. 2021, Clin Hypertens 27:4,
 * doi:10.1186/s40885-020-00158-8; see [CuffPulseWavePairing]); the 10 pairs here are for validation ([MIN_PAIRS], an app
 * heuristic), counted over many such readings.
 *
 * Evidence: not the ESH protocol for cuffless devices, which also tests calibration stability over time (Stergiou et al.,
 * J Hypertens 2023;41:2074, doi:10.1097/HJH.0000000000003483). App heuristic: no published source for
 * [MIN_PAIRS], [MAX_PAIRS], [MIN_IMPROVEMENT], [MAX_GAP_MILLIS] or [MAX_MOTION_LEVEL].
 */
object CuffEstimateValidation {

    const val MIN_PAIRS = 10
    const val MAX_GAP_MILLIS = 15L * 60 * 1000
    const val MIN_IMPROVEMENT = 0.2

    /** The newest usable pairs the validation looks at; older ones are left out. */
    const val MAX_PAIRS = 60

    /** The window's accelerometer spread, m/s², above which it is not still enough (app heuristic). */
    const val MAX_MOTION_LEVEL = 0.5

    private const val RANGE_Z = 1.96
    private const val RIDGE = 1e-6
    private const val MIN_SD = 1e-9
    private const val MIN_CORRELATION_PAIRS = 3

    /** Whether [sample] is good enough to be validated on. */
    fun usable(sample: CuffEstimateSample): Boolean =
        sample.gapMillis <= MAX_GAP_MILLIS &&
            sample.usableBeats >= PulseWaveFeatures.MIN_USABLE_BEATS &&
            sample.signalQuality >= PulseWaveFeatures.GOOD_CONFIDENCE &&
            (sample.motionLevel?.let { it <= MAX_MOTION_LEVEL } ?: true)

    fun validate(samples: List<CuffEstimateSample>): CuffEstimateResult {
        // One row per cuff reading (the closest window), so a held-out reading is never also in the training set; the
        // newest MAX_PAIRS readings, which also bounds the cubic cost of the nested cross-validation.
        val valid = samples.filter(::usable)
            .groupBy { it.cuffAtMillis }
            .map { (_, rows) -> rows.minBy { it.gapMillis } }
            .sortedBy { it.cuffAtMillis }
            .takeLast(MAX_PAIRS)
        val correlations = CuffEstimateFeature.entries.map { correlation(it, valid) }
        if (valid.size < MIN_PAIRS) {
            return CuffEstimateResult(CuffEstimateStatus.NOT_ENOUGH_PAIRS, samples.size, valid.size, MIN_PAIRS, correlations, null, null)
        }
        val candidates = CuffEstimateFeature.entries.filter { f -> valid.all { it.value(f)?.isFinite() == true } }
        val subsets = candidates.map { listOf(it) } + candidates.flatMapIndexed { i, a -> candidates.drop(i + 1).map { listOf(a, it) } }
        if (subsets.isEmpty()) {
            return CuffEstimateResult(CuffEstimateStatus.NOT_VALIDATED, samples.size, valid.size, MIN_PAIRS, correlations, null, null)
        }
        val matrix = valid.map { s -> DoubleArray(candidates.size) { checkNotNull(s.value(candidates[it])) } }
        val systolic = target(matrix, DoubleArray(valid.size) { valid[it].systolicMmHg.toDouble() }, candidates, subsets)
        val diastolic = target(matrix, DoubleArray(valid.size) { valid[it].diastolicMmHg.toDouble() }, candidates, subsets)
        val status = if (systolic.passes && diastolic.passes) CuffEstimateStatus.VALIDATED else CuffEstimateStatus.NOT_VALIDATED
        return CuffEstimateResult(status, samples.size, valid.size, MIN_PAIRS, correlations, systolic, diastolic)
    }

    private fun correlation(feature: CuffEstimateFeature, valid: List<CuffEstimateSample>): FeatureCorrelation {
        val have = valid.filter { it.value(feature)?.isFinite() == true }
        if (have.size < MIN_CORRELATION_PAIRS) return FeatureCorrelation(feature, have.size, null, null)
        val x = have.map { checkNotNull(it.value(feature)) }
        return FeatureCorrelation(
            feature,
            have.size,
            pearson(x, have.map { it.systolicMmHg.toDouble() }),
            pearson(x, have.map { it.diastolicMmHg.toDouble() }),
        )
    }

    private fun pearson(x: List<Double>, y: List<Double>): Double? {
        val mx = x.average()
        val my = y.average()
        val sxx = x.sumOf { (it - mx) * (it - mx) }
        val syy = y.sumOf { (it - my) * (it - my) }
        if (sxx < MIN_SD || syy < MIN_SD) return null
        return (x.indices.sumOf { (x[it] - mx) * (y[it] - my) } / sqrt(sxx * syy)).takeIf { it.isFinite() }
    }

    private fun target(x: List<DoubleArray>, y: DoubleArray, candidates: List<CuffEstimateFeature>, subsets: List<List<CuffEstimateFeature>>): CuffTargetValidation {
        val columns = subsets.map { s -> s.map { candidates.indexOf(it) } }
        val all = x.indices.toList()
        val best = columns[bestSubset(x, y, all, columns)]
        val modelErrors = DoubleArray(x.size)
        val baselineErrors = DoubleArray(x.size)
        for (i in all) {
            val train = all.filter { it != i }
            val chosen = columns[bestSubset(x, y, train, columns)]
            modelErrors[i] = predict(x, y, train, chosen, x[i]) - y[i]
            baselineErrors[i] = train.map { y[it] }.average() - y[i]
        }
        val full = fit(x, y, all, best)
        val stable = full != null && all.all { i ->
            val refit = fit(x, y, all.filter { it != i }, best)
            refit != null && refit.beta.indices.all { j -> refit.beta[j] * full.beta[j] > 0.0 }
        }
        val modelMae = modelErrors.map(::abs).average()
        val baselineMae = baselineErrors.map(::abs).average()
        val modelSd = sd(modelErrors)
        return CuffTargetValidation(
            features = best.map { candidates[it] },
            baselineMae = baselineMae,
            baselineSd = sd(baselineErrors),
            modelMae = modelMae,
            modelSd = modelSd,
            improvement = if (baselineMae > MIN_SD) (baselineMae - modelMae) / baselineMae else 0.0,
            signStable = stable,
            rangeMmHg = RANGE_Z * modelSd,
        )
    }

    /** The index of the subset with the smallest leave-one-out MAE over [rows]. */
    private fun bestSubset(x: List<DoubleArray>, y: DoubleArray, rows: List<Int>, columns: List<List<Int>>): Int =
        columns.indices.minBy { c ->
            rows.sumOf { i -> abs(predict(x, y, rows.filter { it != i }, columns[c], x[i]) - y[i]) }
        }

    private fun predict(x: List<DoubleArray>, y: DoubleArray, train: List<Int>, cols: List<Int>, row: DoubleArray): Double {
        val line = fit(x, y, train, cols)
        return line?.predict(row) ?: train.map { y[it] }.average()
    }

    private fun sd(values: DoubleArray): Double {
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    /** A line on standardised columns: [beta] is per standard deviation of each column in [cols], so signs compare across fits. */
    private class Line(val cols: List<Int>, val meanY: Double, val means: DoubleArray, val sds: DoubleArray, val beta: DoubleArray) {
        fun predict(row: DoubleArray): Double =
            meanY + cols.indices.sumOf { j -> beta[j] * (row[cols[j]] - means[j]) / sds[j] }
    }

    /** Ridge-stabilised least squares on one or two columns; null when a column is constant or the system is singular. */
    private fun fit(x: List<DoubleArray>, y: DoubleArray, rows: List<Int>, cols: List<Int>): Line? {
        val n = rows.size
        val means = DoubleArray(cols.size) { j -> rows.sumOf { x[it][cols[j]] } / n }
        val sds = DoubleArray(cols.size) { j -> sqrt(rows.sumOf { (x[it][cols[j]] - means[j]).let { d -> d * d } } / n) }
        if (sds.any { it < MIN_SD }) return null
        val meanY = rows.sumOf { y[it] } / n
        val z = rows.map { r -> DoubleArray(cols.size) { j -> (x[r][cols[j]] - means[j]) / sds[j] } }
        val b = DoubleArray(cols.size) { j -> rows.indices.sumOf { z[it][j] * (y[rows[it]] - meanY) } / n }
        val beta = if (cols.size == 1) {
            doubleArrayOf(b[0] / (1.0 + RIDGE))
        } else {
            val a12 = rows.indices.sumOf { z[it][0] * z[it][1] } / n
            val a11 = 1.0 + RIDGE
            val det = a11 * a11 - a12 * a12
            if (abs(det) < MIN_SD) return null
            doubleArrayOf((a11 * b[0] - a12 * b[1]) / det, (a11 * b[1] - a12 * b[0]) / det)
        }
        return Line(cols, meanY, means, sds, beta)
    }
}
