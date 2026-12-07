package tech.mmarca.healthcalculations.signal

import kotlin.math.acos
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.stats.medianOrNull

/**
 * What a wrist did in one minute, from its accelerometer at [HZ]: how rhythmic the movement was,
 * at what period, how strong, how much fine shaking it carried and how steady the wrist's tilt
 * stayed; and from those whether it looked like a walk, a run, a ride or a swim ([kindOf]).
 *
 * The rhythm is the highest peak of the normalised autocorrelation of the acceleration's magnitude
 * at a lag of [MIN_PERIOD_SECONDS] to [MAX_PERIOD_SECONDS], in windows of [WINDOW_SECONDS], the
 * median over the minute's windows; a window with no peak in that range has none (0). Only a peak
 * counts: a slow, smooth movement correlates most at the shortest lag, which is no period of it. a walk's or a run's arm swing repeats, a ride's and the household's movement do
 * not. A swim's stroke repeats too, slower than any step (about two seconds) and with the wrist
 * turning through it. The shaking is the standard deviation of the magnitude's sample-to-sample difference, high on
 * a bike's handlebar; the tilt is the angle of the one-second mean to the watch's z axis.
 *
 * App heuristic: the method follows the usual wrist activity recognition features (periodicity,
 * intensity and orientation, e.g. Mannini et al. 2013, Med Sci Sports Exerc 45(11)), and the
 * thresholds were set on the hand IMU of PAMAP2 (Reiss and Stricker 2012) at 25 Hz: all of its
 * walking (66 minutes) and running (24) minutes are told right, no sitting, lying, standing,
 * driving or vacuuming minute is taken for one, and a few cleaning minutes (3 of 55) pass for a
 * walk, which a detection's run of ten minutes leaves out. Its rides are found in 39 minutes of 44.
 * The ride's shaking was checked on HHAR's smartwatches as well (Stisen et al. 2015, two watch
 * models on the wrist, resampled to 25 Hz): 62 of 68 biking minutes, all 68 walking minutes, and no
 * minute of sitting or standing taken for anything; its stairs pass for a walk. Over both sets a few
 * minutes of ironing (5) and Nordic walking (7) and one of sitting pass for a ride, which the app
 * leaves out by asking a ride's heart rate and its minutes without steps too. The shaking depends on
 * the sensor's own filter. The swim was set on the smartwatch recordings of Brunner and colleagues
 * (ISWC 2019, 40 swimmers in a pool, resampled to 25 Hz): 954 of its 1004 swimming minutes are told
 * as a swim, and none of the land minutes of PAMAP2 and HHAR is; of its 133 minutes resting at the
 * pool's edge one passes for a swim. These counts were taken while the search still took the
 * highest value at any lag, peak or not; the change reads a slow stroke at its own period and a
 * slow sway as no rhythm, and was not run over the recordings again. Pure.
 */
object MovementRhythm {

    /** The rate the readings come at. */
    const val HZ: Int = 25

    /** What a minute's movement looked like. */
    enum class Kind { WALK, RUN, RIDE, SWIM, OTHER }

    /** One minute's features; null from [of] when fewer than [MIN_SECONDS] of readings came. */
    data class Minute(
        val samples: Int,
        /** The arm swing's regularity, 0 (none) to 1 (a perfect repeat). */
        val rhythm: Double,
        /** The repeat's period, in seconds. */
        val periodSeconds: Double,
        /** The magnitude's standard deviation, in g: how hard the wrist moved. */
        val sdG: Double,
        /** The magnitude's sample-to-sample standard deviation, in g: the fine shaking. */
        val shakeG: Double,
        /** The tilt's standard deviation, in degrees: how much the wrist turned. */
        val tiltSdDegrees: Double,
    )

    const val WINDOW_SECONDS: Int = 10
    const val MIN_PERIOD_SECONDS: Double = 0.25
    const val MAX_PERIOD_SECONDS: Double = 3.0

    /** Readings a minute must have for its features to mean something. */
    const val MIN_SECONDS: Int = 20

    /** A walk and a run repeat at least this well; a ride's movement repeats less than [RIDE_MAX_RHYTHM]. */
    const val WALK_MIN_RHYTHM: Double = 0.4
    const val RUN_MIN_RHYTHM: Double = 0.5
    const val RIDE_MAX_RHYTHM: Double = 0.3

    /** g: a walk moves the wrist at least this much, a run at least [RUN_MIN_SD_G]. */
    const val WALK_MIN_SD_G: Double = 0.15
    const val RUN_MIN_SD_G: Double = 0.8

    /** g: a ride shakes at least this much, and more than [RIDE_SHAKE_TO_SD] times it moves. */
    const val RIDE_MIN_SHAKE_G: Double = 0.15
    const val RIDE_SHAKE_TO_SD: Double = 1.2

    /** Degrees: a hand on the handlebar keeps its tilt; the household turns it. */
    const val RIDE_MAX_TILT_SD: Double = 12.0

    /** A swim's stroke repeats at least this well, at least this slowly, this hard and with the wrist turning. */
    const val SWIM_MIN_RHYTHM: Double = 0.3
    const val SWIM_MIN_PERIOD_SECONDS: Double = 1.5
    const val SWIM_MIN_SD_G: Double = 0.25
    const val SWIM_MAX_SD_G: Double = 1.2
    const val SWIM_MIN_TILT_SD: Double = 8.0

