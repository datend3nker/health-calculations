package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.sqrt
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.model.dailySleepSummary
import tech.mmarca.healthcalculations.model.sleepRangeStartFor
import tech.mmarca.healthcalculations.preferences.SleepWindow
import tech.mmarca.healthcalculations.stats.circularMeanMinutes

/** Fewest day pairs (a night and the one after it, both with data) before an index is given. App heuristic. */
const val SleepRegularityMinPairs = 4

/** Fewest nights before onset and wake variability is given. App heuristic. */
const val SleepTimingMinNights = 4

private const val MinutesPerDay = 24 * 60

/**
 * [index] on the paper's -100..100 scale (100 = the same asleep/awake state at every timepoint,
 * 0 = what chance gives, negative = the opposite); [percentAgreement] is the raw 0..100 share.
 */
data class SleepRegularityIndex(
    val index: Double,
    val percentAgreement: Double,
    val pairs: Int,
)

/**
 * The Sleep Regularity Index of Phillips et al. 2017: the percent agreement of the asleep/awake
 * state at timepoints 24 h apart, scaled to -100..100 as SRI = -100 + 200 * agreement.
 *
 * The paper used wrist-actigraphy epochs. Here the state per minute comes from the sleep stages of
 * [sessions] (a session without stages counts as asleep throughout). A "day" starts where
 * [sleepWindow] starts the night of its date and runs 24 h; a date counts when it has a night. Only
 * pairs of consecutive dates that both have a night are compared, so a gap in the data is never read
 * as being awake. Fewer than [minPairs] pairs give null. Over the last [windowNights] dates up to
 * [endDate] (inclusive). Pairs are compared 24 h of absolute time apart, so a daylight-saving
 * change shifts the second day by an hour.
 *
 * It does not weight the nights, handle shift work, or judge whether a value is good.
 */
fun sleepRegularityIndex(
    sessions: List<SleepData>,
    endDate: LocalDate,
    windowNights: Int = 7,
    sleepWindow: SleepWindow = SleepWindow.Default,
    zone: ZoneId = ZoneId.systemDefault(),
    minPairs: Int = SleepRegularityMinPairs,
): SleepRegularityIndex? {
    val dates = (0 until windowNights.coerceAtLeast(1)).map { endDate.minusDays(it.toLong()) }.reversed()
    val withNight = dates.filter { dailySleepSummary(sessions, it, sleepWindow, zone) != null }.toSet()
    val asleep = AsleepIntervals(sessions.flatMap { it.asleepIntervals() })
    var agree = 0L
    var total = 0L
    var pairs = 0
    for (date in dates) {
        if (date !in withNight || date.plusDays(1) !in withNight) continue
        val start = sleepRangeStartFor(date, sleepWindow).atZone(zone).toInstant()
        for (minute in 0 until MinutesPerDay) {
            val t = start.plus(Duration.ofMinutes(minute.toLong()))
            if (asleep.isAsleepAt(t) == asleep.isAsleepAt(t.plus(Duration.ofHours(24)))) agree++
            total++
        }
        pairs++
    }
    if (pairs < minPairs.coerceAtLeast(1) || total == 0L) return null
    val share = agree.toDouble() / total
    return SleepRegularityIndex(index = -100.0 + 200.0 * share, percentAgreement = 100.0 * share, pairs = pairs)
}

/** Spread of the sleep onset and the wake time over several nights, minutes. */
data class SleepTimingVariability(
    val onsetSdMinutes: Double,
    val wakeSdMinutes: Double,
    val nights: Int,
)

/**
 * How much the clock time of falling asleep and of waking moves over the [windowNights] nights up
 * to [endDate]. The spread is the root-mean-square circular distance of each time from the circular
 * mean (so 23:50 and 00:10 are 20 minutes apart), in minutes. Onset is the first sleep stage of the
 * night, or its start without stages; wake is the end of the last sleep stage, or its end. Fewer than
 * [minNights] nights give null.
 *
 * This is the descriptive spread used alongside regularity measures such as Phillips et al. 2017's
 * index; it is not that index and it takes no threshold for "regular".
 */
fun sleepTimingVariability(
    sessions: List<SleepData>,
    endDate: LocalDate,
    windowNights: Int = 7,
    sleepWindow: SleepWindow = SleepWindow.Default,
    zone: ZoneId = ZoneId.systemDefault(),
    minNights: Int = SleepTimingMinNights,
): SleepTimingVariability? {
    val nights = (0 until windowNights.coerceAtLeast(1))
        .mapNotNull { dailySleepSummary(sessions, endDate.minusDays(it.toLong()), sleepWindow, zone) }
    if (nights.size < minNights.coerceAtLeast(2)) return null
    val onsets = nights.map { it.sleepOnset().minuteOfDay(zone) }
    val wakes = nights.map { it.sleepWake().minuteOfDay(zone) }
    return SleepTimingVariability(circularSd(onsets), circularSd(wakes), nights.size)
}

private fun circularSd(minutesOfDay: List<Int>): Double {
    val mean = checkNotNull(circularMeanMinutes(minutesOfDay))
    return sqrt(minutesOfDay.map { circularMinuteDifference(it, mean).toDouble().let { d -> d * d } }.average())
}

private fun Instant.minuteOfDay(zone: ZoneId): Int = atZone(zone).toLocalTime().let { it.hour * 60 + it.minute }

private fun SleepData.sleepOnset(): Instant =
    stages.filter { it.stageType.isSleepStage() }.minOfOrNull { it.startTime } ?: startTime

private fun SleepData.sleepWake(): Instant =
    stages.filter { it.stageType.isSleepStage() }.maxOfOrNull { it.endTime } ?: endTime

private fun SleepData.asleepIntervals(): List<Pair<Instant, Instant>> {
    // Only a session with no stages at all counts whole; staged but never asleep is not asleep.
    if (stages.isEmpty()) return listOf(startTime to endTime)
    return stages.filter { it.stageType.isSleepStage() }.map { it.startTime to it.endTime }
}

/**
 * The asleep intervals sorted and merged once, so a lookup is a binary search instead of a scan of
 * every interval: the index asks twice per minute of every compared day, which on a scan was
 * hundreds of millions of comparisons for a few weeks of staged nights. Each interval is
 * [start, end), and intervals that overlap or touch count as one, so the answer is the same.
 */
private class AsleepIntervals(intervals: List<Pair<Instant, Instant>>) {
    private val starts: List<Instant>
    private val ends: List<Instant>

    init {
        val startList = ArrayList<Instant>()
        val endList = ArrayList<Instant>()
        for ((start, end) in intervals.filter { it.first.isBefore(it.second) }.sortedBy { it.first }) {
            if (endList.isNotEmpty() && !start.isAfter(endList.last())) {
                if (end.isAfter(endList.last())) endList[endList.lastIndex] = end
            } else {
                startList += start
                endList += end
            }
        }
        starts = startList
        ends = endList
    }

    fun isAsleepAt(t: Instant): Boolean {
        // The last merged interval that starts at or before t, if t is before its end.
        var low = 0
        var high = starts.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid].isAfter(t)) high = mid - 1 else { found = mid; low = mid + 1 }
        }
        return found >= 0 && t.isBefore(ends[found])
    }
}
