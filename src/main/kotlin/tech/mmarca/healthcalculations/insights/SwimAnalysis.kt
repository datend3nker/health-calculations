package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.ExerciseSegment
import tech.mmarca.healthcalculations.signal.MovementRhythm

/** A swimming stroke, as a wrist sees it; [segmentType] is Health Connect's segment for it. */
enum class SwimStyle(val segmentType: Int) {
    FREESTYLE(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_FREESTYLE),
    BREASTSTROKE(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_BREASTSTROKE),
    BACKSTROKE(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_BACKSTROKE),
    BUTTERFLY(ExerciseSegment.EXERCISE_SEGMENT_TYPE_SWIMMING_BUTTERFLY),
    ;

    companion object {
        /** The style of Health Connect's swimming segment [segmentType], null for any other segment. */
        fun ofSegmentType(segmentType: Int): SwimStyle? = entries.firstOrNull { it.segmentType == segmentType }
    }
}

/**
 * One length of a pool swim: when it began and ended, in seconds from the recording's start, its
 * stroke, and the strokes of the arm that wears the watch (a stroke cycle, as a watch counts them);
 * null strokes when the length showed no stroke rhythm to count by.
 */
data class SwimLength(
    val startSeconds: Double,
    val endSeconds: Double,
    val style: SwimStyle,
    val strokes: Int?,
) {
    val seconds: Double get() = endSeconds - startSeconds

    /** Strokes a minute while swimming the length, its strokes over its time: the same wherever the length is read. */
    val strokeRate: Double? get() = strokes?.takeIf { seconds > 0 }?.let { it * 60.0 / seconds }

    /** Seconds plus strokes, the usual efficiency figure; lower is better at the same pool length. */
    val swolf: Int? get() = strokes?.let { (seconds + it).toInt() }
}

/** A pool swim's lengths and its totals; [distanceMeters] only with a pool length and a length swum. */
data class SwimSummary(
    val lengths: List<SwimLength>,
    /** The strokes of the lengths that have a count; null when none has. */
    val strokes: Int?,
    val swimmingSeconds: Double,
    val distanceMeters: Double?,
    /** The style most of the swimming time was in, null without a length. */
    val mainStyle: SwimStyle?,
) {
    val meanSwolf: Double? get() = lengths.mapNotNull { it.swolf }.takeIf { it.isNotEmpty() }?.average()

    companion object {
        /**
         * The totals of [lengths], whoever found them: the watch after the swim, or the phone from the
         * lengths the watch sent, so both give the same figures. The distance needs [poolLengthMeters].
         */
        fun of(lengths: List<SwimLength>, poolLengthMeters: Double? = null): SwimSummary = SwimSummary(
            lengths = lengths,
            strokes = lengths.mapNotNull { it.strokes }.takeIf { it.isNotEmpty() }?.sum(),
            swimmingSeconds = lengths.sumOf { it.seconds },
            distanceMeters = poolLengthMeters?.takeIf { lengths.isNotEmpty() }?.let { it * lengths.size },
            mainStyle = lengths.groupBy { it.style }.maxByOrNull { (_, l) -> l.sumOf { it.seconds } }?.key,
        )
    }
}

/**
 * A pool swim from the wrist's accelerometer at [MovementRhythm.HZ], in g.
 *
 * Lengths: a length is a stretch of strokes; the push-off and the turn's glide leave the wrist
 * nearly still, so the magnitude's standard deviation over [WINDOW_SECONDS] falls below
 * [STROKING_SD_G]. Stretches apart by less than [MAX_GAP_SECONDS] are one; a stretch shorter than
 * [MIN_LENGTH_SECONDS] is no length. A breaststroke moves the wrist less: where the wrist is held as in
 * one (see Style), a second pass takes strokes from [QUIET_STROKING_SD_G] on, over gaps shorter than
 * [QUIET_MAX_GAP_SECONDS] and for [QUIET_MIN_LENGTH_SECONDS] at least, measured as the first pass
 * measures its minimum, from the first to past the last window's start. A quiet and a hard stretch
 * with no still wrist between them are one length. Strokes: the length's time over the median stroke period of
 * its ten-second windows ([MovementRhythm]'s autocorrelation). Style: each window by the wrist's
 * mean gravity direction and how hard it moves (freestyle and butterfly hold the forearm along
 * x, backstroke along y, breaststroke facing up along z; butterfly moves it hardest), the length
 * by most of its windows; which wrist wears the watch flips x and y, so their size counts, not
 * their sign.
 *
 * App heuristic: the thresholds were set on the smartwatch recordings of Brunner and colleagues
 * (ISWC 2019, 40 swimmers, 206 sessions, resampled to 25 Hz). Lengths: 964 found for 993 swum,
 * the count exact in 66 % of the sessions and within one in 88 %. Style, per length found:
 * freestyle 498 of 580, breaststroke 51 of 65, backstroke 184 of 197, butterfly 82 of 94; a hard
 * freestyle passes for butterfly most often. The second pass came later, its bounds set on the same
 * recordings, counted there as every stretch of one style of 12 seconds or more: 1010 lengths found
 * for 1035 swum (964 without it), breaststroke 100 of 114 (63), the count exact in 70 % of the
 * sessions (64 %) and within one in 87 % (85 %). The strokes could not be checked: the recordings
 * do not count them. Pure.
 */
