package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.model.SleepStage
import tech.mmarca.healthcalculations.preferences.SleepWindow

class SleepDebtRegularityNeedTest {
    private val zone = ZoneOffset.UTC
    private val end = LocalDate.of(2026, 6, 10)

    /** A night ending on [date] at [wakeHour]:[wakeMinute], [minutes] long, no stages. */
    private fun night(date: LocalDate, minutes: Long = 480, wakeHour: Int = 7, wakeMinute: Int = 0): SleepData {
        val wake = date.atTime(wakeHour, wakeMinute).atZone(zone).toInstant()
        val start = wake.minus(Duration.ofMinutes(minutes))
        return SleepData("n-$date", start, wake, minutes * 60_000, "test")
    }

    private fun nights(count: Int, build: (LocalDate) -> SleepData) =
        (0 until count).map { build(end.minusDays(it.toLong())) }

    @Test
    fun `identical nights are fully regular`() {
        val r = sleepRegularityIndex(nights(7) { night(it) }, end, zone = zone)!!
        assertEquals(100.0, r.index, 0.001)
        assertEquals(100.0, r.percentAgreement, 0.001)
        assertEquals(6, r.pairs)
    }

    @Test
    fun `shifted nights lower the index`() {
        val shifted = nights(7) { d -> if (d.dayOfMonth % 2 == 0) night(d, wakeHour = 10) else night(d) }
        val r = sleepRegularityIndex(shifted, end, zone = zone)!!
        assertTrue(r.index < 90.0)
        assertTrue(r.index > -100.0)
        assertEquals(-100.0 + 2.0 * r.percentAgreement, r.index, 0.001)
    }

    @Test
    fun `thin or gappy data gives null and a gap is not a pair`() {
        assertNull(sleepRegularityIndex(nights(3) { night(it) }, end, zone = zone))
        val gappy = nights(7) { night(it) }.filterIndexed { i, _ -> i % 2 == 0 }
        assertNull(sleepRegularityIndex(gappy, end, zone = zone))
    }

    @Test
    fun `timing variability is zero for equal nights and circular over midnight`() {
        val same = sleepTimingVariability(nights(7) { night(it) }, end, zone = zone)!!
        assertEquals(0.0, same.onsetSdMinutes, 0.001)
        assertEquals(0.0, same.wakeSdMinutes, 0.001)
        // Onsets 23:50 and 00:10 are 10 minutes from their mean, not 12 hours.
        val across = nights(6) { d ->
            if (d.dayOfMonth % 2 == 0) night(d, minutes = 430) else night(d, minutes = 470)
        }
        val v = sleepTimingVariability(across, end, zone = zone)!!
        assertEquals(20.0, v.onsetSdMinutes, 1.0)
        assertEquals(0.0, v.wakeSdMinutes, 0.001)
        assertNull(sleepTimingVariability(nights(3) { night(it) }, end, zone = zone))
    }

    @Test
    fun `debt adds shortfall and repays surplus only in part`() {
        val short = (0..6).associate { end.minusDays(it.toLong()) to 420.0 }
        val shortDebt = sleepDebt(480.0, short, end)!!.debtMinutes
        assertTrue(shortDebt > 60.0)
        val oneLong = short + (end to 600.0)
        val repaid = sleepDebt(480.0, oneLong, end)!!.debtMinutes
        // Latest night: 120 surplus * repay factor off, not all of it.
        assertEquals(shortDebt - 60.0 - 120.0 * SleepDebtRepayFactor, repaid, 0.001)
        assertTrue(repaid > 0.0)
    }

    @Test
    fun `debt decays old nights, skips missing nights and never goes negative`() {
        val old = sleepDebt(480.0, mapOf(end.minusDays(6) to 0.0, end to 480.0, end.minusDays(1) to 480.0), end)!!
        assertEquals(480.0 * Math.pow(SleepDebtDecayPerNight, 6.0), old.debtMinutes, 0.001)
        assertEquals(3, old.nightsUsed)
        val surplus = (0..6).associate { end.minusDays(it.toLong()) to 700.0 }
        assertEquals(0.0, sleepDebt(480.0, surplus, end)!!.debtMinutes, 0.0)
        assertNull(sleepDebt(480.0, mapOf(end to 300.0, end.minusDays(1) to 300.0), end))
        assertNull(sleepDebt(0.0, surplus, end))
    }

