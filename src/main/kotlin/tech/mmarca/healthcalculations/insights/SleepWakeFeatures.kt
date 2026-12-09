package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The per-minute inputs of [SleepWakeModel], computed from the watch's grid
 * the same way for training and for use: the training pipeline asks this
 * object for the features of every recorded night and fits the trees on
 * them, so the model never sees a number this code does not make.
 *
 * Every feature is NaN where it is unknown, and the trees route unknown
 * values on their own: a minute the watch was not worn (absent, charging,
 * off the body) has no signal at all, a minute without accelerometer
 * samples has no movement, a heart rate gap longer than [HeartRateBridge]
 * minutes has no pulse. A missing signal is never read as a still or calm
 * one, so the same features serve a watch without the heart rate grant, one
 * in power saving that drops minutes, and one with every sensor;
 * [SleepWakeModel] picks the forest for what the night has.
 *
 * The night's heart rate is taken relative to itself (its 10th percentile,
 * scaled by its interquartile range), so a watch's offset and a wearer's
 * resting pulse do not move the score. The window features place a minute
 * against the [SptWindowDetector] window when there is one.
 *
 * Changing anything here changes the model's inputs: retrain and regenerate
 * [SleepWakeModelTrees] together (`tools/sleep-model/README.md`).
 */
object SleepWakeFeatures {

    /** Rolling windows in minutes, centred on the minute. */
    private val Windows = intArrayOf(5, 11, 21, 41, 81)

    /** A heart rate gap up to this many minutes is a dropout and bridged; a longer one stays unknown. */
    const val HeartRateBridge = 10

    /** Movement above this is a burst, for the minutes since and until one. */
    private const val BurstMovement = 3f

    /** Movement under this is still. */
    private const val StillMovement = 0.5f

    /** The since/until counts stop here. */
    private const val CountCap = 240f

    /** The feature names, in column order: the trees index them by position. */
    val names: List<String> = buildList {
        addAll(listOf("mv", "hrel", "hsd", "zd", "zr", "sdm", "ang", "dang"))
        for (w in Windows) {
            addAll(listOf("mv_mean$w", "mv_max$w", "zd_mean$w", "sdm_mean$w", "hrel_mean$w", "hrel_sd$w", "hsd_mean$w", "still$w"))
        }
        addAll(listOf("hr_dev_5_61", "hr_dev_11_121", "since_move", "until_move", "t_on", "t_end", "inwin", "frac_win"))
    }

    /**
     * The features of every grid minute, `[minute][feature]` in [names]' order.
     * [window] is the night's window when one was found, else null.
     */
    fun of(grid: WearMinuteGrid, window: SptWindowDetector.SptWindow?): Array<FloatArray> {
        val n = grid.size
        val worn = BooleanArray(n) { grid.present[it] && !grid.flags[it].isCharging && !grid.flags[it].isOffBody }
        val hasAcc = BooleanArray(n) { worn[it] && grid.sampleCount[it] > 0 }
        val mv = series(n) { if (hasAcc[it]) grid.movement[it] else Float.NaN }
        val zd = series(n) { if (hasAcc[it]) grid.zAngleDelta[it] else Float.NaN }
        val zr = series(n) { if (hasAcc[it]) grid.zAngleMax[it] - grid.zAngleMin[it] else Float.NaN }
        val sdm = series(n) {
            if (!hasAcc[it]) Float.NaN else sqrt(grid.sdG[0][it].sq() + grid.sdG[1][it].sq() + grid.sdG[2][it].sq())
        }
        val ang = series(n) {
            if (!hasAcc[it]) {
                Float.NaN
            } else {
                Math.toDegrees(
                    atan2(grid.meanG[2][it].toDouble(), sqrt(grid.meanG[0][it].sq() + grid.meanG[1][it].sq()).toDouble()),
                ).toFloat()
            }
        }
        val hr = bridged(series(n) { if (worn[it]) grid.heartRate[it] else Float.NaN }, HeartRateBridge)
        val hsd = series(n) { if (worn[it] && !grid.heartRate[it].isNaN()) grid.heartRateSd[it] else Float.NaN }
        val hrel = relative(hr)
        val still = series(n) { if (mv[it].isNaN()) Float.NaN else if (mv[it] < StillMovement) 1f else 0f }

        val columns = ArrayList<FloatArray>(names.size)
        columns += listOf(mv, hrel, hsd, zd, zr, sdm, ang)
        columns += series(n) { if (it == 0) Float.NaN else abs(ang[it] - ang[it - 1]) }
        val hrelMean = HashMap<Int, FloatArray>()
        for (w in Windows) {
            columns += rolling(mv, w, Stat.MEAN)
            columns += rolling(mv, w, Stat.MAX)
            columns += rolling(zd, w, Stat.MEAN)
            columns += rolling(sdm, w, Stat.MEAN)
            columns += rolling(hrel, w, Stat.MEAN).also { hrelMean[w] = it }
            columns += rolling(hrel, w, Stat.SD)
            columns += rolling(hsd, w, Stat.MEAN)
            columns += rolling(still, w, Stat.MEAN)
        }
        val long61 = rolling(hrel, 61, Stat.MEAN)
        val long121 = rolling(hrel, 121, Stat.MEAN)
        columns += series(n) { hrelMean.getValue(5)[it] - long61[it] }
        columns += series(n) { hrelMean.getValue(11)[it] - long121[it] }
        val burst = BooleanArray(n) { !mv[it].isNaN() && mv[it] > BurstMovement }
        columns += countSince(burst, reverse = false)
        columns += countSince(burst, reverse = true)
        if (window == null) {
            repeat(4) { columns += FloatArray(n) { Float.NaN } }
        } else {
            val length = maxOf(window.end - window.onset, 1).toFloat()
            columns += series(n) { (it - window.onset).toFloat() }
            columns += series(n) { (window.end - it).toFloat() }
            columns += series(n) { if (it >= window.onset && it < window.end) 1f else 0f }
            columns += series(n) { (it - window.onset) / length }
        }
        check(columns.size == names.size) { "feature columns out of step with names" }
        return Array(n) { minute -> FloatArray(columns.size) { columns[it][minute] } }
    }