object SwimAnalysis {

    const val WINDOW_SECONDS: Double = 1.5
    const val STROKING_SD_G: Double = 0.35
    const val MAX_GAP_SECONDS: Double = 1.0
    const val MIN_LENGTH_SECONDS: Double = 12.0

    /** The second pass's bounds, for a breaststroke's quieter strokes. */
    const val QUIET_STROKING_SD_G: Double = 0.2
    const val QUIET_MAX_GAP_SECONDS: Double = 3.0
    const val QUIET_MIN_LENGTH_SECONDS: Double = 20.0

    /** The style rules' bounds: the share of gravity on an axis, and the magnitude's spread in g. */
    const val BREASTSTROKE_MIN_GZ: Double = 0.45
    const val BACKSTROKE_MIN_GY: Double = 0.4
    const val BUTTERFLY_MIN_SD_G: Double = 0.8

    private const val STEP = MovementRhythm.HZ / 5
    private const val STYLE_WINDOW = 10 * MovementRhythm.HZ

    fun analyse(x: DoubleArray, y: DoubleArray, z: DoubleArray, poolLengthMeters: Double? = null): SwimSummary {
        val n = minOf(x.size, y.size, z.size)
        val magnitude = DoubleArray(n) { sqrt(x[it] * x[it] + y[it] * y[it] + z[it] * z[it]) }
        val lengths = stretches(x, y, z, magnitude).map { (from, to) -> length(x, y, z, magnitude, from, to) }
        return SwimSummary.of(lengths, poolLengthMeters)
    }

    /** The stretches of strokes, as reading indices [from, to): the hard ones, and between them a breaststroke's. */
    private fun stretches(x: DoubleArray, y: DoubleArray, z: DoubleArray, magnitude: DoubleArray): List<Pair<Int, Int>> {
        val k = (WINDOW_SECONDS * MovementRhythm.HZ).toInt()
        if (magnitude.size < k) return emptyList()
        val sum = DoubleArray(magnitude.size + 1)
        val squares = DoubleArray(magnitude.size + 1)
        for (i in magnitude.indices) {
            sum[i + 1] = sum[i] + magnitude[i]
            squares[i + 1] = squares[i] + magnitude[i] * magnitude[i]
        }
        fun sd(i: Int): Double {
            val mean = (sum[i + k] - sum[i]) / k
            return sqrt(maxOf((squares[i + k] - squares[i]) / k - mean * mean, 0.0))
        }
        val hard = runs(magnitude.size, k, MAX_GAP_SECONDS, MIN_LENGTH_SECONDS) { sd(it) >= STROKING_SD_G }
        val quiet = runs(magnitude.size, k, QUIET_MAX_GAP_SECONDS, QUIET_MIN_LENGTH_SECONDS) { i ->
            sd(i) >= QUIET_STROKING_SD_G && hard.none { (from, to) -> i < to && i + k > from } &&
                gravity(x, y, z, i, i + k).let { (ax, _, az) -> heldAsBreaststroke(ax, az) }
        }
        // Whether the wrist rests between the windows at [from] and [to]; a single window can be flat within a stroke.
        fun still(from: Int, to: Int): Boolean {
            var rest = 0
            return (from..to step STEP).any { i ->
                rest = if (sd(i) < QUIET_STROKING_SD_G) rest + STEP else 0
                rest >= MAX_GAP_SECONDS * MovementRhythm.HZ
            }
        }
        // Strokes that only turn harder or quieter are one length: without a still wrist between them they are joined.
        val joined = ArrayList<Pair<Pair<Int, Int>, Boolean>>()
        for (next in (hard.map { it to false } + quiet.map { it to true }).sortedBy { it.first.first }) {
            val (stretch, isQuiet) = next
            val (last, lastQuiet) = joined.lastOrNull() ?: run { joined += next; null } ?: continue
            val oneLength = (isQuiet || lastQuiet) && stretch.first - last.second < QUIET_MAX_GAP_SECONDS * MovementRhythm.HZ &&
                !still(maxOf(last.second - k, 0), minOf(stretch.first, magnitude.size - k))
            if (oneLength) {
                joined[joined.lastIndex] = (last.first to stretch.second) to isQuiet
            } else {
                // A quiet stretch's last window may reach a step into the hard one behind it.
                joined[joined.lastIndex] = (last.first to minOf(last.second, stretch.first)) to lastQuiet
                joined += next
            }
        }
        return joined.map { it.first }
    }

