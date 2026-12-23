package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** A day's logged food. [complete] is false when the user's log misses part of the day. */
data class IntakeDay(val date: LocalDate, val energyKcal: Double?, val complete: Boolean)

data class WeighIn(val date: LocalDate, val weightKg: Double)

sealed interface ExpenditureEstimate {
    /** What there is, against the minimums in [AdaptiveExpenditure]. */
    data class NotEnoughData(
        val weighInDays: Int,
        val weighInSpanDays: Int,
        val completeIntakeDays: Int,
    ) : ExpenditureEstimate

    data class Measured(
        val expenditureKcal: Double,
        val weightChangeKgPerWeek: Double,
        val completeIntakeDays: Int,
        /** Days of the span left out for missing or partial food data. */
        val excludedDays: Int,
        val weighInSpanDays: Int,
    ) : ExpenditureEstimate
}

/**
 * Daily energy expenditure from what was eaten and how the weight moved:
 * mean intake minus the energy the weight trend (least squares) stands for.
 *
 * Days without complete food data are left out, never counted as zero; the mean assumes they
 * were like the others. A day logged as zero is taken as not logged. The result carries the logging's error, and the energy per kilogram is
 * an approximation: 7700 kcal/kg (the 3500 kcal per pound rule) roughly fits people with more
 * than 30 kg of body fat and overstates the energy in leaner people's weight change, and the
 * first weeks of a diet move mostly water (Hall, Int J Obes 2008;32:573,
 * doi:10.1038/sj.ijo.0803720). The window and the minimums are app heuristics.
 */
object AdaptiveExpenditure {
    const val KcalPerKgBodyWeight = 7700.0
    const val WindowDays = 28L
    const val MinSpanDays = 14
    const val MinWeighInDays = 4
    const val MinCompleteDays = 10
    const val MinCompleteShare = 0.7

    /**
     * Over the [WindowDays] before [today]; today itself is not over and does not count. The
     * intake days counted run from the first weigh-in up to the day before the last one. Several
     * weigh-ins on a day are averaged.
     */
    fun estimate(
        intake: List<IntakeDay>,
        weighIns: List<WeighIn>,
        today: LocalDate = LocalDate.now(),
    ): ExpenditureEstimate {
        val from = today.minusDays(WindowDays)
        val weights = weighIns
            .filter { it.date >= from && it.date <= today && it.weightKg.isFinite() && it.weightKg > 0.0 }
            .groupBy { it.date }
            .mapValues { (_, day) -> day.sumOf { it.weightKg } / day.size }
        val first = weights.keys.minOrNull()
        val last = weights.keys.maxOrNull()
        val span = if (first == null || last == null) 0 else ChronoUnit.DAYS.between(first, last).toInt()
        val eaten = if (first == null || last == null) emptyList() else completeDays(intake, first, last)
        val enough = first != null &&
            weights.size >= MinWeighInDays &&
            span >= MinSpanDays &&
            eaten.size >= MinCompleteDays &&
            eaten.size >= span * MinCompleteShare
        if (!enough) return ExpenditureEstimate.NotEnoughData(weights.size, span, eaten.size)

        val slope = slopePerDay(weights, first)
        val expenditure = eaten.sum() / eaten.size - slope * KcalPerKgBodyWeight
        if (!expenditure.isFinite() || expenditure <= 0.0) return ExpenditureEstimate.NotEnoughData(weights.size, span, eaten.size)
        return ExpenditureEstimate.Measured(
            expenditureKcal = expenditure,
            weightChangeKgPerWeek = slope * 7.0,
            completeIntakeDays = eaten.size,
            excludedDays = span - eaten.size,
            weighInSpanDays = span,
        )
    }

    /** The energy of each complete day from [first] to before [last]; a date's first entry counts. */
    private fun completeDays(intake: List<IntakeDay>, first: LocalDate, last: LocalDate): List<Double> =
        intake
            .filter { it.date >= first && it.date < last }
            .distinctBy { it.date }
            .mapNotNull { day -> day.energyKcal?.takeIf { day.complete && it.isFinite() && it > 0.0 } }

    private fun slopePerDay(weights: Map<LocalDate, Double>, origin: LocalDate): Double {
        val points = weights.map { (date, kg) -> ChronoUnit.DAYS.between(origin, date).toDouble() to kg }
        val meanX = points.sumOf { it.first } / points.size
        val meanY = points.sumOf { it.second } / points.size
        val spread = points.sumOf { (x, _) -> (x - meanX) * (x - meanX) }
        return points.sumOf { (x, y) -> (x - meanX) * (y - meanY) } / spread
    }
}
