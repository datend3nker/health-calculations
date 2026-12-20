package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.model.SleepStage
import tech.mmarca.healthcalculations.preferences.SleepWindow

class SleepDebtDurationTest {
    private val zone: ZoneId = ZoneId.of("Europe/Berlin")
    private val today = LocalDate.of(2026, 6, 8)

    private fun night(date: LocalDate, minutes: Long): SleepData {
        val end = date.atTime(7, 0).atZone(zone).toInstant()
        val start = end.minus(Duration.ofMinutes(minutes))
        return SleepData(
            id = "n-$date",
            startTime = start,
            endTime = end,
            durationMs = Duration.ofMinutes(minutes).toMillis(),
            source = "test",
            stages = listOf(SleepStage(start, end, SleepStage.STAGE_LIGHT)),
        )
    }

    /** [priorMinutes] for each of the six nights before [today], then [tonight] on [today]. */
    private fun week(priorMinutes: Long, tonight: Long): List<SleepData> =
        (1L..6L).map { night(today.minusDays(it), priorMinutes) } + night(today, tonight)

    private fun score(sessions: List<SleepData>, need: SleepNeedRange? = null) = calculateSleepScoreForDate(
        selectedDate = today,
        sessions = sessions,
        sleepWindow = SleepWindow.Default,
        zone = zone,
        ageYears = 35,
        personalNeed = need,
    )

    @Test
    fun `no debt leaves the band and the points as they were`() {
        val estimate = score(week(priorMinutes = 8 * 60, tonight = 10 * 60 + 14))
        assertEquals(0.0, estimate.sleepDebtBandExtraHours, 0.0)
        assertEquals(sleepDurationTargetForAge(35), estimate.durationTarget)
        assertEquals(durationPoints(10 + 14 / 60.0, sleepDurationTargetForAge(35)), estimate.durationPoints, 0.001)
        assertTrue(estimate.durationPoints < 20.0)
    }

    @Test
    fun `a debt lets long recovery sleep keep its points`() {
        // Six nights of 6 h against a need of 8 h: a clear debt.
        val estimate = score(week(priorMinutes = 6 * 60, tonight = 10 * 60 + 14))
        assertTrue(estimate.sleepDebtBandExtraHours > 1.25)
        assertEquals(40.0, estimate.durationPoints, 0.001)
        assertEquals(9.0 + estimate.sleepDebtBandExtraHours, estimate.durationTarget!!.idealMaxHours, 0.001)
    }

    @Test
    fun `the shift is capped`() {
        assertEquals(2.0, sleepDebtBandExtraHours(50.0 * 60.0), 0.0)
        val estimate = score(week(priorMinutes = 3 * 60, tonight = 12 * 60))
        assertEquals(SleepDebtBandMaxExtraHours, estimate.sleepDebtBandExtraHours, 0.0)
        val target = estimate.durationTarget!!
        assertEquals(11.0, target.idealMaxHours, 0.001)
        assertEquals(13.0, target.ceilingHours, 0.001)
        assertTrue(estimate.durationPoints < 40.0)
    }

    @Test
    fun `the lower bound and the floor do not move`() {
        val base = sleepDurationTargetForAge(35)
        val shifted = base.withSleepDebtExtra(1.5)
        assertEquals(base.idealMinHours, shifted.idealMinHours, 0.0)
        assertEquals(base.floorHours, shifted.floorHours, 0.0)
    }

    @Test
    fun `a tiny debt does not move the band`() {
        assertEquals(0.0, sleepDebtBandExtraHours(10.0), 0.0)
        assertEquals(0.0, sleepDebtBandExtraHours(null), 0.0)
        assertEquals(0.0, sleepDebtBandExtraHours(0.0), 0.0)
    }

    @Test
    fun `the night being scored is not counted in its own debt`() {
        // Priors rested (8 h): tonight's 3 h would be a big debt if it counted, but it must not.
        val priors = (1L..6L).map { night(today.minusDays(it), 8 * 60) }
        val withShort = priors + night(today, 3 * 60)
        val withLong = priors + night(today, 12 * 60)
        assertEquals(0.0, score(withShort).sleepDebtBandExtraHours, 0.0)
        assertEquals(0.0, score(withLong).sleepDebtBandExtraHours, 0.0)
        assertEquals(
            0.0,
            priorNightsSleepDebtMinutes(withShort, today, SleepWindow.Default, zone, 35, null),
            0.0,
        )
    }

    @Test
    fun `too few prior nights give no debt`() {
        val sessions = listOf(night(today.minusDays(1), 4 * 60), night(today, 10 * 60))
        assertEquals(0.0, score(sessions).sleepDebtBandExtraHours, 0.0)
    }

    @Test
    fun `a personal need sets the debt`() {
        val need = SleepNeedRange(7 * 60.0, 7.5 * 60.0, 8.5 * 60.0, 10)
        // Nights at the need: no debt, no shift.
        assertEquals(0.0, score(week((7.5 * 60).toLong(), 9 * 60), need).sleepDebtBandExtraHours, 0.0)
        // 5 h nights: a real debt, so the band moves.
        assertTrue(score(week(5 * 60, 9 * 60), need).sleepDebtBandExtraHours > 0.0)
    }

    @Test
    fun `calculateSleepScore without a debt matches its old behaviour`() {
        val session = night(today, 10 * 60)
        val plain = calculateSleepScore(session, emptyList(), zone, 35)
        val explicit = calculateSleepScore(session, emptyList(), zone, 35, sleepDebtMinutes = 0.0)
        assertEquals(plain, explicit)
        assertEquals(0.0, plain.sleepDebtBandExtraHours, 0.0)
    }
}
