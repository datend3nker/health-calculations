package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.SkiRunRecovery.Issue
import tech.mmarca.healthcalculations.insights.SkiRunRecovery.Quality
import tech.mmarca.healthcalculations.insights.SkiSegments.Segment
import tech.mmarca.healthcalculations.insights.SkiSegments.Type
import tech.mmarca.healthcalculations.model.HeartRateSample

class SkiRunRecoveryTest {

    private val t0 = 1_800_000_000_000L - 1_800_000_000_000L % 60_000L
    private fun min(m: Int) = t0 + m * 60_000L
    private fun segment(type: Type, from: Int, to: Int) = Segment(type, min(from), min(to), 0.0, null)
    private fun hr(offsetSeconds: Int, bpm: Long) = HeartRateSample(Instant.ofEpochMilli(t0).plusSeconds(offsetSeconds.toLong()), bpm, "watch")

    /** A heart rate line from (minute, bpm) corners, one sample every 5 s, linear in between. */
    private fun trace(vararg corners: Pair<Int, Int>): List<HeartRateSample> {
        val out = ArrayList<HeartRateSample>()
        for ((a, b) in corners.toList().zipWithNext()) {
            var s = a.first * 60
            while (s < b.first * 60) {
                val f = (s - a.first * 60).toDouble() / ((b.first - a.first) * 60)
                out += hr(s, Math.round(a.second + (b.second - a.second) * f))
                s += 5
            }
        }
        out += hr(corners.last().first * 60, corners.last().second.toLong())
        return out
    }

    /** A run from minute 10 to 14, a lift from 14 to 22. */
    private val oneRun = SkiSegments.Summary(listOf(segment(Type.RUN, 10, 14), segment(Type.LIFT, 14, 22)))

    @Test
    fun `a clean run followed by a lift gives the drop at one and two minutes`() {
        val samples = trace(10 to 150, 14 to 150, 15 to 120, 16 to 108, 22 to 90)
        val result = SkiRunRecovery.fromSegments(oneRun, samples).single()
        assertEquals(1, result.number)
        assertEquals(150L, result.peakBpm)
        assertEquals(30L, result.oneMinuteDropBpm)
        assertEquals(42L, result.twoMinuteDropBpm)
        assertEquals(Quality.USABLE, result.quality)
        assertTrue(result.isUsable)
        assertTrue(result.issues.isEmpty())
    }

