package tech.mmarca.healthcalculations.insights

/**
 * A day on skis, split into lift rides, runs and the rest, from the height the wrist's barometer measured.
 *
 * The input is a minute's climb (and, when the device keeps the whole height line, its drop and the steps
 * the wearer took). A lift is a stretch of minutes that climbs steadily with no steps to carry it: a
 * chairlift gains 10 to 100 m a minute, a wearer on foot far less and with a step for each stride. A
 * run is what follows a lift: the wearer comes down. Every constant here is an app heuristic, with no
 * published source, set against one day on a ski area's lifts that ran 4 to 12 minutes and gained 5 to
 * 100 m a minute. Skiing against lift and rest can be told apart from smartphone sensors (Azadi et al.,
 * Sensors 2022;22:5922, doi:10.3390/s22155922, IMU not barometer): the idea, not these thresholds.
 *
 * What a minute cannot tell: a lift in two sections whose change takes under two minutes reads as one
 * lift, and a lift that stops for the wearer to board reads as one. Unknown is not zero: a run's drop is
 * null when the input has no drop.
 */
object SkiSegments {

    enum class Type { LIFT, RUN, OTHER }

    /**
     * One minute starting at [startMillis]: [climbMetres] it gained, [dropMetres] it lost (null when the
     * device does not keep it) and the [steps] taken (null when not known). A minute left out gained nothing.
     */
    data class Minute(
        val startMillis: Long,
        val climbMetres: Double,
        val dropMetres: Double? = null,
        val steps: Int? = null,
    )

    /** A height reading: [altitudeMetres] above sea level at [epochMillis]. */
    data class AltitudeSample(val epochMillis: Long, val altitudeMetres: Double)

    /** A stretch of the session; [dropMetres] is null when the input had none. */
    data class Segment(
        val type: Type,
        val startMillis: Long,
        val endMillis: Long,
        val climbMetres: Double,
        val dropMetres: Double?,
    )

    data class Summary(val segments: List<Segment>) {
        val liftCount: Int get() = segments.count { it.type == Type.LIFT }
        val runCount: Int get() = segments.count { it.type == Type.RUN }
        val liftMillis: Long get() = segments.filter { it.type == Type.LIFT }.sumOf { it.endMillis - it.startMillis }
        val liftClimbMetres: Double get() = segments.filter { it.type == Type.LIFT }.sumOf { it.climbMetres }

        /** The metres of the runs, null when no run's drop is known. */
        val runDropMetres: Double?
            get() = segments.filter { it.type == Type.RUN }.mapNotNull { it.dropMetres }.takeIf { it.isNotEmpty() }?.sum()
    }

    /** A minute climbing at least this is a lift's: 10 m a minute is 0.17 m/s, which no walker holds on a slope without steps. */
    const val MIN_LIFT_CLIMB_PER_MINUTE: Double = 10.0

    /** A lift lasts at least this many minutes. */
    const val MIN_LIFT_MINUTES: Int = 2

    /** A lift gains at least this much; a short rise is a ramp, a bridge, a jump. */
    const val MIN_LIFT_CLIMB_METRES: Double = 30.0

    /** Minutes the barometer may miss a lift in (the boarding, a station) before it reads as two. */
    const val MAX_LIFT_GAP_MINUTES: Int = 1

    /** A lift's minutes hold at most this many steps a minute on average; a walk uphill takes about 100. */
    const val MAX_LIFT_STEPS_PER_MINUTE: Double = 20.0

    /** A run drops at least this much (known drops). */
    const val MIN_RUN_DROP_METRES: Double = 30.0

    /** A minute that drops at least this much is part of a run (known drops). */
    const val MIN_RUN_MINUTE_DROP_METRES: Double = 5.0

    /** After a lift, a stretch without one is a run only up to this long (unknown drops); longer is a rest. */
    const val MAX_RUN_MINUTES: Int = 25

    private const val MINUTE: Long = 60_000L

    /**
     * The session from [startMillis] to [endMillis] split by [minutes]. The ends are rounded out to the
     * minute; minutes outside them are ignored.
     */
    fun fromMinutes(minutes: List<Minute>, startMillis: Long, endMillis: Long): Summary {
        if (endMillis <= startMillis) return Summary(emptyList())
        val first = startMillis.floorDiv(MINUTE)
        val last = (endMillis + MINUTE - 1).floorDiv(MINUTE) // exclusive
        val byMinute = HashMap<Long, Minute>()
        for (m in minutes) {
            val index = m.startMillis.floorDiv(MINUTE)
            if (index in first until last) {
                val kept = byMinute[index]
                byMinute[index] = if (kept == null) m else Minute(
                    kept.startMillis,
                    maxOf(kept.climbMetres, m.climbMetres),
                    maxOfNullable(kept.dropMetres, m.dropMetres),
                    maxOfNullable(kept.steps?.toDouble(), m.steps?.toDouble())?.toInt(),
                )
            }
        }
        val lifts = liftRanges(byMinute, first, last)
        val segments = ArrayList<Segment>()
        var cursor = first
        for (lift in lifts) {
            addGap(segments, byMinute, cursor, lift.first, afterLift = segments.lastOrNull()?.type == Type.LIFT)
            segments += segment(Type.LIFT, byMinute, lift.first, lift.last + 1)
            cursor = lift.last + 1
        }
        addGap(segments, byMinute, cursor, last, afterLift = segments.lastOrNull()?.type == Type.LIFT)
        return Summary(segments)
    }

