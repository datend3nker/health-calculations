package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class FastingPhase { EATING, FASTING, LOW_ENERGY_DAY, NORMAL_DAY }

/** Where a plan stands: in [phase] from [since] until [until], when [next] begins. */
data class FastingState(
    val phase: FastingPhase,
    val since: Instant,
    val until: Instant,
    val next: FastingPhase,
    val timeLeft: Duration,
)

/**
 * The state at [now] for someone whose clock is [zone]'s. A plan is kept in wall-clock time, so
 * the window stays where the user put it across a clock change or a move to another zone; the
 * phase that spans a clock change is an hour shorter or longer. A time the clock skips is read
 * as that much later, a time it repeats as its first occurrence.
 */
fun FastingPlan.stateAt(now: Instant, zone: ZoneId): FastingState = when (this) {
    is FastingPlan.DailyWindow -> windowStateAt(now, zone)
    is FastingPlan.WeeklyLowDays -> lowDayStateAt(now, zone)
}

private fun FastingPlan.DailyWindow.windowStateAt(now: Instant, zone: ZoneId): FastingState {
    val today = LocalDate.ofInstant(now, zone)
    val changes = (-2L..2L).flatMap { offset ->
        val date = today.plusDays(offset)
        val (eatingStart, eatingEnd) = timesOn(date.dayOfWeek)
        val endDate = if (eatingEnd <= eatingStart) date.plusDays(1) else date
        listOf(
            date.atTime(eatingStart).atZone(zone).toInstant() to FastingPhase.EATING,
            endDate.atTime(eatingEnd).atZone(zone).toInstant() to FastingPhase.FASTING,
        )
    }.sortedBy { it.first }
    val (since, phase) = changes.last { it.first <= now }
    val (until, next) = changes.first { it.first > now }
    return FastingState(phase, since, until, next, Duration.between(now, until))
}

private fun FastingPlan.WeeklyLowDays.lowDayStateAt(now: Instant, zone: ZoneId): FastingState {
    fun phaseOn(date: LocalDate) =
        if (date.dayOfWeek in lowDays) FastingPhase.LOW_ENERGY_DAY else FastingPhase.NORMAL_DAY

    val today = LocalDate.ofInstant(now, zone)
    val phase = phaseOn(today)
    var first = today
    while (phaseOn(first.minusDays(1)) == phase) first = first.minusDays(1)
    var after = today.plusDays(1)
    while (phaseOn(after) == phase) after = after.plusDays(1)
    val until = after.atStartOfDay(zone).toInstant()
    return FastingState(
        phase = phase,
        since = first.atStartOfDay(zone).toInstant(),
        until = until,
        next = phaseOn(after),
        timeLeft = Duration.between(now, until),
    )
}
