package tech.mmarca.healthcalculations.insights

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import tech.mmarca.healthcalculations.model.DaySignal
import tech.mmarca.healthcalculations.model.DaySignals

enum class PhysiologicalStressLevel {
    RESTING,
    LOW,
    MEDIUM,
    HIGH,
    NEEDS_MORE_DATA,
}

enum class PhysiologicalStressConfidence {
    HIGH,
    MEDIUM,
    LOW,
    NO_DATA,
}

/** Which sentence a stress list item renders as. The English stays canonical. */
enum class StressItemTemplate {
    // Contributing factors.
    HRV_BELOW_BASELINE,
    HRV_ABOVE_BASELINE,
    HRV_NEAR_BASELINE,
    RESTING_HR_ABOVE,
    RESTING_HR_BELOW,
    RESTING_HR_NEAR,
    AVG_HR_ABOVE_RESTING,
    ACTIVITY_INFLUENCE,
    SLEEP_RAISES_STRAIN,
    SLEEP_MIXED,
    SLEEP_SUPPORTS_LOWER,
    SLEEP_PLAIN,
    NO_HYDRATION_LOGGED,
    HYDRATION_SO_FAR,
    NUTRITION_LARGE,
    NUTRITION_PLAIN,
    TEMPERATURE_ELEVATED,
    TEMPERATURE_SLIGHTLY_ELEVATED,
    TEMPERATURE_NOT_ELEVATED,
    LOAD_HIGH_PERCENT,
    LOAD_NEAR_TARGET,
    MINDFULNESS_LOGGED,

    // Data coverage. Time args are epoch milliseconds; NaN marks "no window".
    COVERAGE_HR_SAMPLES,
    COVERAGE_HR_AVERAGE_ONLY,
    COVERAGE_HR_NONE,
    COVERAGE_HRV_POINTS,
    COVERAGE_HRV_SINGLE_POINT,
    COVERAGE_HRV_AVERAGE_ONLY,
    COVERAGE_HRV_NONE,
    COVERAGE_DAYTIME_HRV_POINTS,
    COVERAGE_DAYTIME_HRV_NO_BASELINE,

    // Caveats.
    CAVEAT_NOT_MENTAL_STRESS,
    CAVEAT_NO_HEALTH_CONNECT_SCORE,
    CAVEAT_CONFOUNDERS,
    CAVEAT_ALL_DAY_MODEL,
    CAVEAT_WORKOUT_INFLUENCE,
    CAVEAT_LOW_CONFIDENCE,
    CAVEAT_SPARSE_HRV,
    CAVEAT_SPARSE_DAYTIME_HRV,
}

/** One structured entry of the estimate's factor/coverage/caveat lists. */
data class StressListItem(
    val template: StressItemTemplate,
    /** The numbers the template embeds. Windows pass epoch millis; NaN marks absent. */
    val args: List<Double> = emptyList(),
)

data class PhysiologicalStressEstimate(
    val level: PhysiologicalStressLevel,
    val label: String,
    val score: Int?,
    val summary: String,
    val detail: String,
    val confidence: PhysiologicalStressConfidence,
    val confidenceReason: String,
    val hrvPercentFromBaseline: Int?,
    val restingHeartRateDeltaBpm: Int?,
    val averageHeartRateDeltaFromRestingBpm: Int?,
    val hasWorkoutInfluence: Boolean,
    val contributingFactors: List<String>,
    val dataCoverage: List<String>,
    val caveats: List<String>,
    /** Structured mirrors of the lists above. Empty on older fixtures, which fall back to English. */
    val factorItems: List<StressListItem> = emptyList(),
    val coverageItems: List<StressListItem> = emptyList(),
    val caveatItems: List<StressListItem> = emptyList(),
) {
    companion object {
        val NeedsMoreData = PhysiologicalStressEstimate(
            level = PhysiologicalStressLevel.NEEDS_MORE_DATA,
            label = "Needs more data",
            score = null,
            summary = "Stress estimate needs HRV or heart-rate baseline data.",
            detail = "OpenVitals needs HRV, resting heart rate, or average heart rate context to estimate physiological stress.",
            confidence = PhysiologicalStressConfidence.NO_DATA,
            confidenceReason = "no_stress_signals",
            hrvPercentFromBaseline = null,
            restingHeartRateDeltaBpm = null,
            averageHeartRateDeltaFromRestingBpm = null,
            hasWorkoutInfluence = false,
            contributingFactors = emptyList(),
            dataCoverage = emptyList(),
            caveats = defaultStressCaveats(),
            caveatItems = defaultStressCaveatItems(),
        )
    }
}

