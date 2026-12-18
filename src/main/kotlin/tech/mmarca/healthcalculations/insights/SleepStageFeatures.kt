package tech.mmarca.healthcalculations.insights

import kotlin.math.max
import kotlin.math.round
import kotlin.math.sqrt

/**
 * The per-minute features [SleepStageModel]'s trees read, computed exactly as they were for
 * training: rolling windows centred on the minute over the whole grid, the heart rate relative to
 * the night (from onset to the grid's end), and every heart rate feature then ranked within the
 * night's worn minutes. Rows are the minutes `[onset, end)`.
 */
internal class SleepStageFeatures private constructor(private val columns: Map<String, DoubleArray>) {

    /** The grid's series this needs, indexed by grid position; NaN means none. */
    class Input(
        val movement: FloatArray,
        val heartRate: FloatArray,
        val heartRateSd: FloatArray,
        val zAngleDelta: FloatArray,
        val zAngleMin: FloatArray,
        val zAngleMax: FloatArray,
    )

    fun value(column: String, row: Int): Double = columns.getValue(column)[row]

    companion object {
        val MOTION_COLUMNS = listOf(
            "mv_c3", "mvmax_c3", "mv_c5", "mvmax_c5", "mv_c11", "mvmax_c11", "mv_c21", "mvmax_c21",
            "mv_c61", "mvmax_c61", "mv_tr10", "mv_tr30", "zr_c5", "zd_c5", "zr_c11", "zd_c11", "zr_c31", "zd_c31",
            "hr_rel", "hr_rel_p10", "hr_c5", "hrsd_c5", "hr_c11", "hrsd_c11", "hr_c31", "hrsd_c31",
            "hr_dog", "hr_dog_sd", "hrsd_in", "hr_slope", "since_onset_h",
        )
        val HEART_COLUMNS = MOTION_COLUMNS.filter { it.startsWith("hr") || it == "since_onset_h" }

        private const val MIN_SPREAD_BPM = 3.0
        private const val SLOPE_MINUTES = 10

        fun of(input: Input, onset: Int, end: Int, known: BooleanArray): SleepStageFeatures {
            val n = input.movement.size
            val mv = DoubleArray(n) { input.movement[it].toDouble().orZero() }
            val zr = DoubleArray(n) { (input.zAngleMax[it].toDouble() - input.zAngleMin[it].toDouble()).orZero() }
            val zd = DoubleArray(n) { input.zAngleDelta[it].toDouble().orZero() }
            val bpm = interpolate(DoubleArray(n) { input.heartRate[it].toDouble() })
            val hrSd = DoubleArray(n) { input.heartRateSd[it].toDouble().orZero() }

            val night = bpm.copyOfRange(onset, n).filter { !it.isNaN() }.sorted()
            val median = quantile(night, 0.5)
            val p10 = quantile(night, 0.1)
            val spread = (quantile(night, 0.9) - p10).let { if (it.isNaN() || it < MIN_SPREAD_BPM) MIN_SPREAD_BPM else it }

            val all = HashMap<String, DoubleArray>()
            for (w in intArrayOf(3, 5, 11, 21, 61)) {
                all["mv_c$w"] = centred(mv, w, 1, ::mean)
                all["mvmax_c$w"] = centred(mv, w, 1) { it.max() }
            }
            for (w in intArrayOf(10, 30)) all["mv_tr$w"] = trailing(mv, w)
            for (w in intArrayOf(5, 11, 31)) {
                all["zr_c$w"] = centred(zr, w, 1) { it.max() }
                all["zd_c$w"] = centred(zd, w, 1, ::median)
            }
            all["hr_rel"] = DoubleArray(n) { (bpm[it] - median) / spread }
            all["hr_rel_p10"] = DoubleArray(n) { (bpm[it] - p10) / spread }
            for (w in intArrayOf(5, 11, 31)) {
                val m = centred(bpm, w, 1, ::mean)
                all["hr_c$w"] = DoubleArray(n) { (m[it] - median) / spread }
                val sd = centred(bpm, w, 2, ::sampleSd)
                all["hrsd_c$w"] = DoubleArray(n) { sd[it].orZero() / spread }
            }
            val m5 = centred(bpm, 5, 1, ::mean)
            val m21 = centred(bpm, 21, 1, ::mean)
            val dog = DoubleArray(n) { (m5[it] - m21[it]) / spread }
            all["hr_dog"] = dog
            all["hr_dog_sd"] = centred(dog, 11, 2, ::sampleSd).also { for (i in it.indices) it[i] = it[i].orZero() }
            all["hrsd_in"] = DoubleArray(n) { hrSd[it] / spread }
            all["hr_slope"] = DoubleArray(n) { if (it < SLOPE_MINUTES) 0.0 else (bpm[it] - bpm[it - SLOPE_MINUTES]).orZero() / spread }
            all["since_onset_h"] = DoubleArray(n) { (it - onset) / 60.0 }

            val rows = HashMap<String, DoubleArray>()
            for ((name, series) in all) {
                val inNight = series.copyOfRange(onset, end)
                rows[name] = if (name.startsWith("hr")) rankWithin(roundedForRank(inNight), known) else inNight
            }
            return SleepStageFeatures(rows)
        }

        private fun Double.orZero() = if (isNaN()) 0.0 else this

        /**
         * Six decimals, half to even as numpy rounds, before ranking: the rolling windows leave float noise (a
         * constant window's spread is not exactly 0) that would otherwise break ties differently than in training.
         */
        private fun roundedForRank(values: DoubleArray): DoubleArray =
            DoubleArray(values.size) { if (values[it].isNaN()) Double.NaN else round(values[it] * RANK_SCALE) / RANK_SCALE }

        private const val RANK_SCALE = 1e6

        /** Linear interpolation over missing values; the ends take the nearest value. All NaN stays NaN. */
        internal fun interpolate(values: DoubleArray): DoubleArray {
            val out = values.copyOf()
            val known = values.indices.filter { !values[it].isNaN() }
            if (known.isEmpty()) return out
            for (i in 0 until known.first()) out[i] = values[known.first()]
            for (i in known.last() + 1 until values.size) out[i] = values[known.last()]
            for (k in 0 until known.size - 1) {
                val a = known[k]
                val b = known[k + 1]
                for (i in a + 1 until b) out[i] = values[a] + (values[b] - values[a]) * (i - a) / (b - a)
            }
            return out
        }

        /** A window of [width] minutes centred on each, clipped at the ends, over its non-missing values. */
        private fun centred(values: DoubleArray, width: Int, minCount: Int, reduce: (DoubleArray) -> Double): DoubleArray {
            val half = width / 2
            return DoubleArray(values.size) { i ->
                val window = (max(0, i - half)..minOf(values.size - 1, i + half)).map { values[it] }.filter { !it.isNaN() }
                if (window.size < minCount) Double.NaN else reduce(window.toDoubleArray())
            }
        }

        private fun trailing(values: DoubleArray, width: Int): DoubleArray = DoubleArray(values.size) { i ->
            mean((max(0, i - width + 1)..i).map { values[it] }.toDoubleArray())
        }

        private fun mean(values: DoubleArray): Double = values.sum() / values.size

        private fun median(values: DoubleArray): Double = quantile(values.sorted(), 0.5)

        /** The standard deviation with n - 1, as pandas' rolling std. */
        private fun sampleSd(values: DoubleArray): Double {
            val m = mean(values)
            return sqrt(values.sumOf { (it - m) * (it - m) } / (values.size - 1))
        }

        /** The linear-interpolation quantile of sorted values, as numpy's default; NaN for none. */
        private fun quantile(sorted: List<Double>, q: Double): Double {
            if (sorted.isEmpty()) return Double.NaN
            val position = q * (sorted.size - 1)
            val low = position.toInt()
            val high = minOf(low + 1, sorted.size - 1)
            return sorted[low] + (sorted[high] - sorted[low]) * (position - low)
        }

        /** Each known row's percentile rank among the known rows (ties averaged, as pandas' rank(pct=True)); NaN elsewhere. */
        internal fun rankWithin(values: DoubleArray, known: BooleanArray): DoubleArray {
            val rows = values.indices.filter { known[it] && !values[it].isNaN() }.sortedBy { values[it] }
            val out = DoubleArray(values.size) { Double.NaN }
            var i = 0
            while (i < rows.size) {
                var j = i
                while (j + 1 < rows.size && values[rows[j + 1]] == values[rows[i]]) j++
                val rank = (i + j) / 2.0 + 1.0
                for (k in i..j) out[rows[k]] = rank / rows.size
                i = j + 1
            }
            return out
        }
    }
}
