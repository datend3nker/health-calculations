package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.min
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.preferences.SleepWindow

/**
 * Share of the debt, in hours, that moves the duration band's upper bound and ceiling up:
 * recovery sleep after short nights is not a surplus to punish. App heuristic.
 */
const val SleepDebtBandShare = 0.5

/** Most the band moves up, in hours. App heuristic. */
const val SleepDebtBandMaxExtraHours = 2.0

/** Smallest shift worth showing, in hours (six minutes). */
const val SleepDebtBandMinExtraHours = 0.1

/** Hours the duration band's upper bound and ceiling move up for a sleep debt of [debtMinutes]. */
fun sleepDebtBandExtraHours(debtMinutes: Double?): Double {
    if (debtMinutes == null || !debtMinutes.isFinite() || debtMinutes <= 0.0) return 0.0
    val hours = min(debtMinutes / 60.0 * SleepDebtBandShare, SleepDebtBandMaxExtraHours)
    return if (hours < SleepDebtBandMinExtraHours) 0.0 else hours
}

/** The band with its upper bound and ceiling [extraHours] higher; the lower bound and floor stay. */
fun SleepDurationTarget.withSleepDebtExtra(extraHours: Double): SleepDurationTarget {
    if (extraHours <= 0.0) return this
    return copy(idealMaxHours = idealMaxHours + extraHours, ceilingHours = ceilingHours + extraHours)
}

/**
 * The sleep debt of the nights before [selectedDate], in minutes (0 when none or too few nights).
 * Only prior nights count, never the night being scored, and the window is the score's own
 * lookback ([SleepScoreLookbackDays] less the night itself) so every screen that loads that
 * lookback gets the same figure. The need is the personal one, else the middle of the age band.
 */
fun priorNightsSleepDebtMinutes(
    sessions: List<SleepData>,
    selectedDate: LocalDate,
    sleepWindow: SleepWindow,
    zone: ZoneId,
    ageYears: Int?,
    personalNeed: SleepNeedRange?,
): Double {
    val band = sleepDurationTargetForAge(ageYears)
    val needMinutes = personalNeed?.medianMinutes ?: ((band.idealMinHours + band.idealMaxHours) / 2.0 * 60.0)
    val nights = (SleepScoreLookbackDays - 1).toInt()
    val dates = (1..nights).map { selectedDate.minusDays(it.toLong()) }
    val minutes = totalSleepMinutesByDate(sessions, dates, sleepWindow, zone)
    return sleepDebt(needMinutes, minutes, selectedDate.minusDays(1), windowNights = nights)?.debtMinutes ?: 0.0
}