/**
 * A 0–100 stress score: HRV and resting heart rate against the personal
 * baseline, plus training, sleep and other context. Weights, thresholds and
 * levels (including the steps for the daytime mean NN, which are not the night
 * rMSSD's): app heuristic, not validated. Not a clinical stress measure.
 *
 * Daytime: from the daytime windows taken at rest, the score reads the mean NN interval
 * ([DaySignals.daytimeMeanNnMs], against its own baseline) and the heart rate, never a 60 s rMSSD.
 * Castaldo et al. 2019 (BMC Med Inform Decis Mak 19:12, doi:10.1186/s12911-019-0742-y, PMID 30654799,
 * 42 students, exam stress) found MeanNN, StdNN, MeanHR, StdHR, HF and SD2 consistent over excerpts of
 * 5 down to 1 min, and rMSSD not among them. The night rMSSD ([DaySignals.hrvRmssdMs]) is the path
 * without daytime windows. Which minutes are at rest is the caller's: windows flagged
 * [tech.mmarca.healthcalculations.model.HrvSample.moving] are left out before they get here, and an
 * unflagged window counts as at rest. No published source for this score, its weights, thresholds or
 * levels.
 */
fun calculatePhysiologicalStress(data: DaySignals): PhysiologicalStressEstimate {
    var rawScore = 32
    var signalCount = 0
    var contextSignalCount = 0
    val factors = mutableListOf<String>()
    val factorItems = mutableListOf<StressListItem>()
    val (dataCoverage, coverageItems) = stressDataCoverage(data)

    val hrvPercent = if (hasDaytimeHrv(data)) daytimeHrvPercentFromBaseline(data) else hrvPercentFromBaseline(data)
    if (hrvPercent != null) {
        signalCount += 1
        // Night rMSSD swings far wider than a daytime mean NN, so the two get their own steps.
        rawScore += if (hasDaytimeHrv(data)) {
            when {
                hrvPercent <= -20 -> 34
                hrvPercent <= -10 -> 22
                hrvPercent <= -5 -> 10
                hrvPercent >= 10 -> -8
                hrvPercent >= 5 -> -5
                else -> -3
            }
        } else {
            when {
                hrvPercent <= -30 -> 34
                hrvPercent <= -15 -> 22
                hrvPercent <= -7 -> 10
                hrvPercent >= 20 -> -8
                hrvPercent >= 8 -> -5
                else -> -3
            }
        }
        factors += when {
            hrvPercent < 0 -> "HRV is ${abs(hrvPercent)}% below your usual baseline."
            hrvPercent > 0 -> "HRV is $hrvPercent% above your usual baseline."
            else -> "HRV is near your usual baseline."
        }
        factorItems += when {
            hrvPercent < 0 -> StressListItem(
                StressItemTemplate.HRV_BELOW_BASELINE,
                listOf(abs(hrvPercent).toDouble()),
            )
            hrvPercent > 0 -> StressListItem(
                StressItemTemplate.HRV_ABOVE_BASELINE,
                listOf(hrvPercent.toDouble()),
            )
            else -> StressListItem(StressItemTemplate.HRV_NEAR_BASELINE)
        }
    }

    val restingHeartRateDelta = restingHeartRateDelta(data)
    if (restingHeartRateDelta != null) {
        signalCount += 1
        rawScore += when {
            restingHeartRateDelta >= 10 -> 26
            restingHeartRateDelta >= 6 -> 17
            restingHeartRateDelta >= 3 -> 8
            restingHeartRateDelta <= -4 -> -6
            else -> 0
        }
        factors += when {
            restingHeartRateDelta > 0 -> "Resting heart rate is +$restingHeartRateDelta bpm versus baseline."
            restingHeartRateDelta < 0 -> "Resting heart rate is ${abs(restingHeartRateDelta)} bpm below baseline."
            else -> "Resting heart rate is near baseline."
        }
        factorItems += when {
            restingHeartRateDelta > 0 -> StressListItem(
                StressItemTemplate.RESTING_HR_ABOVE,
                listOf(restingHeartRateDelta.toDouble()),
            )
            restingHeartRateDelta < 0 -> StressListItem(
                StressItemTemplate.RESTING_HR_BELOW,
                listOf(abs(restingHeartRateDelta).toDouble()),
            )
            else -> StressListItem(StressItemTemplate.RESTING_HR_NEAR)
        }
    }

    val averageHeartRateDelta = averageHeartRateDeltaFromResting(data)
    if (averageHeartRateDelta != null) {
        signalCount += 1
        rawScore += when {
            averageHeartRateDelta >= 40 -> 22
            averageHeartRateDelta >= 28 -> 15
            averageHeartRateDelta >= 18 -> 8
            averageHeartRateDelta <= 8 -> -4
            else -> 0
        }
        factors += "Average heart rate today is $averageHeartRateDelta bpm above resting heart rate."
        factorItems += StressListItem(
            StressItemTemplate.AVG_HR_ABOVE_RESTING,
            listOf(averageHeartRateDelta.toDouble()),
        )
    }

    val hasWorkoutInfluence = data.workouts.isNotEmpty() ||
        ((data.weeklyIntensityMinutes?.todayModerateEquivalentMinutes ?: 0) >= 20)
    if (hasWorkoutInfluence) {
        factors += "Recorded activity today may raise this physiological estimate."
        factorItems += StressListItem(StressItemTemplate.ACTIVITY_INFLUENCE)
        val todayIntensity = data.weeklyIntensityMinutes?.todayModerateEquivalentMinutes ?: 0
        rawScore += when {
            todayIntensity >= 60 -> 8
            todayIntensity >= 30 -> 5
            else -> 3
        }
        contextSignalCount += 1
    }

    if (signalCount == 0) {
        return PhysiologicalStressEstimate.NeedsMoreData.copy(
            dataCoverage = dataCoverage,
            coverageItems = coverageItems,
        )
    }

    if (DaySignal.SLEEP in data.loadedMetrics && data.sleepScore.confidence != SleepScoreConfidence.NO_DATA) {
        contextSignalCount += 1
        val sleepScore = data.sleepScore.score
        rawScore += when {
            sleepScore < 45 -> 12
            sleepScore < 65 -> 6
            sleepScore >= 82 -> -5
            else -> 0
        }
        factorItems += StressListItem(
            when {
                sleepScore < 45 -> StressItemTemplate.SLEEP_RAISES_STRAIN
                sleepScore < 65 -> StressItemTemplate.SLEEP_MIXED
                sleepScore >= 82 -> StressItemTemplate.SLEEP_SUPPORTS_LOWER
                else -> StressItemTemplate.SLEEP_PLAIN
            },
            listOf(sleepScore.toDouble()),
        )
        factors += when {
            sleepScore < 45 -> "Sleep score is $sleepScore/100, which can raise physiological strain today."
            sleepScore < 65 -> "Sleep score is $sleepScore/100, so recovery context is mixed."
            sleepScore >= 82 -> "Sleep score is $sleepScore/100, which supports lower strain."
            else -> "Sleep score is $sleepScore/100."
        }
    }

    if (DaySignal.HYDRATION in data.loadedMetrics) {
        contextSignalCount += 1
        rawScore += when {
            data.hydrationLiters <= 0.0 -> 4
            data.hydrationLiters < 1.0 -> 3
            else -> 0
        }
        if (data.hydrationLiters <= 0.0) {
            factors += "No hydration is logged for today; dehydration can raise heart-rate strain."
            factorItems += StressListItem(StressItemTemplate.NO_HYDRATION_LOGGED)
        } else {
            factors += "Hydration is ${formatOneDecimal(data.hydrationLiters)} L so far today."
            factorItems += StressListItem(
                StressItemTemplate.HYDRATION_SO_FAR,
                listOf(data.hydrationLiters),
            )
        }
    }

    nutritionContext(data)?.let { factor ->
        contextSignalCount += 1
        rawScore += factor.scoreDelta
        factors += factor.text
        factorItems += factor.item
    }

    temperatureContext(data)?.let { factor ->
        contextSignalCount += 1
        rawScore += factor.scoreDelta
        factors += factor.text
        factorItems += factor.item
    }

    data.weeklyCardioLoad?.let { load ->
        if (load.targetScore > 0) {
            val ratio = load.currentScore / load.targetScore.toDouble()
            when {
                ratio > 1.35 -> {
                    contextSignalCount += 1
                    rawScore += 7
                    factors += "Weekly training load is ${(ratio * 100.0).roundToInt()}% of target."
                    factorItems += StressListItem(
                        StressItemTemplate.LOAD_HIGH_PERCENT,
                        listOf((ratio * 100.0).roundToInt().toDouble()),
                    )
                }
                ratio in 0.75..1.20 -> {
                    contextSignalCount += 1
                    factors += "Weekly training load is near target."
                    factorItems += StressListItem(StressItemTemplate.LOAD_NEAR_TARGET)
                }
            }
        }
    }

    if ((data.mindfulnessMinutes ?: 0) >= 5) {
        contextSignalCount += 1
        rawScore -= 4
        factors += "${data.mindfulnessMinutes} min of mindfulness is logged today."
        factorItems += StressListItem(
            StressItemTemplate.MINDFULNESS_LOGGED,
            listOf((data.mindfulnessMinutes ?: 0).toDouble()),
        )
    }

    val score = rawScore.coerceIn(0, 100)
    val level = stressLevelForScore(score)
    val label = stressLabel(level)
    val daytime = hasDaytimeHrv(data)
    val sparseHrv = !daytime && data.hrvRmssdMs != null && data.hrvSampleCount == 1
    val sparseDaytimeHrv = daytime && data.daytimeHrvSampleCount < MinimumDaytimeWindowsForConfidence
    val confidence = stressConfidence(
        signalCount = signalCount,
        contextSignalCount = contextSignalCount,
        hasWorkoutInfluence = hasWorkoutInfluence,
        sparseHrv = sparseHrv || sparseDaytimeHrv,
    )
    val summary = when (level) {
        PhysiologicalStressLevel.RESTING -> "Signals look restful right now."
        PhysiologicalStressLevel.LOW -> "Signals suggest low physiological stress."
        PhysiologicalStressLevel.MEDIUM -> "Signals suggest elevated physiological strain."
        PhysiologicalStressLevel.HIGH -> "Signals suggest high physiological strain."
        PhysiologicalStressLevel.NEEDS_MORE_DATA -> "Stress estimate needs more data."
    }
    val detail = when (level) {
        PhysiologicalStressLevel.RESTING -> "The estimate is in the resting range because HRV and heart-rate signals look calm."
        PhysiologicalStressLevel.LOW -> "The estimate is in the low range; this usually means no strong strain signal is visible."
        PhysiologicalStressLevel.MEDIUM -> "The estimate is elevated. Low HRV, higher resting heart rate, activity, illness, caffeine, food, heat, or alcohol can all contribute."
        PhysiologicalStressLevel.HIGH -> "The estimate is high. Treat this as physiological strain, especially if it follows exercise, poor sleep, illness, caffeine, alcohol, heat, or dehydration."
        PhysiologicalStressLevel.NEEDS_MORE_DATA -> "OpenVitals needs more local signals to estimate physiological stress."
    }
    val caveats = buildList {
        addAll(defaultStressCaveats())
        if (hasWorkoutInfluence) {
            add("Recorded workouts or active minutes are present today, so this should not be read as a quiet resting stress score.")
        }
        if (confidence == PhysiologicalStressConfidence.LOW) {
            add("Confidence is low because only part of the HRV/resting-heart-rate context is available.")
        }
        if (sparseHrv) {
            add("Only one HRV point is available for this day, so HRV context is thin.")
        }
        if (sparseDaytimeHrv) {
            add("Only a few daytime HRV windows are available for this day, so HRV context is thin.")
        }
    }
    val caveatItems = buildList {
        addAll(defaultStressCaveatItems())
        if (hasWorkoutInfluence) {
            add(StressListItem(StressItemTemplate.CAVEAT_WORKOUT_INFLUENCE))
        }
        if (confidence == PhysiologicalStressConfidence.LOW) {
            add(StressListItem(StressItemTemplate.CAVEAT_LOW_CONFIDENCE))
        }
        if (sparseHrv) {
            add(StressListItem(StressItemTemplate.CAVEAT_SPARSE_HRV))
        }
        if (sparseDaytimeHrv) {
            add(StressListItem(StressItemTemplate.CAVEAT_SPARSE_DAYTIME_HRV))
        }
    }

    return PhysiologicalStressEstimate(
        level = level,
        label = label,
        score = score,
        summary = summary,
        detail = detail,
        confidence = confidence,
        confidenceReason = stressConfidenceReason(confidence, signalCount, hasWorkoutInfluence),
        hrvPercentFromBaseline = hrvPercent,
        restingHeartRateDeltaBpm = restingHeartRateDelta,
        averageHeartRateDeltaFromRestingBpm = averageHeartRateDelta,
        hasWorkoutInfluence = hasWorkoutInfluence,
        contributingFactors = factors,
        dataCoverage = dataCoverage,
        caveats = caveats,
        factorItems = factorItems,
        coverageItems = coverageItems,
        caveatItems = caveatItems,
    )
}

