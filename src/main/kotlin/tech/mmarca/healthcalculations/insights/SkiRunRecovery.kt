package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import tech.mmarca.healthcalculations.model.HeartRateSample

/*
 * The heart rate after each ski run. On a downhill day the stop of the workout is no rest (boots and
 * skis come off, the wearer walks), so the guided one-minute test (HeartRateRecovery.kt) cannot read it.
 * The rest comes after every run instead: the skier sits on the lift for five to ten minutes. This reads
 * the fall of the heart rate over the first one and two minutes after a run, while the wearer rides the
 * lift that follows. The peak is the highest rate from 20 s before the run's end to 30 s after it, and
 * the marks are counted from the peak.
 *
 * It is a seated, passive recovery, with the cold, the altitude and the lift's own movement on it. It is
 * not comparable to the one-minute value of the guided test or of a treadmill with a cool-down, and no
 * cut-off is applied: the drop is reported, not judged. The windows below are app choices, no published
 * source. Nothing is interpolated: a mark with no sample near it stays null.
 */
object SkiRunRecovery {

    /** The marks read after a run: one and two minutes. */
    val offsets: List<Duration> = listOf(Duration.ofMinutes(1), Duration.ofMinutes(2))

    /**
     * The peak is the highest rate from this long before the run's end to [peakWindowAfter] after it.
     * The run's end is a whole minute (the segments are minutes), so the window is longer than the guided
     * test's ten seconds.
     */
    val peakWindow: Duration = Duration.ofSeconds(20)

    /**
     * The heart rate lags the effort by some seconds, so on real runs the peak often lies just after the
     * run's end (the lift's queue and boarding). The marks are counted from the peak, not from the end.
     */
    val peakWindowAfter: Duration = Duration.ofSeconds(30)

    /** How long after a run's end the lift may start and still count as the rest that follows it. */
    val maxLiftStartGap: Duration = Duration.ofSeconds(60)

    enum class Quality {
        /** Peak, one-minute mark and a lift under the wearer: the drop is as good as this gets. */
        USABLE,

        /** A drop, but one weakness: a single sample behind the peak. */
        APPROXIMATE,

        /** No drop to report; see the issues. */
        UNUSABLE,
    }

    enum class Issue {
        /** No heart rate at the run's end, or none at the one-minute mark. */
        NO_HEART_RATE_SAMPLES,

        /** No lift started within [maxLiftStartGap] of the run's end, so the wearer was not at rest on it. */
        NO_LIFT_FOLLOWED,

        /** The lift ended before the one-minute mark. */
        LIFT_TOO_SHORT,

        /** The heart rate at the one-minute mark was not below the peak. */
        HEART_RATE_ROSE,

        /** One sample stands behind the peak; a single spurious reading would be it. */
        PEAK_FROM_SINGLE_SAMPLE,

        /** The maximum heart rate of the person is an estimate. Informational: the drop does not use it. */
        ESTIMATED_MAX_HEART_RATE,
    }

    /** Why a run has no drop to show, the most basic reason first. An app words it; see [RunRecovery.unavailable]. */
    enum class Unavailable {
        /** No heart rate at the run's end, so there is no peak to fall from. */
        NO_HEART_RATE_AT_RUN_END,

        /** No lift started within [maxLiftStartGap] of the run's end: the wearer walked, skated or stopped. */
        NO_LIFT_FOLLOWED,

        /** The lift ended before the one-minute mark. */
        LIFT_TOO_SHORT,

        /** The heart rate on the lift was not below the peak: the wearer still moved. */
        HEART_RATE_ROSE,

        /** The lift was long enough but no sample fell near the one-minute mark. */
        NO_HEART_RATE_AT_ONE_MINUTE,
    }

    /** One mark; [heartRateBpm] and [dropBpm] are null when no sample on the lift fell within tolerance. */
    data class Mark(val offset: Duration, val heartRateBpm: Long?, val dropBpm: Long?)

