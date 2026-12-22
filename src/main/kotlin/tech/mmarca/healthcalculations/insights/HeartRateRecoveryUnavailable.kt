package tech.mmarca.healthcalculations.insights

import tech.mmarca.healthcalculations.model.ExerciseData

/*
 * Why a workout shows no heart-rate recovery. The recovery card and a ski run's recovery cell are
 * empty when the calculation gave nothing; a person is owed the reason, not a blank. The library
 * only names the reason (a typed value); an app turns it into a sentence in the person's language.
 * Nothing here changes a number: [heartRateRecoveryWindowFor] and [calculateHeartRateRecovery] are
 * read as they were.
 */

/** Why there is no comparable heart-rate recovery for a workout. */
enum class HeartRateRecoveryUnavailable {
    /**
     * The workout has no trailing rest segment, so the moment effort stopped is unknown. The guided
     * recovery test writes that segment; an ordinary workout does not.
     */
    NO_STOP_DETECTED,

    /** No heart rate at or just before the stop, so there is no peak to fall from. */
    NO_HEART_RATE_AT_STOP,

    /** No heart rate after the stop; the watch usually stopped recording with the workout. */
    NO_HEART_RATE_AFTER_STOP,

    /** The heart rate did not fall after the stop: the person kept moving, the recording ended. */
    STILL_MOVING,

    /** The heart rate was already falling before the stop, so the drop would flatter the reading. */
    EASED_OFF_BEFORE_STOP,

    /** Samples exist after the stop, but none near a mark. */
    NO_HEART_RATE_AT_MARKS,

    /**
     * The effort was not near the maximum heart rate: the peak must lie within
     * [heartRateRecoveryEffortBandBpm] of it. A recovery from an easier effort is not comparable.
     */
    EFFORT_TOO_LOW,

    /** The one-minute mark, the one a trend is anchored on, has no sample. */
    NO_ONE_MINUTE_VALUE,
}

/**
 * How far below the maximum heart rate the peak may sit and still count as near-maximal: the
 * tighter band when the maximum is known, the wider one when it is estimated.
 */
fun heartRateRecoveryEffortBandBpm(maxHeartRateEstimated: Boolean): Int =
    if (maxHeartRateEstimated) estimatedMaxNearBandBpm else knownMaxNearBandBpm

/** The reading's reason as the unavailable one; the two enums name the same data conditions. */
fun HeartRateRecoveryReason.toUnavailable(): HeartRateRecoveryUnavailable = when (this) {
    HeartRateRecoveryReason.NO_HEART_RATE_AT_STOP -> HeartRateRecoveryUnavailable.NO_HEART_RATE_AT_STOP
    HeartRateRecoveryReason.NO_HEART_RATE_AFTER_STOP -> HeartRateRecoveryUnavailable.NO_HEART_RATE_AFTER_STOP
    HeartRateRecoveryReason.STILL_MOVING -> HeartRateRecoveryUnavailable.STILL_MOVING
    HeartRateRecoveryReason.EASED_OFF_BEFORE_STOP -> HeartRateRecoveryUnavailable.EASED_OFF_BEFORE_STOP
    HeartRateRecoveryReason.NO_HEART_RATE_AT_MARKS -> HeartRateRecoveryUnavailable.NO_HEART_RATE_AT_MARKS
    HeartRateRecoveryReason.EFFORT_TOO_LOW -> HeartRateRecoveryUnavailable.EFFORT_TOO_LOW
    HeartRateRecoveryReason.NO_ONE_MINUTE_VALUE -> HeartRateRecoveryUnavailable.NO_ONE_MINUTE_VALUE
}

/**
 * Why [session] has no comparable heart-rate recovery, or null when it has one. [reading] is what
 * [calculateHeartRateRecovery] gave for the session's window, or null when it was not run (no
 * window, no read, or a failed read). A session with no stop mark is [NO_STOP_DETECTED][HeartRateRecoveryUnavailable.NO_STOP_DETECTED]
 * whatever the reading says. [endsAtStop] is the one [heartRateRecoveryWindowFor] was given, so the two agree on what a stop is.
 */
fun heartRateRecoveryUnavailableFor(
    session: ExerciseData,
    reading: HeartRateRecoveryReading?,
    endsAtStop: Boolean = false,
): HeartRateRecoveryUnavailable? {
    if (heartRateRecoveryWindowFor(session, endsAtStop) == null) return HeartRateRecoveryUnavailable.NO_STOP_DETECTED
    if (reading == null) return HeartRateRecoveryUnavailable.NO_HEART_RATE_AT_STOP
    return reading.unusableReason?.toUnavailable()
}