/**
 * The fewest daytime windows a day's HRV stands on without the thin-context
 * caveat and the confidence cap. App heuristic, no published source.
 */
private const val MinimumDaytimeWindowsForConfidence = 3

/**
 * True when the day carries a daytime mean NN; the night scalar is then not read for stress. A
 * window count without that mean NN (too few windows for a daily value) is no daytime HRV: the
 * night path applies, and the two are never averaged.
 */
private fun hasDaytimeHrv(data: DaySignals): Boolean = data.daytimeMeanNnMs != null

/**
 * The daytime value against the daytime baseline. Without that baseline it is
 * null: daytime values are never held against the night baseline, which sits
 * higher.
 */
private fun daytimeHrvPercentFromBaseline(data: DaySignals): Int? {
    val hrv = data.daytimeMeanNnMs ?: return null
    val baseline = data.daytimeMeanNnBaselineMs ?: return null
    if (DaySignal.HRV !in data.loadedMetrics || hrv <= 0.0 || baseline <= 0.0) return null
    return ((hrv - baseline) / baseline * 100.0).roundToInt()
}

private fun hrvPercentFromBaseline(data: DaySignals): Int? {
    val hrv = data.hrvRmssdMs ?: return null
    val baseline = data.hrvBaselineRmssdMs ?: return null
    if (DaySignal.HRV !in data.loadedMetrics || hrv <= 0.0 || baseline <= 0.0) return null
    return ((hrv - baseline) / baseline * 100.0).roundToInt()
}

