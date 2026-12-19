package tech.mmarca.healthcalculations.insights

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.insights.SkiSegments.AltitudeSample
import tech.mmarca.healthcalculations.insights.SkiSegments.Minute
import tech.mmarca.healthcalculations.insights.SkiSegments.Type

class SkiSegmentsTest {

    private val t0 = 1_800_000_000_000L - 1_800_000_000_000L % 60_000L

    /** A height line from phases of (minutes, metres per minute), a sample every 10 s, plus a wobble of [noise] metres. */
    private fun line(phases: List<Pair<Int, Double>>, noise: Double = 0.0): List<AltitudeSample> {
        val out = ArrayList<AltitudeSample>()
        var height = 2000.0
        var n = 0
        for ((minutes, rate) in phases) {
            repeat(minutes * 6) {
                height += rate / 6
                val wobble = noise * kotlin.math.sin(n * 2.3) * kotlin.math.cos(n * 0.7)
                out += AltitudeSample(t0 + n * 10_000L, height + wobble)
                n++
            }
        }
        return out
    }

    private fun summary(phases: List<Pair<Int, Double>>, noise: Double = 0.0): SkiSegments.Summary {
        val minutes = phases.sumOf { it.first }
        return SkiSegments.fromAltitude(line(phases, noise), t0, t0 + minutes * 60_000L)
    }

    @Test
    fun `a lift and the run after it are found from the height line`() {
        val result = summary(listOf(2 to 0.0, 8 to 60.0, 1 to 0.0, 6 to -80.0))

        assertEquals(1, result.liftCount)
        assertEquals(1, result.runCount)
        // The minutes are medians, so a lift loses up to a minute of its climb at its ends.
        assertEquals(480.0, result.liftClimbMetres, 70.0)
        assertEquals(480.0, result.runDropMetres!!, 90.0)
        assertEquals(8.0, result.liftMillis / 60_000.0, 1.0)
    }

    @Test
    fun `a stop at the top is neither lift nor run`() {
        val result = summary(listOf(2 to 0.0, 8 to 50.0, 4 to 0.0, 5 to -70.0))

        assertEquals(listOf(Type.OTHER, Type.LIFT, Type.OTHER, Type.RUN), result.segments.map { it.type })
    }

    @Test
    fun `three laps count three lifts and three runs`() {
        val lap = listOf(6 to 70.0, 1 to 0.0, 5 to -85.0, 2 to 0.0)
        val result = summary(lap + lap + lap)

        assertEquals(3, result.liftCount)
        assertEquals(3, result.runCount)
    }

    @Test
    fun `a flat traverse is no lift and no run`() {
        val result = summary(listOf(20 to 0.0))

        assertEquals(0, result.liftCount)
        assertEquals(0, result.runCount)
        assertEquals(listOf(Type.OTHER), result.segments.map { it.type })
    }

    @Test
    fun `a barometer's noise makes no lift and no run`() {
        val result = summary(listOf(40 to 0.0), noise = 0.9)

        assertEquals(listOf(Type.OTHER), result.segments.map { it.type })
    }

    @Test
    fun `noise on a real lift and run leaves them found`() {
        val result = summary(listOf(7 to 55.0, 1 to 0.0, 6 to -70.0), noise = 0.9)

        assertEquals(1, result.liftCount)
        assertEquals(1, result.runCount)
    }

    @Test
    fun `a short rise is no lift`() {
        // 15 m a minute for two minutes: 30 m is the least a lift gains, and this is under it with the noise.
        val ramp = summary(listOf(5 to 0.0, 1 to 18.0, 5 to -4.0))
        // 1 minute of a fast rise only.
        val bump = summary(listOf(5 to 0.0, 1 to 25.0, 5 to -4.0))

        assertEquals(0, ramp.liftCount)
        assertEquals(0, bump.liftCount)
    }

    @Test
    fun `a slow climb is no lift`() {
        // 3 m a minute for half an hour: a long slope walked, 90 m gained.
        assertEquals(0, summary(listOf(30 to 3.0)).liftCount)
    }

    @Test
    fun `a descent under the least is no run`() {
        val result = summary(listOf(8 to 50.0, 3 to -6.0))

        assertEquals(1, result.liftCount)
        assertEquals(0, result.runCount)
    }

    private fun climbs(vararg minutes: Pair<Int, Double>, steps: Int? = null) =
        minutes.map { (index, metres) -> Minute(t0 + index * 60_000L, metres, steps = steps) }

    @Test
    fun `climb minutes alone find lifts and count a run after each`() {
        val lift1 = climbs(1 to 37.0, 2 to 79.0, 3 to 100.0, 4 to 88.0, 5 to 60.0)
        val lift2 = climbs(14 to 45.0, 15 to 90.0, 16 to 100.0, 17 to 50.0)
        val result = SkiSegments.fromMinutes(lift1 + lift2, t0, t0 + 25 * 60_000L)

        assertEquals(2, result.liftCount)
        assertEquals(2, result.runCount)
        assertNull(result.runDropMetres)
        assertEquals(listOf(Type.OTHER, Type.LIFT, Type.RUN, Type.LIFT, Type.RUN), result.segments.map { it.type })
        assertEquals(t0 + 1 * 60_000L, result.segments[1].startMillis)
        assertEquals(t0 + 6 * 60_000L, result.segments[1].endMillis)
    }