    @Test
    fun `total sleep adds naps and extra naps`() {
        val nap = SleepData(
            "nap", end.atTime(14, 0).atZone(zone).toInstant(), end.atTime(14, 30).atZone(zone).toInstant(),
            30 * 60_000L, "test",
        )
        val total = totalSleepMinutesByDate(
            listOf(night(end), nap), listOf(end, end.minusDays(1)), SleepWindow.Default, zone,
            extraNapMinutes = mapOf(end to 10.0),
        )
        assertEquals(480.0 + 30.0 + 10.0, total.getValue(end), 0.001)
        assertNull(total[end.minusDays(1)])
    }

    private fun obs(count: Int, minutes: (Int) -> Double, free: (Int) -> Boolean = { true }) =
        (0 until count).map { SleepNightObservation(end.minusDays((count - 1 - it).toLong()), minutes(it), free(it)) }

    @Test
    fun `need is the median with an interquartile band once enough nights qualify`() {
        val list = obs(30, { 470.0 + (it % 5) * 10.0 })
        val need = estimateSleepNeed(list, defaultNeedMinutes = 420.0)!!
        assertTrue(need.qualifyingNights >= 14)
        assertEquals(490.0, need.medianMinutes, 10.0)
        assertTrue(need.lowMinutes <= need.medianMinutes && need.medianMinutes <= need.highMinutes)
        assertTrue(need.highMinutes > need.lowMinutes)
    }

    @Test
    fun `need needs flagged nights after enough sleep`() {
        assertNull(estimateSleepNeed(obs(30, { 480.0 }, { false }), 420.0))
        assertNull(estimateSleepNeed(obs(10, { 480.0 }), 420.0))
        // Preceding nights short of the default need disqualify the next night.
        assertNull(estimateSleepNeed(obs(30, { 400.0 }), 420.0))
    }

    @Test
    fun `personal need replaces the ideal band but no need leaves the score unchanged`() {
        val age = sleepDurationTargetForAge(30)
        assertEquals(age, age.withPersonalNeed(null))
        val t = age.withPersonalNeed(SleepNeedRange(500.0, 520.0, 540.0, 20))
        assertEquals(500.0 / 60.0, t.idealMinHours, 1e-9)
        assertEquals(540.0 / 60.0, t.idealMaxHours, 1e-9)
        val session = night(end, minutes = 480)
        val base = calculateSleepScore(session, emptyList(), zone, 30)
        assertEquals(base, calculateSleepScore(session, emptyList(), zone, 30, personalNeed = null))
        val personal = calculateSleepScore(session, emptyList(), zone, 30, personalNeed = SleepNeedRange(560.0, 580.0, 600.0, 20))
        assertNotNull(personal.durationTarget)
        assertTrue(personal.durationPoints < base.durationPoints)
    }

    @Test
    fun `overlapping recordings of one nap count once and separate naps add`() {
        val date = LocalDate.of(2026, 6, 10)
        fun nap(id: String, h: Int, m: Int, minutes: Long): SleepData {
            val start = date.atTime(h, m).atZone(zone).toInstant()
            return SleepData(id, start, start.plus(Duration.ofMinutes(minutes)), minutes * 60_000, "test")
        }
        val sessions = listOf(
            nap("a", 14, 0, 30),
            nap("b", 14, 0, 30),
            nap("c", 14, 10, 30),
            nap("d", 16, 0, 20),
        )
        val minutes = totalSleepMinutesByDate(sessions, listOf(date), zone = zone)[date]
        // 14:00-14:40 once, plus 16:00-16:20.
        assertEquals(60.0, minutes!!, 0.001)
    }

    @Test
    fun `a staged session with no sleep stage is not asleep in the regularity index`() {
        val awakeOnly = nights(7) { d ->
            val n = night(d)
            n.copy(stages = listOf(SleepStage(n.startTime, n.endTime, SleepStage.STAGE_AWAKE)))
        }
        // Nobody asleep at any time: every minute agrees with the day before.
        assertEquals(100.0, sleepRegularityIndex(awakeOnly, end, zone = zone)!!.percentAgreement, 0.001)
        val shifted = nights(7) { d ->
            val n = if (d.dayOfMonth % 2 == 0) night(d, wakeHour = 10) else night(d)
            n.copy(stages = listOf(SleepStage(n.startTime, n.endTime, SleepStage.STAGE_AWAKE)))
        }
        assertEquals(100.0, sleepRegularityIndex(shifted, end, zone = zone)!!.percentAgreement, 0.001)
    }
}