    /**
     * The windows of [k] readings that are [stroking], joined over gaps shorter than [maxGapSeconds],
     * those of [minSeconds] at least.
     */
    private fun runs(size: Int, k: Int, maxGapSeconds: Double, minSeconds: Double, stroking: (Int) -> Boolean): List<Pair<Int, Int>> {
        val runs = ArrayList<IntArray>()
        var i = 0
        while (i + k <= size) {
            if (stroking(i)) {
                val last = runs.lastOrNull()
                if (last != null && (i - last[1]) < maxGapSeconds * MovementRhythm.HZ) last[1] = i + STEP else runs += intArrayOf(i, i + STEP)
            }
            i += STEP
        }
        return runs.filter { (it[1] - it[0]) >= minSeconds * MovementRhythm.HZ }
            .map { it[0] to minOf(it[1] + k, size) }
    }

    /** The mean gravity's share on each axis over [from, to): the size of x and y, z with its sign. */
    private fun gravity(x: DoubleArray, y: DoubleArray, z: DoubleArray, from: Int, to: Int): Triple<Double, Double, Double> {
        var gx = 0.0
        var gy = 0.0
        var gz = 0.0
        for (i in from until to) {
            gx += x[i]
            gy += y[i]
            gz += z[i]
        }
        val norm = sqrt(gx * gx + gy * gy + gz * gz) + 1e-9
        return Triple(abs(gx) / norm, abs(gy) / norm, gz / norm)
    }

    private fun heldAsBreaststroke(ax: Double, az: Double): Boolean = az >= BREASTSTROKE_MIN_GZ && az > ax

    private fun length(x: DoubleArray, y: DoubleArray, z: DoubleArray, magnitude: DoubleArray, from: Int, to: Int): SwimLength {
        val periods = ArrayList<Double>()
        val votes = IntArray(SwimStyle.entries.size)
        var windows = 0
        var start = from
        while (start + STYLE_WINDOW <= to) {
            MovementRhythm.windowRhythm(magnitude, start, STYLE_WINDOW).second?.let(periods::add)
            votes[styleOf(x, y, z, magnitude, start, start + STYLE_WINDOW).ordinal]++
            windows++
            start += STYLE_WINDOW / 2
        }
        if (windows == 0) {
            MovementRhythm.windowRhythm(magnitude, from, to - from).second?.let(periods::add)
            votes[styleOf(x, y, z, magnitude, from, to).ordinal]++
        }
        // No window with a stroke rhythm: the strokes are not known, rather than counted at a period no window had.
        val period = periods.sorted().getOrNull(periods.size / 2)
        val seconds = (to - from).toDouble() / MovementRhythm.HZ
        return SwimLength(
            startSeconds = from.toDouble() / MovementRhythm.HZ,
            endSeconds = to.toDouble() / MovementRhythm.HZ,
            // A tie goes to the earlier style, freestyle first: the same every run.
            style = SwimStyle.entries.maxBy { votes[it.ordinal] },
            strokes = period?.let { (seconds / it).toInt() },
        )
    }

    private fun styleOf(x: DoubleArray, y: DoubleArray, z: DoubleArray, magnitude: DoubleArray, from: Int, to: Int): SwimStyle {
        val count = to - from
        val (ax, ay, az) = gravity(x, y, z, from, to)
        val mean = (from until to).sumOf { magnitude[it] } / count
        val sd = sqrt((from until to).sumOf { (magnitude[it] - mean) * (magnitude[it] - mean) } / count)
        return when {
            heldAsBreaststroke(ax, az) -> SwimStyle.BREASTSTROKE
            ay >= BACKSTROKE_MIN_GY && ay > ax -> SwimStyle.BACKSTROKE
            sd >= BUTTERFLY_MIN_SD_G -> SwimStyle.BUTTERFLY
            else -> SwimStyle.FREESTYLE
        }
    }
}
