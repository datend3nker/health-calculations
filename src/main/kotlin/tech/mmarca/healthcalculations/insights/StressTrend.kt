package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import java.time.ZoneId
import tech.mmarca.healthcalculations.model.DailyHrv
import tech.mmarca.healthcalculations.model.DailyRestingHR
import tech.mmarca.healthcalculations.model.DaySignal
import tech.mmarca.healthcalculations.model.DaySignals
import tech.mmarca.healthcalculations.model.ExerciseData
import tech.mmarca.healthcalculations.model.HrvSample
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.stats.lowerMedianOrNull
import tech.mmarca.healthcalculations.stats.medianOrNull

/** The longest trend a screen offers, in days. */
const val StressTrendMaxDays: Int = 30

/** Days before a trend day its resting and night HRV baselines are taken from. */
const val StressTrendBaselineDays: Int = 28

/**
 * One day of the stress trend. [score] is null on a day with no stress signal (a gap, not a zero);
 * [level] is then [PhysiologicalStressLevel.NEEDS_MORE_DATA].
 */
data class StressTrendDay(
    val date: LocalDate,
    val score: Int?,
    val level: PhysiologicalStressLevel,
)

/**
 * The physiological stress score of each of the [days] days up to and including [endDate], oldest
 * first, from the figures a range read gives without opening each day: the daily resting heart rate,
 * the daily night HRV, the daily mean heart rate, the daytime HRV windows (read by their mean NN, at rest only: a window flagged [HrvSample.moving] or without a mean NN is not used), the sleep sessions
 * (they tell night from day windows) and the workouts. Each day is scored by
 * [calculatePhysiologicalStress], so the score is the day screen's, minus what only a full day read has
 * (sleep, hydration, nutrition, temperature, weekly load); a day screen's own score can differ a little.
 *
 * Baselines are the same as the day's: the lower median of the resting rate and the median night HRV
 * over the [StressTrendBaselineDays] days before the day, and [daytimeMeanNnBaseline] for the daytime
 * windows. The inputs should reach [StressTrendBaselineDays] days before the first day shown.
 */
fun stressTrend(
    endDate: LocalDate,
    days: Int,
    zone: ZoneId,
    dailyRestingHeartRate: List<DailyRestingHR>,
    dailyHrv: List<DailyHrv>,
    dailyMeanHeartRate: Map<LocalDate, Double>,
    daytimeHrvWindows: List<HrvSample>,
    sleepSessions: List<SleepData>,
    workouts: List<ExerciseData>,
): List<StressTrendDay> {
    val restingByDate = dailyRestingHeartRate.filter { it.bpm > 0L }.associate { it.date to it.bpm }
    val hrvByDate = dailyHrv.filter { it.rmssdMs > 0.0 }.associate { it.date to it.rmssdMs }
    val daytimeByDate = daytimeMeanNnByDate(sleepSessions, daytimeHrvWindows, zone)
    val daytimeWindowCount = atRestDaytimeWindows(sleepSessions, daytimeHrvWindows)
        .groupingBy { it.time.atZone(zone).toLocalDate() }
        .eachCount()
    val workoutsByDate = workouts.groupBy { it.startTime.atZone(zone).toLocalDate() }
    val baselineDays = StressTrendBaselineDays.toLong()

    return (days.coerceAtLeast(0) - 1 downTo 0).map { back ->
        val date = endDate.minusDays(back.toLong())
        val before = date.minusDays(baselineDays)
        val resting = restingByDate[date]
        val night = hrvByDate[date]
        val mean = dailyMeanHeartRate[date]
        val daytime = daytimeByDate[date]
        val loaded = buildSet {
            if (resting != null) add(DaySignal.RESTING_HEART_RATE)
            if (mean != null && mean > 0.0) add(DaySignal.AVG_HEART_RATE)
            if (night != null || daytime != null) add(DaySignal.HRV)
        }
        val signals = DaySignals(
            loadedMetrics = loaded,
            avgHeartRateBpm = Math.round(mean ?: 0.0),
            restingHeartRateBpm = resting ?: 0L,
            restingHeartRateBaselineBpm = restingByDate
                .filter { (d, _) -> d >= before && d < date }.values.lowerMedianOrNull(),
            hrvRmssdMs = night,
            hrvBaselineRmssdMs = hrvByDate.filter { (d, _) -> d >= before && d < date }.values.medianOrNull(),
            daytimeMeanNnMs = daytime,
            daytimeMeanNnBaselineMs = if (daytime != null) daytimeMeanNnBaseline(daytimeByDate, date) else null,
            daytimeRestHeartRateBpm = daytime?.let { 60_000.0 / it },
            daytimeHrvSampleCount = if (daytime != null) daytimeWindowCount[date] ?: 0 else 0,
            workouts = workoutsByDate[date].orEmpty(),
        )
        val estimate = calculatePhysiologicalStress(signals)
        StressTrendDay(date, estimate.score, estimate.level)
    }
}
