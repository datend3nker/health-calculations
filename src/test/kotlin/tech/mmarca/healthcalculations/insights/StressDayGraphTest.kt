package tech.mmarca.healthcalculations.insights

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.ExerciseData
import tech.mmarca.healthcalculations.model.HeartRateSample
import tech.mmarca.healthcalculations.model.SleepData

class StressDayGraphTest {
    private val date = LocalDate.of(2026, 11, 10)
    private val zone = ZoneOffset.UTC
    private fun at(hour: Int, minute: Int = 0) = Instant.parse("2026-11-10T%02d:%02d:00Z".format(hour, minute))
    private fun hr(hour: Int, minute: Int, bpm: Long) = HeartRateSample(at(hour, minute), bpm, "test")

    /** Two samples in the half hour starting at [hour]:[minute]. */
    private fun bucket(hour: Int, minute: Int, bpm: Long) =
        listOf(hr(hour, minute + 1, bpm), hr(hour, minute + 5, bpm))

    private fun sleep(from: Instant, to: Instant) =
        SleepData("s", from, to, to.toEpochMilli() - from.toEpochMilli(), "test")

    private fun workout(from: Instant, to: Instant) =
        ExerciseData("w", null, 0, from, to, to.toEpochMilli() - from.toEpochMilli(), "test")

    private fun graph(
        samples: List<HeartRateSample>,
        resting: Long? = 60,
        sleeps: List<SleepData> = emptyList(),
        workouts: List<ExerciseData> = emptyList(),
        hrv: List<DaytimeStressPoint> = emptyList(),
    ) = stressDayGraph(date, zone, samples, resting, sleeps, workouts, hrv)

    @Test
    fun `empty input gives an empty graph`() {
        val g = graph(emptyList(), resting = null)
        assertFalse(g.hasHeartRate)
        assertNull(g.restingBpm)
        assertEquals(StressDayGraphRestingSource.NONE, g.restingSource)
    }

    @Test
    fun `samples are averaged per half hour and shown above the measured resting rate`() {
        val g = graph(
            listOf(hr(9, 1, 70), hr(9, 20, 80), hr(9, 31, 90), hr(9, 40, 100)),
        )
        assertEquals(listOf(at(9), at(9, 30)), g.buckets.map { it.start })
        assertEquals(listOf(75.0, 95.0), g.buckets.map { it.averageBpm })
        assertEquals(listOf(15.0, 35.0), g.buckets.map { it.aboveRestingBpm })
        assertEquals(StressDayGraphRestingSource.MEASURED, g.restingSource)
    }

    @Test
    fun `a bucket with one sample and samples outside the day are gaps`() {
        val g = graph(
            listOf(hr(9, 1, 70), Instant.parse("2026-11-09T23:50:00Z").let { HeartRateSample(it, 80, "t") }) +
                listOf(HeartRateSample(Instant.parse("2026-11-11T00:00:00Z"), 80, "t")),
        )
        assertTrue(g.buckets.isEmpty())
    }

    @Test
    fun `workout and sleep buckets are marked and left out of the daytime list`() {
        val g = graph(
            bucket(3, 0, 50) + bucket(10, 0, 140) + bucket(12, 0, 72),
            sleeps = listOf(sleep(at(0), at(7))),
            workouts = listOf(workout(at(10), at(10, 30))),
        )
        assertEquals(
            listOf(StressDayGraphBucketKind.SLEEP, StressDayGraphBucketKind.WORKOUT, StressDayGraphBucketKind.DAYTIME),
            g.buckets.map { it.kind },
        )
        assertEquals(listOf(at(12)), g.daytimeBuckets.map { it.start })
        assertEquals(1, g.sleepSpans.size)
        assertEquals(1, g.workoutSpans.size)
    }

    @Test
    fun `sleep spans are cut to the day`() {
        val g = graph(emptyList(), sleeps = listOf(sleep(Instant.parse("2026-11-09T22:00:00Z"), at(6))))
        assertEquals(at(0), g.sleepSpans.single().start)
        assertEquals(at(6), g.sleepSpans.single().end)
    }

    @Test
    fun `without a resting rate the lower quarter of the waking buckets is the reference, workouts excluded`() {
        val g = graph(
            bucket(8, 0, 60) + bucket(9, 0, 70) + bucket(10, 0, 80) + bucket(11, 0, 90) + bucket(14, 0, 40),
            resting = null,
            workouts = listOf(workout(at(14), at(14, 30))),
        )
        assertEquals(StressDayGraphRestingSource.ESTIMATED, g.restingSource)
        assertEquals(60.0, g.restingBpm!!, 0.001)
        assertEquals(30.0, g.buckets.first { it.start == at(11) }.aboveRestingBpm!!, 0.001)
    }

    @Test
    fun `hrv points of the day pass through sorted, others are dropped`() {
        val g = graph(
            emptyList(),
            hrv = listOf(
                DaytimeStressPoint(at(15), -10.0),
                DaytimeStressPoint(at(9), 5.0),
                DaytimeStressPoint(Instant.parse("2026-11-11T01:00:00Z"), 1.0),
            ),
        )
        assertEquals(listOf(at(9), at(15)), g.hrvPoints.map { it.time })
    }
}
