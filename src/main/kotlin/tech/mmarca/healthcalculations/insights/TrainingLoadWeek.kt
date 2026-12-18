package tech.mmarca.healthcalculations.insights

import java.time.LocalDate
import kotlin.math.max
import kotlin.math.sqrt

/*
 * The week's training load and a recovery time after one session, both on top of the load the
 * app already has: a day's load is [calculateCardioLoad]'s score, a session's is [workoutTrimp].
 * Nothing here is a medical claim or a prediction of injury. Every threshold below is an app
 * heuristic, not a published cut-off.
 */

/** Days in the acute window: the last week. */
const val AcuteLoadDays: Int = 7

/** Days in the chronic window: four weeks, of which the acute week is the latest. */
const val ChronicLoadDays: Int = 28

/** Fewest days with a recorded entry (zero for a rest day counts) before a ratio is offered. */
const val MinimumLoadHistoryDays: Int = 14

/** Acute:chronic ratio below which the verdict is [TrainingLoadVerdict.DETRAINING]. App heuristic. */
const val DetrainingRatioBelow: Double = 0.8

/** Ratio from which the verdict is [TrainingLoadVerdict.BUILDING]. App heuristic. */
const val BuildingRatioFrom: Double = 1.1

/** Ratio from which the verdict is [TrainingLoadVerdict.SPIKE]. App heuristic. */
const val SpikeRatioFrom: Double = 1.5

enum class TrainingLoadVerdict {
    /** The week is well below the usual four-week pace. */
    DETRAINING,

    /** The week matches the usual four-week pace. */
    STEADY,

    /** The week is above the usual pace: load is being built up. */
    BUILDING,

    /** The week is far above the usual pace. */
    SPIKE,
}

/**
 * [acuteLoad] is the sum of the load over the 7 days ending on `endDate`; [chronicWeeklyLoad] the
 * average week over the 28 days ending on it (their sum divided by 4, the acute week included);
 * [ratio] their quotient, null when the chronic load is zero (then [verdict] is null too).
 */
data class AcuteChronicLoad(
    val acuteLoad: Double,
    val chronicWeeklyLoad: Double,
    val ratio: Double?,
    val verdict: TrainingLoadVerdict?,
    val daysWithData: Int,
)

/**
 * The last week's load against the usual week. The idea of comparing a short window with a
 * longer one is the acute:chronic workload ratio discussed by Gabbett, "The training-injury
 * prevention paradox: should athletes be training smarter and harder?", Br J Sports Med
 * 2016;50(5):273-280. This is the plain rolling form (a simple sum and a simple 28-day average,
 * not exponentially weighted). Where the sweet spot of the ratio lies is contested, and the
 * verdict only describes how this week compares with the last four; it does not predict injury.
 *
 * [dailyLoad] holds a day's load; a day missing from it is a day without a record and counts as
 * 0 for the sums, but not as a day with data. A non-finite entry (NaN, infinity) is invalid, not
 * a rest day: it is left out and does not count as a day with data. Null with fewer than [MinimumLoadHistoryDays] days
 * with an entry in the 28 days ending on [endDate].
 */
fun acuteChronicLoad(dailyLoad: Map<LocalDate, Double>, endDate: LocalDate): AcuteChronicLoad? {
    val chronicStart = endDate.minusDays(ChronicLoadDays - 1L)
    val acuteStart = endDate.minusDays(AcuteLoadDays - 1L)
    val window = dailyLoad.filter { (day, load) -> day in chronicStart..endDate && load.isFinite() }
    if (window.size < MinimumLoadHistoryDays) return null
    val acute = window.filterKeys { it >= acuteStart }.values.sumOf { max(it, 0.0) }
    val chronicWeekly = window.values.sumOf { max(it, 0.0) } * AcuteLoadDays / ChronicLoadDays
    val ratio = if (chronicWeekly > 0.0) acute / chronicWeekly else null
    return AcuteChronicLoad(
        acuteLoad = acute,
        chronicWeeklyLoad = chronicWeekly,
        ratio = ratio,
        verdict = ratio?.let(::verdictForRatio),
        daysWithData = window.size,
    )
}