    /**
     * The recovery after one run. [number] counts the runs of the day from 1. [peakBpm] is null when no
     * sample stood at the run's end.
     */
    data class RunRecovery(
        val number: Int,
        val runStartMillis: Long,
        val runEndMillis: Long,
        val peakBpm: Long?,
        val marks: List<Mark>,
        val quality: Quality,
        val issues: Set<Issue>,
        /** When the peak was, null without one. The marks are counted from it. */
        val peakAtMillis: Long? = null,
    ) {
        val oneMinuteDropBpm: Long? get() = markAt(offsets[0])?.dropBpm
        val twoMinuteDropBpm: Long? get() = markAt(offsets[1])?.dropBpm

        fun markAt(offset: Duration): Mark? = marks.firstOrNull { it.offset == offset }

        /** Whether the run has a drop to report and show. */
        val isUsable: Boolean get() = quality != Quality.UNUSABLE && oneMinuteDropBpm != null

        /** Why the run has no drop to show, or null when it has one. */
        val unavailable: Unavailable?
            get() = when {
                isUsable -> null
                peakBpm == null -> Unavailable.NO_HEART_RATE_AT_RUN_END
                Issue.NO_LIFT_FOLLOWED in issues -> Unavailable.NO_LIFT_FOLLOWED
                Issue.LIFT_TOO_SHORT in issues -> Unavailable.LIFT_TOO_SHORT
                Issue.HEART_RATE_ROSE in issues -> Unavailable.HEART_RATE_ROSE
                else -> Unavailable.NO_HEART_RATE_AT_ONE_MINUTE
            }
    }

    /**
     * The recovery after each run of [summary], by [samples]. [maxHeartRateEstimated] says the person's
     * maximum is a guess; it is carried as an issue and changes no number.
     */
    fun fromSegments(
        summary: SkiSegments.Summary,
        samples: List<HeartRateSample>,
        maxHeartRateEstimated: Boolean = false,
    ): List<RunRecovery> {
        val ordered = samples.sortedBy { it.time }
        val segments = summary.segments
        var number = 0
        return segments.mapNotNull { run ->
            if (run.type != SkiSegments.Type.RUN) return@mapNotNull null
            number++
            val lift = segments.firstOrNull { it.type == SkiSegments.Type.LIFT && it.startMillis >= run.endMillis }
            recoveryOf(number, run, lift, ordered, maxHeartRateEstimated)
        }
    }

    private fun recoveryOf(
        number: Int,
        run: SkiSegments.Segment,
        lift: SkiSegments.Segment?,
        ordered: List<HeartRateSample>,
        maxHeartRateEstimated: Boolean,
    ): RunRecovery {
        val issues = linkedSetOf<Issue>()
        if (maxHeartRateEstimated) issues += Issue.ESTIMATED_MAX_HEART_RATE
        val end = Instant.ofEpochMilli(run.endMillis)

        val window = ordered.filter { !it.time.isBefore(end.minus(peakWindow)) && !it.time.isAfter(end.plus(peakWindowAfter)) }
        // On a plateau the last sample: the fall starts there.
        val peakSample = window.maxWithOrNull(compareBy({ it.beatsPerMinute }, { it.time }))
        val peak = peakSample?.beatsPerMinute
        val peakAt = peakSample?.time ?: end
        if (peak == null) issues += Issue.NO_HEART_RATE_SAMPLES
        if (window.size == 1) issues += Issue.PEAK_FROM_SINGLE_SAMPLE

        val liftStart = lift?.let { Instant.ofEpochMilli(it.startMillis) }
        val liftEnd = lift?.let { Instant.ofEpochMilli(it.endMillis) }
        val followed = liftStart != null && Duration.between(end, liftStart) <= maxLiftStartGap
        if (!followed) issues += Issue.NO_LIFT_FOLLOWED

        val marks = offsets.map { offset ->
            val target = peakAt.plus(offset)
            val onLift = followed && liftEnd != null && !target.isAfter(liftEnd)
            val tolerance = heartRateRecoveryTolerances.getValue(offset)
            val sample = if (!onLift || peak == null) {
                null
            } else {
                ordered
                    .filter { !it.time.isBefore(liftStart) && !it.time.isAfter(liftEnd) }
                    .filter { Duration.between(target, it.time).abs() <= tolerance }
                    .minByOrNull { Duration.between(target, it.time).abs() }
            }
            Mark(offset, sample?.beatsPerMinute, if (sample != null && peak != null) peak - sample.beatsPerMinute else null)
        }

        if (followed && liftEnd != null && liftEnd.isBefore(peakAt.plus(offsets[0]))) issues += Issue.LIFT_TOO_SHORT
        val first = marks[0]
        if (followed && peak != null && first.heartRateBpm == null && Issue.LIFT_TOO_SHORT !in issues) {
            issues += Issue.NO_HEART_RATE_SAMPLES
        }
        val drop = first.dropBpm
        if (drop != null && drop <= 0) issues += Issue.HEART_RATE_ROSE

        val quality = when {
            drop == null || drop <= 0 -> Quality.UNUSABLE
            Issue.PEAK_FROM_SINGLE_SAMPLE in issues -> Quality.APPROXIMATE
            else -> Quality.USABLE
        }
        return RunRecovery(number, run.startMillis, run.endMillis, peak, marks, quality, issues, peakSample?.time?.toEpochMilli())
    }
}