    @Test
    fun `a run followed by walking and no lift has no recovery`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.RUN, 10, 14), segment(Type.OTHER, 14, 20), segment(Type.LIFT, 20, 28)))
        val samples = trace(10 to 150, 14 to 150, 20 to 130, 28 to 100)
        val result = SkiRunRecovery.fromSegments(summary, samples).single()
        assertEquals(Quality.UNUSABLE, result.quality)
        assertTrue(Issue.NO_LIFT_FOLLOWED in result.issues)
        assertNull(result.oneMinuteDropBpm)
        assertFalse(result.isUsable)
    }

    @Test
    fun `a run at the end of the day with no lift after it is named so`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.LIFT, 0, 8), segment(Type.RUN, 8, 12)))
        val result = SkiRunRecovery.fromSegments(summary, trace(8 to 140, 12 to 140, 14 to 100)).single()
        assertTrue(Issue.NO_LIFT_FOLLOWED in result.issues)
        assertEquals(Quality.UNUSABLE, result.quality)
    }

    @Test
    fun `a lift that starts a minute after the run still counts`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.RUN, 10, 14), segment(Type.OTHER, 14, 15), segment(Type.LIFT, 15, 23)))
        val result = SkiRunRecovery.fromSegments(summary, trace(10 to 150, 14 to 150, 16 to 110, 23 to 90)).single()
        assertEquals(Quality.USABLE, result.quality)
        assertEquals(150L - result.markAt(Duration.ofMinutes(1))!!.heartRateBpm!!, result.oneMinuteDropBpm)
    }

    @Test
    fun `missing heart rate gives no peak and no drop`() {
        val result = SkiRunRecovery.fromSegments(oneRun, emptyList()).single()
        assertNull(result.peakBpm)
        assertTrue(Issue.NO_HEART_RATE_SAMPLES in result.issues)
        assertEquals(Quality.UNUSABLE, result.quality)
    }

    @Test
    fun `heart rate that stops before the one minute mark is no recovery`() {
        val result = SkiRunRecovery.fromSegments(oneRun, trace(10 to 150, 14 to 150, 14 to 150)).single()
        assertEquals(150L, result.peakBpm)
        assertTrue(Issue.NO_HEART_RATE_SAMPLES in result.issues)
        assertEquals(Quality.UNUSABLE, result.quality)
    }

    @Test
    fun `a heart rate that rises on the lift is flagged`() {
        val result = SkiRunRecovery.fromSegments(oneRun, trace(10 to 130, 14 to 130, 15 to 140, 16 to 140, 22 to 120)).single()
        assertTrue(Issue.HEART_RATE_ROSE in result.issues)
        assertEquals(Quality.UNUSABLE, result.quality)
        assertEquals(-5L, result.oneMinuteDropBpm)
    }

    @Test
    fun `a lift too short to reach the one minute mark is flagged`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.RUN, 10, 14), segment(Type.LIFT, 14, 14).copy(endMillis = min(14) + 40_000L)))
        val result = SkiRunRecovery.fromSegments(summary, trace(10 to 150, 15 to 100)).single()
        assertTrue(Issue.LIFT_TOO_SHORT in result.issues)
        assertEquals(Quality.UNUSABLE, result.quality)
    }

    @Test
    fun `a lift that ends before two minutes keeps the one minute drop and no second mark`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.RUN, 10, 14), segment(Type.LIFT, 14, 14).copy(endMillis = min(14) + 90_000L)))
        val result = SkiRunRecovery.fromSegments(summary, trace(10 to 150, 14 to 150, 16 to 100)).single()
        assertTrue(result.oneMinuteDropBpm!! > 0)
        assertNull(result.twoMinuteDropBpm)
        assertEquals(Quality.USABLE, result.quality)
    }

    @Test
    fun `a single sample behind the peak makes the run approximate`() {
        val samples = trace(10 to 120, 13 to 120) + hr(14 * 60, 150) + trace(15 to 100, 22 to 90)
        val result = SkiRunRecovery.fromSegments(oneRun, samples).single()
        assertEquals(Quality.APPROXIMATE, result.quality)
        assertTrue(Issue.PEAK_FROM_SINGLE_SAMPLE in result.issues)
        assertTrue(result.isUsable)
    }

    @Test
    fun `an estimated maximum is carried as an issue and changes no number`() {
        val samples = trace(10 to 150, 14 to 150, 15 to 120, 16 to 108, 22 to 90)
        val plain = SkiRunRecovery.fromSegments(oneRun, samples).single()
        val estimated = SkiRunRecovery.fromSegments(oneRun, samples, maxHeartRateEstimated = true).single()
        assertTrue(Issue.ESTIMATED_MAX_HEART_RATE in estimated.issues)
        assertEquals(plain.oneMinuteDropBpm, estimated.oneMinuteDropBpm)
        assertEquals(plain.quality, estimated.quality)
    }

    @Test
    fun `two runs back to back are numbered and each read from its own lift`() {
        val summary = SkiSegments.Summary(
            listOf(
                segment(Type.RUN, 0, 4), segment(Type.LIFT, 4, 12),
                segment(Type.RUN, 12, 16), segment(Type.LIFT, 16, 24),
            ),
        )
        val samples = trace(0 to 140, 4 to 150, 5 to 120, 6 to 110, 12 to 100, 16 to 140, 17 to 125, 18 to 118, 24 to 95)
        val result = SkiRunRecovery.fromSegments(summary, samples)
        assertEquals(listOf(1, 2), result.map { it.number })
        assertEquals(30L, result[0].oneMinuteDropBpm)
        assertEquals(15L, result[1].oneMinuteDropBpm)
        assertTrue(result.all { it.quality == Quality.USABLE })
    }

    @Test
    fun `a day without runs has no recovery`() {
        assertTrue(SkiRunRecovery.fromSegments(SkiSegments.Summary(listOf(segment(Type.LIFT, 0, 8))), trace(0 to 100, 8 to 100)).isEmpty())
    }

    @Test
    fun `a peak just after the run's end counts, and the marks run from it`() {
        // The heart rate keeps climbing for 20 s after the run's end, then falls on the lift.
        val samples = trace(10 to 120, 14 to 120) +
            listOf(hr(14 * 60 + 10, 130), hr(14 * 60 + 20, 140), hr(14 * 60 + 30, 135)) +
            trace(15 to 120, 16 to 100, 22 to 90).filter { it.time.epochSecond - t0 / 1000 > 14 * 60 + 40 }
        val result = SkiRunRecovery.fromSegments(oneRun, samples).single()
        assertEquals(140L, result.peakBpm)
        assertEquals(Instant.ofEpochMilli(t0).plusSeconds(14 * 60 + 20).toEpochMilli(), result.peakAtMillis)
        // One minute after the peak (15:20) the trace is at 113.
        assertEquals(result.peakBpm!! - result.markAt(Duration.ofMinutes(1))!!.heartRateBpm!!, result.oneMinuteDropBpm)
        assertTrue(result.oneMinuteDropBpm!! > 0)
        assertEquals(Quality.USABLE, result.quality)
    }

    // The reason a run has no drop.

    @Test
    fun `a run with a drop has no reason`() {
        val result = SkiRunRecovery.fromSegments(oneRun, trace(10 to 150, 14 to 150, 15 to 120, 16 to 108, 22 to 90)).single()
        assertNull(result.unavailable)
    }

    @Test
    fun `no heart rate at the run's end is named`() {
        assertEquals(SkiRunRecovery.Unavailable.NO_HEART_RATE_AT_RUN_END, SkiRunRecovery.fromSegments(oneRun, emptyList()).single().unavailable)
    }

    @Test
    fun `a run with no lift after it is named`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.LIFT, 0, 8), segment(Type.RUN, 8, 12)))
        val result = SkiRunRecovery.fromSegments(summary, trace(8 to 140, 12 to 140, 14 to 100)).single()
        assertEquals(SkiRunRecovery.Unavailable.NO_LIFT_FOLLOWED, result.unavailable)
    }

    @Test
    fun `a lift too short is named`() {
        val summary = SkiSegments.Summary(listOf(segment(Type.RUN, 10, 14), segment(Type.LIFT, 14, 14).copy(endMillis = min(14) + 40_000L)))
        val result = SkiRunRecovery.fromSegments(summary, trace(10 to 150, 15 to 100)).single()
        assertEquals(SkiRunRecovery.Unavailable.LIFT_TOO_SHORT, result.unavailable)
    }

    @Test
    fun `a heart rate that rises on the lift is named`() {
        val result = SkiRunRecovery.fromSegments(oneRun, trace(10 to 130, 14 to 130, 15 to 140, 16 to 140, 22 to 120)).single()
        assertEquals(SkiRunRecovery.Unavailable.HEART_RATE_ROSE, result.unavailable)
    }

    @Test
    fun `a lift with no sample at the one minute mark is named`() {
        // Samples up to the run's end and again two minutes into the lift: nothing within tolerance of one minute.
        val samples = trace(10 to 150, 14 to 150) + listOf(hr(16 * 60 + 40, 100), hr(17 * 60, 98))
        val result = SkiRunRecovery.fromSegments(oneRun, samples).single()
        assertEquals(SkiRunRecovery.Unavailable.NO_HEART_RATE_AT_ONE_MINUTE, result.unavailable)
    }
}
