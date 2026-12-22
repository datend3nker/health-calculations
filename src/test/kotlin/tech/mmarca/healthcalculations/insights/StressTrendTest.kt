package tech.mmarca.healthcalculations.insights

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.DailyHrv
import tech.mmarca.healthcalculations.model.DailyRestingHR
import tech.mmarca.healthcalculations.model.HrvSample

class StressTrendTest {
    private val end = LocalDate.of(2026, 11, 30)
    private val zone = ZoneOffset.UTC

    private fun trend(
        days: Int = 7,
        resting: List<DailyRestingHR> = emptyList(),
        hrv: List<DailyHrv> = emptyList(),
        means: Map<LocalDate, Double> = emptyMap(),
        windows: List<HrvSample> = emptyList(),
    ) = stressTrend(end, days, zone, resting, hrv, means, windows, emptyList(), emptyList())

    @Test
    fun `no data gives one gap per day, oldest first`() {
        val t = trend(days = 14)
        assertEquals(14, t.size)
        assertEquals(end.minusDays(13), t.first().date)
        assertEquals(end, t.last().date)
        assertTrue(t.all { it.score == null && it.level == PhysiologicalStressLevel.NEEDS_MORE_DATA })
    }

    @Test
    fun `a night hrv far below its baseline scores higher than one above it`() {
        val base = (1..28).map { DailyHrv(end.minusDays(it.toLong() + 2), 60.0) }
        val low = end.minusDays(1)
        val high = end
        val t = trend(
            days = 2,
            hrv = base + DailyHrv(low, 30.0) + DailyHrv(high, 80.0),
        )
        val lowScore = t.first { it.date == low }.score
        val highScore = t.first { it.date == high }.score
        assertNotNull(lowScore)
        assertNotNull(highScore)
        assertTrue(lowScore!! > highScore!!)
    }

    @Test
    fun `a raised resting rate and daytime heart rate raise the score`() {
        val base = (1..28).map { DailyRestingHR(end.minusDays(it.toLong() + 1), 55) }
        val calm = trend(days = 1, resting = base + DailyRestingHR(end, 55), means = mapOf(end to 62.0))
        val strained = trend(days = 1, resting = base + DailyRestingHR(end, 66), means = mapOf(end to 90.0))
        assertTrue(strained.single().score!! > calm.single().score!!)
    }

    @Test
    fun `days is capped at zero for a negative request`() {
        assertTrue(trend(days = -3).isEmpty())
    }

    @Test
    fun `daytime windows need enough per day to count`() {
        val windows = listOf(HrvSample(Instant.parse("2026-11-30T10:00:00Z"), 30.0, "t"))
        assertNull(trend(days = 1, windows = windows).single().score)
    }

    private fun restWindows(day: LocalDate, meanNn: Double, moving: Boolean = false, count: Int = 4) =
        (0 until count).map {
            HrvSample(
                time = day.atStartOfDay(zone).plusHours(9L + it).toInstant(),
                rmssdMs = 25.0,
                source = "t",
                meanNnMs = meanNn,
                moving = moving,
            )
        }

    @Test
    fun `daytime mean NN windows at rest are scored against the daytime baseline`() {
        val history = (2..29).flatMap { restWindows(end.minusDays(it.toLong()), 850.0) }
        val calm = trend(days = 1, windows = history + restWindows(end, 850.0)).single()
        val fast = trend(days = 1, windows = history + restWindows(end, 650.0)).single()
        assertNotNull(calm.score)
        assertTrue(fast.score!! > calm.score!!)
    }

    @Test
    fun `moving windows are left out and rmssd alone gives no daytime value`() {
        val history = (2..29).flatMap { restWindows(end.minusDays(it.toLong()), 850.0) }
        assertNull(trend(days = 1, windows = history + restWindows(end, 650.0, moving = true)).single().score)
        val rmssdOnly = restWindows(end, 650.0).map { it.copy(meanNnMs = null, rmssdMs = 12.0) }
        assertNull(trend(days = 1, windows = history + rmssdOnly).single().score)
    }
}
