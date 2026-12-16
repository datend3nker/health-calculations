package tech.mmarca.healthcalculations.signal

import kotlin.math.abs

/**
 * An ECG trace made fit to keep and to draw, in millivolts. A wrist ECG's samples are not
 * calibrated (the Samsung platform's sit near 190 with a swing of about 12, which no millivolt
 * scale fits), so both steps keep the trace's shape and timing and set its height: the result is
 * relative, not a measured voltage, and no amplitude is read off it. NaN, a sample not got, stays
 * NaN. The heights and the baseline window are app heuristics, chosen for the phone's ECG paper.
 */
object EcgTrace {

    /** The share of the samples, by size, that [kept] scales to [PEAK_MILLIVOLTS]. */
    const val PEAK_PERCENTILE = 0.999f

    /** Half a row of the phone's ECG paper. */
    const val PEAK_MILLIVOLTS = 1.5f

    /**
     * [samples] less their median, scaled so the [PEAK_PERCENTILE] of their size is
     * [PEAK_MILLIVOLTS]: the trace as the watch keeps and sends it. A flat trace is only centred.
     */
    fun kept(samples: FloatArray): FloatArray {
        val known = samples.filter { !it.isNaN() }.sorted()
        if (known.isEmpty()) return samples
        val offset = known[known.size / 2]
        val sizes = known.map { abs(it - offset) }.sorted()
        val peak = sizes[((sizes.size - 1) * PEAK_PERCENTILE).toInt()]
        // A flat recording has no shape to scale.
        val gain = if (peak > 0f) PEAK_MILLIVOLTS / peak else 1f
        return FloatArray(samples.size) { (samples[it] - offset) * gain }
    }

    /**
     * [millivolts] for showing: the slow drift of the electrodes' contact taken off (each sample less
     * the mean of the [BASELINE_SECONDS] around it) and the gain set so a typical beat, the median of
     * each second's largest swing, is [BEAT_MILLIVOLTS] tall. A [kept] trace is scaled by its
     * 99.9th percentile, which a drift or a start-up swing sets, and the beats then draw tiny.
     */
    fun flattened(millivolts: FloatArray, sampleRateHz: Int): FloatArray {
        val n = millivolts.size
        if (n == 0 || sampleRateHz <= 0) return millivolts
        val sums = DoubleArray(n + 1)
        val counts = IntArray(n + 1)
        for (i in 0 until n) {
            val known = !millivolts[i].isNaN()
            sums[i + 1] = sums[i] + if (known) millivolts[i] else 0f
            counts[i + 1] = counts[i] + if (known) 1 else 0
        }
        val half = maxOf(1, (BASELINE_SECONDS * sampleRateHz / 2).toInt())
        val flat = FloatArray(n) { i ->
            if (millivolts[i].isNaN()) return@FloatArray Float.NaN
            val from = maxOf(0, i - half)
            val to = minOf(n, i + half + 1)
            millivolts[i] - (sums[to] - sums[from]).toFloat() / (counts[to] - counts[from])
        }
        val swings = (0 until n step sampleRateHz).mapNotNull { from ->
            (from until minOf(from + sampleRateHz, n)).maxOfOrNull { i -> if (flat[i].isNaN()) 0f else abs(flat[i]) }
        }.sorted()
        val beat = swings.getOrNull(swings.size / 2) ?: 0f
        if (beat <= 0f) return flat
        val gain = BEAT_MILLIVOLTS / beat
        return FloatArray(n) { flat[it] * gain }
    }

    private const val BASELINE_SECONDS = 0.8f
    private const val BEAT_MILLIVOLTS = 1.2f
}