private fun restingHeartRateDelta(data: DaySignals): Int? {
    val baseline = data.restingHeartRateBaselineBpm ?: return null
    if (
        DaySignal.RESTING_HEART_RATE !in data.loadedMetrics ||
        data.restingHeartRateBpm <= 0 ||
        baseline <= 0
    ) {
        return null
    }
    return (data.restingHeartRateBpm - baseline).toInt()
}

private fun averageHeartRateDeltaFromResting(data: DaySignals): Int? {
    if (data.restingHeartRateBpm <= 0) return null
    val rest = data.daytimeRestHeartRateBpm?.takeIf {
        it > 0.0 && data.daytimeMeanNnMs != null && DaySignal.HRV in data.loadedMetrics
    }
    if (rest != null) return Math.round(rest - data.restingHeartRateBpm).toInt().takeIf { it >= 0 }
    if (DaySignal.AVG_HEART_RATE !in data.loadedMetrics || data.avgHeartRateBpm <= 0) return null
    return (data.avgHeartRateBpm - data.restingHeartRateBpm)
        .toInt()
        .takeIf { it >= 0 }
}

private fun stressLevelForScore(score: Int): PhysiologicalStressLevel =
    when (score) {
        in 0..25 -> PhysiologicalStressLevel.RESTING
        in 26..50 -> PhysiologicalStressLevel.LOW
        in 51..75 -> PhysiologicalStressLevel.MEDIUM
        else -> PhysiologicalStressLevel.HIGH
    }

