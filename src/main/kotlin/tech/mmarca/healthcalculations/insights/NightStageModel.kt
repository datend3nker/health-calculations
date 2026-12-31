package tech.mmarca.healthcalculations.insights

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.round
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.SleepMinuteKind

/**
 * The stages of a night from a pulse a minute and, where the device gives it, a count of movement a minute, by
 * small networks that read the whole night in order ([SleepNetwork], [NightStageNetwork]). One model for them all:
 * a Wear OS watch's minutes, a Garmin's, and a Fitbit tracker's pulse about once a minute and nothing else.
 *
 * For each minute the networks are given its pulse, how it varies and drifts over 5 to 91 minutes around it, how
 * much the wrist moved over 3 to 61, and how far into the night it is. All but the last is ranked within the night:
 * "high for this night", not beats per minute nor a watch's unit of movement, which is what carries over to other
 * people and devices. What the networks make of a minute is averaged.
 *
 * The approach, the ranked features and the finding that such a network does better than trees are datend3nker's
 * (health-calculations pull request 18). The features over an hour and more, the ones that look ahead and back, and
 * the training on every night together, with and without movement, are this model's: Hale-MTU/sleep-models.
 *
 * Against polysomnography, on the 31 nights of sleep-accel and by networks that had not seen the person, the stages
 * [WearSleepEstimator] gives with it reach a Cohen's kappa of 0.55 with a pulse and movement and 0.50 with a pulse
 * alone, against 0.31 and 0.17 with the rules. For a Garmin see [SleepStageEstimator], for a Fitbit [PulseNight].
 * At home, on BIDSleep's nights of 47 people the networks had not seen, it is 0.54 with movement (241 nights) and 0.50
 * without (246). It gives too much deep sleep where there is little: 17 minutes a night on sleep-accel, 30 by the pulse alone.
 *
 * For heart rate, movement and sleep stages see Walch and colleagues 2019, SLEEP 42(12), doi:10.1093/sleep/zsz180.
 */
internal object NightStageModel {

    /** The networks' classes, in their order. */
    private val CLASSES = arrayOf(EstimatedStage.DEEP, EstimatedStage.LIGHT, EstimatedStage.REM, EstimatedStage.AWAKE)

    private val networks by lazy { NightStageNetwork.DATA.map(SleepNetwork::decode) }

    /** At least this share of the night's worn minutes with accelerometer samples lets the movement have its say. App heuristic. */
    private const val MOVEMENT_SHARE = 0.5

    /** Fewer worn minutes with a pulse than this share leaves the night to the rules. App heuristic. */
    private const val PULSE_SHARE = 0.3

    /**
     * The stage of each minute in `[onset, end)` of a watch's [grid]; a minute that is not [known] (not worn)
     * stays [EstimatedStage.UNKNOWN]. Null when the night has too little heart rate.
     */
    fun stages(grid: WearMinuteGrid, onset: Int, end: Int, known: BooleanArray): Array<EstimatedStage>? {
        require(end > onset && known.size == end - onset) { "known must cover the night" }
        val worn = known.indices.filter { known[it] }
        if (worn.isEmpty() || worn.count { grid.hasPulse(onset + it) } < PULSE_SHARE * worn.size) return null
        val moved = worn.count { grid.sampleCount[onset + it] > 0 } >= MOVEMENT_SHARE * worn.size
        val stages = stages(grid.heartRate, grid.movement.takeIf { moved }, onset, end) ?: return null
        return Array(known.size) { if (known[it]) stages[it] else EstimatedStage.UNKNOWN }
    }

    /**
     * The same for a watch that gives one movement count and one pulse a minute. A minute the watch itself
     * called awake stays awake, and is to the minutes around it as much movement as the night's most.
     */
    fun stages(grid: MinuteGrid, onset: Int, end: Int): Array<EstimatedStage>? {
        require(end > onset) { "the night is empty" }
        val worn = (onset until end).filter { grid.kinds[it] != SleepMinuteKind.UNMEASURABLE }
        if (worn.isEmpty() || worn.count { !grid.heartRate[it].isNaN() } < PULSE_SHARE * worn.size) return null
        val most = (onset until end).maxOf { grid.movement[it] }
        val movement = FloatArray(grid.size) { if (grid.kinds[it] == SleepMinuteKind.AWAKE) most else grid.movement[it] }
        val stages = stages(grid.heartRate, movement, onset, end) ?: return null
        return Array(end - onset) { offset ->
            when (grid.kinds[onset + offset]) {
                SleepMinuteKind.AWAKE -> EstimatedStage.AWAKE
                SleepMinuteKind.UNMEASURABLE -> EstimatedStage.UNKNOWN
                SleepMinuteKind.RAW -> stages[offset]
            }
        }
    }

