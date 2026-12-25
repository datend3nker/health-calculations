package tech.mmarca.healthcalculations.model

import java.time.Instant

/** Paused and moving time from the pause segments. In the domain because the splits engine needs it. */

fun ExerciseData.pausedDurationMs(): Long =
    segments
        .filter { it.segmentType == ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE }
        .sumOf { it.durationMs.coerceAtLeast(0L) }
        .coerceAtMost(durationMs.coerceAtLeast(0L))

fun ExerciseData.movingDurationMs(): Long =
    (durationMs.coerceAtLeast(0L) - pausedDurationMs()).coerceAtLeast(0L)

/**
 * Split ordered samples at Health Connect PAUSE segments. A fix at the stop ends the
 * previous leg, one at the restart begins the next, and fixes during the pause are idle.
 */
internal fun <T> ExerciseData.activeLegs(ordered: List<T>, time: (T) -> Instant): List<List<T>> {
    if (ordered.isEmpty()) return emptyList()
    val pauses = segments.filter {
        it.segmentType == ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE && it.startTime < it.endTime
    }.sortedBy { it.startTime }
    if (pauses.isEmpty()) return listOf(ordered)
    return buildList {
        var first = 0
        for (pause in pauses) {
            var next = first
            while (next < ordered.size && time(ordered[next]) <= pause.startTime) next++
            if (next > first) add(ordered.subList(first, next))
            while (next < ordered.size && time(ordered[next]) < pause.endTime) next++
            first = next
        }
        if (first < ordered.size) add(ordered.subList(first, ordered.size))
    }
}
