package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrainingLoadWeekTest {
    private fun <T : Any> nn(value: T?): T = checkNotNull(value)

    private val end = LocalDate.of(2026, 12, 18)

    private fun days(count: Int, load: (Int) -> Double): Map<LocalDate, Double> =
        (0 until count).associate { end.minusDays(it.toLong()) to load(it) }

    @Test
    fun fewerThanFourteenDaysGivesNull() {
        assertNull(acuteChronicLoad(days(13) { 50.0 }, end))
        assertNotNull(acuteChronicLoad(days(14) { 50.0 }, end))
    }

    @Test
    fun evenLoadIsSteadyWithRatioOne() {
        val result = nn(acuteChronicLoad(days(28) { 50.0 }, end))
        assertEquals(350.0, result.acuteLoad, 1e-9)
        assertEquals(350.0, result.chronicWeeklyLoad, 1e-9)
        assertEquals(1.0, nn(result.ratio), 1e-9)
        assertEquals(TrainingLoadVerdict.STEADY, result.verdict)
    }

    @Test
    fun bandsFollowTheRatio() {
        assertEquals(TrainingLoadVerdict.DETRAINING, verdictForRatio(0.5))
        assertEquals(TrainingLoadVerdict.STEADY, verdictForRatio(0.8))
        assertEquals(TrainingLoadVerdict.BUILDING, verdictForRatio(1.1))
        assertEquals(TrainingLoadVerdict.SPIKE, verdictForRatio(1.5))
    }

    @Test
    fun aHardWeekAfterEasyOnesIsASpike() {
        val load = days(28) { if (it < 7) 150.0 else 20.0 }
        val result = nn(acuteChronicLoad(load, end))
        assertEquals(TrainingLoadVerdict.SPIKE, result.verdict)
    }

    @Test
    fun aQuietWeekAfterBusyOnesIsDetraining() {
        val load = days(28) { if (it < 7) 5.0 else 60.0 }
        assertEquals(TrainingLoadVerdict.DETRAINING, acuteChronicLoad(load, end)?.verdict)
    }

    @Test
    fun allZeroHasNoRatio() {
        val result = nn(acuteChronicLoad(days(20) { 0.0 }, end))
        assertNull(result.ratio)
        assertNull(result.verdict)
    }

    @Test
    fun daysOutsideTheWindowAreIgnored() {
        val load = days(28) { 50.0 } + (end.minusDays(40) to 9_999.0) + (end.plusDays(1) to 9_999.0)
        assertEquals(350.0, nn(acuteChronicLoad(load, end)).acuteLoad, 1e-9)
    }

    @Test
    fun recoveryRisesWithSessionLoadAndStaysInBounds() {
        var previous = 0.0
        for (load in listOf(1.0, 20.0, 50.0, 100.0, 200.0, 1_000.0, 100_000.0)) {
            val hours = nn(recoveryTimeHours(load, 50.0))
            assertTrue(hours >= previous)
            assertTrue(hours in MinimumRecoveryHours..MaximumRecoveryHours)
            previous = hours
        }
        assertEquals(MinimumRecoveryHours, recoveryTimeHours(0.01, 50.0)!!, 0.0)
        assertEquals(MaximumRecoveryHours, recoveryTimeHours(1e9, 50.0)!!, 0.0)
        assertEquals(UsualSessionRecoveryHours, recoveryTimeHours(50.0, 50.0)!!, 1e-9)
    }

    @Test
    fun modifiersMoveTheHoursTheRightWay() {
        val base = nn(recoveryTimeHours(50.0, 50.0))
        assertTrue(nn(recoveryTimeHours(50.0, 50.0, heartRateRecoveryDropBpm = 30)) < base)
        assertTrue(nn(recoveryTimeHours(50.0, 50.0, heartRateRecoveryDropBpm = 5)) > base)
        assertEquals(base, nn(recoveryTimeHours(50.0, 50.0, heartRateRecoveryDropBpm = 18)), 1e-9)
        assertTrue(nn(recoveryTimeHours(50.0, 50.0, verdict = TrainingLoadVerdict.SPIKE)) > base)
        assertTrue(nn(recoveryTimeHours(50.0, 50.0, restingHeartRateDeltaPercent = 8.0)) > base)
        assertEquals(base, nn(recoveryTimeHours(50.0, 50.0, restingHeartRateDeltaPercent = 2.0)), 1e-9)
    }

    @Test
    fun noLoadGivesNull() {
        assertNull(recoveryTimeHours(0.0, 50.0))
        assertNull(recoveryTimeHours(50.0, 0.0))
    }

    @Test
    fun nonFiniteLoadsGiveNullRecoveryTime() {
        assertNull(recoveryTimeHours(Double.NaN, 50.0))
        assertNull(recoveryTimeHours(50.0, Double.NaN))
        assertNull(recoveryTimeHours(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY))
    }

    @Test
    fun nonFiniteDailyLoadsAreLeftOutNotCountedAsRest() {
        val load = days(28) { 50.0 } + (end to Double.POSITIVE_INFINITY)
        val result = nn(acuteChronicLoad(load, end))
        assertEquals(27, result.daysWithData)
        assertTrue(result.acuteLoad.isFinite())
        assertTrue(result.chronicWeeklyLoad.isFinite())
        assertNull(acuteChronicLoad(days(13) { 50.0 } + (end.minusDays(20) to Double.NaN), end))
    }
}