    /**
     * The stage of each minute in `[onset, end)` of [pulse], a value a minute with NaN for none, and of [movement],
     * as long and in any unit, or null for a device that gives none. A night without a single movement counts as
     * one that gave none: nobody lies so still. Null without any pulse.
     */
    fun stages(pulse: FloatArray, movement: FloatArray?, onset: Int, end: Int): List<EstimatedStage>? =
        probabilities(pulse, movement, onset, end)?.map { of -> CLASSES[CLASSES.indices.maxBy { of[it] }] }

    /** How likely each class is for each minute in `[onset, end)`: the mean of what the networks say. */
    fun probabilities(pulse: FloatArray, movement: FloatArray?, onset: Int, end: Int): List<DoubleArray>? {
        require(onset in 0 until end && end <= pulse.size) { "the night must lie in the recording" }
        require(movement == null || movement.size == pulse.size) { "a movement for every minute, or none at all" }
        val moved = movement?.takeIf { counts -> (onset until end).any { counts[it] > 0f } }
        val columns = features(pulse, moved, onset, end) ?: return null
        val night = List(end - onset) { row -> FloatArray(columns.size) { columns[it][row].toFloat() } }
        val said = networks.map { network -> network.scores(night).map(::softmax) }
        return night.indices.map { row -> DoubleArray(CLASSES.size) { c -> said.sumOf { it[row][c] } / said.size } }
    }

    /** What the networks read, a column each, in the order [NightStageNetwork] lists: all less a half, as in training. */
    private fun features(pulse: FloatArray, movement: FloatArray?, onset: Int, end: Int): List<DoubleArray>? {
        val length = end - onset
        val beats = ofPulse(pulse)?.map { ranked(it, onset, end) } ?: return null
        val moves = if (movement == null) List(MOVEMENT_COLUMNS) { DoubleArray(length) { MIDDLE } } else ofMovement(movement).map { ranked(it, onset, end) }
        check(moves.size == MOVEMENT_COLUMNS)
        val known = DoubleArray(length) { if (movement == null) MIDDLE else MIDDLE + 1 }
        val since = DoubleArray(length) { it / MINUTES_PER_HOUR }
        val left = DoubleArray(length) { (length - it) / MINUTES_PER_HOUR }
        return (beats + moves + listOf(known, since, left)).onEach { column -> for (i in column.indices) column[i] -= MIDDLE }
    }

    private fun ofMovement(movement: FloatArray): List<DoubleArray> {
        val counts = DoubleArray(movement.size) { if (movement[it].isNaN()) 0.0 else movement[it].toDouble() }
        val x = Series(counts)
        return intArrayOf(3, 5, 11, 21, 61).flatMap { listOf(x.mean(it), x.highest(it)) } + intArrayOf(10, 30).map { x.meanBefore(it) }
    }

