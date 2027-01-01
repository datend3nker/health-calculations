package tech.mmarca.healthcalculations.insights

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FastingScheduleTest {

    private val vienna = ZoneId.of("Europe/Vienna")

    private fun at(text: String, zone: ZoneId = vienna) = ZonedDateTime.of(LocalDateTime.parse(text), zone).toInstant()

    private fun window(start: String, end: String) =
        FastingPlan.DailyWindow(LocalTime.parse(start), LocalTime.parse(end))

    @Test
    fun `presets fast for their hours`() {
        val hours = listOf(FastingPreset.TWELVE_TWELVE, FastingPreset.FOURTEEN_TEN, FastingPreset.SIXTEEN_EIGHT)
            .map { (it.plan() as FastingPlan.DailyWindow).fastingLength.toHours() }
        assertEquals(listOf(12L, 14L, 16L), hours)
        assertTrue(FastingPreset.FIVE_TWO.plan() is FastingPlan.WeeklyLowDays)
    }

    @Test
    fun `the window is user editable within the caps`() {
        assertNull(FastingPlan.DailyWindow.of(LocalTime.of(12, 0), LocalTime.of(17, 0)))
        assertNull(FastingPlan.DailyWindow.of(LocalTime.of(8, 0), LocalTime.of(1, 0)))
        assertNull(FastingPlan.DailyWindow.of(LocalTime.of(8, 0), LocalTime.of(8, 0)))
        assertTrue(window("12:00", "18:00").shortEatingWindow)
        assertFalse(window("12:00", "20:00").shortEatingWindow)
    }

    @Test
    fun `eating and fasting follow each other`() {
        val eating = window("12:00", "20:00").stateAt(at("2026-06-10T13:00"), vienna)
        assertEquals(FastingPhase.EATING, eating.phase)
        assertEquals(Duration.ofHours(7), eating.timeLeft)
        assertEquals(FastingPhase.FASTING, eating.next)
        val fasting = window("12:00", "20:00").stateAt(at("2026-06-10T02:00"), vienna)
        assertEquals(FastingPhase.FASTING, fasting.phase)
        assertEquals(at("2026-06-09T20:00"), fasting.since)
        assertEquals(at("2026-06-10T12:00"), fasting.until)
    }

    @Test
    fun `a transition instant belongs to the new phase`() {
        val state = window("12:00", "20:00").stateAt(at("2026-06-10T20:00"), vienna)
        assertEquals(FastingPhase.FASTING, state.phase)
        assertEquals(Duration.ofHours(16), state.timeLeft)
    }

    @Test
    fun `an eating window may cross midnight`() {
        val state = window("18:00", "02:00").stateAt(at("2026-06-10T01:00"), vienna)
        assertEquals(FastingPhase.EATING, state.phase)
        assertEquals(at("2026-06-09T18:00"), state.since)
        assertEquals(at("2026-06-10T02:00"), state.until)
    }

    @Test
    fun `the fast over a clock change is an hour shorter or longer`() {
        val plan = window("12:00", "20:00")
        val spring = plan.stateAt(at("2026-03-28T22:00"), vienna)
        assertEquals(Duration.ofHours(15), Duration.between(spring.since, spring.until))
        val autumn = plan.stateAt(at("2026-10-24T22:00"), vienna)
        assertEquals(Duration.ofHours(17), Duration.between(autumn.since, autumn.until))
    }

    @Test
    fun `a skipped start time is read later`() {
        val state = window("02:30", "12:30").stateAt(at("2026-03-29T01:00"), vienna)
        assertEquals(at("2026-03-29T03:30"), state.until)
    }

    @Test
    fun `another zone keeps the wall clock window`() {
        val tokyo = ZoneId.of("Asia/Tokyo")
        val state = window("12:00", "20:00").stateAt(at("2026-06-10T13:00", tokyo), tokyo)
        assertEquals(at("2026-06-10T20:00", tokyo), state.until)
    }

    @Test
    fun `low days are whole calendar days`() {
        val plan = FastingPreset.FIVE_TWO.plan()!!
        // 2026-06-08 is a Monday.
        val monday = plan.stateAt(at("2026-06-08T15:00"), vienna)
        assertEquals(FastingPhase.LOW_ENERGY_DAY, monday.phase)
        assertEquals(Duration.ofHours(9), monday.timeLeft)
        val friday = plan.stateAt(at("2026-06-12T15:00"), vienna)
        assertEquals(FastingPhase.NORMAL_DAY, friday.phase)
        assertEquals(at("2026-06-12T00:00"), friday.since)
        assertEquals(at("2026-06-15T00:00"), friday.until)
        assertEquals(FastingPhase.LOW_ENERGY_DAY, friday.next)
    }

    @Test
    fun `low days are one or two and never in a row`() {
        assertNull(FastingPlan.WeeklyLowDays.of(emptySet()))
        assertNull(FastingPlan.WeeklyLowDays.of(setOf(DayOfWeek.SUNDAY, DayOfWeek.MONDAY)))
        assertNull(
            FastingPlan.WeeklyLowDays.of(setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY)),
        )
        assertEquals(500.0, FastingPlan.WeeklyLowDays.lowDayEnergyKcal(2000.0), 0.0)
    }

    @Test
    fun `changing the caller's days does not change the plan`() {
        val days = mutableSetOf(DayOfWeek.MONDAY)
        val plan = FastingPlan.WeeklyLowDays(days)
        days.clear()
        assertEquals(setOf(DayOfWeek.MONDAY), plan.lowDays)
        assertEquals(FastingPhase.LOW_ENERGY_DAY, plan.stateAt(at("2026-06-08T15:00"), vienna).phase)
    }

    @Test
    fun `a weekday with its own times is followed on that day only`() {
        val saturday = FastingPlan.EatingTimes(LocalTime.of(12, 0), LocalTime.of(20, 0))
        val plan = FastingPlan.DailyWindow(
            LocalTime.of(10, 0),
            LocalTime.of(18, 0),
            mapOf(DayOfWeek.SATURDAY to saturday),
        )
        val zone = ZoneId.of("UTC")

        // 2027-01-01 is a Friday.
        val friday = plan.stateAt(Instant.parse("2027-01-01T20:00:00Z"), zone)
        assertEquals(Instant.parse("2027-01-02T12:00:00Z"), friday.until)
        val onSaturday = plan.stateAt(Instant.parse("2027-01-02T19:00:00Z"), zone)
        assertEquals(FastingPhase.EATING, onSaturday.phase)
        assertEquals(Instant.parse("2027-01-02T20:00:00Z"), onSaturday.until)
    }

    @Test
    fun `a week whose windows overlap or leave too long a fast is refused`() {
        val start = LocalTime.of(10, 0)
        val end = LocalTime.of(18, 0)
        fun week(from: Int, until: Int) = FastingPlan.DailyWindow.of(
            start,
            end,
            mapOf(DayOfWeek.SATURDAY to FastingPlan.EatingTimes(LocalTime.of(from, 0), LocalTime.of(until, 0))),
        )

        assertNull(week(13, 21))
        // Only the overlap from Saturday into Sunday is wrong here, every gap is short enough.
        assertNull(
            FastingPlan.DailyWindow.of(
                start,
                LocalTime.of(2, 0),
                mapOf(
                    DayOfWeek.SATURDAY to FastingPlan.EatingTimes(LocalTime.of(18, 0), LocalTime.of(4, 0)),
                    DayOfWeek.SUNDAY to FastingPlan.EatingTimes(LocalTime.of(3, 0), LocalTime.of(19, 0)),
                ),
            ),
        )
        assertNotNull(week(12, 20))
    }

    @Test
    fun `windows a clock change pushes into each other are one`() {
        val plan = FastingPlan.DailyWindow(
            LocalTime.of(10, 0),
            LocalTime.of(2, 0),
            mapOf(
                DayOfWeek.SATURDAY to FastingPlan.EatingTimes(LocalTime.of(18, 30), LocalTime.of(2, 30)),
                DayOfWeek.SUNDAY to FastingPlan.EatingTimes(LocalTime.of(3, 0), LocalTime.of(19, 0)),
            ),
        )
        // 2026-03-29 in Vienna: Saturday's 02:30 is 03:30, after Sunday's 03:00.
        val state = plan.stateAt(Instant.parse("2026-03-29T01:15:00Z"), ZoneId.of("Europe/Vienna"))

        assertEquals(FastingPhase.EATING, state.phase)
        assertEquals(Instant.parse("2026-03-29T17:00:00Z"), state.until)
    }
}
