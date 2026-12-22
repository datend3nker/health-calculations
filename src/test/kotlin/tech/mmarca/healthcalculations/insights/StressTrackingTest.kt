package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.mmarca.healthcalculations.model.DaySignal
import tech.mmarca.healthcalculations.model.DaySignals
import tech.mmarca.healthcalculations.model.ExerciseData

class StressTrackingTest {


    @Test
    fun lowHrvAndElevatedRestingHeartRateProduceHighStress() {
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                avgHeartRateBpm = 91,
                restingHeartRateBpm = 72,
                restingHeartRateBaselineBpm = 58,
                hrvRmssdMs = 32.0,
                hrvBaselineRmssdMs = 55.0,
                loadedMetrics = setOf(
                    DaySignal.AVG_HEART_RATE,
                    DaySignal.RESTING_HEART_RATE,
                    DaySignal.HRV,
                ),
            )
        )

        assertEquals(PhysiologicalStressLevel.HIGH, estimate.level)
        assertTrue(estimate.score ?: 0 >= 76)
        assertEquals(PhysiologicalStressConfidence.HIGH, estimate.confidence)
    }

    @Test
    fun balancedHrvAndNormalRestingHeartRateProduceRestingStress() {
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                avgHeartRateBpm = 62,
                restingHeartRateBpm = 55,
                restingHeartRateBaselineBpm = 56,
                hrvRmssdMs = 58.0,
                hrvBaselineRmssdMs = 56.0,
                loadedMetrics = setOf(
                    DaySignal.AVG_HEART_RATE,
                    DaySignal.RESTING_HEART_RATE,
                    DaySignal.HRV,
                ),
            )
        )

        assertEquals(PhysiologicalStressLevel.RESTING, estimate.level)
        assertEquals(PhysiologicalStressConfidence.HIGH, estimate.confidence)
    }

    @Test
    fun workoutsLowerConfidenceAndAddActivityCaveat() {
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                avgHeartRateBpm = 82,
                restingHeartRateBpm = 58,
                restingHeartRateBaselineBpm = 58,
                hrvRmssdMs = 54.0,
                hrvBaselineRmssdMs = 56.0,
                workouts = listOf(workout()),
                loadedMetrics = setOf(
                    DaySignal.AVG_HEART_RATE,
                    DaySignal.RESTING_HEART_RATE,
                    DaySignal.HRV,
                ),
            )
        )

        assertTrue(estimate.hasWorkoutInfluence)
        assertEquals(PhysiologicalStressConfidence.MEDIUM, estimate.confidence)
        assertTrue(estimate.caveats.any { it.contains("workouts", ignoreCase = true) })
    }

    @Test
    fun noStressSignalsNeedMoreData() {
        val estimate = calculatePhysiologicalStress(DaySignals())

        assertEquals(PhysiologicalStressLevel.NEEDS_MORE_DATA, estimate.level)
        assertEquals(PhysiologicalStressConfidence.NO_DATA, estimate.confidence)
        assertEquals(null, estimate.score)
    }

    @Test
    fun oneHrvPointIsUsedButReportedAsThinCoverage() {
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                hrvRmssdMs = 46.0,
                hrvBaselineRmssdMs = 50.0,
                hrvSampleCount = 1,
                hrvSampleStartTime = Instant.parse("2026-06-10T09:00:00Z"),
                hrvSampleEndTime = Instant.parse("2026-06-10T09:00:00Z"),
                loadedMetrics = setOf(DaySignal.HRV),
            )
        )

        assertEquals(PhysiologicalStressLevel.LOW, estimate.level)
        assertTrue(estimate.dataCoverage.any { it.contains("1 RMSSD point") })
        assertTrue(estimate.caveats.any { it.contains("Only one HRV point") })
    }

    @Test
    fun dayContextCanRaiseStressEstimateAroundHeartSignals() {
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                avgHeartRateBpm = 76,
                heartRateSampleCount = 4,
                heartRateSampleStartTime = Instant.parse("2026-06-10T06:00:00Z"),
                heartRateSampleEndTime = Instant.parse("2026-06-10T10:00:00Z"),
                restingHeartRateBpm = 62,
                restingHeartRateBaselineBpm = 58,
                hrvRmssdMs = 45.0,
                hrvBaselineRmssdMs = 50.0,
                hrvSampleCount = 2,
                hrvSampleStartTime = Instant.parse("2026-06-10T06:10:00Z"),
                hrvSampleEndTime = Instant.parse("2026-06-10T10:10:00Z"),
                sleepScore = SleepScoreEstimate(
                    score = 40,
                    confidence = SleepScoreConfidence.MEDIUM,
                    sleepDurationMinutes = 300.0,
                ),
                hydrationLiters = 0.2,
                latestSkinTemperatureDeltaCelsius = 0.7,
                loadedMetrics = setOf(
                    DaySignal.AVG_HEART_RATE,
                    DaySignal.RESTING_HEART_RATE,
                    DaySignal.HRV,
                    DaySignal.SLEEP,
                    DaySignal.HYDRATION,
                    DaySignal.SKIN_TEMPERATURE,
                ),
            )
        )

        assertTrue(estimate.score ?: 0 >= 70)
        assertTrue(estimate.contributingFactors.any { it.contains("Sleep score is 40") })
        assertTrue(estimate.contributingFactors.any { it.contains("Hydration") })
        assertTrue(estimate.contributingFactors.any { it.contains("Temperature context") })
        assertTrue(estimate.dataCoverage.any { it.contains("Heart rate used 4 samples") })
        assertTrue(estimate.dataCoverage.any { it.contains("HRV used 2 RMSSD points") })
    }

    @Test
    fun `every English sentence has a structured mirror carrying its numbers`() {
        // Every appended sentence must have an item beside it, or the localized screen drops a line.
        val hrStart = Instant.parse("2026-06-10T06:00:00Z")
        val hrEnd = Instant.parse("2026-06-10T10:00:00Z")
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                avgHeartRateBpm = 76,
                heartRateSampleCount = 4,
                heartRateSampleStartTime = hrStart,
                heartRateSampleEndTime = hrEnd,
                restingHeartRateBpm = 62,
                restingHeartRateBaselineBpm = 58,
                hrvRmssdMs = 45.0,
                hrvBaselineRmssdMs = 50.0,
                hrvSampleCount = 2,
                hrvSampleStartTime = hrStart,
                hrvSampleEndTime = hrEnd,
                sleepScore = SleepScoreEstimate(
                    score = 40,
                    confidence = SleepScoreConfidence.MEDIUM,
                    sleepDurationMinutes = 300.0,
                ),
                hydrationLiters = 0.2,
                latestSkinTemperatureDeltaCelsius = 0.7,
                mindfulnessMinutes = 12,
                loadedMetrics = setOf(
                    DaySignal.AVG_HEART_RATE,
                    DaySignal.RESTING_HEART_RATE,
                    DaySignal.HRV,
                    DaySignal.SLEEP,
                    DaySignal.HYDRATION,
                    DaySignal.SKIN_TEMPERATURE,
                ),
            )
        )

        assertEquals(estimate.contributingFactors.size, estimate.factorItems.size)
        assertEquals(estimate.dataCoverage.size, estimate.coverageItems.size)
        assertEquals(estimate.caveats.size, estimate.caveatItems.size)

        // The numbers travel as args rather than being baked into a sentence.
        val hrvItem = estimate.factorItems.first { it.template == StressItemTemplate.HRV_BELOW_BASELINE }
        assertEquals(10.0, hrvItem.args.single(), 0.0)
        val restingItem = estimate.factorItems.first { it.template == StressItemTemplate.RESTING_HR_ABOVE }
        assertEquals(4.0, restingItem.args.single(), 0.0)
        val sleepItem = estimate.factorItems.first { it.template == StressItemTemplate.SLEEP_RAISES_STRAIN }
        assertEquals(40.0, sleepItem.args.single(), 0.0)
        val hydrationItem = estimate.factorItems.first { it.template == StressItemTemplate.HYDRATION_SO_FAR }
        assertEquals(0.2, hydrationItem.args.single(), 1e-9)
        val mindfulItem = estimate.factorItems.first { it.template == StressItemTemplate.MINDFULNESS_LOGGED }
        assertEquals(12.0, mindfulItem.args.single(), 0.0)

        // Coverage windows pass epoch millis; an absent optional is NaN.
        val coverage = estimate.coverageItems.first { it.template == StressItemTemplate.COVERAGE_HR_SAMPLES }
        assertEquals(4.0, coverage.args[0], 0.0)
        assertEquals(hrStart.toEpochMilli().toDouble(), coverage.args[1], 0.0)
        assertEquals(hrEnd.toEpochMilli().toDouble(), coverage.args[2], 0.0)

        // Temperature carries both readings, NaN for the one that is missing.
        val temperature = estimate.factorItems
            .first { it.template == StressItemTemplate.TEMPERATURE_SLIGHTLY_ELEVATED }
        assertTrue(temperature.args[0].isNaN())
        assertEquals(0.7, temperature.args[1], 1e-9)

        assertTrue(estimate.caveatItems.first().template == StressItemTemplate.CAVEAT_NOT_MENTAL_STRESS)
    }

    @Test
    fun `the needs-more-data estimate still carries its caveat and coverage items`() {
        val estimate = calculatePhysiologicalStress(
            DaySignals(
                loadedMetrics = setOf(DaySignal.AVG_HEART_RATE, DaySignal.HRV),
            )
        )

        assertEquals(PhysiologicalStressLevel.NEEDS_MORE_DATA, estimate.level)
        assertEquals(estimate.caveats.size, estimate.caveatItems.size)
        assertEquals(estimate.dataCoverage.size, estimate.coverageItems.size)
        assertTrue(estimate.coverageItems.any { it.template == StressItemTemplate.COVERAGE_HR_NONE })
        assertTrue(estimate.coverageItems.any { it.template == StressItemTemplate.COVERAGE_HRV_NONE })
    }

    private fun daytime(count: Int, rmssd: Double? = 720.0, baseline: Double? = 800.0) = DaySignals(
        hrvRmssdMs = 60.0,
        hrvBaselineRmssdMs = 60.0,
        daytimeMeanNnMs = rmssd,
        daytimeMeanNnBaselineMs = baseline,
        daytimeHrvSampleCount = count,
        loadedMetrics = setOf(DaySignal.HRV),
    )

    @Test
    fun daytimeWindowsAreHeldAgainstTheDaytimeBaseline() {
        val estimate = calculatePhysiologicalStress(daytime(count = 5))

        assertEquals(-10, estimate.hrvPercentFromBaseline)
        assertTrue(estimate.coverageItems.any { it.template == StressItemTemplate.COVERAGE_DAYTIME_HRV_POINTS })
        assertTrue(estimate.caveatItems.none { it.template == StressItemTemplate.CAVEAT_SPARSE_HRV })
        assertTrue(estimate.caveatItems.none { it.template == StressItemTemplate.CAVEAT_SPARSE_DAYTIME_HRV })
    }

    @Test
    fun daytimeWindowsAreNeverHeldAgainstTheNightBaseline() {
        val estimate = calculatePhysiologicalStress(daytime(count = 5, baseline = null))

        assertEquals(null, estimate.hrvPercentFromBaseline)
        assertTrue(estimate.coverageItems.any { it.template == StressItemTemplate.COVERAGE_DAYTIME_HRV_NO_BASELINE })
    }

    @Test
    fun aWindowCountWithoutADaytimeRmssdFallsBackToTheNightPath() {
        val estimate = calculatePhysiologicalStress(daytime(count = 2, rmssd = null))

        assertEquals(0, estimate.hrvPercentFromBaseline)
        assertTrue(estimate.coverageItems.none {
            it.template == StressItemTemplate.COVERAGE_DAYTIME_HRV_POINTS ||
                it.template == StressItemTemplate.COVERAGE_DAYTIME_HRV_NO_BASELINE
        })
        assertTrue(estimate.caveatItems.none { it.template == StressItemTemplate.CAVEAT_SPARSE_DAYTIME_HRV })
    }

    @Test
    fun fewDaytimeWindowsReplaceTheSparseCaveatAndMoreWindowsRaiseConfidence() {
        val rest = DaySignals(
            avgHeartRateBpm = 70,
            heartRateSampleCount = 10,
            restingHeartRateBpm = 60,
            restingHeartRateBaselineBpm = 60,
            loadedMetrics = setOf(DaySignal.HRV, DaySignal.AVG_HEART_RATE, DaySignal.RESTING_HEART_RATE),
        )
        val few = calculatePhysiologicalStress(
            rest.copy(daytimeMeanNnMs = 800.0, daytimeMeanNnBaselineMs = 800.0, daytimeHrvSampleCount = 1),
        )
        val many = calculatePhysiologicalStress(
            rest.copy(daytimeMeanNnMs = 800.0, daytimeMeanNnBaselineMs = 800.0, daytimeHrvSampleCount = 6),
        )

        assertTrue(few.caveatItems.any { it.template == StressItemTemplate.CAVEAT_SPARSE_DAYTIME_HRV })
        assertTrue(few.caveatItems.none { it.template == StressItemTemplate.CAVEAT_SPARSE_HRV })
        assertEquals(PhysiologicalStressConfidence.MEDIUM, few.confidence)
        assertEquals(PhysiologicalStressConfidence.HIGH, many.confidence)
    }

    @Test
    fun daytimeRmssdNoLongerChangesTheStressScore() {
        val base = daytime(count = 5)
        val calm = calculatePhysiologicalStress(base.copy(daytimeHrvRmssdMs = 80.0, daytimeHrvBaselineRmssdMs = 40.0))
        val strained = calculatePhysiologicalStress(base.copy(daytimeHrvRmssdMs = 10.0, daytimeHrvBaselineRmssdMs = 40.0))
        val none = calculatePhysiologicalStress(base)

        assertEquals(none.score, calm.score)
        assertEquals(none.score, strained.score)
        assertEquals(none.hrvPercentFromBaseline, strained.hrvPercentFromBaseline)
    }

    @Test
    fun aShorterMeanNnThanTheBaselineRaisesTheDaytimeScore() {
        val fast = calculatePhysiologicalStress(daytime(count = 5, rmssd = 600.0, baseline = 800.0))
        val usual = calculatePhysiologicalStress(daytime(count = 5, rmssd = 800.0, baseline = 800.0))
        val slow = calculatePhysiologicalStress(daytime(count = 5, rmssd = 900.0, baseline = 800.0))

        assertEquals(-25, fast.hrvPercentFromBaseline)
        assertTrue(fast.score!! > usual.score!!)
        assertTrue(usual.score!! > slow.score!!)
    }

    @Test
    fun theRestHeartRateOfTheDaytimeWindowsReplacesTheDayAverage() {
        val signals = daytime(count = 5).copy(
            avgHeartRateBpm = 110,
            restingHeartRateBpm = 60,
            restingHeartRateBaselineBpm = 60,
            loadedMetrics = setOf(DaySignal.HRV, DaySignal.AVG_HEART_RATE, DaySignal.RESTING_HEART_RATE),
        )
        val walkingDay = calculatePhysiologicalStress(signals)
        val restHr = calculatePhysiologicalStress(signals.copy(daytimeRestHeartRateBpm = 64.0))

        assertEquals(50, walkingDay.averageHeartRateDeltaFromRestingBpm)
        assertEquals(4, restHr.averageHeartRateDeltaFromRestingBpm)
        assertTrue(restHr.score!! < walkingDay.score!!)
    }

    @Test
    fun aRestHeartRateWithoutTheHrvLoadedIsLeftOut() {
        val signals = daytime(count = 5).copy(
            restingHeartRateBpm = 60,
            restingHeartRateBaselineBpm = 60,
            daytimeRestHeartRateBpm = 90.0,
            loadedMetrics = setOf(DaySignal.RESTING_HEART_RATE),
        )
        assertEquals(null, calculatePhysiologicalStress(signals).averageHeartRateDeltaFromRestingBpm)
    }

    @Test
    fun withoutAnyDaytimeMeanNnTheNightPathAppliesAndNothingIsInvented() {
        val estimate = calculatePhysiologicalStress(DaySignals())
        assertEquals(PhysiologicalStressLevel.NEEDS_MORE_DATA, estimate.level)
        assertEquals(null, estimate.score)
        assertEquals(PhysiologicalStressConfidence.NO_DATA, estimate.confidence)
    }

    private fun workout(): ExerciseData {
        val start = Instant.parse("2026-06-10T07:00:00Z")
        val end = start.plus(Duration.ofMinutes(35))
        return ExerciseData(
            id = "run",
            title = null,
            exerciseType = 0,
            startTime = start,
            endTime = end,
            durationMs = Duration.between(start, end).toMillis(),
            source = "test",
        )
    }
}
