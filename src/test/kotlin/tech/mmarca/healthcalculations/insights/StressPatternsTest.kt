package tech.mmarca.healthcalculations.insights

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StressPatternsTest {
    private val zone = ZoneId.of("Europe/Vienna")
    private val end = LocalDate.of(2026, 12, 14) // a Monday

    private fun day(date: LocalDate, vararg hourValues: Pair<Int, Double>) = hourValues.map { (h, v) ->
        DaytimeStressPoint(date.atTime(h, 10).atZone(zone).toInstant(), v)
    }

    private fun curves(days: Int, f: (LocalDate) -> List<DaytimeStressPoint>) =
        (0 until days).associate { end.minusDays(it.toLong()).let { d -> d to f(d) } }

    @Test
    fun hourOfDayStandsOutOnlyWhereItDiffers() {
        val c = curves(14) { d -> day(d, 9 to 0.0, 10 to 0.0, 15 to -25.0, 16 to -25.0, 12 to 0.0) }
        val p = stressPatterns(c, zone)!!
        assertEquals(14, p.daysUsed)
        assertTrue(p.byHour.getValue(15).standsOut)
        assertEquals(14, p.byHour.getValue(15).days)
        assertFalse(p.byHour.getValue(9).standsOut)
        assertEquals(0.0, p.overallMedianPercentFromBaseline, 1e-9)
    }

    @Test
    fun weekdayStandsOutAndWindowLimitsDays() {
        val c = curves(60) { d ->
            val v = if (d.dayOfWeek == DayOfWeek.FRIDAY) -30.0 else 0.0
            day(d, 9 to v, 11 to v, 14 to v)
        }
        val p = stressPatterns(c, zone)!!
        assertEquals(28, p.daysUsed)
        assertTrue(p.byWeekday.getValue(DayOfWeek.FRIDAY).standsOut)
        assertFalse(p.byWeekday.getValue(DayOfWeek.TUESDAY).standsOut)
        assertEquals(4, p.byWeekday.getValue(DayOfWeek.FRIDAY).days)
    }

    @Test
    fun thinDataGivesNullOrOmitsBuckets() {
        assertNull(stressPatterns(emptyMap(), zone))
        assertNull(stressPatterns(curves(3) { d -> day(d, 9 to 0.0, 10 to 0.0, 11 to 0.0) }, zone))
        // days with fewer than 3 points do not count
        assertNull(stressPatterns(curves(10) { d -> day(d, 9 to 0.0, 10 to 0.0) }, zone))
        // an hour seen on only 2 days is omitted
        val c = curves(8) { d ->
            if (d.dayOfMonth % 4 == 0) day(d, 9 to 0.0, 10 to 0.0, 20 to -50.0, 21 to 0.0) else day(d, 9 to 0.0, 10 to 0.0, 11 to 0.0)
        }
        assertFalse(stressPatterns(c, zone)!!.byHour.containsKey(20))
    }

    @Test
    fun afterShortSleepComparesAndNeedsEnoughDays() {
        val dates = (0 until 12).map { end.minusDays(it.toLong()) }
        val stress = dates.associateWith { if (it.dayOfMonth % 2 == 0) -20.0 else 5.0 }
        val sleep = dates.associateWith { if (it.dayOfMonth % 2 == 0) 330.0 else 480.0 }
        val r = stressAfterShortSleep(stress, sleep, 420.0)!!
        assertEquals(-25.0, r.difference, 1e-9)
        assertEquals(6, r.shortDays)
        assertEquals(6, r.otherDays)
        assertNull(stressAfterShortSleep(stress.entries.take(5).associate { it.key to it.value }, sleep, 420.0))
        assertNull(stressAfterShortSleep(stress, sleep, 0.0))
        assertNull(stressAfterShortSleep(stress, sleep.mapValues { 480.0 }, 420.0))
    }

    @Test
    fun newestEmptyDayEndsTheWindow() {
        val c = curves(4) { d -> day(d, 9 to 0.0, 10 to 0.0, 11 to 0.0) }.mapKeys { it.key.minusDays(31) } +
            mapOf(end to emptyList())
        assertNull(stressPatterns(c, zone))
    }

    @Test
    fun nonFinitePointsDoNotCount() {
        val c = curves(5) { d -> day(d, 9 to Double.NaN, 10 to Double.NaN, 11 to Double.NaN) }
        assertNull(stressPatterns(c, zone))
    }

    @Test
    fun invalidSleepMinutesAreLeftOut() {
        val dates = (0 until 8).map { end.minusDays(it.toLong()) }
        val stress = dates.associateWith { 0.0 }
        val sleep = dates.mapIndexed { i, d -> d to if (i < 4) 300.0 else Double.NaN }.toMap()
        assertNull(stressAfterShortSleep(stress, sleep, 420.0))
        assertNull(stressAfterShortSleep(stress, dates.associateWith { -5.0 }, 420.0))
        assertNull(stressAfterShortSleep(stress, dates.associateWith { Double.POSITIVE_INFINITY }, 420.0))
    }
}
