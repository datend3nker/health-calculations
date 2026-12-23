package tech.mmarca.healthcalculations.insights

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShadowPacingTest {
    /** 1 km at 5:00 a kilometre. */
    private val flat = ShadowReference(1000, 300, listOf(0, 500, 1000), listOf(0, 150, 300))

    @Test
    fun `the same pace as the reference is neither ahead nor behind`() {
        val status = shadowStatus(flat, 500.0, 150, speedMetresPerSecond = 1000.0 / 300)

        assertEquals(0, status.leadSeconds)
        assertEquals(0, status.leadMeters)
        assertEquals(0, status.paceDeltaSecPerKm)
        assertEquals(500, status.remainingMeters)
    }

    @Test
    fun `behind is negative in seconds and metres and positive in pace`() {
        val status = shadowStatus(flat, 500.0, 180, speedMetresPerSecond = 2.5)

        assertEquals(-30, status.leadSeconds)
        assertEquals(-100, status.leadMeters)
        assertEquals(100, status.paceDeltaSecPerKm)
    }

    @Test
    fun `the target makes the shadow faster by percent and by seconds`() {
        assertEquals(270, flat.copy(targetImprovementPercent = 10).targetSeconds)
        assertEquals(280, flat.copy(targetImprovementSeconds = 20).targetSeconds)
        assertEquals(-10, shadowStatus(flat.copy(targetImprovementSeconds = 20), 500.0, 150).leadSeconds)
    }

    @Test
    fun `optional columns give their deltas only where both sides have one`() {
        val reference = flat.copy(pointHeartRateBpm = listOf(100, 150, 160), pointPowerWatts = listOf(200, 220, 240))

        val status = shadowStatus(reference, 500.0, 150, heartRateBpm = 155, powerWatts = 210.0)

        assertEquals(5, status.heartRateDeltaBpm)
        assertEquals(-10, status.powerDeltaWatts)
        assertNull(shadowStatus(flat, 500.0, 150, heartRateBpm = 155).heartRateDeltaBpm)
    }

    @Test
    fun `the end of the distance finishes`() {
        assertTrue(shadowStatus(flat, 995.0, 290).finished)
    }

    /** North along a meridian and back: 0.009 degrees is about 1 km. */
    private val outAndBack = ShadowReference(
        2000, 600, listOf(0, 2000), listOf(0, 600),
        routeLatMicro = listOf(50_000_000, 50_009_000, 50_000_000),
        routeLonMicro = listOf(8_000_000, 8_000_000, 8_000_000),
    )

    @Test
    fun `the way back of an out and back is not taken for the way out`() {
        val matcher = ShadowRouteMatcher(outAndBack)

        var progress = 0.0
        for (step in 1..10) progress = matcher.onFix(50.0 + step * 0.0009, 8.0, step * 100.0)
        assertEquals(1000.0, progress, 15.0)
        // The same places on the way back are further along.
        for (step in 1..8) progress = matcher.onFix(50.009 - step * 0.0009, 8.0, 1000.0 + step * 100.0)
        assertEquals(1800.0, progress, 25.0)
    }

    @Test
    fun `off the route the own distance carries on`() {
        val matcher = ShadowRouteMatcher(outAndBack)

        assertEquals(300.0, matcher.onFix(50.0027, 8.01, 300.0), 0.1)
        assertEquals(false, matcher.onRoute)
    }

    @Test
    fun `a reference is built without the pause and scaled to the recorded distance`() {
        // A fix every 10 s, 0.0003 degrees (33 m) apart, with a minute's pause in the middle.
        val route = (0..20).map { i ->
            val pause = if (i > 10) 60_000L else 0L
            ShadowTrackPoint(i * 10_000L + pause, 50.0 + i * 0.0003, 8.0, 100.0)
        }
        val reference = buildShadowReference(
            route,
            pauses = listOf(100_001L..160_000L),
            heartRate = route.map { it.epochMillis to 140 },
            distanceMeters = 700.0,
            runningWeightKg = 70.0,
        )!!

        assertEquals(700, reference.distanceMeters)
        assertTrue(reference.durationSeconds in 189..200)
        assertEquals(reference.pointDistanceMeters.size, reference.pointHeartRateBpm.size)
        assertEquals(reference.pointDistanceMeters.size, reference.pointPowerWatts.size)
        assertTrue(reference.isUsable)
    }

    @Test
    fun `a route too short gives no reference`() {
        assertNull(buildShadowReference(listOf(ShadowTrackPoint(0, 50.0, 8.0))))
        assertNull(buildShadowReference(emptyList()))
    }
}
