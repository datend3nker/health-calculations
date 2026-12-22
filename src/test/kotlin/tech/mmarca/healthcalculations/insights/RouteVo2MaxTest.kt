package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.ExerciseRoutePoint
import tech.mmarca.healthcalculations.model.ExerciseSessionRecord
import tech.mmarca.healthcalculations.model.HeartRateSample

class RouteVo2MaxTest {
    private val start = Instant.parse("2026-11-15T08:00:00Z")
    private val whole = listOf(CardioLoadTimeWindow(start, start.plusSeconds(60 * 60)))

    /** Northwards along a meridian, one fix a minute, so each minute is exactly [metresPerMinute]. */
    private fun route(minutes: Int, metresPerMinute: Double): List<ExerciseRoutePoint> {
        val degreesPerMetre = 180.0 / (Math.PI * 6_371_000.0)
        return (0..minutes).map { minute ->
            ExerciseRoutePoint(start.plusSeconds(minute * 60L), minute * metresPerMinute * degreesPerMetre, 11.0, null, null, null)
        }
    }

    /** One fix a second at [metresPerMinute] northwards, swaying [swayMetres] east and back every second. */
    private fun jitteryRoute(minutes: Int, metresPerMinute: Double, swayMetres: Double): List<ExerciseRoutePoint> {
        val degreesPerMetre = 180.0 / (Math.PI * 6_371_000.0)
        return (0..minutes * 60).map { second ->
            val east = if (second % 2 == 0) 0.0 else swayMetres
            ExerciseRoutePoint(
                start.plusSeconds(second.toLong()),
                second * metresPerMinute / 60.0 * degreesPerMetre,
                11.0 + east * degreesPerMetre,
                null,
                null,
                null,
            )
        }
    }

    private fun steady(minutes: Int, bpm: Long) =
        (0..minutes * 60).map { second -> HeartRateSample(start.plusSeconds(second.toLong()), bpm, "test") }

    @Test
    fun `a steady run divides the ACSM running cost by the reserve`() {
        // 200 m/min, reserve (134 - 50) / (190 - 50) = 0.6: 0.2 x 200 / 0.6 + 3.5.
        val vo2 = estimateRouteVo2Max(
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, route(6, 200.0), steady(6, 134), whole, 50, 190,
        )
        assertEquals(70.1667, vo2!!, 1e-4)
    }

    @Test
    fun `a walk at walking pace takes the walking cost`() {
        // 80 m/min, reserve (119 - 50) / 140: 0.1 x 80 / reserve + 3.5.
        val vo2 = estimateRouteVo2Max(
            ExerciseSessionRecord.EXERCISE_TYPE_WALKING, route(6, 80.0), steady(6, 119), whole, 50, 190,
        )
        assertEquals(19.7319, vo2!!, 1e-4)
    }

