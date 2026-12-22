package tech.mmarca.healthcalculations.model

import java.time.Instant
import tech.mmarca.healthcalculations.insights.BodyEnergyTimeline
import tech.mmarca.healthcalculations.insights.SleepScoreEstimate

/**
 * One day's figures that the daily readiness and the physiological stress
 * estimate score. An app fills it from its own day aggregate.
 *
 * A figure counts only when its [DaySignal] is in [loadedMetrics]: a signal
 * that was not read is unknown, not zero, and the scores leave it out rather
 * than read a default as a measurement. The fields without a signal
 * (nutrition, mindfulness, the Body Energy timeline, the weekly totals) are
 * null when they were not read.
 */
data class DaySignals(
    val loadedMetrics: Set<DaySignal> = emptySet(),
    val avgHeartRateBpm: Long = 0,
    val heartRateSampleCount: Int = 0,
    val heartRateSampleStartTime: Instant? = null,
    val heartRateSampleEndTime: Instant? = null,
    val restingHeartRateBpm: Long = 0,
    val restingHeartRateBaselineBpm: Long? = null,
    val hrvRmssdMs: Double? = null,
    val hrvBaselineRmssdMs: Double? = null,
    val hrvSampleCount: Int = 0,
    val hrvSampleStartTime: Instant? = null,
    val hrvSampleEndTime: Instant? = null,
    val sleepScore: SleepScoreEstimate = SleepScoreEstimate.NoData,
    val hydrationLiters: Double = 0.0,
    val mindfulnessMinutes: Int? = null,
    val caloriesInKcal: Double? = null,
    val proteinGrams: Double? = null,
    val carbsGrams: Double? = null,
    val fatGrams: Double? = null,
    val latestBodyTemperatureCelsius: Double? = null,
    val latestSkinTemperatureDeltaCelsius: Double? = null,
    val weeklyCardioLoad: DashboardWeeklyCardioLoad? = null,
    val weeklyIntensityMinutes: DashboardWeeklyIntensityMinutes? = null,
    val workouts: List<ExerciseData> = emptyList(),
    val bodyEnergyTimeline: BodyEnergyTimeline? = null,
    /**
     * Not read by the stress score any more: 60 s rMSSD is not a valid stress feature (see
     * [daytimeMeanNnMs]). Kept at its old position so positional callers keep their meaning; changing it changes no stress value.
     */
    val daytimeHrvRmssdMs: Double? = null,
    /** Not read by the stress score, see [daytimeHrvRmssdMs]. */
    val daytimeHrvBaselineRmssdMs: Double? = null,
    /**
     * How many at-rest daytime windows [daytimeMeanNnMs] rests on. Only read together with it: a
     * count while [daytimeMeanNnMs] is null selects no daytime path.
     */
    val daytimeHrvSampleCount: Int = 0,
    /**
     * The day's mean NN interval (mean RR, ms) from short daytime windows taken at rest (their
     * median), apart from the night's [hrvRmssdMs]. Daytime stress reads this, not an rMSSD: in
     * windows of 5 min or less MeanNN, MeanHR and HF power are valid surrogates of the 5-minute
     * value for mental stress, rMSSD is not among them (Castaldo et al. 2019, BMC Med Inform Decis
     * Mak 19:12, doi:10.1186/s12911-019-0742-y). Held against [daytimeMeanNnBaselineMs], never
     * against the night's baseline. A lower value than the baseline is a faster heart.
     */
    val daytimeMeanNnMs: Double? = null,
    /** The person's own daytime baseline, see `daytimeMeanNnBaseline`. Null without one. */
    val daytimeMeanNnBaselineMs: Double? = null,
    /**
     * The mean heart rate (bpm) of the same at-rest daytime windows. When given, the stress
     * score's heart-rate step reads it instead of [avgHeartRateBpm], which includes movement.
     * Null reads [avgHeartRateBpm] as before.
     */
    val daytimeRestHeartRateBpm: Double? = null,
)

/** The signals of [DaySignals] whose presence is recorded, because their unread value looks like a reading. */
enum class DaySignal {
    SLEEP,
    HRV,
    RESTING_HEART_RATE,
    AVG_HEART_RATE,
    INTENSITY_MINUTES,
    BODY_TEMPERATURE,
    SKIN_TEMPERATURE,
    HYDRATION,
}