    /** One minute's features from [x], [y] and [z] in g at [HZ], one reading each in time order. */
    fun of(x: DoubleArray, y: DoubleArray, z: DoubleArray): Minute? {
        val n = minOf(x.size, y.size, z.size)
        if (n < MIN_SECONDS * HZ) return null
        val magnitude = DoubleArray(n) { sqrt(x[it] * x[it] + y[it] * y[it] + z[it] * z[it]) }
        val (rhythm, period) = rhythmOf(magnitude)
        val shake = DoubleArray(n - 1) { magnitude[it + 1] - magnitude[it] }
        return Minute(n, rhythm, period, sd(magnitude), sd(shake), tiltSd(x, y, z, n))
    }

    /** What [minute] looked like. */
    fun kindOf(minute: Minute): Kind = with(minute) {
        when {
            rhythm >= SWIM_MIN_RHYTHM && periodSeconds >= SWIM_MIN_PERIOD_SECONDS && sdG >= SWIM_MIN_SD_G &&
                sdG < SWIM_MAX_SD_G && tiltSdDegrees >= SWIM_MIN_TILT_SD -> Kind.SWIM
            rhythm >= RUN_MIN_RHYTHM && sdG >= RUN_MIN_SD_G -> Kind.RUN
            rhythm >= WALK_MIN_RHYTHM && sdG >= WALK_MIN_SD_G && sdG < RUN_MIN_SD_G -> Kind.WALK
            rhythm < RIDE_MAX_RHYTHM && shakeG >= RIDE_MIN_SHAKE_G && shakeG >= RIDE_SHAKE_TO_SD * sdG &&
                tiltSdDegrees <= RIDE_MAX_TILT_SD -> Kind.RIDE
            else -> Kind.OTHER
        }
    }

    private fun rhythmOf(magnitude: DoubleArray): Pair<Double, Double> {
        val window = WINDOW_SECONDS * HZ
        val strengths = ArrayList<Double>()
        val periods = ArrayList<Double>()
        var start = 0
        while (start + window <= magnitude.size) {
            val (strength, period) = windowRhythm(magnitude, start, window)
            strengths += strength
            // A window without a peak has no period to give.
            if (period != null) periods += period
            start += window
        }
        return (strengths.medianOrNull() ?: 0.0) to (periods.medianOrNull() ?: 0.0)
    }

    /**
     * One window's rhythm: the highest peak of the normalised autocorrelation of [magnitude] from
     * [start] over [length] readings, at a lag of [MIN_PERIOD_SECONDS] to [MAX_PERIOD_SECONDS], and
     * that lag in seconds. 0 and no period for a window without movement or without a peak in range.
     */
    internal fun windowRhythm(magnitude: DoubleArray, start: Int, length: Int): Pair<Double, Double?> {
        val minLag = (MIN_PERIOD_SECONDS * HZ).toInt()
        val maxLag = minOf((MAX_PERIOD_SECONDS * HZ).toInt(), length - 2)
        if (maxLag < minLag) return 0.0 to null
        // One lag either side of the range, so a peak at its ends is told from a slope: r[i] is lag minLag - 1 + i.
        val r = correlations(magnitude, start, length, minLag - 1, maxLag + 1) ?: return 0.0 to null
        var best = 0.0
        var bestLag = 0
        for (lag in minLag..maxLag) {
            val i = lag - minLag + 1
            if (r[i] > best && r[i] >= r[i - 1] && r[i] >= r[i + 1]) {
                best = r[i]
                bestLag = lag
            }
        }
        return best to bestLag.takeIf { it > 0 }?.let { it.toDouble() / HZ }
    }

    /**
     * The normalised autocorrelation of [magnitude] from [start] over [length] readings, about its
     * mean, at each lag from [minLag] to [maxLag] (index 0 is [minLag]); null for a window without movement.
     */
    internal fun correlations(magnitude: DoubleArray, start: Int, length: Int, minLag: Int, maxLag: Int): DoubleArray? {
        val mean = (start until start + length).sumOf { magnitude[it] } / length
        val w = DoubleArray(length) { magnitude[start + it] - mean }
        val energy = w.sumOf { it * it }
        if (energy <= 1e-9) return null
        return DoubleArray(maxLag - minLag + 1) { k ->
            val lag = minLag + k
            (0 until length - lag).sumOf { w[it] * w[it + lag] } / energy
        }
    }

    /** The tilt of the one-second running mean to the z axis, its standard deviation in degrees. */
    private fun tiltSd(x: DoubleArray, y: DoubleArray, z: DoubleArray, n: Int): Double {
        val k = HZ
        if (n < k) return 0.0
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (i in 0 until k) {
            sx += x[i]
            sy += y[i]
            sz += z[i]
        }
        val tilts = DoubleArray(n - k + 1)
        for (i in 0..n - k) {
            if (i > 0) {
                sx += x[i + k - 1] - x[i - 1]
                sy += y[i + k - 1] - y[i - 1]
                sz += z[i + k - 1] - z[i - 1]
            }
            val norm = sqrt(sx * sx + sy * sy + sz * sz) + 1e-9
            tilts[i] = Math.toDegrees(acos((sz / norm).coerceIn(-1.0, 1.0)))
        }
        return sd(tilts)
    }

    private fun sd(values: DoubleArray): Double {
        if (values.isEmpty()) return 0.0
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }
}