    private fun ofPulse(pulse: FloatArray): List<DoubleArray>? {
        val beats = interpolated(pulse) ?: return null
        val x = Series(beats)
        val n = beats.size
        val mean = intArrayOf(5, 11, 21, 31, 61, 91).associateWith { x.mean(it) }
        val sd = intArrayOf(5, 11, 31).associateWith { x.deviation(it) }
        fun apart(a: Int, b: Int) = DoubleArray(n) { mean.getValue(a)[it] - mean.getValue(b)[it] }
        val jumps = Series(DoubleArray(n) { if (it == 0) 0.0 else abs(beats[it] - beats[it - 1]) })
        val lowest = x.lowest(11)
        val low = x.lowest(31)
        val high = x.highest(31)
        return buildList {
            add(beats)
            for (width in intArrayOf(5, 11, 31)) {
                add(mean.getValue(width))
                add(sd.getValue(width))
            }
            val wave = apart(5, 21)
            add(wave)
            add(Series(wave).deviation(11))
            add(DoubleArray(n) { if (it < DRIFT_MINUTES) 0.0 else beats[it] - beats[it - DRIFT_MINUTES] })
            add(mean.getValue(61))
            add(apart(11, 61))
            add(apart(21, 91))
            for (width in intArrayOf(11, 21, 41)) add(jumps.mean(width))
            add(DoubleArray(n) { beats[it] - lowest[it] })
            add(DoubleArray(n) { high[it] - low[it] })
            add(DoubleArray(n) { if (it >= n - DRIFT_MINUTES) 0.0 else beats[it + DRIFT_MINUTES] - beats[it] })
            for (away in intArrayOf(5, 10, 20)) {
                for (series in listOf(sd.getValue(11), mean.getValue(11))) {
                    add(DoubleArray(n) { series[maxOf(it - away, 0)] })
                    add(DoubleArray(n) { series[minOf(it + away, n - 1)] })
                }
            }
        }
    }

    /** [pulse] with the minutes that lack one on a line between their neighbours, the ends as the nearest. */
    private fun interpolated(pulse: FloatArray): DoubleArray? {
        val known = pulse.indices.filter { !pulse[it].isNaN() }
        if (known.isEmpty()) return null
        val out = DoubleArray(pulse.size) { pulse[if (it < known.first()) known.first() else known.last()].toDouble() }
        for ((a, b) in known.zipWithNext()) {
            for (i in a until b) out[i] = pulse[a] + (pulse[b].toDouble() - pulse[a]) * (i - a) / (b - a)
        }
        return out
    }

    /**
     * Where each value of `[onset, end)` ranks among them, from 0 to 1, equal ones alike. Rounded to six
     * decimals first, as in training: what is left over from a sum must not order equal values.
     */
    private fun ranked(values: DoubleArray, onset: Int, end: Int): DoubleArray {
        val night = DoubleArray(end - onset) { round(values[onset + it] * RANK_SCALE) }
        val order = night.indices.sortedBy { night[it] }
        val out = DoubleArray(night.size)
        var from = 0
        while (from < order.size) {
            var last = from
            while (last + 1 < order.size && night[order[last + 1]] == night[order[from]]) last++
            for (k in from..last) out[order[k]] = ((from + last) / 2.0 + 1.0) / night.size
            from = last + 1
        }
        return out
    }

    private fun softmax(scores: FloatArray): DoubleArray {
        val most = scores.max()
        val parts = DoubleArray(scores.size) { exp((scores[it] - most).toDouble()) }
        val sum = parts.sum()
        return DoubleArray(parts.size) { parts[it] / sum }
    }

    /** A value a minute, and what is made of the minutes around each: a window centred on it, cut at the ends. */
    private class Series(private val values: DoubleArray) {
        fun mean(width: Int) = over(width) { from, to -> meanOf(from, to) }

        fun lowest(width: Int) = over(width) { from, to -> (from until to).minOf { values[it] } }

        fun highest(width: Int) = over(width) { from, to -> (from until to).maxOf { values[it] } }

        /** The mean of the [width] minutes that end with each. */
        fun meanBefore(width: Int) = DoubleArray(values.size) { meanOf(maxOf(0, it - width + 1), it + 1) }

        /** The standard deviation, with n - 1. */
        fun deviation(width: Int) = over(width) { from, to ->
            val mean = meanOf(from, to)
            if (to - from < 2) 0.0 else sqrt((from until to).sumOf { (values[it] - mean) * (values[it] - mean) } / (to - from - 1))
        }

        private fun meanOf(from: Int, to: Int) = (from until to).sumOf { values[it] } / (to - from)

        private fun over(width: Int, reduce: (Int, Int) -> Double) =
            DoubleArray(values.size) { reduce(maxOf(0, it - width / 2), minOf(values.size, it + width / 2 + 1)) }
    }

    private const val DRIFT_MINUTES = 10
    private const val MINUTES_PER_HOUR = 60.0
    private const val RANK_SCALE = 1e6
    private const val MIDDLE = 0.5
    private const val MOVEMENT_COLUMNS = 12
}
