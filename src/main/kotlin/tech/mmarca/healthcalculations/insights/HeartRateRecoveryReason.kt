package tech.mmarca.healthcalculations.insights

/**
 * The one thing that keeps a [HeartRateRecoveryReading] from being compared, in the order a person
 * would want it named: a reading that fails for several reasons is reported by the most basic one.
 * An app turns it into a plain sentence; the library only names it.
 */
enum class HeartRateRecoveryReason {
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

    /** The effort was not near the maximum, so the drop cannot be set against other readings. */
    EFFORT_TOO_LOW,

    /** The one-minute mark, the one a trend is anchored on, has no sample. */
    NO_ONE_MINUTE_VALUE,
}

/**
 * Why this reading is not [HeartRateRecoveryReading.isComparable], or null when it is. A reason is
 * a statement about the data, never a judgement of the person.
 */
val HeartRateRecoveryReading.unusableReason: HeartRateRecoveryReason?
    get() {
        if (isComparable) return null
        return when {
            peakBpm == null -> HeartRateRecoveryReason.NO_HEART_RATE_AT_STOP
            HeartRateRecoveryIssue.NO_RECOVERY_SAMPLES in issues -> HeartRateRecoveryReason.NO_HEART_RATE_AFTER_STOP
            HeartRateRecoveryIssue.HEART_RATE_DID_NOT_FALL in issues -> HeartRateRecoveryReason.STILL_MOVING
            HeartRateRecoveryIssue.COOLDOWN_BEFORE_STOP in issues -> HeartRateRecoveryReason.EASED_OFF_BEFORE_STOP
            quality == HeartRateRecoveryQuality.NO_DATA -> HeartRateRecoveryReason.NO_HEART_RATE_AT_MARKS
            HeartRateRecoveryIssue.SUBMAXIMAL_EFFORT in issues -> HeartRateRecoveryReason.EFFORT_TOO_LOW
            else -> HeartRateRecoveryReason.NO_ONE_MINUTE_VALUE
        }
    }
