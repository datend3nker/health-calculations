package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tech.mmarca.healthcalculations.insights.HeartRateRecoveryUnavailable.EASED_OFF_BEFORE_STOP
import tech.mmarca.healthcalculations.insights.HeartRateRecoveryUnavailable.EFFORT_TOO_LOW
import tech.mmarca.healthcalculations.insights.HeartRateRecoveryUnavailable.NO_HEART_RATE_AFTER_STOP
import tech.mmarca.healthcalculations.insights.HeartRateRecoveryUnavailable.NO_HEART_RATE_AT_STOP
import tech.mmarca.healthcalculations.insights.HeartRateRecoveryUnavailable.NO_STOP_DETECTED
import tech.mmarca.healthcalculations.insights.HeartRateRecoveryUnavailable.STILL_MOVING
import tech.mmarca.healthcalculations.model.ExerciseData
import tech.mmarca.healthcalculations.model.ExerciseSegment
import tech.mmarca.healthcalculations.model.ExerciseSegmentData
import tech.mmarca.healthcalculations.model.HeartRateSample

class HeartRateRecoveryUnavailableTest {

    private val stop: Instant = Instant.parse("2026-07-14T18:30:00Z")
    private fun at(seconds: Int): Instant = stop.plusSeconds(seconds.toLong())
    private fun hr(seconds: Int, bpm: Long) = HeartRateSample(at(seconds), bpm, "strap")

    private fun session(withRest: Boolean): ExerciseData {
        val rest = ExerciseSegmentData(
            startTime = at(-300),
            endTime = at(0),
            segmentType = ExerciseSegment.EXERCISE_SEGMENT_TYPE_REST,
            repetitions = 0,
        )
        return ExerciseData(
            id = "w1",
            title = "Test",
            exerciseType = 0,
            startTime = stop.minus(Duration.ofMinutes(40)),
            endTime = stop,
            durationMs = Duration.ofMinutes(40).toMillis(),
            source = "test",
            segments = if (withRest) listOf(rest) else emptyList(),
        )
    }

    private fun reading(samples: List<HeartRateSample>, observedMax: Int? = 190): HeartRateRecoveryReading =
        calculateHeartRateRecovery(
            recoveryStart = stop,
            samples = samples,
            restingHeartRateBpm = 55,
            ageYears = 40,
            observedMaxHeartRateBpm = observedMax,
            explicitMaxHeartRateBpm = null,
        )

    private fun good(): List<HeartRateSample> = (-60..300 step 5).map { t ->
        hr(t, if (t <= 0) 182L else (182L - t * 7 / 10).coerceAtLeast(110L))
    }

    @Test
    fun `a session end taken as the stop is a stop for the diagnostic too`() {
        assertEquals(NO_STOP_DETECTED, heartRateRecoveryUnavailableFor(session(withRest = false), null))
        assertEquals(NO_HEART_RATE_AT_STOP, heartRateRecoveryUnavailableFor(session(withRest = false), null, endsAtStop = true))
        assertNull(heartRateRecoveryUnavailableFor(session(withRest = false), reading(good()), endsAtStop = true))
    }

    @Test
    fun `a workout with no rest segment has no stop, whatever the heart rate says`() {
        assertEquals(NO_STOP_DETECTED, heartRateRecoveryUnavailableFor(session(withRest = false), reading(good())))
        assertEquals(NO_STOP_DETECTED, heartRateRecoveryUnavailableFor(session(withRest = false), null))
    }

    @Test
    fun `a comparable reading has no reason`() {
        val r = reading(good())
        assertNull(heartRateRecoveryUnavailableFor(session(withRest = true), r))
    }

    @Test
    fun `no heart rate at the stop`() {
        assertEquals(NO_HEART_RATE_AT_STOP, heartRateRecoveryUnavailableFor(session(true), reading(emptyList())))
        assertEquals(NO_HEART_RATE_AT_STOP, heartRateRecoveryUnavailableFor(session(true), null))
    }

    @Test
    fun `no heart rate after the stop`() {
        val r = reading((-60..0 step 5).map { t -> hr(t, 182) })
        assertEquals(NO_HEART_RATE_AFTER_STOP, heartRateRecoveryUnavailableFor(session(true), r))
    }

    @Test
    fun `a heart rate already falling before the stop`() {
        // 180 bpm until 45 s before the stop, eased down to 160 by the stop, then a normal fall.
        val samples = buildList {
            for (t in -60..0) add(hr(t, if (t <= -45) 180L else (180 - (t + 45) * 20L / 45)))
            for (t in 1..300) add(hr(t, (160L - t / 6).coerceAtLeast(110L)))
        }
        assertEquals(EASED_OFF_BEFORE_STOP, heartRateRecoveryUnavailableFor(session(true), reading(samples)))
    }

    @Test
    fun `a heart rate that does not fall after the stop`() {
        val samples = buildList {
            for (t in -180..0 step 60) add(hr(t, 113))
            add(hr(60, 115))
            add(hr(120, 117))
            add(hr(300, 94))
        }
        assertEquals(STILL_MOVING, heartRateRecoveryUnavailableFor(session(true), reading(samples, observedMax = 130)))
    }

    @Test
    fun `an easy effort is too light and the band is the one the calculation used`() {
        val easy = (-60..300 step 5).map { t -> hr(t, if (t <= 0) 152L else (152L - t / 6).coerceIn(110L, 152L)) }
        assertEquals(EFFORT_TOO_LOW, heartRateRecoveryUnavailableFor(session(true), reading(easy)))
        assertEquals(22, heartRateRecoveryEffortBandBpm(maxHeartRateEstimated = true))
        assertEquals(10, heartRateRecoveryEffortBandBpm(maxHeartRateEstimated = false))
    }
}