private fun stressLabel(level: PhysiologicalStressLevel): String =
    when (level) {
        PhysiologicalStressLevel.RESTING -> "Resting"
        PhysiologicalStressLevel.LOW -> "Low"
        PhysiologicalStressLevel.MEDIUM -> "Medium"
        PhysiologicalStressLevel.HIGH -> "High"
        PhysiologicalStressLevel.NEEDS_MORE_DATA -> "Needs more data"
    }

private fun stressConfidence(
    signalCount: Int,
    contextSignalCount: Int,
    hasWorkoutInfluence: Boolean,
    sparseHrv: Boolean,
): PhysiologicalStressConfidence =
    when {
        signalCount >= 3 && !hasWorkoutInfluence && !sparseHrv -> PhysiologicalStressConfidence.HIGH
        signalCount >= 2 || contextSignalCount >= 2 -> PhysiologicalStressConfidence.MEDIUM
        else -> PhysiologicalStressConfidence.LOW
    }

private fun stressConfidenceReason(
    confidence: PhysiologicalStressConfidence,
    signalCount: Int,
    hasWorkoutInfluence: Boolean,
): String =
    when {
        confidence == PhysiologicalStressConfidence.NO_DATA -> "no_stress_signals"
        hasWorkoutInfluence -> "activity_may_influence"
        signalCount >= 3 -> "hrv_resting_hr_average_hr"
        signalCount == 2 -> "partial_hrv_or_heart_rate_context"
        else -> "single_signal"
    }

