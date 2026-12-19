package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.SleepData
import tech.mmarca.healthcalculations.model.SleepStage

/** The index looks the asleep state up twice per minute; the lookup must not scan every stage. */
class SleepRegularityIntervalsTest {
    private val zone = ZoneOffset.UTC
    private val end = LocalDate.of(2026, 6, 10)

    private fun staged(date: LocalDate, stageMinutes: Long, overlapMinutes: Long = 0): SleepData {
        val wake = date.atTime(7, 0).atZone(zone).toInstant()
        val start = wake.minus(Duration.ofMinutes(480))
        val stages = generateSequence(start) { it.plus(Duration.ofMinutes(stageMinutes)) }
            .takeWhile { it.isBefore(wake) }
            .map { s ->
                SleepStage(s, minOf(s.plus(Duration.ofMinutes(stageMinutes + overlapMinutes)), wake), SleepStage.STAGE_LIGHT)
            }
            .toList()
        return SleepData("n-$date", start, wake, 480 * 60_000, "test", stages = stages)
    }

    private fun unstaged(date: LocalDate): SleepData {
        val wake = date.atTime(7, 0).atZone(zone).toInstant()
        return SleepData("u-$date", wake.minus(Duration.ofMinutes(480)), wake, 480 * 60_000, "test")
    }

    private fun nights(count: Int, build: (LocalDate) -> SleepData) =
        (0 until count).map { build(end.minusDays(it.toLong())) }

    @Test
    fun `touching and overlapping stages give the same index as the whole night`() {
        val whole = sleepRegularityIndex(nights(7) { unstaged(it) }, end, zone = zone)!!
        val touching = sleepRegularityIndex(nights(7) { staged(it, stageMinutes = 5) }, end, zone = zone)!!
        val overlapping = sleepRegularityIndex(nights(7) { staged(it, stageMinutes = 5, overlapMinutes = 3) }, end, zone = zone)!!
        assertEquals(whole.index, touching.index, 1e-9)
        assertEquals(whole.index, overlapping.index, 1e-9)
        assertEquals(100.0, whole.percentAgreement, 1e-9)
    }

    @Test
    fun `the index of many staged nights is computed in a bounded time`() {
        // 60 nights of one-minute stages: about 28 000 intervals, 170 000 lookups. A scan per lookup
        // takes minutes; the merged lookup takes well under a second, so the bound is generous.
        val sessions = nights(60) { staged(it, stageMinutes = 1) }
        val started = System.nanoTime()
        val r = sleepRegularityIndex(sessions, end, windowNights = 60, zone = zone)
        val seconds = (System.nanoTime() - started) / 1e9
        assertNotNull(r)
        assertEquals(100.0, r!!.percentAgreement, 1e-9)
        assertTrue("took $seconds s", seconds < 10.0)
    }
}