    /**
     * The session from [startMillis] to [endMillis] split by the height line [samples]. A minute's height
     * is the median of its samples, so a barometer's noise does not make a climb; its climb or drop is the
     * change from the minute before. A change is read only between two minutes next to each other: a hole in the line gives no climb and no drop.
     */
    fun fromAltitude(samples: List<AltitudeSample>, startMillis: Long, endMillis: Long): Summary {
        val heights = samples.filter { it.altitudeMetres.isFinite() }
            .groupBy { it.epochMillis.floorDiv(MINUTE) }
            .mapValues { (_, same) -> same.map { it.altitudeMetres }.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 } }
            .toSortedMap()
        val minutes = ArrayList<Minute>()
        var previous: Map.Entry<Long, Double>? = null
        for (entry in heights.entries) {
            val before = previous
            previous = entry
            if (before == null || entry.key - before.key != 1L) continue
            val change = entry.value - before.value
            minutes += Minute(entry.key * MINUTE, maxOf(change, 0.0), maxOf(-change, 0.0))
        }
        return fromMinutes(minutes, startMillis, endMillis)
    }

    private fun liftRanges(byMinute: Map<Long, Minute>, first: Long, last: Long): List<LongRange> {
        val climbing = (first until last).filter { (byMinute[it]?.climbMetres ?: 0.0) >= MIN_LIFT_CLIMB_PER_MINUTE }
        val ranges = ArrayList<LongRange>()
        var from = -1L
        var to = -1L
        for (index in climbing) {
            if (from >= 0 && index - to - 1 <= MAX_LIFT_GAP_MINUTES) {
                to = index
            } else {
                if (from >= 0) ranges += from..to
                from = index
                to = index
            }
        }
        if (from >= 0) ranges += from..to
        return ranges.filter { range ->
            val minutes = (range.first..range.last).mapNotNull { byMinute[it] }
            val span = (range.last - range.first + 1).toInt()
            val steps = minutes.sumOf { it.steps ?: 0 }
            span >= MIN_LIFT_MINUTES &&
                minutes.sumOf { it.climbMetres } >= MIN_LIFT_CLIMB_METRES &&
                steps <= MAX_LIFT_STEPS_PER_MINUTE * span
        }
    }

    private fun addGap(
        out: MutableList<Segment>,
        byMinute: Map<Long, Minute>,
        from: Long,
        to: Long,
        afterLift: Boolean,
    ) {
        if (to <= from) return
        // Drops are known for a stretch when any of its minutes carries one; a stretch is judged on its own.
        val dropsKnown = (from until to).any { byMinute[it]?.dropMetres != null }
        if (!dropsKnown) {
            val type = if (afterLift && to - from <= MAX_RUN_MINUTES) Type.RUN else Type.OTHER
            out += segment(type, byMinute, from, to)
            return
        }
        val dropping = (from until to).filter { (byMinute[it]?.dropMetres ?: 0.0) >= MIN_RUN_MINUTE_DROP_METRES }
        val runFrom = dropping.firstOrNull()
        val runTo = (dropping.lastOrNull() ?: from) + 1
        val runDrop = if (runFrom == null) 0.0 else (runFrom until runTo).sumOf { byMinute[it]?.dropMetres ?: 0.0 }
        if (!afterLift || runFrom == null || runDrop < MIN_RUN_DROP_METRES) {
            out += segment(Type.OTHER, byMinute, from, to)
            return
        }
        if (runFrom > from) out += segment(Type.OTHER, byMinute, from, runFrom)
        out += segment(Type.RUN, byMinute, runFrom, runTo)
        if (to > runTo) out += segment(Type.OTHER, byMinute, runTo, to)
    }

    private fun segment(type: Type, byMinute: Map<Long, Minute>, from: Long, to: Long): Segment {
        val range = from until to
        val dropsKnown = range.any { byMinute[it]?.dropMetres != null }
        return Segment(
            type = type,
            startMillis = from * MINUTE,
            endMillis = to * MINUTE,
            climbMetres = range.sumOf { byMinute[it]?.climbMetres ?: 0.0 },
            dropMetres = if (dropsKnown) range.sumOf { byMinute[it]?.dropMetres ?: 0.0 } else null,
        )
    }

    private fun maxOfNullable(a: Double?, b: Double?): Double? = if (a == null) b else if (b == null) a else maxOf(a, b)
}
