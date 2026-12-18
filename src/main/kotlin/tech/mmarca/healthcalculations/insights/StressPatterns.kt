package tech.mmarca.healthcalculations.insights

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import tech.mmarca.healthcalculations.stats.medianOrNull

/**
 * The fewest curve points a day needs to count as a day with stress data. App heuristic, no
 * published source.
 */
const val StressPatternMinPointsPerDay: Int = 3

/** The default number of days [stressPatterns] looks back over, ending on the newest day given. */
const val StressPatternDefaultWindowDays: Int = 28

/** The default fewest days a bucket needs to be reported and flagged. App heuristic. */
const val StressPatternDefaultMinDays: Int = 4

/**
 * How far, in percentage points of "percent from baseline", a bucket's median has to lie from
 * the person's overall median to be flagged. App heuristic, no published source and no
 * significance test: it only keeps tiny differences from being shown as patterns.
 */
const val StressPatternStandOutMarginPoints: Double = 10.0

/**
 * One bucket of a pattern: its median of [DaytimeStressPoint.percentFromBaseline] (negative is
 * below the daytime HRV baseline, i.e. more strained), the number of [days] behind it and
 * whether it [standsOut] from the person's overall median.
 */
data class StressPatternBucket(
    val medianPercentFromBaseline: Double,
    val days: Int,
    /** The bucket's median minus the overall median, in percentage points. */
    val differenceFromOverall: Double,
    /**
     * True when [days] reaches the minimum and [differenceFromOverall] exceeds
     * [StressPatternStandOutMarginPoints] in either direction. A descriptive flag on this
     * person's own data, not a statistical finding.
     */
    val standsOut: Boolean,
)

/**
 * Weekly stress patterns: [byHour] keyed by local hour 0..23 and [byWeekday], each only with
 * the buckets that have enough days. [overallMedianPercentFromBaseline] is the median of the
 * days' medians and [daysUsed] their count.
 */
data class StressPatterns(
    val byHour: Map<Int, StressPatternBucket>,
    val byWeekday: Map<DayOfWeek, StressPatternBucket>,
    val overallMedianPercentFromBaseline: Double,
    val daysUsed: Int,
)

/**
 * Where in the day and the week the HRV-based stress curve (`daytimeStressCurve`) sits lower or
 * higher than usual, over the [windowDays] days ending on the newest date of [curves] (a day with too few points still ends the window).
 *
 * - By hour: each day's points are grouped by local hour in [zone]; a day contributes its median
 *   for that hour, and the bucket is the median of those over the days.
 * - By weekday: the median of each day's median.
 * - A bucket is kept only with at least [minDays] days; one stands out only when its median
 *   differs from the overall median (the median of the days' medians) by more than
 *   [StressPatternStandOutMarginPoints].
 * - A day counts only with at least [StressPatternMinPointsPerDay] points.
 *
 * Returns null when fewer than [minDays] days qualify, so thin data shows no pattern. These
 * are descriptions of this person's own recent data: they are an association, not a cause, are
 * not tested for significance and are not a clinical measure.
 */
fun stressPatterns(
    curves: Map<LocalDate, List<DaytimeStressPoint>>,
    zone: ZoneId = ZoneId.systemDefault(),
    minDays: Int = StressPatternDefaultMinDays,
    windowDays: Int = StressPatternDefaultWindowDays,
): StressPatterns? {
    val minimum = minDays.coerceAtLeast(1)
    val newest = curves.keys.maxOrNull() ?: return null
    val from = newest.minusDays((windowDays.coerceAtLeast(1) - 1).toLong())
    val days = curves.mapValues { (_, points) -> points.filter { it.percentFromBaseline.isFinite() } }
        .filter { (date, points) -> date >= from && points.size >= StressPatternMinPointsPerDay }
    val dayMedians = days.mapValues { (_, points) -> points.map { it.percentFromBaseline }.medianOrNull() }
        .mapNotNull { (date, median) -> median?.let { date to it } }
        .toMap()
    if (dayMedians.size < minimum) return null
    val overall = dayMedians.values.medianOrNull() ?: return null

    fun bucket(values: List<Double>): StressPatternBucket? {
        if (values.size < minimum) return null
        val median = values.medianOrNull() ?: return null
        val diff = median - overall
        return StressPatternBucket(median, values.size, diff, abs(diff) > StressPatternStandOutMarginPoints)
    }

    val perHour = mutableMapOf<Int, MutableList<Double>>()
    for ((_, points) in days) {
        points.groupBy { it.time.atZone(zone).hour }.forEach { (hour, inHour) ->
            inHour.map { it.percentFromBaseline }.medianOrNull()?.let { perHour.getOrPut(hour) { mutableListOf() }.add(it) }
        }
    }
    val byHour = perHour.mapNotNull { (hour, values) -> bucket(values)?.let { hour to it } }.toMap().toSortedMap()
    val byWeekday = dayMedians.entries.groupBy({ it.key.dayOfWeek }, { it.value })
        .mapNotNull { (day, values) -> bucket(values)?.let { day to it } }
        .toMap().toSortedMap()
    return StressPatterns(byHour, byWeekday, overall, dayMedians.size)
}

/**
 * Stress on days after short nights against the other days: [medianAfterShort] and [medianOther]
 * of the days' median percent from baseline, and [difference] (short minus other; negative means
 * lower HRV, more strain, after short nights). With [shortDays] and [otherDays] behind them.
 * An association over this person's own days, not evidence that short sleep caused it.
 */
data class StressAfterShortSleep(
    val medianAfterShort: Double,
    val medianOther: Double,
    val difference: Double,
    val shortDays: Int,
    val otherDays: Int,
)

/** The fewest days [stressAfterShortSleep] needs on each side. App heuristic. */
const val StressAfterShortSleepMinDaysPerSide: Int = 4

/**
 * Compares the median stress on days whose sleep ([sleepMinutesByDate], for example
 * `totalSleepMinutesByDate`, keyed by the date the sleep ends on) was below [needMinutes] with
 * the days at or above it. Sleep must be finite and not negative. [stressByDay] is each day's median percent from baseline. Days
 * without both values are left out. Returns null with fewer than [minDaysPerSide] days on
 * either side. No significance is claimed; the result is an association.
 */
fun stressAfterShortSleep(
    stressByDay: Map<LocalDate, Double>,
    sleepMinutesByDate: Map<LocalDate, Double>,
    needMinutes: Double,
    minDaysPerSide: Int = StressAfterShortSleepMinDaysPerSide,
): StressAfterShortSleep? {
    if (!(needMinutes > 0.0)) return null
    val (short, other) = stressByDay.entries
        .filter { entry ->
            entry.value.isFinite() && sleepMinutesByDate[entry.key]?.let { it.isFinite() && it >= 0.0 } == true
        }
        .partition { sleepMinutesByDate.getValue(it.key) < needMinutes }
    val minimum = minDaysPerSide.coerceAtLeast(1)
    if (short.size < minimum || other.size < minimum) return null
    val shortMedian = short.map { it.value }.medianOrNull() ?: return null
    val otherMedian = other.map { it.value }.medianOrNull() ?: return null
    return StressAfterShortSleep(shortMedian, otherMedian, shortMedian - otherMedian, short.size, other.size)
}
