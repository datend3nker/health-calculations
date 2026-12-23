package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveExpenditureTest {

    private val today = LocalDate.of(2026, 6, 30)
    private val start = today.minusDays(21)

    private fun intake(days: Int, kcal: Double = 2000.0) =
        (0 until days).map { IntakeDay(start.plusDays(it.toLong()), kcal, complete = true) }

    /** A weigh-in every week, losing [perWeek] kg. */
    private fun weighIns(perWeek: Double) =
        (0..3).map { WeighIn(start.plusWeeks(it.toLong()), 80.0 - perWeek * it) }

    @Test
    fun `expenditure is intake plus what the lost weight stood for`() {
        val result = AdaptiveExpenditure.estimate(intake(21), weighIns(0.5), today) as ExpenditureEstimate.Measured
        assertEquals(2000.0 + 0.5 / 7.0 * 7700.0, result.expenditureKcal, 0.001)
        assertEquals(-0.5, result.weightChangeKgPerWeek, 0.001)
        assertEquals(0, result.excludedDays)
    }

    @Test
    fun `missing and partial days are left out, not counted as zero`() {
        val logged = intake(21).mapIndexedNotNull { index, day ->
            when (index) {
                0 -> null
                1 -> day.copy(energyKcal = null)
                2 -> day.copy(energyKcal = 300.0, complete = false)
                else -> day
            }
        }
        val result = AdaptiveExpenditure.estimate(logged, weighIns(0.0), today) as ExpenditureEstimate.Measured
        assertEquals(2000.0, result.expenditureKcal, 0.001)
        assertEquals(18, result.completeIntakeDays)
        assertEquals(3, result.excludedDays)
    }

    @Test
    fun `too few weigh-ins, too short a span or too few food days give no estimate`() {
        fun notEnough(intake: List<IntakeDay>, weighIns: List<WeighIn>) =
            AdaptiveExpenditure.estimate(intake, weighIns, today) is ExpenditureEstimate.NotEnoughData
        assertTrue(notEnough(intake(21), weighIns(0.5).take(3)))
        assertTrue(notEnough(intake(21), (0..3).map { WeighIn(start.plusDays(it.toLong()), 80.0) }))
        assertTrue(notEnough(intake(10), weighIns(0.5)))
        assertTrue(notEnough(emptyList(), emptyList()))
    }

    @Test
    fun `data older than the window does not count`() {
        val old = today.plusDays(30)
        val result = AdaptiveExpenditure.estimate(intake(21), weighIns(0.5), old)
        assertEquals(ExpenditureEstimate.NotEnoughData(0, 0, 0), result)
    }

    @Test
    fun `an overflowing sum gives no estimate`() {
        val result = AdaptiveExpenditure.estimate(intake(21, Double.MAX_VALUE), weighIns(0.0), today)
        assertTrue(result is ExpenditureEstimate.NotEnoughData)
    }
}