    @Test
    fun `one missed minute does not split a lift, two do`() {
        val oneMissed = climbs(1 to 50.0, 2 to 60.0, 4 to 60.0, 5 to 50.0)
        val twoMissed = climbs(1 to 50.0, 2 to 60.0, 5 to 60.0, 6 to 50.0)

        assertEquals(1, SkiSegments.fromMinutes(oneMissed, t0, t0 + 10 * 60_000L).liftCount)
        assertEquals(2, SkiSegments.fromMinutes(twoMissed, t0, t0 + 10 * 60_000L).liftCount)
    }

    @Test
    fun `a climb on foot with a step for each stride is no lift`() {
        val walk = climbs(1 to 14.0, 2 to 15.0, 3 to 15.0, 4 to 14.0, steps = 95)

        assertEquals(0, SkiSegments.fromMinutes(walk, t0, t0 + 8 * 60_000L).liftCount)
    }

    @Test
    fun `a long rest after a lift is no run`() {
        val lift = climbs(1 to 60.0, 2 to 80.0, 3 to 70.0)
        val result = SkiSegments.fromMinutes(lift, t0, t0 + 60 * 60_000L)

        assertEquals(1, result.liftCount)
        assertEquals(0, result.runCount)
    }

    @Test
    fun `a minute outside the session is ignored and an empty session has no segments`() {
        val minutes = climbs(-5 to 90.0, -4 to 90.0, -3 to 90.0, 40 to 90.0, 41 to 90.0)

        assertEquals(0, SkiSegments.fromMinutes(minutes, t0, t0 + 10 * 60_000L).liftCount)
        assertTrue(SkiSegments.fromMinutes(minutes, t0, t0).segments.isEmpty())
        assertTrue(SkiSegments.fromAltitude(emptyList(), t0, t0 + 60_000L).segments.all { it.type == Type.OTHER })
    }

    @Test
    fun `a descent before the first lift is no run`() {
        val result = summary(listOf(6 to -70.0, 8 to 50.0))

        assertEquals(0, result.runCount)
        assertEquals(1, result.liftCount)
    }

    @Test
    fun `a run is judged on the drop of its own minutes`() {
        // After a lift: 4, 4, 20 and 4 m of drop total 32 m, but only 20 m of it is a descent's minute.
        val lift = climbs(1 to 60.0, 2 to 80.0, 3 to 70.0)
        val drops = listOf(10 to 4.0, 11 to 4.0, 12 to 20.0, 13 to 4.0).map { (i, d) -> Minute(t0 + i * 60_000L, 0.0, d) }
        val result = SkiSegments.fromMinutes(lift + drops, t0, t0 + 20 * 60_000L)

        assertEquals(0, result.runCount)
    }

    @Test
    fun `readings with a hole between them give neither climb nor drop`() {
        val samples = listOf(
            AltitudeSample(t0, 2000.0), AltitudeSample(t0 + 60_000L, 2016.0), AltitudeSample(t0 + 3 * 60_000L, 2032.0),
            AltitudeSample(t0 + 4 * 60_000L, 2048.0),
        )
        val result = SkiSegments.fromAltitude(samples, t0, t0 + 6 * 60_000L)

        assertEquals(0, result.liftCount)
        assertTrue(result.segments.all { it.dropMetres == null || it.type == Type.OTHER })
        assertNull(SkiSegments.fromAltitude(listOf(AltitudeSample(t0, 2000.0), AltitudeSample(t0 + 3 * 60_000L, 2010.0)), t0, t0 + 5 * 60_000L).segments.single().dropMetres)
    }

    @Test
    fun `a minute with an even number of readings takes the middle of the two in the middle`() {
        // Minutes of 0 0 | 0 0 12 12 | 12 12 24 24 | 24 24 36 36 m read 0, 6, 18 and 30 m: climbs of 6, 12 and 12 m, no lift.
        val minutes = listOf(
            listOf(0.0, 0.0), listOf(0.0, 0.0, 12.0, 12.0), listOf(12.0, 12.0, 24.0, 24.0), listOf(24.0, 24.0, 36.0, 36.0),
        )
        val samples = minutes.flatMapIndexed { m, heights ->
            heights.mapIndexed { i, h -> AltitudeSample(t0 + m * 60_000L + i * 10_000L, 2000.0 + h) }
        }

        assertEquals(0, SkiSegments.fromAltitude(samples, t0, t0 + 5 * 60_000L).liftCount)
    }

    @Test
    fun `drops known in one stretch do not turn another stretch's unknown drops into zero`() {
        val lift = climbs(1 to 60.0, 2 to 80.0, 3 to 70.0)
        val result = SkiSegments.fromMinutes(lift + listOf(Minute(t0 + 4 * 60_000L, 0.0, 0.0)) , t0, t0 + 30 * 60_000L)

        // The stretch after the lift has one measured minute, so its drop is a measured small one: not a run.
        assertEquals(0, result.runCount)
    }
}