fun verdictForRatio(ratio: Double): TrainingLoadVerdict = when {
    ratio < DetrainingRatioBelow -> TrainingLoadVerdict.DETRAINING
    ratio < BuildingRatioFrom -> TrainingLoadVerdict.STEADY
    ratio < SpikeRatioFrom -> TrainingLoadVerdict.BUILDING
    else -> TrainingLoadVerdict.SPIKE
}

/** Shortest recovery time shown, in hours. */
const val MinimumRecoveryHours: Double = 6.0

/** Longest recovery time shown, in hours. */
const val MaximumRecoveryHours: Double = 72.0

/** Hours for a session as heavy as the person's usual one. App heuristic. */
const val UsualSessionRecoveryHours: Double = 24.0

/** One-minute heart rate fall (bpm) from which the recovery counts as quick. App heuristic. */
const val QuickHeartRateRecoveryDropBpm: Int = 25

/** One-minute heart rate fall (bpm) below which the recovery counts as slow. App heuristic. */
const val SlowHeartRateRecoveryDropBpm: Int = 12

private const val QuickRecoveryFactor = 0.85
private const val SlowRecoveryFactor = 1.15
private const val SpikeRecoveryFactor = 1.2
private const val ElevatedRestingHeartRatePercent = 5.0
private const val ElevatedRestingHeartRateFactor = 1.2

/**
 * A rough time to recover from one session, in hours, from [MinimumRecoveryHours] to
 * [MaximumRecoveryHours]. An app heuristic, not a medical statement: the hours scale with the
 * session's load against [usualSessionLoad] (the person's usual session, e.g. the median
 * [workoutTrimp] of the last weeks; [UsualSessionRecoveryHours] for a session equal to it,
 * square-root-damped so a session twice the usual one takes about 1.4 times as long), then
 * - a quick one-minute heart rate fall ([heartRateRecoveryDropBpm] at least
 *   [QuickHeartRateRecoveryDropBpm]) shortens them by 15 %, a slow one (under
 *   [SlowHeartRateRecoveryDropBpm]) lengthens them by 15 %;
 * - a [verdict] of [TrainingLoadVerdict.SPIKE] lengthens them by 20 %;
 * - a resting heart rate ([restingHeartRateDeltaPercent]) more than 5 % above the baseline
 *   lengthens them by 20 %.
 * Null for a non-positive or non-finite [sessionLoad] or [usualSessionLoad].
 */
fun recoveryTimeHours(
    sessionLoad: Double,
    usualSessionLoad: Double,
    heartRateRecoveryDropBpm: Int? = null,
    restingHeartRateDeltaPercent: Double? = null,
    verdict: TrainingLoadVerdict? = null,
): Double? {
    if (!sessionLoad.isFinite() || !usualSessionLoad.isFinite()) return null
    if (sessionLoad <= 0.0 || usualSessionLoad <= 0.0) return null
    var hours = UsualSessionRecoveryHours * sqrt(sessionLoad / usualSessionLoad)
    heartRateRecoveryDropBpm?.let {
        hours *= when {
            it >= QuickHeartRateRecoveryDropBpm -> QuickRecoveryFactor
            it < SlowHeartRateRecoveryDropBpm -> SlowRecoveryFactor
            else -> 1.0
        }
    }
    if (verdict == TrainingLoadVerdict.SPIKE) hours *= SpikeRecoveryFactor
    if (restingHeartRateDeltaPercent != null &&
        restingHeartRateDeltaPercent > ElevatedRestingHeartRatePercent
    ) {
        hours *= ElevatedRestingHeartRateFactor
    }
    return hours.coerceIn(MinimumRecoveryHours, MaximumRecoveryHours)
}
