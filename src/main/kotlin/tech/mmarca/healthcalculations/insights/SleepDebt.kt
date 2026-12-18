package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import java.time.ZoneId
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.model.SleepStage
import tech.mmarca.healthcalculations.model.dailyNaps
import tech.mmarca.healthcalculations.model.dailySleepSummary
import tech.mmarca.healthcalculations.preferences.SleepWindow

/** Nights a sleep debt looks back over by default. App heuristic. */
const val SleepDebtDefaultWindowNights = 7

/** Longest window accepted. App heuristic. */
const val SleepDebtMaxWindowNights = 14

/** Weight kept per night of age: a night three nights old counts 0.85^3, about 0.61. App heuristic. */
const val SleepDebtDecayPerNight = 0.85

/**
 * Share of a surplus night that is taken off the debt. Below 1 because recovery sleep after
 * short nights was found not to repay the loss in full (Depner et al. 2019); the value itself is
 * an app heuristic, not a figure from that paper.
 */
const val SleepDebtRepayFactor = 0.5

/** Fewest nights with data before a debt is reported. App heuristic. */
const val SleepDebtMinNightsWithData = 3

/** Result of [sleepDebt]. [debtMinutes] is never negative: surplus is not banked. */
data class SleepDebtResult(
    val debtMinutes: Double,
    val nightsUsed: Int,
    val windowNights: Int,
)

/**
 * A decayed sleep debt over the [windowNights] nights ending on [endDate] (inclusive).
 *
 * Each night with data adds [needMinutes] minus its sleep when short, or subtracts
 * [repayFactor] times the surplus when long, weighted by [decayPerNight] to the power of its age
 * (the latest night has age 0). The sum, floored at zero, is the debt. Nights without data are
 * skipped, never read as zero sleep; fewer than [minNightsWithData] nights give null.
 *
 * Follows no single published model: the idea that sleep lost accumulates and weekend recovery
 * repays it only in part is from Depner et al. 2019, the decay and repay values are app heuristics.
 * It does not model circadian timing, sleep quality or individual recovery speed, and is not a
 * medical measure. [minutesByDate] is the sleep to count per date, night plus naps; see
 * [totalSleepMinutesByDate].
 */
fun sleepDebt(
    needMinutes: Double,
    minutesByDate: Map<LocalDate, Double>,
    endDate: LocalDate,
    windowNights: Int = SleepDebtDefaultWindowNights,
    decayPerNight: Double = SleepDebtDecayPerNight,
    repayFactor: Double = SleepDebtRepayFactor,
    minNightsWithData: Int = SleepDebtMinNightsWithData,
): SleepDebtResult? {
    if (!needMinutes.isFinite() || needMinutes <= 0.0) return null
    val window = windowNights.coerceIn(1, SleepDebtMaxWindowNights)
    var balance = 0.0
    var used = 0
    var weight = 1.0
    for (age in 0 until window) {
        val minutes = minutesByDate[endDate.minusDays(age.toLong())]
        if (minutes != null && minutes.isFinite() && minutes >= 0.0) {
            val gap = needMinutes - minutes
            balance += weight * if (gap >= 0.0) gap else gap * repayFactor
            used++
        }
        weight *= decayPerNight
    }
    if (used < minNightsWithData.coerceAtLeast(1)) return null
    return SleepDebtResult(debtMinutes = balance.coerceAtLeast(0.0), nightsUsed = used, windowNights = window)
}

/**
 * Minutes asleep per date in [dates]: the night [dailySleepSummary] finds plus the naps
 * [dailyNaps] finds (asleep time, not time in bed), with [extraNapMinutes] (for example from
 * [WearNaps]) added on top. A date with neither a night nor a nap is left out.
 */
fun totalSleepMinutesByDate(
    sessions: List<SleepData>,
    dates: Iterable<LocalDate>,
    sleepWindow: SleepWindow = SleepWindow.Default,
    zone: ZoneId = ZoneId.systemDefault(),
    extraNapMinutes: Map<LocalDate, Double> = emptyMap(),
): Map<LocalDate, Double> = buildMap {
    for (date in dates) {
        val night = dailySleepSummary(sessions, date, sleepWindow, zone)
        val naps = dailyNaps(sessions, date, sleepWindow, zone)
        val extra = extraNapMinutes[date]
        // The union, so two recordings of the same nap (or a nap over the night) count once.
        val asleepMs = unionAsleepMs(listOfNotNull(night) + naps)
        if (night == null && asleepMs == 0L && extra == null) continue
        put(date, asleepMs / 60_000.0 + (extra ?: 0.0))
    }
}

/**
 * Time asleep across [sessions] as the union of their asleep intervals: the sleep-stage epochs
 * (awake stages excluded), or the whole session when it has no sleep-stage epochs, as
 * [asleepDurationMs] reads it. Overlapping recordings count once; separate ones add.
 */
private fun unionAsleepMs(sessions: List<SleepData>): Long {
    val intervals = sessions.flatMap { session ->
        val asleep = session.stages.filter { it.stageType in AsleepStageTypes }
        if (asleep.isEmpty()) listOf(session.startTime to session.endTime)
        else asleep.map { it.startTime to it.endTime }
    }.filter { it.second.isAfter(it.first) }.sortedBy { it.first }
    var total = 0L
    var start: java.time.Instant? = null
    var end: java.time.Instant? = null
    for ((s, e) in intervals) {
        if (start == null || end == null || s.isAfter(end)) {
            if (start != null && end != null) total += end.toEpochMilli() - start.toEpochMilli()
            start = s
            end = e
        } else if (e.isAfter(end)) {
            end = e
        }
    }
    if (start != null && end != null) total += end.toEpochMilli() - start.toEpochMilli()
    return total
}

private val AsleepStageTypes = setOf(
    SleepStage.STAGE_SLEEPING,
    SleepStage.STAGE_LIGHT,
    SleepStage.STAGE_DEEP,
    SleepStage.STAGE_REM,
)
