package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import kotlin.math.floor

/** Fewest qualifying nights before a personal need is estimated at all. App heuristic. */
const val SleepNeedMinQualifyingNights = 14

/** Nights before a qualifying night that must each have reached the default need. App heuristic. */
const val SleepNeedPrecedingNights = 3

/**
 * One night as the need estimate reads it. [sleepMinutes] is the sleep of the night (the caller may
 * add naps); [unconstrained] is the caller's statement that nothing cut the night short, for example
 * no alarm and not a work day.
 */
data class SleepNightObservation(
    val date: LocalDate,
    val sleepMinutes: Double,
    val unconstrained: Boolean,
)

/** A personal sleep need as a range: [medianMinutes] with the interquartile band [lowMinutes]..[highMinutes]. */
data class SleepNeedRange(
    val lowMinutes: Double,
    val medianMinutes: Double,
    val highMinutes: Double,
    val qualifyingNights: Int,
)

/**
 * A personal sleep need from nights that were free to run as long as they wanted.
 *
 * Follows the idea of Kitamura et al. 2016 (Sci Rep 6:35812), who fitted an asymptote of sleep
 * duration under an extended sleep opportunity in a laboratory. This does not reproduce that: no
 * controlled opportunity and no asymptote fit. It is an app heuristic on free-living data. A night
 * qualifies when [SleepNightObservation.unconstrained] is set and each of the [precedingNights]
 * nights before it (by calendar date, all present) reached [defaultNeedMinutes], so it was not a
 * night of catching up. The median of the qualifying nights is the estimate and their interquartile
 * range (linear interpolation) is the band. Null until [minQualifyingNights] nights qualify.
 *
 * Not a medical measure, and not a diagnosis of too little or too much sleep.
 */
fun estimateSleepNeed(
    nights: List<SleepNightObservation>,
    defaultNeedMinutes: Double,
    precedingNights: Int = SleepNeedPrecedingNights,
    minQualifyingNights: Int = SleepNeedMinQualifyingNights,
): SleepNeedRange? {
    val byDate = nights.filter { it.sleepMinutes.isFinite() && it.sleepMinutes >= 0.0 }.associateBy { it.date }
    val qualifying = byDate.values.filter { night ->
        night.unconstrained && (1..precedingNights).all { back ->
            (byDate[night.date.minusDays(back.toLong())]?.sleepMinutes ?: -1.0) >= defaultNeedMinutes
        }
    }.map { it.sleepMinutes }.sorted()
    if (qualifying.size < minQualifyingNights.coerceAtLeast(1)) return null
    return SleepNeedRange(
        lowMinutes = quantile(qualifying, 0.25),
        medianMinutes = quantile(qualifying, 0.5),
        highMinutes = quantile(qualifying, 0.75),
        qualifyingNights = qualifying.size,
    )
}

/**
 * [this] age band with the ideal range replaced by [need]'s band, hours. The floor and the ceiling
 * stay the age band's, moved only to keep them outside the ideal range. Null [need] returns [this],
 * so the score does not change without a personal estimate.
 */
fun SleepDurationTarget.withPersonalNeed(need: SleepNeedRange?): SleepDurationTarget {
    need ?: return this
    val low = need.lowMinutes / 60.0
    val high = need.highMinutes / 60.0
    return copy(
        idealMinHours = low,
        idealMaxHours = high,
        floorHours = minOf(floorHours, low),
        ceilingHours = maxOf(ceilingHours, high),
    )
}

/** Sorted [values], the [q] quantile by linear interpolation between closest ranks. */
private fun quantile(sorted: List<Double>, q: Double): Double {
    val position = q * (sorted.size - 1)
    val lower = floor(position).toInt()
    val upper = minOf(lower + 1, sorted.lastIndex)
    return sorted[lower] + (sorted[upper] - sorted[lower]) * (position - lower)
}
