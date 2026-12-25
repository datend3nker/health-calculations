package tech.mmarca.healthcalculations.insights

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.ExerciseData
import tech.mmarca.healthcalculations.model.ExerciseLapData
import tech.mmarca.healthcalculations.model.ExerciseRouteData
import tech.mmarca.healthcalculations.model.ExerciseRoutePoint
import tech.mmarca.healthcalculations.model.ExerciseRouteStatus
import tech.mmarca.healthcalculations.model.ExerciseSegment
import tech.mmarca.healthcalculations.model.ExerciseSegmentData
import tech.mmarca.healthcalculations.model.ExerciseSessionRecord
import tech.mmarca.healthcalculations.model.SpeedSample
import tech.mmarca.healthcalculations.model.withRouteBackfilledMetrics
import tech.mmarca.healthcalculations.model.withRouteDistance
import tech.mmarca.healthcalculations.model.withSampleBackfilledMetrics

class PausedWorkoutTest {
    private fun at(seconds: Long) = Instant.EPOCH.plusSeconds(seconds)

    private fun point(seconds: Long, longitude: Double, altitude: Double) =
        ExerciseRoutePoint(at(seconds), 0.0, longitude, altitude, null, null)

    private val route = listOf(
        point(0, 0.0, 10.0), point(60, 0.001, 10.0),
        point(90, 1.0, 500.0), // Drift during the pause.
        point(120, 0.1, 200.0), point(150, 0.101, 200.0),
    )

    private val run = ExerciseData(
        id = "run", title = null, exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
        startTime = at(0), endTime = at(150), durationMs = 150_000, source = "sample",
        segments = listOf(ExerciseSegmentData(at(60), at(120), ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE, 0)),
        route = ExerciseRouteData(ExerciseRouteStatus.DATA, route.reversed()),
    )

    @Test fun `the distance and climb exclude both the pause and the jump on resume`() {
        val filled = run.withRouteBackfilledMetrics()
        assertEquals(222.39, filled.totalDistanceMeters!!, 0.1)
        assertEquals(null, filled.elevationGainedMeters)
        assertEquals(222.39, run.copy(totalDistanceMeters = 900.0).withRouteDistance().totalDistanceMeters!!, 0.1)
        assertEquals(900.0, run.copy(totalDistanceMeters = 900.0).withRouteBackfilledMetrics().totalDistanceMeters!!, 0.0)

        val splits = buildActivitySplits(run, run.route.points, emptyList(), emptyList(), 150.0)
        assertEquals(SplitSource.ROUTE, splits.source)
        assertEquals(2, splits.splits.size)
        assertEquals(222.39, splits.splits.sumOf { it.distanceMeters }, 0.1)
        assertEquals(90_000L, splits.splits.sumOf { it.elapsedMs })
        assertTrue(splits.splits.first().endTime > at(120))
        assertEquals(0.0, splits.splits.first().elevationGainMeters!!, 0.0)
        assertTrue(splits.splits.first().elapsedMs > 60_000)
    }

    @Test fun `device laps keep priority without a fabricated rise between legs`() {
        val laps = listOf(ExerciseLapData(at(0), at(150), null))
        val source = run.copy(laps = laps)
        val measured = buildActivitySplits(source, route, emptyList(), emptyList(), 100.0)
        assertEquals(SplitSource.DEVICE_LAPS, measured.source)
        assertEquals(222.39, measured.splits.single().distanceMeters, 0.1)
        assertEquals(0.0, measured.splits.single().elevationGainMeters!!, 0.0)
        val recorded = buildActivitySplits(
            run.copy(laps = listOf(laps.single().copy(lengthMeters = 250.0))), route, emptyList(), emptyList(), 100.0,
        )
        assertEquals(250.0, recorded.splits.single().distanceMeters, 0.0)
    }

    @Test fun `speed samples keep their measured pace on each side of a pause`() {
        val samples = listOf(
            SpeedSample(at(0), 2.0, "sample"), SpeedSample(at(60), 2.0, "sample"),
            SpeedSample(at(90), 50.0, "sample"),
            SpeedSample(at(120), 4.0, "sample"), SpeedSample(at(150), 4.0, "sample"),
        )
        val filled = run.withSampleBackfilledMetrics(emptyList(), samples.reversed(), emptyList())
        assertEquals(240.0, filled.totalDistanceMeters!!, 0.0)
        assertEquals(3.0, filled.averageSpeedMetersPerSecond!!, 0.0)
        val result = buildActivitySplits(run, emptyList(), samples, emptyList(), 120.0)
        assertEquals(SplitSource.SPEED_SAMPLES, result.source)
        assertEquals(listOf(60_000L, 30_000L), result.splits.map { it.elapsedMs })
    }
}