private fun stressDataCoverage(data: DaySignals): Pair<List<String>, List<StressListItem>> {
    val coverage = mutableListOf<String>()
    val items = mutableListOf<StressListItem>()
    // Windows travel as epoch millis so the UI formats them; NaN marks no window.
    fun window(count: Int, start: Instant?, end: Instant?): List<Double> = listOf(
        count.toDouble(),
        start?.toEpochMilli()?.toDouble() ?: Double.NaN,
        end?.toEpochMilli()?.toDouble() ?: Double.NaN,
    )
    if (DaySignal.AVG_HEART_RATE in data.loadedMetrics) {
        if (data.heartRateSampleCount > 0) {
            coverage += "Heart rate used ${data.heartRateSampleCount} samples " +
                sampleWindowText(data.heartRateSampleStartTime, data.heartRateSampleEndTime) +
                "."
            items += StressListItem(
                StressItemTemplate.COVERAGE_HR_SAMPLES,
                window(
                    data.heartRateSampleCount,
                    data.heartRateSampleStartTime,
                    data.heartRateSampleEndTime,
                ),
            )
        } else if (data.avgHeartRateBpm > 0) {
            coverage += "Average heart rate is available, but raw same-day sample coverage was not available."
            items += StressListItem(StressItemTemplate.COVERAGE_HR_AVERAGE_ONLY)
        } else {
            coverage += "No heart-rate samples were available for this day."
            items += StressListItem(StressItemTemplate.COVERAGE_HR_NONE)
        }
    }
    if (DaySignal.HRV in data.loadedMetrics && hasDaytimeHrv(data)) {
        val count = data.daytimeHrvSampleCount.toDouble()
        if (data.daytimeMeanNnMs != null && data.daytimeMeanNnBaselineMs != null) {
            coverage += "Mean beat interval used ${data.daytimeHrvSampleCount} daytime windows at rest, held against your daytime baseline."
            items += StressListItem(StressItemTemplate.COVERAGE_DAYTIME_HRV_POINTS, listOf(count))
        } else {
            coverage += "Mean beat interval used ${data.daytimeHrvSampleCount} daytime windows at rest, but there is no daytime baseline yet, so they were not scored."
            items += StressListItem(StressItemTemplate.COVERAGE_DAYTIME_HRV_NO_BASELINE, listOf(count))
        }
    } else if (DaySignal.HRV in data.loadedMetrics) {
        if (data.hrvSampleCount > 1) {
            coverage += "HRV used ${data.hrvSampleCount} RMSSD points " +
                sampleWindowText(data.hrvSampleStartTime, data.hrvSampleEndTime) +
                "."
            items += StressListItem(
                StressItemTemplate.COVERAGE_HRV_POINTS,
                window(data.hrvSampleCount, data.hrvSampleStartTime, data.hrvSampleEndTime),
            )
        } else if (data.hrvSampleCount == 1) {
            coverage += "HRV used 1 RMSSD point " +
                sampleWindowText(data.hrvSampleStartTime, data.hrvSampleEndTime) +
                "; confidence is lower until more points arrive."
            items += StressListItem(
                StressItemTemplate.COVERAGE_HRV_SINGLE_POINT,
                window(1, data.hrvSampleStartTime, data.hrvSampleEndTime),
            )
        } else if (data.hrvRmssdMs != null) {
            coverage += "HRV average is available, but raw same-day sample coverage was not available."
            items += StressListItem(StressItemTemplate.COVERAGE_HRV_AVERAGE_ONLY)
        } else {
            coverage += "No HRV points were available for this day."
            items += StressListItem(StressItemTemplate.COVERAGE_HRV_NONE)
        }
    }
    return coverage to items
}