    private enum class Stat { MEAN, MAX, SD }

    private inline fun series(n: Int, value: (Int) -> Float): FloatArray = FloatArray(n) { value(it) }

    private fun Float.sq(): Float = this * this

    /** NaN runs of at most [limit] minutes between two values are filled linearly; longer ones and the ends stay NaN. */
    internal fun bridged(values: FloatArray, limit: Int): FloatArray {
        val out = values.copyOf()
        var last = -1
        for (index in values.indices) {
            if (values[index].isNaN()) continue
            val gap = index - last - 1
            if (last >= 0 && gap in 1..limit) {
                for (k in 1..gap) out[last + k] = values[last] + (values[index] - values[last]) * k / (gap + 1)
            }
            last = index
        }
        return out
    }

    /** `(x − p10) / max(p75 − p25, 2)` over the night's known values; all NaN when there are none. */
    internal fun relative(values: FloatArray): FloatArray {
        val known = values.filter { !it.isNaN() }.sorted()
        if (known.isEmpty()) return FloatArray(values.size) { Float.NaN }
        val base = quantile(known, 0.10)
        val scale = maxOf(quantile(known, 0.75) - quantile(known, 0.25), 2f)
        return FloatArray(values.size) { (values[it] - base) / scale }
    }

    /** Linear interpolation between order statistics, as numpy's default. */
    internal fun quantile(sorted: List<Float>, q: Double): Float {
        val position = q * (sorted.size - 1)
        val low = position.toInt()
        val high = minOf(low + 1, sorted.size - 1)
        val fraction = (position - low).toFloat()
        return sorted[low] + (sorted[high] - sorted[low]) * fraction
    }

    /** The statistic of the known values in the centred window; NaN when it holds none (SD: fewer than two). */
    private fun rolling(values: FloatArray, window: Int, stat: Stat): FloatArray {
        val n = values.size
        val half = window / 2
        return FloatArray(n) { index ->
            var count = 0
            var sum = 0.0
            var square = 0.0
            var max = Float.NEGATIVE_INFINITY
            for (at in maxOf(0, index - half)..minOf(n - 1, index + half)) {
                val v = values[at]
                if (v.isNaN()) continue
                count++
                sum += v
                square += v.toDouble() * v
                if (v > max) max = v
            }
            when {
                count == 0 -> Float.NaN
                stat == Stat.MEAN -> (sum / count).toFloat()
                stat == Stat.MAX -> max
                count < 2 -> Float.NaN
                else -> sqrt(maxOf(square - sum * sum / count, 0.0) / (count - 1)).toFloat()
            }
        }
    }

    /** Minutes since (or until) the last burst, capped; unknown movement counts on, as a still minute would. */
    private fun countSince(burst: BooleanArray, reverse: Boolean): FloatArray {
        val out = FloatArray(burst.size)
        var count = CountCap
        val indices = if (reverse) burst.indices.reversed() else burst.indices
        for (index in indices) {
            count = if (burst[index]) 0f else minOf(count + 1f, CountCap)
            out[index] = count
        }
        return out
    }
}
