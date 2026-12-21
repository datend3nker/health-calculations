package tech.mmarca.healthcalculations.insights

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import tech.mmarca.healthcalculations.model.ExerciseData
import tech.mmarca.healthcalculations.model.HeartRateSample
import tech.mmarca.healthcalculations.model.SleepData

/** Width of one bucket of the stress day graph, in minutes. */
const val StressDayGraphBucketMinutes: Int = 30

/** A bucket with fewer heart rate samples than this is a gap, not a value. */
const val StressDayGraphMinSamplesPerBucket: Int = 2

/** Why a bucket does not count as a stress reading. */
enum class StressDayGraphBucketKind {
    /** A waking, non-workout bucket: its pulse over resting is the figure the graph is about. */
    DAYTIME,

    /** Inside a recorded workout: exercise load, not stress. */
    WORKOUT,

    /** Inside a sleep session. */
    SLEEP,
}

/**
 * One bucket of the day's heart rate: [averageBpm] the mean of its samples and [aboveRestingBpm]
 * that mean minus the resting reference (null without a reference; negative below it).
 */
data class StressDayGraphBucket(
    val start: Instant,
    val end: Instant,
    val averageBpm: Double,
    val aboveRestingBpm: Double?,
    val kind: StressDayGraphBucketKind,
    val sampleCount: Int,
)

/** Where the resting reference of a graph came from. */
enum class StressDayGraphRestingSource {
    /** The resting heart rate the caller passed. */
    MEASURED,

    /** The lower quarter of the day's waking buckets, as the caller had no resting rate. */
    ESTIMATED,

    /** Neither: the buckets carry their absolute rate only. */
    NONE,
}

/** A span of the day the graph shades: a sleep session or a workout, cut to the day. */
data class StressDayGraphSpan(val start: Instant, val end: Instant)

data class StressDayGraph(
    val date: LocalDate,
    val dayStart: Instant,
    val dayEnd: Instant,
    val restingBpm: Double?,
    val restingSource: StressDayGraphRestingSource,
    val buckets: List<StressDayGraphBucket>,
    val sleepSpans: List<StressDayGraphSpan>,
    val workoutSpans: List<StressDayGraphSpan>,
    /** The still daytime HRV windows of the day, for dots on the same time axis. */
    val hrvPoints: List<DaytimeStressPoint>,
) {
    /** Buckets that count as stress readings (waking, no workout). */
    val daytimeBuckets: List<StressDayGraphBucket>
        get() = buckets.filter { it.kind == StressDayGraphBucketKind.DAYTIME }

    /** Whether there is a heart rate curve at all. */
    val hasHeartRate: Boolean get() = buckets.isNotEmpty()
}

/**
 * The day's heart rate as a curve of [bucketMinutes] buckets over the local day of [date], relative to
 * the resting reference, built only from what a watch always writes: the heart rate itself.
 *
 * - The resting reference is [restingBpm] when positive; otherwise the lower quarter (the 25th
 *   percentile) of the waking buckets' means ([StressDayGraphRestingSource.ESTIMATED]); null when there
 *   is none to take.
 * - A bucket overlapping a sleep session of [sleepSessions] is [StressDayGraphBucketKind.SLEEP], one
 *   overlapping a workout of [workouts] [StressDayGraphBucketKind.WORKOUT] (sleep wins). Both keep their
 *   values, so a chart can show them faded, but they never enter the resting estimate.
 * - A bucket with fewer than [StressDayGraphMinSamplesPerBucket] samples is left out.
 * - [hrvCurve] passes through for the dots, kept to the day.
 *
 * Buckets are walked from the zone's start of the day, so a daylight-saving day has 23 or 25 hours.
 */
fun stressDayGraph(
    date: LocalDate,
    zone: ZoneId,
    heartRate: List<HeartRateSample>,
    restingBpm: Long?,
    sleepSessions: List<SleepData>,
    workouts: List<ExerciseData>,
    hrvCurve: List<DaytimeStressPoint> = emptyList(),
    bucketMinutes: Int = StressDayGraphBucketMinutes,
): StressDayGraph {
    require(bucketMinutes > 0) { "bucketMinutes must be positive" }
    val dayStart = date.atStartOfDay(zone).toInstant()
    val dayEnd = date.plusDays(1).atStartOfDay(zone).toInstant()
    val bucketMs = Duration.ofMinutes(bucketMinutes.toLong()).toMillis()
    val startMs = dayStart.toEpochMilli()
    val endMs = dayEnd.toEpochMilli()

    val sleepSpans = sleepSessions.mapNotNull { clipToDay(it.startTime, it.endTime, dayStart, dayEnd) }
    val workoutSpans = workouts.mapNotNull { clipToDay(it.startTime, it.endTime, dayStart, dayEnd) }

    val bySlot = heartRate
        .filter { it.beatsPerMinute > 0 && it.time >= dayStart && it.time < dayEnd }
        .groupBy { (it.time.toEpochMilli() - startMs) / bucketMs }

    val raw = bySlot.toSortedMap().mapNotNull { (slot, samples) ->
        if (samples.size < StressDayGraphMinSamplesPerBucket) return@mapNotNull null
        val bucketStart = Instant.ofEpochMilli(startMs + slot * bucketMs)
        val bucketEnd = Instant.ofEpochMilli(minOf(startMs + (slot + 1) * bucketMs, endMs))
        val kind = when {
            sleepSpans.any { overlaps(it, bucketStart, bucketEnd) } -> StressDayGraphBucketKind.SLEEP
            workoutSpans.any { overlaps(it, bucketStart, bucketEnd) } -> StressDayGraphBucketKind.WORKOUT
            else -> StressDayGraphBucketKind.DAYTIME
        }
        StressDayGraphBucket(
            start = bucketStart,
            end = bucketEnd,
            averageBpm = samples.sumOf { it.beatsPerMinute }.toDouble() / samples.size,
            aboveRestingBpm = null,
            kind = kind,
            sampleCount = samples.size,
        )
    }

    val (resting, source) = when {
        restingBpm != null && restingBpm > 0 -> restingBpm.toDouble() to StressDayGraphRestingSource.MEASURED
        else -> {
            val waking = raw.filter { it.kind == StressDayGraphBucketKind.DAYTIME }.map { it.averageBpm }.sorted()
            if (waking.isEmpty()) {
                null to StressDayGraphRestingSource.NONE
            } else {
                waking[(waking.size - 1) / 4] to StressDayGraphRestingSource.ESTIMATED
            }
        }
    }
    return StressDayGraph(
        date = date,
        dayStart = dayStart,
        dayEnd = dayEnd,
        restingBpm = resting,
        restingSource = source,
        buckets = raw.map { bucket -> bucket.copy(aboveRestingBpm = resting?.let { bucket.averageBpm - it }) },
        sleepSpans = sleepSpans,
        workoutSpans = workoutSpans,
        hrvPoints = hrvCurve.filter { it.time >= dayStart && it.time < dayEnd }.sortedBy { it.time },
    )
}

private fun clipToDay(start: Instant, end: Instant, dayStart: Instant, dayEnd: Instant): StressDayGraphSpan? {
    val from = maxOf(start, dayStart)
    val to = minOf(end, dayEnd)
    return if (to.isAfter(from)) StressDayGraphSpan(from, to) else null
}

private fun overlaps(span: StressDayGraphSpan, start: Instant, end: Instant): Boolean =
    span.start.isBefore(end) && span.end.isAfter(start)