private data class StressContextFactor(
    val scoreDelta: Int,
    val text: String,
    val item: StressListItem,
)

private fun nutritionContext(data: DaySignals): StressContextFactor? {
    val hasNutrition = (data.caloriesInKcal != null && data.caloriesInKcal > 0.0) ||
        (data.proteinGrams != null && data.proteinGrams > 0.0) ||
        (data.carbsGrams != null && data.carbsGrams > 0.0) ||
        (data.fatGrams != null && data.fatGrams > 0.0)
    if (!hasNutrition) return null
    val calories = data.caloriesInKcal
    return if (calories != null && calories >= 1_000.0) {
        StressContextFactor(
            scoreDelta = 3,
            text = "Nutrition is logged; larger meals and digestion can raise heart-rate strain.",
            item = StressListItem(StressItemTemplate.NUTRITION_LARGE),
        )
    } else {
        StressContextFactor(
            scoreDelta = 0,
            text = "Nutrition is logged for today's context.",
            item = StressListItem(StressItemTemplate.NUTRITION_PLAIN),
        )
    }
}

private fun temperatureContext(data: DaySignals): StressContextFactor? {
    val bodyTemperature = data.latestBodyTemperatureCelsius
    val skinDelta = data.latestSkinTemperatureDeltaCelsius
    val bodyLoaded = DaySignal.BODY_TEMPERATURE in data.loadedMetrics && bodyTemperature != null
    val skinLoaded = DaySignal.SKIN_TEMPERATURE in data.loadedMetrics && skinDelta != null
    if (!bodyLoaded && !skinLoaded) return null

    val warning = (bodyTemperature != null && bodyTemperature >= 37.7) ||
        (skinDelta != null && skinDelta >= 1.0)
    val elevated = warning ||
        (bodyTemperature != null && bodyTemperature >= 37.2) ||
        (skinDelta != null && skinDelta >= 0.5)
    val detail = buildList {
        bodyTemperature?.let { add("body temperature ${formatOneDecimal(it)} C") }
        skinDelta?.let { add("skin temperature ${formatSignedOneDecimal(it)} C") }
    }.joinToString(separator = ", ")
    val tempArgs = listOf(bodyTemperature ?: Double.NaN, skinDelta ?: Double.NaN)
    return when {
        warning -> StressContextFactor(
            scoreDelta = 18,
            text = "Temperature context is elevated ($detail).",
            item = StressListItem(StressItemTemplate.TEMPERATURE_ELEVATED, tempArgs),
        )
        elevated -> StressContextFactor(
            scoreDelta = 9,
            text = "Temperature context is slightly elevated ($detail).",
            item = StressListItem(StressItemTemplate.TEMPERATURE_SLIGHTLY_ELEVATED, tempArgs),
        )
        else -> StressContextFactor(
            scoreDelta = 0,
            text = "Temperature context is available and not elevated ($detail).",
            item = StressListItem(StressItemTemplate.TEMPERATURE_NOT_ELEVATED, tempArgs),
        )
    }
}

private fun sampleWindowText(start: Instant?, end: Instant?): String {
    if (start == null || end == null) return "for this day"
    val formatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)
        .withZone(ZoneId.systemDefault())
    val startText = formatter.format(start)
    val endText = formatter.format(end)
    return if (start == end) {
        "at $startText"
    } else {
        "from $startText to $endText"
    }
}

private fun defaultStressCaveats(): List<String> =
    listOf(
        "This estimate does not diagnose mental stress.",
        "Health Connect does not provide a stress score, so OpenVitals estimates physiological strain locally.",
        "Food, caffeine, alcohol, illness, heat, dehydration, exercise, and emotional excitement can all move the estimate.",
        "A true all-day stress model should use inactive-period HRV samples; this screen uses the local signals currently available.",
    )

private fun defaultStressCaveatItems(): List<StressListItem> =
    listOf(
        StressListItem(StressItemTemplate.CAVEAT_NOT_MENTAL_STRESS),
        StressListItem(StressItemTemplate.CAVEAT_NO_HEALTH_CONNECT_SCORE),
        StressListItem(StressItemTemplate.CAVEAT_CONFOUNDERS),
        StressListItem(StressItemTemplate.CAVEAT_ALL_DAY_MODEL),
    )