    @Test
    fun `a walk faster than walking pace takes the running cost only above running pace`() {
        val walk = ExerciseSessionRecord.EXERCISE_TYPE_WALKING
        // 120 m/min: between the ACSM's walking and running pace, no equation.
        assertNull(estimateRouteVo2Max(walk, route(6, 120.0), steady(6, 134), whole, 50, 190))
        assertEquals(70.1667, estimateRouteVo2Max(walk, route(6, 200.0), steady(6, 134), whole, 50, 190)!!, 1e-4)
        // A run below running pace has none either.
        assertNull(estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, route(6, 120.0), steady(6, 134), whole, 50, 190))
    }

    @Test
    fun `another sport, too few minutes or minutes outside the reserve give none`() {
        assertNull(estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_BIKING, route(6, 200.0), steady(6, 134), whole, 50, 190))
        assertNull(estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_HIKING, route(6, 80.0), steady(6, 119), whole, 50, 190))
        assertNull(estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, route(4, 200.0), steady(4, 134), whole, 50, 190))
        // 60 bpm is 7 % of the reserve: below 40 %, every minute is left out.
        assertNull(estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, route(6, 200.0), steady(6, 60), whole, 50, 190))
    }

    @Test
    fun `a minute that reaches into a pause does not count`() {
        // Active 0-90 s and 210-420 s: only minutes 0-1, 4-5, 5-6 and 6-7 lie inside, four of eight.
        val windows = listOf(
            CardioLoadTimeWindow(start, start.plusSeconds(90)),
            CardioLoadTimeWindow(start.plusSeconds(210), start.plusSeconds(420)),
        )
        assertNull(estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, route(8, 200.0), steady(8, 134), windows, 50, 190))
        assertEquals(
            70.1667,
            estimateRouteVo2Max(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, route(8, 200.0), steady(8, 134), whole, 50, 190)!!,
            1e-4,
        )
    }

    @Test
    fun `dense fixes that sway do not make the run faster`() {
        // 5 m of sway every second would add about 600 m a minute; fixes 10 s apart leave it out.
        val vo2 = estimateRouteVo2Max(
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, jitteryRoute(6, 200.0, 5.0), steady(6, 134), whole, 50, 190,
        )
        assertEquals(70.1667, vo2!!, 1e-4)
    }

    @Test
    fun `a gap in the route is not a minute`() {
        // Fixes each minute, then one ten minutes later: the gap's stretch is left out, five minutes remain.
        val points = route(5, 200.0) + route(15, 200.0).last()
        val run = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        assertEquals(70.1667, estimateRouteVo2Max(run, points, steady(15, 134), whole, 50, 190)!!, 1e-4)
        assertNull(estimateRouteVo2Max(run, route(4, 200.0) + route(15, 200.0).last(), steady(15, 134), whole, 50, 190))
    }

    /** [route] with an altitude that rises [riseMetresPerMinute] a minute (negative: falls), [noise] metres alternating on each fix. */
    private fun sloped(minutes: Int, metresPerMinute: Double, riseMetresPerMinute: Double, noise: Double = 0.0) =
        route(minutes, metresPerMinute).mapIndexed { index, point ->
            point.copy(altitudeMeters = 400.0 + index * riseMetresPerMinute + if (index % 2 == 0) noise else -noise)
        }

    @Test
    fun `the same heart rate and speed downhill does not give a higher VO2max than uphill`() {
        val run = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        val level = estimateRouteVo2Max(run, route(6, 200.0), steady(6, 134), whole, 50, 190)!!
        val up = estimateRouteVo2Max(run, sloped(6, 200.0, 10.0), steady(6, 134), whole, 50, 190)!!
        val down = estimateRouteVo2Max(run, sloped(6, 200.0, -10.0), steady(6, 134), whole, 50, 190)!!
        // 5 % up costs more than the level, 5 % down costs less: at one effort the uphill runner is the fitter.
        assertTrue(up > level)
        assertTrue(down < level)
    }

    @Test
    fun `a downhill run's faster speed at one effort is not a higher VO2max than the uphill's slower`() {
        val run = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        // The same athlete at the same effort: faster downhill, slower uphill, the cost per metre differing as Minetti's does.
        val up = estimateRouteVo2Max(run, sloped(6, 150.0, 7.5), steady(6, 134), whole, 50, 190)!!
        val down = estimateRouteVo2Max(run, sloped(6, 260.0, -13.0), steady(6, 134), whole, 50, 190)!!
        assertEquals(up, down, 0.1 * up)
    }

    @Test
    fun `altitude noise and a missing altitude leave the level estimate`() {
        val run = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        val level = estimateRouteVo2Max(run, route(6, 200.0), steady(6, 134), whole, 50, 190)!!
        assertEquals(level, estimateRouteVo2Max(run, sloped(6, 200.0, 0.0, noise = 3.0), steady(6, 134), whole, 50, 190)!!, 0.05 * level)
        // A cliff of altitude is bounded: the grade never passes the bound.
        val cliff = estimateRouteVo2Max(run, sloped(6, 200.0, 1000.0), steady(6, 134), whole, 50, 190)!!
        val bounded = estimateRouteVo2Max(run, sloped(6, 200.0, 60.0), steady(6, 134), whole, 50, 190)!!
        assertEquals(bounded, cliff, 1e-6)
    }

    @Test
    fun `grade cost is Minetti's polynomial relative to the level`() {
        assertEquals(1.0, GradeCost.relativeToLevel(0.0, true), 1e-12)
        assertEquals(5.97 / 3.6, GradeCost.relativeToLevel(0.10, true), 0.01)
        assertEquals(2.15 / 3.6, GradeCost.relativeToLevel(-0.10, true), 0.01)
        assertEquals(GradeCost.relativeToLevel(0.30, false), GradeCost.relativeToLevel(0.9, false), 1e-12)
    }

    @Test
    fun `a non-finite altitude is a missing altitude, not a NaN estimate`() {
        val run = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        val level = estimateRouteVo2Max(run, route(6, 200.0), steady(6, 134), whole, 50, 190)!!
        val broken = route(6, 200.0).map { it.copy(altitudeMeters = Double.NaN) }
        assertEquals(level, estimateRouteVo2Max(run, broken, steady(6, 134), whole, 50, 190)!!, 1e-9)
    }
}
